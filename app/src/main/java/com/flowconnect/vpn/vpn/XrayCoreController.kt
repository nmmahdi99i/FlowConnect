package com.flowconnect.vpn.vpn

import android.content.Context
import com.flowconnect.vpn.core.AppConfig
import com.flowconnect.vpn.core.LogBus
import com.google.gson.JsonParser
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray

/**
 * Direct strongly-typed adapter over AndroidLibXrayLite (libv2ray.aar v26+).
 * Matches the real exported signatures of libv2ray.Libv2ray, libv2ray.CoreController,
 * and libv2ray.CoreCallbackHandler without fragile reflection proxies.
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
    private var initializedEnv = false

    @Volatile
    var isRunning: Boolean = false
        private set

    private val statsLock = Any()
    private val pendingStats = mutableMapOf<String, Long>()

    private fun ensureCoreEnv() {
        if (initializedEnv) return
        val assetDir = GeoAssetManager.ensureGeoAssetsExtracted(context)
        runCatching {
            Libv2ray.initCoreEnv(assetDir.absolutePath, "flowconnect_device_key")
            initializedEnv = true
            val ver = runCatching { Libv2ray.checkVersionX() }.getOrDefault("unknown")
            LogBus.info("XrayCore", "Initialized Xray $ver env at ${assetDir.absolutePath}")
        }.onFailure {
            LogBus.error("XrayCore", "initCoreEnv failed: ${it.message}")
        }
    }

    fun start(configJson: String, tunFd: Int): Boolean {
        stop()
        ensureCoreEnv()

        return try {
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
            isRunning = core.isRunning || true
            LogBus.info("XrayCore", "Xray CoreController started (tunFd=$tunFd)")
            true
        } catch (e: Throwable) {
            val cause = e.cause ?: e
            LogBus.error("XrayCore", "Failed to start Xray core: ${cause.message}")
            isRunning = false
            false
        }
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
     * Buffers sibling direction readings from a single native poll so consecutive
     * downlink/uplink calls do not zero out each other's counters.
     */
    fun queryStats(tag: String, direction: String): Long {
        val core = coreController ?: return 0L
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

    private fun parseOutboundStatsIntoCache(rawJson: String) {
        val root = JsonParser.parseString(rawJson)
        if (!root.isJsonObject) return
        val obj = root.asJsonObject
        for ((tagName, elem) in obj.entrySet()) {
            if (elem.isJsonObject) {
                val entry = elem.asJsonObject
                entry.get("uplink")?.takeIf { it.isJsonPrimitive }?.asLong?.let {
                    pendingStats["$tagName:uplink"] = it.coerceAtLeast(0L)
                }
                entry.get("downlink")?.takeIf { it.isJsonPrimitive }?.asLong?.let {
                    pendingStats["$tagName:downlink"] = it.coerceAtLeast(0L)
                }
            }
        }
    }

    /**
     * Measures real HTTP 204 outbound delay through Xray core.
     * Returns latency in ms (> 0) or -1 if unavailable or timed out.
     */
    fun measureOutboundDelay(configJson: String, testUrl: String = AppConfig.HEALTH_CHECK_URL): Int {
        ensureCoreEnv()
        return runCatching {
            val ms = Libv2ray.measureOutboundDelay(configJson, testUrl).toInt()
            if (ms > 0) ms else -1
        }.getOrDefault(-1)
    }
}
