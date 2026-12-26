package com.flowconnect.vpn.vpn

import com.flowconnect.vpn.core.AppConfig
import com.flowconnect.vpn.core.LogBus
import com.flowconnect.vpn.data.local.entity.ServerNodeEntity
import com.flowconnect.vpn.data.model.ConnectionState
import com.flowconnect.vpn.data.model.DiagnosticStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * Result of a single connect attempt inside [VpnStateMachine].
 */
sealed class ConnectOutcome {
    data class Connected(val server: ServerNodeEntity, val initialPingMs: Int) : ConnectOutcome()
    data class Failed(
        val reason: String,
        val diagnostic: DiagnosticStatus = DiagnosticStatus.CONNECTION_FAILED
    ) : ConnectOutcome()
}

/**
 * Pure-Kotlin, zero-deadlock, interruptible VPN State Machine.
 *
 * Architectural guarantees:
 * 1. ZERO mutex held across connect/disconnect — [disconnectNow] NEVER waits on [connectJob].
 * 2. Strict connect timeout (default 12 seconds): if TUN + Xray + connectivity check does not
 *    complete in time, [connectJob] is cancelled, TUN & core are torn down cleanly, exact error
 *    is logged, and state returns to [ConnectionState.DISCONNECTED].
 * 3. Instant Disconnect from ANY state (including mid-CONNECTING, RECONNECTING, OPTIMIZING):
 *    increments [epoch], cancels [connectJob] and any active operation immediately, closes TUN fd,
 *    stops Xray core inside a strict 2-second timeout, invokes [onServiceStopped], and transitions
 *    to [ConnectionState.DISCONNECTED].
 * 4. Monotonic [epoch] prevents stale async callbacks from overwriting a newer state transition.
 */
class VpnStateMachine(
    private val scope: CoroutineScope,
    private val connectTimeoutMs: Long = AppConfig.CONNECT_TIMEOUT_MS,
    private val coreStopTimeoutMs: Long = AppConfig.CORE_STOP_TIMEOUT_MS,
    private val onStateChanged: (VpnStatusSnapshot) -> Unit = {},
    private val closeTunImmediate: () -> Unit,
    private val stopCoreBlocking: suspend () -> Unit,
    private val onConnectedReady: (ServerNodeEntity, Int) -> Unit = { _, _ -> },
    private val onServiceStopped: () -> Unit = {}
) {
    private val _state = MutableStateFlow(VpnStatusSnapshot())
    val state: StateFlow<VpnStatusSnapshot> = _state.asStateFlow()

    private val epoch = AtomicLong(0L)
    private val jobLock = Any()

    @Volatile
    private var connectJob: Job? = null

    @Volatile
    private var operationJob: Job? = null

    @Volatile
    private var disconnectJob: Job? = null

    fun currentEpoch(): Long = epoch.get()

    fun currentSnapshot(): VpnStatusSnapshot = _state.value

    private fun updateSnapshot(transform: (VpnStatusSnapshot) -> VpnStatusSnapshot) {
        val next = _state.updateAndGet(transform)
        onStateChanged(next)
    }

    /**
     * Starts a fresh connection inside a cancellable [connectJob] guarded by [connectTimeoutMs].
     * Cancels any previous connect or switch operation without blocking.
     */
    fun startConnect(
        connectBlock: suspend (epochToken: Long) -> ConnectOutcome
    ): Job {
        val myEpoch = epoch.incrementAndGet()

        synchronized(jobLock) {
            connectJob?.cancel()
            operationJob?.cancel()
            disconnectJob?.cancel()
        }

        updateSnapshot { prev ->
            prev.copy(
                connectionState = ConnectionState.CONNECTING,
                diagnosticStatus = DiagnosticStatus.NONE,
                errorMessage = null
            )
        }

        val job = scope.launch {
            try {
                val outcome = withTimeout(connectTimeoutMs) {
                    connectBlock(myEpoch)
                }

                // Ignore stale result if disconnect or a newer connect already preempted us
                if (epoch.get() != myEpoch) return@launch

                when (outcome) {
                    is ConnectOutcome.Connected -> {
                        updateSnapshot { prev ->
                            prev.copy(
                                connectionState = ConnectionState.CONNECTED,
                                diagnosticStatus = DiagnosticStatus.NONE,
                                errorMessage = null,
                                activeServer = outcome.server,
                                activePingMs = outcome.initialPingMs,
                                connectedSinceMillis = if (prev.connectedSinceMillis > 0L) {
                                    prev.connectedSinceMillis
                                } else {
                                    System.currentTimeMillis()
                                }
                            )
                        }
                        onConnectedReady(outcome.server, outcome.initialPingMs)
                    }
                    is ConnectOutcome.Failed -> {
                        LogBus.error("VpnStateMachine", "Connect failed: ${outcome.reason}")
                        teardownAfterFailure(
                            expectedEpoch = myEpoch,
                            diagnostic = outcome.diagnostic,
                            reason = outcome.reason
                        )
                    }
                }
            } catch (e: TimeoutCancellationException) {
                if (epoch.get() != myEpoch) return@launch
                val secs = (connectTimeoutMs / 1000L).coerceAtLeast(1L)
                val msg = "Connection timed out after ${secs}s"
                LogBus.error("VpnStateMachine", msg)
                teardownAfterFailure(
                    expectedEpoch = myEpoch,
                    diagnostic = DiagnosticStatus.CONNECTION_FAILED,
                    reason = msg
                )
            } catch (_: CancellationException) {
                // Cancelled cleanly by disconnectNow() or a newer startConnect()
            } catch (t: Throwable) {
                if (epoch.get() != myEpoch) return@launch
                val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                LogBus.error("VpnStateMachine", "Unexpected connect error: $msg")
                teardownAfterFailure(
                    expectedEpoch = myEpoch,
                    diagnostic = DiagnosticStatus.CONNECTION_FAILED,
                    reason = msg
                )
            }
        }

        synchronized(jobLock) {
            connectJob = job
        }
        return job
    }

    /**
     * Runs an active-tunnel operation (hot-swap, switch server, recovery) that is immediately
     * cancellable by [disconnectNow] without any deadlock.
     */
    fun launchTunnelOperation(
        transientState: ConnectionState? = null,
        block: suspend (epochToken: Long) -> Unit
    ): Job {
        val myEpoch = epoch.get()
        if (transientState != null) {
            updateSnapshot { it.copy(connectionState = transientState) }
        }
        val job = scope.launch {
            try {
                block(myEpoch)
            } catch (_: CancellationException) {
                // Cancelled cleanly by disconnect or newer operation
            } catch (t: Throwable) {
                LogBus.error("VpnStateMachine", "Tunnel operation error: ${t.message}")
            }
        }
        synchronized(jobLock) {
            operationJob?.cancel()
            operationJob = job
        }
        return job
    }

    /**
     * Guaranteed instant disconnect from ANY state (including mid-CONNECTING).
     * Never blocks on any mutex held by [connectJob] or [operationJob].
     */
    fun disconnectNow(
        diagnostic: DiagnosticStatus = DiagnosticStatus.NONE,
        errorMessage: String? = null
    ): Job {
        val myEpoch = epoch.incrementAndGet()

        // Step 1: Cancel all active connect/switch jobs IMMEDIATELY (zero lock wait!)
        synchronized(jobLock) {
            connectJob?.cancel()
            connectJob = null
            operationJob?.cancel()
            operationJob = null
        }

        // Step 2: Reflect DISCONNECTING immediately so UI responds on the very first frame
        updateSnapshot { prev ->
            prev.copy(
                connectionState = ConnectionState.DISCONNECTING
            )
        }

        // Step 3: Force-close TUN fd right away (immediately unblocks native TUN readers)
        runCatching { closeTunImmediate() }

        // Step 4: Bounded 2-second core stop -> stopForeground + stopSelf -> DISCONNECTED
        val job = scope.launch {
            withContext(NonCancellable) {
                val stoppedInTime = withTimeoutOrNull(coreStopTimeoutMs) {
                    runCatching { stopCoreBlocking() }
                    true
                }
                if (stoppedInTime == null) {
                    LogBus.error("VpnStateMachine", "Xray core stop exceeded ${coreStopTimeoutMs}ms — forcing disconnect")
                }
                // Ensure TUN is definitely closed
                runCatching { closeTunImmediate() }

                // Only finalize to DISCONNECTED if no newer startConnect() superseded us
                if (epoch.get() == myEpoch) {
                    updateSnapshot { prev ->
                        prev.copy(
                            connectionState = ConnectionState.DISCONNECTED,
                            diagnosticStatus = diagnostic,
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
                    runCatching { onServiceStopped() }
                }
            }
        }

        synchronized(jobLock) {
            disconnectJob = job
        }
        return job
    }

    fun markConnected(server: ServerNodeEntity, pingMs: Int = server.latencyMs, expectedEpoch: Long = epoch.get()) {
        if (epoch.get() != expectedEpoch) return
        updateSnapshot { prev ->
            prev.copy(
                connectionState = ConnectionState.CONNECTED,
                diagnosticStatus = DiagnosticStatus.NONE,
                errorMessage = null,
                activeServer = server,
                activePingMs = if (pingMs > 0) pingMs else prev.activePingMs,
                connectedSinceMillis = if (prev.connectedSinceMillis > 0L) prev.connectedSinceMillis else System.currentTimeMillis()
            )
        }
    }

    fun updateTransientState(
        state: ConnectionState,
        diagnostic: DiagnosticStatus? = null,
        errorMessage: String? = null,
        expectedEpoch: Long = epoch.get()
    ) {
        if (epoch.get() != expectedEpoch) return
        updateSnapshot { prev ->
            prev.copy(
                connectionState = state,
                diagnosticStatus = diagnostic ?: prev.diagnosticStatus,
                errorMessage = errorMessage ?: prev.errorMessage
            )
        }
    }

    private suspend fun teardownAfterFailure(
        expectedEpoch: Long,
        diagnostic: DiagnosticStatus,
        reason: String
    ) {
        withContext(NonCancellable) {
            runCatching { closeTunImmediate() }
            withTimeoutOrNull(coreStopTimeoutMs) {
                runCatching { stopCoreBlocking() }
            }
            if (epoch.get() == expectedEpoch) {
                updateSnapshot { prev ->
                    prev.copy(
                        connectionState = ConnectionState.DISCONNECTED,
                        diagnosticStatus = diagnostic,
                        errorMessage = reason,
                        activeServer = null,
                        activePingMs = -1,
                        uploadSpeedBps = 0L,
                        downloadSpeedBps = 0L,
                        sessionUploadBytes = 0L,
                        sessionDownloadBytes = 0L,
                        connectedSinceMillis = 0L
                    )
                }
                runCatching { onServiceStopped() }
            }
        }
    }
}
