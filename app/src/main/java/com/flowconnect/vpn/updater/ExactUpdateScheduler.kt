package com.flowconnect.vpn.updater

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.flowconnect.vpn.FlowConnectApp
import com.flowconnect.vpn.core.AppConfig
import com.flowconnect.vpn.core.LogBus
import java.util.Calendar
import java.util.concurrent.TimeUnit
import kotlin.random.Random

object ExactUpdateScheduler {

    private const val ALARM_REQUEST_CODE = 4301
    private const val PERIODIC_WORK_NAME = "flowconnect_periodic_sub_sync"

    /**
     * Schedules Layer 1 (Exact Daily Reset Alarm with jitter), Layer 2 (Periodic WorkManager),
     * and Layer 3 (Physical Network Recovery callback wired to SubscriptionAutoRefreshManager).
     */
    fun scheduleAll(context: Context, resetHour: Int, resetMinute: Int, dailyEnabled: Boolean) {
        if (dailyEnabled) {
            scheduleNextDailyAlarm(context, resetHour, resetMinute)
        } else {
            cancelDailyAlarm(context)
        }
        schedulePeriodicBackupWorker(context)
        registerNetworkRecoveryMonitor(context)
    }

    fun scheduleNextDailyAlarm(context: Context, resetHour: Int, resetMinute: Int) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val triggerAtMillis = computeNextResetTriggerMillis(resetHour, resetMinute)
        val pendingIntent = buildAlarmPendingIntent(context)

        val canScheduleExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager.canScheduleExactAlarms()
        } else {
            true
        }

        try {
            if (canScheduleExact) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pendingIntent
                )
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pendingIntent
                )
            }
            val cal = Calendar.getInstance().apply { timeInMillis = triggerAtMillis }
            LogBus.info(
                "Scheduler",
                "Next daily reset alarm set for %02d:%02d".format(
                    cal.get(Calendar.HOUR_OF_DAY),
                    cal.get(Calendar.MINUTE)
                )
            )
        } catch (e: SecurityException) {
            runCatching {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
            }
            LogBus.error("Scheduler", "Exact alarm fallback used: ${e.message}")
        }
    }

    fun cancelDailyAlarm(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        alarmManager.cancel(buildAlarmPendingIntent(context))
    }

    private fun schedulePeriodicBackupWorker(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val request = PeriodicWorkRequestBuilder<SubSyncWorker>(
            repeatInterval = 1,
            repeatIntervalTimeUnit = TimeUnit.HOURS
        )
            .setConstraints(constraints)
            .build()

        runCatching {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }.onFailure {
            LogBus.error("Scheduler", "Failed to enqueue WorkManager periodic sync: ${it.message}")
        }
    }

    /**
     * Layer 3: Whenever physical internet returns (Wi-Fi/Cellular), immediately notifies
     * SubscriptionAutoRefreshManager to reset any paused backoff and sync stale subscriptions.
     */
    fun registerNetworkRecoveryMonitor(context: Context) {
        DirectNetworkClient.ensurePhysicalNetworkTracker(context.applicationContext) {
            runCatching {
                FlowConnectApp.instance.autoRefreshManager.onPhysicalNetworkAvailable()
            }
        }
    }

    /**
     * Returns true if the most recent occurrence of [resetHour]:[resetMinute] happened
     * AFTER [lastUpdatedMillis] (meaning today's or yesterday's post-reset update was missed).
     */
    fun isStaleAfterDailyReset(
        lastUpdatedMillis: Long,
        resetHour: Int,
        resetMinute: Int,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        if (lastUpdatedMillis <= 0L) return true
        val mostRecentReset = Calendar.getInstance().apply {
            timeInMillis = nowMillis
            set(Calendar.HOUR_OF_DAY, resetHour)
            set(Calendar.MINUTE, resetMinute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis > nowMillis) {
                add(Calendar.DAY_OF_YEAR, -1)
            }
        }.timeInMillis

        return lastUpdatedMillis < mostRecentReset
    }

    private fun computeNextResetTriggerMillis(resetHour: Int, resetMinute: Int): Long {
        val jitterMinutes = Random.nextInt(0, AppConfig.RESET_JITTER_MAX_MINUTES + 1)
        val jitterSeconds = Random.nextInt(0, 59)
        val now = System.currentTimeMillis()

        val target = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, resetHour)
            set(Calendar.MINUTE, resetMinute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.MINUTE, jitterMinutes)
            add(Calendar.SECOND, jitterSeconds)
            if (timeInMillis <= now + 30_000L) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        return target.timeInMillis
    }

    private fun buildAlarmPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, UpdateAlarmReceiver::class.java)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, ALARM_REQUEST_CODE, intent, flags)
    }
}
