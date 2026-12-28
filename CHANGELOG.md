# Changelog

Changes to VeilBridge, written in plain language.

## [0.3.2] - 2026-12-28

### Fixed
- **Uninstalled bypassed apps no longer break Connect** — missing apps are now skipped and removed from the saved bypass list automatically when connecting and when opening **Bypass apps**.
- **Safer Iran bypass list checks** — downloaded and saved geo rules now reject overly broad IP ranges (broader than `/10`), require at least 100 distinct merged ranges, and cap total excluded IPv4 space at 5%. Invalid files fall back to the full tunnel instead of disabling the VPN.
- **Health monitoring and Aether crash recovery** — VeilBridge now checks that Aether is still running and monitors WireGuard handshake/traffic health, automatically restarting Aether (up to 3 consecutive attempts) or showing an error instead of staying stuck on **Connected**.
- **Shutdown race guard on reconnect/refresh** — waits for the previous `VpnService` to finish destroying before bringing up the next tunnel so it cannot tear down the new connection.
- **Relay leak on Reconnect** — stops the previous local UDP relay whenever a new connection starts or replaces it, preventing leftover background threads and sockets.
- **Neutral timezone sent to Hotspot Shield** — sends `UTC` instead of the phone's real local timezone during account sign-in and login requests.

### Changed
- **Faster recovery on network switches** — watches underlying Wi-Fi/mobile changes (ignoring VPN interfaces, debounced) and re-associates the UDP relay right away instead of waiting for timeouts.
- **Verified WireGuard AAR checksum** — `build.sh` now checks `lib/tunnel.aar`'s SHA-256 and `THIRD_PARTY_NOTICES.md` records its hash.
- **Cleaner tunnel code and expanded tests** — split `TunnelManager` into smaller focused classes (`BypassPackages`, `HssSession`, `TunnelHealth`, `NetworkMonitor`, `WgBackendController`) and expanded the pure JVM test suite from 114 to 152 checks.

## [0.3.1] - 2026-12-28

### Fixed
- **IPv6 leak when Bypass Iran IPs is enabled** — turning on **Bypass Iran IPs** previously let IPv6 connections bypass the VPN, allowing some sanctioned services to see your real location in Iran. VeilBridge now keeps IPv6 blocked (`::/0 unreachable`) whenever Iran IP exclusions are active, matching normal full-tunnel behavior.
- **Faster route setup on Android 13 and newer** — uses Android's built-in `excludeRoute` API for Iran IP exclusions (`~1,800` excluded ranges instead of `~9,800` allowed routes), while keeping the full IPv4 complement fallback for Android 10–12.

## [0.3] - 2026-12-28

### Added
- **Bypass Iran IPs (off by default)** — let Iranian bank apps, government sites, and Iran-hosted websites skip the VPN using [FDeghy/Iran-v2ray-rules](https://github.com/FDeghy/Iran-v2ray-rules). Includes a small **Update geo rules** button right next to the toggle.
- **Bypass apps picker** — choose specific apps (including system apps with a **Show system apps** toggle) to skip the VPN completely.
- **Reconnect prompt and button** — when you change a server or setting while connected, VeilBridge asks if you want to reconnect now and shows a one-tap **Reconnect to apply changes** button on the Tunnel screen if you choose Later.
- **Better notifications** — shows your connected server location, adds **Disconnect** when connected, **Cancel** while connecting, and a swipeable **Disconnected** notification with a **Connect** button.

### Note
- Turning on **Bypass Iran IPs** creates about 9,800 VPN routes from the latest Iran IP list. It is off by default, so test it on your phone before relying on it.
- Automatic session refresh is not yet guaranteed to block traffic if a refresh fails, so do not rely on VeilBridge as a kill switch.

## [0.2] - 2026-12-28

### Changed
- **Create account opens in your browser** — tapping **Create free account** now opens Hotspot Shield's sign-up page directly.
- **More reliable connections** — fixed a bug that could reset a healthy connection after 45 seconds of idle time, and recover faster if the bridge restarts.
- **Better battery life and defaults** — HTTP/3 is now the default mode, keepalive pings run every 25 seconds instead of 10, and the idle background bridge stops automatically after 2 minutes (with a **Stop** button on its notification).
- **Safer sign-out and privacy** — signing out no longer freezes the screen and clears leftover Aether logs, state, and cache files. Blocked cloud backups and phone-to-phone transfers, removed the unused local HTTP proxy port, and fixed log hiding for secrets after `=` signs and Rust log paths.
- **Stronger checks and clearer errors** — tighter server address checks, better handling if saving your login token fails, visible step-by-step sign-in progress, and a reminder to reconnect when settings change while connected.
- **Cleaner UI and RTL support** — fixed the pressed color on **Disconnect** and **Sign out**, fixed spacing and arrows for Persian/Arabic phones, improved screen-edge padding and rotation handling.
- **Faster and cleaner under the hood** — cached fonts, login state, route drawing, and server search; turned off Android's Always-on VPN switch until supported; bundled all license texts in the app; and shipped optimized release bytecode.

## [0.1] - 2026-12-27

### Added
- First open-source release of VeilBridge (WireGuard over [Aether](https://github.com/CluvexStudio/Aether)) under package `io.github.phnx28.veilbridge`.
- New adaptive launcher icon and updated in-app logo mark.
- Plain-language README with links to all open-source projects used.

[0.3.2]: https://github.com/Phnx28/veilbridge/releases/tag/v0.3.2
[0.3.1]: https://github.com/Phnx28/veilbridge/releases/tag/v0.3.1
[0.3]: https://github.com/Phnx28/veilbridge/releases/tag/v0.3
[0.2]: https://github.com/Phnx28/veilbridge/releases/tag/v0.2
[0.1]: https://github.com/Phnx28/veilbridge/releases/tag/v0.1
