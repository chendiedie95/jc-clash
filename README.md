# JCGo

A minimal network debugging tool built on the open-source [mihomo](https://github.com/MetaCubeX/mihomo) core (formerly JC Clash).

The home screen has only three things: subscriptions, node selection, and the power switch. Everything else lives on the second screen, so the main screen stays uncluttered.

Current version: **v2.7.5** — Android and Windows are updated and released in sync.

## Download

- **Android**: download `jc-clash-release.apk` (about 20 MB) from [Releases](https://github.com/chendiedie95/jc-clash/releases)
- **Windows**: download `JCClash.exe` (about 20 MB, UPX build; the uncompressed build is on the release page too) from [Releases](https://github.com/chendiedie95/jc-clash/releases) — just double-click, no installation needed
- **Mirrors**: APK mirror via jsDelivr ([jc-clash-release.apk](https://cdn.jsdelivr.net/gh/chendiedie95/jc-clash-releases@master/jc-clash-release.apk), source: [jc-clash-releases](https://github.com/chendiedie95/jc-clash-releases)); software mirror at [jian.loc.cc/software](https://jian.loc.cc/software/)
- A Cloudflare R2 mirror for Windows downloads is in progress (not live yet).

## Features (v2.4.0)

- **Subscriptions**: paste a subscription link to import; supports Clash YAML and `vless` / `vmess` / `ss` / `trojan` / `hy2` / `tuic` / `socks5` / `http` / `anytls` / `trusttunnel` links, plus `sub://` links; auto-refresh (every 6 / 12 / 24 hours, and on launch); multiple subscriptions; import by scanning a QR code or from the clipboard
- **Nodes**: latency tests (TCP first, then CONNECT through the proxy, ICMP optional), auto-select (fastest node), favorites pinned to the top, filter by region, sort by latency, live availability checks (real traffic through the node — dead or jittery nodes are flagged), 7-day stability records
- **Switch**: big round power switch; modes: rule / global / direct
- **Routing rules**: domestic sites direct, overseas via proxy, ads blocked, everything else via proxy; per-app routing; custom rules
- **Traffic**: live up/down speed, today / this month usage, traffic alerts, 90-day history (stored on-device only)
- **Exit info**: current exit node, exit IP country and carrier (IP shown partially masked)
- **Diagnostics**: one-tap diagnostics (connectivity, streaming, download speed), local connection log
- **TUN mode**: virtual adapter takes over all traffic; kill-switch protection
- **Anti-tamper checks**: core hash verification, own-network allowlist, proxy traffic and the app's own traffic counted separately, subscriptions over HTTPS only
- **Convenience**: scheduled on/off, dark mode, notification-bar quick toggle, home-screen widget (Android), tray menu (Windows), auto-start, in-app core updates
- **Languages**: Chinese, English, Japanese, and Spanish; follows the system language by default, or pick one in Settings (remembered)
- **In-app updates**: checks on launch; on Android, downloads try jsDelivr first, then jian.loc.cc, then GitHub; on Windows, they try GitHub Pages first, then the GitHub release page, then Vercel; either way it falls back to the next source if any step fails; the update is verified (signature on Android, SHA-256 on Windows) before installing, and never installs silently — it always asks first

## Install

1. **Android**: download the APK and install it (same package name and signing key since v2.1, so it upgrades in place). The first launch shows the system VPN permission prompt — tap Allow.
2. **Windows**: download `JCClash.exe` and double-click it. Normal proxy mode needs no admin rights; turning on TUN mode asks for admin rights once (UAC).
3. Paste a subscription link, pick a node, tap the switch.

## Privacy

- All data stays on your device; nothing is uploaded.
- Proxy traffic and the app's own traffic are counted separately.
- The anti-tamper checks prove the app itself is clean (core verification, network allowlist) — they do not monitor anyone else; the connection log only shows this device's own connections.

## Source structure

- `android/` — Android app (Kotlin): `app/` (UI + logic), `build.sh`, `docs/` (release notes), `test/` (JVM unit tests + e2e configs)
- `windows/` — Windows app (Go): `app/` (single program + embedded web UI + tray), `build.sh`, `testdata/`, `tools/`

What is **not** in this repo, and how to get it when building from source:

- Android `libs/` (libmihomo AAR, jc-core AAR, third-party jars) — fetch the libmihomo AAR from the [jcgo-downloads mirror](https://github.com/chendiedie95/jcgo-downloads) or the release page; rebuild `jc-core.aar` from the jc-core source with gomobile (the Windows `app/go.mod` points at a local `../../jc-core` checkout, and Android `build.sh` does the same when the NDK is present)
- Windows `app/core/` (embedded mihomo binaries) — the app downloads its core through the built-in core updater on first run
- The release signing keystore is never committed; `build.sh` generates a fresh keystore in a new checkout, so a locally rebuilt APK is signed with a different key and cannot upgrade the released v2.4.0 APK in place

## Tech

- Core: mihomo v1.19.36
- Android: Kotlin; Windows: Go
- Package name (Android): `com.jcclash`; executable (Windows): `JCClash.exe`
