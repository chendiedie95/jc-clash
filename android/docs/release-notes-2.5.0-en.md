## JCGo v2.5.0

### What's new

#### jc-core: nine protocols

- **Hy2 (Hysteria2)**: official core, port hopping, Salamander obfuscation, per-node up/down bandwidth limits. Hy2 nodes now run on jc-core, not just mihomo.
- **TrustTunnel v1.3.1**: HTTP/2 and HTTP/3 transports, ICMP ping, client_random authentication. Hand-written to the upstream PROTOCOL.md.
- Self-developed jc-core now covers nine protocols: VLESS / Trojan / SS / VMess / SS 2022 / TUIC / AnyTLS / Hy2 / TrustTunnel.

#### Android

- **Tailscale outbound via mihomo**: add a Tailscale node from the subscription menu (auth key, hostname, exit node). libmihomo-android was rebuilt without the no_tailscale tag.
- **Browser-verified subscription import**: subscriptions behind a Cloudflare challenge can now be imported in the app — pass the challenge in the embedded WebView and the app imports the subscription. The cf_clearance cookie is stored encrypted on-device only.
- File renamed to JCGO.apk (the old jc-clash-release.apk name is still published alongside for this transition release).

#### Windows

- **Browser-verified subscription import**: same as Android — pass the challenge in the app's window; the cookie stays in the WebView2 profile, the app never reads or stores it.
- File renamed to JCGO.exe (JCClash.exe is still published alongside for this transition release). The in-app updater now fetches JCGO.exe.
- Fixed a stale version check in the usage-stats test.

### Known limitations

- **Browser-verified import has not been tested on a real device yet** (either platform). The feature is included; real-device verification is pending.
- **jc-core's new protocols have not been verified on a real device yet** (sandbox tests passed, including live engine tests against a temporary test endpoint). Nodes fall back to mihomo automatically if jc-core can't handle them.
- **Tailscale on Android has not been tested end-to-end** (needs your own Tailscale account and auth key).
- **Unsigned**: Smart App Control will block the exe. Right-click the file → Properties → check "Unblock", or turn Smart App Control off.
- AnyTLS is TCP-only for now. TrustTunnel HTTP/3 has no uTLS fingerprint.

### Notes

- On Windows, in-app update checks try GitHub Pages first, then the GitHub release page, then Vercel. Both platforms still ask before downloading or installing anything.
- As always, all data stays on your device; nothing is uploaded.
