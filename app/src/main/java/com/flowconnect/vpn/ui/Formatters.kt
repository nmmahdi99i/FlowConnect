package com.flowconnect.vpn.ui

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

object Formatters {

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        val tb = gb / 1024.0
        return when {
            tb >= 1.0 -> String.format(Locale.US, "%.2f TB", tb)
            gb >= 1.0 -> String.format(Locale.US, "%.1f GB", gb)
            mb >= 1.0 -> String.format(Locale.US, "%.0f MB", mb)
            kb >= 1.0 -> String.format(Locale.US, "%.0f KB", kb)
            else -> "$bytes B"
        }
    }

    fun formatSpeed(bytesPerSec: Long): String {
        val kb = bytesPerSec / 1024.0
        val mb = kb / 1024.0
        return when {
            mb >= 1.0 -> String.format(Locale.US, "%.1f MB/s", mb)
            kb >= 1.0 -> String.format(Locale.US, "%.0f KB/s", kb)
            else -> "$bytesPerSec B/s"
        }
    }

    fun formatRemainingDays(expireTimestampSec: Long): Int? {
        if (expireTimestampSec <= 0L) return null
        val diffSec = expireTimestampSec - (System.currentTimeMillis() / 1000L)
        if (diffSec <= 0L) return 0
        return TimeUnit.SECONDS.toDays(diffSec).toInt().coerceAtLeast(1)
    }

    fun formatTimestampShort(millis: Long): String {
        if (millis <= 0L) return "—"
        val fmt = SimpleDateFormat("HH:mm", Locale.US)
        return fmt.format(Date(millis))
    }

    fun formatDuration(sinceMillis: Long): String {
        if (sinceMillis <= 0L) return "00:00"
        val elapsedSec = ((System.currentTimeMillis() - sinceMillis) / 1000L).coerceAtLeast(0L)
        val hours = elapsedSec / 3600
        val minutes = (elapsedSec % 3600) / 60
        val seconds = elapsedSec % 60
        return if (hours > 0) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun formatCountdown(seconds: Long): String {
        val clamped = seconds.coerceAtLeast(0L)
        return if (clamped >= 60L) {
            val mins = clamped / 60L
            val secs = clamped % 60L
            if (secs == 0L) "${mins}m" else "${mins}m ${secs}s"
        } else {
            "${clamped}s"
        }
    }

    fun formatTime24(hour: Int, minute: Int): String {
        return String.format(Locale.US, "%02d:%02d", hour.coerceIn(0, 23), minute.coerceIn(0, 59))
    }
}
