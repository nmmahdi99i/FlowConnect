package com.flowconnect.vpn.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "subscriptions")
data class SubscriptionEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val name: String,
    val primaryUrl: String,
    val backupUrls: List<String> = emptyList(),
    val uploadBytes: Long = 0L,
    val downloadBytes: Long = 0L,
    val totalBytes: Long = 0L,          // 0 means unknown or unlimited
    val expireTimestampSec: Long = 0L,  // 0 means unlimited / not provided
    val announcement: String = "",
    val lastUpdatedMillis: Long = 0L,
    val lastSuccessfulUrl: String = "",
    val lastUpdateError: String? = null,
    val autoUpdateEnabled: Boolean = true,
    val updateIntervalMinutes: Int = 60,
    val isSelected: Boolean = false
) {
    val usedBytes: Long
        get() = (uploadBytes + downloadBytes).coerceAtLeast(0L)

    val remainingBytes: Long
        get() = if (totalBytes > 0L) (totalBytes - usedBytes).coerceAtLeast(0L) else -1L

    val usageFraction: Float
        get() = if (totalBytes > 0L) (usedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f

    val isTrafficExhausted: Boolean
        get() = totalBytes > 0L && usedBytes >= totalBytes

    val isTimeExpired: Boolean
        get() = expireTimestampSec > 0L && (System.currentTimeMillis() / 1000L) >= expireTimestampSec

    val isExpired: Boolean
        get() = isTrafficExhausted || isTimeExpired
}
