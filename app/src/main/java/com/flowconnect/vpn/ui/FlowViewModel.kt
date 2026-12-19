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
import com.flowconnect.vpn.updater.ExactUpdateScheduler
import com.flowconnect.vpn.updater.SubscriptionFallbackManager
import com.flowconnect.vpn.updater.SyncResult
import com.flowconnect.vpn.vpn.RealDelayTester
import com.flowconnect.vpn.vpn.VpnController
import com.flowconnect.vpn.vpn.VpnRuntimeState
import com.flowconnect.vpn.vpn.VpnStatusSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.SharedFlow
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

@OptIn(ExperimentalCoroutinesApi::class)
class FlowViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val db = FlowConnectApp.instance.database
    private val prefs = FlowConnectApp.instance.preferences
    private val subManager = SubscriptionFallbackManager(appContext)
    private val delayTester = RealDelayTester(appContext)

    val settings: StateFlow<UserSettings> = prefs.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = UserSettings()
    )

    val vpnState: StateFlow<VpnStatusSnapshot> = VpnRuntimeState.snapshot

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

    private val _installedApps = MutableStateFlow<List<InstalledAppItem>>(emptyList())
    val installedApps: StateFlow<List<InstalledAppItem>> = _installedApps.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    init {
        viewModelScope.launch {
            val current = prefs.currentSettings()
            ExactUpdateScheduler.scheduleAll(
                context = appContext,
                resetHour = current.dailyResetHour,
                resetMinute = current.dailyResetMinute,
                dailyEnabled = current.dailyResetScheduleEnabled
            )
            // Automatically refresh stale subscriptions when app launches after daily reset
            val selected = db.subscriptionDao().getSelected()
            if (selected != null && selected.autoUpdateEnabled && !selected.primaryUrl.startsWith("manual://")) {
                val isStale = ExactUpdateScheduler.isStaleAfterDailyReset(
                    lastUpdatedMillis = selected.lastUpdatedMillis,
                    resetHour = current.dailyResetHour,
                    resetMinute = current.dailyResetMinute
                )
                if (isStale) {
                    syncSubscription(selected.id)
                }
            }
        }
    }

    fun addSubscription(rawInput: String, customName: String, backupUrlsRaw: String) {
        viewModelScope.launch {
            _isSyncingSub.value = true
            val backups = backupUrlsRaw
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .toList()

            val result = subManager.addOrImport(
                rawInput = rawInput,
                customName = customName.trim(),
                backupUrls = backups
            )
            _isSyncingSub.value = false

            when (result) {
                is SyncResult.Success -> {
                    _messages.tryEmit(
                        "${result.subscription.name}: " +
                            appContext.getString(R.string.sub_sync_success, result.nodeCount)
                    )
                    testAllPings()
                }
                is SyncResult.Failure -> {
                    _messages.tryEmit(appContext.getString(R.string.sub_sync_failed, result.reason))
                }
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
            val result = subManager.syncSubscription(subscriptionId, triggeredByResetOrWatchdog = false)
            _isSyncingSub.value = false
            when (result) {
                is SyncResult.Success -> {
                    _messages.tryEmit(appContext.getString(R.string.sub_sync_success, result.nodeCount))
                }
                is SyncResult.Failure -> {
                    _messages.tryEmit(appContext.getString(R.string.sub_sync_failed, result.reason))
                }
            }
        }
    }

    fun selectSubscription(subId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            db.subscriptionDao().clearSelection()
            db.subscriptionDao().selectById(subId)
            prefs.setActiveServer(-1L, autoBest = true)
        }
    }

    fun deleteSubscription(sub: SubscriptionEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            val wasSelected = sub.isSelected
            db.subscriptionDao().delete(sub)
            if (wasSelected) {
                val next = db.subscriptionDao().getAll().firstOrNull()
                if (next != null) {
                    db.subscriptionDao().selectById(next.id)
                }
            }
        }
    }

    fun testAllPings() {
        val subId = selectedSubscription.value?.id ?: return
        if (vpnState.value.isTestingPings) return
        viewModelScope.launch {
            delayTester.testSubscriptionNodes(subId, settings.value)
        }
    }

    fun selectServer(node: ServerNodeEntity?) {
        viewModelScope.launch {
            if (node == null) {
                prefs.setActiveServer(-1L, autoBest = true)
                if (vpnState.value.isTunnelActive) {
                    val best = servers.value.firstOrNull { it.isHealthy } ?: servers.value.firstOrNull()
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
        viewModelScope.launch {
            prefs.setSwitchMode(mode)
        }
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
