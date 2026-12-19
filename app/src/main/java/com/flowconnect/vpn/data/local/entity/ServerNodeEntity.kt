package com.flowconnect.vpn.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.flowconnect.vpn.data.model.ProtocolType

@Entity(
    tableName = "server_nodes",
    foreignKeys = [
        ForeignKey(
            entity = SubscriptionEntity::class,
            parentColumns = ["id"],
            childColumns = ["subscriptionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["subscriptionId"])]
)
data class ServerNodeEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val subscriptionId: Long,
    val protocol: ProtocolType,
    val rawUri: String,
    val name: String,                   // Exact remark from subscription URI (fallback: host:port)
    val address: String,
    val port: Int,
    val transportTag: String = "",      // e.g. "VLESS • REALITY • TCP" shown in Pro Mode
    val latencyMs: Int = LATENCY_UNTESTED, // 0 = untested, -1 = timeout/failed, >0 = real ms
    val lastTestedMillis: Long = 0L,
    val isFavorite: Boolean = false,
    val sortOrder: Int = 0
) {
    val isHealthy: Boolean
        get() = latencyMs in 1..15000

    val isTimeout: Boolean
        get() = latencyMs < 0

    companion object {
        const val LATENCY_UNTESTED = 0
        const val LATENCY_TIMEOUT = -1
    }
}
