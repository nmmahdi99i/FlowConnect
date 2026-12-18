package com.flowconnect.vpn.vpn

import android.content.Context
import android.os.SystemClock
import com.flowconnect.vpn.FlowConnectApp
import com.flowconnect.vpn.core.AppConfig
import com.flowconnect.vpn.core.LogBus
import com.flowconnect.vpn.data.local.entity.ServerNodeEntity
import com.flowconnect.vpn.data.preferences.UserSettings
import com.flowconnect.vpn.updater.DirectNetworkClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

class RealDelayTester(private val context: Context) {

    private val directClient = DirectNetworkClient(context)
    private val xrayHelper = XrayCoreController(context, onProtectSocket = { true }, onCoreShutdown = {})
    private val nodeDao = FlowConnectApp.instance.database.serverNodeDao()

    /**
     * Tests all nodes for a subscription with bounded concurrency (max 6 parallel probes),
     * persists latencies in Room, and returns updated nodes sorted by fastest latency.
     */
    suspend fun testSubscriptionNodes(
        subscriptionId: Long,
        settings: UserSettings
    ): List<ServerNodeEntity> = withContext(Dispatchers.IO) {
        VpnRuntimeState.setTestingPings(true)
        try {
            val nodes = nodeDao.getBySubscription(subscriptionId)
            if (nodes.isEmpty()) return@withContext emptyList()

            val semaphore = Semaphore(permits = 6)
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
            LogBus.info("DelayTest", "Tested ${tested.size} servers ($healthyCount healthy)")

            tested.sortedWith(
                compareBy<ServerNodeEntity>(
                    { if (it.isHealthy) 0 else 1 },
                    { if (it.isHealthy) it.latencyMs else Int.MAX_VALUE },
                    { it.sortOrder }
                )
            )
        } finally {
            VpnRuntimeState.setTestingPings(false)
        }
    }

    /**
     * Measures real end-to-end outbound delay via Xray core first; falls back to direct physical
     * TCP handshake latency if Xray delay probe is unavailable.
     * Returns latency in ms (> 0) or -2 for timeout/unreachable.
     */
    suspend fun measureSingleNode(
        node: ServerNodeEntity,
        settings: UserSettings
    ): Int = withContext(Dispatchers.IO) {
        // 1. Prefer real HTTP 204 delay through Xray core (true end-to-end latency)
        val realDelay = runCatching {
            val json = XrayConfigGenerator.generate(
                context = context,
                node = node,
                settings = settings,
                forDelayTestOnly = true
            )
            xrayHelper.measureOutboundDelay(json, AppConfig.HEALTH_CHECK_URL)
        }.getOrDefault(-1)

        if (realDelay in 1..4999) {
            return@withContext realDelay
        }

        // 2. Fallback: direct physical-network TCP connect time (never loops into dead TUN)
        measurePhysicalTcpPing(node.address, node.port)
    }

    private fun measurePhysicalTcpPing(host: String, port: Int, timeoutMs: Int = 3500): Int {
        val physicalNetwork = directClient.findPhysicalNetwork()
        var socket: Socket? = null
        return try {
            val start = SystemClock.elapsedRealtime()
            val address = if (physicalNetwork != null) {
                physicalNetwork.getByName(host)
            } else {
                java.net.InetAddress.getByName(host)
            }
            socket = physicalNetwork?.socketFactory?.createSocket() ?: Socket()
            socket.connect(InetSocketAddress(address, port), timeoutMs)
            val elapsed = (SystemClock.elapsedRealtime() - start).toInt().coerceAtLeast(1)
            if (elapsed <= timeoutMs) elapsed else -2
        } catch (_: Throwable) {
            -2
        } finally {
            runCatching { socket?.close() }
        }
    }
}
