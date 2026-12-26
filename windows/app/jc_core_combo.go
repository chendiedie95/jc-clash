// jc_core_combo.go：自研核组合适配器（2b 第 5 步，DESIGN.md §5.2）。
//
// JcCoreCombo 不是独立引擎，是“mihomo 前端 + jc-core 出站”的组合：
//   - Start：先起 jc-core 引擎（SOCKS5 入口），再把磁盘上的 config.yaml 里
//     选中节点换成指向该入口的 socks5 条目，最后起 mihomo 前端；
//   - 数据面：流量先经过 mihomo 前端（TUN、规则、DNS、控制器都不动），
//     再经 socks5 条目进 jc-core 出站；测速、流量、连接记录全部走前端，
//     口径与默认核心模式一致；
//   - SelectNode：只在引擎内原子切换出站目标，不调前端 SelectNode
//     （前端的 PROXY 组选择恒定为那个 socks5 条目）；切到“自动选择”
//     或不适用节点时返回 ErrNodeNotEligible，调用方按 §6.4 走重启回落；
//   - Stop：先停前端、再停引擎（顺序不能反）；
//   - jcSocksPort：组合在跑时才非零，writeCoreConfig 凭它在重写配置时
//     做同样的 socks5 替换（订阅更新等重写路径）；停了就清零。
//
// 工厂（App.activeCore）：核心选择是自研核、且当前选中节点是具体适用
// 节点时返回组合，否则返回默认核心（§6.4 启动时回落，设置值不变）。
// 运行中实际用的核心记在 App.runningCore 里，powerOff 停的就是它，
// 不按设置重新算（避免中途改了设置就把在跑的引擎停错）。
package main

import (
	"context"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"time"

	"gopkg.in/yaml.v3"

	"miniclash/coreapi"
)

// appCore：App 侧当前用的核心（mihomo 前端与组合适配器都满足）。
// Proxies 不在 coreapi.Core 接口里（读控制器节点组是前端的能力），
// 这里单列，ctlProxies 经它走当前核心。
type appCore interface {
	coreapi.Core
	Proxies(ctx context.Context) (all []string, now string, err error)
}

// JcCoreCombo：组合适配器。engine 是第 4 步的同进程引擎（JcCore），
// front 是 mihomo 前端（MihomoCore）。测试可注入假 front（见
// jc_core_combo_test.go 的 fakeCore），engine 始终用真实引擎
// （只起本机回环监听，不拨真实服务器）。
type JcCoreCombo struct {
	app    *App
	engine *JcCore
	front  appCore
}

// NewJcCoreCombo 新建组合适配器（生产用：引擎新建，前端用 App 的 MihomoCore）。
func NewJcCoreCombo(app *App) *JcCoreCombo {
	return &JcCoreCombo{app: app, engine: NewJcCore(), front: app.core()}
}

// jcCombo 返回 App 绑定的组合适配器（懒创建；&App{...} 直接构造也能用）。
func (a *App) jcCombo() *JcCoreCombo {
	a.jcOnce.Do(func() { a.jcInst = NewJcCoreCombo(a) })
	return a.jcInst
}

var _ coreapi.Core = (*JcCoreCombo)(nil)
var _ appCore = (*JcCoreCombo)(nil)

func (c *JcCoreCombo) Name() string    { return "jc-core" }
func (c *JcCoreCombo) Version() string { return c.engine.Version() }

// Capabilities：组合的能力自述。模式由前端热改（Windows 前端
// HotSetMode=true），其余与引擎一致；Connections/Traffic/Logs 的
// 主来源是前端（见下面各方法）。
func (c *JcCoreCombo) Capabilities() coreapi.Capabilities {
	return coreapi.Capabilities{
		OutboundOnly:   true,
		Protocols:      []string{"vless"},
		SeamlessSwitch: true,
		DelayViaCore:   true,
		Traffic:        true,
		Connections:    true,
		Logs:           true,
		HotSetMode:     true,
	}
}

// Verify：引擎与前端各验一遍。
func (c *JcCoreCombo) Verify(ctx context.Context) error {
	if err := c.engine.Verify(ctx); err != nil {
		return err
	}
	return c.front.Verify(ctx)
}

// State：两段状态合成（DESIGN.md §5.2）：都 RUNNING 才是 RUNNING；
// 任一 STARTING/STOPPING 就报那个中间态。
// 注意：front.State 内部拿 a.mu，调用方不得在持 a.mu 时调本方法。
func (c *JcCoreCombo) State() coreapi.State {
	es, fs := c.engine.State(), c.front.State()
	if es == coreapi.StateRunning && fs == coreapi.StateRunning {
		return coreapi.StateRunning
	}
	if es == coreapi.StateStarting || fs == coreapi.StateStarting {
		return coreapi.StateStarting
	}
	if es == coreapi.StateStopping || fs == coreapi.StateStopping {
		return coreapi.StateStopping
	}
	return coreapi.StateIdle
}

// jcPort：引擎 SOCKS5 入口端口（未启动返回 0）。
func (c *JcCoreCombo) jcPort() int {
	addr := c.engine.SocksAddr()
	if addr == "" {
		return 0
	}
	_, portStr, err := net.SplitHostPort(addr)
	if err != nil {
		return 0
	}
	port, _ := strconv.Atoi(portStr)
	return port
}

// Start：起引擎 → 重写 config.yaml（选中节点换成 socks5 条目）→ 起前端。
// 引擎已在跑时只换出站目标（ApplyConfig），不重起监听。
// 任何一步失败都收尾：前端起不来就停引擎、清 jcSocksPort，不留半截状态。
// 调用方（powerOn）持 a.mu，内部不拿锁；只做文件读写与引擎/前端调用。
func (c *JcCoreCombo) Start(ctx context.Context, cfg coreapi.CoreConfig) error {
	a := c.app
	if c.engine.State() == coreapi.StateRunning {
		if err := c.engine.ApplyConfig(ctx, cfg); err != nil {
			return err
		}
	} else {
		if err := c.engine.Start(ctx, cfg); err != nil {
			return err
		}
	}
	port := c.jcPort()
	if port <= 0 {
		_ = c.engine.Stop(ctx)
		return fmt.Errorf("自研核启动失败：SOCKS5 入口没起来")
	}
	// 重写磁盘上的 config.yaml：选中节点换成 socks5 条目（其余不动）。
	// 敏感参数（uuid/公钥/short-id）只走结构化通道进引擎，不进配置文件。
	cfgPath := filepath.Join(a.coreWorkDir(), "config.yaml")
	if data, err := os.ReadFile(cfgPath); err == nil {
		if replaced, err := replaceSelectedInConfigYAML(data, cfg.SelectedNode, port); err == nil {
			if err := checkSocks5Entry(replaced, cfg.SelectedNode, port); err == nil {
				_ = os.WriteFile(cfgPath, replaced, 0600)
			}
		}
	}
	a.jcSocksPort = port
	if err := c.front.Start(ctx, cfg); err != nil {
		a.jcSocksPort = 0
		_ = c.engine.Stop(ctx)
		return err
	}
	return nil
}

// Stop：先停前端、再停引擎（顺序不能反：先断流量入口，再停出站）。
// 幂等；清 jcSocksPort。
func (c *JcCoreCombo) Stop(ctx context.Context) error {
	frontErr := c.front.Stop(ctx)
	engErr := c.engine.Stop(ctx)
	c.app.jcSocksPort = 0
	if frontErr != nil {
		return frontErr
	}
	return engErr
}

// ApplyConfig：引擎先换出站目标；RawYAML 非空时把里面的选中节点也
// 换成 socks5 条目再交给前端写盘；为空时前端按现有逻辑重生成整份
// 配置（writeCoreConfig，jcSocksPort 在跑时替换生效）。不替调用方
// 决定重启时机（在跑时调用方按老规矩重启生效）。
func (c *JcCoreCombo) ApplyConfig(ctx context.Context, cfg coreapi.CoreConfig) error {
	if err := c.engine.ApplyConfig(ctx, cfg); err != nil {
		return err
	}
	if cfg.RawYAML != "" {
		if port := c.jcPort(); port > 0 {
			if replaced, err := replaceSelectedInConfigYAML([]byte(cfg.RawYAML), cfg.SelectedNode, port); err == nil {
				cfg.RawYAML = string(replaced)
			}
		}
	}
	return c.front.ApplyConfig(ctx, cfg)
}

// Validate：引擎与前端各验一遍（前端验的是换成 socks5 条目后的配置）。
func (c *JcCoreCombo) Validate(ctx context.Context, cfg coreapi.CoreConfig) error {
	if err := c.engine.Validate(ctx, cfg); err != nil {
		return err
	}
	if cfg.RawYAML != "" {
		if port := c.jcPort(); port > 0 {
			if replaced, err := replaceSelectedInConfigYAML([]byte(cfg.RawYAML), cfg.SelectedNode, port); err == nil {
				cfg.RawYAML = string(replaced)
			}
		}
	}
	return c.front.Validate(ctx, cfg)
}

// SelectNode：不断流切换——只在引擎内原子切换出站目标，不调前端
// SelectNode（前端的 PROXY 组选择恒定为那个 socks5 条目）。
// “自动选择”与不适用节点不是本方法的职责：返回 ErrNodeNotEligible，
// 调用方按 §6.4 走重启回落（启动时工厂按新节点重新选核心，设置值不变）。
func (c *JcCoreCombo) SelectNode(ctx context.Context, name string) error {
	if name == autoGroupName {
		return fmt.Errorf("%w: 自动选择走重启切换", coreapi.ErrNodeNotEligible)
	}
	return c.engine.SelectNode(ctx, name)
}

// SetMode：模式由前端执行（Windows 前端真热改），引擎只记下模式。
func (c *JcCoreCombo) SetMode(ctx context.Context, mode coreapi.Mode) error {
	if err := c.front.SetMode(ctx, mode); err != nil {
		return err
	}
	return c.engine.SetMode(ctx, mode)
}

// TestDelay：经核心测速走前端控制器 /delay（流量经 socks5 条目 →
// 引擎 → 目标节点，全程真实；失败原因分类与默认核心一致）。
func (c *JcCoreCombo) TestDelay(ctx context.Context, nodeName string, testURL string, timeout time.Duration) (coreapi.DelayResult, error) {
	return c.front.TestDelay(ctx, nodeName, testURL, timeout)
}

// NodeEndpoint：先问引擎（节点表里有），没有再问前端。
func (c *JcCoreCombo) NodeEndpoint(ctx context.Context, nodeName string) (server string, port int, proto string, err error) {
	if server, port, proto, err := c.engine.NodeEndpoint(ctx, nodeName); err == nil {
		return server, port, proto, nil
	}
	return c.front.NodeEndpoint(ctx, nodeName)
}

// Traffic：前端的累计值（App 侧日/月统计继续用前端口径，与默认核心
// 模式一致；引擎自己的累计只用于诊断，不换口径）。
func (c *JcCoreCombo) Traffic(ctx context.Context) (coreapi.TrafficSnapshot, error) {
	return c.front.Traffic(ctx)
}

// Connections：前端的连接快照（连接记录的主来源）；引擎快照只给
// 对账与诊断，不在这里合并。
func (c *JcCoreCombo) Connections(ctx context.Context) ([]coreapi.Connection, error) {
	return c.front.Connections(ctx)
}

// Logs：引擎日志 + 前端日志按时间合并；两边都拿不到才报不支持。
func (c *JcCoreCombo) Logs(ctx context.Context, n int, level string) ([]coreapi.LogEvent, error) {
	frontLogs, frontErr := c.front.Logs(ctx, n, level)
	engLogs, engErr := c.engine.Logs(ctx, n, level)
	if frontErr != nil && engErr != nil {
		return nil, coreapi.ErrNotSupported
	}
	merged := append(append([]coreapi.LogEvent{}, frontLogs...), engLogs...)
	sort.SliceStable(merged, func(i, j int) bool { return merged[i].At.Before(merged[j].At) })
	if n > 0 && len(merged) > n {
		merged = merged[len(merged)-n:]
	}
	return merged, nil
}

// Proxies：读前端控制器当前节点组。
func (c *JcCoreCombo) Proxies(ctx context.Context) (all []string, now string, err error) {
	return c.front.Proxies(ctx)
}

// ---- 工厂：按 core_choice + 当前选中节点选核心（DESIGN.md §6.4） ----

// activeCoreLocked：调用方持 a.mu 时用的工厂（powerOn/powerOff 内）。
// 核心选择是自研核、且当前选中节点是具体适用节点时返回组合，
// 否则返回默认核心（启动时回落，设置值保持“自研核”不变）。
func (a *App) activeCoreLocked() appCore {
	if normalizeCoreChoice(a.state.CoreChoice) == CoreChoiceJcCore && a.selectedNodeEligibleLocked() {
		return a.jcCombo()
	}
	return a.core()
}

// activeCore：没持锁的调用方用的工厂（内部拿一次 a.mu 读状态）。
func (a *App) activeCore() appCore {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.activeCoreLocked()
}

// currentCoreLocked：调用方已持 a.mu 时用的 currentCore（apiStatus 内）。
// 与 currentCore() 同体，只是不拿锁——sync.Mutex 不可重入，持锁方调
// currentCore() 会死锁（2026-12-26 test-core-update.sh 复现：
// /api/status 一调就卡住，之后所有接口都无响应）。
func (a *App) currentCoreLocked() appCore {
	if a.running && a.runningCore != nil {
		return a.runningCore
	}
	return a.activeCoreLocked()
}

// currentCore：当前在用的核心——在跑就用 powerOn 时记下的 runningCore，
// 没跑就按设置重新算（测速/连接记录等在停机时也调得到，行为与之前一致）。
func (a *App) currentCore() appCore {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.currentCoreLocked()
}

// nodeEligibleByNameLocked：某节点名是否适用自研核（调用方持 a.mu）。
func (a *App) nodeEligibleByNameLocked(name string) bool {
	if name == "" || name == autoGroupName {
		return false
	}
	for _, p := range a.proxyMaps {
		m, ok := p.(map[string]interface{})
		if !ok {
			continue
		}
		if n, _ := m["name"].(string); n == name {
			return IsJcCoreEligible(m)
		}
	}
	return false
}

// ---- socks5 替换（DESIGN.md §5.4，敏感参数不进配置文件） ----

// socks5ProxyEntry：指向 jc-core SOCKS5 入口的 mihomo 节点条目。
// 只有名字、类型、回环地址与端口——没有 uuid/公钥/short-id。
func socks5ProxyEntry(name string, port int) map[string]interface{} {
	return map[string]interface{}{
		"name":   name,
		"type":   "socks5",
		"server": "127.0.0.1",
		"port":   port,
	}
}

// replaceSelectedWithSocks5：把节点表里选中节点换成 socks5 条目
// （按名匹配，只换一条；没命中、端口非法时原样返回）。
// 输入不改动（命中的那条复制后替换），其余节点原样。
func replaceSelectedWithSocks5(proxies []interface{}, selected string, port int) []interface{} {
	if port <= 0 || port > 65535 || selected == "" {
		return proxies
	}
	out := make([]interface{}, len(proxies))
	copy(out, proxies)
	for i, p := range proxies {
		m, ok := p.(map[string]interface{})
		if !ok {
			continue
		}
		if name, _ := m["name"].(string); name == selected {
			out[i] = socks5ProxyEntry(name, port)
			break
		}
	}
	return out
}

// replaceSelectedInConfigYAML：整份 config.yaml 文本里的选中节点换成
// socks5 条目（组合启动时重写磁盘配置用；其余顶层键、策略组、规则、
// DNS 都不动）。解析失败返回错误，调用方保留原文件、不写坏配置。
func replaceSelectedInConfigYAML(data []byte, selected string, port int) ([]byte, error) {
	var cfg map[string]interface{}
	if err := yaml.Unmarshal(data, &cfg); err != nil {
		return nil, err
	}
	proxies, _ := cfg["proxies"].([]interface{})
	cfg["proxies"] = replaceSelectedWithSocks5(proxies, selected, port)
	return yaml.Marshal(cfg)
}

// checkSocks5Entry：替换后的 YAML 里选中节点确实是 socks5 条目、
// 端口一致（写盘前的最后一道检查；不过就保留原文件、不写）。
func checkSocks5Entry(data []byte, selected string, port int) error {
	var cfg map[string]interface{}
	if err := yaml.Unmarshal(data, &cfg); err != nil {
		return err
	}
	proxies, _ := cfg["proxies"].([]interface{})
	for _, p := range proxies {
		m, ok := p.(map[string]interface{})
		if !ok {
			continue
		}
		if name, _ := m["name"].(string); name == selected {
			if t, _ := m["type"].(string); t != "socks5" {
				return fmt.Errorf("替换后节点 %q 类型不是 socks5", selected)
			}
			if s, _ := m["server"].(string); s != "127.0.0.1" {
				return fmt.Errorf("替换后节点 %q 不是回环地址", selected)
			}
			pn, ok := proxyPortOf(m["port"])
			if !ok || pn != port {
				return fmt.Errorf("替换后节点 %q 端口不对", selected)
			}
			return nil
		}
	}
	return fmt.Errorf("替换后找不到节点 %q", selected)
}
