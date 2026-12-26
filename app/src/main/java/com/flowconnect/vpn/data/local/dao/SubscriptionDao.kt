package com.flowconnect.vpn.data.local.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.flowconnect.vpn.data.local.entity.SubscriptionEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface SubscriptionDao {
    @Query("SELECT * FROM subscriptions ORDER BY id ASC")
    fun observeAll(): Flow<List<SubscriptionEntity>>

    @Query("SELECT * FROM subscriptions ORDER BY id ASC")
    suspend fun getAll(): List<SubscriptionEntity>

    @Query("SELECT * FROM subscriptions WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): SubscriptionEntity?

    // Always falls back to first row if none is flagged isSelected = 1, preventing phantom empty states.
    @Query("SELECT * FROM subscriptions ORDER BY isSelected DESC, id ASC LIMIT 1")
    fun observeSelected(): Flow<SubscriptionEntity?>

    @Query("SELECT * FROM subscriptions ORDER BY isSelected DESC, id ASC LIMIT 1")
    suspend fun getSelected(): SubscriptionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(subscription: SubscriptionEntity): Long

    @Update
    suspend fun update(subscription: SubscriptionEntity)

    @Delete
    suspend fun delete(subscription: SubscriptionEntity)

    @Query("UPDATE subscriptions SET isSelected = 0")
    suspend fun clearSelection()

    @Query("UPDATE subscriptions SET isSelected = 1 WHERE id = :id")
    suspend fun selectById(id: Long)

    @Transaction
    suspend fun insertAndSelect(subscription: SubscriptionEntity): Long {
        clearSelection()
        return insert(subscription.copy(isSelected = true))
    }

    @Transaction
    suspend fun selectOnly(id: Long) {
        clearSelection()
        selectById(id)
    }
}
