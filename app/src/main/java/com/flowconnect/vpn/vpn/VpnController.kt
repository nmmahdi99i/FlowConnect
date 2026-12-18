package com.flowconnect.vpn.vpn

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

object VpnController {

    fun start(context: Context, serverId: Long = -1L) {
        val intent = Intent(context, FlowVpnService::class.java).apply {
            action = FlowVpnService.ACTION_START
            if (serverId > 0L) putExtra(FlowVpnService.EXTRA_SERVER_ID, serverId)
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun stop(context: Context) {
        val intent = Intent(context, FlowVpnService::class.java).apply {
            action = FlowVpnService.ACTION_STOP
        }
        context.startService(intent)
    }

    fun switchServer(context: Context, serverId: Long) {
        val intent = Intent(context, FlowVpnService::class.java).apply {
            action = FlowVpnService.ACTION_SWITCH_SERVER
            putExtra(FlowVpnService.EXTRA_SERVER_ID, serverId)
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun nextServer(context: Context) {
        val intent = Intent(context, FlowVpnService::class.java).apply {
            action = FlowVpnService.ACTION_NEXT_SERVER
        }
        context.startService(intent)
    }

    fun hotReload(context: Context) {
        val intent = Intent(context, FlowVpnService::class.java).apply {
            action = FlowVpnService.ACTION_HOT_RELOAD
        }
        context.startService(intent)
    }
}
