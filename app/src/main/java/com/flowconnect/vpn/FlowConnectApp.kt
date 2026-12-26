package com.flowconnect.vpn

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.flowconnect.vpn.core.AppConfig
import com.flowconnect.vpn.data.local.FlowDatabase
import com.flowconnect.vpn.data.preferences.AppPreferences
import com.flowconnect.vpn.updater.SubscriptionAutoRefreshManager

class FlowConnectApp : Application() {

    lateinit var database: FlowDatabase
        private set

    lateinit var preferences: AppPreferences
        private set

    lateinit var autoRefreshManager: SubscriptionAutoRefreshManager
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        database = FlowDatabase.getInstance(this)
        preferences = AppPreferences(this)
        autoRefreshManager = SubscriptionAutoRefreshManager(this)
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return

            val vpnChannel = NotificationChannel(
                AppConfig.CHANNEL_VPN_ID,
                getString(R.string.notif_channel_vpn),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }

            val updatesChannel = NotificationChannel(
                AppConfig.CHANNEL_UPDATES_ID,
                getString(R.string.notif_channel_updates),
                NotificationManager.IMPORTANCE_DEFAULT
            )

            manager.createNotificationChannel(vpnChannel)
            manager.createNotificationChannel(updatesChannel)
        }
    }

    companion object {
        lateinit var instance: FlowConnectApp
            private set
    }
}
