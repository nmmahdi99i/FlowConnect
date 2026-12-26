package com.flowconnect.vpn.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.flowconnect.vpn.R
import com.flowconnect.vpn.data.local.entity.SubscriptionEntity
import com.flowconnect.vpn.data.model.SubscriptionSyncStatus
import com.flowconnect.vpn.ui.Formatters
import com.flowconnect.vpn.ui.theme.LocalFlowColors
import com.flowconnect.vpn.updater.AutoRefreshStatus

@Composable
fun SubscriptionCard(
    subscription: SubscriptionEntity?,
    serverCount: Int,
    isSyncing: Boolean,
    autoRefreshStatus: AutoRefreshStatus = AutoRefreshStatus(),
    onAddClick: () -> Unit,
    onManageClick: () -> Unit,
    onSyncClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val flowColors = LocalFlowColors.current

    if (subscription == null) {
        Surface(
            modifier = modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .clickable { onAddClick() },
            shape = RoundedCornerShape(20.dp),
            color = flowColors.cardElevated,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f))
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.sub_add_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.diag_no_servers),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (isSyncing) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = stringResource(R.string.sub_add_title),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
        return
    }

    val remainingDays = Formatters.formatRemainingDays(subscription.expireTimestampSec)
    val hasTrafficInfo = subscription.totalBytes > 0L
    val isThisSubAutoRefreshing = autoRefreshStatus.subscriptionId == subscription.id
    val showSpinner = isSyncing || (isThisSubAutoRefreshing && autoRefreshStatus.status == SubscriptionSyncStatus.SYNCING)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .clickable { onManageClick() },
        shape = RoundedCornerShape(20.dp),
        color = flowColors.cardElevated,
        border = BorderStroke(1.dp, flowColors.subtleBorder)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = subscription.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Icon(
                        imageVector = Icons.Rounded.UnfoldMore,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .padding(start = 4.dp)
                            .size(18.dp)
                    )
                }

                if (!subscription.primaryUrl.startsWith("manual://")) {
                    IconButton(
                        onClick = onSyncClick,
                        enabled = !showSpinner,
                        modifier = Modifier.size(34.dp)
                    ) {
                        if (showSpinner) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Sync,
                                contentDescription = stringResource(R.string.sub_update_now),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }

            if (hasTrafficInfo) {
                Spacer(modifier = Modifier.height(8.dp))
                val barColor = when {
                    subscription.usageFraction >= 0.90f -> flowColors.optimizing
                    else -> MaterialTheme.colorScheme.primary
                }
                LinearProgressIndicator(
                    progress = { (1f - subscription.usageFraction).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(50)),
                    color = barColor,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val leftMeta = if (hasTrafficInfo) {
                    stringResource(R.string.sub_remaining_data, Formatters.formatBytes(subscription.remainingBytes))
                } else {
                    "$serverCount ${stringResource(R.string.nav_servers)}"
                }

                Text(
                    text = leftMeta,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                val rightMeta = when {
                    remainingDays != null -> stringResource(R.string.sub_remaining_days, remainingDays)
                    subscription.lastUpdatedMillis > 0L -> stringResource(
                        R.string.sub_last_updated,
                        Formatters.formatTimestampShort(subscription.lastUpdatedMillis)
                    )
                    !subscription.primaryUrl.startsWith("manual://") -> stringResource(R.string.sub_pending_sync)
                    else -> stringResource(R.string.sub_unlimited)
                }

                Text(
                    text = rightMeta,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (remainingDays != null && remainingDays <= 2) {
                        flowColors.optimizing
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }

            if (subscription.announcement.isNotBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = subscription.announcement,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // Live Auto-Refresh Backoff Countdown Status (10s -> 20s -> 40s -> 80s -> 160s -> 320s -> 5m -> 10s...)
            if (isThisSubAutoRefreshing && autoRefreshStatus.status == SubscriptionSyncStatus.RETRYING) {
                Spacer(modifier = Modifier.height(6.dp))
                val countdown = Formatters.formatCountdown(autoRefreshStatus.remainingSeconds)
                val retryLabel = if (autoRefreshStatus.isCooldownCycle) {
                    stringResource(R.string.sub_retrying_cooldown, countdown)
                } else {
                    stringResource(R.string.sub_retrying_in, countdown)
                }
                Text(
                    text = retryLabel,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    color = flowColors.optimizing,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            } else if (isThisSubAutoRefreshing && autoRefreshStatus.status == SubscriptionSyncStatus.PAUSED_OFFLINE) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.sub_paused_offline),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    color = flowColors.optimizing,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (!subscription.lastUpdateError.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.sub_sync_failed, subscription.lastUpdateError),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
