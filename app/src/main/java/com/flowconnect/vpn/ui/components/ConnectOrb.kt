package com.flowconnect.vpn.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.flowconnect.vpn.R
import com.flowconnect.vpn.data.model.ConnectionState
import com.flowconnect.vpn.ui.Formatters
import com.flowconnect.vpn.ui.theme.LocalFlowColors
import com.flowconnect.vpn.vpn.VpnStatusSnapshot
import kotlinx.coroutines.delay

@Composable
fun ConnectOrb(
    snapshot: VpnStatusSnapshot,
    onToggleClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val flowColors = LocalFlowColors.current
    val haptic = LocalHapticFeedback.current

    val accentColor by animateColorAsState(
        targetValue = when (snapshot.connectionState) {
            ConnectionState.CONNECTED -> flowColors.connected
            ConnectionState.CONNECTING -> flowColors.connecting
            ConnectionState.RECONNECTING,
            ConnectionState.OPTIMIZING,
            ConnectionState.UPDATING_SUB -> flowColors.optimizing
            ConnectionState.DISCONNECTING,
            ConnectionState.DISCONNECTED -> MaterialTheme.colorScheme.primary
        },
        animationSpec = tween(400),
        label = "orbAccent"
    )

    val isBusy = snapshot.connectionState == ConnectionState.CONNECTING ||
        snapshot.connectionState == ConnectionState.RECONNECTING ||
        snapshot.connectionState == ConnectionState.OPTIMIZING ||
        snapshot.connectionState == ConnectionState.UPDATING_SUB ||
        snapshot.connectionState == ConnectionState.DISCONNECTING

    val infiniteTransition = rememberInfiniteTransition(label = "orbPulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 0.96f,
        targetValue = 1.09f,
        animationSpec = infiniteRepeatable(
            animation = tween(1900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseScale"
    )
    val sweepAngle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(1400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "spinnerRotation"
    )

    var durationText by remember { mutableStateOf("00:00") }
    LaunchedEffect(snapshot.connectedSinceMillis, snapshot.isTunnelActive) {
        while (snapshot.isTunnelActive && snapshot.connectedSinceMillis > 0L) {
            durationText = Formatters.formatDuration(snapshot.connectedSinceMillis)
            delay(1000L)
        }
        if (!snapshot.isTunnelActive) durationText = "00:00"
    }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(216.dp)
        ) {
            // Outer breathing aura when connected or busy
            if (snapshot.isTunnelActive || isBusy) {
                Box(
                    modifier = Modifier
                        .size(196.dp)
                        .scale(pulseScale)
                        .clip(CircleShape)
                        .background(
                            Brush.radialGradient(
                                colors = listOf(
                                    accentColor.copy(alpha = 0.28f),
                                    accentColor.copy(alpha = 0.02f)
                                )
                            )
                        )
                )
            }

            // Progress arc ring while connecting / reconnecting / optimizing / syncing
            if (isBusy) {
                Canvas(modifier = Modifier.size(182.dp)) {
                    drawArc(
                        color = accentColor.copy(alpha = 0.22f),
                        startAngle = 0f,
                        sweepAngle = 360f,
                        useCenter = false,
                        style = Stroke(width = 6.dp.toPx())
                    )
                    drawArc(
                        color = accentColor,
                        startAngle = sweepAngle,
                        sweepAngle = 105f,
                        useCenter = false,
                        style = Stroke(width = 6.dp.toPx(), cap = StrokeCap.Round)
                    )
                }
            }

            // Core clickable power orb
            val isOn = snapshot.isTunnelActive
            val orbBg = if (isOn) {
                Brush.verticalGradient(
                    colors = listOf(accentColor, accentColor.copy(alpha = 0.80f))
                )
            } else {
                Brush.verticalGradient(
                    colors = listOf(
                        flowColors.cardElevated,
                        MaterialTheme.colorScheme.surfaceVariant
                    )
                )
            }

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(156.dp)
                    .clip(CircleShape)
                    .background(orbBg)
                    .border(
                        width = 2.dp,
                        color = if (isOn) Color.White.copy(alpha = 0.35f) else flowColors.subtleBorder,
                        shape = CircleShape
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onToggleClick()
                    }
            ) {
                val icon = when (snapshot.connectionState) {
                    ConnectionState.OPTIMIZING -> Icons.Rounded.AutoAwesome
                    ConnectionState.UPDATING_SUB,
                    ConnectionState.RECONNECTING -> Icons.Rounded.Sync
                    else -> Icons.Rounded.PowerSettingsNew
                }
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (isOn) Color.White else accentColor,
                    modifier = Modifier.size(58.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        val statusText = when (snapshot.connectionState) {
            ConnectionState.DISCONNECTED -> stringResource(R.string.state_disconnected)
            ConnectionState.CONNECTING -> stringResource(R.string.state_connecting)
            ConnectionState.CONNECTED -> stringResource(R.string.state_connected)
            ConnectionState.RECONNECTING -> stringResource(R.string.state_reconnecting)
            ConnectionState.OPTIMIZING -> stringResource(R.string.state_optimizing)
            ConnectionState.UPDATING_SUB -> stringResource(R.string.state_updating_sub)
            ConnectionState.DISCONNECTING -> stringResource(R.string.state_disconnecting)
        }

        Text(
            text = statusText,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = if (snapshot.connectionState == ConnectionState.DISCONNECTED) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                accentColor
            }
        )

        Spacer(modifier = Modifier.height(10.dp))

        // Live speed & timer pill while active, or cancel hint while connecting
        if (snapshot.isTunnelActive) {
            Surface(
                shape = RoundedCornerShape(50),
                color = flowColors.cardElevated,
                border = androidx.compose.foundation.BorderStroke(1.dp, flowColors.subtleBorder)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = durationText,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "↓ ${Formatters.formatSpeed(snapshot.downloadSpeedBps)}",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        color = flowColors.connected
                    )
                    Text(
                        text = "↑ ${Formatters.formatSpeed(snapshot.uploadSpeedBps)}",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        } else if (snapshot.connectionState == ConnectionState.CONNECTING) {
            Text(
                text = stringResource(R.string.state_tap_to_cancel),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.height(34.dp)
            )
        } else {
            Spacer(modifier = Modifier.height(34.dp))
        }
    }
}
