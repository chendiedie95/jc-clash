## JCGo v2.6.0

### What's new

#### Android: Skylark-style home screen

- **New dark home screen**: dark background, cards and bottom navigation in the Skylark style, with a big blue circular power button (now 180dp) and the three-ring halo animation kept.
- Status shows "已连接" plus a live connection timer that survives process restarts.
- Server card, mode switch (智能/全局/直连) with descriptions, upload/download stat cards, and bottom navigation (首页/节点/规则/设置).

#### Shadowrocket-style custom rules (Android + Windows)

- **Custom rules**: DOMAIN, DOMAIN-SUFFIX, DOMAIN-KEYWORD, IP-CIDR, IP-CIDR6, GEOIP, GEOSITE, USER-AGENT, URL-REGEX and PROCESS-NAME. Each rule has its own policy (proxy / direct / reject, or a specific node), on/off switch, and move up / move down / delete. Invalid rules are rejected before they reach the config.
- **Rule-set subscriptions**: subscribe to remote rule lists (mihomo rule-providers, refreshed daily). Built-in presets: ad-blocking, GFW list, direct list and proxy list. Manual update shows the update time; a failed update keeps the old cache.
- **Import / export**: paste text or pick a file to import (bad lines are skipped and counted); export copies or shares the rules, with disabled rules kept as `#` lines.
- **Takes effect immediately**: changing rules rewrites the config and restarts the proxy while it is running; when the proxy is stopped, rules are only saved.

#### Layout polish (both platforms)

- Subscription dropdown, update banner, node-page "测速" and "按延迟排序" buttons and remaining light cards are now dark to match the theme.
- Spacing, font sizes, card padding and list density unified across 首页 / 节点 / 规则 / 设置.

### Known limitations

- **Custom rules and rule-set subscriptions have not been tested on a real device yet** (either platform). The feature is included; real-device verification is pending.
- **Custom-rule priority order differs between Android and Windows** in this release (Android puts your own rules first; Windows keeps its previous order). Behaviour is consistent within each platform; the order will be unified in a later release.
- **Built-in rule-set presets differ slightly** between Android and Windows (both lists are verified downloadable).
- **Unsigned**: Smart App Control will block the exe. Right-click the file → Properties → check "Unblock", or turn Smart App Control off.
- AnyTLS is TCP-only for now. TrustTunnel HTTP/3 has no uTLS fingerprint.

### Notes

- Files are now named JCGO.apk / JCGO.exe (the old jc-clash-release.apk / JCClash.exe names are no longer published). The in-app updater fetches JCGO.exe / JCGO.apk.
- `JCGO-v2.6.0.zip` contains the APK, both Windows exes and the Tailscale helper in one download.
- On Windows, in-app update checks try GitHub Pages first, then the GitHub release page, then Vercel. Both platforms still ask before downloading or installing anything.
- As always, all data stays on your device; nothing is uploaded.
