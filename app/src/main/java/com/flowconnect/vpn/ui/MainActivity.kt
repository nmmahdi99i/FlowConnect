package com.flowconnect.vpn.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.flowconnect.vpn.R
import com.flowconnect.vpn.core.AppConfig
import com.flowconnect.vpn.data.local.entity.SubscriptionEntity
import com.flowconnect.vpn.ui.components.AddSubscriptionDialog
import com.flowconnect.vpn.ui.components.DailyResetTimeDialog
import com.flowconnect.vpn.ui.components.LiveLogsDialog
import com.flowconnect.vpn.ui.components.ManageSubscriptionsSheet
import com.flowconnect.vpn.ui.components.ServersBottomSheet
import com.flowconnect.vpn.ui.components.SplitTunnelDialog
import com.flowconnect.vpn.ui.screens.HomeScreen
import com.flowconnect.vpn.ui.screens.SettingsScreen
import com.flowconnect.vpn.ui.theme.FlowConnectTheme
import com.flowconnect.vpn.vpn.VpnController
import com.flowconnect.vpn.vpn.VpnRuntimeState

class MainActivity : AppCompatActivity() {

    private val viewModel: FlowViewModel by viewModels()
    private var pendingStartServerId: Long = -1L
    private var notificationPermissionPromptedThisSession = false
    private var deepLinkUrlState = mutableStateOf<String?>(null)

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            VpnController.start(this, pendingStartServerId)
        } else {
            // User declined OS VPN dialog — guarantee clean Disconnected state
            VpnRuntimeState.resetDisconnected()
            viewModel.showMessage(getString(R.string.diag_vpn_permission_denied))
        }
    }

    // Properly chained: never launches POST_NOTIFICATIONS and VpnService.prepare simultaneously!
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        proceedToVpnPrepare(pendingStartServerId)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleDeepLink(intent)

        setContent {
            val settings by viewModel.settings.collectAsStateWithLifecycle()
            val vpnState by viewModel.vpnState.collectAsStateWithLifecycle()
            val autoRefreshStatus by viewModel.autoRefreshStatus.collectAsStateWithLifecycle()
            val subscriptions by viewModel.subscriptions.collectAsStateWithLifecycle()
            val selectedSub by viewModel.selectedSubscription.collectAsStateWithLifecycle()
            val servers by viewModel.servers.collectAsStateWithLifecycle()
            val isSyncing by viewModel.isSyncingSub.collectAsStateWithLifecycle()
            val subDialogState by viewModel.subDialogState.collectAsStateWithLifecycle()
            val installedApps by viewModel.installedApps.collectAsStateWithLifecycle()
            val logs by viewModel.logs.collectAsStateWithLifecycle()

            val snackbarHostState = remember { SnackbarHostState() }

            var showSettings by remember { mutableStateOf(false) }
            var showServersSheet by remember { mutableStateOf(false) }
            var showAddSubDialog by remember { mutableStateOf(false) }
            var editingSubscription by remember { mutableStateOf<SubscriptionEntity?>(null) }
            var showManageSubsSheet by remember { mutableStateOf(false) }
            var showSplitTunnelDialog by remember { mutableStateOf(false) }
            var showResetTimeDialog by remember { mutableStateOf(false) }
            var showLogsDialog by remember { mutableStateOf(false) }

            val pendingDeepLink by deepLinkUrlState
            LaunchedEffect(pendingDeepLink) {
                if (!pendingDeepLink.isNullOrBlank()) {
                    viewModel.clearSubDialogError()
                    editingSubscription = null
                    showAddSubDialog = true
                }
            }

            LaunchedEffect(Unit) {
                viewModel.messages.collect { msg ->
                    snackbarHostState.showSnackbar(msg)
                }
            }

            val showBatteryPrompt = !settings.batteryPromptDismissed && !isIgnoringBatteryOptimizations()

            val hasActiveBackTarget =
                showLogsDialog ||
                    showResetTimeDialog ||
                    showSplitTunnelDialog ||
                    showAddSubDialog ||
                    editingSubscription != null ||
                    showManageSubsSheet ||
                    showServersSheet ||
                    showSettings

            // System Back stack: closes topmost dialog/sheet first, then Settings -> Home,
            // and NEVER exits the app from sub-screens or open overlays.
            BackHandler(enabled = hasActiveBackTarget) {
                when {
                    showLogsDialog -> showLogsDialog = false
                    showResetTimeDialog -> showResetTimeDialog = false
                    showSplitTunnelDialog -> showSplitTunnelDialog = false
                    showAddSubDialog -> {
                        if (!subDialogState.isSaving) {
                            deepLinkUrlState.value = null
                            viewModel.clearSubDialogError()
                            showAddSubDialog = false
                        }
                    }
                    editingSubscription != null -> {
                        if (!subDialogState.isSaving) {
                            viewModel.clearSubDialogError()
                            editingSubscription = null
                        }
                    }
                    showManageSubsSheet -> showManageSubsSheet = false
                    showServersSheet -> showServersSheet = false
                    showSettings -> showSettings = false
                }
            }

            FlowConnectTheme(themeMode = settings.themeMode) {
                Scaffold(
                    snackbarHost = { SnackbarHost(snackbarHostState) }
                ) { paddingValues ->
                    if (showSettings) {
                        SettingsScreen(
                            settings = settings,
                            onBack = { showSettings = false },
                            onIranDirectChange = viewModel::setIranDirect,
                            onOpenSplitTunnel = {
                                viewModel.loadInstalledApps()
                                showSplitTunnelDialog = true
                            },
                            onDirectBypassSubChange = viewModel::setDirectBypassSubUpdate,
                            onDailyResetToggle = { enabled ->
                                viewModel.setDailyResetSchedule(enabled, settings.dailyResetHour, settings.dailyResetMinute)
                            },
                            onOpenResetTimePicker = { showResetTimeDialog = true },
                            onLanguageChange = viewModel::setLanguage,
                            onThemeChange = viewModel::setThemeMode,
                            onProModeChange = viewModel::setProMode,
                            onFragmentChange = viewModel::setFragment,
                            onAllowLanChange = viewModel::setAllowLanShare,
                            onFakeDnsChange = viewModel::setFakeDns,
                            onMuxChange = viewModel::setMux,
                            onBypassLanChange = viewModel::setBypassLan,
                            onOpenLogs = { showLogsDialog = true },
                            onOpenTelegram = { openExternalUrl(AppConfig.TELEGRAM_URL) }
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(paddingValues)
                        ) {
                            HomeScreen(
                                settings = settings,
                                vpnState = vpnState,
                                autoRefreshStatus = autoRefreshStatus,
                                subscription = selectedSub,
                                servers = servers,
                                isSyncingSub = isSyncing,
                                showBatteryPrompt = showBatteryPrompt,
                                onToggleVpn = {
                                    if (vpnState.canDisconnect) {
                                        VpnController.stop(this@MainActivity)
                                    } else if (servers.isEmpty() && selectedSub == null) {
                                        viewModel.clearSubDialogError()
                                        showAddSubDialog = true
                                    } else {
                                        requestConnectVpn(
                                            if (settings.autoSelectBestServer) -1L else settings.activeServerId
                                        )
                                    }
                                },
                                onOpenServers = { showServersSheet = true },
                                onOpenSettings = { showSettings = true },
                                onAddSubscription = {
                                    viewModel.clearSubDialogError()
                                    showAddSubDialog = true
                                },
                                onManageSubscriptions = { showManageSubsSheet = true },
                                onSyncSubscription = { viewModel.syncSelectedSubscription() },
                                onSwitchModeChange = viewModel::setSwitchMode,
                                onRequestBatteryExemption = {
                                    requestIgnoreBatteryOptimizations()
                                    viewModel.dismissBatteryPrompt()
                                },
                                onDismissBatteryPrompt = viewModel::dismissBatteryPrompt,
                                onCopyDiagnostic = {
                                    viewModel.showMessage(getString(R.string.diag_copied))
                                }
                            )
                        }
                    }
                }

                // Bottom Sheets & Dialogs
                if (showServersSheet) {
                    ServersBottomSheet(
                        servers = servers,
                        activeServerId = vpnState.activeServer?.id ?: settings.activeServerId,
                        autoBestSelected = settings.autoSelectBestServer,
                        proModeEnabled = settings.proModeEnabled,
                        isTestingPings = vpnState.isTestingPings,
                        isSyncingSub = isSyncing,
                        onSelectAutoBest = { viewModel.selectServer(null) },
                        onSelectServer = { node -> viewModel.selectServer(node) },
                        onToggleFavorite = viewModel::toggleFavorite,
                        onTestAllPings = { viewModel.testAllPings() },
                        onSyncSub = viewModel::syncSelectedSubscription,
                        onDismiss = { showServersSheet = false }
                    )
                }

                if (showAddSubDialog) {
                    AddSubscriptionDialog(
                        initialUrl = pendingDeepLink.orEmpty(),
                        isSaving = subDialogState.isSaving,
                        inlineError = subDialogState.inlineError,
                        onInputEdited = viewModel::clearSubDialogError,
                        onConfirm = { url, name, backups ->
                            viewModel.addSubscription(
                                rawInput = url,
                                customName = name,
                                backupUrlsRaw = backups,
                                onSaved = {
                                    deepLinkUrlState.value = null
                                    showAddSubDialog = false
                                }
                            )
                        },
                        onDismiss = {
                            if (!subDialogState.isSaving) {
                                deepLinkUrlState.value = null
                                viewModel.clearSubDialogError()
                                showAddSubDialog = false
                            }
                        }
                    )
                }

                val subToEdit = editingSubscription
                if (subToEdit != null) {
                    AddSubscriptionDialog(
                        isEditMode = true,
                        initialUrl = if (subToEdit.primaryUrl.startsWith("manual://")) "" else subToEdit.primaryUrl,
                        initialName = subToEdit.name,
                        initialBackupUrls = subToEdit.backupUrls.joinToString("\n"),
                        allowEmptyUrl = subToEdit.primaryUrl.startsWith("manual://"),
                        isSaving = subDialogState.isSaving,
                        inlineError = subDialogState.inlineError,
                        onInputEdited = viewModel::clearSubDialogError,
                        onConfirm = { url, name, backups ->
                            viewModel.editSubscription(
                                subscriptionId = subToEdit.id,
                                rawUrl = if (subToEdit.primaryUrl.startsWith("manual://")) subToEdit.primaryUrl else url,
                                customName = name,
                                backupUrlsRaw = backups,
                                onSaved = {
                                    editingSubscription = null
                                }
                            )
                        },
                        onDismiss = {
                            if (!subDialogState.isSaving) {
                                viewModel.clearSubDialogError()
                                editingSubscription = null
                            }
                        }
                    )
                }

                if (showManageSubsSheet) {
                    ManageSubscriptionsSheet(
                        subscriptions = subscriptions,
                        onSelect = viewModel::selectSubscription,
                        onEdit = { sub ->
                            showManageSubsSheet = false
                            viewModel.clearSubDialogError()
                            editingSubscription = sub
                        },
                        onDelete = viewModel::deleteSubscription,
                        onAddNew = {
                            viewModel.clearSubDialogError()
                            showAddSubDialog = true
                        },
                        onDismiss = { showManageSubsSheet = false }
                    )
                }

                if (showSplitTunnelDialog) {
                    SplitTunnelDialog(
                        installedApps = installedApps,
                        initialMode = settings.splitTunnelMode,
                        initialPackages = settings.splitTunnelPackages,
                        onSave = viewModel::setSplitTunnel,
                        onDismiss = { showSplitTunnelDialog = false }
                    )
                }

                if (showResetTimeDialog) {
                    DailyResetTimeDialog(
                        initialHour = settings.dailyResetHour,
                        initialMinute = settings.dailyResetMinute,
                        onSave = { h, m ->
                            viewModel.setDailyResetSchedule(true, h, m)
                        },
                        onDismiss = { showResetTimeDialog = false }
                    )
                }

                if (showLogsDialog) {
                    LiveLogsDialog(
                        logs = logs,
                        onClear = viewModel::clearLogs,
                        onDismiss = { showLogsDialog = false }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleDeepLink(intent)
    }

    private fun handleDeepLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme.equals("flowconnect", ignoreCase = true)) {
            val urlParam = data.getQueryParameter("url") ?: data.schemeSpecificPart?.removePrefix("//")
            if (!urlParam.isNullOrBlank()) {
                deepLinkUrlState.value = urlParam.trim()
            }
        }
    }

    private fun requestConnectVpn(serverId: Long) {
        pendingStartServerId = serverId

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notificationPermissionPromptedThisSession) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionPromptedThisSession = true
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }

        proceedToVpnPrepare(serverId)
    }

    private fun proceedToVpnPrepare(serverId: Long) {
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            pendingStartServerId = serverId
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            VpnController.start(this, serverId)
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        runCatching {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        }
    }

    private fun openExternalUrl(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
    }
}
