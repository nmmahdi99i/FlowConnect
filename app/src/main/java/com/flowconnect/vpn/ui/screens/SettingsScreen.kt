package com.flowconnect.vpn.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.flowconnect.vpn.BuildConfig
import com.flowconnect.vpn.R
import com.flowconnect.vpn.data.model.AppLanguage
import com.flowconnect.vpn.data.model.AppThemeMode
import com.flowconnect.vpn.data.preferences.UserSettings
import com.flowconnect.vpn.ui.Formatters
import com.flowconnect.vpn.ui.theme.LocalFlowColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    settings: UserSettings,
    onBack: () -> Unit,
    onIranDirectChange: (Boolean) -> Unit,
    onOpenSplitTunnel: () -> Unit,
    onDirectBypassSubChange: (Boolean) -> Unit,
    onDailyResetToggle: (Boolean) -> Unit,
    onOpenResetTimePicker: () -> Unit,
    onLanguageChange: (AppLanguage) -> Unit,
    onThemeChange: (AppThemeMode) -> Unit,
    onProModeChange: (Boolean) -> Unit,
    onFragmentChange: (Boolean) -> Unit,
    onAllowLanChange: (Boolean) -> Unit,
    onFakeDnsChange: (Boolean) -> Unit,
    onMuxChange: (Boolean) -> Unit,
    onBypassLanChange: (Boolean) -> Unit,
    onOpenLogs: () -> Unit,
    onOpenTelegram: () -> Unit
) {
    val flowColors = LocalFlowColors.current

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.nav_settings),
                        fontWeight = FontWeight.Bold
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = null
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Section 1: General
            SectionCard(title = stringResource(R.string.settings_general)) {
                SwitchSettingRow(
                    title = stringResource(R.string.settings_iran_direct),
                    subtitle = stringResource(R.string.settings_iran_direct_desc),
                    checked = settings.iranDirectEnabled,
                    onCheckedChange = onIranDirectChange
                )
                HorizontalDivider(color = flowColors.subtleBorder)
                ActionSettingRow(
                    title = stringResource(R.string.settings_split_tunnel),
                    subtitle = stringResource(R.string.settings_split_tunnel_desc),
                    icon = Icons.Rounded.Apps,
                    trailingText = if (settings.splitTunnelPackages.isEmpty()) null else "${settings.splitTunnelPackages.size}",
                    onClick = onOpenSplitTunnel
                )
                HorizontalDivider(color = flowColors.subtleBorder)
                SwitchSettingRow(
                    title = stringResource(R.string.settings_auto_update),
                    subtitle = stringResource(R.string.settings_auto_update_desc),
                    checked = settings.dailyResetScheduleEnabled && settings.directBypassSubUpdate,
                    onCheckedChange = { enabled ->
                        onDailyResetToggle(enabled)
                        onDirectBypassSubChange(enabled)
                    }
                )
                if (settings.dailyResetScheduleEnabled) {
                    HorizontalDivider(color = flowColors.subtleBorder)
                    ActionSettingRow(
                        title = stringResource(R.string.settings_daily_reset_time),
                        subtitle = null,
                        icon = Icons.Rounded.Schedule,
                        trailingText = Formatters.formatTime24(settings.dailyResetHour, settings.dailyResetMinute),
                        onClick = onOpenResetTimePicker
                    )
                }
            }

            // Section 2: Language & Theme
            SectionCard(title = "${stringResource(R.string.settings_language)} • ${stringResource(R.string.settings_theme)}") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = stringResource(R.string.settings_language),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = settings.language == AppLanguage.PERSIAN,
                            onClick = { onLanguageChange(AppLanguage.PERSIAN) },
                            label = { Text("فارسی") }
                        )
                        FilterChip(
                            selected = settings.language == AppLanguage.ENGLISH,
                            onClick = { onLanguageChange(AppLanguage.ENGLISH) },
                            label = { Text("English") }
                        )
                        FilterChip(
                            selected = settings.language == AppLanguage.SYSTEM,
                            onClick = { onLanguageChange(AppLanguage.SYSTEM) },
                            label = { Text(stringResource(R.string.settings_theme_system)) }
                        )
                    }

                    Text(
                        text = stringResource(R.string.settings_theme),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = settings.themeMode == AppThemeMode.DARK,
                            onClick = { onThemeChange(AppThemeMode.DARK) },
                            label = { Text(stringResource(R.string.settings_theme_dark)) }
                        )
                        FilterChip(
                            selected = settings.themeMode == AppThemeMode.LIGHT,
                            onClick = { onThemeChange(AppThemeMode.LIGHT) },
                            label = { Text(stringResource(R.string.settings_theme_light)) }
                        )
                        FilterChip(
                            selected = settings.themeMode == AppThemeMode.SYSTEM,
                            onClick = { onThemeChange(AppThemeMode.SYSTEM) },
                            label = { Text(stringResource(R.string.settings_theme_system)) }
                        )
                    }
                }
            }

            // Section 3: Two-Tier Pro Mode
            SectionCard(title = stringResource(R.string.settings_pro_mode)) {
                SwitchSettingRow(
                    title = stringResource(R.string.settings_pro_mode),
                    subtitle = stringResource(R.string.settings_pro_mode_desc),
                    checked = settings.proModeEnabled,
                    onCheckedChange = onProModeChange
                )

                AnimatedVisibility(visible = settings.proModeEnabled) {
                    Column {
                        HorizontalDivider(color = flowColors.subtleBorder)
                        SwitchSettingRow(
                            title = stringResource(R.string.settings_fragment),
                            subtitle = stringResource(R.string.settings_fragment_desc),
                            checked = settings.fragmentEnabled,
                            onCheckedChange = onFragmentChange
                        )
                        HorizontalDivider(color = flowColors.subtleBorder)
                        SwitchSettingRow(
                            title = stringResource(R.string.settings_allow_lan),
                            subtitle = stringResource(R.string.settings_allow_lan_desc),
                            checked = settings.allowLanShare,
                            onCheckedChange = onAllowLanChange
                        )
                        HorizontalDivider(color = flowColors.subtleBorder)
                        SwitchSettingRow(
                            title = stringResource(R.string.settings_bypass_lan),
                            subtitle = null,
                            checked = settings.bypassLanEnabled,
                            onCheckedChange = onBypassLanChange
                        )
                        HorizontalDivider(color = flowColors.subtleBorder)
                        SwitchSettingRow(
                            title = stringResource(R.string.settings_fakedns),
                            subtitle = null,
                            checked = settings.fakeDnsEnabled,
                            onCheckedChange = onFakeDnsChange
                        )
                        HorizontalDivider(color = flowColors.subtleBorder)
                        SwitchSettingRow(
                            title = stringResource(R.string.settings_mux),
                            subtitle = null,
                            checked = settings.muxEnabled,
                            onCheckedChange = onMuxChange
                        )
                        HorizontalDivider(color = flowColors.subtleBorder)
                        ActionSettingRow(
                            title = stringResource(R.string.settings_view_logs),
                            subtitle = null,
                            icon = Icons.Rounded.Terminal,
                            trailingText = null,
                            onClick = onOpenLogs
                        )
                    }
                }
            }

            // Section 4: About & Brand Credit (Powered By MMDQb / @MMDQb)
            SectionCard(title = stringResource(R.string.about_section)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${stringResource(R.string.app_name)} v${BuildConfig.VERSION_NAME}",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = stringResource(R.string.powered_by),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }

                    HorizontalDivider(color = flowColors.subtleBorder)

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onOpenTelegram() }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.Send,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = stringResource(R.string.about_telegram),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                        Text(
                            text = stringResource(R.string.telegram_handle),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(18.dp))
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    val flowColors = LocalFlowColors.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 6.dp, bottom = 6.dp)
        )
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = flowColors.cardElevated,
            border = BorderStroke(1.dp, flowColors.subtleBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                content()
            }
        }
    }
}

@Composable
private fun SwitchSettingRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Spacer(modifier = Modifier.width(10.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun ActionSettingRow(
    title: String,
    subtitle: String?,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    trailingText: String?,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (!trailingText.isNullOrBlank()) {
            Text(
                text = trailingText,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}
