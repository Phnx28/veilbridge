# VeilBridge

VeilBridge is an Android VPN app that connects to Hotspot Shield through [Aether](https://github.com/CluvexStudio/Aether). It is built for networks where Hotspot Shield cannot be reached directly.

VeilBridge is an independent project. It is not made by or affiliated with CluvexStudio, Cloudflare, or AnchorFree / Hotspot Shield. "Aether" and "Hotspot Shield" are trademarks of their owners.

## What it does

When you tap Connect, VeilBridge starts Aether on your phone, sends your Hotspot Shield connection through it using WireGuard, and keeps its own connection outside the VPN so traffic does not loop.

- Works on Android 10 and newer (64-bit ARM phones).
- Lets you sign in to or create a free Hotspot Shield account.
- Lets you pick a server location (or choose Automatic).
- Gives simple settings for connection style, website name preset, search speed, country, and extra options for restrictive networks.
- Saves your settings automatically.

One limitation to know: automatic session refresh is not yet guaranteed to block traffic if a refresh fails, so do not rely on VeilBridge as a kill switch.

## How to install

1. Download the latest `VeilBridge-v*-arm64-v8a.apk` from the Releases page.
2. Install it on an Android 10+ (`arm64-v8a`) phone.
3. Open **Account** and sign in or create a free Hotspot Shield account.
4. Pick a location and tap **Connect**, then accept Android's VPN prompt.

## Privacy and security

- Backups, debug mode, and unencrypted web traffic are turned off.
- Your login token is encrypted with Android Keystore. Your password is not saved.
- Your WireGuard private key stays inside the app's private storage so your server session stays stable.
- Signing out clears saved account details, keys, device IDs, cached locations, and logs.
- Logs automatically hide IP addresses, email addresses, keys, and tokens, though you should still check them before sharing.

## Build from source

You need Python 3, JDK 17 or newer, Bash, `zip`, `unzip`, `curl`, and the Android SDK (platform 36 and build-tools 36.0.0) with `ANDROID_SDK_ROOT` or `ANDROID_HOME` set.

The repository already includes `libaether.so` and `lib/tunnel.aar`. If `jniLibs/arm64-v8a/libaether.so` is ever missing, download the pinned Aether v2.5.0 release with:

```bash
python3 tools/fetch_aether.py
```

Build the APK with a temporary debug key:

```bash
export ANDROID_SDK_ROOT=/path/to/android-sdk
export KEYSTORE_PASS=change-me
./build.sh
```

The output file is `out/VeilBridge.apk`. To sign with your own keystore file instead, point `SIGNING_PROPS` to a file outside the repository containing `storeFile`, `storePassword`, `keyAlias`, and `keyPassword`.

You can override build defaults with `VERSION_CODE` (`5`), `VERSION_NAME` (`0.3.2`), `MIN_SDK` (`29`), `TARGET_SDK` (`34`), and `ABIS` (`arm64-v8a`).

## Run tests

```bash
python3 tests/run_tests.py
```

The tests need only Python and a JDK (no Android SDK or phone). The script downloads a pinned copy of `org.json` into a temporary folder.

## Open-source projects used

Thank you to the projects and authors that make VeilBridge possible:

- [CluvexStudio/Aether](https://github.com/CluvexStudio/Aether) — provides the bridge engine (`v2.5.0`, unmodified). Licensed under AGPL-3.0.
- [WireGuard Android](https://git.zx2c4.com/wireguard-android/) — provides the WireGuard VPN tunnel library (`lib/tunnel.aar`, unmodified, SHA-256 verified by `build.sh`). Licensed under Apache-2.0.
- [AndroidX](https://github.com/androidx/androidx) — `annotation-jvm` and `collection` helper libraries. Licensed under Apache-2.0.
- [Be Vietnam Pro](https://github.com/bettergui/BeVietnamPro) — app UI font. Licensed under SIL OFL 1.1.
- [Instrument Serif](https://github.com/Instrument/instrument-serif) — heading and title font. Licensed under SIL OFL 1.1.
- [Material Icons](https://github.com/google/material-design-icons) — vector icons. Licensed under Apache-2.0.
- [JSON-java (`org.json`)](https://github.com/stleary/JSON-java) — used only when running the unit tests.
- [FDeghy/Iran-v2ray-rules](https://github.com/FDeghy/Iran-v2ray-rules) — optional Iran IPv4 bypass list (`amnezia-ir-ipv4.json`), downloaded only when you tap **Update geo rules**.

## License

VeilBridge's original source code is licensed under GPL-3.0 (see [LICENSE](LICENSE)). Full third-party notices and bundled license texts are in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and `app/assets/licenses/`.
