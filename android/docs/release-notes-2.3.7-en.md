# JCGo v2.3.7

## What's new

### Inspired by FlClash

- **Cleaner core interface**: the app shell now only handles the VPN/TUN file descriptor and passes the configuration to the core as a string, with events coming back through callbacks — a simpler boundary that also makes the core easier to swap later.
- **Friendlier config compatibility**: when a Clash YAML config contains keys the core doesn't recognize, they are now explicitly ignored with a note, instead of failing silently or erroring — so configs migrated from other mihomo setups are less likely to confuse.
- **Built-in geo database with auto-updates**: the GEOIP/GEOSITE data ships inside the app so rules work out of the box, and updates itself in the background from the same data source.
- **Subscription and link conversion in the core**: converting subscriptions and encoding/decoding proxy links now happens in the core rather than in the app layer, so Android and Windows share the same behavior.
- **Latency tests as a task queue**: speed tests are now queued, staged, and cancellable, instead of running loose — testing many nodes should no longer stall the interface.
- **Memory watchdog in the core**: the core now watches its own memory usage and acts when it goes over the limit, as a further line of defense on top of the app-level memory work.
- **Exit IP location from multiple sources**: the country/carrier lookup for the exit IP now falls back through several sources, so it keeps working when one source is unreachable.
- **Mesh networking groundwork**: early work toward bundling proxy and mesh networking (including exit node support) in one package, following the FlClash approach as a reference.
- **Rewrite-module compatibility**: the MITM/rewrite module now accepts module formats compatible with Surge, Quantumult X, and Stash, so existing community modules can be reused instead of inventing a new format.
- **Clearer update fallback**: if an in-app update download fails, the app now points to the release page so the new version can still be installed manually.

### Multilingual support

- The app interface is now available in **Chinese, English, Japanese, and Spanish**. It follows the system language by default; Settings offers Follow system / Chinese / English / Japanese / Spanish, and a manual choice is remembered.

## Notes

- Android and Windows are updated together, as in recent releases.
- On Android, in-app update checks try jsDelivr first, then jian.loc.cc, then GitHub. On Windows, they try GitHub Pages first, then the GitHub release page, then Vercel. Both still ask before downloading or installing anything.
- The Windows release also includes `jcgo-tailscale.exe`, a separate helper for Tailscale mesh networking; the app downloads it on demand and it is not part of the main executable.
- As always, all data stays on your device; nothing is uploaded.
