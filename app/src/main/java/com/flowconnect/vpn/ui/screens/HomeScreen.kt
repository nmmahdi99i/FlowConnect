package com.flowconnect.vpn.ui.screens

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flowconnect.vpn.R
import com.flowconnect.vpn.data.local.entity.ServerNodeEntity
import com.flowconnect.vpn.data.local.entity.SubscriptionEntity
import com.flowconnect.vpn.data.model.ConnectionState
import com.flowconnect.vpn.data.model.DiagnosticStatus
import com.flowconnect.vpn.data.model.SwitchMode
import com.flowconnect.vpn.data.preferences.UserSettings
import com.flowconnect.vpn.ui.components.ConnectOrb
import com.flowconnect.vpn.ui.components.SubscriptionCard
import com.flowconnect.vpn.ui.theme.LocalFlowColors
import com.flowconnect.vpn.updater.AutoRefreshStatus
import com.flowconnect.vpn.vpn.VpnStatusSnapshot
import com.flowconnect.vpn.vpn.XrayConfigGenerator

@Composable
fun HomeScreen(
    settings: UserSettings,
    vpnState: VpnStatusSnapshot,
    autoRefreshStatus: AutoRefreshStatus,
    subscription: SubscriptionEntity?,
    servers: List<ServerNodeEntity>,
    isSyncingSub: Boolean,
    showBatteryPrompt: Boolean,
    onToggleVpn: () -> Unit,
    onOpenServers: () -> Unit,
    onOpenSettings: () -> Unit,
    onAddSubscription: () -> Unit,
    onManageSubscriptions: () -> Unit,
    onSyncSubscription: () -> Unit,
    onSwitchModeChange: (SwitchMode) -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onDismissBatteryPrompt: () -> Unit,
    onCopyDiagnostic: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val flowColors = LocalFlowColors.current
    val clipboardManager = LocalClipboardManager.current

    val nonDummyServers = remember(servers) {
        servers.filterNot { XrayConfigGenerator.isDummyInfoNode(it) }.ifEmpty { servers }
    }
    val displayedServer = vpnState.activeServer
        ?: servers.firstOrNull { it.id == settings.activeServerId }
        ?: nonDummyServers.firstOrNull { it.isHealthy }
        ?: nonDummyServers.firstOrNull()

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Top Header Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onAddSubscription) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = stringResource(R.string.sub_add_title)
                    )
                }
                IconButton(onClick = onOpenSettings) {
                    Icon(
                        imageVector = Icons.Rounded.Settings,
                        contentDescription = stringResource(R.string.nav_settings)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Top 1/3: Compact Subscription Card (with live retry countdown & exact errors)
        SubscriptionCard(
            subscription = subscription,
            serverCount = servers.size,
            isSyncing = isSyncingSub,
            autoRefreshStatus = autoRefreshStatus,
            onAddClick = onAddSubscription,
            onManageClick = onManageSubscriptions,
            onSyncClick = onSyncSubscription
        )

        // Smart Diagnostic Banner
        val diagMessage = when (vpnState.diagnosticStatus) {
            DiagnosticStatus.NO_PHYSICAL_INTERNET -> stringResource(R.string.diag_no_internet)
            DiagnosticStatus.SUBSCRIPTION_EXPIRED -> stringResource(R.string.diag_sub_expired)
            DiagnosticStatus.TUNNEL_RESET_REFRESHING -> stringResource(R.string.diag_sub_refreshing)
            DiagnosticStatus.NO_SERVERS -> stringResource(R.string.diag_no_servers)
            DiagnosticStatus.CONNECTION_FAILED -> vpnState.errorMessage?.let {
                stringResource(R.string.diag_connect_failed, it)
            }
            DiagnosticStatus.NONE -> null
        }

        if (!diagMessage.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(10.dp))
            var isBannerExpanded by remember(diagMessage) { mutableStateOf(false) }
            val isError = vpnState.diagnosticStatus == DiagnosticStatus.CONNECTION_FAILED ||
                vpnState.diagnosticStatus == DiagnosticStatus.NO_PHYSICAL_INTERNET
            val bannerColor = if (isError) MaterialTheme.colorScheme.error else flowColors.optimizing
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = bannerColor.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, bannerColor.copy(alpha = 0.4f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { isBannerExpanded = !isBannerExpanded }
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.WarningAmber,
                            contentDescription = null,
                            tint = bannerColor,
                            modifier = Modifier
                                .padding(top = 2.dp)
                                .size(18.dp)
                        )
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .then(
                                    if (isBannerExpanded) {
                                        Modifier
                                            .heightIn(max = 220.dp)
                                            .verticalScroll(rememberScrollState())
                                    } else {
                                        Modifier
                                    }
                                )
                        ) {
                            Text(
                                text = diagMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = if (isBannerExpanded) Int.MAX_VALUE else 3,
                                overflow = if (isBannerExpanded) TextOverflow.Clip else TextOverflow.Ellipsis
                            )
                        }
                        IconButton(
                            onClick = {
                                clipboardManager.setText(AnnotatedString(diagMessage))
                                onCopyDiagnostic(diagMessage)
                            },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ContentCopy,
                                contentDescription = stringResource(R.string.action_copy),
                                tint = bannerColor,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        Icon(
                            imageVector = if (isBannerExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null,
                            tint = bannerColor,
                            modifier = Modifier
                                .padding(top = 4.dp)
                                .size(18.dp)
                        )
                    }
                }
            }
        }

        // Progressive Permission Card: Gentle Battery Optimization prompt ONLY after connected
        if (showBatteryPrompt && vpnState.connectionState == ConnectionState.CONNECTED) {
            Spacer(modifier = Modifier.height(10.dp))
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.BatteryAlert,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.perm_battery_title),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = stringResource(R.string.perm_battery_desc),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2
                        )
                    }
                    TextButton(onClick = onDismissBatteryPrompt) {
                        Text(stringResource(R.string.perm_later), fontSize = 12.sp)
                    }
                    TextButton(onClick = onRequestBatteryExemption) {
                        Text(stringResource(R.string.perm_enable), fontSize = 12.sp)
                    }
                }
            }
        }

        // Center: Living Connect Orb
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            ConnectOrb(
                snapshot = vpnState,
                onToggleClick = onToggleVpn
            )
        }

        // Bottom 1/3 (Thumb Zone): Active Server Selector Capsule
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .clickable { onOpenServers() },
            shape = RoundedCornerShape(18.dp),
            color = flowColors.cardElevated,
            border = BorderStroke(1.dp, flowColors.subtleBorder)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.Dns,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    val primaryTitle = when {
                        settings.autoSelectBestServer && !vpnState.isTunnelActive ->
                            stringResource(R.string.servers_auto_best)
                        displayedServer != null -> displayedServer.name
                        else -> stringResource(R.string.servers_empty)
                    }
                    Text(
                        text = primaryTitle,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val pingVal = if (vpnState.isTunnelActive && vpnState.activePingMs > 0) {
                        vpnState.activePingMs
                    } else {
                        displayedServer?.latencyMs ?: ServerNodeEntity.LATENCY_UNTESTED
                    }
                    if (pingVal > 0) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            val dotColor = when {
                                pingVal <= 180 -> flowColors.pingGood
                                pingVal <= 450 -> flowColors.pingMedium
                                else -> flowColors.pingBad
                            }
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(dotColor)
                            )
                            Text(
                                text = stringResource(R.string.servers_ping_ms, pingVal),
                                style = MaterialTheme.typography.labelSmall,
                                color = dotColor
                            )
                        }
                    } else if (pingVal < 0) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(flowColors.pingBad)
                            )
                            Text(
                                text = stringResource(R.string.servers_ping_timeout),
                                style = MaterialTheme.typography.labelSmall,
                                color = flowColors.pingBad
                            )
                        }
                    }
                }
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowUp,
                    contentDescription = stringResource(R.string.nav_servers),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Bottom Thumb Zone: 3-Mode Auto-Switch Segmented Pill (Smart / Stable / Locked)
        SwitchModeBar(
            selectedMode = settings.switchMode,
            onSelectMode = onSwitchModeChange
        )

        Spacer(modifier = Modifier.height(10.dp))

        // Subtle Brand Credit Footer
        Text(
            text = stringResource(R.string.powered_by),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
        )
    }
}

@Composable
private fun SwitchModeBar(
    selectedMode: SwitchMode,
    onSelectMode: (SwitchMode) -> Unit
) {
    val flowColors = LocalFlowColors.current
    val modes = listOf(
        SwitchMode.AUTO_FASTEST to R.string.mode_auto_fastest,
        SwitchMode.FAILOVER_ONLY to R.string.mode_failover_only,
        SwitchMode.MANUAL_LOCK to R.string.mode_manual_lock
    )

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = flowColors.cardElevated,
        border = BorderStroke(1.dp, flowColors.subtleBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            modes.forEach { (mode, labelRes) ->
                val isSelected = mode == selectedMode
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.surface.copy(alpha = 0f)
                        )
                        .clickable { onSelectMode(mode) }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(labelRes),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            }
        }
    }
}
