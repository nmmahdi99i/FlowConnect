package com.flowconnect.vpn.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.flowconnect.vpn.data.local.entity.ServerNodeEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ServerNodeDao {
    @Query(
        """
        SELECT * FROM server_nodes
        WHERE subscriptionId = :subscriptionId
        ORDER BY 
            CASE WHEN latencyMs > 0 THEN 0 WHEN latencyMs = -1 THEN 1 ELSE 2 END ASC,
            CASE WHEN latencyMs > 0 THEN latencyMs ELSE 999999 END ASC,
            sortOrder ASC
        """
    )
    fun observeBySubscription(subscriptionId: Long): Flow<List<ServerNodeEntity>>

    @Query("SELECT * FROM server_nodes WHERE subscriptionId = :subscriptionId ORDER BY sortOrder ASC")
    suspend fun getBySubscription(subscriptionId: Long): List<ServerNodeEntity>

    @Query("SELECT * FROM server_nodes ORDER BY sortOrder ASC")
    suspend fun getAll(): List<ServerNodeEntity>

    @Query("SELECT * FROM server_nodes WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): ServerNodeEntity?

    @Query("SELECT * FROM server_nodes WHERE id = :id LIMIT 1")
    fun observeById(id: Long): Flow<ServerNodeEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(nodes: List<ServerNodeEntity>)

    @Query("DELETE FROM server_nodes WHERE subscriptionId = :subscriptionId")
    suspend fun deleteBySubscription(subscriptionId: Long)

    @Query("UPDATE server_nodes SET latencyMs = :latencyMs, lastTestedMillis = :testedAt WHERE id = :nodeId")
    suspend fun updateLatency(nodeId: Long, latencyMs: Int, testedAt: Long = System.currentTimeMillis())

    @Query("UPDATE server_nodes SET isFavorite = :favorite WHERE id = :nodeId")
    suspend fun updateFavorite(nodeId: Long, favorite: Boolean)

    @Transaction
    suspend fun replaceSubscriptionNodes(subscriptionId: Long, newNodes: List<ServerNodeEntity>) {
        deleteBySubscription(subscriptionId)
        insertAll(newNodes)
    }
}
