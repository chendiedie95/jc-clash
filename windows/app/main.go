// JCGo —— Windows 网络调试工具 v2（原名 JC Clash）
// 单文件 Go 程序：内嵌 mihomo 核心，本地 Web 界面管理，开关即改系统代理。
// v2 新增：自动更新订阅、更多协议解析（URI 链接列表）、节点延迟、
// 自动选择策略组、规则/全局/直连模式切换、圆形大开关。
package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	_ "embed"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"runtime"
	"runtime/debug"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"gopkg.in/yaml.v3"

	"miniclash/coreapi"
	"miniclash/mitm"
)

const (
	groupName       = "节点选择"
	autoGroupName   = "自动选择"
	globalGroupName = "GLOBAL"
	appName         = "JCGo"
	appVersion      = "3.0"
	uiPortPref      = 18080
	mixPortPref     = 7890
	ctlPortPref     = 9090
)

// 延迟测试用的 URL（默认测连通性；测试环境可用 JCCLASH_DELAY_URL 覆盖）
// 用 cp.cloudflare.com 而不用 gstatic：gstatic 会命中入口机的 Google 落地规则，
// 落地一抖就把 IPv6 节点记成超时（2026-12-25 按 Luvio8888 双栈帖子坑 2 改）
var delayTestURL = "http://cp.cloudflare.com/generate_204"

func init() {
	if u := os.Getenv("JCCLASH_DELAY_URL"); u != "" {
		delayTestURL = u
	}
}

type SubEntry struct {
	Name string `json:"name"`
	URL  string `json:"url"`
	// v2.3.1：下拉菜单展示用（导入/更新时记录）
	NodeCount     int    `json:"node_count"`
	LastUpdatedAt int64  `json:"last_updated_at"`
	UserInfo      string `json:"userinfo"`
	// v2.4.1-cf-test：浏览器导入的订阅——服务器要过 Cloudflare 人机验证，
	// 纯 HTTP 拉不到；cookie 存在 WebView2 自己的 profile 里，App 不存、不读。
	BrowserImport bool `json:"browser_import,omitempty"`
	// NeedsReverify：上次纯 HTTP 拉取撞上 403，cookie 可能失效，需重新验证。
	NeedsReverify bool `json:"needs_reverify,omitempty"`
}

// CustomRule 自定义分流：程序（PROCESS-NAME）或网站（DOMAIN-SUFFIX）走直连/代理/拦截
type CustomRule struct {
	Kind   string `json:"kind"`   // app：按程序；site：按网站
	Value  string `json:"value"`  // 进程名（如 chrome.exe）或域名（如 example.com）
	Action string `json:"action"` // DIRECT：直连；PROXY：走代理；REJECT：拦截
}

type AppState struct {
	SubscriptionURL string `json:"subscription_url"`
	SelectedNode    string `json:"selected_node"`
	PrevProxyOn     bool   `json:"prev_proxy_on"`
	PrevProxyServer string `json:"prev_proxy_server"`
	PrevProxySaved  bool   `json:"prev_proxy_saved"`
	Mode            string `json:"mode"`
	// 2b 步骤 ③：核心选择（mihomo 默认核心 / jc-core 自研核，仅 VLESS+Reality；空=mihomo）
	CoreChoice      string       `json:"core_choice"`
	AutoUpdateHours int          `json:"auto_update_hours"`
	UpdateOnStart   bool         `json:"update_on_start"`
	LastUpdatedAt   int64        `json:"last_updated_at"`
	TunEnabled      bool         `json:"tun_enabled"`
	Subscriptions   []SubEntry   `json:"subscriptions"`
	Aggregated      bool         `json:"aggregated"`
	CustomRules     []CustomRule `json:"custom_rules"` // 旧版自定义分流（加载时迁移成 RuleItems，见 migrateLegacyRulesLocked）
	// v2.3.8：结构化规则（小火箭式）与规则集订阅
	RuleItems []RuleItem   `json:"rule_items"`
	RuleSets  []RuleSetSub `json:"rule_sets"`
	// v2.8.0：轻量配置管道（有序步骤，全局 + 单订阅两级；订阅刷新后保留）
	PipelineSteps []PipelineStep `json:"pipeline_steps"`
	// v2.8.0：逐节点出口探针缓存（节点 ID → 国家/运营商，只存掩码 IP；v2.9.0 起键是节点 ID）
	NodeExit map[string]NodeExitInfo `json:"node_exit"`
	// v2.9.0：节点池（各订阅节点汇池 + 名字→ID lock）与拼装分组
	NodePool       []NodePoolEntry `json:"node_pool"`
	ComposedGroups []ComposedGroup `json:"composed_groups"`
	// v2.9.0：Wi-Fi 场景（Windows 先行）：按 Wi-Fi 网络自动切换
	// 配置/模式；默认关闭（WifiScenesEnabled=false），只执行用户
	// 配过的规则。
	WifiScenes        []WifiScene `json:"wifi_scenes"`
	WifiScenesEnabled bool        `json:"wifi_scenes_enabled"`
	// v2.9.0：关闭窗口行为（见 closebehavior.go）：
	// "tray" 藏到托盘继续跑（默认=现状）、"quit" 关窗口即退出、
	// "ask" 每次问一次。
	CloseBehavior string `json:"close_behavior"`
	KillSwitch    bool   `json:"kill_switch"`
	// v2.1：流量提醒（配额默认 100GB、阈值默认 80%、默认开）
	TrafficQuotaGB  int  `json:"traffic_quota_gb"`
	TrafficAlertPct int  `json:"traffic_alert_pct"`
	TrafficAlertOff bool `json:"traffic_alert_off"`
	// v2.1：定时开关
	SchedEnabled bool   `json:"sched_enabled"`
	SchedOn      string `json:"sched_on"`
	SchedOff     string `json:"sched_off"`
	// v2.1：深色模式（auto/light/dark，空=auto，即跟随系统；
	// 跟随系统时读不到系统偏好回落浅色，见 ui.html applyTheme）
	Theme string `json:"theme"`
	// v2.3.7：界面语言（system/zh/en/ja/es，空=system；默认跟随系统语言，
	// 系统中文→中文、英文→英文、日文→日语、西班牙文→西班牙语、其他→中文；
	// 手动选了就按手动的来）
	Language string `json:"language"`
	// v2.1：收藏节点（节点名列表）
	Favorites []string `json:"favorites"`
	// v2.1：开机自启
	Autostart bool `json:"autostart"`
	// v2.1：核心版本（空=当前编译版本）
	CoreVersion         string `json:"core_version"`
	CoreUpdateLatest    string `json:"core_update_latest"`
	CoreUpdateCheckedAt int64  `json:"core_update_checked_at"`
	// v2.2：应用版本（最新 tag、上次检查时间）
	AppUpdateLatest    string `json:"app_update_latest"`
	AppUpdateCheckedAt int64  `json:"app_update_checked_at"`
	// v2.3.1：分流规则广告拦截开关（默认开；关了懒人规则不拦广告）
	AdsBlockOff bool `json:"ads_block_off"`
	// v2.3.1：开关音效（默认开；关了不播）
	SoundOff bool `json:"sound_off"`
	// v2.3.1：节点提醒总开关（默认开）。提醒功能不写进任何对外更新日志/发布说明。
	FriendAlertOff bool `json:"friend_alert_off"`
	// 2.6：匿名使用统计（opt-in，默认关闭；只上报 App 版本、核心、协议、
	// 随机匿名设备 ID、时间戳；不上报节点地址、订阅内容、浏览记录）
	UsageStatsEnabled    bool   `json:"usage_stats_enabled"`
	UsageStatsDeviceID   string `json:"usage_stats_device_id"`
	UsageStatsLastReport string `json:"usage_stats_last_report"` // 上次上报成功的 UTC 日期 yyyy-MM-dd
	// v2.3.1：见过的提醒事件 id（只记 id，不存事件内容）；首次同步标记
	FriendSeenIDs   []string `json:"friend_seen_ids"`
	FriendFirstSync bool     `json:"friend_first_sync"`
	// v2.3.1：测速方式（auto/http/tcp，空=auto）与测速地址（空=默认）
	DelayMethod string `json:"delay_method"`
	DelayURL    string `json:"delay_url"`
	// v2.3.1：断线自动切备（A1）——手动选的节点（自动切备不改它，恢复也不自动切回去）
	ManualNode   string `json:"manual_node"`
	FailoverFrom string `json:"failover_from"`
	// v2.8.0：故障转移事件（最多 50 条，超限丢最旧；可撤销）
	FailoverEvents []FailoverEvent `json:"failover_events"`
	// v2.3.1：订阅提醒（A2）——到期提醒按“订阅+到期日”记，流量提醒按订阅记
	SubWarnedExpire  map[string]int64 `json:"sub_warned_expire"`
	SubWarnedTraffic map[string]bool  `json:"sub_warned_traffic"`
	// v2.3.1：订阅拉取失败提醒（B5）——订阅链接 → 最后一次提醒的日期
	SubFailNotified map[string]string `json:"sub_fail_notified"`
	// v2.3.1：分应用走不同节点（B2）
	AppRoutes []AppRoute `json:"app_routes"`
	// v2.3.1：游戏加速模式（B4）与开启时记下的原来节点/模式
	GameMode      bool   `json:"game_mode"`
	GameSavedNode string `json:"game_saved_node"`
	GameSavedMode string `json:"game_saved_mode"`
	// v2.3.4：策略组（F1）
	ProxyGroups []ProxyGroup `json:"proxy_groups"`
	// v2.3.4：定时自动测速 + 自动切最快节点（F2）
	AutoSpeedEnabled bool `json:"auto_speed_enabled"`
	AutoSpeedMinutes int  `json:"auto_speed_minutes"` // 0=关闭；否则每 N 分钟测一次
	AutoSpeedSwitch  bool `json:"auto_speed_switch"`  // 测完自动切最快节点
	// v2.3.4：规则订阅自动更新（F4，geosite/geoip）
	GeoAutoUpdate bool  `json:"geo_auto_update"`
	GeoUpdatedAt  int64 `json:"geo_updated_at"`
	// v2.3.7：完整版地理库上次后台下好的时间（0=没下过，还在用包里
	// 内置的精简版；下好后写 geodata-variant.json 标记，见 v237.go）
	GeoFullAt int64 `json:"geo_full_at"`
	// v2.3.7 第 9 项 MITM（见 v237mitm.go）：总开关默认关；CA 是否已装
	// 进系统信任列表由用户自己确认（程序绝不静默装根证书）。
	MitmEnabled     bool `json:"mitm_enabled"`
	MitmCAInstalled bool `json:"mitm_ca_installed"`
	// v2.3.7 第 8 项 Tailscale（见 v237mesh.go）：主机名等偏好可持久化，
	// auth key 绝不进这里，只放内存。
	MeshHostname          string `json:"mesh_hostname"`
	MeshEphemeral         bool   `json:"mesh_ephemeral"`
	MeshExitNode          string `json:"mesh_exit_node"`
	MeshAcceptRoutes      bool   `json:"mesh_accept_routes"`
	MeshAdvertiseExitNode bool   `json:"mesh_advertise_exit_node"`
	// v2.3.4：配置云同步 WebDAV（F5；密码用密码派生密钥加密整包，见 cloudsync）
	WebDAVURL     string `json:"webdav_url"`
	WebDAVUser    string `json:"webdav_user"`
	WebDAVPassEnc string `json:"webdav_pass_enc"` // 本机 backup.key 加密后的密码（只存本机）
	CloudSyncOn   bool   `json:"cloud_sync_on"`
	// v2.3.4：按时间段自动换节点（F6）
	TimeNodeRules []TimeNodeRule `json:"time_node_rules"`
	// v2.3.4：自定义 DNS（F12）
	DNSEnabled bool     `json:"dns_enabled"`
	DNSMode    string   `json:"dns_mode"` // plain/doh/dot，空=plain
	DNSServers []string `json:"dns_servers"`
	// v2.3.4：延迟超标提醒（F13）
	LatencyAlertEnabled bool `json:"latency_alert_enabled"`
	LatencyAlertMs      int  `json:"latency_alert_ms"`
	// v2.3.4：换肤（B1，空=清新蓝）、图标变体（B2，空=默认蓝）、字号（B8，空=中）、
	// 开关动画（B6，空=光晕）、液态玻璃（L1，默认关=轻量）
	Skin        string `json:"skin"`
	IconVariant string `json:"icon_variant"`
	FontSize    string `json:"font_size"`
	SwitchAnim  string `json:"switch_anim"`
	LiquidGlass bool   `json:"liquid_glass"`
	// v2.3.4：深色模式跟日出日落（B7）；经纬度默认武汉，可改
	DarkAutoSun bool    `json:"dark_auto_sun"`
	Latitude    float64 `json:"latitude"`
	Longitude   float64 `json:"longitude"`
	// v2.3.4：首次启动引导（O10）做没做完
	Onboarded bool `json:"onboarded"`
	// v2.3.5 追加 32 项：
	MCPEnabled bool `json:"mcp_enabled"` // A① MCP 默认关闭、只限本机
	// v2.8.0：MCP 静态 token 鉴权（默认关闭；开了要 Bearer 头或 ?token= 对上）
	MCPTokenEnabled      bool                `json:"mcp_token_enabled"`
	MCPToken             string              `json:"mcp_token"`
	SiteNodeRules        []SiteNodeRule      `json:"site_node_rules"`        // A② 按网站选节点
	SpeedSwitch          bool                `json:"speed_switch"`           // A② 按真实传输速度切
	NodeNotes            map[string]string   `json:"node_notes"`             // B⑫ 节点备注
	FailoverOrder        []string            `json:"failover_order"`         // B⑫ 故障转移拖拽优先级
	TrafficSwitchEnabled bool                `json:"traffic_switch_enabled"` // A⑦ 按流量阈值自动切节点
	TrafficSwitchMB      int                 `json:"traffic_switch_mb"`
	NodeDNS              map[string][]string `json:"node_dns"`           // A⑧ 每节点专属 DNS
	NodeDNSOnSwitch      bool                `json:"node_dns_on_switch"` // A⑧ 切节点时应用专属 DNS（会重启核心）
	ScenePreset          string              `json:"scene_preset"`       // B④ 场景预设
	Chains               []ProxyChain        `json:"chains"`             // B⑤ 链式代理
	WebRTCBlock          bool                `json:"webrtc_block"`       // B⑥ WebRTC 防泄漏
	TZAlign              bool                `json:"tz_align"`           // B⑥ 时区/语言对齐出口
	NetWatchEnabled      bool                `json:"netwatch_enabled"`   // B⑩ 网络变化检测
	SSIDAuto             map[string]bool     `json:"ssid_auto"`          // B⑩ SSID → 开/关
	GameWatchEnabled     bool                `json:"game_watch_enabled"` // B⑭ 游戏启动提示
	GameList             []string            `json:"game_list"`
	BentoLayout          []BentoCard         `json:"bento_layout"`     // C⑦ Bento 布局
	GeoSource            string              `json:"geo_source"`       // D① meta/loyalsoldier
	GeoLite              bool                `json:"geo_lite"`         // D① lite 版
	LANSyncEnabled       bool                `json:"lan_sync_enabled"` // D② 局域网同步
	LANSyncCode          string              `json:"lan_sync_code"`
	ProxyMode            string              `json:"proxy_mode"` // C④ sysproxy/tun
}

type App struct {
	mu             sync.Mutex
	refreshMu      sync.Mutex
	dataDir        string
	secret         string
	mixPort        int
	ctlPort        int
	uiPort         int
	coreCmd        *exec.Cmd
	coreLog        *os.File
	running        bool
	lastErr        string
	state          AppState
	proxies        []string
	proxyMaps      []interface{}
	proxySet       bool
	trafficUp      int64
	trafficDn      int64
	geoFallback    bool   // true 表示分流数据库不可用，规则已退回只有 MATCH 的保底配置
	geoMsg         string // 退回保底规则时给界面看的原因
	killDead       bool   // 断网保护生效中（核心意外退出后把系统代理指到了死端口）
	watchFails     int    // 看门狗连续发现核心无响应的次数
	watchGiveUp    bool   // 看门狗已放弃自动重启（连续 3 次重启失败）
	egressCache    *egressResult
	egressAt       time.Time
	trafficDays    map[string]trafficDay // 按天记的代理转发流量（本地文件，最多 90 天）
	appTrafficDays map[string]trafficDay // 按天记的软件自身流量
	trafficBaseUp  int64                 // 核心流量计数器上次的值（用来算增量）
	trafficBaseDn  int64
	trafficSaveAt  time.Time
	trafficMu      sync.Mutex  // 流量数据专用锁
	connList       []connEntry // 本机当前连接（只存内存）
	connAt         time.Time
	netLog         []netLogEntry // 程序自己发起的联网记录（只存内存，最多 100 条）
	netBlocked     int           // 被白名单拦下的次数
	speedUp        int64
	speedDn        int64
	trafficAt      time.Time
	updMu          sync.Mutex        // 应用更新下载进度专用锁
	updProgress    appUpdateProgress // 应用更新下载进度（下载中界面轮询用）
	// v2.3.1：节点稳定性（B1）与按节点流量（A3）
	stability       map[string]map[string]stabilityDay
	stabilityMu     sync.Mutex
	nodeTraffic     map[string]trafficDay
	nodeTrafficDate string
	nodeConnSeen    map[string]nodeConnSeen
	nodeTrafficMu   sync.Mutex
	// v2.3.1：断线自动切备（A1）
	failCount      int
	lastFailoverAt time.Time
	// v2.9.0：Wi-Fi 场景手动冷却——用户手动切模式/节点/开关后
	// 10 分钟内场景不自动动作（镜像安卓 SsidAuto 的冷却）。
	manualActionAt time.Time
	lastWifiSSID   string // 上次轮询到的 SSID（变化才匹配规则）
	// v2.3.1：聚合更新里失败的订阅（B5 提醒用）
	lastAggFailures []subFailErr
	// v2.3.4：测速结果缓存（O8，刚测过的不重复测）
	delayCache   map[string]delayCacheEntry
	delayCacheMu sync.Mutex
	// v2.3.4：定时自动测速（F2）/延迟提醒（F13）/按时间换节点（F6）的上次执行时间
	lastAutoSpeedAt   time.Time
	lastLatencyAlert  time.Time
	lastLatencyAlertN string
	lastTimeNodeCheck time.Time
	lastTimeNodeKey   string
	// v2.3.4：每周体检/月报上次生成
	lastWeeklyGen  time.Time
	lastMonthlyGen string // "2006-01"（已生成过哪个月）
	// v2.3.4：规则订阅上次更新
	lastGeoUpdate time.Time
	// v2.3.4：测速并发自适应（B10）
	delayWorkers   int
	delayWorkersMu sync.Mutex
	// v2.3.4：分应用流量排行（F10）——按连接目标域名累计（当天）；进程级
	// 归属 Windows 上拿不到（见 v234.go 说明），用域名排行做近似版
	domainTraffic     map[string]trafficDay
	domainTrafficDate string
	domainConnSeen    map[string]domainConnSeen
	domainTrafficMu   sync.Mutex
	// v2.3.4：每周体检 / 月报缓存
	weeklyReport  *weeklyReportData
	monthlyReport *monthlyReportData
	reportMu      sync.Mutex
	// v2.3.4：启动耗时（O2 性能指标，界面性能卡片用）
	startedAt   time.Time
	readyAt     time.Time
	startupMs   int64
	crashedLast bool // 上次是否异常退出（O5 保活）
	// v2.3.5 追加：
	lastBandwidth  *bandwidthResult
	lastIperf3     *iperf3Result // v2.3.5：上次 iperf3 测速结果
	lastLeak       *leakCheckResult
	delayHistory   map[string][]delayHistoryEntry
	delayHistoryMu sync.Mutex
	lastSubDiff    *subDiff
	lastNetChange  time.Time
	lastNetFP      string
	gameSeen       map[string]bool
	gamePrompt     string
	lanSyncRunning bool
	// v2.3.7 追加：
	configWarnings     []string    // 订阅 YAML 里被核心忽略的顶层键说明（诊断用）
	delayQueue         *delayQueue // 测速任务队列
	memWatchLevel      string      // 内存看门狗当前级别 ok/warn/action
	memWatchUI         int64
	memWatchCore       int64
	memWatchNotifiedAt time.Time
	geoFullMu          sync.Mutex // 完整版地理库后台下载的防重入锁
	geoFullRunning     bool
	// v2.3.7 第 9 项 MITM（见 v237mitm.go）：
	mitmMgr            *mitm.Manager
	mitmProxy          *mitm.Proxy
	mitmCA             *mitm.CA
	mitmErr            string
	mitmProxySet       bool              // 系统代理当前指在 MITM 代理上
	mitmModuleContents map[string]string // 模块名 → 原文（Module 不存原文，持久化用）
	// v3.0：局域网 CA 证书分享服务（只供扫码装 CA 用；只 serve 公开的
	// ca-cert.pem 一个文件，不 serve 私钥、不 serve 其他任何路径）。
	mitmCaShareSrv  *http.Server
	mitmCaShareAddr string
	mitmCaShareMu   sync.Mutex
	// v2.3.7 第 8 项 Tailscale helper（见 v237mesh.go）：
	meshProc    *exec.Cmd
	meshMu      sync.Mutex // 保护 meshProc / meshAuthKey / meshLastErr
	meshAuthKey string     // 只放内存，绝不写 app.json
	meshLastErr string
	// 2b 步骤 ②：mihomo 适配器（见 mihomo_core.go），懒创建；
	// coreOnce 保证 &App{...} 直接构造的实例也能用。
	coreOnce sync.Once
	coreInst *MihomoCore
	// 2b 步骤 ⑤：自研核组合适配器（见 jc_core_combo.go），懒创建；
	// jcSocksPort 是组合在跑时引擎 SOCKS5 入口的端口（0 表示没在跑），
	// writeCoreConfig 凭它在重写配置时做 socks5 替换；
	// runningCore 是 powerOn 时实际起来的核心，powerOff 停的就是它。
	jcOnce      sync.Once
	jcInst      *JcCoreCombo
	jcSocksPort int
	runningCore appCore
	// v2.7.5 配置守卫（见 configguard.go）：测试接缝，生产为 nil 时走
	// 真实实现（validateCoreConfig / ctlOK 轮询 / 停启核心）。
	guardValidateFn func() error
	guardHealthFn   func() bool
	guardRestartFn  func() error
	// v2.7.5 系统代理崩溃恢复（见 proxyrecovery.go）：启动时检查到上次
	// 非正常退出且系统代理还指着 JCGo 时置真，界面据此提示用户。
	proxyRecovered    bool
	proxyRecoveredMsg string
}

var app *App
var logger *log.Logger

func main() {
	// v2.3.6：--version 只打印版本号就退出（更新器用它校验下载的安装包；
	// 必须在看门狗/快捷动作之前处理，免得校验时误启动主程序）。
	for _, arg := range os.Args[1:] {
		if arg == "--version" {
			fmt.Println("v" + appVersion)
			return
		}
	}
	// v2.9.0：本地 CLI（jcgo cli status/nodes/connections/doctor），
	// 只读本机正在跑的实例，不启动 GUI。
	if len(os.Args) > 1 && os.Args[1] == "cli" {
		os.Exit(runCLI(os.Args[2:]))
	}
	// v2.3.4（O5 保活）：看门狗模式（--watchdog <父pid>）直接进看门狗流程，
	// 不跑主程序
	if runWatchdogMode(os.Args) {
		return
	}
	// v2.3.5（快捷动作）：跳转列表 / 开始菜单快捷方式点进来时带 --toggle /
	// --fastest。主程序已在跑就把动作转发给已在跑的实例，自己直接退出；
	// 没在跑就继续正常启动，界面就绪后自己执行一次（见 main 尾部）。
	quickAction := parseQuickAction(os.Args[1:])
	if quickAction != "" && forwardQuickAction(quickAction) {
		return
	}
	// v2.3.4（O1 省内存）：给界面进程堆设软上限 + 更积极的 GC；
	// 核心进程另有 GOMEMLIMIT=64MiB（powerOn 里设，v2.3.5 从 96MiB 下调）。上限只触发更频繁的
	// GC，不会 OOM；实测界面进程常驻可压到 100MB 以内（见 README 性能表）。
	debug.SetMemoryLimit(64 << 20)
	debug.SetGCPercent(50)
	// 先建数据目录，否则日志文件打不开（新用户第一次运行时目录还不存在）
	_ = os.MkdirAll(dataDir(), 0755)
	_ = os.MkdirAll(filepath.Join(dataDir(), "core"), 0755)
	// v2.3.4（O9 日志轮转）：启动时先把超大的旧日志轮转掉，免得 app.log 无限涨
	rotateLogFile(filepath.Join(dataDir(), "app.log"), 5<<20, 3)
	rotateLogFile(filepath.Join(dataDir(), "core", "core.log"), 5<<20, 3)
	logFile, _ := os.OpenFile(filepath.Join(dataDir(), "app.log"), os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0600)
	mw := io.MultiWriter(os.Stdout)
	if logFile != nil {
		mw = io.MultiWriter(os.Stdout, logFile)
		defer logFile.Close()
	}
	logger = log.New(mw, "", log.LstdFlags)
	logger.Printf("%s v%s 启动", appName, appVersion)

	// 提权重启进来的：先等旧进程退出再绑端口（否则会抢占 18080/7890/9090，
	// 旧浏览器页面的轮询就断了）；不另开浏览器标签，旧页面轮询恢复后自动接上
	elevatedTun, parentPID := parseElevateArgs()
	if parentPID > 0 {
		logger.Printf("等待旧进程 %d 退出…", parentPID)
		waitForParentExit(parentPID, 20*time.Second)
	}
	if elevatedTun {
		logger.Println("提权重启方式启动（--elevated-tun），不另开浏览器")
	}

	app = &App{dataDir: dataDir(), secret: randomSecret(), startedAt: time.Now(), delayCache: map[string]delayCacheEntry{}, delayWorkers: 8}
	app.delayQueue = newDelayQueue(app)
	app.delayQueue.start()
	go app.memWatchdogLoop()          // v2.3.7：内存看门狗（只 GC + 清缓存 + 通知，绝不断流）
	go app.geoFullDownloadOnStartup() // v2.3.7：首次启动后台下完整版地理库
	if err := os.MkdirAll(app.dataDir, 0755); err != nil {
		logger.Fatalf("创建数据目录失败: %v", err)
	}
	if err := os.MkdirAll(app.coreWorkDir(), 0755); err != nil {
		logger.Fatalf("创建核心工作目录失败: %v", err)
	}
	// v2.3.4（O5 保活）：上次是否异常退出——running.flag 在干净退出时删掉，
	// 还在就说明上次是被杀掉/崩溃的；界面状态里会提示一声。
	if _, err := os.Stat(filepath.Join(app.dataDir, "running.flag")); err == nil {
		app.crashedLast = true
		logger.Println("检测到上次异常退出（running.flag 还在），已记录")
	}
	_ = os.WriteFile(filepath.Join(app.dataDir, "running.flag"), []byte(strconv.Itoa(os.Getpid())), 0600)
	// v2.3.4（SIGTERM 修残留核心）：收到 SIGTERM/SIGINT 先停核心、恢复系统
	// 代理、删崩溃标记再退出；以前是直接被杀，核心进程残留占着 7890/9090，
	// 下次启动端口漂到 7891。Windows 上 taskkill 发的信号 Go 也能收到一部分，
	// 托盘退出与 /api/quit 本来就走 powerOff，不受影响。
	sigCh := make(chan os.Signal, 2)
	signal.Notify(sigCh, syscall.SIGTERM, syscall.SIGINT)
	go func() {
		<-sigCh
		logger.Println("收到退出信号，正在停止核心并恢复系统代理…")
		app.powerOff()
		_ = os.Remove(filepath.Join(app.dataDir, "running.flag"))
		os.Exit(0)
	}()
	// v2.3.4（SIGTERM 修残留核心 · 启动侧）：上次残留的核心（core.pid 里记的）
	// 还在跑就先杀掉，否则 freePort 会以为 7890 被占、漂到 7891。
	app.cleanupStaleCore()
	// v2.3.4（O5 保活）：Windows 下起一个看门狗子进程（--watchdog），父进程
	// 异常退出时由它重拉起来；干净退出时 running.flag 已删，看门狗直接退出。
	// 测试环境设 JCCLASH_NO_WATCHDOG=1 可关掉。
	maybeStartWatchdog()
	app.loadState()
	// v2.9.0：旧探针缓存（键是节点名）按节点池改键成节点 ID（只迁一次，
	// 之后每次订阅刷新时 refreshNodePool 里增量改键）。
	app.mu.Lock()
	app.rekeyNodeExitLocked(app.nodePoolLocked().allNameToID())
	app.mu.Unlock()
	// v2.7.5 系统代理崩溃恢复：上次非正常退出且系统代理还指着 JCGo 时，
	// 先恢复成退出前的设置再继续启动（startupRestore 可能重新开代理）。
	app.checkProxyRecoveryOnStartup(readSystemProxy, restoreSystemProxy)
	app.readAppUpdateResult()
	app.loadTraffic()
	app.loadStability()
	app.loadNodeTraffic()
	app.loadWeeklyReport()
	app.loadDelayHistory()
	if app.state.Mode == "" {
		app.state.Mode = "rule"
	}
	app.mixPort = freePort(mixPortPref)
	app.ctlPort = freePort(ctlPortPref)
	app.uiPort = freePort(uiPortPref)
	// v2.9.0：把界面端口写文件，CLI（jcgo cli …）靠它找正在跑的实例。
	writeUIPortFile(app.uiPort)

	if err := extractCore(); err != nil {
		app.lastErr = "解压核心失败: " + err.Error()
		logger.Println(app.lastErr)
	}
	if err := extractWintun(); err != nil {
		logger.Printf("解压 wintun 驱动失败（TUN 模式将不可用）: %v", err)
	}

	// 开机恢复上次的订阅并启动（按设置决定是否先自动更新一次）
	app.startupRestore()

	go app.core().trafficLoop() // 2b 步骤 ②：流量推送循环搬进 MihomoCore
	go app.trafficSaveLoop()
	go app.schedLoop()
	syncAutostartState()
	go app.autoUpdateLoop()
	go app.watchdogLoop()
	go app.wifiSceneLoop()   // v2.9.0：Wi-Fi 场景轮询（默认关，没配规则不动作）
	go app.core().connLoop() // 2b 步骤 ②：连接推送循环搬进 MihomoCore
	go app.friendPollLoop()
	go app.failoverLoop()
	go app.subAlertLoop()
	go app.checkAppUpdateOnStartup() // 启动时检查一次应用新版（只提醒，不自动下载）
	// v2.3.4 新循环：定时自动测速、按时间换节点、延迟提醒、规则订阅更新、
	// 每周体检/月报生成、日志轮转
	go app.autoSpeedLoop()
	go app.timeNodeLoop()
	go app.latencyAlertLoop()
	go app.geoUpdateLoop()
	go app.reportLoop()
	go app.logRotateLoop()
	app.startV235Loops()

	mux := http.NewServeMux()
	mux.HandleFunc("/", serveUI)
	mux.HandleFunc("/api/status", apiStatus)
	mux.HandleFunc("/api/subscription", apiSubscription)
	mux.HandleFunc("/api/refresh", apiRefresh)
	mux.HandleFunc("/api/proxies", apiProxies)
	mux.HandleFunc("/api/select", apiSelect)
	mux.HandleFunc("/api/select-fastest", apiSelectFastest) // v2.3.5：快捷动作“切换到最快节点”
	mux.HandleFunc("/api/power", apiPower)
	mux.HandleFunc("/api/mode", apiMode)
	mux.HandleFunc("/api/delay", apiDelay)
	mux.HandleFunc("/api/settings", apiSettings)
	mux.HandleFunc("/api/tun", apiTun)
	mux.HandleFunc("/api/quit", apiQuit)
	mux.HandleFunc("/api/health", apiHealth)
	mux.HandleFunc("/api/egress", apiEgress)
	mux.HandleFunc("/api/diag", apiDiag)
	mux.HandleFunc("/api/killswitch", apiKillSwitch)
	mux.HandleFunc("/api/usage-stats", apiUsageStats)
	mux.HandleFunc("/api/custom-rules", apiCustomRules)
	mux.HandleFunc("/api/rules", apiRules)        // v2.3.8：结构化规则
	mux.HandleFunc("/api/rule-sets", apiRuleSets) // v2.3.8：规则集订阅
	mux.HandleFunc("/api/subscriptions", apiSubscriptions)
	mux.HandleFunc("/api/netlog", apiNetLog)
	mux.HandleFunc("/api/connections", apiConnections)
	mux.HandleFunc("/api/connections/", apiCloseConnection) // 2.7.1：断开单条连接
	mux.HandleFunc("/api/nettest/ip", apiNetTestIP)         // v2.7.5：网络测试页
	mux.HandleFunc("/api/nettest/probe", apiNetTestProbe)   // v2.7.5：站点探针
	mux.HandleFunc("/api/nettest/route", apiNetTestRoute)   // v2.7.5：Route Probe
	mux.HandleFunc("/api/nettest/pin", apiNetTestPin)       // v2.7.5：钉规则
	mux.HandleFunc("/api/favorites", apiFavorites)
	mux.HandleFunc("/api/autostart", apiAutostart)
	mux.HandleFunc("/api/core-update", apiCoreUpdate)
	mux.HandleFunc("/api/app-update", apiAppUpdate)
	mux.HandleFunc("/api/app-update/progress", apiAppUpdateProgress)
	mux.HandleFunc("/api/qr-import", apiQRImport)
	mux.HandleFunc("/api/cf-import/start", apiCFImportStart)
	mux.HandleFunc("/api/cf-import/text", apiCFImportText)
	mux.HandleFunc("/api/cf-import/cancel", apiCFImportCancel)
	mux.HandleFunc("/api/cf-import/status", apiCFImportStatus)
	mux.HandleFunc("/api/stability", apiStability)
	mux.HandleFunc("/api/node-traffic", apiNodeTraffic)
	mux.HandleFunc("/api/traffic/days", apiTrafficDays)
	mux.HandleFunc("/api/app-routes", apiAppRoutes)
	mux.HandleFunc("/api/backup/export", apiBackupExport)
	mux.HandleFunc("/api/backup/import", apiBackupImport)
	mux.HandleFunc("/api/game-mode", apiGameMode)
	// v2.3.4 新增接口
	mux.HandleFunc("/api/proxy-groups", apiProxyGroups)
	mux.HandleFunc("/api/node-pool", apiNodePool)     // v2.9.0：节点池 + 拼装分组
	mux.HandleFunc("/api/wifi-scenes", apiWifiScenes) // v2.9.0：Wi-Fi 场景
	mux.HandleFunc("/api/latency-trend", apiLatencyTrend)
	mux.HandleFunc("/api/geodata", apiGeodata)
	mux.HandleFunc("/api/cloudsync", apiCloudSync)
	mux.HandleFunc("/api/time-nodes", apiTimeNodes)
	mux.HandleFunc("/api/diagpack", apiDiagPack)
	mux.HandleFunc("/api/weekly-report", apiWeeklyReport)
	mux.HandleFunc("/api/monthly-report", apiMonthlyReport)
	mux.HandleFunc("/api/shortcut", apiShortcut)
	mux.HandleFunc("/api/domain-traffic", apiDomainTraffic)
	mux.HandleFunc("/api/qr-node", apiQRNode)
	mux.HandleFunc("/api/perf", apiPerf)
	mux.HandleFunc("/api/icon-variant", apiIconVariant)
	// v2.3.7：RPC 层 / 转换 / 测速队列 / 内存看门狗 / 语言 / 配置检查
	mux.HandleFunc("/api/rpc", apiRPC)
	mux.HandleFunc("/api/rpc/methods", apiRPCMethods)
	mux.HandleFunc("/api/convert", apiConvert)
	mux.HandleFunc("/api/delay-queue", apiDelayQueue)
	mux.HandleFunc("/api/mem-watchdog", apiMemWatchdog)
	mux.HandleFunc("/api/language", apiLanguage)
	mux.HandleFunc("/api/i18n", apiI18n)
	mux.HandleFunc("/api/config-check", apiConfigCheck)
	mux.HandleFunc("/api/mitm", apiMitm)            // v2.3.7 第 9 项：MITM 设置
	mux.HandleFunc("/api/mitm/flows", apiMitmFlows) // v3.0：Flows 查看
	mux.HandleFunc("/api/mitm/ca-qr", apiMitmCaQR)  // v3.0：扫码装 CA
	mux.HandleFunc("/api/mesh", apiMesh)            // v2.3.7 第 8 项：Tailscale 组网
	registerV235Routes(mux)

	addr := fmt.Sprintf("127.0.0.1:%d", app.uiPort)
	logger.Printf("界面地址 http://%s", addr)
	// Wails 版不打开浏览器（界面在原生窗口里）；非 Wails 版保持老行为
	if !elevatedTun && !wailsMode {
		go openBrowser("http://" + addr)
	}
	// 界面服务放后台跑（快捷动作转发、跳转列表、看门狗还靠它；Wails 窗口
	// 的界面不走这里，走 AssetServer + 同一个 mux）。
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		logger.Fatalf("界面服务启动失败: %v", err)
	}
	app.readyAt = time.Now()
	app.startupMs = app.readyAt.Sub(app.startedAt).Milliseconds()
	logger.Printf("界面就绪，启动耗时 %d ms", app.startupMs)
	go http.Serve(ln, mux)
	// v2.3.5（快捷动作）：带 --toggle / --fastest 启动、且主程序之前没在跑时，
	// 界面就绪后自己执行一次该动作（goroutine 跑，别堵托盘；fastest 要测一轮延迟）。
	if quickAction != "" {
		go app.runQuickAction(quickAction)
	}
	// 2.6：匿名使用统计每天一次（开关默认关闭；后台跑，不阻塞启动）。
	go app.maybeReportUsageStats("", 0, nil)
	// Wails 版：原生窗口 + 托盘都在 runDesktop 里（Windows 上 Wails 占主线程，
	// 托盘放 goroutine；非 Windows 保持老行为：没有托盘，直接等着）。
	runDesktop(mux)
}

func dataDir() string {
	if runtime.GOOS == "windows" {
		if d, err := os.UserConfigDir(); err == nil {
			return filepath.Join(d, "JCClash")
		}
		return filepath.Join(os.Getenv("APPDATA"), "JCClash")
	}
	home, _ := os.UserHomeDir()
	return filepath.Join(home, ".config", "jcclash")
}

// legacyDataDir 是 v1（MiniClash）的数据目录，用于迁移旧设置
func legacyDataDir() string {
	if runtime.GOOS == "windows" {
		if d, err := os.UserConfigDir(); err == nil {
			return filepath.Join(d, "MiniClash")
		}
		return filepath.Join(os.Getenv("APPDATA"), "MiniClash")
	}
	home, _ := os.UserHomeDir()
	return filepath.Join(home, ".config", "miniclash")
}

func (a *App) coreWorkDir() string { return filepath.Join(a.dataDir, "core") }
func (a *App) corePath() string    { return filepath.Join(a.coreWorkDir(), coreFileName) }
func (a *App) statePath() string   { return filepath.Join(a.dataDir, "app.json") }

func (a *App) loadState() {
	// v2.7.2：全新安装默认每天自动更新订阅（AutoUpdateHours=24，与安卓一致）；
	// 已存过设置的用户不受影响（文件里有值就按文件里的来，哪怕是 0=关闭）。
	freshInstall := true
	b, err := os.ReadFile(a.statePath())
	if err == nil {
		_ = json.Unmarshal(b, &a.state)
		freshInstall = false
	} else {
		// v1 迁移：新目录没有设置时，试试旧目录
		legacy := filepath.Join(legacyDataDir(), "app.json")
		if b, err := os.ReadFile(legacy); err == nil {
			if json.Unmarshal(b, &a.state) == nil {
				logger.Printf("已从旧版 MiniClash 迁移设置（订阅、选中节点）")
				a.saveState()
				freshInstall = false
			}
		}
	}
	if freshInstall {
		a.state.AutoUpdateHours = 24
		a.saveState()
	}
	// v2.3.1 迁移：老版本没有 ManualNode，手动选的节点就是当时选中的节点
	if a.state.ManualNode == "" {
		a.state.ManualNode = a.state.SelectedNode
	}
	// v2.3.8 迁移：旧 CustomRules（app/site）→ 结构化 RuleItems，老数据不丢
	a.mu.Lock()
	migrated := a.migrateLegacyRulesLocked()
	a.mu.Unlock()
	if migrated {
		a.saveState()
	}
}

func (a *App) saveState() {
	b, _ := json.MarshalIndent(a.state, "", "  ")
	_ = os.WriteFile(a.statePath(), b, 0600)
}

func randomSecret() string {
	b := make([]byte, 8)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func freePort(preferred int) int {
	for p := preferred; p < preferred+100; p++ {
		ln, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", p))
		if err == nil {
			ln.Close()
			return p
		}
	}
	return preferred
}

func extractCore() error {
	target := app.corePath()
	if fi, err := os.Stat(target); err == nil && fi.Size() == coreDecompressedSize {
		return nil // 已解压过且大小一致
	}
	if _, err := os.Stat(target); os.IsNotExist(err) {
		// 核心文件没了就重解原版，同时清掉更新存档（原版回来了，存档的哈希已过期）
		_ = os.Remove(app.coreVersionPath())
		if err := writeXzToFile(coreBinaryXz, target, 0755, coreDecompressedSize, coreExpectedSHA256()); err != nil {
			return err
		}
		logger.Printf("核心已解压到 %s (%d MB)", target, coreDecompressedSize/1024/1024)
		return nil
	}
	// 文件在但大小不对：已更新过核心（有版本存档）时不覆盖，让 verifyCore 按存档哈希验真
	if _, err := os.Stat(app.coreVersionPath()); err == nil {
		return nil
	}
	if err := writeXzToFile(coreBinaryXz, target, 0755, coreDecompressedSize, coreExpectedSHA256()); err != nil {
		return err
	}
	logger.Printf("核心已解压到 %s (%d MB)", target, coreDecompressedSize/1024/1024)
	return nil
}

// removeGeoData 删掉核心工作目录里已写盘的分流数据库（全局/直连模式下用，
// 让核心重启后不再加载地理库、少占内存；切回懒人规则时 ensureGeoData 会重写）。
// 文件正被核心占着、删不掉时跳过，不报错。
func (a *App) removeGeoData() {
	for _, name := range []string{"geosite.dat", "geoip.metadb"} {
		_ = os.Remove(filepath.Join(a.coreWorkDir(), name))
	}
}

// ensureGeoData 把内嵌的精简版分流数据库写到核心工作目录（缺失或大小不对才写）。
// 返回 false 表示数据库不可用，规则模式要退回保底配置。
// 环境变量 JCCLASH_DISABLE_GEO 非空时强制返回 false（测试保底路径用）。
// v2.3.7：完整版已在位（后台下载过，geodata-variant.json 标记为 full）
// 时不许精简版覆盖回去；完整版文件丢了/坏了就清标记、回落精简版，
// 并后台重下完整版（这次启动先用精简版顶着，核心能起来）。
func (a *App) ensureGeoData() bool {
	if os.Getenv("JCCLASH_DISABLE_GEO") != "" {
		return false
	}
	if geodataVariant(a.coreWorkDir()) == "full" {
		ok := true
		for _, name := range []string{"geosite.dat", "geoip.metadb"} {
			if fi, err := os.Stat(filepath.Join(a.coreWorkDir(), name)); err != nil || fi.Size() < 1<<20 {
				ok = false // 完整版两个文件都应 >1MB（4.3MB/8.5MB）；精简版才 0.2MB/0.4MB
			}
		}
		if ok {
			return true
		}
		// 完整版丢了/坏了：清标记回落精简版，后台重下（不拦启动）
		_ = os.Remove(filepath.Join(a.coreWorkDir(), "geodata-variant.json"))
		logger.Println("完整版地理库文件缺失或损坏，已回落精简版，后台重新下载完整版")
		go a.geoFullDownloadOnce()
	}
	for _, f := range []struct {
		name string
		xz   []byte
		size int64
	}{
		{"geosite.dat", geositeDataXz, geositeDecompressedSize},
		{"geoip.metadb", geoipDataXz, geoipDecompressedSize},
	} {
		target := filepath.Join(a.coreWorkDir(), f.name)
		if fi, err := os.Stat(target); err == nil && fi.Size() == f.size {
			continue
		}
		if err := writeXzToFile(f.xz, target, 0644, f.size, ""); err != nil {
			logger.Printf("写分流数据库失败 %s: %v", f.name, err)
			return false
		}
	}
	return true
}

// validateCoreConfig 用 mihomo -t 校验刚写好的 config.yaml（确认规则与数据库都有效）。
// 数据库缺失时 mihomo 会尝试联网下载并在约 10 秒后失败，所以只在数据库在位时调用。
func (a *App) validateCoreConfig() error {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, a.corePath(), "-t", "-d", a.coreWorkDir(), "-f", filepath.Join(a.coreWorkDir(), "config.yaml"))
	out, err := cmd.CombinedOutput()
	if err != nil {
		// 把 -t 的最后几行 stderr 带回来，不然只剩 "exit status 1" 没法定位
		//（v2.3.5 e2e 里 5 次校验失败都只剩这一句，查不出原因）。
		lines := strings.Split(strings.TrimSpace(string(out)), "\n")
		if len(lines) > 5 {
			lines = lines[len(lines)-5:]
		}
		return fmt.Errorf("%v: %s", err, strings.Join(lines, " | "))
	}
	return nil
}

func openBrowser(u string) {
	time.Sleep(800 * time.Millisecond)
	var cmd *exec.Cmd
	switch runtime.GOOS {
	case "windows":
		cmd = exec.Command("rundll32", "url.dll,FileProtocolHandler", u)
	case "darwin":
		cmd = exec.Command("open", u)
	default:
		cmd = exec.Command("xdg-open", u)
	}
	_ = cmd.Start()
}

// startupRestore 开机恢复：按设置决定是否先自动更新订阅，再启动核心
func (a *App) startupRestore() {
	if a.state.SubscriptionURL == "" {
		return
	}
	if a.state.UpdateOnStart {
		logger.Println("启动时自动更新订阅…")
		if err := a.refreshSubscription(); err != nil {
			logger.Printf("启动时自动更新订阅失败，用上次的配置启动: %v", err)
			a.lastErr = "启动时自动更新失败，已用上次的配置启动"
			a.reportAutoSubFailures(err)
		} else {
			return
		}
	} else {
		if err := a.applySubscription(a.state.SubscriptionURL); err != nil {
			a.lastErr = "恢复订阅失败: " + err.Error()
			logger.Println(a.lastErr)
			return
		}
	}
	if !a.running {
		if warn, err := a.powerOnWithFallback(); err != nil {
			a.lastErr = "启动代理失败: " + err.Error()
			logger.Println(a.lastErr)
		} else if warn != "" {
			a.lastErr = warn
			logger.Println(warn)
		}
	}
}

// ---- 订阅与核心配置 ----

func fetchSubscription(rawURL string) ([]interface{}, []string, string, error) {
	// 订阅只走 HTTPS（本地测试地址除外）
	if err := validSubscriptionURL(rawURL); err != nil {
		return nil, nil, "", err
	}
	u, _ := url.Parse(rawURL)
	client := app.directClient("订阅更新", []string{u.Hostname()}, 30*time.Second)
	req, err := http.NewRequest("GET", rawURL, nil)
	if err != nil {
		return nil, nil, "", err
	}
	req.Header.Set("User-Agent", "JCClash/"+appVersion)
	resp, err := client.Do(req)
	if err != nil {
		return nil, nil, "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		// 403：浏览器导入的订阅撞上验证拦截（cookie 失效）时，记一笔
		// “需重新验证”，界面给一键回浏览器验证的入口；同时把错误说清，
		// 别只报一个光秃秃的 HTTP 403。
		if resp.StatusCode == 403 && noteCFBlocked(rawURL) {
			return nil, nil, "", fmt.Errorf("订阅地址返回 HTTP 403（Cloudflare 验证拦截，请用浏览器重新验证）")
		}
		return nil, nil, "", fmt.Errorf("订阅地址返回 HTTP %d", resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 10<<20))
	if err != nil {
		return nil, nil, "", err
	}
	// 拉到了就清掉“需重新验证”（之前 403 记的）。
	clearCFBlocked(rawURL)
	// subscription-userinfo 头：剩余流量/到期日（服务器不给就是空串，下拉菜单不显示那段）
	userInfo := resp.Header.Get("subscription-userinfo")
	proxies, names, err := parseSubscriptionBytes(body)
	if err != nil {
		return nil, nil, "", err
	}
	// v2.3.7：第 2 项——订阅 YAML 里核心不认识的顶层键记一句话说明，
	// 写进诊断（/api/diag）与日志，不静默丢掉也不报错；
	// 只对 Clash YAML 跑（sing-box JSON 等新格式不跑，免得误报合法键）
	if app != nil && looksLikeClashYAML(body) {
		warnings := scanConfigYAML(body, app.effectiveLanguage())
		app.mu.Lock()
		app.configWarnings = warnings
		app.mu.Unlock()
		for _, w := range warnings {
			logger.Printf("订阅配置提示：%s", w)
		}
	}
	return proxies, names, userInfo, nil
}

func parseSubscriptionBytes(data []byte) ([]interface{}, []string, error) {
	// 1. Clash YAML（明文）
	if proxies, names, err := parseYAMLProxies(data); err == nil {
		return proxies, names, nil
	}
	// 2. base64 编码的内容：先当 YAML 试，再当节点链接列表试，再当新格式试
	if decoded, derr := b64decode(strings.TrimSpace(string(data))); derr == nil {
		if proxies, names, err := parseYAMLProxies(decoded); err == nil {
			return proxies, names, nil
		}
		if proxies, names, err := parseURIList(decoded); err == nil {
			return proxies, names, nil
		}
		if proxies, names, err := parseExtraSubscriptionFormats(decoded); err == nil {
			return proxies, names, nil
		}
	}
	// 3. 明文节点链接列表（一行一个 ss://、vless://……）
	if proxies, names, err := parseURIList(data); err == nil {
		return proxies, names, nil
	}
	// 4. v2.7.2 新格式：sing-box JSON、Surge/Loon/QX [Proxy]、SIP008
	// （只加分支，不动上面的 YAML/链接解析；v237.go 的 parseSubscriptionYAMLOnly 不动）
	if proxies, names, err := parseExtraSubscriptionFormats(data); err == nil {
		return proxies, names, nil
	}
	return nil, nil, fmt.Errorf("订阅解析失败：不是有效的 Clash YAML、节点链接列表、sing-box JSON、Surge/Loon/QX 配置或 SIP008")
}

func b64decode(s string) ([]byte, error) {
	s = strings.TrimSpace(s)
	if b, err := base64.RawURLEncoding.DecodeString(s); err == nil {
		return b, nil
	}
	if b, err := base64.URLEncoding.DecodeString(s); err == nil {
		return b, nil
	}
	if b, err := base64.RawStdEncoding.DecodeString(s); err == nil {
		return b, nil
	}
	return base64.StdEncoding.DecodeString(s)
}

// mihomo 支持的主流协议；不在表里的类型会被跳过并记日志
var knownProxyTypes = map[string]bool{
	"vless": true, "vmess": true, "trojan": true, "ss": true,
	"socks5": true, "http": true, "hysteria2": true, "tuic": true,
	"snell": true, "anytls": true, "hysteria": true, "trusttunnel": true,
}

func normalizeProxyType(t string) (string, bool) {
	switch strings.ToLower(strings.TrimSpace(t)) {
	case "shadowsocks":
		return "ss", true
	case "socks":
		return "socks5", true
	case "hy2":
		return "hysteria2", true
	case "https":
		return "http", true
	default:
		nt := strings.ToLower(strings.TrimSpace(t))
		_, ok := knownProxyTypes[nt]
		return nt, ok
	}
}

// validateProxyFields：vmess/anytls/trusttunnel 三种协议必填字段校验。
// 缺字段的节点在解析时跳过（调用方记日志），不写进核心配置。
// 其余字段（sni、udp、ws-opts、grpc-opts、alpn 等）原样透传给核心，不动。
func validateProxyFields(nt string, m map[string]interface{}) error {
	server, _ := m["server"].(string)
	if strings.TrimSpace(server) == "" {
		return fmt.Errorf("缺少 server")
	}
	port, err := toInt(m["port"])
	if err != nil || port <= 0 || port > 65535 {
		return fmt.Errorf("端口不对")
	}
	switch nt {
	case "vmess":
		if uuid, _ := m["uuid"].(string); strings.TrimSpace(uuid) == "" {
			// 有些订阅用 id 当 uuid，认过来
			if id, _ := m["id"].(string); strings.TrimSpace(id) != "" {
				m["uuid"] = id
			} else {
				return fmt.Errorf("缺少 uuid")
			}
		}
	case "anytls":
		if pw, _ := m["password"].(string); strings.TrimSpace(pw) == "" {
			return fmt.Errorf("缺少 password")
		}
	case "trusttunnel":
		if user, _ := m["username"].(string); strings.TrimSpace(user) == "" {
			return fmt.Errorf("缺少 username")
		}
		if pw, _ := m["password"].(string); strings.TrimSpace(pw) == "" {
			return fmt.Errorf("缺少 password")
		}
	}
	return nil
}

func parseYAMLProxies(data []byte) ([]interface{}, []string, error) {
	var doc interface{}
	if err := yaml.Unmarshal(data, &doc); err != nil {
		return nil, nil, err
	}
	var raw []interface{}
	switch v := doc.(type) {
	case map[string]interface{}:
		p, ok := v["proxies"]
		if !ok {
			return nil, nil, fmt.Errorf("订阅里没有 proxies")
		}
		raw, _ = p.([]interface{})
	case []interface{}:
		raw = v
	default:
		return nil, nil, fmt.Errorf("订阅格式无法识别")
	}
	if len(raw) == 0 {
		return nil, nil, fmt.Errorf("订阅里没有可用节点")
	}
	var names []string
	var proxies []interface{}
	skipped := 0
	for _, p := range raw {
		m, ok := p.(map[string]interface{})
		if !ok {
			skipped++
			continue
		}
		name, _ := m["name"].(string)
		typ, _ := m["type"].(string)
		if name == "" {
			skipped++
			continue
		}
		nt, ok := normalizeProxyType(typ)
		if !ok {
			skipped++
			logger.Printf("跳过不支持的节点 %q（协议 %s）", name, typ)
			continue
		}
		m["type"] = nt
		if nt == "http" && strings.ToLower(typ) == "https" {
			if _, hasTLS := m["tls"]; !hasTLS {
				m["tls"] = true
			}
		}
		// 新支持的三种协议先校验核心必填字段，缺了直接跳过并记日志，
		// 免得一张坏节点写进配置、导致核心起不来；老协议不校验（保持原有行为）。
		if err := validateProxyFields(nt, m); err != nil {
			skipped++
			logger.Printf("跳过节点 %q（协议 %s）: %v", name, typ, err)
			continue
		}
		names = append(names, name)
		proxies = append(proxies, m)
	}
	if skipped > 0 {
		logger.Printf("订阅解析：跳过 %d 个无法识别的节点", skipped)
	}
	if len(proxies) == 0 {
		return nil, nil, fmt.Errorf("订阅里没有可用的节点（跳过 %d 个）", skipped)
	}
	return proxies, names, nil
}

// parseURIList 解析“一行一个链接”的订阅（ss://、vless://、vmess://、
// trojan://、hysteria2://、tuic://、socks5://、http(s)://）；
// 解析不到的行跳过并记日志，不会让整个导入失败。
// v2.3.4（B11 大订阅解析加速）：逐行解析改成 8 路并行，结果按原行号拼回，
// 顺序不变；小订阅（<64 行）走原单线程路径，免得多线程开销。
func parseURIList(data []byte) ([]interface{}, []string, error) {
	lines := strings.Split(string(data), "\n")
	if len(lines) < 64 {
		return parseURIListSerial(lines)
	}
	type parsed struct {
		idx int
		m   map[string]interface{}
		err error
	}
	jobs := make(chan int, len(lines))
	results := make([]parsed, len(lines))
	var wg sync.WaitGroup
	for w := 0; w < 8; w++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := range jobs {
				line := strings.TrimSpace(lines[i])
				if line == "" || strings.HasPrefix(line, "#") {
					results[i] = parsed{idx: i}
					continue
				}
				m, err := parseProxyURI(line)
				results[i] = parsed{idx: i, m: m, err: err}
			}
		}()
	}
	for i := range lines {
		jobs <- i
	}
	close(jobs)
	wg.Wait()
	var proxies []interface{}
	var names []string
	skipped := 0
	for i, r := range results {
		if r.m == nil {
			if r.err != nil {
				skipped++
				logger.Printf("跳过无法解析的节点（第 %d 行）: %v", i+1, r.err)
			}
			continue
		}
		m := r.m
		name, _ := m["name"].(string)
		if name == "" {
			name = fmt.Sprintf("节点-%d", i+1)
			m["name"] = name
		}
		proxies = append(proxies, m)
		names = append(names, name)
	}
	if skipped > 0 {
		logger.Printf("链接列表解析：跳过 %d 行", skipped)
	}
	if len(proxies) == 0 {
		return nil, nil, fmt.Errorf("链接列表里没有可用的节点")
	}
	return proxies, names, nil
}

func parseURIListSerial(lines []string) ([]interface{}, []string, error) {
	var proxies []interface{}
	var names []string
	skipped := 0
	for i, line := range lines {
		line = strings.TrimSpace(line)
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		m, err := parseProxyURI(line)
		if err != nil {
			skipped++
			logger.Printf("跳过无法解析的节点（第 %d 行）: %v", i+1, err)
			continue
		}
		name, _ := m["name"].(string)
		if name == "" {
			name = fmt.Sprintf("节点-%d", i+1)
			m["name"] = name
		}
		proxies = append(proxies, m)
		names = append(names, name)
	}
	if skipped > 0 {
		logger.Printf("链接列表解析：跳过 %d 行", skipped)
	}
	if len(proxies) == 0 {
		return nil, nil, fmt.Errorf("链接列表里没有可用的节点")
	}
	return proxies, names, nil
}

func toInt(v interface{}) (int, error) {
	switch n := v.(type) {
	case int:
		return n, nil
	case int64:
		return int(n), nil
	case float64:
		return int(n), nil
	case string:
		return strconv.Atoi(strings.TrimSpace(n))
	default:
		return 0, fmt.Errorf("不是数字: %v", v)
	}
}

func splitHostPort(hostport string) (string, int, error) {
	if i := strings.Index(hostport, "?"); i >= 0 {
		hostport = hostport[:i]
	}
	if i := strings.Index(hostport, "/"); i >= 0 {
		hostport = hostport[:i]
	}
	host, portStr, err := net.SplitHostPort(hostport)
	if err != nil {
		return "", 0, fmt.Errorf("地址格式错误 %q: %v", hostport, err)
	}
	port, err := strconv.Atoi(portStr)
	if err != nil {
		return "", 0, fmt.Errorf("端口错误 %q", portStr)
	}
	return host, port, nil
}

func parseProxyURI(raw string) (map[string]interface{}, error) {
	raw = strings.TrimSpace(raw)
	parts := strings.SplitN(raw, "://", 2)
	if len(parts) != 2 {
		return nil, fmt.Errorf("没有协议头")
	}
	scheme := strings.ToLower(parts[0])
	name := ""
	if i := strings.LastIndex(raw, "#"); i >= 0 {
		if n, err := url.PathUnescape(raw[i+1:]); err == nil {
			name = n
		} else {
			name = raw[i+1:]
		}
		raw = raw[:i]
	}
	switch scheme {
	case "ssr":
		// SSR 协议核心不支持，明确报错（v2.3.2，照安卓；原来走默认分支的
		// “不支持的协议 ssr”，扫码时用户看不出是协议本身不支持）。
		return nil, fmt.Errorf("SSR 协议核心不支持，导不进来")
	case "https":
		// v2.3.7：照安卓 NodeUriParser——https 链接是订阅，不是节点码
		return nil, fmt.Errorf("https 链接是订阅，不是节点码")
	case "vmess":
		return parseVmessURI(raw, name)
	case "anytls":
		u, err := url.Parse(raw)
		if err != nil {
			return nil, err
		}
		return parseAnytlsURI(u, name)
	case "ss":
		return parseSSURI(raw, name)
	case "vless", "trojan", "hysteria2", "hy2", "tuic", "socks5", "socks", "http":
		u, err := url.Parse(raw)
		if err != nil {
			return nil, err
		}
		switch scheme {
		case "vless":
			return parseVlessURI(u, name)
		case "trojan":
			return parseTrojanURI(u, name)
		case "hysteria2", "hy2":
			return parseHysteria2URI(u, name)
		case "tuic":
			return parseTuicURI(u, name)
		case "socks5", "socks":
			return parseSocksURI(u, name)
		case "http":
			return parseHTTPURI(u, name, false)
		}
	}
	return nil, fmt.Errorf("不支持的协议 %s", scheme)
}

// parseAnytlsURI 解析 anytls:// 链接：
// anytls://<密码>@<服务器>:<端口>?sni=<域名>&alpn=h2,http/1.1&insecure=1#<名字>
// 密码也可能放在 userinfo 的用户名位置（anytls://<密码>@…），两种都认。
func parseAnytlsURI(u *url.URL, name string) (map[string]interface{}, error) {
	if u.User == nil {
		return nil, fmt.Errorf("anytls 缺少密码")
	}
	pw, hasPw := u.User.Password()
	if !hasPw {
		pw = u.User.Username()
	}
	host, port, err := splitHostPort(u.Host)
	if err != nil {
		return nil, err
	}
	if strings.TrimSpace(pw) == "" || host == "" {
		return nil, fmt.Errorf("anytls 缺少密码或服务器")
	}
	m := map[string]interface{}{
		"name": name, "type": "anytls", "server": host, "port": port, "password": pw,
	}
	q := u.Query()
	if sni := strings.TrimSpace(q.Get("sni")); sni != "" {
		m["sni"] = sni
	}
	if alpn := strings.TrimSpace(q.Get("alpn")); alpn != "" {
		m["alpn"] = strings.Split(alpn, ",")
	}
	if v := strings.ToLower(strings.TrimSpace(q.Get("insecure"))); v == "1" || v == "true" {
		m["skip-cert-verify"] = true
	}
	return m, nil
}

func parseVmessURI(raw, name string) (map[string]interface{}, error) {
	b64 := strings.TrimPrefix(raw, "vmess://")
	decoded, err := b64decode(b64)
	if err != nil {
		return nil, fmt.Errorf("vmess 解码失败: %v", err)
	}
	var v struct {
		Ps   string      `json:"ps"`
		Add  string      `json:"add"`
		Port interface{} `json:"port"`
		ID   string      `json:"id"`
		Aid  interface{} `json:"aid"`
		Scy  string      `json:"scy"`
		Net  string      `json:"net"`
		Host string      `json:"host"`
		Path string      `json:"path"`
		TLS  string      `json:"tls"`
		SNI  string      `json:"sni"`
		ALPN string      `json:"alpn"`
		Fp   string      `json:"fp"`
		Type string      `json:"type"`
	}
	if err := json.Unmarshal(decoded, &v); err != nil {
		return nil, fmt.Errorf("vmess 内容解析失败: %v", err)
	}
	port, err := toInt(v.Port)
	if err != nil || v.Add == "" || v.ID == "" {
		return nil, fmt.Errorf("vmess 缺少 server/port/uuid")
	}
	if name == "" {
		name = v.Ps
	}
	m := map[string]interface{}{
		"name": name, "type": "vmess", "server": v.Add, "port": port, "uuid": v.ID,
	}
	if aid, err := toInt(v.Aid); err == nil {
		// v2.3.7：照安卓——aid 有值就留着（哪怕是 0），之前 aid==0 时丢了
		m["alterId"] = aid
	}
	if v.Scy != "" {
		m["cipher"] = v.Scy
	}
	if v.TLS == "tls" {
		m["tls"] = true
		if v.SNI != "" {
			m["servername"] = v.SNI
		}
		if v.ALPN != "" {
			m["alpn"] = strings.Split(v.ALPN, ",")
		}
	}
	// TLS 指纹（v2.3.2，照安卓；小火箭导出的 vmess 常带 fp）
	if v.Fp != "" {
		m["fingerprint"] = v.Fp
	}
	network := v.Net
	if network == "" {
		network = "tcp"
	}
	m["network"] = network
	switch network {
	case "ws":
		wsOpts := map[string]interface{}{}
		if v.Path != "" {
			wsOpts["path"] = v.Path
		}
		if v.Host != "" {
			wsOpts["headers"] = map[string]string{"Host": v.Host}
		}
		if len(wsOpts) > 0 {
			m["ws-opts"] = wsOpts
		}
	case "grpc":
		m["grpc-opts"] = map[string]interface{}{"grpc-service-name": v.Path}
	case "http":
		// vmess 的 http 网络：method 在 type 字段（"none" 表示默认 GET）
		httpOpts := map[string]interface{}{}
		if v.Type != "" && v.Type != "none" {
			httpOpts["method"] = v.Type
		}
		if v.Path != "" {
			httpOpts["path"] = []string{v.Path}
		}
		if v.Host != "" {
			httpOpts["headers"] = map[string]string{"Host": v.Host}
		}
		if len(httpOpts) > 0 {
			m["http-opts"] = httpOpts
		}
	}
	return m, nil
}

func parseVlessURI(u *url.URL, name string) (map[string]interface{}, error) {
	q := u.Query()
	uuid := u.User.Username()
	if uuid == "" {
		return nil, fmt.Errorf("vless 缺少 UUID")
	}
	server := u.Hostname()
	port, err := strconv.Atoi(u.Port())
	if err != nil {
		return nil, fmt.Errorf("vless 端口错误")
	}
	m := map[string]interface{}{
		"name": name, "type": "vless", "server": server, "port": port, "uuid": uuid,
	}
	if f := q.Get("flow"); f != "" {
		m["flow"] = f
	}
	// v2.3.7：照安卓——encryption 参数也要认（之前丢了）；fp 也要认
	if enc := q.Get("encryption"); enc != "" {
		m["encryption"] = enc
	}
	switch q.Get("security") {
	case "tls":
		m["tls"] = true
		if sni := q.Get("sni"); sni != "" {
			m["servername"] = sni
		}
		if fp := q.Get("fp"); fp != "" {
			m["fingerprint"] = fp
		}
		if alpn := q.Get("alpn"); alpn != "" {
			m["alpn"] = strings.Split(alpn, ",")
		}
	case "reality":
		m["tls"] = true
		if sni := q.Get("sni"); sni != "" {
			m["servername"] = sni
		}
		if fp := q.Get("fp"); fp != "" {
			m["fingerprint"] = fp
		}
		if alpn := q.Get("alpn"); alpn != "" {
			m["alpn"] = strings.Split(alpn, ",")
		}
		// reality-opts 只留非空的（安卓：两项都空就不建这个 key）
		reality := map[string]interface{}{}
		if pbk := q.Get("pbk"); pbk != "" {
			reality["public-key"] = pbk
		}
		if sid := q.Get("sid"); sid != "" {
			reality["short-id"] = sid
		}
		if len(reality) > 0 {
			m["reality-opts"] = reality
		}
	}
	network := q.Get("type")
	if network == "" {
		network = "tcp"
	}
	m["network"] = network
	switch network {
	case "ws":
		wsOpts := map[string]interface{}{}
		if p := q.Get("path"); p != "" {
			wsOpts["path"] = p
		}
		if h := q.Get("host"); h != "" {
			wsOpts["headers"] = map[string]string{"Host": h}
		}
		if len(wsOpts) > 0 {
			m["ws-opts"] = wsOpts
		}
	case "grpc":
		sn := q.Get("serviceName")
		if sn == "" {
			sn = q.Get("service-name")
		}
		if sn != "" {
			m["grpc-opts"] = map[string]interface{}{"grpc-service-name": sn}
		}
	case "http":
		// v2.3.7：照安卓——vless 也能走 http 传输
		httpOpts := map[string]interface{}{}
		if p := q.Get("path"); p != "" {
			httpOpts["path"] = []string{p}
		}
		if h := q.Get("host"); h != "" {
			httpOpts["headers"] = map[string]string{"Host": h}
		}
		if len(httpOpts) > 0 {
			m["http-opts"] = httpOpts
		}
	}
	return m, nil
}

func parseTrojanURI(u *url.URL, name string) (map[string]interface{}, error) {
	q := u.Query()
	password := u.User.Username()
	if password == "" {
		return nil, fmt.Errorf("trojan 缺少密码")
	}
	server := u.Hostname()
	port, err := strconv.Atoi(u.Port())
	if err != nil {
		return nil, fmt.Errorf("trojan 端口错误")
	}
	m := map[string]interface{}{
		"name": name, "type": "trojan", "server": server, "port": port, "password": password,
	}
	if sni := q.Get("sni"); sni != "" {
		m["sni"] = sni
	}
	if alpn := q.Get("alpn"); alpn != "" {
		m["alpn"] = strings.Split(alpn, ",")
	}
	// v2.3.7：照安卓——allowInsecure 或 skip-cert-verify 都认
	if v := strings.ToLower(q.Get("allowInsecure")); v == "1" || v == "true" {
		m["skip-cert-verify"] = true
	} else if v := strings.ToLower(q.Get("skip-cert-verify")); v == "1" || v == "true" {
		m["skip-cert-verify"] = true
	}
	network := q.Get("type")
	if network == "" {
		network = "tcp"
	}
	m["network"] = network
	if network == "ws" {
		wsOpts := map[string]interface{}{}
		if p := q.Get("path"); p != "" {
			wsOpts["path"] = p
		}
		if h := q.Get("host"); h != "" {
			wsOpts["headers"] = map[string]string{"Host": h}
		}
		if len(wsOpts) > 0 {
			m["ws-opts"] = wsOpts
		}
	}
	if network == "grpc" {
		// 小火箭 trojan 的 grpc 服务名在 serviceName 参数里（v2.3.2，照安卓）
		sn := q.Get("serviceName")
		if sn == "" {
			sn = q.Get("service-name")
		}
		if sn != "" {
			m["grpc-opts"] = map[string]interface{}{"grpc-service-name": sn}
		}
	}
	if network == "http" {
		// v2.3.7：照安卓——trojan 也能走 http 传输
		httpOpts := map[string]interface{}{}
		if p := q.Get("path"); p != "" {
			httpOpts["path"] = []string{p}
		}
		if h := q.Get("host"); h != "" {
			httpOpts["headers"] = map[string]string{"Host": h}
		}
		if len(httpOpts) > 0 {
			m["http-opts"] = httpOpts
		}
	}
	return m, nil
}

func parseSSURI(raw, name string) (map[string]interface{}, error) {
	rest := strings.TrimPrefix(raw, "ss://")
	// 查询串（主要是 plugin 参数）先摘出来
	query := ""
	if i := strings.Index(rest, "?"); i >= 0 {
		// ? 可能在 # 之前；# 已在 parseProxyURI 里去掉
		query = rest[i+1:]
		rest = rest[:i]
	}
	// 形式1：base64(method:password@server:port)
	if !strings.Contains(rest, "@") {
		decoded, err := b64decode(rest)
		if err != nil {
			return nil, fmt.Errorf("ss 解码失败: %v", err)
		}
		rest = string(decoded)
	}
	at := strings.LastIndex(rest, "@")
	if at < 0 {
		return nil, fmt.Errorf("ss 缺少 @ 分隔")
	}
	userinfo := rest[:at]
	hostport := rest[at+1:]
	// 形式2：base64(method:password)@server:port
	if !strings.Contains(userinfo, ":") {
		decoded, err := b64decode(userinfo)
		if err != nil {
			return nil, fmt.Errorf("ss 用户信息解码失败: %v", err)
		}
		userinfo = string(decoded)
	}
	mi := strings.Index(userinfo, ":")
	if mi < 0 {
		return nil, fmt.Errorf("ss 用户信息格式错误")
	}
	method, password := userinfo[:mi], userinfo[mi+1:]
	server, port, err := splitHostPort(hostport)
	if err != nil {
		return nil, err
	}
	m := map[string]interface{}{
		"name": name, "type": "ss", "server": server, "port": port,
		"cipher": method, "password": password,
	}
	// 插件（obfs-local / v2ray-plugin）
	if query != "" {
		if vals, err := url.ParseQuery(query); err == nil {
			if plugin := vals.Get("plugin"); plugin != "" {
				applySSPlugin(m, plugin)
			}
		}
	}
	return m, nil
}

func applySSPlugin(m map[string]interface{}, plugin string) {
	parts := strings.Split(plugin, ";")
	if len(parts) == 0 {
		return
	}
	m["plugin"] = parts[0]
	opts := map[string]interface{}{}
	for _, kv := range parts[1:] {
		kvs := strings.SplitN(kv, "=", 2)
		if len(kvs) != 2 {
			continue
		}
		switch kvs[0] {
		case "obfs":
			opts["mode"] = kvs[1]
		case "obfs-host":
			opts["host"] = kvs[1]
		case "mode":
			opts["mode"] = kvs[1]
		case "host":
			opts["host"] = kvs[1]
		case "path":
			opts["path"] = kvs[1]
		case "tls":
			opts["tls"] = kvs[1] == "true" || kvs[1] == "1"
		case "mux":
			opts["mux"] = kvs[1] == "true" || kvs[1] == "1"
		}
	}
	if len(opts) > 0 {
		m["plugin-opts"] = opts
	}
}

func parseHysteria2URI(u *url.URL, name string) (map[string]interface{}, error) {
	q := u.Query()
	password := u.User.Username()
	if password == "" {
		return nil, fmt.Errorf("hysteria2 缺少密码")
	}
	server := u.Hostname()
	port, err := strconv.Atoi(u.Port())
	if err != nil {
		return nil, fmt.Errorf("hysteria2 端口错误")
	}
	m := map[string]interface{}{
		"name": name, "type": "hysteria2", "server": server, "port": port, "password": password,
	}
	if sni := q.Get("sni"); sni != "" {
		m["sni"] = sni
	}
	// v2.3.7：照安卓——alpn 也要认（之前丢了）
	if alpn := q.Get("alpn"); alpn != "" {
		m["alpn"] = strings.Split(alpn, ",")
	}
	if q.Get("insecure") == "1" || q.Get("insecure") == "true" {
		m["skip-cert-verify"] = true
	}
	if obfs := q.Get("obfs"); obfs != "" {
		m["obfs"] = obfs
	}
	// obfs-password 无条件读（v2.3.2，照安卓；原来只在 obfs 存在时才读）
	if p := q.Get("obfs-password"); p != "" {
		m["obfs-password"] = p
	}
	return m, nil
}

func parseTuicURI(u *url.URL, name string) (map[string]interface{}, error) {
	q := u.Query()
	uuid := u.User.Username()
	password, hasPw := u.User.Password()
	if !hasPw {
		// v2.3.7：照安卓——encode 把 "uuid:密码" 整个 urlEncode 后当
		// userinfo（冒号编成 %3A），url.Parse 看不到字面冒号，
		// Username() 解出来就是 "uuid:密码"，要在这里按冒号拆开
		if i := strings.Index(uuid, ":"); i > 0 {
			password, uuid = uuid[i+1:], uuid[:i]
		}
	}
	if uuid == "" || password == "" {
		return nil, fmt.Errorf("tuic 缺少 uuid 或密码")
	}
	server := u.Hostname()
	port, err := strconv.Atoi(u.Port())
	if err != nil {
		return nil, fmt.Errorf("tuic 端口错误")
	}
	m := map[string]interface{}{
		"name": name, "type": "tuic", "server": server, "port": port,
		"uuid": uuid, "password": password,
	}
	if sni := q.Get("sni"); sni != "" {
		m["sni"] = sni
	}
	if alpn := q.Get("alpn"); alpn != "" {
		m["alpn"] = strings.Split(alpn, ",")
	}
	if cc := q.Get("congestion-control"); cc != "" {
		m["congestion-controller"] = cc
	} else if cc := q.Get("congestion_control"); cc != "" {
		m["congestion-controller"] = cc
	}
	if urm := q.Get("udp-relay-mode"); urm != "" {
		m["udp-relay-mode"] = urm
	} else if urm := q.Get("udp_relay_mode"); urm != "" {
		m["udp-relay-mode"] = urm
	}
	return m, nil
}

func parseSocksURI(u *url.URL, name string) (map[string]interface{}, error) {
	server := u.Hostname()
	port, err := strconv.Atoi(u.Port())
	if err != nil {
		return nil, fmt.Errorf("socks5 端口错误")
	}
	m := map[string]interface{}{
		"name": name, "type": "socks5", "server": server, "port": port,
	}
	if u.User != nil {
		if user := u.User.Username(); user != "" {
			// v2.3.7：照安卓——encode 把 "账号:密码" 整个 urlEncode 后当
			// userinfo（冒号编成 %3A），Username() 解出来就是 "账号:密码"
			if pw, hasPw := u.User.Password(); hasPw {
				m["username"] = user
				m["password"] = pw
			} else if i := strings.Index(user, ":"); i >= 0 {
				m["username"] = user[:i]
				m["password"] = user[i+1:]
			} else {
				m["username"] = user
			}
		}
	}
	return m, nil
}

func parseHTTPURI(u *url.URL, name string, tls bool) (map[string]interface{}, error) {
	server := u.Hostname()
	port, err := strconv.Atoi(u.Port())
	if err != nil {
		return nil, fmt.Errorf("http 端口错误")
	}
	// v2.3.7：照安卓——http 链接没有账号密码就不是代理节点码
	if u.User == nil || u.User.Username() == "" {
		return nil, fmt.Errorf("http 链接没有账号密码，不是代理节点码")
	}
	m := map[string]interface{}{
		"name": name, "type": "http", "server": server, "port": port, "tls": tls,
	}
	if u.User != nil {
		if user := u.User.Username(); user != "" {
			// v2.3.7：与 socks5 同理——整个 urlEncode 的 "账号:密码" 要拆开
			if pw, hasPw := u.User.Password(); hasPw {
				m["username"] = user
				m["password"] = pw
			} else if i := strings.Index(user, ":"); i >= 0 {
				m["username"] = user[:i]
				m["password"] = user[i+1:]
			} else {
				m["username"] = user
			}
		}
	}
	return m, nil
}

func (a *App) writeCoreConfig(proxies []interface{}, names []string) error {
	mode := a.state.Mode
	if mode == "" {
		mode = "rule"
	}
	// 手动选择组里也放进“自动选择”，这样点“自动选择”就是让策略组接管
	selectMembers := append(append([]string{}, names...), autoGroupName)
	// 分流规则（只在懒人规则下生效；全局/直连模式由核心忽略规则，行为不动）。
	// 顺序即优先级，见 routing_rules.go：局域网直连 → 广告拦截（开关开时）→
	// 国内网站直连 → 国内 IP 直连 → 兜底走代理。
	// 数据库缺失/损坏或校验不过时退回只有 MATCH 的保底配置，核心照常能启动。
	// v2.3.1（A6 省内存）：地理库只在懒人规则下才需要，全局/直连模式不写盘也不加载，
	// 核心少占几十 MB；geoFallback 只在“需要却不可用”时才置真。
	geoNeeded := normalizeMode(mode) == modeRule
	geoReady := false
	if geoNeeded {
		geoReady = a.ensureGeoData()
	} else {
		// 不需要分流规则时不加载地理库：把之前写盘的也删掉，核心重启后就不再占这份内存
		//（切回懒人规则时 ensureGeoData 会重写；文件正被核心占着时删不掉就跳过，不报错）
		a.removeGeoData()
	}
	a.geoFallback = geoNeeded && !geoReady
	if a.geoFallback {
		a.geoMsg = "分流数据库不可用，已退回保底规则（全部走代理）"
	} else {
		a.geoMsg = ""
	}
	rules := rulesFor(a.state.Mode, geoReady, !a.state.AdsBlockOff)
	// v2.3.5（D① lite 版）：不用 GEOSITE，只留局域网直连 + GEOIP CN 直连 + 兜底
	if a.state.GeoLite {
		rules = liteRules(!a.state.AdsBlockOff)
	}
	// 分应用走不同节点（B2）放最前面，优先于自定义规则与内置规则
	var appRules []string
	knownNodes := map[string]bool{}
	for _, n := range names {
		knownNodes[n] = true
	}
	for _, rt := range a.state.AppRoutes {
		if err := validAppRoute(rt, knownNodes); err != nil {
			continue // 节点不在了就跳过这条，不让坏规则拦住核心
		}
		appRules = append(appRules, appRouteRule(rt))
	}
	// 用户自定义分流（v2.3.8 结构化规则）：放分应用与按网站选节点之后、
	// 内置规则之前；按用户排的顺序写，坏规则/关掉的跳过，不拦住核心。
	// （PROCESS-NAME 只在 Windows 上生效）
	var customRules []string
	{
		known := map[string]bool{}
		for _, n := range names {
			known[n] = true
		}
		known[groupName] = true
		known[autoGroupName] = true
		known[globalGroupName] = true
		for _, g := range a.state.ProxyGroups {
			known[g.Name] = true
		}
		ruleSetNames := map[string]bool{}
		for _, s := range a.state.RuleSets {
			ruleSetNames[s.Name] = true
		}
		items := a.state.RuleItems
		if len(items) == 0 {
			items = migrateCustomRules(a.state.CustomRules)
		}
		// 引用了还没下载好的规则集、或地理库缺失时引用 GEOSITE/GEOIP：
		// 写进去会让 mihomo -t 校验失败、整个配置退回只有 MATCH 的保底，
		// 反而把其他好规则也拖垮——先跳过，等下载好/库就绪再进配置。
		var readyItems []RuleItem
		for _, it := range items {
			if it.Type == ruleTypeRuleSet && !a.ruleSetFileReady(it.Value) {
				logger.Printf("规则集 %q 还没下载好，跳过它的 RULE-SET 规则", it.Value)
				continue
			}
			if a.geoFallback && (it.Type == ruleTypeGEOSITE || it.Type == ruleTypeGEOIP) {
				logger.Printf("分流数据库不可用，跳过 %s 规则 %q", it.Type, it.Value)
				continue
			}
			// lite 版不下 geosite.dat，GEOSITE 规则写进去校验必失败，同样跳过
			//（GEOIP 在 lite 下可用，不拦）
			if a.state.GeoLite && it.Type == ruleTypeGEOSITE {
				logger.Printf("lite 版不用 GEOSITE，跳过 GEOSITE 规则 %q", it.Value)
				continue
			}
			readyItems = append(readyItems, it)
		}
		customRules = ruleItemsToLines(readyItems, known, ruleSetNames)
	}
	// v2.3.5（A② 按网站选节点）：放分应用规则之后、自定义规则之前
	var siteRules []string
	for _, sr := range a.state.SiteNodeRules {
		if err := validSiteNodeRule(sr, knownNodes); err != nil {
			continue
		}
		siteRules = append(siteRules, siteNodeRuleLine(sr))
	}
	// 规则顺序：分应用 → 按网站选节点 → 自定义 → WebRTC 拦截（开了才加）→ 内置
	front := append(append(appRules, siteRules...), customRules...)
	if a.state.WebRTCBlock {
		front = append(front, webrtcBlockRules()...)
	}
	rules = append(front, rules...)
	// v2.3.5（B⑤ 链式代理）：激活的链给链上节点写 dialer-proxy（只改副本）
	proxies = applyChainToProxies(proxies, a.activeChain())
	// 2b 第 5 步：自研核在跑时（jcSocksPort > 0），把选中节点换成指向
	// jc-core SOCKS5 入口的 socks5 条目（DESIGN.md §5.4）；只换当前
	// 选中且适用的那一个节点，其余节点、策略组、规则、DNS 都不动。
	// 敏感参数（uuid/公钥/short-id）不进配置文件。停了（端口为 0）
	// 或选中节点不适用时不换，写原生条目。
	if a.jcSocksPort > 0 && a.state.SelectedNode != "" {
		for _, p := range proxies {
			if m, ok := p.(map[string]interface{}); ok {
				if n, _ := m["name"].(string); n == a.state.SelectedNode && IsJcCoreEligible(m) {
					proxies = replaceSelectedWithSocks5(proxies, a.state.SelectedNode, a.jcSocksPort)
					break
				}
			}
		}
	}
	// 测试环境可用 JCCLASH_NAMESERVERS 覆盖 DNS（逗号分隔），默认走阿里 + 谷歌 DNS
	// v2.3.4（F12 自定义 DNS）：用户开了就用用户填的；DoH/DoT 地址（https://…/tls://…）
	// mihomo 的 nameserver 原生支持，直接放进去。
	nameservers := []string{"223.5.5.5", "8.8.8.8"}
	if a.state.DNSEnabled && len(a.state.DNSServers) > 0 {
		nameservers = append([]string{}, a.state.DNSServers...)
	} else if ns := os.Getenv("JCCLASH_NAMESERVERS"); ns != "" {
		nameservers = strings.Split(ns, ",")
	}
	// v2.3.4（F1 策略组）：用户自建的 proxy groups 追加到配置里；
	// 内置三组（节点选择/GLOBAL/自动选择）不动。组名撞内置名、类型非法、
	// 成员为空的组直接跳过，不让坏组拦住核心（validateProxyGroup 已在保存时拦过，
	// 这里是最后一道防线）。
	proxyGroups := []interface{}{
		map[string]interface{}{
			"name":    groupName,
			"type":    "select",
			"proxies": selectMembers,
		},
		map[string]interface{}{
			"name":    globalGroupName,
			"type":    "select",
			"proxies": selectMembers,
		},
		map[string]interface{}{
			"name":      autoGroupName,
			"type":      "url-test",
			"url":       a.effectiveDelayURL(),
			"interval":  300,
			"tolerance": 50,
			"proxies":   names,
		},
	}
	for _, g := range a.state.ProxyGroups {
		if err := validateProxyGroup(g, names); err != nil {
			logger.Printf("策略组 %q 无效，已跳过: %v", g.Name, err)
			continue
		}
		m := map[string]interface{}{
			"name":    g.Name,
			"type":    g.Type,
			"proxies": g.Proxies,
		}
		switch g.Type {
		case "url-test", "fallback", "load-balance":
			u := strings.TrimSpace(g.URL)
			if u == "" {
				u = a.effectiveDelayURL()
			}
			m["url"] = u
			iv := g.Interval
			if iv <= 0 {
				iv = 300
			}
			m["interval"] = iv
			if g.Type == "url-test" {
				m["tolerance"] = 50
			}
			if g.Type == "load-balance" {
				m["strategy"] = "round-robin"
			}
		}
		proxyGroups = append(proxyGroups, m)
	}
	// v2.9.0：节点池拼装分组（跨订阅拼的自定义组；成员已解析成
	// 当前节点名，名字撞内置组或成员为空的组直接跳过）。
	for _, m := range a.composedGroupMaps(names) {
		proxyGroups = append(proxyGroups, m)
	}
	configPath := filepath.Join(a.coreWorkDir(), "config.yaml")
	cfg := map[string]interface{}{
		"mixed-port":          a.mixPort,
		"allow-lan":           false,
		"mode":                mode,
		"log-level":           "warning",
		"ipv6":                false,
		"external-controller": fmt.Sprintf("127.0.0.1:%d", a.ctlPort),
		"secret":              a.secret,
		"dns": map[string]interface{}{
			"enable":        true,
			"enhanced-mode": "fake-ip",
			"fake-ip-range": "198.18.0.1/16",
			"nameserver":    nameservers,
		},
		"tun": map[string]interface{}{
			"enable":                a.state.TunEnabled,
			"stack":                 "system",
			"auto-route":            true,
			"auto-detect-interface": true,
			"dns-hijack":            []string{"any:53"},
		},
		"proxies":      proxies,
		"proxy-groups": proxyGroups,
		"rules":        rules,
	}
	// v2.3.8：规则集订阅（rule-providers）——只在懒人规则下写，已下载好
	// 缓存文件的订阅才进；RULE-SET 规则行在 customRules 里引用它们。
	// 全局/直连模式下核心忽略规则，provider 也不写，免得启动时多一次拉取。
	if normalizeMode(mode) == modeRule {
		if providers := a.ruleProvidersConfig(); len(providers) > 0 {
			cfg["rule-providers"] = providers
		}
	}
	// v2.8.0 配置管道：全局步骤 + 当前订阅步骤（有序），作用于最终 rules 与 cfg；
	// 校验不过直接报错，调用方（applyConfigGuarded）走“校验 → 应用 → 健康检查 → 失败回滚”。
	var err error
	rules, err = a.applyPipelineToConfig(cfg, rules)
	if err != nil {
		return err
	}
	out, err := yaml.Marshal(cfg)
	if err != nil {
		return err
	}
	if err := os.WriteFile(configPath, out, 0600); err != nil {
		return err
	}
	// 完整规则写好后用 mihomo -t 校验一次（确认数据库与分类都有效）；
	// 校验不过就重写一份保底规则，保证核心一定能启动。
	if !a.geoFallback {
		if err := a.validateCoreConfig(); err != nil {
			logger.Printf("分流规则校验失败，退回保底规则: %v", err)
			a.geoFallback = true
			a.geoMsg = "分流规则校验失败，已退回保底规则（全部走代理）"
			cfg["rules"] = rulesFallback
			out, err := yaml.Marshal(cfg)
			if err != nil {
				return err
			}
			return os.WriteFile(configPath, out, 0600)
		}
	}
	return nil
}

// defaultSelectedNode：订阅导入时定默认选中节点。
// 当前选中的还在新节点列表里就留着；否则选第一个；一个节点都没有时报错——
// 调用方不得直接取 names[0]，空订阅（比如以前 TT 订阅 0 节点）会闪退。
func defaultSelectedNode(current string, names []string) (string, error) {
	if current != "" && contains(names, current) {
		return current, nil
	}
	if len(names) == 0 {
		return "", fmt.Errorf("这个订阅里没有可用的节点")
	}
	return names[0], nil
}

// applySubscription 拉取订阅并写入核心配置（不启停核心）。
// local://scanned 是扫码订阅的哨兵——不是真链接，直接从本地 scanned.yaml
// 载入（v2.3.2），启动恢复/自动更新/切换订阅走这里都不会去拉取它。
func (a *App) applySubscription(rawURL string) error {
	if rawURL == scannedSubURL {
		return a.applyScannedCurrent()
	}
	proxies, names, userInfo, err := fetchSubscription(rawURL)
	if err != nil {
		return err
	}
	return a.applyParsedSubscription(rawURL, proxies, names, userInfo, false)
}

// applySubscriptionBytes 不走 HTTP，直接用给定的正文（浏览器导入的页面正文）
// 解析并写入核心配置。browser=true 时把这条订阅记成“浏览器导入”。
func (a *App) applySubscriptionBytes(rawURL string, body []byte) error {
	if rawURL == scannedSubURL {
		return fmt.Errorf("扫码订阅不能走浏览器导入")
	}
	proxies, names, err := parseSubscriptionBytes(body)
	if err != nil {
		return err
	}
	// 浏览器拿到的正文没有 subscription-userinfo 头，流量信息留空。
	return a.applyParsedSubscription(rawURL, proxies, names, "", true)
}

// applyParsedSubscription 把已解析好的节点写入核心配置并更新状态。
// browser=true 表示这条订阅是浏览器导入的（服务器要过人机验证）。
func (a *App) applyParsedSubscription(rawURL string, proxies []interface{}, names []string, userInfo string, browser bool) error {
	// 0 节点防御：解析器本应先报错，但空节点绝不能走到下面的 names[0]。
	if len(names) == 0 {
		return fmt.Errorf("这个订阅里没有可用的节点")
	}
	// v2.9.0：先刷新节点池（新节点进池、改名认回来），拼装分组
	// 生成配置时才能解析到这批节点。
	a.refreshNodePool(rawURL, proxies)
	if err := a.writeCoreConfig(proxies, names); err != nil {
		return err
	}
	a.mu.Lock()
	oldNames := append([]string{}, a.proxies...)
	cur := a.state.SelectedNode
	a.mu.Unlock()
	sel, err := defaultSelectedNode(cur, names)
	if err != nil {
		return err
	}
	// v2.3.5（B⑪）：订阅更新差异预览（新增/删除/保留）
	d := diffNodeLists(oldNames, names)
	a.mu.Lock()
	a.lastSubDiff = &d
	a.mu.Unlock()
	a.mu.Lock()
	a.proxies = names
	a.proxyMaps = proxies
	a.state.SubscriptionURL = rawURL
	a.state.Aggregated = false
	a.upsertSubscription(rawURL)
	if browser {
		a.markSubBrowserLocked(rawURL)
	}
	a.recordSubMetaLocked(rawURL, len(names), userInfo)
	a.state.LastUpdatedAt = time.Now().Unix()
	a.state.SelectedNode = sel
	a.mu.Unlock()
	a.saveState()
	logger.Printf("订阅已导入：%d 个节点", len(names))
	return nil
}

// markSubBrowserLocked 把一条已入库的订阅记成“浏览器导入”，并清掉
// “需重新验证”。调用方需持有 a.mu。
func (a *App) markSubBrowserLocked(rawURL string) {
	for i := range a.state.Subscriptions {
		if a.state.Subscriptions[i].URL == rawURL {
			a.state.Subscriptions[i].BrowserImport = true
			a.state.Subscriptions[i].NeedsReverify = false
			return
		}
	}
}

// recordSubMetaLocked 记一条订阅的下拉菜单展示信息（节点数、上次更新、流量头）。
// 调用方需持有 a.mu；订阅不在列表里时不记。
func (a *App) recordSubMetaLocked(rawURL string, nodeCount int, userInfo string) {
	for i := range a.state.Subscriptions {
		if a.state.Subscriptions[i].URL == rawURL {
			a.state.Subscriptions[i].NodeCount = nodeCount
			a.state.Subscriptions[i].LastUpdatedAt = time.Now().Unix()
			a.state.Subscriptions[i].UserInfo = userInfo
			return
		}
	}
}

func contains(list []string, s string) bool {
	for _, v := range list {
		if v == s {
			return true
		}
	}
	return false
}

// refreshSubscription 重新拉取订阅并应用；失败时尽量恢复到原来的运行状态。
// v2.3.4（O7）：拉取失败自动重试（退避 2 秒 → 8 秒 → 30 秒），
// 网络抖一下不用用户手动再点一次。
func (a *App) refreshSubscription() error {
	// 聚合模式：全部订阅重新拉一遍再合并
	if a.state.Aggregated {
		_, _, err := a.applyAggregated()
		return err
	}
	a.refreshMu.Lock()
	defer a.refreshMu.Unlock()
	wasRunning := a.running
	if wasRunning {
		a.powerOff()
	}
	// v2.7.5：应用前备份配置；applyParsedSubscription 可能在 state 更新
	// 失败前就已经把新配置写盘，失败时不恢复就“旧配置重启”跑的是新配置。
	if err := a.backupCoreConfig(); err != nil {
		if wasRunning {
			_, _ = a.powerOnWithFallback()
		}
		return fmt.Errorf("备份当前配置失败: %v", err)
	}
	applyErr := retryWithBackoff(backoffDelays(), func() error {
		return a.applySubscription(a.state.SubscriptionURL)
	})
	if applyErr != nil {
		a.restoreConfigAfterFailedApply()
		if wasRunning {
			// 更新失败：用旧配置重新启动，别让代理一直断着
			if _, err2 := a.powerOnWithFallback(); err2 != nil {
				return fmt.Errorf("更新失败且恢复旧配置失败: %v（更新错误: %v）", err2, applyErr)
			}
		}
		return applyErr
	}
	if _, err := a.powerOnWithFallback(); err != nil {
		// 新配置起不来且之前在跑：恢复旧配置再起一次
		if wasRunning {
			a.restoreConfigAfterFailedApply()
			if _, err2 := a.powerOnWithFallback(); err2 != nil {
				return fmt.Errorf("新订阅应用后启动失败，已恢复旧配置（恢复后启动也失败: %v；原错误: %v）", err2, err)
			}
			return fmt.Errorf("新订阅应用后启动失败，已恢复旧配置: %v", err)
		}
		return err
	}
	a.discardCoreConfigBackup()
	return nil
}

// autoUpdateLoop 按设置的间隔在后台自动更新订阅
func (a *App) autoUpdateLoop() {
	t := time.NewTicker(time.Minute)
	defer t.Stop()
	for range t.C {
		a.mu.Lock()
		interval := a.state.AutoUpdateHours
		last := a.state.LastUpdatedAt
		hasURL := a.state.SubscriptionURL != ""
		// 扫码订阅是本地文件，不用刷新——不跳过的话每间隔就会白白重启一次核心
		isScanned := a.state.SubscriptionURL == scannedSubURL
		a.mu.Unlock()
		if interval <= 0 || !hasURL || last == 0 || isScanned {
			continue
		}
		if time.Now().Unix()-last < int64(interval)*3600 {
			continue
		}
		logger.Printf("自动更新订阅（间隔 %d 小时）…", interval)
		if err := a.refreshSubscription(); err != nil {
			logger.Printf("自动更新订阅失败: %v", err)
			a.reportAutoSubFailures(err)
		} else {
			logger.Println("自动更新订阅成功")
			a.checkSubAlerts()
		}
	}
}

// ---- 核心启停 ----

// portsFree 检查核心要用的两个端口是不是都没人占
func (a *App) portsFree() bool {
	for _, p := range []int{a.mixPort, a.ctlPort} {
		conn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", p), 200*time.Millisecond)
		if err == nil {
			conn.Close()
			return false // 还有人在监听
		}
	}
	return true
}

// waitPortsFree 等端口释放（旧核心退出后端口要一点时间才干净），超时返回 false
func (a *App) waitPortsFree(timeout time.Duration) bool {
	deadline := time.Now().Add(timeout)
	for {
		if a.portsFree() {
			return true
		}
		if time.Now().After(deadline) {
			return false
		}
		time.Sleep(100 * time.Millisecond)
	}
}

// coreLogHasListenError 检查本次启动后核心日志里有没有端口绑定失败
func (a *App) coreLogHasListenError(logPath string, logStartSize int64) bool {
	b, err := os.ReadFile(logPath)
	if err != nil || int64(len(b)) <= logStartSize {
		return false
	}
	seg := string(b[logStartSize:])
	return strings.Contains(seg, "address already in use") || strings.Contains(seg, "listen error")
}

// verifyCore 启动核心前校验核心二进制的 SHA256，对照官方 release 的哈希。
// 对不上说明文件被换过或损坏，拒绝启动（防后门）。
func (a *App) verifyCore() error {
	want := coreSHA256Linux
	if runtime.GOOS == "windows" {
		want = coreSHA256Windows
	}
	f, err := os.Open(a.corePath())
	if err != nil {
		return fmt.Errorf("核心文件打不开: %v", err)
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return fmt.Errorf("核心校验读文件失败: %v", err)
	}
	got := hex.EncodeToString(h.Sum(nil))
	if got == want {
		return nil
	}
	// 核心更新后按更新时存档的哈希验真（哈希取自官方 release 原包，见 doCoreUpdate）
	if pinned := a.pinnedCoreHash(); pinned != "" && got == pinned {
		return nil
	}
	return fmt.Errorf("核心校验失败：文件可能被篡改或损坏（SHA256 对不上官方发布的 mihomo），已拒绝启动")
}

func (a *App) powerOn() error {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.running {
		return nil
	}
	if len(a.proxies) == 0 {
		return fmt.Errorf("还没有导入订阅")
	}
	// 2b 步骤 ⑤：核心启动走工厂选出来的核心（见 jc_core_combo.go）：
	// 自研核模式 + 当前节点适用时起组合适配器，否则起默认核心；
	// 系统代理与 MITM 不进适配器，仍在下面外层做。
	mode := a.state.Mode
	if mode == "" {
		mode = "rule"
	}
	cfg := coreapi.CoreConfig{
		Nodes:        nodesFromProxyMaps(a.proxyMaps),
		SelectedNode: a.state.SelectedNode,
		Mode:         coreapi.Mode(mode),
		HomeDir:      a.coreWorkDir(),
	}
	core := a.activeCoreLocked()
	if err := core.Start(context.Background(), cfg); err != nil {
		// §6.4 启动时回落（只在竞态下触发：工厂已按适用性筛过，
		// 引擎守卫仍拒了——比如节点表在判定后变了）：自动回落默认
		// 核心、记一笔，设置值保持“自研核”不变，下次启动再按新
		// 节点重新选。自研核其他启动失败不自动回落（掩盖 bug）。
		if errors.Is(err, coreapi.ErrNodeNotEligible) {
			if _, isCombo := core.(*JcCoreCombo); isCombo {
				logger.Println("当前节点不支持自研核，已用默认核心启动")
				if err2 := a.core().Start(context.Background(), cfg); err2 != nil {
					return err2
				}
				a.runningCore = a.core()
			} else {
				return err
			}
		} else {
			return err
		}
	} else {
		a.runningCore = core
	}
	a.running = true
	a.watchGiveUp = false
	if a.state.TunEnabled {
		// TUN 模式：虚拟网卡抓全部流量，不改系统代理
		a.proxySet = false
		logger.Println("TUN 模式已开启，跳过系统代理设置")
	} else {
		// 记下并设置系统代理
		if !a.state.PrevProxySaved {
			on, server := readSystemProxy()
			a.state.PrevProxyOn = on
			a.state.PrevProxyServer = server
			a.state.PrevProxySaved = true
			a.saveState()
		}
		if err := setSystemProxy(fmt.Sprintf("127.0.0.1:%d", a.mixPort)); err != nil {
			logger.Printf("设置系统代理失败（核心已启动）: %v", err)
			a.proxySet = false
		} else {
			a.proxySet = true
			// v2.7.5：记一笔崩溃恢复文件（改之前的旧值），干净退出时删掉
			a.writeProxyRecovery()
			logger.Printf("已设置系统代理 127.0.0.1:%d", a.mixPort)
		}
	}
	logger.Println("代理已开启")
	// v2.3.7 第 9 项 MITM：核心起来后按设置启停 MITM 代理；
	// MITM 启动失败只记错、不让 powerOn 失败（见 v237mitm.go）。
	a.mitmApplyLocked()
	return nil
}

// checkTunUp 确认核心的 TUN 真建起来了；只检查本次启动后新写的日志
func (a *App) checkTunUp(logPath string, logStartSize int64) error {
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if b, err := os.ReadFile(logPath); err == nil && int64(len(b)) > logStartSize {
			tail := string(b[logStartSize:])
			if strings.Contains(tail, "Start TUN listening error") || strings.Contains(tail, "configure tun interface") {
				return fmt.Errorf("TUN 启动失败：无法创建虚拟网卡（系统未授权或驱动缺失）")
			}
		}
		time.Sleep(200 * time.Millisecond)
	}
	return nil
}

// powerOnWithFallback 启动核心；TUN 开着但起不来时自动关掉 TUN 再试一次，
// 返回 warning 说明发生过回退（空字符串表示没有回退）
func (a *App) powerOnWithFallback() (string, error) {
	if err := a.powerOn(); err != nil {
		a.mu.Lock()
		tunOn := a.state.TunEnabled
		a.mu.Unlock()
		if tunOn {
			logger.Printf("TUN 模式启动失败，自动切回系统代理模式: %v", err)
			a.mu.Lock()
			a.state.TunEnabled = false
			proxyMaps := a.proxyMaps
			proxyNames := a.proxies
			a.mu.Unlock()
			a.saveState()
			if len(proxyMaps) > 0 {
				_ = a.writeCoreConfig(proxyMaps, proxyNames)
			}
			if err2 := a.powerOn(); err2 != nil {
				return "", err2
			}
			return "TUN 启动失败，已自动切回系统代理模式", nil
		}
		return "", err
	}
	return "", nil
}

func (a *App) powerOff() {
	a.mu.Lock()
	defer a.mu.Unlock()
	// v2.3.7 第 9 项 MITM：先停 MITM 代理（系统代理切回混合端口由
	// mitmStopLocked 处理；核心停了后下面按 PrevProxy 恢复）。
	a.mitmStopLocked()
	// v2.3.4：核心停了就删 pid 文件（下次启动不再把它当残留杀）
	defer os.Remove(a.corePidPath())
	// 2b 步骤 ⑤：核心停止走 powerOn 时实际起来的那个核心
	// （App.runningCore；没记下来时按默认核心算）。
	// 2b 步骤 ②：核心停止走 MihomoCore（见 mihomo_core.go）。
	rc := a.runningCore
	if rc == nil {
		rc = a.core()
	}
	_ = rc.Stop(context.Background())
	a.runningCore = nil
	// 只有改过系统代理才需要恢复（TUN 模式下没动过系统代理）
	if a.proxySet {
		restoreSystemProxy(a.state.PrevProxyOn, a.state.PrevProxyServer, a.state.PrevProxySaved)
		a.proxySet = false
	}
	// v2.7.5：干净退出，清掉崩溃恢复文件（崩溃时这行跑不到，文件留给下次启动检查）
	a.clearProxyRecovery()
	logger.Println("代理已关闭")
}

// ---- 控制器 API ----

func (a *App) ctlURL(path string) string {
	return fmt.Sprintf("http://127.0.0.1:%d%s", a.ctlPort, path)
}

func (a *App) ctlReq(method, path string, body []byte) ([]byte, error) {
	var r io.Reader
	if body != nil {
		r = bytes.NewReader(body)
	}
	req, err := http.NewRequest(method, a.ctlURL(path), r)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Authorization", "Bearer "+a.secret)
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	client := &http.Client{Timeout: 5 * time.Second}
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	out, _ := io.ReadAll(resp.Body)
	if resp.StatusCode >= 300 {
		return nil, fmt.Errorf("控制器返回 %d: %s", resp.StatusCode, strings.TrimSpace(string(out)))
	}
	return out, nil
}

func (a *App) ctlOK() bool {
	_, err := a.ctlReq("GET", "/version", nil)
	return err == nil
}

// ctlSelect 切换节点：手动组和全局组保持同步（全局模式下走 GLOBAL 组）。
// 2b 步骤 ⑤：改调当前在用的核心（currentCore）；组合适配器里只在
// 引擎内原子切换出站目标，不调前端（见 jc_core_combo.go）。
func (a *App) ctlSelect(name string) error {
	return a.currentCore().SelectNode(context.Background(), name)
}

// ctlProxies 读控制器当前节点组。2b 步骤 ⑤：改调当前在用的核心
// （组合适配器透传前端的结果）。
func (a *App) ctlProxies() (all []string, now string, err error) {
	return a.currentCore().Proxies(context.Background())
}

// ctlProxiesLocked：调用方已持 a.mu 时用的 ctlProxies（apiStatus 内）。
// 走 currentCoreLocked，不重拿 a.mu（见 currentCoreLocked 的注释）。
func (a *App) ctlProxiesLocked() (all []string, now string, err error) {
	return a.currentCoreLocked().Proxies(context.Background())
}

// ctlSetMode 切换模式：rule（规则）/ global（全局）/ direct（直连）。
// 2b 步骤 ⑤：改调当前在用的核心（组合适配器透传给前端热改，引擎只记模式）。
func (a *App) ctlSetMode(mode string) error {
	return a.currentCore().SetMode(context.Background(), coreapi.Mode(mode))
}

func formatBytes(n int64) string {
	switch {
	case n >= 1<<30:
		return fmt.Sprintf("%.2f GB", float64(n)/float64(1<<30))
	case n >= 1<<20:
		return fmt.Sprintf("%.2f MB", float64(n)/float64(1<<20))
	case n >= 1<<10:
		return fmt.Sprintf("%.1f KB", float64(n)/float64(1<<10))
	default:
		return fmt.Sprintf("%d B", n)
	}
}

func formatTime(unix int64) string {
	if unix <= 0 {
		return "—"
	}
	return time.Unix(unix, 0).Format("2006-01-02 15:04")
}

// ---- Web 界面与 API ----

//go:embed ui.html
var uiHTML []byte

func serveUI(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	_, _ = w.Write(uiHTML)
}

func writeJSON(w http.ResponseWriter, v interface{}) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	_ = json.NewEncoder(w).Encode(v)
}

func apiStatus(w http.ResponseWriter, r *http.Request) {
	app.mu.Lock()
	defer app.mu.Unlock()
	// 当前节点直接读本机状态：每次切节点（手动、自动切备、订阅导入）
	// 都会同步更新 state.SelectedNode，与核心 PROXY 组的选择一致；
	// 原来每秒调一次 ctlProxiesLocked() 拉全量 /proxies 再只取 now，
	// 白白多一次控制器往返 + 整份 JSON 解析。SelectedNode 为空时
	// （如核心被外部改过）再回落到控制器现查。未运行时 now 保持 ""，
	// 界面显示 "—"，与原来一致。
	now := ""
	if app.running {
		now = app.state.SelectedNode
		if now == "" {
			// 注意：这里已持 app.mu，必须调 ctlProxiesLocked（不重拿锁）；
			// 调 ctlProxies() 会经 currentCore() 再拿一次 mu 而死锁。
			if _, n, err := app.ctlProxiesLocked(); err == nil {
				now = n
			}
		}
	}
	tUp, tDown := app.todayTraffic()
	mUp, mDown := app.monthTraffic()
	aUp, aDown := app.todayAppTraffic()
	amUp, amDown := app.monthAppTraffic()
	alertOn, mUsed, mQuota, alertPct := app.trafficAlertInfo()
	coreVer := app.state.CoreVersion
	if coreVer == "" {
		coreVer = currentCoreVersion
	}
	theme := app.state.Theme
	if theme == "" {
		theme = "auto"
	}
	writeJSON(w, map[string]interface{}{
		"running":             app.running,
		"current":             now,
		"up":                  formatBytes(app.trafficUp),
		"down":                formatBytes(app.trafficDn),
		"speedUp":             formatBytes(app.speedUp) + "/s",
		"speedDown":           formatBytes(app.speedDn) + "/s",
		"today_up":            formatBytes(tUp),
		"today_down":          formatBytes(tDown),
		"month_up":            formatBytes(mUp),
		"month_down":          formatBytes(mDown),
		"today_app_up":        formatBytes(aUp),
		"today_app_down":      formatBytes(aDown),
		"month_app_up":        formatBytes(amUp),
		"month_app_down":      formatBytes(amDown),
		"net_blocked":         app.netBlocked,
		"hasSub":              app.state.SubscriptionURL != "" || app.state.Aggregated,
		"subURL":              app.state.SubscriptionURL,
		"aggregated":          app.state.Aggregated,
		"sub_count":           len(app.state.Subscriptions),
		"kill_switch":         app.state.KillSwitch,
		"usage_stats_enabled": app.state.UsageStatsEnabled,
		"kill_dead":           app.killDead,
		"nodeCount":           len(app.proxies),
		"error":               app.lastErr,
		"core":                "mihomo v1.19.36",
		"mode":                app.state.Mode,
		// 2b 步骤 ③：核心选择（默认核心 / 自研核；引擎接入在第 5 步之前仍是默认核心）
		"core_choice":          normalizeCoreChoice(app.state.CoreChoice),
		"autoUpdateHours":      app.state.AutoUpdateHours,
		"updateOnStart":        app.state.UpdateOnStart,
		"lastUpdated":          formatTime(app.state.LastUpdatedAt),
		"lastUpdatedUnix":      app.state.LastUpdatedAt,
		"tun":                  app.state.TunEnabled,
		"is_admin":             isAdmin(),
		"geo_ok":               !app.geoFallback,
		"geo_msg":              app.geoMsg,
		"traffic_alert":        alertOn,
		"traffic_month_used":   formatBytes(mUsed),
		"traffic_quota":        formatBytes(mQuota),
		"traffic_alert_pct":    alertPct,
		"core_version":         coreVer,
		"core_update_latest":   app.state.CoreUpdateLatest,
		"core_update_checked":  formatTime(app.state.CoreUpdateCheckedAt),
		"app_version":          "v" + appVersion,
		"app_update_latest":    app.state.AppUpdateLatest,
		"app_update_available": app.state.AppUpdateLatest != "" && compareVersions(app.state.AppUpdateLatest, appVersion) > 0,
		"app_update_checked":   formatTime(app.state.AppUpdateCheckedAt),
		"autostart":            app.state.Autostart,
		"autostart_supported":  autostartSupported(),
		"theme":                theme,
		"sched_enabled":        app.state.SchedEnabled,
		"sched_on":             app.state.SchedOn,
		"sched_off":            app.state.SchedOff,
		"sound_off":            app.state.SoundOff,
		"ads_block_off":        app.state.AdsBlockOff,
		"friend_alert_off":     app.state.FriendAlertOff,
		"game_mode":            app.state.GameMode,
		"failover_from":        app.state.FailoverFrom,
		// v2.3.5：保活与性能（O5/O2/O1）+ 外观（B1/B2/B7/B8）
		"crashed_last":        app.crashedLast,
		"proxy_recovered":     app.proxyRecovered,
		"proxy_recovered_msg": app.proxyRecoveredMsg,
		"startup_ms":          app.startupMs,
		"mem_mb":              appMemMB(),
		"mcp_enabled":         app.state.MCPEnabled,
		"mcp_token_enabled":   app.state.MCPTokenEnabled,
		// v2.8.0：apiStatus 已持 app.mu，调不拿锁的版本（调 nodeExitJSON 会自锁死）。
		"node_exit": app.nodeExitJSONLocked(),
		// v2.9.0：节点名 → 节点 ID（界面按 ID 查探针缓存用）。
		"node_pool_ids": app.nodePoolLocked().allNameToID(),
		"scene_preset":  app.state.ScenePreset,
		"proxy_mode":    app.state.ProxyMode,
		"chain_count":   len(app.state.Chains),
		"game_prompt":   app.gamePrompt,
		"skin":          app.state.Skin,
		"icon_variant":  app.state.IconVariant,
		"font_size":     app.state.FontSize,
		"switch_anim":   app.state.SwitchAnim,
		"liquid_glass":  app.state.LiquidGlass,
		"dark_auto_sun": app.state.DarkAutoSun,
		"onboarded":     app.state.Onboarded,
		"dark_now":      app.darkNowLocked(),
	})
}

func apiSubscription(w http.ResponseWriter, r *http.Request) {
	var req struct {
		URL string `json:"url"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.URL == "" {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "请填写订阅链接"})
		return
	}
	count, warn, err := app.doImportSubscription(req.URL)
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	resp := map[string]interface{}{"ok": true, "count": count}
	if warn != "" {
		resp["warning"] = warn
	}
	writeJSON(w, resp)
}

func apiRefresh(w http.ResponseWriter, r *http.Request) {
	if app.state.SubscriptionURL == "" {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "还没有订阅链接"})
		return
	}
	if err := app.refreshSubscription(); err != nil {
		app.lastErr = err.Error()
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	app.lastErr = ""
	writeJSON(w, map[string]interface{}{"ok": true, "count": len(app.proxies)})
}

func apiProxies(w http.ResponseWriter, r *http.Request) {
	if !app.running {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "代理未开启"})
		return
	}
	all, now, err := app.ctlProxies()
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	// 2b 步骤 ③：节点列表带适用性（自研核模式下置灰不适用节点）与原因。
	eligible, reasons := nodeEligibility(app.proxyMaps)
	// v2.8.0：节点列表附带出口探针缓存（国家 · 运营商）。
	// v2.9.0：探针缓存的键是节点 ID，顺手带一份名字 → ID 映射给界面查。
	writeJSON(w, map[string]interface{}{"ok": true, "proxies": app.orderProxies(all), "current": now, "types": proxyTypes(app.proxyMaps), "core_choice": normalizeCoreChoice(app.state.CoreChoice), "eligible": eligible, "ineligible_reason": reasons, "node_exit": app.nodeExitJSON(), "node_pool_ids": app.nodePoolLocked().allNameToID()})
}

func apiSelect(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Name string `json:"name"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Name == "" {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "没有选中节点"})
		return
	}
	app.noteManualAction() // v2.9.0：手动选节点，Wi-Fi 场景 10 分钟内不自动动
	if err := app.selectNode(req.Name); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true})
}

func apiPower(w http.ResponseWriter, r *http.Request) {
	var req struct {
		On bool `json:"on"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	app.noteManualAction() // v2.9.0：手动开关，Wi-Fi 场景 10 分钟内不自动动
	app.mu.Lock()
	wasRunning := app.running
	app.mu.Unlock()
	if req.On {
		warn, err := app.powerOnWithFallback()
		if err != nil {
			app.lastErr = err.Error()
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		app.lastErr = ""
		// 只在用户主动点开关、且状态真变了时播开音（启动自动恢复等不走这里）
		if !wasRunning {
			app.playToggleSound(true)
		}
		resp := map[string]interface{}{"ok": true}
		if warn != "" {
			resp["warning"] = warn
		}
		writeJSON(w, resp)
		return
	}
	app.powerOff()
	// 只在用户主动点开关、且状态真变了时播关音
	if wasRunning {
		app.playToggleSound(false)
	}
	app.lastErr = ""
	writeJSON(w, map[string]interface{}{"ok": true})
}

// apiMode 切换规则/全局/直连
func apiMode(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Mode string `json:"mode"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	switch req.Mode {
	case "rule", "global", "direct":
	default:
		writeJSON(w, map[string]interface{}{"ok": false, "error": "模式只能是 rule、global 或 direct"})
		return
	}
	app.noteManualAction() // v2.9.0：手动切模式，Wi-Fi 场景 10 分钟内不自动动
	app.mu.Lock()
	app.state.Mode = req.Mode
	app.mu.Unlock()
	app.saveState()
	// 模式切换要重写配置并重启核心（不只是调控制器改 mode）：
	// 全局/直连模式下配置里不写地理库规则、地理库文件也会删掉，核心重启后才真的不占那份内存；
	// 反过来切回懒人规则时也要重写配置、把地理库规则写回去，不然核心会在规则模式下只剩兜底规则。
	if err := app.rewriteAndRestart(); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true, "mode": req.Mode})
}

// measureAllDelays 并发测全部节点的延迟（/api/delay 与游戏加速共用）。
// 每测完一个节点就把结果记进稳定性记录（B1）。整体上限 30 秒，超时没回的记 -1。
func (a *App) measureAllDelays() (delays map[string]int, methods map[string]string, reasons map[string]string) {
	return a.measureAllDelaysForce(false)
}

// measureAllDelaysForce：并发测全部节点的延迟。
// v2.3.4（B10 测速并发自适应）：信号量限制并发数，默认 8；上一批失败率高
// （超时/不通多）就减半（最少 2），全通且快就加到 16，网差时不卡死。
// v2.3.4（O8 测速缓存）：force=false 时 60 秒内测过的节点直接用缓存值，
// 不重复测；手动点“测速”与定时自动测速走 force=true，拿新鲜结果。
func (a *App) measureAllDelaysForce(force bool) (delays map[string]int, methods map[string]string, reasons map[string]string) {
	names := append(append([]string{}, a.proxies...), autoGroupName)
	type res struct {
		name string
		d    delayResult
	}
	batch := &delayBatch{}
	ch := make(chan res, len(names))
	workers := a.delayWorkerCount()
	sem := make(chan struct{}, workers)
	for _, n := range names {
		go func(n string) {
			sem <- struct{}{}
			defer func() { <-sem }()
			ch <- res{n, a.delayNodeCached(n, batch, !force)}
		}(n)
	}
	delays = map[string]int{}
	methods = map[string]string{}
	reasons = map[string]string{}
	failed := 0
	timeout := time.After(30 * time.Second)
	for i := 0; i < len(names); i++ {
		select {
		case d := <-ch:
			delays[d.name] = d.d.MS
			if d.d.MS < 0 {
				failed++
			}
			if d.d.Method != "" {
				methods[d.name] = d.d.Method
			}
			if d.d.Reason != "" {
				reasons[d.name] = d.d.Reason
			}
			a.recordStability(d.name, d.d.MS)
		case <-timeout:
			for _, n := range names {
				if _, ok := delays[n]; !ok {
					delays[n] = -1
					reasons[n] = "超时"
					failed++
					a.recordStability(n, -1)
				}
			}
			a.adjustDelayWorkers(len(names), failed)
			return delays, methods, reasons
		}
	}
	a.adjustDelayWorkers(len(names), failed)
	return delays, methods, reasons
}

// delayWorkerCount：当前测速并发数（2~16，默认 8）。
func (a *App) delayWorkerCount() int {
	a.delayWorkersMu.Lock()
	defer a.delayWorkersMu.Unlock()
	if a.delayWorkers < 2 {
		a.delayWorkers = 2
	}
	if a.delayWorkers > 16 {
		a.delayWorkers = 16
	}
	return a.delayWorkers
}

// adjustDelayWorkers：按上一批失败率调并发（纯逻辑抽出来给单测用的是
// adjustWorkersFor；这里只负责加锁写回）。
func (a *App) adjustDelayWorkers(total, failed int) {
	a.delayWorkersMu.Lock()
	defer a.delayWorkersMu.Unlock()
	a.delayWorkers = adjustWorkersFor(a.delayWorkers, total, failed)
}

// adjustWorkersFor：失败率 >30% 减半（最少 2），0 失败则 +2（最多 16），
// 其余不动。网好多线程并行，网差自动减少线程。
func adjustWorkersFor(cur, total, failed int) int {
	if total <= 0 {
		return cur
	}
	if failed*10 > total*3 { // 失败率 >30%
		cur /= 2
		if cur < 2 {
			return 2
		}
		return cur
	}
	if failed == 0 {
		cur += 2
		if cur > 16 {
			return 16
		}
		return cur
	}
	return cur
}

// apiDelay 并发测全部节点的延迟。返回 delays（毫秒，失败记 -1，兼容旧版）、
// methods（每个节点用的方法 CONNECT/TCP/ICMP）、reasons（失败原因，见 delay.go）。
// CONNECT 方式要核心在跑；TCP/ICMP/自动方式开关没开也能测（直连节点服务器）。
func apiDelay(w http.ResponseWriter, r *http.Request) {
	method := normalizeDelayMethod(app.state.DelayMethod)
	if !app.running && method == delayMethodConnect {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "代理未开启"})
		return
	}
	// v2.3.4（O8）：?force=1 强制重测（界面“测速”按钮用它）；默认走 60 秒缓存。
	force := r.URL.Query().Get("force") == "1"
	delays, methods, reasons := app.measureAllDelaysForce(force)
	writeJSON(w, map[string]interface{}{"ok": true, "delays": delays, "methods": methods, "reasons": reasons})
}

// apiSettings 自动更新订阅的设置：GET 读取，POST 保存
func apiSettings(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		defer app.mu.Unlock()
		writeJSON(w, map[string]interface{}{
			"ok":                 true,
			"auto_update_hours":  app.state.AutoUpdateHours,
			"update_on_start":    app.state.UpdateOnStart,
			"last_updated":       formatTime(app.state.LastUpdatedAt),
			"traffic_quota_gb":   app.state.TrafficQuotaGB,
			"traffic_alert_pct":  app.state.TrafficAlertPct,
			"traffic_alert_off":  app.state.TrafficAlertOff,
			"sched_enabled":      app.state.SchedEnabled,
			"sched_on":           app.state.SchedOn,
			"sched_off":          app.state.SchedOff,
			"theme":              app.state.Theme,
			"language":           normalizeLanguage(app.state.Language),
			"language_effective": effectiveLanguageLocked(app.state.Language),
			// 2b 步骤 ③：核心选择（默认核心 / 自研核）+ 当前节点不适用时的提示
			"core_choice":      normalizeCoreChoice(app.state.CoreChoice),
			"core_choice_note": app.coreChoiceNoteLocked(),
			"sound_off":        app.state.SoundOff,
			"ads_block_off":    app.state.AdsBlockOff,
			"friend_alert_off": app.state.FriendAlertOff,
			"delay_method":     normalizeDelayMethod(app.state.DelayMethod),
			"delay_url":        app.state.DelayURL,
			// v2.3.4 新增设置（回显给界面）
			"skin":                  app.state.Skin,
			"icon_variant":          app.state.IconVariant,
			"font_size":             app.state.FontSize,
			"switch_anim":           app.state.SwitchAnim,
			"liquid_glass":          app.state.LiquidGlass,
			"dark_auto_sun":         app.state.DarkAutoSun,
			"latitude":              app.state.Latitude,
			"longitude":             app.state.Longitude,
			"onboarded":             app.state.Onboarded,
			"auto_speed_enabled":    app.state.AutoSpeedEnabled,
			"auto_speed_minutes":    app.state.AutoSpeedMinutes,
			"auto_speed_switch":     app.state.AutoSpeedSwitch,
			"geo_auto_update":       app.state.GeoAutoUpdate,
			"geo_updated_at":        formatTime(app.state.GeoUpdatedAt),
			"webdav_url":            app.state.WebDAVURL,
			"webdav_user":           app.state.WebDAVUser,
			"webdav_configured":     app.state.WebDAVPassEnc != "",
			"cloud_sync_on":         app.state.CloudSyncOn,
			"time_node_rules":       app.state.TimeNodeRules,
			"dns_enabled":           app.state.DNSEnabled,
			"dns_mode":              app.state.DNSMode,
			"dns_servers":           app.state.DNSServers,
			"latency_alert_enabled": app.state.LatencyAlertEnabled,
			"latency_alert_ms":      app.state.LatencyAlertMs,
			"proxy_groups":          app.state.ProxyGroups,
			// v2.3.5 追加设置（回显给界面）
			"mcp_enabled":            app.state.MCPEnabled,
			"mcp_token_enabled":      app.state.MCPTokenEnabled,
			"mcp_token":              app.state.MCPToken,
			"traffic_switch_enabled": app.state.TrafficSwitchEnabled,
			"traffic_switch_mb":      app.state.TrafficSwitchMB,
			"node_dns_on_switch":     app.state.NodeDNSOnSwitch,
			"scene_preset":           app.state.ScenePreset,
			"webrtc_block":           app.state.WebRTCBlock,
			"tz_align":               app.state.TZAlign,
			"netwatch_enabled":       app.state.NetWatchEnabled,
			"game_watch_enabled":     app.state.GameWatchEnabled,
			"geo_source":             app.state.GeoSource,
			"geo_lite":               app.state.GeoLite,
			"proxy_mode":             app.state.ProxyMode,
			// v2.3.7 第 9 项 MITM（回显给界面；开关走 /api/mitm）
			"mitm_enabled":      app.state.MitmEnabled,
			"mitm_ca_installed": app.state.MitmCAInstalled,
			// v2.3.7 第 8 项 Tailscale（回显给界面；登录走 /api/mesh）
			"mesh_hostname":            app.state.MeshHostname,
			"mesh_ephemeral":           app.state.MeshEphemeral,
			"mesh_exit_node":           app.state.MeshExitNode,
			"mesh_accept_routes":       app.state.MeshAcceptRoutes,
			"mesh_advertise_exit_node": app.state.MeshAdvertiseExitNode,
			// v2.9.0：关闭窗口行为（tray 藏托盘继续跑 / quit 关窗口即退出 / ask 每次问）
			"close_behavior": normalizeCloseBehavior(app.state.CloseBehavior),
		})
		return
	}
	var req struct {
		AutoUpdateHours *int    `json:"auto_update_hours"`
		UpdateOnStart   *bool   `json:"update_on_start"`
		TrafficQuotaGB  *int    `json:"traffic_quota_gb"`
		TrafficAlertPct *int    `json:"traffic_alert_pct"`
		TrafficAlertOff *bool   `json:"traffic_alert_off"`
		SchedEnabled    *bool   `json:"sched_enabled"`
		SchedOn         string  `json:"sched_on"`
		SchedOff        string  `json:"sched_off"`
		Theme           string  `json:"theme"`
		Language        string  `json:"language"`
		SoundOff        *bool   `json:"sound_off"`
		AdsBlockOff     *bool   `json:"ads_block_off"`
		FriendAlertOff  *bool   `json:"friend_alert_off"`
		DelayMethod     *string `json:"delay_method"`
		DelayURL        *string `json:"delay_url"`
		// 2b 步骤 ③：核心选择（mihomo 默认核心 / jc-core 自研核）
		CoreChoice *string `json:"core_choice"`
		// v2.3.4 新增设置
		Skin                *string        `json:"skin"`
		IconVariant         *string        `json:"icon_variant"`
		FontSize            *string        `json:"font_size"`
		SwitchAnim          *string        `json:"switch_anim"`
		LiquidGlass         *bool          `json:"liquid_glass"`
		DarkAutoSun         *bool          `json:"dark_auto_sun"`
		Latitude            *float64       `json:"latitude"`
		Longitude           *float64       `json:"longitude"`
		Onboarded           *bool          `json:"onboarded"`
		AutoSpeedEnabled    *bool          `json:"auto_speed_enabled"`
		AutoSpeedMinutes    *int           `json:"auto_speed_minutes"`
		AutoSpeedSwitch     *bool          `json:"auto_speed_switch"`
		GeoAutoUpdate       *bool          `json:"geo_auto_update"`
		WebDAVURL           *string        `json:"webdav_url"`
		WebDAVUser          *string        `json:"webdav_user"`
		CloudSyncOn         *bool          `json:"cloud_sync_on"`
		TimeNodeRules       []TimeNodeRule `json:"time_node_rules"`
		DNSEnabled          *bool          `json:"dns_enabled"`
		DNSMode             *string        `json:"dns_mode"`
		DNSServers          []string       `json:"dns_servers"`
		LatencyAlertEnabled *bool          `json:"latency_alert_enabled"`
		LatencyAlertMs      *int           `json:"latency_alert_ms"`
		// v2.3.5 追加设置
		MCPEnabled *bool `json:"mcp_enabled"`
		// v2.8.0：MCP token 鉴权开关与重新生成
		MCPTokenEnabled      *bool `json:"mcp_token_enabled"`
		MCPTokenRegen        *bool `json:"mcp_token_regen"`
		TrafficSwitchEnabled *bool `json:"traffic_switch_enabled"`
		TrafficSwitchMB      *int  `json:"traffic_switch_mb"`
		NodeDNSOnSwitch      *bool `json:"node_dns_on_switch"`
		// v2.9.0：关闭窗口行为
		CloseBehavior *string `json:"close_behavior"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	// 局部保存（只发几个开关）不能把没发的字段清零：指针字段，没传就不动
	if req.AutoUpdateHours != nil {
		switch *req.AutoUpdateHours {
		case 0, 6, 12, 24:
		default:
			writeJSON(w, map[string]interface{}{"ok": false, "error": "更新间隔只能是 0（关闭）、6、12、24 小时"})
			return
		}
	}
	if req.TrafficQuotaGB != nil && (*req.TrafficQuotaGB < 1 || *req.TrafficQuotaGB > 100000) {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "月流量配额请填 1–100000 GB"})
		return
	}
	if req.TrafficAlertPct != nil && (*req.TrafficAlertPct < 1 || *req.TrafficAlertPct > 100) {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "提醒阈值请填 1–100%"})
		return
	}
	if req.SchedEnabled != nil && *req.SchedEnabled {
		if _, ok := parseHHMM(req.SchedOn); !ok {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "定时开启时间格式不对（应为 08:00 这种）"})
			return
		}
		if _, ok := parseHHMM(req.SchedOff); !ok {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "定时关闭时间格式不对（应为 23:00 这种）"})
			return
		}
	}
	if req.Theme != "" {
		switch req.Theme {
		case "auto", "light", "dark":
		default:
			writeJSON(w, map[string]interface{}{"ok": false, "error": "主题只能是 auto/light/dark"})
			return
		}
	}
	if req.DelayMethod != nil {
		switch *req.DelayMethod {
		case delayMethodAuto, delayMethodConnect, delayMethodTCP, delayMethodICMP, delayMethodHTTP:
			// "http" 是旧值，normalize 时并到 connect，照认
		default:
			writeJSON(w, map[string]interface{}{"ok": false, "error": "测速方式只能是 auto、tcp、icmp 或 connect"})
			return
		}
	}
	if req.DelayURL != nil && *req.DelayURL != "" {
		if err := validDelayURL(*req.DelayURL); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "测速地址不对：" + err.Error()})
			return
		}
	}
	// 2b 步骤 ③：核心选择只认两档
	if req.CoreChoice != nil {
		switch *req.CoreChoice {
		case CoreChoiceMihomo, CoreChoiceJcCore:
		default:
			writeJSON(w, map[string]interface{}{"ok": false, "error": "核心选择只能是默认核心或自研核"})
			return
		}
	}
	// v2.3.4 新增设置校验
	if req.Skin != nil {
		switch *req.Skin {
		case "", "blue", "pink", "green", "purple":
		default:
			writeJSON(w, map[string]interface{}{"ok": false, "error": "主题换肤只能是清新蓝、樱花粉、墨绿、暗夜紫"})
			return
		}
	}
	if req.IconVariant != nil {
		switch *req.IconVariant {
		case "", "blue", "pink", "green", "purple", "orange":
		default:
			writeJSON(w, map[string]interface{}{"ok": false, "error": "图标只能是蓝、粉、绿、紫、橙"})
			return
		}
	}
	if req.FontSize != nil {
		switch *req.FontSize {
		case "", "small", "medium", "large":
		default:
			writeJSON(w, map[string]interface{}{"ok": false, "error": "字号只能是小、中、大"})
			return
		}
	}
	if req.SwitchAnim != nil {
		switch *req.SwitchAnim {
		case "", "halo", "scale", "ripple", "none":
		default:
			writeJSON(w, map[string]interface{}{"ok": false, "error": "开关动画只能是光晕、缩放、涟漪、无"})
			return
		}
	}
	if req.AutoSpeedMinutes != nil && (*req.AutoSpeedMinutes < 0 || *req.AutoSpeedMinutes > 1440) {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "自动测速间隔请填 0–1440 分钟"})
		return
	}
	if req.LatencyAlertMs != nil && (*req.LatencyAlertMs < 50 || *req.LatencyAlertMs > 10000) {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "延迟提醒阈值请填 50–10000 毫秒"})
		return
	}
	if req.Latitude != nil && (*req.Latitude < -90 || *req.Latitude > 90) {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "纬度请填 -90 到 90"})
		return
	}
	if req.Longitude != nil && (*req.Longitude < -180 || *req.Longitude > 180) {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "经度请填 -180 到 180"})
		return
	}
	if req.DNSMode != nil {
		switch *req.DNSMode {
		case "", "plain", "doh", "dot":
		default:
			writeJSON(w, map[string]interface{}{"ok": false, "error": "DNS 模式只能是普通、DoH、DoT"})
			return
		}
	}
	dnsChanged := false
	if req.DNSServers != nil {
		for _, s := range req.DNSServers {
			if err := validDNSServer(s); err != nil {
				writeJSON(w, map[string]interface{}{"ok": false, "error": "DNS 服务器不对：" + err.Error()})
				return
			}
		}
	}
	if req.TimeNodeRules != nil {
		for _, r := range req.TimeNodeRules {
			if err := validTimeNodeRule(r, app.proxies); err != nil {
				writeJSON(w, map[string]interface{}{"ok": false, "error": "按时间换节点规则不对：" + err.Error()})
				return
			}
		}
	}
	if req.WebDAVURL != nil && *req.WebDAVURL != "" {
		if err := validWebDAVURL(*req.WebDAVURL); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "WebDAV 地址不对：" + err.Error()})
			return
		}
	}
	app.mu.Lock()
	adsChanged := req.AdsBlockOff != nil && *req.AdsBlockOff != app.state.AdsBlockOff
	modeIsRule := app.state.Mode == modeRule
	if req.AutoUpdateHours != nil {
		app.state.AutoUpdateHours = *req.AutoUpdateHours
	}
	if req.UpdateOnStart != nil {
		app.state.UpdateOnStart = *req.UpdateOnStart
	}
	if req.TrafficQuotaGB != nil {
		app.state.TrafficQuotaGB = *req.TrafficQuotaGB
	}
	if req.TrafficAlertPct != nil {
		app.state.TrafficAlertPct = *req.TrafficAlertPct
	}
	if req.TrafficAlertOff != nil {
		app.state.TrafficAlertOff = *req.TrafficAlertOff
	}
	if req.SchedEnabled != nil {
		app.state.SchedEnabled = *req.SchedEnabled
	}
	if req.SchedOn != "" {
		app.state.SchedOn = req.SchedOn
	}
	if req.SchedOff != "" {
		app.state.SchedOff = req.SchedOff
	}
	if req.Theme != "" {
		app.state.Theme = req.Theme
	}
	// v2.3.7：语言五档（system/zh/en/ja/es），非法值 normalize 回跟随系统
	if req.Language != "" {
		app.state.Language = normalizeLanguage(req.Language)
	}
	if req.SoundOff != nil {
		app.state.SoundOff = *req.SoundOff
	}
	if req.AdsBlockOff != nil {
		app.state.AdsBlockOff = *req.AdsBlockOff
	}
	if req.FriendAlertOff != nil {
		app.state.FriendAlertOff = *req.FriendAlertOff
	}
	// 测速方式/地址也是指针：没传不动；地址传空字符串 = 恢复默认。
	if req.DelayMethod != nil {
		app.state.DelayMethod = *req.DelayMethod
	}
	if req.DelayURL != nil {
		app.state.DelayURL = *req.DelayURL
	}
	// v2.3.4 新增设置写入（DNS 变了要重写配置重启核心，见下面 dnsChanged 处理）
	if req.Skin != nil {
		app.state.Skin = *req.Skin
	}
	if req.IconVariant != nil {
		app.state.IconVariant = *req.IconVariant
	}
	if req.FontSize != nil {
		app.state.FontSize = *req.FontSize
	}
	if req.SwitchAnim != nil {
		app.state.SwitchAnim = *req.SwitchAnim
	}
	if req.LiquidGlass != nil {
		app.state.LiquidGlass = *req.LiquidGlass
	}
	if req.DarkAutoSun != nil {
		app.state.DarkAutoSun = *req.DarkAutoSun
	}
	if req.Latitude != nil {
		app.state.Latitude = *req.Latitude
	}
	if req.Longitude != nil {
		app.state.Longitude = *req.Longitude
	}
	if req.Onboarded != nil {
		app.state.Onboarded = *req.Onboarded
	}
	if req.AutoSpeedEnabled != nil {
		app.state.AutoSpeedEnabled = *req.AutoSpeedEnabled
	}
	if req.AutoSpeedMinutes != nil {
		app.state.AutoSpeedMinutes = *req.AutoSpeedMinutes
	}
	if req.AutoSpeedSwitch != nil {
		app.state.AutoSpeedSwitch = *req.AutoSpeedSwitch
	}
	if req.GeoAutoUpdate != nil {
		app.state.GeoAutoUpdate = *req.GeoAutoUpdate
	}
	if req.WebDAVURL != nil {
		app.state.WebDAVURL = *req.WebDAVURL
	}
	if req.WebDAVUser != nil {
		app.state.WebDAVUser = *req.WebDAVUser
	}
	if req.CloudSyncOn != nil {
		app.state.CloudSyncOn = *req.CloudSyncOn
	}
	if req.TimeNodeRules != nil {
		app.state.TimeNodeRules = req.TimeNodeRules
	}
	if req.DNSEnabled != nil {
		if *req.DNSEnabled != app.state.DNSEnabled {
			dnsChanged = true
		}
		app.state.DNSEnabled = *req.DNSEnabled
	}
	if req.DNSMode != nil {
		app.state.DNSMode = *req.DNSMode
	}
	if req.DNSServers != nil {
		if strings.Join(req.DNSServers, ",") != strings.Join(app.state.DNSServers, ",") {
			dnsChanged = true
		}
		app.state.DNSServers = req.DNSServers
	}
	if req.LatencyAlertEnabled != nil {
		app.state.LatencyAlertEnabled = *req.LatencyAlertEnabled
	}
	if req.LatencyAlertMs != nil {
		app.state.LatencyAlertMs = *req.LatencyAlertMs
	}
	// v2.3.5 追加设置写入
	if req.MCPEnabled != nil {
		app.state.MCPEnabled = *req.MCPEnabled
	}
	// v2.8.0：MCP token 鉴权开关；重新生成时换一把新 token
	if req.MCPTokenEnabled != nil {
		app.state.MCPTokenEnabled = *req.MCPTokenEnabled
		if *req.MCPTokenEnabled && app.state.MCPToken == "" {
			app.state.MCPToken = generateMCPToken()
		}
	}
	if req.MCPTokenRegen != nil && *req.MCPTokenRegen {
		app.state.MCPToken = generateMCPToken()
	}
	if req.TrafficSwitchEnabled != nil {
		app.state.TrafficSwitchEnabled = *req.TrafficSwitchEnabled
	}
	if req.TrafficSwitchMB != nil {
		if *req.TrafficSwitchMB < 0 || *req.TrafficSwitchMB > 100000 {
			app.mu.Unlock()
			writeJSON(w, map[string]interface{}{"ok": false, "error": "流量阈值请填 0–100000 MB"})
			return
		}
		app.state.TrafficSwitchMB = *req.TrafficSwitchMB
	}
	if req.NodeDNSOnSwitch != nil {
		app.state.NodeDNSOnSwitch = *req.NodeDNSOnSwitch
	}
	// v2.9.0：关闭窗口行为（tray 藏托盘继续跑 / quit 关窗口即退出 / ask 每次问）。
	if req.CloseBehavior != nil {
		app.state.CloseBehavior = normalizeCloseBehavior(*req.CloseBehavior)
	}
	// 2b 步骤 ③：核心选择（只记下来；当前节点不适用时只提示、不切换，
	// 引擎仍是默认核心——自研核接入在第 5 步）。
	if req.CoreChoice != nil {
		app.state.CoreChoice = normalizeCoreChoice(*req.CoreChoice)
	}
	// 保存后立刻算一次提示（持锁时算；响应里带回去，界面不用再拉一次）。
	coreChoiceNote := app.coreChoiceNoteLocked()
	app.mu.Unlock()
	app.saveState()
	// 自定义 DNS 变了：要重写配置并重启核心才生效（和广告拦截开关同一套路）
	if dnsChanged {
		if err := app.rewriteAndRestart(); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "设置已保存，但重写配置失败: " + err.Error()})
			return
		}
	}
	// 广告拦截开关变了：懒人规则下要重写配置并重启核心才生效（其他模式下规则被核心忽略）
	if adsChanged && modeIsRule {
		if err := app.rewriteAndRestart(); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "设置已保存，但重写配置失败: " + err.Error()})
			return
		}
	}
	resp := map[string]interface{}{"ok": true}
	if coreChoiceNote != "" {
		resp["core_choice_note"] = coreChoiceNote
	}
	writeJSON(w, resp)
}

// apiTun 开关 TUN 模式：开 TUN 时走虚拟网卡抓全部流量，不再改系统代理；
// 关 TUN 时恢复成改系统代理的方式。切换要重启核心才能生效。
func apiTun(w http.ResponseWriter, r *http.Request) {
	var req struct {
		On bool `json:"on"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	if req.On && !isAdmin() {
		// 没管理员权限：先把“想开 TUN”存下来，再用 runas 提权重启自身；
		// 新进程启动时按保存的状态自动恢复并开启 TUN。UAC 会弹出来由用户点“是”确认，
		// 绝不绕过 UAC，也不静默提权。
		app.mu.Lock()
		app.state.TunEnabled = true
		app.mu.Unlock()
		app.saveState()
		if err := relaunchElevated("--elevated-tun", fmt.Sprintf("--parent-pid=%d", os.Getpid())); err != nil {
			// 提权失败（用户在 UAC 点了“否”等）：撤回意图，提示还能手动右键提权
			logger.Printf("请求管理员权限失败: %v", err)
			app.mu.Lock()
			app.state.TunEnabled = false
			app.mu.Unlock()
			app.saveState()
			writeJSON(w, map[string]interface{}{"ok": false, "error": "没有拿到管理员权限（" + err.Error() + "）：也可以先退出，再右键 JCGO.exe 选择“以管理员身份运行”，然后再开启 TUN。"})
			return
		}
		logger.Println("已请求管理员权限，旧进程即将退出，由新进程接管")
		go func() {
			time.Sleep(600 * time.Millisecond)
			app.powerOff()
			os.Exit(0)
		}()
		writeJSON(w, map[string]interface{}{"ok": true, "tun": true, "relaunching": true})
		return
	}
	app.mu.Lock()
	app.state.TunEnabled = req.On
	proxyMaps := app.proxyMaps
	proxyNames := app.proxies
	app.mu.Unlock()
	app.saveState()
	// 重写核心配置（tun 段随开关变化）
	if len(proxyMaps) > 0 {
		if err := app.writeCoreConfig(proxyMaps, proxyNames); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "写配置失败: " + err.Error()})
			return
		}
	}
	if app.running {
		app.powerOff()
		warn, err := app.powerOnWithFallback()
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		if warn != "" {
			writeJSON(w, map[string]interface{}{"ok": false, "error": warn + "（已自动切回系统代理模式）"})
			return
		}
	}
	writeJSON(w, map[string]interface{}{"ok": true, "tun": req.On})
}

func apiQuit(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, map[string]interface{}{"ok": true})
	go func() {
		time.Sleep(300 * time.Millisecond)
		app.meshStop() // v2.3.7 第 8 项：退出时杀掉 Tailscale helper 子进程
		app.powerOff()
		// 干净退出：删崩溃标记（v2.3.4 保活），否则下次启动会误报“上次异常退出”
		_ = os.Remove(filepath.Join(app.dataDir, "running.flag"))
		os.Exit(0)
	}()
}
