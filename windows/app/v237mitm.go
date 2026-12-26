// ================= v2.3.7 第 9 项：MITM 集成（Windows 端） =================
//
// 把 app/mitm（独立模块 miniclash/mitm，纯标准库）接进主 app。
// 接线按 ~/workspace/v237-tailscale-mitm/INTEGRATION.md §3，
// 有两处按主 app 实际情况调整（见下），不要按文档示意照抄：
//
//   1. Engine 没有 NewEngine 构造器，实际写法是
//      &mitm.Engine{Manager: mgr}（见 mitm/rewrite_test.go）。
//   2. MITM 启动失败不让 powerOn 失败：MITM 是可选附加功能，
//      CA 没装、端口被占时只记 mitmErr、记日志、界面 /api/mitm 报
//      清楚，代理本身照常开。文档示意里的 `return err` 会让用户
//      开了 MITM 开关没装 CA 时整个代理都开不起来，本末倒置。
//
// 启动条件（包内已强制，proxy.go Start）：
//   核心在跑 + 设置里 MitmEnabled + CA 文件在位 + 用户已确认装进
//   系统信任列表（MitmCAInstalled，用户自己点确认，程序绝不静默
//   装根证书；装完要自己在设置里点“我已安装”，只是个用户确认标记）。
//   缺一个都不启动、不拦截、不断网。
//
// 流量引入（总协调定）：
//   - 系统代理模式：MITM 启动后把系统代理从 mihomo 混合端口切到
//     MITM 代理（127.0.0.1:18081）；MITM 停了、核心还在跑时切回
//     混合端口；核心停了按原来的 PrevProxy 恢复（powerOff 不动）。
//   - TUN 模式：MITM 代理照常启动监听，但 TUN 抓的流量不经过它，
//     状态里如实写 tun_routed=false，界面提示“需在规则里加 MITM
//     出站才生效”（这一步没做，见诚实缺口）。
// 上行出口：MITM 代理的 UpstreamDial 经核心 SOCKS5（socks5DialTCP，
// 127.0.0.1:mixPort），MITM 后的流量继续走代理、不直连、不环路。
//
// 模块持久化：dataDir/mitm/modules.json（名字 + 内容 + 启用状态），
// 启动时读回；CA 在 dataDir/mitm/ca-cert.pem + ca-key.pem（0600）。
// 隐私：MITM 只做用户自己导入的模块规则；日志只记计数与主机名，
// 不记 URL 查询串、不记请求体/响应体；抓到的内容只留本机，没有
// 任何上传路径；绝不给软件埋后门监视别人。
package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"

	"miniclash/mitm"
)

// mitmListenAddr：MITM 本地代理监听地址（避开 7890/9090/18080；
// INTEGRATION.md 示意写的是 18081，但 e2e 里 18081 已被内层测试
// mihomo 占了，改用 18089，生产与测试都不撞）。
const mitmListenAddr = "127.0.0.1:18089"

// mitmModuleFile：模块持久化文件（名字 + 内容 + 启用状态）。
type mitmModuleFile struct {
	Name    string `json:"name"`
	Content string `json:"content"`
	Enabled bool   `json:"enabled"`
}

func (a *App) mitmDir() string        { return filepath.Join(a.dataDir, "mitm") }
func (a *App) mitmModulesPath() string { return filepath.Join(a.mitmDir(), "modules.json") }
func (a *App) mitmCertPath() string    { return filepath.Join(a.mitmDir(), "ca-cert.pem") }

// mitmManagerLocked：取管理器（调用方已持 a.mu；首次用时从
// modules.json 读回模块并恢复启用状态）。
func (a *App) mitmManagerLocked() *mitm.Manager {
	if a.mitmMgr != nil {
		return a.mitmMgr
	}
	mgr := mitm.NewManager()
	if a.mitmModuleContents == nil {
		a.mitmModuleContents = map[string]string{}
	}
	if b, err := os.ReadFile(a.mitmModulesPath()); err == nil {
		var files []mitmModuleFile
		if err := json.Unmarshal(b, &files); err == nil {
			for _, f := range files {
				mgr.Add(f.Name, f.Content)
				a.mitmModuleContents[f.Name] = f.Content
				if !f.Enabled {
					_ = mgr.SetEnabled(f.Name, false)
				}
			}
		}
	}
	a.mitmMgr = mgr
	return mgr
}

// mitmSaveModulesLocked：把当前模块列表写回 modules.json
//（调用方已持 a.mu）。
func (a *App) mitmSaveModulesLocked() {
	mgr := a.mitmMgr
	if mgr == nil {
		return
	}
	enabled := map[string]bool{}
	for _, m := range mgr.EnabledModules() {
		enabled[m.Name] = true
	}
	var files []mitmModuleFile
	for _, name := range mgr.List() {
		mod := mgr.Get(name)
		if mod == nil {
			continue
		}
		// 内容从原始模块取不回来（Module 不存原文）——调用方在 Add 时
		// 已把原文写进内存表 mitmModuleContents；这里只存它。
		files = append(files, mitmModuleFile{Name: name, Content: a.mitmModuleContents[name], Enabled: enabled[name]})
	}
	sort.Slice(files, func(i, j int) bool { return files[i].Name < files[j].Name })
	_ = os.MkdirAll(a.mitmDir(), 0700)
	b, _ := json.Marshal(files)
	_ = os.WriteFile(a.mitmModulesPath(), b, 0600)
}

// mitmUpstreamDial：MITM 代理的上行拨号——经 mihomo 混合端口 SOCKS5
//（socks5DialTCP，无认证），让 MITM 后的流量继续走代理。
func (a *App) mitmUpstreamDial(ctx context.Context, network, addr string) (net.Conn, error) {
	host, portStr, err := net.SplitHostPort(addr)
	if err != nil {
		return nil, fmt.Errorf("MITM 上行地址不对：%s", addr)
	}
	port, err := strconv.Atoi(portStr)
	if err != nil {
		return nil, fmt.Errorf("MITM 上行端口不对：%s", addr)
	}
	_ = ctx // SOCKS5 拨号自带 10 秒超时，不用 ctx
	return socks5DialTCP(fmt.Sprintf("127.0.0.1:%d", a.mixPort), host, port)
}

// mitmApplyLocked：按当前设置启停 MITM 代理（调用方已持 a.mu）。
// 启动失败只记 mitmErr + 日志，绝不让 powerOn 失败。
func (a *App) mitmApplyLocked() {
	want := a.state.MitmEnabled
	if !want || !a.running {
		a.mitmStopLocked()
		return
	}
	if a.mitmProxy != nil {
		return // 已在跑
	}
	ca, err := mitm.LoadCA(a.mitmDir())
	if err != nil || ca == nil {
		a.mitmErr = "MITM 未安装 CA：请先在设置里生成 CA、按指纹核对后安装到系统信任列表，再打开 MITM 开关"
		logger.Println("MITM 未启动：", a.mitmErr)
		return
	}
	if !a.state.MitmCAInstalled {
		a.mitmErr = "CA 已生成但还没装进系统信任列表：请按指纹核对后安装，再在设置里点“我已安装 CA”"
		logger.Println("MITM 未启动：", a.mitmErr)
		return
	}
	mgr := a.mitmManagerLocked()
	a.mitmCA = ca
	p := &mitm.Proxy{
		CA: ca, Engine: &mitm.Engine{Manager: mgr},
		CAInstalled: true, Enabled: true,
		UpstreamDial: a.mitmUpstreamDial, Logger: logger,
	}
	if err := p.Start(mitmListenAddr); err != nil {
		a.mitmErr = "MITM 代理启动失败：" + err.Error()
		logger.Println(a.mitmErr)
		return
	}
	a.mitmProxy = p
	a.mitmErr = ""
	// 系统代理模式：把系统代理切到 MITM 代理，让流量进来；
	// TUN 模式不切（流量走 TUN，MITM 代理收不到，状态里如实写）。
	if !a.state.TunEnabled {
		if err := setSystemProxy(mitmListenAddr); err != nil {
			logger.Printf("MITM 已启动，但系统代理切到 MITM 失败（流量进不来）: %v", err)
			a.mitmErr = "MITM 代理已启动，但系统代理切换失败，流量进不来：" + err.Error()
		} else {
			a.mitmProxySet = true
		}
	}
	logger.Println("MITM 代理已启动：", mitmListenAddr)
}

// mitmStopLocked：停 MITM 代理（调用方已持 a.mu）；核心还在跑时
// 系统代理切回 mihomo 混合端口。
func (a *App) mitmStopLocked() {
	if a.mitmProxy != nil {
		_ = a.mitmProxy.Stop()
		a.mitmProxy = nil
	}
	if a.mitmProxySet {
		a.mitmProxySet = false
		if a.running && !a.state.TunEnabled {
			_ = setSystemProxy(fmt.Sprintf("127.0.0.1:%d", a.mixPort))
		}
	}
	a.mitmErr = ""
}

// mitmStatusLocked：/api/mitm GET 用的状态快照（调用方已持 a.mu）。
func (a *App) mitmStatusLocked() map[string]interface{} {
	mgr := a.mitmManagerLocked()
	enabled := map[string]bool{}
	for _, m := range mgr.EnabledModules() {
		enabled[m.Name] = true
	}
	var modules []map[string]interface{}
	for _, name := range mgr.List() {
		mod := mgr.Get(name)
		if mod == nil {
			continue
		}
		var errs []string
		for _, e := range mod.Errors {
			errs = append(errs, e.Error())
		}
		modules = append(modules, map[string]interface{}{
			"name": name, "enabled": enabled[name],
			"status": mod.Status(), "errors": errs,
			"hostnames": mod.Hostnames,
			"rules":     len(mod.URLRewrites) + len(mod.HeaderRws) + len(mod.BodyRws) + len(mod.MapLocals),
		})
	}
	sort.Slice(modules, func(i, j int) bool { return modules[i]["name"].(string) < modules[j]["name"].(string) })
	fingerprint := ""
	caExists := false
	if ca, err := mitm.LoadCA(a.mitmDir()); err == nil && ca != nil {
		caExists = true
		fingerprint = ca.Fingerprint()
	}
	var stats interface{}
	running := a.mitmProxy != nil
	addr := ""
	if running {
		addr = a.mitmProxy.Addr()
		stats = a.mitmProxy.Stats()
	}
	return map[string]interface{}{
		"ok": true, "enabled": a.state.MitmEnabled,
		"running": running, "addr": addr, "stats": stats,
		"ca_exists": caExists, "ca_installed": a.state.MitmCAInstalled,
		"fingerprint": fingerprint, "cert_path": a.mitmCertPath(),
		"certutil": "certutil -addstore -user Root \"" + a.mitmCertPath() + "\"",
		"error": a.mitmErr, "tun_mode": a.state.TunEnabled,
		// TUN 模式下 MITM 代理收不到流量（需在规则里加 MITM 出站才生效，未做）
		"proxy_routed": running && !a.state.TunEnabled && a.mitmProxySet,
		"modules": modules,
	}
}

// apiMitm：MITM 设置接口。GET 看状态；POST {action}：
//   generate-ca：生成 CA 存盘（已有 CA 时拒绝，先删再生成）；
//   delete-ca：删 CA 文件 + 清已安装标记（系统信任列表里的要用户自己去证书管理器删）；
//   mark-ca-installed {installed}：用户确认已按指纹核对并装进系统信任列表；
//   set-enabled {enabled}：总开关（核心在跑时立刻启停，否则下次开代理时生效）；
//   add-module {name, content}：导入 Surge/QuanX 模块；
//   set-module {name, enabled}：启用/停用模块（解析失败的不许启用）；
//   remove-module {name}：删除模块。
func apiMitm(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		defer app.mu.Unlock()
		writeJSON(w, app.mitmStatusLocked())
		return
	}
	var req struct {
		Action    string `json:"action"`
		Installed *bool  `json:"installed"`
		Enabled   *bool  `json:"enabled"`
		Name      string `json:"name"`
		Content   string `json:"content"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": app.t("err_param")})
		return
	}
	app.mu.Lock()
	defer app.mu.Unlock()
	fail := func(msg string) {
		writeJSON(w, map[string]interface{}{"ok": false, "error": msg})
	}
	switch req.Action {
	case "generate-ca":
		if _, err := os.Stat(app.mitmCertPath()); err == nil {
			fail("已有 CA：先删除现有 CA 再生成（删了要重新安装）")
			return
		}
		ca, err := mitm.GenerateCA()
		if err != nil {
			fail("生成 CA 失败：" + err.Error())
			return
		}
		if err := ca.Save(app.mitmDir()); err != nil {
			fail("保存 CA 失败：" + err.Error())
			return
		}
		app.state.MitmCAInstalled = false
		app.saveState()
		writeJSON(w, map[string]interface{}{"ok": true, "fingerprint": ca.Fingerprint(), "cert_path": app.mitmCertPath()})
	case "delete-ca":
		app.mitmStopLocked()
		_ = os.Remove(filepath.Join(app.mitmDir(), "ca-cert.pem"))
		_ = os.Remove(filepath.Join(app.mitmDir(), "ca-key.pem"))
		app.state.MitmCAInstalled = false
		app.saveState()
		writeJSON(w, map[string]interface{}{"ok": true, "note": "CA 文件已删；系统信任列表里的证书请自己去证书管理器删除，程序不会静默删系统证书"})
	case "mark-ca-installed":
		if req.Installed == nil {
			fail(app.t("err_param"))
			return
		}
		app.state.MitmCAInstalled = *req.Installed
		app.saveState()
		if *req.Installed {
			app.mitmApplyLocked()
		} else {
			app.mitmStopLocked()
		}
		writeJSON(w, app.mitmStatusLocked())
	case "set-enabled":
		if req.Enabled == nil {
			fail(app.t("err_param"))
			return
		}
		app.state.MitmEnabled = *req.Enabled
		app.saveState()
		app.mitmApplyLocked()
		writeJSON(w, app.mitmStatusLocked())
	case "add-module":
		name := strings.TrimSpace(req.Name)
		if name == "" || req.Content == "" {
			fail("模块名和内容都不能为空")
			return
		}
		mgr := app.mitmManagerLocked()
		mod := mgr.Add(name, req.Content)
		app.mitmModuleContents[name] = req.Content
		app.mitmSaveModulesLocked()
		var errs []string
		for _, e := range mod.Errors {
			errs = append(errs, e.Error())
		}
		writeJSON(w, map[string]interface{}{"ok": true, "name": name, "status": mod.Status(), "errors": errs})
	case "set-module":
		if req.Enabled == nil {
			fail(app.t("err_param"))
			return
		}
		mgr := app.mitmManagerLocked()
		if err := mgr.SetEnabled(req.Name, *req.Enabled); err != nil {
			fail(err.Error())
			return
		}
		app.mitmSaveModulesLocked()
		writeJSON(w, map[string]interface{}{"ok": true})
	case "remove-module":
		mgr := app.mitmManagerLocked()
		mgr.Remove(req.Name)
		delete(app.mitmModuleContents, req.Name)
		app.mitmSaveModulesLocked()
		writeJSON(w, map[string]interface{}{"ok": true})
	default:
		fail(app.t("err_unknown_action"))
	}
}
