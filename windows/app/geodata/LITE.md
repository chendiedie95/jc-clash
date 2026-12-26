# 地理数据库精简版（v2.3.7，内置进 exe 的那份）

## 为什么要精简版

v2.3.5 把核心 + 完整地理库打成 gzip 嵌进 exe（75.5MB → 27.9MB），
gzip 数据 UPX 基本压不动，能压的只剩约 11MB 代码，UPX 后仍有
31,263,232 字节（29.8 MiB），放不回 Cloudflare Pages（单文件 25 MiB 上限）。

v2.3.7 起包里只内置精简版，完整版首次启动时后台下载（见 `v237.go`
的 `geoFullDownloadOnStartup`，跟 v2.3.5 的 iperf3 按需下载一个路子）。
内存 100MB 的成果保住：精简版只会让核心占得更少，不会回到 v2.3.4
的 147MB（那条“换回旧嵌法”的路用户已明确否决）。

## 精简版内容（实测）

| 文件 | 大小 | gzip -9 | 来源 |
|---|---|---|---|
| `geosite-jcgo-lite.dat` | 207,592 | 60,177 | 见下 |
| `geoip-lite.metadb` | 409,779 | 194,160 | MetaCubeX/meta-rules-dat `latest` |
| 合计 | 617,371 | **254,337** | 完整版 gzip 合计 5,639,930，省 5,385,593 |

- `geoip-lite.metadb`：MetaCubeX 官方 lite 版（SHA256 与发布页
  `geoip-lite.metadb.sha256sum` 一致），含 CN 的 IPv4/IPv6 网段
  （实测 114.114.114.114、223.5.5.5、2408:8756::1 均命中 CN）
  与少量服务网段（google、cloudflare 等）；其他国家没有——
  App 的规则只用 `GEOIP,CN`，够用。
- `geosite-jcgo-lite.dat`：官方 `geosite-lite.dat`（24 类，
  含 CN 3691 条、PRIVATE 133 条）+ 从完整版 `geosite.dat` 里
  补的 `CATEGORY-ADS-ALL`（917 条，广告拦截要用；官方 lite 里
  没有这一类）。共 25 类。生成脚本见 `../tools/build-lite-geosite.py`。
- `mihomo -t` 已验证：精简版 242ms 通过（完整版 1169ms），
  `GEOSITE,PRIVATE / category-ads-all / CN + GEOIP,CN` 四条
  懒人规则全能加载；精简版 CN 只有 3691 条（完整版 110177 条），
  小众国内域名可能直连不上——完整版后台下好后自动换回去。

## 完整版后台下载

- 首次启动约 1 分钟后，后台从 `MetaCubeX/meta-rules-dat` 的
  `releases/download/latest/` 下完整版 `geosite.dat`（4.3MB）+
  `geoip.metadb`（8.5MB），下好写 `geodata-variant.json`
  （`{"variant":"full"}`），规则模式下重启核心生效；下失败就
  保持精简版继续用，下次启动再试，不报错、不拦启动。
- `ensureGeoData`（`main.go`）认这个标记：完整版在位时不许
  精简版覆盖回去；完整版文件丢了就回落精简版并后台重下。
- 手动点“更新规则订阅”或每周自动更新走的还是同一套
  `updateGeoDataV2`，下到的就是完整版（`GeoLite` 运行态选项
  开着时除外，那是另一套更省内存的做法：不用 GEOSITE 规则）。

## 哈希（构建时核对）

```
98bba6c04966a9c8335ada62c68ca62e090175b839dbcac165a4615df85ce607  geosite-jcgo-lite.dat
7c40bb4a77d00c6c3811c370488783232964db4839e2c703bf7849f474589e9a  geoip-lite.metadb
```

## 再生精简版

```
python3 tools/build-lite-geosite.py
```

输入是官方 `geosite-lite.dat` 与完整版 `geosite.dat`
（都从 meta-rules-dat `latest` 下，脚本里会验 SHA256），
输出 `app/geodata/geosite-jcgo-lite.dat`，哈希应对得上上面那行。
