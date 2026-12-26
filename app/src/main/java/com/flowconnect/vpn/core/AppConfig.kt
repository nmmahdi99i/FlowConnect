package com.flowconnect.vpn.core

object AppConfig {
    const val APP_NAME = "FlowConnect"
    const val POWERED_BY = "Powered By MMDQb"
    const val TELEGRAM_HANDLE = "@MMDQb"
    const val TELEGRAM_URL = "https://t.me/MMDQb"

    // Local Xray proxy ports & TUN parameters
    const val LOCAL_SOCKS_PORT = 10808
    const val LOCAL_HTTP_PORT = 10809
    const val LOCAL_DNS_PORT = 10853
    const val TUN_MTU = 1500
    const val TUN_ADDRESS_IPV4 = "10.0.0.2"
    const val TUN_DNS_IPV4 = "1.1.1.1"

    // Strict VPN connection / teardown time budgets
    const val CONNECT_TIMEOUT_MS = 12_000L
    const val CONNECT_PROBE_TIMEOUT_MS = 5_000L
    const val CORE_STOP_TIMEOUT_MS = 2_000L

    // Bulletproof Auto-Update defaults (04:32 AM + 0..8 min jitter window)
    const val DEFAULT_RESET_HOUR = 4
    const val DEFAULT_RESET_MINUTE = 32
    const val RESET_JITTER_MAX_MINUTES = 8
    const val DEFAULT_UPDATE_INTERVAL_MINUTES = 60

    // Live Watchdog & Auto-Switch Hysteresis
    const val WATCHDOG_INTERVAL_MS = 25_000L
    const val WATCHDOG_FAILURE_THRESHOLD = 2
    const val AUTO_SWITCH_HYSTERESIS_MS = 250
    const val HEALTH_CHECK_URL = "https://www.gstatic.com/generate_204"
    const val FALLBACK_HEALTH_CHECK_URL = "https://cp.cloudflare.com/generate_204"

    // Notification Channels & IDs
    const val CHANNEL_VPN_ID = "flowconnect_vpn_channel"
    const val CHANNEL_UPDATES_ID = "flowconnect_updates_channel"
    const val NOTIF_VPN_ID = 1001
    const val NOTIF_UPDATE_ID = 1002
}
