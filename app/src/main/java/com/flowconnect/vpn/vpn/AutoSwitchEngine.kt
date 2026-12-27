package com.flowconnect.vpn.vpn

import com.flowconnect.vpn.core.AppConfig
import com.flowconnect.vpn.core.LogBus
import com.flowconnect.vpn.data.local.entity.ServerNodeEntity
import com.flowconnect.vpn.data.model.SwitchMode

data class SwitchDecision(
    val shouldSwitch: Boolean,
    val targetNode: ServerNodeEntity?,
    val reason: String
)

object AutoSwitchEngine {

    /**
     * Evaluates whether FlowConnect should switch servers under the active [mode].
     *
     * Rules:
     * - MANUAL_LOCK: Never auto-switches unless the node was deleted after a subscription reset.
     * - FAILOVER_ONLY: Stays on current server unless [forceFailover] is true or node is dead/missing.
     * - AUTO_FASTEST: Switches only when a healthy candidate beats the current server by at least
     *   [AppConfig.AUTO_SWITCH_HYSTERESIS_MS] (250ms) so voice calls and games never flap.
     */
    fun evaluate(
        nodes: List<ServerNodeEntity>,
        currentNodeId: Long,
        mode: SwitchMode,
        forceFailover: Boolean
    ): SwitchDecision {
        if (nodes.isEmpty()) {
            return SwitchDecision(false, null, "No servers available")
        }

        val nonDummy = nodes.filterNot { XrayConfigGenerator.isDummyInfoNode(it) }.ifEmpty { nodes }
        val eligible = nonDummy.filter { XrayConfigGenerator.isUsableProxyNode(it) }.ifEmpty { nonDummy }

        val currentNode = nodes.firstOrNull { it.id == currentNodeId }
        val rankedHealthy = eligible
            .filter { it.isHealthy }
            .sortedBy { it.latencyMs }

        val bestCandidate = rankedHealthy.firstOrNull() ?: eligible.first()

        // If current node disappeared (e.g. replaced after 04:30 subscription reset)
        if (currentNode == null) {
            return SwitchDecision(
                shouldSwitch = true,
                targetNode = bestCandidate,
                reason = "Previous node replaced after subscription update -> ${bestCandidate.name}"
            )
        }

        if (mode == SwitchMode.MANUAL_LOCK && !forceFailover) {
            return SwitchDecision(false, currentNode, "Manual Lock active")
        }

        if (forceFailover) {
            val fallback = rankedHealthy.firstOrNull { it.id != currentNode.id }
                ?: eligible.firstOrNull { it.id != currentNode.id }
                ?: currentNode
            return SwitchDecision(
                shouldSwitch = true,
                targetNode = fallback,
                reason = "Failover triggered -> ${fallback.name} (${fallback.latencyMs}ms)"
            )
        }

        if (mode == SwitchMode.FAILOVER_ONLY) {
            return if (!currentNode.isHealthy && bestCandidate.id != currentNode.id && bestCandidate.isHealthy) {
                SwitchDecision(
                    shouldSwitch = true,
                    targetNode = bestCandidate,
                    reason = "Current node unhealthy -> failover to ${bestCandidate.name}"
                )
            } else {
                SwitchDecision(false, currentNode, "Stable mode holding healthy node")
            }
        }

        // AUTO_FASTEST with Hysteresis protection
        if (bestCandidate.id == currentNode.id) {
            return SwitchDecision(false, currentNode, "Already on fastest node")
        }

        val currentPing = currentNode.latencyMs
        val bestPing = bestCandidate.latencyMs
        val improvement = if (currentPing > 0 && bestPing > 0) currentPing - bestPing else Int.MAX_VALUE

        return if (!currentNode.isHealthy || improvement >= AppConfig.AUTO_SWITCH_HYSTERESIS_MS) {
            LogBus.info(
                "AutoSwitch",
                "Switching ${currentNode.name} (${currentPing}ms) -> ${bestCandidate.name} (${bestPing}ms)"
            )
            SwitchDecision(
                shouldSwitch = true,
                targetNode = bestCandidate,
                reason = "Faster route found (-${improvement}ms)"
            )
        } else {
            SwitchDecision(false, currentNode, "Hysteresis held (${improvement}ms < ${AppConfig.AUTO_SWITCH_HYSTERESIS_MS}ms)")
        }
    }

    /**
     * Picks the next node in healthy-first cyclic order (used by Notification "Next Server" action).
     */
    fun pickNextNode(nodes: List<ServerNodeEntity>, currentNodeId: Long): ServerNodeEntity? {
        if (nodes.isEmpty()) return null
        val nonDummy = nodes.filterNot { XrayConfigGenerator.isDummyInfoNode(it) }.ifEmpty { nodes }
        val eligible = nonDummy.filter { XrayConfigGenerator.isUsableProxyNode(it) }.ifEmpty { nonDummy }
        val ordered = RealDelayTester.sortNodesByPing(eligible)
        val currentIdx = ordered.indexOfFirst { it.id == currentNodeId }
        val nextIdx = if (currentIdx == -1) 0 else (currentIdx + 1) % ordered.size
        return ordered[nextIdx]
    }
}
