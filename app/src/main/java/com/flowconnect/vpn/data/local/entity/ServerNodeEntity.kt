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
    val rawName: String,
    val cleanName: String,
    val countryCode: String = "UN",
    val flagEmoji: String = "\uD83C\uDF10",
    val address: String,
    val port: Int,
    val transportTag: String = "",      // e.g. "VLESS • Reality • TCP" shown in Pro Mode
    val latencyMs: Int = -1,            // -1 = untested, -2 = timeout/dead, >=0 = valid ms
    val lastTestedMillis: Long = 0L,
    val isFavorite: Boolean = false,
    val sortOrder: Int = 0
) {
    val isHealthy: Boolean
        get() = latencyMs in 1..4999
}
