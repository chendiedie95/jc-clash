// Package tailscale 把 Tailscale 客户端（tsnet）嵌进 JCGo：代理 + Mesh
// 组网 + exit node 打包在一起。
//
// 设计要点（对照 FlClash 的 mesh.login/logout/status/watch/ping）：
//   - mihomo 核心本身没有 Tailscale，本包是独立的 tsnet 节点，与核心
//     并行跑：mihomo 继续管代理，tsnet 只管 tailnet 内的连通；
//   - 状态绝不造假：Connected 只在 control 回报 BackendState == "Running"
//     且拿到 Tailscale IP 时才为 true；没登录就是“需要登录”，
//     不存在“假装连上”；
//   - 登录需要用户去浏览器拿 auth key（Tailscale 后台生成）或开授权
//     链接。沙箱里没有账号、做不了真登录：没 key 又没旧状态时 Start
//     直接报 ErrAuthKeyRequired，不会静默挂起等授权；
//   - auth key 只放内存与 tsnet 状态文件，任何日志输出前都会把 key
//     替换成 [auth-key 已隐藏]，测试里有断言。
//
// 体积注意（见 README.md）：tailscale.com 是个大依赖，链接后会让
// Windows exe 明显变大；实测数字见本包 README 的“体积代价”一节。
package tailscale

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync"

	"tailscale.com/client/local"
	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/tailcfg"
	"tailscale.com/tsnet"
)

// ErrAuthKeyRequired：没给 auth key、本地也没有旧登录状态。
// 用户要去 Tailscale 后台（https://login.tailscale.com/admin/settings/keys）
// 生成一个 auth key（建议用可复用、带 tag 的 key），或在界面点“登录”
// 开 control 给的授权链接。
var ErrAuthKeyRequired = errors.New("Tailscale 需要登录：没有 auth key，本地也没有旧登录状态。请在 Tailscale 后台生成一个 auth key 后填入，或点“登录”去浏览器开授权链接")

// ErrNotStarted：节点还没启动。
var ErrNotStarted = errors.New("Tailscale 节点还没启动")

// ErrNotConnected：节点还没连上 tailnet。
var ErrNotConnected = errors.New("Tailscale 还没连上：请先登录并等状态变成已连接")

// Config 是节点的配置。
type Config struct {
	// Dir 是 tsnet 状态目录（存 tailscaled.state）。空则默认
	// os.UserConfigDir/JCGo/tailscale。
	Dir string
	// Hostname 是在 tailnet 里显示的名字。空则默认 jcgo-windows。
	Hostname string
	// AuthKey 是一次性 auth key。已登录过的机器（状态文件还在）可以
	// 不填；新机器必须填。只放内存与状态文件，不记日志。
	AuthKey string
	// ControlURL 是自建 control plane（如 Headscale）的地址；用官方
	// Tailscale 时留空。
	ControlURL string
	// Ephemeral 为 true 时节点是临时的：退出即从 tailnet 注销。
	Ephemeral bool
	// AcceptRoutes 为 true 时接受 tailnet 里其他节点宣告的子网路由。
	AcceptRoutes bool
	// AdvertiseExitNode 为 true 时本机也当出口节点（需 tailnet 管理员批准）。
	AdvertiseExitNode bool
	// ExitNode 是启动后要用的出口节点（名字、MagicDNS 全名、IP 或节点 ID），
	// 空表示不用出口节点。
	ExitNode string
	// ExitNodeAllowLANAccess 为 true 时走出口节点仍可访问本地局域网。
	ExitNodeAllowLAN bool
}

// Validate 校验配置（不碰网络）。
func (c Config) Validate() error {
	if c.Hostname != "" {
		for _, r := range c.Hostname {
			if !(r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || r == '-' || r == '.') {
				return fmt.Errorf("主机名 %q 含非法字符（只允许字母、数字、-、.）", c.Hostname)
			}
		}
	}
	if c.ControlURL != "" && !strings.HasPrefix(c.ControlURL, "http://") && !strings.HasPrefix(c.ControlURL, "https://") {
		return fmt.Errorf("control 地址 %q 须以 http:// 或 https:// 开头", c.ControlURL)
	}
	if strings.Contains(c.AuthKey, " ") || strings.Contains(c.AuthKey, "\n") {
		return errors.New("auth key 里不应有空格或换行（是不是多复制了空白？）")
	}
	return nil
}

func (c Config) effectiveDir() string {
	if c.Dir != "" {
		return c.Dir
	}
	base, err := os.UserConfigDir()
	if err != nil || base == "" {
		base = "."
	}
	return filepath.Join(base, "JCGo", "tailscale")
}

func (c Config) effectiveHostname() string {
	if c.Hostname != "" {
		return c.Hostname
	}
	return "jcgo-windows"
}

// stateFileExists 判断状态目录里有没有旧登录状态。
func stateFileExists(dir string) bool {
	fi, err := os.Stat(filepath.Join(dir, "tailscaled.state"))
	return err == nil && fi.Size() > 0
}

// Peer 是 tailnet 里的一个节点。
type Peer struct {
	ID         string
	Name       string // 主机名
	DNSName    string // MagicDNS 全名（带尾点）
	IP         string
	Online     bool
	IsExitNode bool
}

// Status 是节点状态。Connected 的判定见包注释：只有 control 回报
// Running 且拿到 Tailscale IP 才为 true，绝不凭“启动了”就报已连接。
type Status struct {
	Connected      bool
	State          string // 未启动 / 需要登录 / 启动中 / 已连接 / 已停止 / 出错
	BackendState   string // control 回报的原始状态
	SelfIP         string
	Hostname       string
	Tailnet        string
	DNSSuffix      string
	ExitNode       string
	ExitNodeOnline bool
	Peers          []Peer
	AuthURL        string // 需要登录时 control 给的授权链接
	Error          string // 最近一次错误（无则为空）
}

func notStartedStatus() Status {
	return Status{Connected: false, State: "未启动", BackendState: "NoState"}
}

// Node 是一个内嵌的 Tailscale 节点。
type Node struct {
	cfg Config

	mu      sync.Mutex
	srv     *tsnet.Server
	started bool
	closed  bool

	logMu sync.Mutex
	logs  strings.Builder // 经脱敏的 tsnet 日志（auth key 已替换）
}

func (n *Node) logf(format string, args ...any) {
	msg := fmt.Sprintf(format, args...)
	if n.cfg.AuthKey != "" {
		msg = strings.ReplaceAll(msg, n.cfg.AuthKey, "[auth-key 已隐藏]")
	}
	n.logMu.Lock()
	defer n.logMu.Unlock()
	if n.logs.Len() > 64<<10 {
		n.logs.Reset()
	}
	n.logs.WriteString(msg)
	n.logs.WriteString("\n")
}

// LogText 返回脱敏后的 tsnet 日志（auth key 已替换成占位符）。
func (n *Node) LogText() string {
	n.logMu.Lock()
	defer n.logMu.Unlock()
	return n.logs.String()
}

// New 建一个节点（不启动）。
func New(cfg Config) *Node {
	return &Node{cfg: cfg}
}

// Start 启动节点并等它连上 tailnet。
//   - 没 auth key 又没旧状态：直接报 ErrAuthKeyRequired，不挂起；
//   - 有 key 或旧状态：调 tsnet Up，ctx 超时或失败即返回错误。
func (n *Node) Start(ctx context.Context) error {
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.started {
		return nil
	}
	if n.closed {
		return errors.New("节点已关闭，不能重用")
	}
	if err := n.cfg.Validate(); err != nil {
		return err
	}
	dir := n.cfg.effectiveDir()
	if n.cfg.AuthKey == "" && !stateFileExists(dir) {
		return ErrAuthKeyRequired
	}
	srv := &tsnet.Server{
		Dir:        dir,
		Hostname:   n.cfg.effectiveHostname(),
		AuthKey:    n.cfg.AuthKey,
		ControlURL: n.cfg.ControlURL,
		Ephemeral:  n.cfg.Ephemeral,
		UserLogf:   n.logf,
		Logf:       func(string, ...any) {}, // 后端详细日志丢弃，不落盘
	}
	st, err := srv.Up(ctx)
	if err != nil {
		return fmt.Errorf("Tailscale 启动失败：%w", err)
	}
	n.srv = srv
	n.started = true
	// 启动参数里的 exit node：连上后再设。
	if n.cfg.ExitNode != "" {
		if err := n.setExitNodeLocked(ctx, n.cfg.ExitNode, n.cfg.ExitNodeAllowLAN); err != nil {
			n.logf("启动时设置出口节点失败：%v", err)
		}
	}
	_ = st
	return nil
}

// localClient 取 LocalAPI 客户端（未启动时报错）。
func (n *Node) localClient() (*local.Client, error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	if !n.started || n.srv == nil {
		return nil, ErrNotStarted
	}
	return n.srv.LocalClient()
}

// Status 查当前状态。未启动时直接回“未启动”，不碰网络；
// 已启动时问 LocalAPI，Connected 只按 Running + 有 IP 判定。
func (n *Node) Status(ctx context.Context) Status {
	lc, err := n.localClient()
	if err != nil {
		return notStartedStatus()
	}
	st, err := lc.Status(ctx)
	if err != nil {
		return Status{Connected: false, State: "出错", Error: err.Error()}
	}
	return fromIPNStatus(st)
}

func fromIPNStatus(st *ipnstate.Status) Status {
	s := Status{
		BackendState: st.BackendState,
		AuthURL:      st.AuthURL,
	}
	switch st.BackendState {
	case "Running":
		// 还要有 IP 才算真连上。
		if len(st.TailscaleIPs) > 0 {
			s.Connected = true
			s.State = "已连接"
		} else {
			s.State = "启动中"
		}
	case "NeedsLogin", "NeedsMachineAuth":
		s.State = "需要登录"
	case "Starting":
		s.State = "启动中"
	case "Stopped":
		s.State = "已停止"
	case "NoState":
		s.State = "未启动"
	default:
		s.State = "出错"
		s.Error = "未知的后端状态：" + st.BackendState
	}
	if len(st.TailscaleIPs) > 0 {
		s.SelfIP = st.TailscaleIPs[0].String()
	}
	if st.Self != nil {
		s.Hostname = st.Self.HostName
	}
	if st.CurrentTailnet != nil {
		s.Tailnet = st.CurrentTailnet.Name
		s.DNSSuffix = st.CurrentTailnet.MagicDNSSuffix
	}
	if st.ExitNodeStatus != nil {
		for _, ip := range st.ExitNodeStatus.TailscaleIPs {
			s.ExitNode = ip.Addr().String()
		}
		s.ExitNodeOnline = st.ExitNodeStatus.Online
	}
	for _, ps := range st.Peer {
		ip := ""
		if len(ps.TailscaleIPs) > 0 {
			ip = ps.TailscaleIPs[0].String()
		}
		s.Peers = append(s.Peers, Peer{
			ID:         string(ps.ID),
			Name:       ps.HostName,
			DNSName:    strings.TrimSuffix(ps.DNSName, "."),
			IP:         ip,
			Online:     ps.Online,
			IsExitNode: ps.ExitNode,
		})
	}
	return s
}

// SetExitNode 设出口节点。target 可以是节点名、MagicDNS 全名、
// Tailscale IP 或节点 ID；空串表示清掉出口节点。
// 节点必须已连上，否则报 ErrNotConnected。
func (n *Node) SetExitNode(ctx context.Context, target string, allowLAN bool) error {
	n.mu.Lock()
	defer n.mu.Unlock()
	if !n.started {
		return ErrNotStarted
	}
	return n.setExitNodeLocked(ctx, target, allowLAN)
}

func (n *Node) setExitNodeLocked(ctx context.Context, target string, allowLAN bool) error {
	lc, err := n.srv.LocalClient()
	if err != nil {
		return err
	}
	if target == "" {
		_, err := lc.EditPrefs(ctx, &ipn.MaskedPrefs{
			Prefs: ipn.Prefs{ExitNodeID: "", ExitNodeIP: netip.Addr{}, ExitNodeAllowLANAccess: allowLAN},
			ExitNodeIDSet: true, ExitNodeIPSet: true,
			ExitNodeAllowLANAccessSet: true,
		})
		return err
	}
	st, err := lc.Status(ctx)
	if err != nil {
		return fmt.Errorf("查 tailnet 状态失败：%w", err)
	}
	if st.BackendState != "Running" || len(st.TailscaleIPs) == 0 {
		return ErrNotConnected
	}
	// 按名字 / MagicDNS / IP 找节点。
	target = strings.TrimSuffix(strings.ToLower(strings.TrimSpace(target)), ".")
	for _, ps := range st.Peer {
		dns := strings.ToLower(strings.TrimSuffix(ps.DNSName, "."))
		name := strings.ToLower(ps.HostName)
		ip := ""
		if len(ps.TailscaleIPs) > 0 {
			ip = strings.ToLower(ps.TailscaleIPs[0].String())
		}
		if target == dns || target == name || target == ip || target == strings.ToLower(string(ps.ID)) {
			mp := &ipn.MaskedPrefs{
				Prefs: ipn.Prefs{ExitNodeID: ps.ID, ExitNodeAllowLANAccess: allowLAN},
				ExitNodeIDSet: true,
				ExitNodeAllowLANAccessSet: true,
			}
			if _, err := lc.EditPrefs(ctx, mp); err != nil {
				return fmt.Errorf("设置出口节点失败：%w", err)
			}
			return nil
		}
	}
	// 没在 peers 里找到：可能是个 IP 形式的出口节点，直接按 IP 设。
	if ip, err := netip.ParseAddr(target); err == nil {
		mp := &ipn.MaskedPrefs{
			Prefs: ipn.Prefs{ExitNodeIP: ip, ExitNodeAllowLANAccess: allowLAN},
			ExitNodeIPSet: true,
			ExitNodeAllowLANAccessSet: true,
		}
		if _, err := lc.EditPrefs(ctx, mp); err != nil {
			return fmt.Errorf("设置出口节点失败：%w", err)
		}
		return nil
	}
	return fmt.Errorf("tailnet 里找不到出口节点 %q（请用节点名、MagicDNS 全名或 IP）", target)
}

// ClearExitNode 清掉出口节点（恢复直连）。
func (n *Node) ClearExitNode(ctx context.Context) error {
	return n.SetExitNode(ctx, "", false)
}

// Logout 登出 tailnet（清掉本地登录状态；临时节点还会从 tailnet 注销）。
func (n *Node) Logout(ctx context.Context) error {
	lc, err := n.localClient()
	if err != nil {
		return err
	}
	if err := lc.Logout(ctx); err != nil {
		return fmt.Errorf("登出失败：%w", err)
	}
	return nil
}

// Ping 测到 tailnet 里某节点的延迟（毫秒）。target 可以是名字、
// MagicDNS 全名或 IP。节点必须已连上。
func (n *Node) Ping(ctx context.Context, target string) (float64, error) {
	lc, err := n.localClient()
	if err != nil {
		return 0, err
	}
	st, err := lc.Status(ctx)
	if err != nil {
		return 0, fmt.Errorf("查 tailnet 状态失败：%w", err)
	}
	if st.BackendState != "Running" || len(st.TailscaleIPs) == 0 {
		return 0, ErrNotConnected
	}
	target = strings.TrimSuffix(strings.ToLower(strings.TrimSpace(target)), ".")
	var ip netip.Addr
	if parsed, err := netip.ParseAddr(target); err == nil {
		ip = parsed
	} else {
		for _, ps := range st.Peer {
			dns := strings.ToLower(strings.TrimSuffix(ps.DNSName, "."))
			if target == dns || target == strings.ToLower(ps.HostName) {
				if len(ps.TailscaleIPs) > 0 {
					ip = ps.TailscaleIPs[0]
				}
				break
			}
		}
		if !ip.IsValid() {
			return 0, fmt.Errorf("tailnet 里找不到节点 %q", target)
		}
	}
	res, err := lc.Ping(ctx, ip, tailcfg.PingDisco)
	if err != nil {
		return 0, fmt.Errorf("ping 失败：%w", err)
	}
	if res.Err != "" {
		return 0, fmt.Errorf("ping 失败：%s", res.Err)
	}
	return res.LatencySeconds * 1000, nil
}

// LookupIP 用 tailnet DNS 查一个名字（如某个节点的 MagicDNS 全名）。
// 节点必须已连上。
func (n *Node) LookupIP(ctx context.Context, host string) ([]netip.Addr, error) {
	n.mu.Lock()
	srv := n.srv
	started := n.started
	n.mu.Unlock()
	if !started || srv == nil {
		return nil, ErrNotStarted
	}
	addrs, err := srv.LookupIP(ctx, "ip", host)
	if err != nil {
		return nil, fmt.Errorf("tailnet DNS 查询 %q 失败：%w", host, err)
	}
	return addrs, nil
}

// DialContext 经 tailnet 拨号（给需要走 Mesh 的出站用，
// 如访问 tailnet 内服务；普通代理流量不走这里）。
func (n *Node) DialContext(ctx context.Context, network, address string) (net.Conn, error) {
	n.mu.Lock()
	srv := n.srv
	started := n.started
	n.mu.Unlock()
	if !started || srv == nil {
		return nil, ErrNotStarted
	}
	return srv.Dial(ctx, network, address)
}

// Close 关掉节点。
func (n *Node) Close() error {
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.srv == nil {
		return nil
	}
	n.closed = true
	n.started = false
	return n.srv.Close()
}

// HasLoginState 供界面判断：本地有没有旧登录状态（有就可以无 key 启动）。
func HasLoginState(dir string) bool {
	if dir == "" {
		c := Config{}
		dir = c.effectiveDir()
	}
	return stateFileExists(dir)
}

// StateDir 返回默认状态目录（界面展示/清理用）。
func StateDir() string {
	c := Config{}
	return c.effectiveDir()
}
