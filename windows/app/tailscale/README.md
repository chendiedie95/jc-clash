# Tailscale 组网模块（Windows / Go）

JCGo v2.3.7 第 8 项。把 Tailscale 客户端（`tailscale.com/tsnet`）嵌进 Windows 版，
与 mihomo 核心并行：代理 + Mesh 组网 + exit node。

> mihomo 核心本身没有 Tailscale。本包是独立 Go 模块 `miniclash/tailscale`，
> 只写新文件，不改主 app 的任何文件；接线见
> `~/workspace/v237-tailscale-mitm/INTEGRATION.md`。

## 做了什么

- `tailscale.go`：`Config` / `Node` / `Status` / `Peer`。
  - `New(cfg)`、`Start(ctx)`、`Status(ctx)`、`SetExitNode(ctx, target, allowLAN)`、
    `ClearExitNode(ctx)`、`Logout(ctx)`、`Ping(ctx, target)`、
    `LookupIP(ctx, host)`（tailnet DNS）、`DialContext(ctx, network, addr)`、`Close()`。
  - `Config`：`Dir`（状态目录，存 `tailscaled.state`）、`Hostname`、`AuthKey`、
    `ControlURL`（默认官方 control，留空即可）、`Ephemeral`（临时节点）、
    `AcceptRoutes`、`AdvertiseExitNode`、`ExitNode`（启动时直连的出口节点）、
    `ExitNodeAllowLAN`。
  - `HasLoginState(dir)`：目录里有没有 `tailscaled.state`（已登录过）；
    `StateDir()`：默认状态目录（`%APPDATA%\JCGo\tailscale`）。
- 状态绝不造假：`Status.Connected` 只有在 control 回报
  `BackendState == "Running"` 且拿到 Tailscale IP 时才是 true；
  未启动时 `Status()` 直接回“未启动”，不碰网络。
- 没 auth key 且无登录状态时，`Start` 立刻报 `ErrAuthKeyRequired`，
  不挂起、不假装连上。auth key 只进内存：日志经 `logf` 脱敏
  （出现 key 一律替换成 `[auth-key 已隐藏]`），错误里也不带 key。
- `SetExitNode` 按节点名 / MagicDNS 全名 / Tailscale IP / 节点 ID 找 peer，
  找不到报明确错误；未连上时报 `ErrNotConnected`。
- `Ping` 走 `local.Client.Ping`（DERP/直连打洞实测），返回毫秒数；
  目标不存在或不通时报明确错误，不编数字。

## 没做什么（诚实缺口）

- **真登录 / 真连通 / exit node 实际生效 / ping 延迟 / tailnet DNS**：
  沙箱无 Tailscale 账号、没注册过，全部未验证。需用户在真机上
  到 Tailscale 后台生成 auth key（建议用临时 key + 设过期时间），
  填进设置后验。见 INTEGRATION.md 的真机待验清单。
- **AcceptRoutes / AdvertiseExitNode 的实际生效**：只做到把偏好写进
  tsnet 的 `Prefs`，没在真 tailnet 里验证过路由下发与出口宣告。
- **与 mihomo 的流量分工**：tsnet 是独立 netstack，不改系统路由表；
  要让代理流量走 tailnet exit node，需集成层把 mihomo 的出站 dial
  指向 `Node.DialContext`（见 INTEGRATION.md），这一步是接线不是本包。
- **安卓端**：本包是 Windows Go 专用。安卓只有状态机
  （`TailscaleMesh.kt`），传输层需官方 IPN AAR 或 gomobile，
  沙箱无 NDK 做不了（见 INTEGRATION.md）。

## 体积代价（实测，2026-12-22 沙箱）

探针：空 main / 仅 import 本包 / 仅 import mitm 包，
`go build -trimpath -ldflags "-s -w"`，Linux 与 `GOOS=windows CGO_ENABLED=0`，
UPX `--best --lzma`（`~/workspace/upx-bin/upx`）。探针在
`~/workspace/v237-tailscale-mitm/size-probe/`。

|  | 空 main | +mitm | +tailscale |
|---|---|---|---|
| Linux 未压缩 | 1,216,672 | 3,592,455 | 20,357,383 |
| Linux UPX 后 | 450,728 | 1,234,980 | 6,052,020 |
| Windows 未压缩 | 1,215,488 | 3,680,768 | 20,630,016 |
| **Windows UPX 后** | **442,880** | **1,247,744** | **6,049,792** |

- **Tailscale 增量（UPX 后）：Linux +5,601,292 字节（约 5.34 MiB），
  Windows +5,606,912 字节（约 5.35 MiB）。** 大头是 tsnet 拉进来的
  gvisor netstack、wireguard-go、DERP/magicsock、QUIC 等——这些是
  Tailscale 客户端本身，没法靠“复用已有依赖”省掉。
- MITM 增量（UPX 后）：Windows +804,864 字节（约 0.77 MiB）。
- 两项合计（UPX 后，Windows）：约 **+6.11 MiB**。

> 注意：探针基线是空 main。真实 App 里 crypto/tls、net、encoding/json
> 等标准库已被 mihomo 链接，所以实装增量会比探针数小一些；但 Tailscale
> 的大头（gvisor、wireguard-go、DERP）是它独有的，5.3 MiB 这个量级
> 基本躲不掉。

### 对 25 MiB 预算的结论

- v2.3.6 的 `JCClash.exe`（UPX 后）已是 **31,267,328 字节**，
  本身已超 25 MiB（26,214,400 字节）预算约 5.0 MiB。
- 直接内嵌 Tailscale + MITM：约 **37.7 MiB**（UPX 后估算），远超预算。
- 即使地理库移出腾出空间，Tailscale 也会吃掉其中约 5.35 MiB。
- **建议（需总协调/用户定）**：Tailscale 做成独立 helper 二进制
  （首次启用时从 GitHub release 按需下载，验哈希后运行；或随安装包
  分开发），主 exe 不内嵌 tsnet；MITM（纯标准库，约 0.77 MiB 探针
  上限、实装更小）可以内嵌。本包的 API 设计成与 helper 进程
  也能对接（`Node` 是纯 Go 调用，helper 侧可包一层本机 HTTP/stdio
  再调它），不锁死内嵌一种形态。

## 依赖与构建

- `go.mod`：`go 1.27.4`，`require tailscale.com v1.106.7`。
  **注意**：tailscale.com v1.106.7 要求 Go ≥ 1.27.4；主 app 的 go.mod
  目前是 go 1.26.0。集成时二选一：
  1. 把主模块 go 指令升到 1.27.4（并确认 mihomo 与其他依赖在 1.27 下
     编译通过）；或
  2. Tailscale 独立成 helper 二进制（同时解决体积问题，推荐）。
- 沙箱 Go：`/home/hatch/go/bin/go` 1.23.0，工具链缓存里有 go1.26.0，
  已自动下载 go1.27.5；不要设 `GOTOOLCHAIN=local`。
- **沙箱坑**：`/tmp` 是 512 MiB tmpfs，编译 tailscale 依赖树会把
  `/tmp` 写满（`no space left on device`）。构建时务必
  `TMPDIR=$HOME/workspace/.gobuild-tmp`（overlay 上有空间）。

## 测试

`go vet ./...` 干净；`go test -count=1 -v ./...` **5/5 通过**
（日志：`~/workspace/v237-tailscale-mitm/test-logs/go-tailscale-tests.log`）：

- `TestValidate`：配置校验（缺 Dir/Hostname、非法 ControlURL 等）。
- `TestStartWithoutKeyOrState`：无 key 无状态时 Start 立刻报
  `ErrAuthKeyRequired`，且状态仍是“未启动”。
- `TestStartWithFakeKeyDoesNotLeak`：假 key 启动 30 秒后失败，
  错误与日志里都不出现 key 明文。
- `TestFromIPNStatus`：`ipnstate.Status` → `Status` 的映射
  （Running+IP=已连接；其他状态一律未连接；peers/exit node 映射）。
- `TestHasLoginState`：有/无 `tailscaled.state` 的判定。

真机待验见 INTEGRATION.md。
