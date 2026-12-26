package com.flowconnect.vpn.vpn

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.flowconnect.vpn.core.AppConfig
import com.flowconnect.vpn.core.LogBus
import com.flowconnect.vpn.data.model.ConnectionState

object VpnController {

    fun start(context: Context, serverId: Long = -1L) {
        val intent = Intent(context, FlowVpnService::class.java).apply {
            action = FlowVpnService.ACTION_START
            if (serverId > 0L) putExtra(FlowVpnService.EXTRA_SERVER_ID, serverId)
        }
        runCatching {
            ContextCompat.startForegroundService(context, intent)
        }.onFailure { err ->
            LogBus.error("VpnController", "Failed to start VPN service: ${err.message}")
            VpnRuntimeState.resetDisconnected(errorMessage = err.message ?: "Failed to start VPN service")
        }
    }

    /**
     * Guaranteed instant disconnect from ANY state (including mid-CONNECTING).
     * Triggers the live service instance directly in-process (0ms, zero lock wait) AND falls back
     * to explicit service intent + state/notification cleanup if the service already exited.
     */
    fun stop(context: Context) {
        val liveService = FlowVpnService.activeInstance
        if (liveService != null) {
            liveService.triggerInstantDisconnect()
            return
        }

        val intent = Intent(context, FlowVpnService::class.java)
            .setAction(FlowVpnService.ACTION_DISCONNECT)
        val delivered = runCatching { context.startService(intent) }.isSuccess
        if (!delivered || VpnRuntimeState.current.connectionState != ConnectionState.DISCONNECTED) {
            runCatching {
                context.getSystemService(NotificationManager::class.java)?.cancel(AppConfig.NOTIF_VPN_ID)
            }
            VpnRuntimeState.resetDisconnected()
        }
    }

    fun switchServer(context: Context, serverId: Long) {
        val intent = Intent(context, FlowVpnService::class.java).apply {
            action = FlowVpnService.ACTION_SWITCH_SERVER
            putExtra(FlowVpnService.EXTRA_SERVER_ID, serverId)
        }
        runCatching {
            ContextCompat.startForegroundService(context, intent)
        }.onFailure { err ->
            LogBus.error("VpnController", "Failed to switch server: ${err.message}")
        }
    }

    fun nextServer(context: Context) {
        val intent = Intent(context, FlowVpnService::class.java)
            .setAction(FlowVpnService.ACTION_NEXT_SERVER)
        runCatching { context.startService(intent) }
    }

    fun hotReload(context: Context) {
        val intent = Intent(context, FlowVpnService::class.java)
            .setAction(FlowVpnService.ACTION_HOT_RELOAD)
        runCatching { context.startService(intent) }
    }
}
