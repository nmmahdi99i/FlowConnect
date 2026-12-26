package com.flowconnect.vpn.data.model

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    OPTIMIZING,
    UPDATING_SUB,
    DISCONNECTING
}

enum class SwitchMode {
    AUTO_FASTEST,   // Always moves to significantly faster healthy server (Hysteresis guarded)
    FAILOVER_ONLY,  // Stays on current node; switches only on dead tunnel or daily reset
    MANUAL_LOCK     // Never auto-switches (for gaming/trading)
}

enum class ProtocolType {
    VLESS,
    VMESS,
    TROJAN,
    SHADOWSOCKS,
    UNKNOWN
}

enum class SplitTunnelMode {
    DISABLED,       // All apps go through VPN
    BYPASS_LIST,    // Selected apps bypass VPN (direct)
    ONLY_LIST       // Only selected apps use VPN
}

enum class DiagnosticStatus {
    NONE,
    NO_PHYSICAL_INTERNET,
    SUBSCRIPTION_EXPIRED,
    TUNNEL_RESET_REFRESHING,
    NO_SERVERS,
    CONNECTION_FAILED
}

enum class SubscriptionSyncStatus {
    IDLE,
    SYNCING,
    RETRYING,
    PAUSED_OFFLINE,
    ERROR
}

enum class AppLanguage(val tag: String) {
    SYSTEM(""),
    PERSIAN("fa"),
    ENGLISH("en")
}

enum class AppThemeMode {
    SYSTEM,
    DARK,
    LIGHT
}
