# JC Clash — Android 客户端（v2.2，Kotlin 版）

精简 Clash：订阅导入、节点选择、开关代理（TUN 全局代理）。界面全部中文，
只留最要紧的功能，不做大而全的客户端。主界面永远只留“订阅·选节点·开关”
三件事，新功能一律放第二屏（“更多”）或下方分区。

v2 改名：原名 MiniClash（包名 com.miniclash）→ **JC Clash（包名 com.jcclash）**，
JC 是 Jian Chen 的缩写。v1 是 debug 签名，v2 起用正式 release 签名。

## 结构

```
mini-clash-android/
  libs/            第三方库（已下载，不含用户任何订阅/账号信息）
    libmihomo-android-v0.3.23.aar   mihomo 核心（v1.19.36），oviron/libmihomo-android
    kotlin-stdlib-2.2.0.jar         AAR 的 Kotlin facade 运行时需要
    snakeyaml-2.3.jar               订阅 YAML 解析
  app/
    AndroidManifest.xml
    res/           布局与字符串（全部中文）、启动图标（见“图标”一节）
    assets/
      geosite.dat / geoip.metadb   分流数据库（随包打包，见“分流规则”一节）
      core-sha256.txt              核心校验值（见“防后门监控”一节）
    src/com/jcclash/   （全部 Kotlin；2026-12-21 由 Java 逐文件迁移，见“Kotlin 迁移”一节）
      MainActivity.kt         主界面：订阅、自动更新设置、模式、节点列表（带延迟）、圆形大开关
      MiniVpnService.kt       VpnService + TUN，调 mihomo 核心
      SubParser.kt            订阅解析（多协议 + 坏节点跳过记日志）
      ConfigGen.kt            生成 mihomo config.yaml（模式 + 自动选择组 + 分流规则）
      DelayTester.kt          节点延迟测试（走核心外部控制接口）+ 真活检测
      SubFetcher.kt           下载订阅（只走 HTTPS，主界面与后台服务共用）
      SubUpdateService.kt     后台自动更新订阅的服务
      SubUpdateReceiver.kt    闹钟/开机广播接收器
      SubUpdateScheduler.kt   自动更新闹钟（AlarmManager）
      NodeAdapter.kt          节点列表适配器（名字 + 延迟 + 国旗 + 抖动/丢包）
      GeoData.kt              分流数据库校验与拷到私有目录
      RegionUtil.kt           节点名识别地区（国旗/地区码/中文名）
      TrafficStats.kt         流量统计（今日/本月，代理转发与 App 自身分开记）
      ExitInfo.kt             出口 IP 查询（ipinfo.io，IP 只显示部分）
      DiagnosisRunner.kt      一键诊断（连通性 / 流媒体 / 下载测速）
      SubStore.kt             多订阅存取（切换 / 聚合去重）
      SubMerge.kt             多订阅合并去重
      MoreActivity.kt         第二屏：流量、出口、诊断、订阅管理、联网记录等
      ConnectionsActivity.kt  连接记录页（核心 /connections WebSocket）
      ConnectionsClient.kt    最小 WebSocket 客户端 + 快照解析
      Json.kt                 迷你 JSON 解析器（不用 org.json）
      CoreVerify.kt           核心文件 SHA256 校验
      NetGuard.kt             本 App 联网白名单与拦截记录
      AppUpdate.kt            应用内自动更新（纯逻辑：版本比较/取 tag/签名校验）
      AppUpdateRunner.kt      应用内自动更新（联网下载 + 系统安装器安装）
      AppUpdateInstallReceiver.kt  安装结果接收器（成功删缓存 APK）
  keystore/        JC Clash 专用 release keystore 与密码（见“签名”一节）
  icon-options/    备选图标（用户从中选了蓝色猫娘）
  build.sh         手动打包：aapt2 -> kotlinc + javac -> R8 -> zipalign -> apksigner（release）
  proguard-rules.pro  R8 规则：只瘦身、不混淆；自家代码全部保留（见“打包”一节）
  tools/           Temurin JDK 17、R8 9.6.3（Google Maven 下载）、Kotlin 编译器 2.2.0
  test/            JVM 单测 + 核心端到端测试（全部 Kotlin，见“测试”一节）
  research/        参考源码（flint-android、libmihomo-android，仅供查阅）
```

## 核心

- **mihomo v1.19.35**，通过 `oviron/libmihomo-android` v0.3.22 的 AAR 集成（SHA256 已校验：`f283d6e79a329a53e65f3cfafe78df6cf52129e0e366689b8a194e18ed2f627c`）。
- 调用方式（Kotlin 直接调同一个 `Clash` 对象，与迁移前 Java 的 `Clash.INSTANCE.xxx` 是同一调用）：
  `Clash.load()` → `quickSetup(home-dir=config.yaml 所在目录, selected-map)` → `VpnService.Builder.establish()` 取 fd → `Clash.startTUN(fd, …, stack=system, address=172.19.0.1/30, dns=172.19.0.2, mtu=1400)`；停止时 `Clash.stopTun()`。
- 流量：轮询 `Clash.getTraffic()`（上下行 B/s）、`Clash.getTotalTraffic()`（累计）。
- 生成的 config.yaml：`mode` 三档（rule / global / direct）、`mixed-port: 7890`、DNS fake-ip（198.18.0.1/16）、三个策略组（自动选择 url-test / PROXY / GLOBAL）、`external-controller: 127.0.0.1:9090`（供界面测延迟与连接记录）。config 里不写 `tun:`，TUN 由 `startTUN` 用 VpnService 的 fd 直接建。

## Kotlin 迁移（2026-12-21，v2.1 Java 版 → Kotlin 版）

- App 源码 23 个文件 + 测试 3 个文件全部迁到 Kotlin，类名、包名、对外接口不变；`res/layout` XML 与构建脚本、`out/gen` 生成的 R.java 除外，代码库里不留手写 Java 文件。
- 迁移文件（23 个 App + 3 个测试）：Json、CoreVerify、GeoData、NetGuard、RegionUtil、TrafficStats、ExitInfo、SubMerge、DiagnosisRunner、DelayTester、SubFetcher、ConfigGen、SubParser、SubStore、ConnectionsClient、SubUpdateService、SubUpdateScheduler、SubUpdateReceiver、NodeAdapter、ConnectionsActivity、MoreActivity、MiniVpnService、MainActivity；测试：GenTestConfig、ParserConfigTest、MoreFeaturesTest。
- 逐文件迁移，每转完一个跑 JVM 单测（195 项）保持全绿；Android 相关文件定期跑 `./build.sh` 验证编译与 R8。
- JNI 部分原样保留：`Clash.load / bridgeABI / quickSetup / startTUN / stopTun / isLoaded / getTraffic / getTotalTraffic` 的调用与传参不变，只是 Java 的 `Clash.INSTANCE.xxx` 写成 Kotlin 的 `Clash.xxx`；`InvokeInterface` / `TunInterface` 两个回调接口的签名不变。
- 迁移写法约定：静态工具类用 `class X private constructor()` + `companion object`，静态方法加 `@JvmStatic`，Java 直接读的静态字段加 `@JvmField`（如 `MiniVpnService.running`、`SubUpdateScheduler.INTERVALS_HOURS`），编译期常量用 `const val`；嵌套类（如 `NetGuard.BlockedException`、`SubStore.Sub`、`ConnectionsClient.Conn`）留在外层类里，不进 companion；Kotlin 里 `Byte` 没有位运算（`ConnectionsClient` 的帧解码先转 Int 再 `xor`）；`snakeyaml` 的 `setAllowUnicode(true)` 必须显式调 setter。
- 编译器：Kotlin 2.2.0（JetBrains 官方 GitHub release，`tools/kotlin-compiler-2.2.0.zip`，SHA256 `1adb6f1a5845ba0aa5a59e412e44c8e405236b957de1a9683619f1dca3b16932`；发布页正文没找到可核对的该 zip 校验值，下载走 GitHub 官方 HTTPS，解压 CRC 通过）。构建脚本已支持 Kotlin/Java 混编（kotlinc 先编 `.kt`、javac 再编 `.java`），迁移完成后已无 Java 源码可编，混编逻辑留着备用。
- 迁移后测试：JVM 单测 195/195、核心 e2e 29/29（见“测试”一节）。

## v2.2 新功能（2026-12-21）

### 应用内自动更新

- **检查**：启动时检查一次（不走 GitHub API，走 `/releases/latest`
  的 302 跳转拿最新 tag，和核心更新同一个办法；GitHub 未登录 API
  限流 60 次/小时，之前核心更新已踩过这个坑）。本机版本是 Manifest
  的 versionName（v2.2 起正式写版本号：versionCode 3、versionName 2.2；
  v2.1 及之前没写版本号，aapt2 显示为空）。
- **提示**：有新版就弹窗问“是否下载并安装”，用户点了才下载，不问不下；
  点了“以后再说”就记下这个版本，下次启动前不再问。
- **下载**：从本仓库（chendiedie95/jc-clash）的 release 里下新版 APK
  （约 20MB，界面提醒用 Wi-Fi）；下载会 302 跳到
  release-assets.githubusercontent.com，已加进 NetGuard 白名单，
  每一跳的 host 都必须在白名单里，否则拦截。
- **验签名**：下完先验签名——新 APK 的签名证书必须与本机已装 App
  的签名证书一致（比证书 SHA-256），不一致直接删掉、拒绝安装
  （fail-closed，绝不装来路不明的包）。
- **安装**：走系统安装器（PackageInstaller），弹安装确认框由用户点
  确认，绝不静默安装。Android 8+ 没开“允许安装未知应用”时，先弹
  对话框让用户去系统设置里开，绝不绕过。安装成功后删掉缓存里的 APK。
- **注意**：v2.2 打包时 GitHub 上最新 release 还是 v2.1，所以刚装好
  的 v2.2 检查会报“已是最新版”；等 v2.2 发到 GitHub release 上，
  检查才会提示更新。真机下载、签名校验、安装流程未验证。

### 开启按钮放最上面

- 主界面那个 168dp 圆形大开关从底部挪到最上面：标题下面第一个就是它，
  不用翻到底才找得到。状态三行（状态/当前节点/流量）留在底部，模式、
  订阅、节点列表顺序不变。
- **舒适度核查**（沙箱无真机、无模拟器，只能验静态部分）：
  - 布局是竖直 LinearLayout，子项依次排列，没有绝对定位，不可能重叠；
    aapt2 编译 + 链接通过，所有资源引用都对得上；APK 里解出的布局
    顺序已核实：标题行 → 开关 → 模式 → 订阅 → 节点列表 → 状态三行。
  - 开关 168dp 大圆钮，圆心“开启/停止”20sp 粗体字，字比圆小得多，
    不会被切；开关背景 power_on/power_off 用的绿 `#22A06B` /
    灰 `#9AA0A6` 在浅色与深色两套 colors.xml 里都有（深色版绿加亮到
    `#3ECF8E`、灰 `#6B7280`），白字在两种底色上都看得清。
  - 高度预算：固定内容约 730dp（标题 48 + 开关 188 + 模式 98 +
    订阅 141 + 节点两行 114 + 状态三行 79 + 上下边距 32），和 v2.1
    总高度基本一样（只多了 8dp 上下边距），节点列表剩的空间没变；
    典型手机可用高度约 700–870dp，列表剩约 0–140dp（1–2 行），
    本来就很满——好处是开关再也不会被挤到屏幕外。
  - 真机实际外观（间距观感、不同尺寸屏幕、深色实截）未验证，需真机看。

## 9 个新功能（2026-12-21，全部 Kotlin 写）

主界面仍只留“订阅·选节点·开关”三件事，新功能都在第二屏“更多”或主界面订阅行里。

1. **流量提醒**：本月流量用到用户自己设的上限阈值就提醒（默认 80%），分母是用户在“更多”流量卡里填的本月流量上限（GB），分子是代理转发月总量（上下行之和）。到阈值时小字变红、发通知栏提醒，同一月只提醒一次，下月重新算。提醒只在 App 内 + 通知栏，不上传。纯逻辑 `TrafficAlert`（占比、月份键、GB 换算）+ `TrafficAlertNotifier`（通知渠道 `jc_clash_alert`）；主界面记流量时（最多每 5 秒）与第二屏刷新流量时共用去重标记。
2. **定时开关**：用户设开/关时间段，到点自动开、到点自动关。`ScheduleLogic` 纯时间计算（跨夜支持，开=关视为全天开）；`ScheduleManager` 用 AlarmManager 排闹钟，Android 12+ 无精确闹钟权限时降级非精确（可能晚几分钟，界面已说明）；到点由 `ScheduleReceiver` 开（走共用的 `ProxyStarter`，VPN 未授权或后台启动被拦时发通知让用户点一下，不假装成功）或关，并排下一次。MoreActivity“定时开关”卡：开关 + 两个时间按钮（framework TimePickerDialog）。
3. **深色模式**：跟随系统，也可手动切换（跟随系统 / 浅色 / 深色）。`ThemeMode` 在 `attachBaseContext` 里给三个 Activity 换夜间配置；`values-night/colors.xml` 与浅色一一对应，延迟绿/黄/红在深底上加亮过，圆形开关、节点卡片、选中态都走资源颜色；代码里原先写死的颜色（MainActivity 排序按钮、MoreActivity 提醒红字、NodeAdapter 节点名/延迟色）全部改成 `resources.getColor(R.color.xxx)`；布局与 drawable 里的硬编码色也已清完。主界面在第二屏改完回来时发现模式变了就 `recreate()`。状态栏与系统弹窗仍跟系统走，不由 App 控制。真机深色外观、状态栏颜色未验证。
4. **快捷开关**：通知栏常驻开关一点就能开/关代理（MiniVpnService 通知上的动作按钮，运行中显示“停止”，未运行显示“开启”）；再加一个桌面小部件（1x1，显示“已开启/已关闭”，整块点击切换）。`ProxyToggleReceiver`（action `com.jcclash.ACTION_TOGGLE_PROXY`）处理切换，开不起来（没授权/没订阅）就打开主界面；`ProxyWidgetProvider` 负责小部件刷新，代理状态变化时也刷新。切换后立刻刷新可能短暂显示旧状态（stopService 是异步的），onDestroy 时会再刷新一次。真机小部件外观/点击、通知栏动作效果未验证。
5. **剪贴板识别订阅**：打开 App 时检查剪贴板，里面有 https 订阅链接就弹窗问要不要导入，用户点了才导，同一条链接只问一次。`ClipboardHelper.extractSubscription` 只认 `https://` 开头的链接，去掉末尾标点；Android 12+ 读剪贴板会弹系统自己的粘贴提示，是系统行为。
6. **扫码导入订阅**：主界面订阅行加“扫码导入”按钮，打开 `ScanActivity`（framework Camera2 取帧 + ZXing 解二维码，只认 QR_CODE），扫到自动回传链接，仍要过 HTTPS 校验才导入（非 https 拒绝并提示）。ZXing core 3.5.3 从 Maven Central 下载，`libs/zxing-core-3.5.3.jar`，SHA1 已核对（`ca1349214a356cd7958651b2d5a0e1f3811a9c4b`）。相机用 framework Camera2（minSdk 21 可用），不用 CameraX；运行时权限用 framework `requestPermissions`。JVM 测试用 `QRCodeWriter` 编码再解码往返验证。相机预览、权限、真机扫码效果未验证。
7. **收藏节点**：节点长按收藏（“自动选择”不能收藏），收藏的置顶显示（自动选择仍在最前），收藏节点名前挂 `★ `。`FavoriteNodes` 纯逻辑（置顶 + 组内按延迟排，null 延迟最后）；收藏记在 prefs `fav_nodes`（节点名集合），只存本机。
8. **开机自启**：可选开关，默认关闭。打开后开机自动启动代理（`SubUpdateReceiver` 的 BOOT_COMPLETED 分支先重排自动更新闹钟，再调 `BootStart.maybeStart`；与定时开关共用 `ProxyStarter`）。诚实口径：VPN 未授权时后台弹不出授权框，Android 12+ 后台启动前台服务可能被系统拦住，两种情况都发通知让用户点一下启动，不假装成功。真机开机效果未验证。
9. **核心自动更新**：检查 oviron/libmihomo-android 官方新版，有新版就提醒用户，确认后下载、验官方哈希、替换两个 .so，失败自动回滚旧版。来源已核实：每版附 5 个资产（`.aar`、`.aar.sha256`、`.aar.asc`、`.aar.sig`、`.metadata.json`）；metadata.json 里有 wrapper、core 版本、bridgeABI、AAR SHA256（v0.3.22 的实测内容与构建时校验的 AAR 哈希一致）。检查不走 GitHub API（未登录 API 限流 60 次/小时，沙箱出口已被限流过），改走 `/releases/latest` 的 302 跳转拿最新 tag，再下该版 metadata.json。只接受 bridgeABI=4 的新版（与当前 facade 一致），接口变了就拒绝并提示等 App 更新。下载 AAR（约 46MB，界面提醒 Wi-Fi 下更新）后验 metadata 里的 SHA256，再从 AAR 解出 arm64 的 `libclash.so` 与 `libmihomo-jni.so` 到 App 私有目录 `core-update/`，写 `version.txt`（tag + 两个 .so 的哈希），原子换目录；任何一步失败都删临时文件、保留旧版。MiniVpnService 启动时优先校验并加载更新版目录（对 version.txt 记的哈希验两个 .so），对不上就删掉更新版回滚内置版，内置版仍按老办法对 assets 的 `core-sha256.txt` 校验。NetGuard 白名单已有 github.com 与 objects.githubusercontent.com，无需扩口子（白名单说明已补“核心更新查 github.com”）。真机下载、替换与加载未验证；当前最新版就是 v0.3.22（与内置一致），检查会报“已是最新版”，更新流程本身在真机上还没跑通过。

## v2 新功能

- **自动更新订阅**：间隔三档（6 / 12 / 24 小时）+“启动时更新”开关。AlarmManager 非精确重复闹钟到点拉取，后台服务下载解析后保存，代理在跑就重写配置并重启核心让新节点生效，完成后发一条通知报结果。开机后闹钟自动重排。
- **协议支持**：订阅解析从 vless / vmess / trojan 扩展到 mihomo 支持的主流协议——Shadowsocks（ss）、Hysteria2、TUIC、SOCKS5、HTTP/HTTPS。按协议校验必填字段（比如 ss 要 cipher + 密码、tuic 要 uuid + 密码）；解析不到的节点跳过并把原因记进 `parse.log`，不让一个坏节点拖垮整个导入。订阅里写 `shadowsocks` 的自动按 `ss` 处理。
- **圆形大开关**：底部矩形按钮改成直径 168dp 的大圆钮，开启时绿色、关闭时灰色，圆心写“停止”/“开启”，一眼看清状态。
- **节点延迟**：每个节点右边显示延迟（绿色 <300ms、橙色 <800ms、红色更慢、超时显示“不通”）。走核心外部控制接口 `/proxies/{节点}/delay` 测，启动成功后自动测一次，也有点“测速”按钮手动测。
- **自动选择**：节点列表第一项是“自动选择”，背后是 url-test 策略组（每 5 分钟测一次，容差 50ms），按延迟自动挑最快节点；默认就选它。
- **模式切换**：规则 / 全局 / 直连三档。全局模式走 GLOBAL 组，直连模式全部直连；换模式重写配置并重启核心。

## v2.1 新功能

### 分流规则（真正的规则模式）

规则模式的 rules 按顺序匹配：

```
GEOSITE,PRIVATE,DIRECT            局域网 / 私有地址直连
GEOSITE,CATEGORY-ADS-ALL,REJECT   广告拦截
GEOSITE,CN,DIRECT                 国内网站直连
GEOIP,CN,DIRECT,no-resolve        国内 IP 直连
MATCH,PROXY                       其余兜底走代理
```

注意广告规则放在 CN 前面：geosite 里国内广告域名同时在 CN 分类里，
放后面会被 CN 先匹配直连、拦不住。全局 / 直连模式不动。
模式行下面有一句小字说明（规则：“国内直连、国外走代理、广告拦截”）。

**分流数据库**：随 APK 打包，来源 MetaCubeX/meta-rules-dat 的 latest
发布（2026-12-21 01:26 发布），`geosite.dat` 4,377,990 字节、
`geoip.metadb` 8,537,284 字节，存 `app/assets/`，sha256 已校验，
geosite 里核实含 `CN` / `PRIVATE` / `CATEGORY-ADS-ALL` 分类，
geoip 里核实含 `CN`。首次启动时拷到 App 私有目录供核心用。

**保底**：数据库缺失或损坏时，规则模式自动退回只有 `MATCH,PROXY` 的
保底配置并在界面上提示一句，绝不让核心起不来。已实测：完整规则配置
放在无数据库的目录下，核心启动失败——所以保底不是摆设，是必需的。
config 里不写 `dns.fallback` 强制下载 GeoIP（v1 的教训：没网时核心起不来）。

### 界面美化（蓝色猫娘主题，清新浅色风）

- 主色天蓝 `#60B9ED`（取图标底色实测值），开启绿 `#22A06B`、关闭灰
  `#9AA0A6`，红只做超时延迟这类警示；主色不超过三种。
- 标题“JC Clash”旁边放小的猫娘图标（复用启动图标）。
- 模式三个选项换成分段式胶囊按钮（一排，选中态天蓝底 + 白字）。
- 订阅输入框、导入/更新按钮、测速按钮圆角与间距统一；节点列表每行
  做成圆角小卡片，名字和延迟左右排布，选中的行浅蓝底 + 天蓝边；
  状态三行文字间距拉开；圆形大开关加了阴影。
- 只做视觉，不改布局结构、不加功能、不改文案（全中文）。
- 已知取舍：订阅输入框套了圆角背景后，下拉箭头（Spinner）会丢一个
  小三角，不影响使用。

### 七项好用功能（都在第二屏“更多”，主界面只留订阅·选节点·开关）

1. **节点真活检测**：测速不光测延迟，还真走代理拉数据（`/delay`
   本身就是经节点拉 generate_204）；每节点拉 2 次算平均延迟、抖动、
   丢包次数，抖动大（>150ms）或丢包标琥珀色“抖动/丢包”，打不开的
   显示红色“不通”。测速结果里不通的节点默认隐藏（可取消勾选）。
   自动选择策略组仍用延迟数据。
2. **流量统计**：实时上下行速度；今日、本月用了多少流量；历史只存
   本机文件（`traffic-days.txt`，最多 90 天），不上传。
3. **出口信息**：显示当前出口节点和出口 IP 的国家、运营商（经代理
   查 ipinfo.io，查不到留空不报错）；IP 默认只显示部分（藏掉末段）。
4. **节点一眼看清**：按节点名识别地区显示国旗（文字国家码/emoji）；
   可按地区筛选、按延迟排序；支持多条订阅并存切换，聚合时按名字去重。
5. **一键诊断**：点一下跑一遍网站连通性（Google / YouTube / GitHub /
   Cloudflare / 百度）、流媒体解锁（Netflix / Disney+，只按状态码报
   “可能已解锁/被屏蔽/测不到”）、当前节点下载测速，结果列出来。
6. **断网保护**：App 里给入口说明并跳转到系统 VPN 设置去开
   “始终开启 VPN + 没有 VPN 时阻止连接”，不自己造轮子。
7. **按应用分流**：第二屏里选“这些 App 不走代理”列表（VpnService
   的 `addDisallowedApplication`），下次启动代理时生效。

### 防后门监控（让软件自己证明自己干净）

1. **核心验真**：启动核心前校验内嵌 `libclash.so` 的 SHA256，对照随
   App 打包的 `assets/core-sha256.txt`（构建时从已验 AAR 里取
   arm64 的 libclash.so 算出，`3381aeca…b1fa96`）；AAR 本身构建前
   先对官方 release 哈希校验（`f283d6e7…f627c`，对不上拒绝构建），
   打包后还从 APK 里解出 `.so` 复核一次。对不上就报警、不启动核心。
   口径：验的是“和构建时打包的那个文件一致”+ AAR 对官方哈希；能
   发现安装后替换/篡改/重新打包。
2. **自身联网清单**：第二屏“本软件联网记录”，列出 App 自己发起的
   联网：订阅更新、测延迟、出口 IP 查询、诊断；白名单只允许这几类
   地址（127.0.0.1 本机接口、ipinfo.io、诊断的 8 个站、Geo 数据库
   的 GitHub 释放主机、用户输入的那一个订阅地址）。白名单之外的
   一律拦下来并在界面上报警、记一条 `[已拦截]`。只管本 App 自己的
   联网，管不了别的 App。记录最多 200 条，只存本机。
3. **流量分开算**：流量统计里“代理转发的流量”和“App 自己用的流量”
   分开展示（App 自身 = 系统按 UID 计的本 App 全部联网 − 代理转发）。
   口径：核心计数是应用层字节、系统计数是 IP 层含包头，约 3% 包头差
   正常，突然多出一大截才需要留意。
4. **订阅只走 HTTPS**：非 `https://` 开头的订阅地址拒绝导入并提示；
   跳转只允许同站 https，跨站或降级成 http 的跳转一律拦截。注意：
   这会打破短链/跨 CDN 跳转的订阅，是按要求严格执行。

### 本机连接记录

接核心控制接口 `/connections`（WebSocket 实时推，`127.0.0.1:9090`），
第二屏里加“连接记录”页，实时列出本机当前连接，每行显示：域名或目标
地址、走的规则、走的节点、上下行速度、已传流量、持续时间。代理关了
就清空；数据只存在本机内存里，不写盘、不上传。

## 图标

启动图标是用户选的**蓝色猫娘**：浅蓝头发、白色猫耳、星星发卡、天蓝色底。
源文件 `icon-options/jc-icon-blue-chosen.webp`（1600×1600），转成 PNG 后按
Android launcher icon 尺寸放进 `res/mipmap-*`：mdpi 48px、hdpi 72px、
xhdpi 96px、xxhdpi 144px、xxxhdpi 192px，`ic_launcher.png` 方形版与
`ic_launcher_round.png` 圆形裁剪版各一份。图标本身就是圆角方形底，
生成时没有再套圆角、没有留白。Manifest 里 `android:icon` 与
`android:roundIcon` 已指向新图标，打包后已核实 APK 里 5 个密度各有
方形版与圆形版，`aapt2 dump badging` 各密度图标均指向新图。

## 签名（release）

- v2 起用正式 release 签名，不再用 debug 签名。
- keystore：`keystore/jc-clash-release.keystore`（JC Clash 专用，
  **不要用 `~/.android/debug.keystore`，也绝对不要碰苍穹峡谷游戏那个
  keystore**），别名 jcclash，RSA 2048，有效期 25 年，
  证书 SHA-256 指纹 `7E:05:56:22:C4:E7:4F:65:7B:34:CB:73:0D:1A:8D:E3:73:D7:0C:DB:7F:19:BB:88:B4:3E:8C:EC:84:59:9B:72`。
- 密码：`keystore/keystore-passwords.txt`（随机生成，权限 600）。
  **这两个文件和游戏那个一样重要：keystore 和密码丢了，以后就没法再
  更新同一个包名的 App，只能卸载重装。**
- `apksigner verify` 结果：v1 方案 true、v2 方案 true、v3 方案 true
  （v3.1/v4 false 是 apksigner 默认不签那两档，不是问题）。
- **先卸载 v1 再装 v2**：包名已改成 com.jcclash，且 v1 是 debug 签名、
  v2 是 release 签名，签名不同不能直接覆盖安装。手机上如果装过 v1，
  先卸载再装 v2（订阅链接要重新粘贴一次）。

## 打包

本机原来没有 JDK，已下载 Temurin JDK 17 到 `tools/`。Android SDK 复用 `~/workspace/android-sdk`（build-tools 34.0.0、platform android-34、platform-tools adb），打包脚本复用 `~/workspace/apk-build/manual/build.sh` 的手动流程。

```bash
./build.sh   # 产物：out/jc-clash-release.apk
```

只打 arm64-v8a。release 签名用上面说的专用 keystore。

构建时自动做的校验（任一步失败就停，不出包）：
- Geo 数据库两文件 ≥100KB 且 sha256 对得上；
- AAR 对官方 release 哈希（`f283d6e7…f627c`）；
- 从已验 AAR 取 arm64 libclash.so 算哈希写 `assets/core-sha256.txt`；
- 打包后从 APK 解出 `lib/arm64-v8a/libclash.so` 复核哈希一致；
- dexdump 烟雾检查：关键类都在 dex 里（MainActivity、MiniVpnService、
  MoreActivity、ConnectionsActivity、GeoData、TrafficStats、RegionUtil、
  ExitInfo、DiagnosisRunner、SubStore、SubMerge、Json、CoreVerify、
  NetGuard、ConnectionsClient、libmihomo Clash）。

注意：R8 默认的类合并优化会把纯静态工具类（TrafficStats、CoreVerify
等）的方法并进别的类，dex 里就找不到原类名——`proguard-rules.pro`
里已把 `com.jcclash.**` 全部保留，行为不变，smoke check 才能查到。

### 体积对比（v1 → v2 → v2.1）

| | v1 | v2 | v2.1 |
|---|---|---|---|
| APK 总大小 | 43,102,904 字节（约 41MB）| 14,911,189 字节（约 14MB）| **20,499,668 字节（约 19.5MB）** |
| 签名 | debug | release（专用 keystore）| release（专用 keystore）|
| classes.dex | 2,633,424 字节 | 268,044 字节 | 341,060 字节 |
| libclash.so（APK 内占用） | 42,235,008 字节（原样存放） | 14,595,589 字节（deflate 压缩存放） | 14,595,589 字节（deflate 压缩存放）|

v2.1 比 v2 大约 5.6MB，主要是随包打包的两个分流数据库（geosite.dat
4.2MB + geoip.metadb 8.2MB，APK 里压缩存放后约 5.6MB）。

v2 省体积的两招：R8 9.6.3 只瘦身、不混淆（`proguard-rules.pro`），把没用到的
kotlin-stdlib 方法裁掉，dex 从 2.6MB 瘦到 262KB；libclash.so 是 41MB 的
Go 二进制，改 deflate 压缩存放（APK 里 .so 压缩存放是允许的，Manifest 里
`extractNativeLibs=true`，安装时系统会解压出来）。资源本来就只有一个布局
加几个图标，没什么可裁的。build-tools 34 自带 d8，不带 R8，R8 9.6.3 是从
Google Maven（dl.google.com）下载的，存在 `tools/r8.jar`。

## 测试

- JVM 单测：`bash test/run-tests.sh`，ParserConfigTest 61 项 +
  MoreFeaturesTest 204 项 + AppUpdateTest 26 项，**291 项全部通过**（规则生成三档与保底、
  地区识别、国旗、流量分开算与 90 天裁剪、出口 IP 解析与掩码、诊断
  状态映射、多订阅合并去重、真活检测抖动/丢包计算、核心校验已知向量、
  联网白名单与拦截计数、HTTPS 判定与跳转安全判定、迷你 JSON 解析、
  WebSocket 帧解析与快照解析、连接速度跟踪；9 个新功能新增 31 项：
  流量提醒占比/阈值/跨月、定时开关白天与跨夜时段/下次事件、快捷开关
  开关判定、剪贴板链接提取、收藏置顶与延迟排序、二维码编解码往返与
  空白帧、核心更新版本比较/跳转取 tag/metadata 解析/AAR 解压/
  version.txt 读写/篡改后校验失败；v2.2 应用更新新增 26 项：
  版本号比较（两段/三段/预发布）、跳转取 tag、APK 下载地址拼装、
  签名证书 SHA-256 已知向量、签名一致性判定）。
- 核心端到端：`bash test/e2e/run-e2e.sh`，mihomo Linux 二进制（与 AAR 同版本
  v1.19.35）+ 本地 xray VLESS 测试服务器（随机测试 UUID，与用户无关），
  **29 项全部通过**：
  - rule 配置含 url-test 自动选择组、开了外部控制端口 9090；
  - 经 VLESS 代理访问 example.com 返回 200；
  - 延迟接口返回有效毫秒数（615ms）；
  - `/proxies` 里有自动选择组、类型是 URLTest；
  - `/configs` 显示 rule 模式；
  - 停掉 xray 后代理返回 000（流量确实走了 VLESS，不是直连）；
  - global / direct 模式都能启动，`/configs` 分别显示 global、direct；
  - **分流验证（靠 xray access log 区分路径）**：geo 规则配置含
    GEOSITE,CN,DIRECT、广告拦截、CATEGORY-ADS-ALL、GEOIP,CN,DIRECT；
    国外域名 example.com 走代理（200 且进了 xray 日志）；
    国内域名 baidu.com 直连（200 且没进 xray 日志）；
    广告域名 googleads.g.doubleclick.net 被拦截（000 且没进日志）；
    国内 IP 223.5.5.5 直连（404 且没进日志）；
  - **诊断/出口等价验证**：Google generate_204 经代理 204、GitHub
    200、ipinfo.io 返回国家字段、下载测速地址 200；Netflix 标题页
    只记录状态码（200），解锁与否随出口 IP 而定，不判定；
  - **连接记录**：`/connections` 快照返回 connections 字段、快照里有
    正在进行的 httpbin.org 连接、规则是 Match；WebSocket 流收到 2 条
    合法快照（首条 host=httpbin.org、rule=Match、
    chains=[本地测试-VLESS, 自动选择, PROXY]）；
  - **保底**：无数据库时保底配置启动，`/configs` 显示 rule；
    负控制（信息性）：完整规则配置在无数据库目录下核心启动失败。
- 测试里的注意点：
  - 沙箱里 Java 进程连本机回环被拦截（connect 假成功、数据被吞），
    JVM 测试只测纯函数与失败路径；活路验证靠 e2e 里 curl/Python
    对真核心做。
  - Cloudflare `__down` 端点对 100MB 以上的下载直接回 403（出口 IP
    限制），e2e 第 10 段改用 httpbin.org/delay/10 保持长连接。
  - e2e 开头有端口预检：7890/9090/10086 被占（比如 Windows 版的测试
    核心在跑）会直接报错退出，两个测试不能同时跑。
  - 2026-12-21 迁移后验证时 e2e 出现过一次 13 通过、16 失败，随后
    不改代码连续两次重跑都是 29/29 全绿；当时有个 03:40 的僵尸
    mihomo 进程残留，端口随后已空闲，判定为环境抖动而非代码回归。
- 真机安装/启动/TUN/外观/真机连接记录/按应用分流真机效果/断网保护
  跳转真机效果/核心验真真机路径/深色模式真机外观与状态栏/桌面小部件
  真机外观与点击/通知栏开关真机效果/扫码相机真机效果/核心自动更新
  真机下载替换加载/开机自启真机效果/**应用内自动更新真机下载、签名
  校验、安装流程/开关放最上面后的真机实际外观与不同尺寸屏幕**：本机无
  Android 设备与模拟器（无 KVM），沙箱内无法验证，需在真机上装 APK
  实测。首次启动会弹系统 VPN 授权框，点允许即可。

## v2.2 产物（应用内自动更新 + 开关放最上面，2026-12-21 重新构建）

- `out/jc-clash-release.apk`，20,663,730 字节（约 19.7MB，比 v2.1 大 ~4KB）
- md5：`c32cbb92da1cbd51f339d90a9c6db2ec`
- sha256：`508c99801ef2756df4d72b5acc94787546bd93dffaed95cd85c20f639ae4559f`
- versionCode 3、versionName 2.2（v2.1 及之前没写版本号）；
  apksigner v1/v2/v3 均为 true，1 个签名者；包名 com.jcclash。
- APK 内已核实：`assets/geosite.dat`、`assets/geoip.metadb`、
  `assets/core-sha256.txt` 都在；APK 内 libclash.so 的 SHA256
  `3381aeca3c683b7527e3e05c14fdc80d61b1f3ba5d364c58a6e371b025b1fa96`
  与 core-sha256.txt 一致（42,235,008 字节）；CAMERA 权限与
  REQUEST_INSTALL_PACKAGES 权限已进 APK；AppUpdateInstallReceiver
  已在 Manifest 里（exported=false）；APK 里解出的布局顺序已核实
  （标题 → 开关 → 模式 → 订阅 → 节点列表 → 状态三行）。
- v2.1 产物（历史值）：20,659,634 字节，md5 `132f317f35617f588b495bde764da9d7`，
  sha256 `447caac030fa45c48e542b4feffd116ac1d59116acb3da8e7710587175d351ec`。

## v2.1 产物（9 个新功能后，2026-12-21 重新构建）

- `out/jc-clash-release.apk`，20,659,634 字节（约 19.7MB，比 Kotlin 迁移版大 ~148KB，主要是 ZXing core）
- md5：`132f317f35617f588b495bde764da9d7`
- sha256：`447caac030fa45c48e542b4feffd116ac1d59116acb3da8e7710587175d351ec`
- apksigner v1/v2/v3 均为 true，1 个签名者；包名 com.jcclash。
- APK 内已核实：`assets/geosite.dat`、`assets/geoip.metadb`、
  `assets/core-sha256.txt` 都在；APK 内 libclash.so 的 SHA256
  `3381aeca3c683b7527e3e05c14fdc80d61b1f3ba5d364c58a6e371b025b1fa96`
  与 core-sha256.txt 一致（42,235,008 字节）；CAMERA 权限已进 APK。
- Kotlin 迁移版 v2.1 产物（历史值）：20,511,956 字节，md5 `922dc5239c4dc54975e6cdabf50ceaa6`，sha256 `44733c2299ff81f1a2939b40d2545dd269455648212d882792e103ff3d14a76e`。
- Java 版 v2.1 产物（历史值）：20,499,668 字节，md5 `ad3482c7bb2fcc448356416fa3c4b9c1`，sha256 `28d51115c526bc310c03cc89b5f80fc2cb37d95fe301ea409ce1e44e821a84c9`。

## v2.1 产物（Kotlin 版，2026-12-21 重新构建）

- `out/jc-clash-release.apk`，20,511,956 字节（约 19.6MB，比 Java 版大 ~12KB，Kotlin stdlib 的量）
- md5：`922dc5239c4dc54975e6cdabf50ceaa6`
- sha256：`44733c2299ff81f1a2939b40d2545dd269455648212d882792e103ff3d14a76e`
- apksigner v1/v2/v3 均为 true，1 个签名者；包名 com.jcclash。
- APK 内已核实：`assets/geosite.dat`、`assets/geoip.metadb`、
  `assets/core-sha256.txt` 都在；APK 内 libclash.so 的 SHA256
  `3381aeca3c683b7527e3e05c14fdc80d61b1f3ba5d364c58a6e371b025b1fa96`
  与 core-sha256.txt 一致（42,235,008 字节）。
- Java 版 v2.1 产物（历史值）：20,499,668 字节，md5 `ad3482c7bb2fcc448356416fa3c4b9c1`，sha256 `28d51115c526bc310c03cc89b5f80fc2cb37d95fe301ea409ce1e44e821a84c9`。

## 已知限制

- 只含 arm64-v8a 核心（.so 约 42MB，APK 约 19.6MB）；x86_64/armeabi-v7a 的手机装不上。
- d8 打包 kotlin-stdlib 2.2.0 时有一批 Kotlin metadata 警告（build-tools 34 的 d8 不认识新版 Kotlin 元数据），只影响 Kotlin 反射，核心 JNI 调用不受影响。R8 瘦身后 dex 里已用 dexdump 核实过关键类都在。
- base64 订阅解析用的 `java.util.Base64` 是 Android 8（API 26）才有的类，低版本手机上导入 base64 订阅会跳过 base64 尝试（已 catch 住，不会闪退）；明文 YAML 订阅不受影响。
- Android 5.0–6.0（API 21–23）上个别 Kotlin/snakeyaml 内部类的默认接口方法未经 desugaring 验证，现代手机（Android 7+）不受影响。
- 目标 SDK 33：Android 14+ 上前台服务通知用默认方式，首次启动时系统会弹 VPN 授权框，点允许即可。
- 自动更新用的是非精确闹钟（省电），到点时间可能前后浮动几分钟到十几分钟；手机厂商的后台限制（比如省电策略）可能推迟闹钟，更新失败会发通知告诉用户。
- 订阅只走 HTTPS 且跳转只允许同站：短链/跨 CDN 跳转的订阅会被拒绝导入（按要求严格执行）。
- 流量分开算的口径：核心计数是应用层字节、系统 UID 计数是 IP 层含包头，约 3% 包头差正常。

## 隐私

App 与代码里没有任何真实订阅链接、密码、UUID、服务器地址。订阅由用户自己在 App 里粘贴。流量统计、连接记录、联网记录只存本机，不上传。

## 发版规矩（内部，不对外）

- **“有人使用节点提醒”这个功能，任何版本的更新日志 / 发布说明 / GitHub release 说明里都不写、不提**（用户 2026-12-21 14:46 定）。功能本身照常做、照常发版，只对外只字不提。v2.3 的 GitHub 发布说明里那条已删掉；以后写每个版本的更新日志时先过一遍这条。
