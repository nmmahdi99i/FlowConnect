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

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        val pendingResult = goAsync()
        val appContext = context.applicationContext

        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val settings = FlowConnectApp.instance.preferences.currentSettings()
                ExactUpdateScheduler.scheduleAll(
                    context = appContext,
                    resetHour = settings.dailyResetHour,
                    resetMinute = settings.dailyResetMinute,
                    dailyEnabled = settings.dailyResetScheduleEnabled
                )
                LogBus.info("BootReceiver", "Restored daily reset schedule and network monitor after boot")
            } catch (e: Exception) {
                LogBus.error("BootReceiver", "Failed to reschedule after boot: ${e.message}")
            } finally {
                pendingResult.finish()
            }
        }
    }
}
