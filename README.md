# FlowConnect

A native Android Xray/V2Ray VPN client engineered for reliability, zero-friction daily subscription resets, smart multi-server auto-switching, and a clean bilingual (Persian RTL & English) Jetpack Compose experience.

> **Powered By MMDQb** • Telegram: [@MMDQb](https://t.me/MMDQb)

## Key Features
- **Bulletproof Auto-Update Engine:** Binds both HTTP sockets and DNS directly to the physical network (`Wi-Fi` / `Cellular` outside `VPN`), preventing dead-tunnel lock-in when subscriptions reset daily.
- **Multi-Mirror Fallback:** Automatically rotates across primary, backup, and derived mirror endpoints (`https://sub.*`, `https://*`, `http://*`) with strict payload validation.
- **Live Watchdog & Zero-Drop Hot-Reload:** Detects dead tunnels vs. offline ISP internet, fetches fresh servers directly, and hot-swaps the Xray core without tearing down `tun0`.
- **3-Mode Auto-Switch:**
  - **Smart:** Picks the fastest healthy server with 250ms hysteresis protection.
  - **Stable:** Holds current server and switches only on failure or reset.
  - **Locked:** Stays pinned to one server for gaming and trading.
- **Two-Tier UI (Standard + Pro Mode):** Clean thumb-first Material 3 interface with an optional Pro Mode unlocking Fragment, Mux, FakeDNS, LAN Share, and live core logs.
- **Iran Direct Routing & App Split Tunneling:** Bundled with Iran routing rules and per-app bypass/include control.

## Automated Signed Releases (GitHub Actions)
Push a semantic tag (e.g. `git tag v1.0.0 && git push origin v1.0.0`) after configuring the four repository secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`).
