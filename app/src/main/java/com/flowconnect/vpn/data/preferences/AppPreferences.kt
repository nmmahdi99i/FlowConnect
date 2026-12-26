package com.flowconnect.vpn.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.flowconnect.vpn.core.AppConfig
import com.flowconnect.vpn.data.model.AppLanguage
import com.flowconnect.vpn.data.model.AppThemeMode
import com.flowconnect.vpn.data.model.SplitTunnelMode
import com.flowconnect.vpn.data.model.SwitchMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "flowconnect_prefs")

data class UserSettings(
    val switchMode: SwitchMode = SwitchMode.AUTO_FASTEST,
    val activeServerId: Long = -1L,
    val autoSelectBestServer: Boolean = true,
    val iranDirectEnabled: Boolean = true,
    val bypassLanEnabled: Boolean = true,
    val splitTunnelMode: SplitTunnelMode = SplitTunnelMode.DISABLED,
    val splitTunnelPackages: Set<String> = emptySet(),
    val proModeEnabled: Boolean = false,
    val fragmentEnabled: Boolean = false,
    val fragmentPackets: String = "tlshello",
    val fragmentLength: String = "10-20",
    val fragmentInterval: String = "10-20",
    val muxEnabled: Boolean = false,
    val fakeDnsEnabled: Boolean = false,
    val allowLanShare: Boolean = false,
    val dailyResetScheduleEnabled: Boolean = true,
    val dailyResetHour: Int = AppConfig.DEFAULT_RESET_HOUR,
    val dailyResetMinute: Int = AppConfig.DEFAULT_RESET_MINUTE,
    val directBypassSubUpdate: Boolean = true,
    val autoGenerateMirrors: Boolean = false,
    val language: AppLanguage = AppLanguage.SYSTEM,
    val themeMode: AppThemeMode = AppThemeMode.DARK,
    val batteryPromptDismissed: Boolean = false
)

class AppPreferences(private val context: Context) {

    private object Keys {
        val SWITCH_MODE = stringPreferencesKey("switch_mode")
        val ACTIVE_SERVER_ID = longPreferencesKey("active_server_id")
        val AUTO_SELECT_BEST = booleanPreferencesKey("auto_select_best")
        val IRAN_DIRECT = booleanPreferencesKey("iran_direct")
        val BYPASS_LAN = booleanPreferencesKey("bypass_lan")
        val SPLIT_MODE = stringPreferencesKey("split_mode")
        val SPLIT_PACKAGES = stringSetPreferencesKey("split_packages")
        val PRO_MODE = booleanPreferencesKey("pro_mode")
        val FRAGMENT_ENABLED = booleanPreferencesKey("fragment_enabled")
        val FRAGMENT_PACKETS = stringPreferencesKey("fragment_packets")
        val FRAGMENT_LENGTH = stringPreferencesKey("fragment_length")
        val FRAGMENT_INTERVAL = stringPreferencesKey("fragment_interval")
        val MUX_ENABLED = booleanPreferencesKey("mux_enabled")
        val FAKE_DNS = booleanPreferencesKey("fake_dns")
        val ALLOW_LAN = booleanPreferencesKey("allow_lan")
        val DAILY_RESET_ENABLED = booleanPreferencesKey("daily_reset_enabled")
        val DAILY_RESET_HOUR = intPreferencesKey("daily_reset_hour")
        val DAILY_RESET_MINUTE = intPreferencesKey("daily_reset_minute")
        val DIRECT_BYPASS_SUB = booleanPreferencesKey("direct_bypass_sub")
        val AUTO_GENERATE_MIRRORS = booleanPreferencesKey("auto_generate_mirrors")
        val LANGUAGE = stringPreferencesKey("language")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val BATTERY_PROMPT_DISMISSED = booleanPreferencesKey("battery_prompt_dismissed")
    }

    val settingsFlow: Flow<UserSettings> = context.dataStore.data.map { prefs ->
        UserSettings(
            switchMode = prefs[Keys.SWITCH_MODE]?.let {
                runCatching { SwitchMode.valueOf(it) }.getOrNull()
            } ?: SwitchMode.AUTO_FASTEST,
            activeServerId = prefs[Keys.ACTIVE_SERVER_ID] ?: -1L,
            autoSelectBestServer = prefs[Keys.AUTO_SELECT_BEST] ?: true,
            iranDirectEnabled = prefs[Keys.IRAN_DIRECT] ?: true,
            bypassLanEnabled = prefs[Keys.BYPASS_LAN] ?: true,
            splitTunnelMode = prefs[Keys.SPLIT_MODE]?.let {
                runCatching { SplitTunnelMode.valueOf(it) }.getOrNull()
            } ?: SplitTunnelMode.DISABLED,
            splitTunnelPackages = prefs[Keys.SPLIT_PACKAGES] ?: emptySet(),
            proModeEnabled = prefs[Keys.PRO_MODE] ?: false,
            fragmentEnabled = prefs[Keys.FRAGMENT_ENABLED] ?: false,
            fragmentPackets = prefs[Keys.FRAGMENT_PACKETS] ?: "tlshello",
            fragmentLength = prefs[Keys.FRAGMENT_LENGTH] ?: "10-20",
            fragmentInterval = prefs[Keys.FRAGMENT_INTERVAL] ?: "10-20",
            muxEnabled = prefs[Keys.MUX_ENABLED] ?: false,
            fakeDnsEnabled = prefs[Keys.FAKE_DNS] ?: false,
            allowLanShare = prefs[Keys.ALLOW_LAN] ?: false,
            dailyResetScheduleEnabled = prefs[Keys.DAILY_RESET_ENABLED] ?: true,
            dailyResetHour = prefs[Keys.DAILY_RESET_HOUR] ?: AppConfig.DEFAULT_RESET_HOUR,
            dailyResetMinute = prefs[Keys.DAILY_RESET_MINUTE] ?: AppConfig.DEFAULT_RESET_MINUTE,
            directBypassSubUpdate = prefs[Keys.DIRECT_BYPASS_SUB] ?: true,
            autoGenerateMirrors = prefs[Keys.AUTO_GENERATE_MIRRORS] ?: false,
            language = prefs[Keys.LANGUAGE]?.let {
                runCatching { AppLanguage.valueOf(it) }.getOrNull()
            } ?: AppLanguage.SYSTEM,
            themeMode = prefs[Keys.THEME_MODE]?.let {
                runCatching { AppThemeMode.valueOf(it) }.getOrNull()
            } ?: AppThemeMode.DARK,
            batteryPromptDismissed = prefs[Keys.BATTERY_PROMPT_DISMISSED] ?: false
        )
    }

    suspend fun currentSettings(): UserSettings = settingsFlow.first()

    suspend fun setSwitchMode(mode: SwitchMode) {
        context.dataStore.edit { it[Keys.SWITCH_MODE] = mode.name }
    }

    suspend fun setActiveServer(serverId: Long, autoBest: Boolean = false) {
        context.dataStore.edit {
            it[Keys.ACTIVE_SERVER_ID] = serverId
            it[Keys.AUTO_SELECT_BEST] = autoBest
        }
    }

    suspend fun setIranDirect(enabled: Boolean) {
        context.dataStore.edit { it[Keys.IRAN_DIRECT] = enabled }
    }

    suspend fun setBypassLan(enabled: Boolean) {
        context.dataStore.edit { it[Keys.BYPASS_LAN] = enabled }
    }

    suspend fun setSplitTunnel(mode: SplitTunnelMode, packages: Set<String>) {
        context.dataStore.edit {
            it[Keys.SPLIT_MODE] = mode.name
            it[Keys.SPLIT_PACKAGES] = packages
        }
    }

    suspend fun setProMode(enabled: Boolean) {
        context.dataStore.edit { it[Keys.PRO_MODE] = enabled }
    }

    suspend fun setFragment(enabled: Boolean, length: String = "10-20", interval: String = "10-20") {
        context.dataStore.edit {
            it[Keys.FRAGMENT_ENABLED] = enabled
            it[Keys.FRAGMENT_LENGTH] = length
            it[Keys.FRAGMENT_INTERVAL] = interval
        }
    }

    suspend fun setMux(enabled: Boolean) {
        context.dataStore.edit { it[Keys.MUX_ENABLED] = enabled }
    }

    suspend fun setFakeDns(enabled: Boolean) {
        context.dataStore.edit { it[Keys.FAKE_DNS] = enabled }
    }

    suspend fun setAllowLanShare(enabled: Boolean) {
        context.dataStore.edit { it[Keys.ALLOW_LAN] = enabled }
    }

    suspend fun setDailyResetSchedule(enabled: Boolean, hour: Int, minute: Int) {
        context.dataStore.edit {
            it[Keys.DAILY_RESET_ENABLED] = enabled
            it[Keys.DAILY_RESET_HOUR] = hour.coerceIn(0, 23)
            it[Keys.DAILY_RESET_MINUTE] = minute.coerceIn(0, 59)
        }
    }

    suspend fun setDirectBypassSubUpdate(enabled: Boolean) {
        context.dataStore.edit { it[Keys.DIRECT_BYPASS_SUB] = enabled }
    }

    suspend fun setLanguage(language: AppLanguage) {
        context.dataStore.edit { it[Keys.LANGUAGE] = language.name }
    }

    suspend fun setThemeMode(mode: AppThemeMode) {
        context.dataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }

    suspend fun dismissBatteryPrompt() {
        context.dataStore.edit { it[Keys.BATTERY_PROMPT_DISMISSED] = true }
    }
}
