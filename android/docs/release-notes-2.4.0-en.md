# JCGo v2.4.0

## What's new

### Self-developed core (jc-core)

- **A new outbound engine, built in-house**: jc-core now handles the proxy protocols directly — VLESS + Reality, Trojan, Shadowsocks classic AEAD, VMess AEAD (alterId=0), Shadowsocks 2022, TUIC v5, and AnyTLS v2. It is much smaller than the full core (about 8 MB vs about 52 MB) and focuses on one job: talking to the proxy server. mihomo keeps running behind it for TUN, rules, DNS, speed tests, and traffic stats.
- **New fingerprints**: Chrome 159, Firefox 162, and Edge 158. Edge works now — it was unusable before because it had no ML-KEM support.
- **Hy2 is not in this release**: Hy2 nodes automatically fall back to mihomo, which handles them fully.
- **AnyTLS is TCP-only for now**: UDP support (UoT v2) is not implemented yet; those calls fail with an explicit error instead of silently going out unprotected.

### Core update

- **mihomo 1.19.36** (libmihomo-android v0.3.23), with the Windows latency-test URL switched to `cp.cloudflare.com`.

### Liquid Glass interface

- **Apple Liquid Glass style UI**: frosted-glass cards, soft gradients, and a glowing toggle. Three modes: off, light (default), and full. The lightweight mode uses static gradients instead of real-time blur, so older phones don't drop frames.

### Anonymous usage stats (opt-in)

- **Usage stats, off by default**: an optional toggle in Settings reports only counts, core type, and protocol type — never node lists or server addresses. Only the developer can see the numbers.

### Multilingual support

- The app interface is available in **Chinese, English, Japanese, and Spanish**. It follows the system language by default; Settings offers Follow system / Chinese / English / Japanese / Spanish, and a manual choice is remembered.

### Smaller footprint

- **Slimmer built-in geo database**: the bundled GEOIP / GEOSITE data is now the slim build, so the app stays light while rules still work out of the box.

## Known limitations

- **The self-developed core has not been verified on a real device yet.** It passed the full sandbox test suite (Android JVM tests, Android e2e 58/58, Windows e2e 550/550, live tests on the developer's servers), but real-phone testing is still pending. If a node misbehaves on jc-core, it falls back to mihomo automatically.
- **AnyTLS has no UDP support yet** (TCP only).
- **Hy2 nodes run on mihomo**, not on jc-core.
- **Android in-app update via jsDelivr will fail** for this release (the APK is 24.6 MB, over jsDelivr's 20 MB per-file limit) and fall back to jian.loc.cc, then GitHub — the update still works, just not on the first hop.

## Notes

- Android and Windows are updated together, as in recent releases. This build is Android versionCode 14.
- On Android, in-app update checks try jsDelivr first, then jian.loc.cc, then GitHub. On Windows, they try GitHub Pages first, then the GitHub release page, then Vercel. Both still ask before downloading or installing anything.
- The Windows release also includes `jcgo-tailscale.exe`, a separate helper for Tailscale mesh networking; the app downloads it on demand and it is not part of the main executable.
- As always, all data stays on your device; nothing is uploaded.
