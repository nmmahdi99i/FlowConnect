package com.flowconnect.vpn.vpn

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.TrafficStats
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.flowconnect.vpn.FlowConnectApp
import com.flowconnect.vpn.R
import com.flowconnect.vpn.core.AppConfig
import com.flowconnect.vpn.core.LogBus
import com.flowconnect.vpn.data.local.entity.ServerNodeEntity
import com.flowconnect.vpn.data.model.ConnectionState
import com.flowconnect.vpn.data.model.DiagnosticStatus
import com.flowconnect.vpn.data.model.SplitTunnelMode
import com.flowconnect.vpn.data.model.SwitchMode
import com.flowconnect.vpn.data.preferences.UserSettings
import com.flowconnect.vpn.ui.MainActivity
import com.flowconnect.vpn.updater.DirectNetworkClient
import com.flowconnect.vpn.updater.ExactUpdateScheduler
import com.flowconnect.vpn.updater.SubscriptionFallbackManager
import com.flowconnect.vpn.updater.SyncResult
import com.flowconnect.vpn.updater.UpdaterEvents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.util.Locale

class FlowVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.flowconnect.vpn.action.START"
        const val ACTION_DISCONNECT = "com.flowconnect.vpn.action.DISCONNECT"
        const val ACTION_STOP = "com.flowconnect.vpn.action.STOP" // Backward-compatible alias
        const val ACTION_SWITCH_SERVER = "com.flowconnect.vpn.action.SWITCH_SERVER"
        const val ACTION_NEXT_SERVER = "com.flowconnect.vpn.action.NEXT_SERVER"
        const val ACTION_HOT_RELOAD = "com.flowconnect.vpn.action.HOT_RELOAD"
        const val EXTRA_SERVER_ID = "extra_server_id"

        private const val REQ_OPEN_APP = 100
        private const val REQ_NEXT_SERVER = 101
        private const val REQ_DISCONNECT = 102
        private const val SMART_REBALANCE_INTERVAL_MS = 180_000L

        @Volatile
        internal var activeInstance: FlowVpnService? = null
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tunLock = Any()

    private lateinit var directClient: DirectNetworkClient
    private lateinit var subManager: SubscriptionFallbackManager
    private lateinit var delayTester: RealDelayTester
    private lateinit var xrayCore: XrayCoreController
    private lateinit var stateMachine: VpnStateMachine

    @Volatile
    private var tunInterface: ParcelFileDescriptor? = null

    @Volatile
    private var activeNode: ServerNodeEntity? = null

    @Volatile
    private var isForegroundActive = false

    private var watchdogJob: Job? = null
    private var trafficJob: Job? = null
    private var lastRebalanceMillis = 0L

    private val subUpdateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != UpdaterEvents.ACTION_SUBSCRIPTION_UPDATED) return
            val updatedSubId = intent.getLongExtra(UpdaterEvents.EXTRA_SUBSCRIPTION_ID, -1L)
            val forceReload = intent.getBooleanExtra(UpdaterEvents.EXTRA_FORCE_HOT_RELOAD, false)
            if (VpnRuntimeState.current.isTunnelActive) {
                handleSubscriptionUpdatedWhileConnected(updatedSubId, forceReload)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        directClient = DirectNetworkClient(this)
        subManager = SubscriptionFallbackManager(this)
        delayTester = RealDelayTester(this)
        xrayCore = XrayCoreController(
            context = this,
            onProtectSocket = { fd -> protect(fd) },
            onCoreShutdown = {
                LogBus.info("VpnService", "Xray core reported shutdown")
            }
        )

        stateMachine = VpnStateMachine(
            scope = serviceScope,
            connectTimeoutMs = AppConfig.CONNECT_TIMEOUT_MS,
            coreStopTimeoutMs = AppConfig.CORE_STOP_TIMEOUT_MS,
            onStateChanged = { snap ->
                syncSnapshotToRuntime(snap)
            },
            closeTunImmediate = {
                closeTun()
            },
            stopCoreBlocking = {
                xrayCore.stopAsync()
            },
            onConnectedReady = { server, initialPingMs ->
                activeNode = server
                lastRebalanceMillis = System.currentTimeMillis()
                updateNotification(
                    title = server.name,
                    subtitle = if (initialPingMs > 0) {
                        "${getString(R.string.state_connected)} • ${initialPingMs} ms"
                    } else {
                        getString(R.string.state_connected)
                    }
                )
                startLiveWatchdog(stateMachine.currentEpoch())
                startTrafficMonitor(stateMachine.currentEpoch())
            },
            onServiceStopped = {
                activeNode = null
                watchdogJob?.cancel()
                trafficJob?.cancel()
                stopSelfClean()
            }
        )

        ContextCompat.registerReceiver(
            this,
            subUpdateReceiver,
            IntentFilter(UpdaterEvents.ACTION_SUBSCRIPTION_UPDATED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action

        // CRITICAL: Handle DISCONNECT and NEXT_SERVER at the VERY TOP immediately without blocking!
        if (action == ACTION_DISCONNECT || action == ACTION_STOP) {
            LogBus.info("VpnService", "Instant disconnect requested (action=$action)")
            triggerInstantDisconnect()
            return START_NOT_STICKY
        }

        if (action == ACTION_NEXT_SERVER) {
            LogBus.info("VpnService", "Next Server requested")
            switchToNextServer()
            return START_NOT_STICKY
        }

        when (action) {
            ACTION_START -> {
                val requestedId = intent.getLongExtra(EXTRA_SERVER_ID, -1L)
                promoteForeground(getString(R.string.state_connecting), "")
                startConnectFlow(requestedId)
            }
            ACTION_SWITCH_SERVER -> {
                val targetId = intent.getLongExtra(EXTRA_SERVER_ID, -1L)
                if (!isForegroundActive) {
                    promoteForeground(getString(R.string.state_optimizing), "")
                }
                if (targetId > 0L) {
                    switchToServerId(targetId)
                }
            }
            ACTION_HOT_RELOAD -> {
                hotReloadCurrentSettings()
            }
            null -> {
                if (!VpnRuntimeState.current.isTunnelActive) {
                    stopSelfClean()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        LogBus.info("VpnService", "VPN permission revoked by system")
        triggerInstantDisconnect()
        super.onRevoke()
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        runCatching { unregisterReceiver(subUpdateReceiver) }
        watchdogJob?.cancel()
        trafficJob?.cancel()
        closeTun()
        runCatching { xrayCore.stop() }
        cancelVpnNotification()
        VpnRuntimeState.resetDisconnected()
        serviceScope.cancel()
        super.onDestroy()
    }

    /**
     * Guaranteed instant disconnect callable from onStartCommand(), Notification PendingIntent,
     * Quick Settings Tile, OR in-app button — works even mid-CONNECTING with ZERO deadlock!
     */
    fun triggerInstantDisconnect() {
        watchdogJob?.cancel()
        watchdogJob = null
        trafficJob?.cancel()
        trafficJob = null
        activeNode = null
        stateMachine.disconnectNow()
    }

    private fun startConnectFlow(requestedServerId: Long) {
        watchdogJob?.cancel()
        trafficJob?.cancel()

        stateMachine.startConnect { epoch ->
            val db = FlowConnectApp.instance.database
            val prefs = FlowConnectApp.instance.preferences
            val settings = prefs.currentSettings()

            // 1. Verify physical internet before establishing TUN
            if (!directClient.hasPhysicalInternet()) {
                return@startConnect ConnectOutcome.Failed(
                    reason = getString(R.string.diag_no_internet),
                    diagnostic = DiagnosticStatus.NO_PHYSICAL_INTERNET
                )
            }

            // 2. Pick target server INSTANTLY from DB (NEVER run slow multi-node ping sweeps during connect!)
            val targetNode = resolveTargetServerInstant(requestedServerId, settings)
                ?: return@startConnect ConnectOutcome.Failed(
                    reason = getString(R.string.diag_no_servers),
                    diagnostic = DiagnosticStatus.NO_SERVERS
                )

            val selectedSub = db.subscriptionDao().getById(targetNode.subscriptionId)
            if (selectedSub?.isExpired == true) {
                VpnRuntimeState.updateDiagnostic(DiagnosticStatus.SUBSCRIPTION_EXPIRED)
            }

            updateNotification(
                title = targetNode.name,
                subtitle = getString(R.string.state_connecting)
            )

            // 3. Establish Android TUN + start Xray core with duplicated FD ownership
            val started = establishTunAndStartCore(targetNode, settings)
            if (!started) {
                val err = xrayCore.lastStartError ?: "Failed to initialize Xray tunnel"
                return@startConnect ConnectOutcome.Failed(reason = err)
            }

            if (stateMachine.currentEpoch() != epoch) {
                return@startConnect ConnectOutcome.Failed("Cancelled")
            }

            // 4. Verify real end-to-end connectivity within the strict 12s budget
            val pingMs = probeTunnelLatency(timeoutMs = AppConfig.CONNECT_PROBE_TIMEOUT_MS)
            if (stateMachine.currentEpoch() != epoch) {
                return@startConnect ConnectOutcome.Failed("Cancelled")
            }

            if (pingMs <= 0) {
                // If subscription is stale past daily reset, kick off background direct refresh with backoff
                if (selectedSub != null &&
                    selectedSub.autoUpdateEnabled &&
                    !selectedSub.primaryUrl.startsWith("manual://") &&
                    ExactUpdateScheduler.isStaleAfterDailyReset(
                        lastUpdatedMillis = selectedSub.lastUpdatedMillis,
                        resetHour = settings.dailyResetHour,
                        resetMinute = settings.dailyResetMinute
                    )
                ) {
                    FlowConnectApp.instance.autoRefreshManager.triggerRefreshWithBackoff(
                        subscriptionId = selectedSub.id,
                        triggeredByResetOrWatchdog = true
                    )
                }
                return@startConnect ConnectOutcome.Failed(
                    reason = "Server '${targetNode.name}' did not respond (connectivity check failed)"
                )
            }

            // Save active server & latency cleanly
            db.serverNodeDao().updateLatency(targetNode.id, pingMs)
            prefs.setActiveServer(
                serverId = targetNode.id,
                autoBest = settings.autoSelectBestServer && requestedServerId <= 0L
            )

            // If subscription was stale after daily reset, refresh quietly in background AFTER connecting
            if (selectedSub != null &&
                selectedSub.autoUpdateEnabled &&
                !selectedSub.primaryUrl.startsWith("manual://") &&
                ExactUpdateScheduler.isStaleAfterDailyReset(
                    lastUpdatedMillis = selectedSub.lastUpdatedMillis,
                    resetHour = settings.dailyResetHour,
                    resetMinute = settings.dailyResetMinute
                )
            ) {
                FlowConnectApp.instance.autoRefreshManager.triggerRefreshWithBackoff(
                    subscriptionId = selectedSub.id,
                    triggeredByResetOrWatchdog = true
                )
            }

            ConnectOutcome.Connected(
                server = targetNode.copy(latencyMs = pingMs),
                initialPingMs = pingMs
            )
        }
    }

    /**
     * Hot-reloads Xray core onto [newNode] WITHOUT tearing down Android's TUN interface.
     * Uses `ParcelFileDescriptor.dup().detachFd()` so Xray cleanly closes only its duplicate FD
     * while [tunInterface] remains alive with zero VPN drop and zero EBADF/fdsan risk!
     */
    private suspend fun hotSwapToNode(
        newNode: ServerNodeEntity,
        settings: UserSettings,
        expectedEpoch: Long
    ): Boolean {
        if (stateMachine.currentEpoch() != expectedEpoch) return false

        stateMachine.updateTransientState(ConnectionState.OPTIMIZING, expectedEpoch = expectedEpoch)
        updateNotification(
            title = newNode.name,
            subtitle = getString(R.string.state_optimizing)
        )

        val configJson = runCatching {
            XrayConfigGenerator.generate(this, newNode, settings)
        }.getOrElse {
            LogBus.error("VpnService", "Config build failed for ${newNode.name}: ${it.message}")
            return false
        }

        // Stop previous Xray instance cleanly within 2s (closing its dup fd, keeping tunInterface alive)
        withTimeoutOrNull(AppConfig.CORE_STOP_TIMEOUT_MS) {
            xrayCore.stopAsync()
        }

        if (stateMachine.currentEpoch() != expectedEpoch) return false

        var ok = false
        val dupFd = dupTunFdForCore()
        if (dupFd != null) {
            ok = withTimeoutOrNull(6_000L) {
                xrayCore.startAsync(configJson, dupFd)
            } ?: false
        }

        if (!ok && stateMachine.currentEpoch() == expectedEpoch) {
            LogBus.info("VpnService", "Re-establishing TUN interface for ${newNode.name}")
            ok = establishTunAndStartCore(newNode, settings)
        }

        if (ok && stateMachine.currentEpoch() == expectedEpoch) {
            activeNode = newNode
            FlowConnectApp.instance.preferences.setActiveServer(
                serverId = newNode.id,
                autoBest = settings.autoSelectBestServer
            )
            stateMachine.markConnected(newNode, newNode.latencyMs, expectedEpoch)
            updateNotification(
                title = newNode.name,
                subtitle = getString(R.string.state_connected)
            )
            LogBus.info("VpnService", "Hot-swapped tunnel to '${newNode.name}'")
        }
        return ok
    }

    private suspend fun establishTunAndStartCore(
        node: ServerNodeEntity,
        settings: UserSettings
    ): Boolean {
        runCatching { XrayCoreController.ensureCoreEnvInitialized(this) }
            .onFailure {
                LogBus.error("VpnService", "Failed to init Xray core env: ${it.message}")
                return false
            }

        val configJson = runCatching {
            XrayConfigGenerator.generate(this, node, settings)
        }.getOrElse {
            LogBus.error("VpnService", "Failed to build Xray JSON for '${node.name}': ${it.message}")
            return false
        }

        // Stop any prior Xray instance cleanly and tear down old TUN
        withTimeoutOrNull(AppConfig.CORE_STOP_TIMEOUT_MS) {
            xrayCore.stopAsync()
        }
        closeTun()

        val builder = Builder()
            .setSession(AppConfig.APP_NAME)
            .setMtu(AppConfig.TUN_MTU)
            .addAddress(AppConfig.TUN_ADDRESS_IPV4, 30)
            .addDnsServer(AppConfig.TUN_DNS_IPV4)
            .addRoute("0.0.0.0", 0)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        applySplitTunneling(builder, settings)

        val established = runCatching { builder.establish() }.getOrElse {
            LogBus.error("VpnService", "VpnService.Builder.establish() threw: ${it.message}")
            null
        }
        if (established == null) {
            LogBus.error("VpnService", "VpnService.Builder.establish() returned null (VPN permission missing?)")
            return false
        }

        synchronized(tunLock) {
            tunInterface = established
        }

        val dupFd = dupTunFdForCore()
        if (dupFd == null) {
            closeTun()
            return false
        }

        val coreStarted = xrayCore.startAsync(configJson, dupFd)
        if (!coreStarted) {
            LogBus.error("VpnService", "Xray core failed to start: ${xrayCore.lastStartError ?: "unknown error"}")
            closeTun()
            return false
        }
        return true
    }

    /**
     * Duplicates the TUN ParcelFileDescriptor and detaches the duplicate fd for Xray's exclusive ownership.
     * Prevents EBADF on hot-reload and Android 10+ fdsan double-close aborts.
     */
    private fun dupTunFdForCore(): Int? {
        val pfd = synchronized(tunLock) { tunInterface } ?: return null
        return runCatching {
            ParcelFileDescriptor.dup(pfd.fileDescriptor).detachFd()
        }.onFailure {
            LogBus.error("VpnService", "Failed to duplicate TUN fd: ${it.message}")
        }.getOrNull()
    }

    private fun applySplitTunneling(builder: Builder, settings: UserSettings) {
        when (settings.splitTunnelMode) {
            SplitTunnelMode.DISABLED -> {
                // ALWAYS disallow FlowConnect itself to prevent VPN routing loops
                runCatching { builder.addDisallowedApplication(packageName) }
            }
            SplitTunnelMode.BYPASS_LIST -> {
                runCatching { builder.addDisallowedApplication(packageName) }
                settings.splitTunnelPackages.forEach { pkg ->
                    if (pkg != packageName) {
                        runCatching { builder.addDisallowedApplication(pkg) }
                    }
                }
            }
            SplitTunnelMode.ONLY_LIST -> {
                val allowed = settings.splitTunnelPackages.filter { it != packageName }
                if (allowed.isEmpty()) {
                    runCatching { builder.addDisallowedApplication(packageName) }
                } else {
                    allowed.forEach { pkg ->
                        runCatching { builder.addAllowedApplication(pkg) }
                    }
                }
            }
        }
    }

    private fun switchToServerId(serverId: Long) {
        if (!VpnRuntimeState.current.isTunnelActive) {
            startConnectFlow(serverId)
            return
        }
        stateMachine.launchTunnelOperation(ConnectionState.OPTIMIZING) { epoch ->
            val db = FlowConnectApp.instance.database
            val node = db.serverNodeDao().getById(serverId) ?: return@launchTunnelOperation
            val settings = FlowConnectApp.instance.preferences.currentSettings()
            val ok = hotSwapToNode(node, settings, epoch)
            if (!ok && stateMachine.currentEpoch() == epoch) {
                activeNode?.let { stateMachine.markConnected(it, it.latencyMs, epoch) }
            }
        }
    }

    private fun switchToNextServer() {
        if (!VpnRuntimeState.current.isTunnelActive) return
        stateMachine.launchTunnelOperation(ConnectionState.OPTIMIZING) { epoch ->
            val current = activeNode ?: return@launchTunnelOperation
            val db = FlowConnectApp.instance.database
            val nodes = db.serverNodeDao().getBySubscription(current.subscriptionId)
            val next = AutoSwitchEngine.pickNextNode(nodes, current.id) ?: return@launchTunnelOperation
            val settings = FlowConnectApp.instance.preferences.currentSettings()
            if (next.id != current.id) {
                val ok = hotSwapToNode(next, settings, epoch)
                if (!ok && stateMachine.currentEpoch() == epoch) {
                    stateMachine.markConnected(current, current.latencyMs, epoch)
                }
            } else if (stateMachine.currentEpoch() == epoch) {
                stateMachine.markConnected(current, current.latencyMs, epoch)
            }
        }
    }

    private fun hotReloadCurrentSettings() {
        if (!VpnRuntimeState.current.isTunnelActive) return
        stateMachine.launchTunnelOperation(ConnectionState.RECONNECTING) { epoch ->
            val node = activeNode ?: return@launchTunnelOperation
            val settings = FlowConnectApp.instance.preferences.currentSettings()
            updateNotification(node.name, getString(R.string.state_reconnecting))
            val ok = establishTunAndStartCore(node, settings)
            if (stateMachine.currentEpoch() != epoch) return@launchTunnelOperation
            if (ok) {
                stateMachine.markConnected(node, node.latencyMs, epoch)
                updateNotification(node.name, getString(R.string.state_connected))
            } else {
                triggerInstantDisconnect()
            }
        }
    }

    /**
     * Live Watchdog:
     * Continuously monitors real connectivity through the running Xray tunnel.
     * On dead tunnel (e.g. 04:30 AM daily server rotation):
     * 1. Verifies physical internet is up (distinguishes ISP outage from dead VPN).
     * 2. Directly fetches fresh subscription over physical network (Socket + DNS bypass).
     * 3. On failure, hands off cleanly to SubscriptionAutoRefreshManager's exact
     *    10 -> 20 -> 40 -> 80 -> 160 -> 320 -> 300s cooldown -> 10... backoff engine!
     * 4. On success, tests fresh servers and seamlessly Hot-Reloads Xray without disconnecting!
     */
    private fun startLiveWatchdog(epoch: Long) {
        watchdogJob?.cancel()
        watchdogJob = serviceScope.launch {
            var consecutiveFailures = 0

            while (isActive && stateMachine.currentEpoch() == epoch && VpnRuntimeState.current.isTunnelActive) {
                delay(AppConfig.WATCHDOG_INTERVAL_MS)
                if (stateMachine.currentEpoch() != epoch || !VpnRuntimeState.current.isTunnelActive) break

                val tunnelPing = probeTunnelLatency(timeoutMs = 5_000L)
                if (stateMachine.currentEpoch() != epoch) break

                if (tunnelPing > 0) {
                    consecutiveFailures = 0
                    VpnRuntimeState.updateActivePing(tunnelPing)
                    VpnRuntimeState.updateDiagnostic(DiagnosticStatus.NONE)
                    activeNode?.let {
                        FlowConnectApp.instance.database.serverNodeDao().updateLatency(it.id, tunnelPing)
                    }

                    // Periodic Smart Switch check for AUTO_FASTEST mode
                    val settings = FlowConnectApp.instance.preferences.currentSettings()
                    val now = System.currentTimeMillis()
                    if (settings.switchMode == SwitchMode.AUTO_FASTEST &&
                        (now - lastRebalanceMillis) >= SMART_REBALANCE_INTERVAL_MS
                    ) {
                        lastRebalanceMillis = now
                        maybeRebalanceFastest(settings, epoch)
                    }
                } else {
                    consecutiveFailures++
                    LogBus.error(
                        "Watchdog",
                        "Tunnel health probe failed ($consecutiveFailures/${AppConfig.WATCHDOG_FAILURE_THRESHOLD})"
                    )

                    if (consecutiveFailures >= AppConfig.WATCHDOG_FAILURE_THRESHOLD) {
                        consecutiveFailures = 0
                        handleDeadTunnelRecovery(epoch)
                    }
                }
            }
        }
    }

    private suspend fun handleDeadTunnelRecovery(epoch: Long) {
        if (stateMachine.currentEpoch() != epoch || !VpnRuntimeState.current.isTunnelActive) return

        val physicalOnline = directClient.probePhysicalInternet()
        if (stateMachine.currentEpoch() != epoch) return

        if (!physicalOnline) {
            LogBus.info("Watchdog", "Physical internet is offline — pausing server failover")
            VpnRuntimeState.updateDiagnostic(DiagnosticStatus.NO_PHYSICAL_INTERNET)
            return
        }

        val db = FlowConnectApp.instance.database
        val prefs = FlowConnectApp.instance.preferences
        val settings = prefs.currentSettings()
        val current = activeNode
        val subId = current?.subscriptionId
            ?: db.subscriptionDao().getSelected()?.id
            ?: return

        // Step 1: Refresh subscription DIRECTLY over physical network (bypasses dead tunnel!)
        stateMachine.updateTransientState(
            state = ConnectionState.UPDATING_SUB,
            diagnostic = DiagnosticStatus.TUNNEL_RESET_REFRESHING,
            expectedEpoch = epoch
        )
        updateNotification(
            title = getString(R.string.app_name),
            subtitle = getString(R.string.state_updating_sub)
        )

        val sub = db.subscriptionDao().getById(subId)
        if (sub != null && sub.autoUpdateEnabled && !sub.primaryUrl.startsWith("manual://")) {
            when (val syncRes = subManager.syncSubscription(subId, triggeredByResetOrWatchdog = true)) {
                is SyncResult.Success -> {
                    if (syncRes.subscription.isExpired) {
                        VpnRuntimeState.updateDiagnostic(DiagnosticStatus.SUBSCRIPTION_EXPIRED)
                    }
                }
                is SyncResult.Failure -> {
                    // Hand off immediately to exact 10 -> 20 -> 40 -> 80 -> 160 -> 320 -> 300s -> 10... retry loop!
                    FlowConnectApp.instance.autoRefreshManager.scheduleRetryAfterInitialFailure(
                        subscriptionId = subId,
                        initialError = syncRes.reason,
                        triggeredByResetOrWatchdog = true
                    )
                }
            }
        }

        if (stateMachine.currentEpoch() != epoch) return

        // Step 2: Re-test available nodes and hot-reload onto best healthy replacement
        stateMachine.updateTransientState(ConnectionState.RECONNECTING, expectedEpoch = epoch)
        val testedNodes = delayTester.testSubscriptionNodes(subId, settings)
        if (stateMachine.currentEpoch() != epoch) return

        val decision = AutoSwitchEngine.evaluate(
            nodes = testedNodes,
            currentNodeId = current?.id ?: -1L,
            mode = if (settings.switchMode == SwitchMode.MANUAL_LOCK) SwitchMode.FAILOVER_ONLY else settings.switchMode,
            forceFailover = true
        )

        val target = decision.targetNode
        if (target != null && target.isHealthy) {
            val swapped = hotSwapToNode(target, settings, epoch)
            if (!swapped && stateMachine.currentEpoch() == epoch) {
                LogBus.error("Watchdog", "Hot-swap failed during dead-tunnel recovery")
                stateMachine.updateTransientState(ConnectionState.RECONNECTING, expectedEpoch = epoch)
            }
        } else if (stateMachine.currentEpoch() == epoch) {
            LogBus.error("Watchdog", "No healthy server yet — awaiting auto-refresh retry cycle")
            stateMachine.updateTransientState(
                state = ConnectionState.RECONNECTING,
                diagnostic = DiagnosticStatus.TUNNEL_RESET_REFRESHING,
                expectedEpoch = epoch
            )
        }
    }

    private fun handleSubscriptionUpdatedWhileConnected(
        updatedSubId: Long,
        forceReload: Boolean
    ) {
        stateMachine.launchTunnelOperation { epoch ->
            val current = activeNode ?: return@launchTunnelOperation
            if (updatedSubId != current.subscriptionId) return@launchTunnelOperation

            val db = FlowConnectApp.instance.database
            val settings = FlowConnectApp.instance.preferences.currentSettings()
            val freshNodes = db.serverNodeDao().getBySubscription(updatedSubId)
            if (freshNodes.isEmpty()) return@launchTunnelOperation

            val stillExists = freshNodes.any { it.rawUri == current.rawUri }
            val tunnelHealthy = if (stillExists && !forceReload) {
                probeTunnelLatency(timeoutMs = 3_500L) > 0
            } else {
                false
            }

            if (stateMachine.currentEpoch() != epoch) return@launchTunnelOperation

            if (!stillExists || !tunnelHealthy || forceReload) {
                LogBus.info("VpnService", "Subscription refreshed while connected — evaluating seamless hot-reload")
                val tested = delayTester.testSubscriptionNodes(updatedSubId, settings)
                if (stateMachine.currentEpoch() != epoch) return@launchTunnelOperation

                val decision = AutoSwitchEngine.evaluate(
                    nodes = tested,
                    currentNodeId = current.id,
                    mode = if (!stillExists || !tunnelHealthy) SwitchMode.AUTO_FASTEST else settings.switchMode,
                    forceFailover = !stillExists || !tunnelHealthy
                )
                if (decision.shouldSwitch && decision.targetNode != null) {
                    hotSwapToNode(decision.targetNode, settings, epoch)
                }
            }
        }
    }

    private suspend fun maybeRebalanceFastest(settings: UserSettings, epoch: Long) {
        val current = activeNode ?: return
        val tested = delayTester.testSubscriptionNodes(current.subscriptionId, settings)
        if (stateMachine.currentEpoch() != epoch) return

        val decision = AutoSwitchEngine.evaluate(
            nodes = tested,
            currentNodeId = current.id,
            mode = SwitchMode.AUTO_FASTEST,
            forceFailover = false
        )
        if (decision.shouldSwitch && decision.targetNode != null) {
            hotSwapToNode(decision.targetNode, settings, epoch)
        }
    }

    /**
     * Races primary & fallback 204 health URLs in parallel through the active Xray instance
     * (bounded cleanly by [timeoutMs] so it NEVER blocks Connect or Disconnect).
     */
    private suspend fun probeTunnelLatency(timeoutMs: Long = AppConfig.CONNECT_PROBE_TIMEOUT_MS): Int =
        withContext(Dispatchers.IO) {
            val nativeMs = withTimeoutOrNull(timeoutMs) {
                coroutineScope {
                    val primary = async { xrayCore.measureActiveDelayAsync(AppConfig.HEALTH_CHECK_URL) }
                    val fallback = async { xrayCore.measureActiveDelayAsync(AppConfig.FALLBACK_HEALTH_CHECK_URL) }

                    val first = select<Int> {
                        primary.onAwait { it }
                        fallback.onAwait { it }
                    }
                    if (first > 0) {
                        primary.cancel()
                        fallback.cancel()
                        return@coroutineScope first
                    }
                    val second = if (primary.isCompleted) fallback.await() else primary.await()
                    if (second > 0) second else -1
                }
            } ?: -1

            if (nativeMs > 0) return@withContext nativeMs

            // Fallback: quick HTTP 204 via local Xray HTTP inbound (127.0.0.1:10809)
            val remainingSec = ((timeoutMs / 1000L).coerceIn(2L, 4L))
            val proxyClient = directClient.buildLocalProxyClient(
                connectTimeoutSec = remainingSec,
                readTimeoutSec = remainingSec
            )
            for (url in listOf(AppConfig.HEALTH_CHECK_URL, AppConfig.FALLBACK_HEALTH_CHECK_URL)) {
                try {
                    val start = SystemClock.elapsedRealtime()
                    val req = Request.Builder().url(url).get().build()
                    proxyClient.newCall(req).execute().use { resp ->
                        if (resp.code in 200..399) {
                            return@withContext (SystemClock.elapsedRealtime() - start).toInt().coerceAtLeast(1)
                        }
                    }
                } catch (_: Throwable) {
                    // Try fallback
                }
            }
            -1
        }

    private fun startTrafficMonitor(epoch: Long) {
        trafficJob?.cancel()
        trafficJob = serviceScope.launch {
            var prevRx = TrafficStats.getTotalRxBytes().coerceAtLeast(0L)
            var prevTx = TrafficStats.getTotalTxBytes().coerceAtLeast(0L)
            var totalRx = 0L
            var totalTx = 0L

            while (isActive && stateMachine.currentEpoch() == epoch && VpnRuntimeState.current.isTunnelActive) {
                delay(1000L)
                if (stateMachine.currentEpoch() != epoch) break

                val coreDown = xrayCore.queryStats("proxy", "downlink")
                val coreUp = xrayCore.queryStats("proxy", "uplink")

                val downBps: Long
                val upBps: Long

                if (coreDown > 0L || coreUp > 0L) {
                    downBps = coreDown
                    upBps = coreUp
                } else {
                    val curRx = TrafficStats.getTotalRxBytes().coerceAtLeast(0L)
                    val curTx = TrafficStats.getTotalTxBytes().coerceAtLeast(0L)
                    downBps = (curRx - prevRx).coerceAtLeast(0L)
                    upBps = (curTx - prevTx).coerceAtLeast(0L)
                    prevRx = curRx
                    prevTx = curTx
                }

                totalRx += downBps
                totalTx += upBps
                VpnRuntimeState.updateTraffic(upBps, downBps, totalTx, totalRx)

                activeNode?.let { node ->
                    if (VpnRuntimeState.current.connectionState == ConnectionState.CONNECTED) {
                        updateNotification(
                            title = node.name,
                            subtitle = "↓ ${formatSpeed(downBps)}   ↑ ${formatSpeed(upBps)}"
                        )
                    }
                }
            }
        }
    }

    /**
     * Instant server resolution from Room (zero network I/O, zero multi-node ping sweeps!).
     */
    private suspend fun resolveTargetServerInstant(
        requestedServerId: Long,
        settings: UserSettings
    ): ServerNodeEntity? {
        val db = FlowConnectApp.instance.database
        val nodeDao = db.serverNodeDao()

        if (requestedServerId > 0L) {
            nodeDao.getById(requestedServerId)?.let { return it }
        }

        val sub = db.subscriptionDao().getSelected() ?: db.subscriptionDao().getAll().firstOrNull()
        val nodes = if (sub != null) nodeDao.getBySubscription(sub.id) else nodeDao.getAll()
        if (nodes.isEmpty()) return null

        if (!settings.autoSelectBestServer && settings.activeServerId > 0L) {
            nodes.firstOrNull { it.id == settings.activeServerId }?.let { return it }
        }

        val nonDummy = nodes.filterNot { XrayConfigGenerator.isDummyInfoNode(it) }.ifEmpty { nodes }
        val eligible = nonDummy.filter { XrayConfigGenerator.isUsableProxyNode(it) }.ifEmpty { nonDummy }

        return eligible.filter { it.isHealthy }.minByOrNull { it.latencyMs }
            ?: eligible.firstOrNull { it.latencyMs == ServerNodeEntity.LATENCY_UNTESTED }
            ?: eligible.firstOrNull()
    }

    private fun syncSnapshotToRuntime(snap: VpnStatusSnapshot) {
        when (snap.connectionState) {
            ConnectionState.DISCONNECTED -> {
                VpnRuntimeState.resetDisconnected(
                    diagnostic = snap.diagnosticStatus,
                    errorMessage = snap.errorMessage
                )
            }
            else -> {
                VpnRuntimeState.updateState(snap.connectionState, snap.errorMessage)
                VpnRuntimeState.updateDiagnostic(snap.diagnosticStatus, snap.errorMessage)
                if (snap.activeServer != null) {
                    VpnRuntimeState.updateActiveServer(snap.activeServer)
                }
                if (snap.activePingMs > 0) {
                    VpnRuntimeState.updateActivePing(snap.activePingMs)
                }
            }
        }
    }

    private fun closeTun() {
        val pfd = synchronized(tunLock) {
            tunInterface.also { tunInterface = null }
        }
        runCatching { pfd?.close() }
    }

    private fun stopSelfClean() {
        isForegroundActive = false
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        cancelVpnNotification()
        stopSelf()
    }

    private fun cancelVpnNotification() {
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancel(AppConfig.NOTIF_VPN_ID)
        }
    }

    private fun promoteForeground(title: String, subtitle: String) {
        val notification = buildNotification(title, subtitle)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    AppConfig.NOTIF_VPN_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(AppConfig.NOTIF_VPN_ID, notification)
            }
            isForegroundActive = true
        }.onFailure {
            LogBus.error("VpnService", "startForeground warning: ${it.message}")
        }
    }

    private fun updateNotification(title: String, subtitle: String) {
        if (!isForegroundActive) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            manager.notify(AppConfig.NOTIF_VPN_ID, buildNotification(title, subtitle))
        }
    }

    private fun buildNotification(title: String, subtitle: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            REQ_OPEN_APP,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val nextServerPending = PendingIntent.getService(
            this,
            REQ_NEXT_SERVER,
            Intent(this, FlowVpnService::class.java).setAction(ACTION_NEXT_SERVER),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val disconnectPending = PendingIntent.getService(
            this,
            REQ_DISCONNECT,
            Intent(this, FlowVpnService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, AppConfig.CHANNEL_VPN_ID)
            .setSmallIcon(R.drawable.ic_vpn_tile)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openAppIntent)
            .addAction(0, getString(R.string.notif_action_next_server), nextServerPending)
            .addAction(0, getString(R.string.notif_action_disconnect), disconnectPending)
            .build()
    }

    private fun formatSpeed(bytesPerSec: Long): String {
        val kb = bytesPerSec / 1024.0
        val mb = kb / 1024.0
        return when {
            mb >= 1.0 -> String.format(Locale.US, "%.1f MB/s", mb)
            kb >= 1.0 -> String.format(Locale.US, "%.0f KB/s", kb)
            else -> "$bytesPerSec B/s"
        }
    }
}
