package com.flowconnect.vpn.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarOutline
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flowconnect.vpn.R
import com.flowconnect.vpn.data.local.entity.ServerNodeEntity
import com.flowconnect.vpn.ui.theme.LocalFlowColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServersBottomSheet(
    servers: List<ServerNodeEntity>,
    activeServerId: Long,
    autoBestSelected: Boolean,
    proModeEnabled: Boolean,
    isTestingPings: Boolean,
    isSyncingSub: Boolean,
    onSelectAutoBest: () -> Unit,
    onSelectServer: (ServerNodeEntity) -> Unit,
    onToggleFavorite: (ServerNodeEntity) -> Unit,
    onTestAllPings: () -> Unit,
    onSyncSub: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val flowColors = LocalFlowColors.current
    var selectedCountry by remember { mutableStateOf<String?>(null) }

    val countryFilters = remember(servers) {
        servers.map { it.countryCode to it.flagEmoji }
            .distinctBy { it.first }
            .filter { it.first != "UN" }
    }

    val filteredServers = remember(servers, selectedCountry) {
        val base = if (selectedCountry == null) servers else servers.filter { it.countryCode == selectedCountry }
        base.sortedByDescending { it.isFavorite }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .padding(horizontal = 16.dp)
        ) {
            // Header row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "${stringResource(R.string.servers_title)} (${servers.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onSyncSub, enabled = !isSyncingSub) {
                        if (isSyncingSub) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Sync,
                                contentDescription = stringResource(R.string.sub_update_now),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    TextButton(
                        onClick = onTestAllPings,
                        enabled = !isTestingPings && servers.isNotEmpty()
                    ) {
                        if (isTestingPings) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(modifier = Modifier.width(6.dp))
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Speed,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                        }
                        Text(text = stringResource(R.string.servers_test_all))
                    }
                }
            }

            // Optional country filter chips
            if (countryFilters.size > 1) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(vertical = 6.dp)
                ) {
                    item {
                        FilterChip(
                            selected = selectedCountry == null,
                            onClick = { selectedCountry = null },
                            label = { Text("All") }
                        )
                    }
                    items(countryFilters) { (code, flag) ->
                        FilterChip(
                            selected = selectedCountry == code,
                            onClick = { selectedCountry = if (selectedCountry == code) null else code },
                            label = { Text("$flag $code") }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Auto (Fastest) pinned row
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable {
                        onSelectAutoBest()
                        onDismiss()
                    },
                shape = RoundedCornerShape(14.dp),
                color = if (autoBestSelected) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
                } else {
                    flowColors.cardElevated
                },
                border = BorderStroke(
                    width = 1.dp,
                    color = if (autoBestSelected) MaterialTheme.colorScheme.primary else flowColors.subtleBorder
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AutoAwesome,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.servers_auto_best),
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = stringResource(R.string.mode_auto_fastest_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (autoBestSelected) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            HorizontalDivider(color = flowColors.subtleBorder)
            Spacer(modifier = Modifier.height(8.dp))

            if (filteredServers.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 36.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.servers_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 28.dp)
                ) {
                    items(filteredServers, key = { it.id }) { node ->
                        val isSelected = !autoBestSelected && node.id == activeServerId
                        ServerRowItem(
                            node = node,
                            isSelected = isSelected,
                            proModeEnabled = proModeEnabled,
                            onClick = {
                                onSelectServer(node)
                                onDismiss()
                            },
                            onToggleFavorite = { onToggleFavorite(node) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ServerRowItem(
    node: ServerNodeEntity,
    isSelected: Boolean,
    proModeEnabled: Boolean,
    onClick: () -> Unit,
    onToggleFavorite: () -> Unit
) {
    val flowColors = LocalFlowColors.current
    val pingColor = when {
        node.latencyMs in 1..180 -> flowColors.pingGood
        node.latencyMs in 181..450 -> flowColors.pingMedium
        node.latencyMs > 450 || node.latencyMs == -2 -> flowColors.pingBad
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable { onClick() },
        shape = RoundedCornerShape(14.dp),
        color = if (isSelected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
        } else {
            flowColors.cardElevated
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (isSelected) MaterialTheme.colorScheme.primary else flowColors.subtleBorder
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text = node.flagEmoji, fontSize = 22.sp)
            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = node.cleanName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (proModeEnabled && node.transportTag.isNotBlank()) {
                    Text(
                        text = "${node.transportTag} • ${node.address}:${node.port}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // Ping indicator
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(pingColor)
                )
                val pingLabel = when {
                    node.latencyMs > 0 -> stringResource(R.string.servers_ping_ms, node.latencyMs)
                    node.latencyMs == -2 -> stringResource(R.string.servers_ping_timeout)
                    else -> "—"
                }
                Text(
                    text = pingLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = pingColor
                )
            }

            IconButton(
                onClick = onToggleFavorite,
                modifier = Modifier.size(34.dp)
            ) {
                Icon(
                    imageVector = if (node.isFavorite) Icons.Rounded.Star else Icons.Rounded.StarOutline,
                    contentDescription = null,
                    tint = if (node.isFavorite) flowColors.optimizing else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}
