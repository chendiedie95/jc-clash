# MITM 模块（JCGo v2.3.7 第 9 项；v3.0 抓包完整链路）

与 Surge / Quantumult X / Stash 兼容的 MITM 模块：解析、校验、管理、
可安全落地的重写子集、TLS 拦截代理、Flows 查看、扫码装 CA。
纯 Go 标准库，无第三方依赖（二维码用 github.com/skip2/go-qrcode，
已在主应用 go.mod 里）。

## 文件

| 文件 | 作用 |
|---|---|
| `module.go` | 模块解析（Surge/Stash/QuanX）、校验、MITM 域名匹配 |
| `rewrite.go` | 重写引擎 + 模块管理器（URL/Header/Body 重写、map-local、hosts） |
| `ca.go` | 自签 CA 生成、保存/读取、按域名签发叶子证书 |
| `proxy.go` | 本地 MITM 代理（明文 HTTP + CONNECT TLS 终结/透传） |
| `flows.go` | Flows 记录（环形缓冲 200 条，只记元数据）+ 规则命中标记 |
| `flows_test.go` / `flows_proxy_test.go` | Flows 单测与代理端到端测试 |
| `fixtures/` | 测试用模块样例（Surge / QuanX / 坏格式） |
| `*_test.go` | 单测 + 端到端测试 |

## 已实现

- 解析 Surge `.sgmodule` 与 QuanX `[rewrite_local]`/`[mitm]`：
  `[MITM]`（hostname、`%APPEND%`/`%INSERT%`、`-` 排除、`hostname-disabled`）、
  `[URL Rewrite]`（reject 家族 / 302 / 307 / header 透明重写）、
  `[Header Rewrite]`（header-add/del/replace/replace-regex，请求/响应方向）、
  `[Body Rewrite]`（body-replace / body-replace-regex）、
  `[Map Local]`（data= 内联 / 文件）、`[Script]`（只解析不执行）、
  `[Host]`、`[Rule]`（只存不执行）、`[General]`。
- 校验：正则编译失败、未知类型、非法域名/IP、http 脚本地址都会记为
  解析错误（带行号），错规则跳过、对规则照常用；`Status() == "failed"`
  的模块不允许启用。
- 引擎语义与 Surge 一致：URL 重写与 map-local 首条命中即停；
  Header/Body 重写全部执行；透明重写只替换匹配到的部分。
  `Content-Length` / `Transfer-Encoding` 不允许被头重写改。
- CA：ECDSA P-384 根（10 年，CN=JCGo MITM CA）、ECDSA P-256 叶子
  （1 年，SAN），私钥文件 0600；指纹（SHA-256）供界面展示核对。
- 代理：明文 HTTP 重写转发；CONNECT 只对 MITM 域名表里的 host 做
  TLS 终结，其余 host 原样 TCP 透传；上行默认走系统根证书校验。
  **启动条件**：`Enabled && CAInstalled && CA != nil`，缺一不可；
  缺 CA 时报 `ErrCANotInstalled`，绝不静默拦截。
- 隐私：日志只记计数与主机名，不记 URL 查询串、不记请求体/响应体；
  抓到的内容只留本机，代码里没有任何上传路径。
- **v3.0 Flows 查看**（`flows.go` + `/api/mitm/flows` + ui.html
  “抓包”页）：实时列表 + 点开详情（方法、域名、路径、状态码、
  大小、耗时、类型、命中规则）。只记元数据：不记查询串、不记
  请求体/响应体；HTTPS 只在 TLS 终结后看内层请求，仍只记元数据。
  识别 HTTP / HTTPS / SSE（text/event-stream）/ WebSocket
  （Upgrade + 101）/ tunnel（非 MITM 透传，只记域名与字节数）。
  环形缓冲 200 条，只存内存，可清空。
- **v3.0 规则命中标记**（`Engine.MatchRules`）：只匹配、不改动。
  命中规则的请求在 Flows 里标出来（URL 重写首条、请求/响应头
  全部、map-local 首条、Body 仅文本响应）。真正的改写与断点不
  在本版做——Windows 既有代理自 v2.3.7 起已会执行 URL/Header/
  Body/map-local 重写，那是旧功能，不是 v3.0 新加的“改写/断点”。
- **v3.0 扫码装 CA**（`/api/mitm/ca-qr` + 局域网分享服务
  `0.0.0.0:18090`）：设置页“显示二维码”生成安装地址的二维码，
  局域网设备扫码下载证书安装。分享服务只 serve 公开的
  `ca-cert.pem` 与极简说明页，其他路径一律 404，绝不 serve 私钥；
  删 CA 即停分享。安装前请核对指纹。
- **v3.0 开关红线**：MitM 默认关闭；总开关开启前弹明确确认框
  （只抓本机流量、HTTPS 只看元数据、关闭即停）；关闭即停代理、
  系统代理切回，不留后台拦截。

## 诚实缺口（未做 / 做不了）

1. **脚本不执行**：`[Script]` 与 QuanX `script-*` 只解析、不下载、
   不执行。执行需要内嵌 JS 引擎：Go 侧是 goja（纯 Go，需引依赖），
   安卓侧是 QuickJS JNI（需 NDK 编译）。`ScriptRef.Executable` 恒为
   false，引擎遇到脚本规则直接跳过并记警告。
2. **Body 重写的范围**：只做文本类 Content-Type（text/*、JSON、XML、
   表单），二进制与超过 1MB 的体直接跳过；`json-jq`、json-del/add/
   replace 等结构化操作未做。
3. **正则方言**：Go 用 RE2，不支持 ICU 的前瞻/后顾、反向引用等写法；
   含这类语法的规则会在解析时报错（带行号），不是静默丢掉。
4. **HTTP/2**：MITM 终结后上行只走 HTTP/1.1（Surge 的 `h2=true`
   未实现）；HTTP/2 站点经 MITM 后会降级到 HTTP/1.1。
5. **核心层无法拦截特定流量**：mihomo 核心本身不做 MITM，本代理是
   独立的本地代理进程/服务，需由集成层把流量引进来（见
   `~/workspace/v237-tailscale-mitm/INTEGRATION.md`）：mihomo 规则把
   目标域名指到本代理的 HTTP 出站，或系统代理指向本代理。UDP/QUIC
   流量、非 HTTP(S) 流量一律不在拦截范围。
6. **远程脚本不下载**：脚本 URL 即使是 https 也不自动下载（防模块
   偷换脚本）；以后要支持需用户手动确认 + 哈希锁定。
7. **v3.0：Windows TUN 模式收不到流量**：TUN 模式下流量不经过系统
   代理，MitM 代理收不到；界面会如实提示，只在系统代理模式下抓包。
8. **v3.0：安卓只在 rule（智能）模式接线**：global / direct 模式下
   核心忽略 rules，MITM 出站不会被命中；界面与本 README 如实提示。
   安卓也不是 TUN 内包级 TLS 终结：mihomo 规则把 MITM 域名流量送到
   进程内本地代理（127.0.0.1:18089），再经 SOCKS5 回到核心出站。
9. **v3.0：改写与断点未做**：本版只做“只看不改”（查看 + 规则命中
   标记）；真正的改写执行（安卓端）与断点功能后放。
10. **v3.0：真机未验**：Windows 真机与手机真机上的 CA 安装、系统
    代理切换、Flows 实时性、扫码装 CA 都须用户真机验证，沙箱里
    只能用回环流量测通链路。

## 测试

```bash
cd ~/workspace/mini-clash-windows/app/mitm
go test ./...   # 解析、引擎、CA、代理端到端（含真实 TLS MITM）
```

端到端测试用本地 httptest 服务器 + 自签 CA 全真跑通：
明文重写、HTTPS 终结（头/体重写）、reject 不到上行、客户端不信任
CA 时握手失败、非 MITM 域名 CONNECT 原样透传。
