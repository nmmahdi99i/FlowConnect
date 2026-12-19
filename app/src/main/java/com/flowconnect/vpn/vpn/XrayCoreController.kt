package com.flowconnect.vpn.vpn

import android.content.Context
import com.flowconnect.vpn.core.AppConfig
import com.flowconnect.vpn.core.LogBus
import go.Seq
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Strongly-typed adapter over AndroidLibXrayLite (libv2ray.aar v26+).
 *
 * Critical invariants enforced here:
 * 1. Calls go.Seq.setContext(applicationContext) BEFORE Libv2ray.initCoreEnv().
 * 2. Extracts geoip.dat/geosite.dat into filesDir/xray_assets BEFORE initCoreEnv().
 * 3. Passes "" for xudpBaseKey so Xray-core generates a valid 32-byte key instead of
 *    failing with "xray.xudp.basekey: invalid value (BaseKey must be 32 bytes)".
 * 4. Parses QueryAllOutboundTrafficStats() using its actual format:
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
        private val envInitialized = AtomicBoolean(false)

        fun ensureCoreEnvInitialized(context: Context) {
            if (envInitialized.get()) return
            synchronized(this) {
                if (envInitialized.get()) return
                val appContext = context.applicationContext
                val assetDir = GeoAssetManager.ensureGeoAssetsExtracted(appContext)
                try {
                    Seq.setContext(appContext)
                    // Empty xudpBaseKey lets Xray-core generate a valid 32-byte random key cleanly.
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
        runCatching { coreController?.stopLoop() }
        coreController = null
        isRunning = false
    }

    fun stop() {
        val core = coreController ?: run {
            isRunning = false
            return
        }
        runCatching {
            core.stopLoop()
        }.onFailure {
            LogBus.error("XrayCore", "stopLoop warning: ${it.message}")
        }
        coreController = null
        isRunning = false
        synchronized(statsLock) {
            pendingStats.clear()
        }
    }

    /**
     * Queries outbound traffic stats via CoreController.queryAllOutboundTrafficStats().
     * Native Go format: "tag,direction,value;tag,direction,value;"
     * Buffers sibling direction readings from a single native poll so consecutive
     * downlink/uplink calls do not zero out each other's counters.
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
     * Measures delay through the currently running core instance (used by live Watchdog).
     * Returns latency in ms (> 0) or -1 on failure.
     */
    fun measureActiveDelay(testUrl: String = AppConfig.HEALTH_CHECK_URL): Int {
        val core = coreController ?: return -1
        if (!isRunning) return -1
        return try {
            val ms = core.measureDelay(testUrl).toInt()
            if (ms > 0) ms else -1
        } catch (e: Throwable) {
            LogBus.error("Watchdog", "Core measureDelay failed ($testUrl): ${e.message}")
            -1
        }
    }

    /**
     * Measures real end-to-end HTTP 204 outbound delay via Libv2ray.measureOutboundDelay().
     * Never returns 0 ms or fake pings. Returns > 0 on success or -1 on timeout/failure.
     */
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
                -1
            }
        } catch (e: Throwable) {
            val cause = e.cause ?: e
            LogBus.error("DelayTest", "[$nodeLabel] measureOutboundDelay failed ($testUrl): ${cause.message}")
            -1
        }
    }
}
