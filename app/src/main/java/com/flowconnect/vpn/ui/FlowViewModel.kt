package com.flowconnect.vpn.ui

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.flowconnect.vpn.FlowConnectApp
import com.flowconnect.vpn.R
import com.flowconnect.vpn.core.LogBus
import com.flowconnect.vpn.core.LogEntry
import com.flowconnect.vpn.data.local.entity.ServerNodeEntity
import com.flowconnect.vpn.data.local.entity.SubscriptionEntity
import com.flowconnect.vpn.data.model.AppLanguage
import com.flowconnect.vpn.data.model.AppThemeMode
import com.flowconnect.vpn.data.model.SplitTunnelMode
import com.flowconnect.vpn.data.model.SwitchMode
import com.flowconnect.vpn.data.preferences.UserSettings
import com.flowconnect.vpn.updater.AddSubscriptionResult
import com.flowconnect.vpn.updater.AutoRefreshStatus
import com.flowconnect.vpn.updater.ExactUpdateScheduler
import com.flowconnect.vpn.updater.SubscriptionFallbackManager
import com.flowconnect.vpn.updater.SyncResult
import com.flowconnect.vpn.vpn.RealDelayTester
import com.flowconnect.vpn.vpn.VpnController
import com.flowconnect.vpn.vpn.VpnRuntimeState
import com.flowconnect.vpn.vpn.VpnStatusSnapshot
import com.flowconnect.vpn.vpn.XrayConfigGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class InstalledAppItem(
    val packageName: String,
    val label: String,
    val isSystemApp: Boolean
)

data class SubDialogUiState(
    val isSaving: Boolean = false,
    val inlineError: String? = null
)

@OptIn(ExperimentalCoroutinesApi::class)
class FlowViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val db = FlowConnectApp.instance.database
    private val prefs = FlowConnectApp.instance.preferences
    private val autoRefresh = FlowConnectApp.instance.autoRefreshManager
    private val subManager = SubscriptionFallbackManager(appContext)
    private val delayTester = RealDelayTester(appContext)

    val settings: StateFlow<UserSettings> = prefs.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = UserSettings()
    )

    val vpnState: StateFlow<VpnStatusSnapshot> = VpnRuntimeState.snapshot

    val autoRefreshStatus: StateFlow<AutoRefreshStatus> = autoRefresh.status

    val subscriptions: StateFlow<List<SubscriptionEntity>> = db.subscriptionDao()
        .observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val selectedSubscription: StateFlow<SubscriptionEntity?> = db.subscriptionDao()
        .observeSelected()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val servers: StateFlow<List<ServerNodeEntity>> = selectedSubscription
        .flatMapLatest { sub ->
            if (sub == null) flowOf(emptyList())
            else db.serverNodeDao().observeBySubscription(sub.id)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val logs: StateFlow<List<LogEntry>> = LogBus.logs

    private val _isSyncingSub = MutableStateFlow(false)
    val isSyncingSub: StateFlow<Boolean> = _isSyncingSub.asStateFlow()

    private val _subDialogState = MutableStateFlow(SubDialogUiState())
    val subDialogState: StateFlow<SubDialogUiState> = _subDialogState.asStateFlow()

    private val _installedApps = MutableStateFlow<List<InstalledAppItem>>(emptyList())
    val installedApps: StateFlow<List<InstalledAppItem>> = _installedApps.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    init {
        viewModelScope.launch {
            runCatching {
                val current = prefs.currentSettings()
                ExactUpdateScheduler.scheduleAll(
                    context = appContext,
                    resetHour = current.dailyResetHour,
                    resetMinute = current.dailyResetMinute,
                    dailyEnabled = current.dailyResetScheduleEnabled
                )
                // Automatically refresh stale subscriptions on launch via backoff engine
                val selected = db.subscriptionDao().getSelected()
                if (selected != null && selected.autoUpdateEnabled && !selected.primaryUrl.startsWith("manual://")) {
                    val isStale = ExactUpdateScheduler.isStaleAfterDailyReset(
                        lastUpdatedMillis = selected.lastUpdatedMillis,
                        resetHour = current.dailyResetHour,
                        resetMinute = current.dailyResetMinute
                    )
                    if (isStale) {
                        autoRefresh.triggerRefreshWithBackoff(
                            subscriptionId = selected.id,
                            triggeredByResetOrWatchdog = true
                        )
                    }
                }
            }.onFailure {
                LogBus.error("Init", "Startup initialization warning: ${it.message}")
            }
        }
    }

    fun clearSubDialogError() {
        _subDialogState.value = SubDialogUiState()
    }

    /**
     * Adds a subscription or manual config link with explicit loading feedback and zero silent failures.
     * Calls [onSaved] once the subscription is persisted in Room (whether initial sync succeeded
     * or entered auto-retry backoff). Keeps the dialog open with inline error ONLY on invalid input.
     */
    fun addSubscription(
        rawInput: String,
        customName: String,
        backupUrlsRaw: String,
        onSaved: () -> Unit
    ) {
        if (_subDialogState.value.isSaving) return
        viewModelScope.launch {
            _subDialogState.value = SubDialogUiState(isSaving = true, inlineError = null)
            _isSyncingSub.value = true
            try {
                val backups = backupUrlsRaw
                    .lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .toList()

                when (val result = subManager.addOrImport(rawInput, customName.trim(), backups)) {
                    is AddSubscriptionResult.InvalidInput -> {
                        _subDialogState.value = SubDialogUiState(isSaving = false, inlineError = result.reason)
                    }
                    is AddSubscriptionResult.SavedAndSynced -> {
                        _subDialogState.value = SubDialogUiState()
                        onSaved()
                        _messages.tryEmit(
                            "${result.subscription.name}: " +
                                appContext.getString(R.string.sub_sync_success, result.nodeCount)
                        )
                        // Start background ping test without blocking user
                        testAllPings(result.subscription.id)
                    }
                    is AddSubscriptionResult.SavedPendingRetry -> {
                        _subDialogState.value = SubDialogUiState()
                        onSaved()
                        // Start exact 10 -> 20 -> 40 -> 80 -> 160 -> 320 -> 300s -> 10... retry engine!
                        autoRefresh.scheduleRetryAfterInitialFailure(
                            subscriptionId = result.subscription.id,
                            initialError = result.errorReason,
                            triggeredByResetOrWatchdog = false
                        )
                        _messages.tryEmit(
                            appContext.getString(R.string.sub_saved_retrying, result.errorReason)
                        )
                    }
                }
            } catch (t: Throwable) {
                val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                LogBus.error("SubAdd", "Add subscription failed: $msg")
                _subDialogState.value = SubDialogUiState(isSaving = false, inlineError = msg)
            } finally {
                _isSyncingSub.value = false
            }
        }
    }

    fun editSubscription(
        subscriptionId: Long,
        rawUrl: String,
        customName: String,
        backupUrlsRaw: String,
        onSaved: () -> Unit
    ) {
        if (_subDialogState.value.isSaving) return
        viewModelScope.launch {
            _subDialogState.value = SubDialogUiState(isSaving = true, inlineError = null)
            _isSyncingSub.value = true
            try {
                val backups = backupUrlsRaw
                    .lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .toList()

                val updateRes = subManager.updateSubscriptionDetails(
                    subscriptionId = subscriptionId,
                    customName = customName.trim(),
                    rawPrimaryUrl = rawUrl,
                    backupUrls = backups
                )
                if (updateRes.isFailure) {
                    _subDialogState.value = SubDialogUiState(
                        isSaving = false,
                        inlineError = updateRes.exceptionOrNull()?.message ?: "Invalid URL"
                    )
                    return@launch
                }

                val updated = updateRes.getOrThrow()
                _subDialogState.value = SubDialogUiState()
                onSaved()

                if (!updated.primaryUrl.startsWith("manual://")) {
                    val syncResult = autoRefresh.manualRefreshNow(updated.id)
                    when (syncResult) {
                        is SyncResult.Success -> {
                            _messages.tryEmit(appContext.getString(R.string.sub_sync_success, syncResult.nodeCount))
                            testAllPings(updated.id)
                        }
                        is SyncResult.Failure -> {
                            _messages.tryEmit(appContext.getString(R.string.sub_saved_retrying, syncResult.reason))
                        }
                    }
                }
            } catch (t: Throwable) {
                val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                _subDialogState.value = SubDialogUiState(isSaving = false, inlineError = msg)
            } finally {
                _isSyncingSub.value = false
            }
        }
    }

    fun syncSelectedSubscription() {
        val subId = selectedSubscription.value?.id ?: return
        syncSubscription(subId)
    }

    fun syncSubscription(subscriptionId: Long) {
        if (_isSyncingSub.value) return
        viewModelScope.launch {
            _isSyncingSub.value = true
            try {
                val result = autoRefresh.manualRefreshNow(subscriptionId)
                when (result) {
                    is SyncResult.Success -> {
                        _messages.tryEmit(appContext.getString(R.string.sub_sync_success, result.nodeCount))
                    }
                    is SyncResult.Failure -> {
                        _messages.tryEmit(appContext.getString(R.string.sub_sync_failed, result.reason))
                    }
                }
            } catch (t: Throwable) {
                val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                _messages.tryEmit(appContext.getString(R.string.sub_sync_failed, msg))
            } finally {
                _isSyncingSub.value = false
            }
        }
    }

    fun selectSubscription(subId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            db.subscriptionDao().selectOnly(subId)
            prefs.setActiveServer(-1L, autoBest = true)
        }
    }

    fun deleteSubscription(sub: SubscriptionEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            autoRefresh.onSubscriptionDeleted(sub.id)
            val wasSelected = sub.isSelected
            db.subscriptionDao().delete(sub)
            if (wasSelected) {
                val next = db.subscriptionDao().getAll().firstOrNull()
                if (next != null) {
                    db.subscriptionDao().selectOnly(next.id)
                }
            }
        }
    }

    fun testAllPings(targetSubId: Long? = null) {
        val subId = targetSubId ?: selectedSubscription.value?.id ?: return
        if (vpnState.value.isTestingPings) return
        viewModelScope.launch {
            runCatching {
                delayTester.testSubscriptionNodes(subId, settings.value)
            }.onFailure {
                LogBus.error("DelayTest", "Ping sweep failed: ${it.message}")
                VpnRuntimeState.setTestingPings(false)
            }
        }
    }

    fun selectServer(node: ServerNodeEntity?) {
        viewModelScope.launch {
            if (node == null) {
                prefs.setActiveServer(-1L, autoBest = true)
                if (vpnState.value.isTunnelActive) {
                    val nonDummy = servers.value.filterNot { XrayConfigGenerator.isDummyInfoNode(it) }.ifEmpty { servers.value }
                    val eligible = nonDummy.filter { XrayConfigGenerator.isUsableProxyNode(it) }.ifEmpty { nonDummy }
                    val best = eligible.firstOrNull { it.isHealthy } ?: eligible.firstOrNull()
                    if (best != null) VpnController.switchServer(appContext, best.id)
                }
            } else {
                prefs.setActiveServer(node.id, autoBest = false)
                if (vpnState.value.isTunnelActive) {
                    VpnController.switchServer(appContext, node.id)
                }
            }
        }
    }

    fun toggleFavorite(node: ServerNodeEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            db.serverNodeDao().updateFavorite(node.id, !node.isFavorite)
        }
    }

    fun setSwitchMode(mode: SwitchMode) {
        viewModelScope.launch { prefs.setSwitchMode(mode) }
    }

    fun setIranDirect(enabled: Boolean) {
        viewModelScope.launch {
            prefs.setIranDirect(enabled)
            if (vpnState.value.isTunnelActive) VpnController.hotReload(appContext)
        }
    }

    fun setBypassLan(enabled: Boolean) {
        viewModelScope.launch {
            prefs.setBypassLan(enabled)
            if (vpnState.value.isTunnelActive) VpnController.hotReload(appContext)
        }
    }

    fun setProMode(enabled: Boolean) {
        viewModelScope.launch { prefs.setProMode(enabled) }
    }

    fun setFragment(enabled: Boolean) {
        viewModelScope.launch {
            prefs.setFragment(enabled)
            if (vpnState.value.isTunnelActive) VpnController.hotReload(appContext)
        }
    }

    fun setMux(enabled: Boolean) {
        viewModelScope.launch {
            prefs.setMux(enabled)
            if (vpnState.value.isTunnelActive) VpnController.hotReload(appContext)
        }
    }

    fun setFakeDns(enabled: Boolean) {
        viewModelScope.launch {
            prefs.setFakeDns(enabled)
            if (vpnState.value.isTunnelActive) VpnController.hotReload(appContext)
        }
    }

    fun setAllowLanShare(enabled: Boolean) {
        viewModelScope.launch {
            prefs.setAllowLanShare(enabled)
            if (vpnState.value.isTunnelActive) VpnController.hotReload(appContext)
        }
    }

    fun setDailyResetSchedule(enabled: Boolean, hour: Int, minute: Int) {
        viewModelScope.launch {
            prefs.setDailyResetSchedule(enabled, hour, minute)
            ExactUpdateScheduler.scheduleAll(appContext, hour, minute, enabled)
        }
    }

    fun setDirectBypassSubUpdate(enabled: Boolean) {
        viewModelScope.launch { prefs.setDirectBypassSubUpdate(enabled) }
    }

    fun setSplitTunnel(mode: SplitTunnelMode, packages: Set<String>) {
        viewModelScope.launch {
            prefs.setSplitTunnel(mode, packages)
            if (vpnState.value.isTunnelActive) VpnController.hotReload(appContext)
        }
    }

    fun setThemeMode(mode: AppThemeMode) {
        viewModelScope.launch { prefs.setThemeMode(mode) }
    }

    fun setLanguage(language: AppLanguage) {
        viewModelScope.launch {
            prefs.setLanguage(language)
            val locales = if (language == AppLanguage.SYSTEM) {
                LocaleListCompat.getEmptyLocaleList()
            } else {
                LocaleListCompat.forLanguageTags(language.tag)
            }
            AppCompatDelegate.setApplicationLocales(locales)
        }
    }

    fun dismissBatteryPrompt() {
        viewModelScope.launch { prefs.dismissBatteryPrompt() }
    }

    fun showMessage(msg: String) {
        _messages.tryEmit(msg)
    }

    fun loadInstalledApps() {
        if (_installedApps.value.isNotEmpty()) return
        viewModelScope.launch {
            val apps = withContext(Dispatchers.IO) {
                val pm = appContext.packageManager
                val list = pm.getInstalledApplications(PackageManager.GET_META_DATA)
                list.filter { it.packageName != appContext.packageName }
                    .map { info ->
                        val isSys = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                        InstalledAppItem(
                            packageName = info.packageName,
                            label = pm.getApplicationLabel(info)?.toString() ?: info.packageName,
                            isSystemApp = isSys
                        )
                    }
                    .sortedWith(compareBy<InstalledAppItem>({ it.isSystemApp }, { it.label.lowercase() }))
            }
            _installedApps.value = apps
        }
    }

    fun clearLogs() {
        LogBus.clear()
    }
}
