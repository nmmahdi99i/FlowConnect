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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.util.Locale

class FlowVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.flowconnect.vpn.action.START"
        const val ACTION_STOP = "com.flowconnect.vpn.action.STOP"
        const val ACTION_SWITCH_SERVER = "com.flowconnect.vpn.action.SWITCH_SERVER"
        const val ACTION_NEXT_SERVER = "com.flowconnect.vpn.action.NEXT_SERVER"
        const val ACTION_HOT_RELOAD = "com.flowconnect.vpn.action.HOT_RELOAD"
        const val EXTRA_SERVER_ID = "extra_server_id"

        private const val SMART_REBALANCE_INTERVAL_MS = 180_000L
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val coreMutex = Mutex()

    private lateinit var directClient: DirectNetworkClient
    private lateinit var subManager: SubscriptionFallbackManager
    private lateinit var delayTester: RealDelayTester
    private lateinit var xrayCore: XrayCoreController

    private var tunInterface: ParcelFileDescriptor? = null
    private var activeNode: ServerNodeEntity? = null

    private var watchdogJob: Job? = null
    private var trafficJob: Job? = null
    private var lastRebalanceMillis = 0L

    private val subUpdateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != UpdaterEvents.ACTION_SUBSCRIPTION_UPDATED) return
            val updatedSubId = intent.getLongExtra(UpdaterEvents.EXTRA_SUBSCRIPTION_ID, -1L)
            val forceReload = intent.getBooleanExtra(UpdaterEvents.EXTRA_FORCE_HOT_RELOAD, false)
            if (VpnRuntimeState.current.isTunnelActive) {
                serviceScope.launch {
                    handleSubscriptionUpdatedWhileConnected(updatedSubId, forceReload)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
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

        ContextCompat.registerReceiver(
            this,
            subUpdateReceiver,
            IntentFilter(UpdaterEvents.ACTION_SUBSCRIPTION_UPDATED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val requestedId = intent.getLongExtra(EXTRA_SERVER_ID, -1L)
                promoteForeground(getString(R.string.state_connecting), "")
                serviceScope.launch { connectFlow(requestedId) }
            }
            ACTION_SWITCH_SERVER -> {
                val targetId = intent.getLongExtra(EXTRA_SERVER_ID, -1L)
                if (targetId > 0L) {
                    serviceScope.launch { switchToServerId(targetId) }
                }
            }
            ACTION_NEXT_SERVER -> {
                serviceScope.launch { switchToNextServer() }
            }
            ACTION_HOT_RELOAD -> {
                serviceScope.launch { hotReloadCurrentSettings() }
            }
            ACTION_STOP -> {
                serviceScope.launch { disconnectFlow() }
            }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        serviceScope.launch { disconnectFlow() }
        super.onRevoke()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(subUpdateReceiver) }
        watchdogJob?.cancel()
        trafficJob?.cancel()
        xrayCore.stop()
        closeTun()
        VpnRuntimeState.resetDisconnected()
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun connectFlow(requestedServerId: Long) = coreMutex.withLock {
        val db = FlowConnectApp.instance.database
        val prefs = FlowConnectApp.instance.preferences
        val settings = prefs.currentSettings()

        VpnRuntimeState.updateState(ConnectionState.CONNECTING)
        VpnRuntimeState.updateDiagnostic(DiagnosticStatus.NONE)

        // 1. Check physical internet first so we never blame VPN when ISP is offline
        if (!directClient.hasPhysicalInternet()) {
            VpnRuntimeState.updateDiagnostic(DiagnosticStatus.NO_PHYSICAL_INTERNET)
            VpnRuntimeState.resetDisconnected()
            stopSelfClean()
            return
        }

        // 2. Ensure subscription is fresh if today's daily reset window already passed
        val selectedSub = db.subscriptionDao().getSelected() ?: db.subscriptionDao().getAll().firstOrNull()
        if (selectedSub != null && selectedSub.autoUpdateEnabled && !selectedSub.primaryUrl.startsWith("manual://")) {
            val isStale = ExactUpdateScheduler.isStaleAfterDailyReset(
                lastUpdatedMillis = selectedSub.lastUpdatedMillis,
                resetHour = settings.dailyResetHour,
                resetMinute = settings.dailyResetMinute
            )
            if (isStale) {
                VpnRuntimeState.updateState(ConnectionState.UPDATING_SUB)
                updateNotification(getString(R.string.state_updating_sub), "")
                subManager.syncSubscription(selectedSub.id, triggeredByResetOrWatchdog = true)
            }
        }

        val refreshedSub = selectedSub?.let { db.subscriptionDao().getById(it.id) }
        if (refreshedSub?.isExpired == true) {
            VpnRuntimeState.updateDiagnostic(DiagnosticStatus.SUBSCRIPTION_EXPIRED)
        }

        // 3. Pick target server
        val targetNode = resolveTargetServer(requestedServerId, settings)
        if (targetNode == null) {
            VpnRuntimeState.updateDiagnostic(DiagnosticStatus.NO_SERVERS)
            VpnRuntimeState.resetDisconnected()
            stopSelfClean()
            return
        }

        // 4. Establish TUN + start Xray core
        val started = establishTunAndStartCore(targetNode, settings)
        if (!started) {
            VpnRuntimeState.resetDisconnected()
            stopSelfClean()
            return
        }

        activeNode = targetNode
        prefs.setActiveServer(targetNode.id, autoBest = settings.autoSelectBestServer && requestedServerId <= 0L)
        VpnRuntimeState.updateActiveServer(targetNode)
        VpnRuntimeState.updateState(ConnectionState.CONNECTED)
        lastRebalanceMillis = System.currentTimeMillis()
        updateNotification(
            title = targetNode.name,
            subtitle = getString(R.string.state_connected)
        )

        startLiveWatchdog()
        startTrafficMonitor()
    }

    /**
     * Hot-reloads Xray core onto [newNode] WITHOUT tearing down the Android TUN interface,
     * showing a calm "Optimizing route..." state instead of flashing Disconnected.
     */
    private suspend fun hotSwapToNode(newNode: ServerNodeEntity, settings: UserSettings): Boolean {
        VpnRuntimeState.updateState(ConnectionState.OPTIMIZING)
        updateNotification(
            title = newNode.name,
            subtitle = getString(R.string.state_optimizing)
        )

        val currentTunFd = tunInterface?.fd
        var ok = false
        if (currentTunFd != null) {
            val configJson = runCatching {
                XrayConfigGenerator.generate(this, newNode, settings)
            }.getOrElse {
                LogBus.error("VpnService", "Config build failed for ${newNode.name}: ${it.message}")
                return false
            }
            ok = xrayCore.start(configJson, currentTunFd)
        }
        if (!ok) {
            LogBus.info("VpnService", "Re-establishing TUN interface for ${newNode.name}")
            ok = establishTunAndStartCore(newNode, settings)
        }
        if (ok) {
            activeNode = newNode
            FlowConnectApp.instance.preferences.setActiveServer(newNode.id, autoBest = settings.autoSelectBestServer)
            VpnRuntimeState.updateActiveServer(newNode)
            VpnRuntimeState.updateDiagnostic(DiagnosticStatus.NONE)
            VpnRuntimeState.updateState(ConnectionState.CONNECTED)
            updateNotification(
                title = newNode.name,
                subtitle = getString(R.string.state_connected)
            )
            LogBus.info("VpnService", "Hot-swapped tunnel to ${newNode.name}")
        }
        return ok
    }

    private fun establishTunAndStartCore(node: ServerNodeEntity, settings: UserSettings): Boolean {
        runCatching { XrayCoreController.ensureCoreEnvInitialized(this) }
            .onFailure {
                LogBus.error("VpnService", "Failed to init Xray core env: ${it.message}")
                return false
            }

        val configJson = runCatching {
            XrayConfigGenerator.generate(this, node, settings)
        }.getOrElse {
            LogBus.error("VpnService", "Failed to build Xray JSON for ${node.name}: ${it.message}")
            return false
        }

        // Stop any running core before closing old TUN fd
        xrayCore.stop()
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

        tunInterface = runCatching { builder.establish() }.getOrElse {
            LogBus.error("VpnService", "VpnService.Builder.establish() threw: ${it.message}")
            null
        }
        val tunFd = tunInterface?.fd ?: run {
            LogBus.error("VpnService", "VpnService.Builder.establish() returned null")
            return false
        }

        val coreStarted = xrayCore.start(configJson, tunFd)
        if (!coreStarted) {
            LogBus.error("VpnService", "Xray core failed to start: ${xrayCore.lastStartError ?: "unknown error"}")
            closeTun()
            return false
        }
        return true
    }

    private fun applySplitTunneling(builder: Builder, settings: UserSettings) {
        when (settings.splitTunnelMode) {
            SplitTunnelMode.DISABLED -> {
                // Always disallow FlowConnect itself so DirectNetworkClient & Xray sockets bypass TUN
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

    private suspend fun switchToServerId(serverId: Long) {
        if (!VpnRuntimeState.current.isTunnelActive) {
            connectFlow(serverId)
            return
        }
        coreMutex.withLock {
            if (!VpnRuntimeState.current.isTunnelActive) return
            val db = FlowConnectApp.instance.database
            val node = db.serverNodeDao().getById(serverId) ?: return
            val settings = FlowConnectApp.instance.preferences.currentSettings()
            hotSwapToNode(node, settings)
        }
    }

    private suspend fun switchToNextServer() = coreMutex.withLock {
        val current = activeNode ?: return
        val db = FlowConnectApp.instance.database
        val nodes = db.serverNodeDao().getBySubscription(current.subscriptionId)
        val next = AutoSwitchEngine.pickNextNode(nodes, current.id) ?: return
        val settings = FlowConnectApp.instance.preferences.currentSettings()
        if (next.id != current.id) {
            hotSwapToNode(next, settings)
        }
    }

    private suspend fun hotReloadCurrentSettings() = coreMutex.withLock {
        if (!VpnRuntimeState.current.isTunnelActive) return
        val node = activeNode ?: return
        val settings = FlowConnectApp.instance.preferences.currentSettings()
        VpnRuntimeState.updateState(ConnectionState.OPTIMIZING)
        val ok = establishTunAndStartCore(node, settings)
        if (ok) {
            VpnRuntimeState.updateState(ConnectionState.CONNECTED)
        } else {
            disconnectFlowInternal()
        }
    }

    /**
     * Live Watchdog:
     * Continuously checks real internet reachability through the local Xray proxy.
     * On dead tunnel (e.g. 04:30 AM subscription reset):
     * 1. Verifies physical internet is up (otherwise displays clear ISP offline diagnostic).
     * 2. Directly fetches fresh subscription over physical network (outside dead TUN).
     * 3. Tests fresh nodes & hot-reloads Xray onto the fastest healthy node seamlessly.
     */
    private fun startLiveWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = serviceScope.launch {
            var consecutiveFailures = 0

            while (isActive && VpnRuntimeState.current.isTunnelActive) {
                delay(AppConfig.WATCHDOG_INTERVAL_MS)
                if (!VpnRuntimeState.current.isTunnelActive) break

                val tunnelPing = probeTunnelLatency()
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
                        maybeRebalanceFastest(settings)
                    }
                } else {
                    consecutiveFailures++
                    LogBus.error("Watchdog", "Tunnel health probe failed ($consecutiveFailures/${AppConfig.WATCHDOG_FAILURE_THRESHOLD})")

                    if (consecutiveFailures >= AppConfig.WATCHDOG_FAILURE_THRESHOLD) {
                        consecutiveFailures = 0
                        handleDeadTunnelRecovery()
                    }
                }
            }
        }
    }

    private suspend fun handleDeadTunnelRecovery() = coreMutex.withLock {
        if (!VpnRuntimeState.current.isTunnelActive) return

        val physicalOnline = directClient.probePhysicalInternet()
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
        VpnRuntimeState.updateState(ConnectionState.UPDATING_SUB)
        VpnRuntimeState.updateDiagnostic(DiagnosticStatus.TUNNEL_RESET_REFRESHING)
        updateNotification(
            title = getString(R.string.app_name),
            subtitle = getString(R.string.state_updating_sub)
        )

        val sub = db.subscriptionDao().getById(subId)
        if (sub != null && sub.autoUpdateEnabled && !sub.primaryUrl.startsWith("manual://")) {
            val syncRes = subManager.syncSubscription(subId, triggeredByResetOrWatchdog = true)
            if (syncRes is SyncResult.Success && syncRes.subscription.isExpired) {
                VpnRuntimeState.updateDiagnostic(DiagnosticStatus.SUBSCRIPTION_EXPIRED)
            }
        }

        // Step 2: Re-test fresh nodes and pick best healthy replacement
        VpnRuntimeState.updateState(ConnectionState.OPTIMIZING)
        val testedNodes = delayTester.testSubscriptionNodes(subId, settings)
        val decision = AutoSwitchEngine.evaluate(
            nodes = testedNodes,
            currentNodeId = current?.id ?: -1L,
            mode = if (settings.switchMode == SwitchMode.MANUAL_LOCK) SwitchMode.FAILOVER_ONLY else settings.switchMode,
            forceFailover = true
        )

        val target = decision.targetNode
        if (target != null) {
            val swapped = hotSwapToNode(target, settings)
            if (!swapped) {
                LogBus.error("Watchdog", "Hot-swap failed during recovery")
                VpnRuntimeState.updateState(ConnectionState.CONNECTED)
            }
        } else {
            VpnRuntimeState.updateDiagnostic(DiagnosticStatus.NO_SERVERS)
            VpnRuntimeState.updateState(ConnectionState.CONNECTED)
        }
    }

    private suspend fun handleSubscriptionUpdatedWhileConnected(
        updatedSubId: Long,
        forceReload: Boolean
    ) = coreMutex.withLock {
        val current = activeNode ?: return
        if (updatedSubId != current.subscriptionId) return

        val db = FlowConnectApp.instance.database
        val settings = FlowConnectApp.instance.preferences.currentSettings()
        val freshNodes = db.serverNodeDao().getBySubscription(updatedSubId)
        val stillExists = freshNodes.any { it.rawUri == current.rawUri }

        if (!stillExists || forceReload) {
            LogBus.info("VpnService", "Subscription updated in background — evaluating seamless hot-reload")
            val tested = delayTester.testSubscriptionNodes(updatedSubId, settings)
            val decision = AutoSwitchEngine.evaluate(
                nodes = tested,
                currentNodeId = current.id,
                mode = settings.switchMode,
                forceFailover = !stillExists
            )
            if (decision.shouldSwitch && decision.targetNode != null) {
                hotSwapToNode(decision.targetNode, settings)
            }
        }
    }

    private suspend fun maybeRebalanceFastest(settings: UserSettings) = coreMutex.withLock {
        val current = activeNode ?: return
        val tested = delayTester.testSubscriptionNodes(current.subscriptionId, settings)
        val decision = AutoSwitchEngine.evaluate(
            nodes = tested,
            currentNodeId = current.id,
            mode = SwitchMode.AUTO_FASTEST,
            forceFailover = false
        )
        if (decision.shouldSwitch && decision.targetNode != null) {
            hotSwapToNode(decision.targetNode, settings)
        }
    }

    private suspend fun probeTunnelLatency(): Int = withContext(Dispatchers.IO) {
        val probeUrls = listOf(AppConfig.HEALTH_CHECK_URL, AppConfig.FALLBACK_HEALTH_CHECK_URL)
        // 1. Prefer native in-core delay probe through the active Xray instance
        for (url in probeUrls) {
            val coreMs = xrayCore.measureActiveDelay(url)
            if (coreMs > 0) return@withContext coreMs
        }
        // 2. Fallback: HTTP 204 through local Xray HTTP inbound (127.0.0.1:10809)
        val proxyClient = directClient.buildLocalProxyClient(connectTimeoutSec = 6, readTimeoutSec = 6)
        for (url in probeUrls) {
            try {
                val start = SystemClock.elapsedRealtime()
                val req = Request.Builder().url(url).get().build()
                proxyClient.newCall(req).execute().use { resp ->
                    if (resp.code in 200..399) {
                        return@withContext (SystemClock.elapsedRealtime() - start).toInt().coerceAtLeast(1)
                    }
                }
            } catch (_: Throwable) {
                // Try fallback URL
            }
        }
        -1
    }

    private fun startTrafficMonitor() {
        trafficJob?.cancel()
        trafficJob = serviceScope.launch {
            var prevRx = TrafficStats.getTotalRxBytes().coerceAtLeast(0L)
            var prevTx = TrafficStats.getTotalTxBytes().coerceAtLeast(0L)
            var totalRx = 0L
            var totalTx = 0L

            while (isActive && VpnRuntimeState.current.isTunnelActive) {
                delay(1000L)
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

    private suspend fun resolveTargetServer(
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

        // Prefer already-known healthy fastest server; otherwise test first if none tested
        val healthy = nodes.filter { it.isHealthy }.minByOrNull { it.latencyMs }
        if (healthy != null) return healthy

        if (sub != null && nodes.size > 1) {
            val tested = delayTester.testSubscriptionNodes(sub.id, settings)
            return tested.firstOrNull { it.isHealthy } ?: tested.firstOrNull()
        }

        return nodes.firstOrNull()
    }

    private suspend fun disconnectFlow() = coreMutex.withLock {
        disconnectFlowInternal()
    }

    private fun disconnectFlowInternal() {
        VpnRuntimeState.updateState(ConnectionState.DISCONNECTING)
        watchdogJob?.cancel()
        trafficJob?.cancel()
        xrayCore.stop()
        closeTun()
        activeNode = null
        VpnRuntimeState.resetDisconnected()
        stopSelfClean()
    }

    private fun stopSelfClean() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun closeTun() {
        runCatching { tunInterface?.close() }
        tunInterface = null
    }

    private fun promoteForeground(title: String, subtitle: String) {
        val notification = buildNotification(title, subtitle)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                AppConfig.NOTIF_VPN_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(AppConfig.NOTIF_VPN_ID, notification)
        }
    }

    private fun updateNotification(title: String, subtitle: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(AppConfig.NOTIF_VPN_ID, buildNotification(title, subtitle))
    }

    private fun buildNotification(title: String, subtitle: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val nextServerPending = PendingIntent.getService(
            this,
            1,
            Intent(this, FlowVpnService::class.java).apply { action = ACTION_NEXT_SERVER },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val disconnectPending = PendingIntent.getService(
            this,
            2,
            Intent(this, FlowVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, AppConfig.CHANNEL_VPN_ID)
            .setSmallIcon(R.drawable.ic_vpn_tile)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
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
