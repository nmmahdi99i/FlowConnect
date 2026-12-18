package com.flowconnect.vpn.updater

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.flowconnect.vpn.FlowConnectApp
import com.flowconnect.vpn.core.LogBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class UpdateAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val pendingResult = goAsync()
        val appContext = context.applicationContext

        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                LogBus.info("ResetAlarm", "Daily reset alarm fired — running direct subscription sync")
                val manager = SubscriptionFallbackManager(appContext)
                manager.syncAllDueSubscriptions(force = true, triggeredByResetOrWatchdog = true)

                val settings = FlowConnectApp.instance.preferences.currentSettings()
                if (settings.dailyResetScheduleEnabled) {
                    ExactUpdateScheduler.scheduleNextDailyAlarm(
                        context = appContext,
                        resetHour = settings.dailyResetHour,
                        resetMinute = settings.dailyResetMinute
                    )
                }
            } catch (e: Exception) {
                LogBus.error("ResetAlarm", "Alarm execution failed: ${e.message}")
            } finally {
                pendingResult.finish()
            }
        }
    }
}
