package com.flowconnect.vpn.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import com.flowconnect.vpn.data.model.AppThemeMode

@Immutable
data class FlowSemanticColors(
    val connected: Color,
    val connecting: Color,
    val optimizing: Color,
    val disconnected: Color,
    val pingGood: Color,
    val pingMedium: Color,
    val pingBad: Color,
    val cardElevated: Color,
    val subtleBorder: Color
)

private val DarkFlowColors = FlowSemanticColors(
    connected = Color(0xFF10B981),
    connecting = Color(0xFF38BDF8),
    optimizing = Color(0xFFF59E0B),
    disconnected = Color(0xFF64748B),
    pingGood = Color(0xFF22C55E),
    pingMedium = Color(0xFFF59E0B),
    pingBad = Color(0xFFEF4444),
    cardElevated = Color(0xFF131C2E),
    subtleBorder = Color(0xFF22304A)
)

private val LightFlowColors = FlowSemanticColors(
    connected = Color(0xFF059669),
    connecting = Color(0xFF0284C7),
    optimizing = Color(0xFFD97706),
    disconnected = Color(0xFF64748B),
    pingGood = Color(0xFF16A34A),
    pingMedium = Color(0xFFD97706),
    pingBad = Color(0xFFDC2626),
    cardElevated = Color(0xFFFFFFFF),
    subtleBorder = Color(0xFFE2E8F0)
)

val LocalFlowColors = staticCompositionLocalOf { DarkFlowColors }

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFF38BDF8),
    onPrimary = Color(0xFF041421),
    primaryContainer = Color(0xFF0E2A47),
    onPrimaryContainer = Color(0xFFBAE6FD),
    secondary = Color(0xFF10B981),
    onSecondary = Color(0xFF022C22),
    secondaryContainer = Color(0xFF0B352A),
    onSecondaryContainer = Color(0xFFA7F3D0),
    tertiary = Color(0xFFF59E0B),
    onTertiary = Color(0xFF271700),
    background = Color(0xFF080E1A),
    onBackground = Color(0xFFF1F5F9),
    surface = Color(0xFF0F172A),
    onSurface = Color(0xFFF1F5F9),
    surfaceVariant = Color(0xFF172236),
    onSurfaceVariant = Color(0xFF94A3B8),
    outline = Color(0xFF293854),
    error = Color(0xFFF87171),
    onError = Color(0xFF450A0A)
)

private val LightColorScheme = lightColorScheme(
    primary = Color(0xFF0284C7),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE0F2FE),
    onPrimaryContainer = Color(0xFF0C4A6E),
    secondary = Color(0xFF059669),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD1FAE5),
    onSecondaryContainer = Color(0xFF065F46),
    tertiary = Color(0xFFD97706),
    onTertiary = Color(0xFFFFFFFF),
    background = Color(0xFFF4F7FB),
    onBackground = Color(0xFF0F172A),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFEBF0F7),
    onSurfaceVariant = Color(0xFF475569),
    outline = Color(0xFFCBD5E1),
    error = Color(0xFFDC2626),
    onError = Color(0xFFFFFFFF)
)

@Composable
fun FlowConnectTheme(
    themeMode: AppThemeMode,
    content: @Composable () -> Unit
) {
    val isDark = when (themeMode) {
        AppThemeMode.DARK -> true
        AppThemeMode.LIGHT -> false
        AppThemeMode.SYSTEM -> isSystemInDarkTheme()
    }

    val colorScheme = if (isDark) DarkColorScheme else LightColorScheme
    val semanticColors = if (isDark) DarkFlowColors else LightFlowColors

    CompositionLocalProvider(LocalFlowColors provides semanticColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            content = content
        )
    }
}
