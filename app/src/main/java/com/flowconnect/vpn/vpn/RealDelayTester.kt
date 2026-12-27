package com.flowconnect.vpn.vpn

import android.content.Context
import com.flowconnect.vpn.FlowConnectApp
import com.flowconnect.vpn.core.AppConfig
import com.flowconnect.vpn.core.LogBus
import com.flowconnect.vpn.data.local.entity.ServerNodeEntity
import com.flowconnect.vpn.data.preferences.UserSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class RealDelayTester(private val context: Context) {

    private val xrayHelper = XrayCoreController(context, onProtectSocket = { true }, onCoreShutdown = {})
    private val nodeDao = FlowConnectApp.instance.database.serverNodeDao()

    companion object {
        private const val MAX_CONCURRENT_PROBES = 3
        private const val PRIMARY_PROBE_TIMEOUT_MS = 5_000L
        private const val FALLBACK_PROBE_TIMEOUT_MS = 4_000L

        /**
         * Sorts servers strictly:
         * 1. Healthy servers (latencyMs > 0) sorted ascending by latency
         * 2. Untested servers (latencyMs == 0)
         * 3. Timed-out / failed servers (latencyMs < 0)
         */
        fun sortNodesByPing(nodes: List<ServerNodeEntity>): List<ServerNodeEntity> {
            return nodes.sortedWith(
                compareBy<ServerNodeEntity>(
                    {
                        when {
                            it.latencyMs > 0 -> 0
                            it.latencyMs == ServerNodeEntity.LATENCY_UNTESTED -> 1
                            else -> 2
                        }
                    },
                    { if (it.latencyMs > 0) it.latencyMs else Int.MAX_VALUE },
                    { it.sortOrder }
                )
            )
        }
    }

    /**
     * Tests all nodes for a subscription with bounded concurrency (Semaphore(3)),
     * truly interruptible per-node timeouts, and persists real end-to-end latencies in Room.
     */
    suspend fun testSubscriptionNodes(
        subscriptionId: Long,
        settings: UserSettings
    ): List<ServerNodeEntity> = withContext(Dispatchers.IO) {
        VpnRuntimeState.setTestingPings(true)
        try {
            // Guarantee Go mobile context + geo assets + initCoreEnv are ready BEFORE any probe
            runCatching { XrayCoreController.ensureCoreEnvInitialized(context) }
                .onFailure {
                    LogBus.error("DelayTest", "Core env init failed before ping test: ${it.message}")
                }

            val nodes = nodeDao.getBySubscription(subscriptionId)
            if (nodes.isEmpty()) return@withContext emptyList()

            val semaphore = Semaphore(permits = MAX_CONCURRENT_PROBES)
            val tested = coroutineScope {
                nodes.map { node ->
                    async {
                        semaphore.withPermit {
                            val delayMs = measureSingleNode(node, settings)
                            nodeDao.updateLatency(node.id, delayMs)
                            node.copy(
                                latencyMs = delayMs,
                                lastTestedMillis = System.currentTimeMillis()
                            )
                        }
                    }
                }.awaitAll()
            }

            val healthyCount = tested.count { it.isHealthy }
            LogBus.info("DelayTest", "Real delay test complete: $healthyCount/${tested.size} servers healthy")

            sortNodesByPing(tested)
        } finally {
            VpnRuntimeState.setTestingPings(false)
        }
    }

    /**
     * Measures real end-to-end outbound HTTP 204 delay through Xray core via interruptible JNI wrapper.
     * Never reports 0 ms or fake TCP-only pings.
     * Returns latency in ms (> 0) or ServerNodeEntity.LATENCY_TIMEOUT (-1) on timeout/error.
     */
    suspend fun measureSingleNode(
        node: ServerNodeEntity,
        settings: UserSettings
    ): Int = withContext(Dispatchers.IO) {
        if (XrayConfigGenerator.isDummyInfoNode(node)) {
            LogBus.info("DelayTest", "[${node.name}] Skipped dummy/info node (${node.address}:${node.port})")
            return@withContext ServerNodeEntity.LATENCY_TIMEOUT
        }

        // Guarantee Libv2ray.initCoreEnv(...) is initialized even for direct single-node probes
        runCatching { XrayCoreController.ensureCoreEnvInitialized(context) }
            .onFailure { e ->
                LogBus.error("DelayTest", "[${node.name}] Core env init failed: ${e.javaClass.simpleName}: ${e.message}")
                return@withContext ServerNodeEntity.LATENCY_TIMEOUT
            }

        val json = runCatching {
            XrayConfigGenerator.generate(
                context = context,
                node = node,
                settings = settings,
                forDelayTestOnly = true
            )
        }.getOrElse { e ->
            LogBus.error("DelayTest", "[${node.name}] Invalid config JSON: ${e.javaClass.simpleName}: ${e.message}")
            return@withContext ServerNodeEntity.LATENCY_TIMEOUT
        }

        val probes = listOf(
            AppConfig.HEALTH_CHECK_URL to PRIMARY_PROBE_TIMEOUT_MS,
            AppConfig.FALLBACK_HEALTH_CHECK_URL to FALLBACK_PROBE_TIMEOUT_MS
        )

        for ((url, timeoutMs) in probes) {
            val result = withTimeoutOrNull(timeoutMs) {
                xrayHelper.measureOutboundDelayAsync(
                    configJson = json,
                    testUrl = url,
                    nodeLabel = node.name
                )
            }
            if (result != null && result > 0) {
                return@withContext result
            }
            if (result == XrayCoreController.DELAY_RESULT_CONFIG_ERROR) {
                // Config error already logged verbatim to Pro Logs — do not misreport as Timeout or retry fallback URL
                return@withContext ServerNodeEntity.LATENCY_TIMEOUT
            }
            if (result == null) {
                LogBus.error("DelayTest", "[${node.name}] Probe timed out after ${timeoutMs}ms ($url)")
            }
        }

        ServerNodeEntity.LATENCY_TIMEOUT
    }
}
