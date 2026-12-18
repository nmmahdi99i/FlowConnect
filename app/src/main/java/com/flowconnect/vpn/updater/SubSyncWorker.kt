package com.flowconnect.vpn.updater

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.flowconnect.vpn.core.LogBus

class SubSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        return try {
            val manager = SubscriptionFallbackManager(applicationContext)
            val syncedCount = manager.syncAllDueSubscriptions(
                force = false,
                triggeredByResetOrWatchdog = true
            )
            LogBus.info("SubSyncWorker", "Periodic sync finished (updated=$syncedCount)")
            Result.success()
        } catch (e: Exception) {
            LogBus.error("SubSyncWorker", "Periodic sync error: ${e.message}")
            Result.retry()
        }
    }
}
