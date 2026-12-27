package com.flowconnect.vpn.vpn

import android.content.Context
import com.flowconnect.vpn.core.AppConfig
import com.flowconnect.vpn.core.LogBus
import go.Seq
import kotlinx.coroutines.suspendCancellableCoroutine
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Strongly-typed, non-deadlocking adapter over AndroidLibXrayLite (libv2ray.aar v26+).
 *
 * Critical invariants enforced here:
 * 1. Extracts geoip.dat/geosite.dat into filesDir/xray_assets BEFORE Libv2ray.initCoreEnv().
 * 2. Calls go.Seq.setContext(applicationContext) BEFORE Libv2ray.initCoreEnv().
 * 3. Passes "" for xudpBaseKey so Xray-core generates a valid 32-byte key cleanly.
 * 4. Runs all potentially blocking JNI calls on dedicated daemon executors via
 *    [runCancellableNative] so coroutine cancellation and withTimeoutOrNull ALWAYS return
 *    immediately without waiting for a stalled Go call.
 * 5. Parses QueryAllOutboundTrafficStats() using its real format:
 *    "tag,direction,value;tag,direction,value;"
 */
class XrayCoreController(
    private val context: Context,
    @Suppress("UNUSED_PARAMETER")
    private val onProtectSocket: (Int) -> Boolean,
    private val onCoreShutdown: () -> Unit
) {
    @Volatile
    private var coreController: CoreController? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var lastStartError: String? = null
        private set

    private val statsLock = Any()
    private val pendingStats = mutableMapOf<String, Long>()

    companion object {
        const val DELAY_RESULT_TIMEOUT = -1
        const val DELAY_RESULT_CONFIG_ERROR = -2

        private val envInitialized = AtomicBoolean(false)
        private val threadCounter = AtomicInteger(1)

        private fun daemonThreadFactory(prefix: String): ThreadFactory = ThreadFactory { runnable ->
            Thread(runnable, "$prefix-${threadCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        }

        // Separate executors so a stalled probe or startLoop can NEVER block stopLoop()!
        private val lifecycleExecutor: ExecutorService =
            Executors.newCachedThreadPool(daemonThreadFactory("xray-lifecycle"))
        private val stopExecutor: ExecutorService =
            Executors.newCachedThreadPool(daemonThreadFactory("xray-stop"))
        private val probeExecutor: ExecutorService =
            Executors.newCachedThreadPool(daemonThreadFactory("xray-probe"))

        fun ensureCoreEnvInitialized(context: Context) {
            if (envInitialized.get()) return
            synchronized(this) {
                if (envInitialized.get()) return
                val appContext = context.applicationContext
                val assetDir = GeoAssetManager.ensureGeoAssetsExtracted(appContext)
                try {
                    Seq.setContext(appContext)
                    Libv2ray.initCoreEnv(assetDir.absolutePath, "")
                    envInitialized.set(true)
                    val ver = runCatching { Libv2ray.checkVersionX() }.getOrDefault("unknown")
                    LogBus.info("XrayCore", "Initialized $ver (assets=${assetDir.absolutePath})")
                } catch (e: Throwable) {
                    LogBus.error("XrayCore", "initCoreEnv failed: ${e.javaClass.simpleName}: ${e.message}")
                    throw e
                }
            }
        }

        /**
         * Executes a blocking JNI/Go call on [executor] while allowing coroutine cancellation
         * and `withTimeoutOrNull` to resume immediately without being wedged by native code.
         */
        suspend fun <T> runCancellableNative(
            executor: ExecutorService,
            block: () -> T
        ): T = suspendCancellableCoroutine { cont ->
            val future = executor.submit {
                try {
                    val result = block()
                    if (cont.isActive) cont.resume(result)
                } catch (t: Throwable) {
                    if (cont.isActive) cont.resumeWithException(t)
                }
            }
            cont.invokeOnCancellation {
                future.cancel(true)
            }
        }
    }

    suspend fun startAsync(configJson: String, tunFd: Int): Boolean {
        return runCancellableNative(lifecycleExecutor) {
            start(configJson, tunFd)
        }
    }

    fun start(configJson: String, tunFd: Int): Boolean {
        stop()
        lastStartError = null

        return try {
            ensureCoreEnvInitialized(context)

            val callback = object : CoreCallbackHandler {
                override fun startup(): Long = 0L

                override fun shutdown(): Long {
                    isRunning = false
                    onCoreShutdown()
                    return 0L
                }

                override fun onEmitStatus(code: Long, msg: String?): Long {
                    if (!msg.isNullOrBlank()) {
                        LogBus.info("Xray", msg)
                    }
                    return 0L
                }
            }

            val core = Libv2ray.newCoreController(callback)
            coreController = core
            core.startLoop(configJson, tunFd)

            val running = core.isRunning
            isRunning = running
            if (running) {
                LogBus.info("XrayCore", "Xray CoreController started (tunFd=$tunFd)")
                true
            } else {
                lastStartError = "CoreController reported not running after startLoop"
                LogBus.error("XrayCore", lastStartError!!)
                controllerCleanupAfterFailure()
                false
            }
        } catch (e: Throwable) {
            val cause = e.cause ?: e
            lastStartError = "${cause.javaClass.simpleName}: ${cause.message}"
            LogBus.error("XrayCore", "Failed to start Xray core: $lastStartError")
            controllerCleanupAfterFailure()
            false
        }
    }

    private fun controllerCleanupAfterFailure() {
        val core = coreController
        coreController = null
        isRunning = false
        if (core != null) {
            runCatching { core.stopLoop() }
        }
    }

    /**
     * Cancellable async stop running on a dedicated [stopExecutor] so `withTimeoutOrNull(2000)`
     * ALWAYS completes promptly even if Go's StopLoop blocks.
     */
    suspend fun stopAsync() {
        runCancellableNative(stopExecutor) {
            stop()
        }
    }

    fun stop() {
        val core = coreController
        coreController = null
        isRunning = false
        synchronized(statsLock) {
            pendingStats.clear()
        }
        if (core == null) return

        runCatching {
            core.stopLoop()
        }.onFailure {
            LogBus.error("XrayCore", "stopLoop warning: ${it.message}")
        }
    }

    /**
     * Queries outbound traffic stats via CoreController.queryAllOutboundTrafficStats().
     * Native Go format: "tag,direction,value;tag,direction,value;"
     */
    fun queryStats(tag: String, direction: String): Long {
        val core = coreController ?: return 0L
        if (!isRunning) return 0L
        val key = "$tag:$direction"
        synchronized(statsLock) {
            pendingStats.remove(key)?.let { return it }

            return runCatching {
                val raw = core.queryAllOutboundTrafficStats()
                if (raw.isNullOrBlank()) return 0L
                parseOutboundStatsIntoCache(raw)
                pendingStats.remove(key) ?: 0L
            }.getOrDefault(0L)
        }
    }

    private fun parseOutboundStatsIntoCache(rawStats: String) {
        rawStats.split(';').forEach { entry ->
            if (entry.isBlank()) return@forEach
            val parts = entry.split(',', limit = 3)
            if (parts.size != 3) return@forEach
            val tagName = parts[0].trim()
            val dir = parts[1].trim()
            val value = parts[2].trim().toLongOrNull() ?: return@forEach
            if (tagName.isNotEmpty() && dir.isNotEmpty()) {
                pendingStats["$tagName:$dir"] = value.coerceAtLeast(0L)
            }
        }
    }

    /**
     * Interruptible active tunnel latency probe (safe inside withTimeoutOrNull).
     */
    suspend fun measureActiveDelayAsync(testUrl: String = AppConfig.HEALTH_CHECK_URL): Int {
        val core = coreController ?: return -1
        if (!isRunning) return -1
        return runCancellableNative(probeExecutor) {
            try {
                val ms = core.measureDelay(testUrl).toInt()
                if (ms > 0) ms else -1
            } catch (e: Throwable) {
                LogBus.error("Watchdog", "Core measureDelay failed ($testUrl): ${e.message}")
                -1
            }
        }
    }

    /**
     * Interruptible real end-to-end HTTP 204 outbound delay via Libv2ray.measureOutboundDelay().
     * Never returns 0 ms or fake pings.
     * Returns > 0 on success, [DELAY_RESULT_CONFIG_ERROR] (-2) on Xray config parse/build error,
     * or [DELAY_RESULT_TIMEOUT] (-1) on network timeout/failure.
     */
    suspend fun measureOutboundDelayAsync(
        configJson: String,
        testUrl: String = AppConfig.HEALTH_CHECK_URL,
        nodeLabel: String = ""
    ): Int {
        return runCancellableNative(probeExecutor) {
            measureOutboundDelay(configJson, testUrl, nodeLabel)
        }
    }

    fun measureOutboundDelay(
        configJson: String,
        testUrl: String = AppConfig.HEALTH_CHECK_URL,
        nodeLabel: String = ""
    ): Int {
        return try {
            ensureCoreEnvInitialized(context)
            val ms = Libv2ray.measureOutboundDelay(configJson, testUrl).toInt()
            if (ms > 0) {
                ms
            } else {
                LogBus.error("DelayTest", "[$nodeLabel] measureOutboundDelay returned $ms for $testUrl")
                DELAY_RESULT_TIMEOUT
            }
        } catch (e: Throwable) {
            val detail = buildFullErrorDetail(e)
            val isConfigError = detail.contains("config error", ignoreCase = true) ||
                detail.contains("infra/conf", ignoreCase = true) ||
                detail.contains("failed to parse", ignoreCase = true) ||
                detail.contains("failed to build", ignoreCase = true)
            if (isConfigError) {
                LogBus.error("DelayTest", "[$nodeLabel] Xray CONFIG ERROR ($testUrl): $detail")
                DELAY_RESULT_CONFIG_ERROR
            } else {
                LogBus.error("DelayTest", "[$nodeLabel] measureOutboundDelay failed ($testUrl): $detail")
                DELAY_RESULT_TIMEOUT
            }
        }
    }

    private fun buildFullErrorDetail(t: Throwable): String {
        val parts = mutableListOf<String>()
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 5) {
            val msg = cur.message?.trim().orEmpty()
            val entry = if (msg.isNotEmpty()) "${cur.javaClass.simpleName}: $msg" else cur.javaClass.simpleName
            if (parts.lastOrNull() != entry) parts.add(entry)
            cur = cur.cause
            depth++
        }
        return parts.joinToString(" -> ")
    }
}
