package com.flowconnect.vpn.vpn

import com.flowconnect.vpn.data.local.entity.ServerNodeEntity
import com.flowconnect.vpn.data.model.ConnectionState
import com.flowconnect.vpn.data.model.DiagnosticStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class VpnStatusSnapshot(
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val diagnosticStatus: DiagnosticStatus = DiagnosticStatus.NONE,
    val errorMessage: String? = null,
    val activeServer: ServerNodeEntity? = null,
    val activePingMs: Int = -1,
    val uploadSpeedBps: Long = 0L,
    val downloadSpeedBps: Long = 0L,
    val sessionUploadBytes: Long = 0L,
    val sessionDownloadBytes: Long = 0L,
    val connectedSinceMillis: Long = 0L,
    val isTestingPings: Boolean = false
) {
    /**
     * True while an established VPN tunnel is running (including hot-reload/reconnecting/sub-refresh).
     */
    val isTunnelActive: Boolean
        get() = connectionState == ConnectionState.CONNECTED ||
            connectionState == ConnectionState.RECONNECTING ||
            connectionState == ConnectionState.OPTIMIZING ||
            connectionState == ConnectionState.UPDATING_SUB

    /**
     * True whenever tapping the power orb / tile should trigger Disconnect
     * (including mid-CONNECTING so users can ALWAYS cancel an in-flight connection immediately).
     */
    val canDisconnect: Boolean
        get() = isTunnelActive || connectionState == ConnectionState.CONNECTING
}

object VpnRuntimeState {
    private val _snapshot = MutableStateFlow(VpnStatusSnapshot())
    val snapshot: StateFlow<VpnStatusSnapshot> = _snapshot.asStateFlow()

    val current: VpnStatusSnapshot
        get() = _snapshot.value

    fun updateState(state: ConnectionState, errorMessage: String? = null) {
        _snapshot.update { prev ->
            val connectedSince = when {
                state == ConnectionState.CONNECTED && prev.connectedSinceMillis == 0L -> System.currentTimeMillis()
                state == ConnectionState.DISCONNECTED -> 0L
                else -> prev.connectedSinceMillis
            }
            val clearedError = when {
                errorMessage != null -> errorMessage
                state == ConnectionState.CONNECTED || state == ConnectionState.CONNECTING -> null
                else -> prev.errorMessage
            }
            prev.copy(
                connectionState = state,
                errorMessage = clearedError,
                connectedSinceMillis = connectedSince,
                uploadSpeedBps = if (state == ConnectionState.DISCONNECTED) 0L else prev.uploadSpeedBps,
                downloadSpeedBps = if (state == ConnectionState.DISCONNECTED) 0L else prev.downloadSpeedBps
            )
        }
    }

    fun updateDiagnostic(status: DiagnosticStatus, errorMessage: String? = null) {
        _snapshot.update { prev ->
            prev.copy(
                diagnosticStatus = status,
                errorMessage = errorMessage ?: if (status == DiagnosticStatus.NONE) null else prev.errorMessage
            )
        }
    }

    fun updateActiveServer(node: ServerNodeEntity?) {
        _snapshot.update {
            it.copy(
                activeServer = node,
                activePingMs = node?.latencyMs ?: -1
            )
        }
    }

    fun updateActivePing(pingMs: Int) {
        _snapshot.update { it.copy(activePingMs = pingMs) }
    }

    fun updateTraffic(upBps: Long, downBps: Long, totalUp: Long, totalDown: Long) {
        _snapshot.update {
            it.copy(
                uploadSpeedBps = upBps.coerceAtLeast(0L),
                downloadSpeedBps = downBps.coerceAtLeast(0L),
                sessionUploadBytes = totalUp.coerceAtLeast(0L),
                sessionDownloadBytes = totalDown.coerceAtLeast(0L)
            )
        }
    }

    fun setTestingPings(testing: Boolean) {
        _snapshot.update { it.copy(isTestingPings = testing) }
    }

    fun resetDisconnected(
        diagnostic: DiagnosticStatus? = null,
        errorMessage: String? = null
    ) {
        _snapshot.update { prev ->
            prev.copy(
                connectionState = ConnectionState.DISCONNECTED,
                diagnosticStatus = diagnostic ?: if (errorMessage != null) DiagnosticStatus.CONNECTION_FAILED else prev.diagnosticStatus,
                errorMessage = errorMessage,
                activeServer = null,
                activePingMs = -1,
                uploadSpeedBps = 0L,
                downloadSpeedBps = 0L,
                sessionUploadBytes = 0L,
                sessionDownloadBytes = 0L,
                connectedSinceMillis = 0L
            )
        }
    }
}
