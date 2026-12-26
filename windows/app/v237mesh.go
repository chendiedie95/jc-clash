// ================= v2.3.7 第 8 项：Tailscale 组网（Windows 端） =================
//
// Tailscale 做成独立 helper 二进制（app/tailscale/cmd/jcgo-tailscale，
// 独立模块 miniclash/tailscale，tailscale.com v1.106.7，要求 Go ≥ 1.27.4，
// 主 app 保持 go 1.26.0 不动）。主 exe 不含 tsnet（嵌进去 UPX 还要
// +5.35 MiB，25 MiB 预算装不下，见 app/tailscale/README.md）。
//
// 流程骨架（首次启用时）：
//   1. helper 缺失 → 按更新器同一套下载源顺序（GitHub Pages →
//      GitHub Releases → Vercel，见 appUpdateDownloadSourcesFor）
//      从 GitHub release 下 JCGO-tailscale.exe + .sha256，验哈希
//      后存到 dataDir/helper/；任一源失败记原因换下一个，全部失败
//      就明确报错，不装、不启动、不假装连上。
//   2. helper 在位 → 起子进程（127.0.0.1:18099，--dir 指到
//      dataDir/tailscale），轮询 /health 等它就绪。
//   3. 登录：用户在设置里粘贴 auth key（只放内存，绝不写 app.json；
//      每次启动重填，或本地已有登录状态时可无 key 启动），POST 给
//      helper /login；状态只认 helper /status 回的 Connected，
//      没连上就是“需要登录/未启动”，绝不显示假的“已连接”。
//   4. 退出程序时杀掉 helper 子进程（apiQuit 里调 meshStop）。
//
// v2.5.0 起 helper 随正式版一起发（release 里有 JCGO-tailscale.exe）：
// 沙箱里 helper 一定是缺失状态，/api/mesh 如实报 missing + 未启动。
// 真机待验见 ~/workspace/v237-tailscale-mitm/INTEGRATION.md §8。
package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

// meshHelperPort：helper 本机 HTTP 端口（只绑 127.0.0.1）。
const meshHelperPort = 18099

// meshHelperAssetName：release 里的 helper 文件名（Windows 是 exe）。
// v2.5.0 起改叫 JCGO-tailscale.exe（之前叫 jcgo-tailscale.exe，
// 老用户升级后 meshHelperState 会把旧文件改名过来，不用重新下载）。
func meshHelperAssetName() string {
	if runtime.GOOS == "windows" {
		return "JCGO-tailscale.exe"
	}
	return "JCGO-tailscale"
}

// meshLegacyHelperName：v2.5.0 之前 helper 在 release 里叫这个名字。
func meshLegacyHelperName() string {
	if runtime.GOOS == "windows" {
		return "jcgo-tailscale.exe"
	}
	return "jcgo-tailscale"
}

// migrateMeshHelperName：旧名 helper 改名成新名（只做一次；新文件已在就什么都不做）。
func (a *App) migrateMeshHelperName() {
	newPath := a.meshHelperPath()
	if _, err := os.Stat(newPath); err == nil {
		return
	}
	oldPath := filepath.Join(a.meshHelperDir(), meshLegacyHelperName())
	if _, err := os.Stat(oldPath); err != nil {
		return
	}
	if err := os.Rename(oldPath, newPath); err == nil {
		logger.Printf("Tailscale helper 已从旧文件名 %s 改名成 %s", meshLegacyHelperName(), meshHelperAssetName())
	}
}

func (a *App) meshHelperDir() string  { return filepath.Join(a.dataDir, "helper") }
func (a *App) meshHelperPath() string { return filepath.Join(a.meshHelperDir(), meshHelperAssetName()) }
func (a *App) meshStateDir() string   { return filepath.Join(a.dataDir, "tailscale") }

// meshHelperState：helper 文件状态（missing：没下过；ready：在位待启动）。
func (a *App) meshHelperState() string {
	a.migrateMeshHelperName()
	if fi, err := os.Stat(a.meshHelperPath()); err == nil && fi.Size() > 0 {
		return "ready"
	}
	return "missing"
}

// meshHelperURL：helper 本机接口地址。
func (a *App) meshHelperURL(path string) string {
	return fmt.Sprintf("http://127.0.0.1:%d%s", meshHelperPort, path)
}

// downloadMeshHelper：从 GitHub release 按需下载 helper + 验哈希。
// 源顺序与应用更新器一致（Pages → GitHub Releases → Vercel）；
// 任一源失败记原因换下一个，全部失败才报错。文件先写临时文件，
// 验过哈希才改名，不留半截文件。
func (a *App) downloadMeshHelper() error {
	tag := "v" + appVersion
	asset := meshHelperAssetName()
	sources := appUpdateDownloadSourcesFor(tag, asset)
	var reasons []string
	for _, src := range sources {
		logger.Printf("Tailscale helper：正在从 %s 下载 %s …", src.Name, asset)
		data, err := a.downloadFile(src.AssetURL, "Tailscale helper 下载", 5*time.Minute)
		if err != nil {
			reasons = append(reasons, fmt.Sprintf("%s：下载失败（%v）", src.Name, err))
			continue
		}
		shaData, err := a.downloadFile(src.ShaURL, "Tailscale helper 下载", 30*time.Second)
		if err != nil {
			reasons = append(reasons, fmt.Sprintf("%s：.sha256 下载失败（%v）", src.Name, err))
			continue
		}
		want, err := parseSha256File(shaData, asset)
		if err != nil {
			reasons = append(reasons, fmt.Sprintf("%s：.sha256 解析失败（%v）", src.Name, err))
			continue
		}
		h := sha256.Sum256(data)
		if got := hex.EncodeToString(h[:]); got != want {
			reasons = append(reasons, fmt.Sprintf("%s：哈希对不上", src.Name))
			continue
		}
		if err := os.MkdirAll(a.meshHelperDir(), 0755); err != nil {
			return fmt.Errorf("建 helper 目录失败：%v", err)
		}
		tmp := a.meshHelperPath() + ".downloading"
		if err := os.WriteFile(tmp, data, 0755); err != nil {
			return fmt.Errorf("保存 helper 失败：%v", err)
		}
		if err := os.Rename(tmp, a.meshHelperPath()); err != nil {
			_ = os.Remove(tmp)
			return fmt.Errorf("保存 helper 失败：%v", err)
		}
		logger.Printf("Tailscale helper 已从 %s 下载并验过哈希（%d 字节）", src.Name, len(data))
		return nil
	}
	return fmt.Errorf("Tailscale helper 下载失败（已试过全部下载源）：%s。发版后 release 里才有这个文件，现在 helper 还没发布", strings.Join(reasons, "；"))
}

// meshEnsureHelper：helper 在位就返回 nil；缺失就现下一次。
func (a *App) meshEnsureHelper() error {
	if a.meshHelperState() == "ready" {
		return nil
	}
	return a.downloadMeshHelper()
}

// meshStart：起 helper 子进程并等 /health 就绪（最多 10 秒）。
// 已在跑时直接返回 nil。进程指针与 lastErr 用 meshMu 保护，
// 状态字段用 app.mu（meshStart 本身不持 app.mu，免得等 /health 时
// 把别的接口都堵住）。
func (a *App) meshStart() error {
	a.meshMu.Lock()
	running := a.meshProc != nil && a.meshProc.Process != nil
	a.meshMu.Unlock()
	if running {
		return nil
	}
	if err := a.meshEnsureHelper(); err != nil {
		a.meshMu.Lock()
		a.meshLastErr = err.Error()
		a.meshMu.Unlock()
		return err
	}
	cmd := exec.Command(a.meshHelperPath(), "--port", fmt.Sprint(meshHelperPort), "--dir", a.meshStateDir())
	cmd.Stdout = nil
	logPath := filepath.Join(a.meshHelperDir(), "helper.log")
	if lf, err := os.OpenFile(logPath, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0600); err == nil {
		cmd.Stderr = lf
		defer lf.Close()
	}
	if err := cmd.Start(); err != nil {
		a.meshMu.Lock()
		a.meshLastErr = "启动 helper 失败：" + err.Error()
		lastErr := a.meshLastErr
		a.meshMu.Unlock()
		return fmt.Errorf("%s", lastErr)
	}
	a.meshMu.Lock()
	a.meshProc = cmd
	a.meshMu.Unlock()
	// 等 /health 就绪
	deadline := time.Now().Add(10 * time.Second)
	for time.Now().Before(deadline) {
		if err := a.meshHealth(); err == nil {
			a.meshMu.Lock()
			a.meshLastErr = ""
			a.meshMu.Unlock()
			return nil
		}
		time.Sleep(200 * time.Millisecond)
	}
	_ = cmd.Process.Kill()
	_ = cmd.Wait()
	a.meshMu.Lock()
	a.meshProc = nil
	a.meshLastErr = "helper 启动后 10 秒仍无响应（/health 不通）"
	lastErr := a.meshLastErr
	a.meshMu.Unlock()
	return fmt.Errorf("%s", lastErr)
}

// meshHealth：问 helper /health 是否通。
func (a *App) meshHealth() error {
	c := &http.Client{Timeout: 2 * time.Second}
	resp, err := c.Get(a.meshHelperURL("/health"))
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("helper /health 返回 %d", resp.StatusCode)
	}
	return nil
}

// meshStop：杀掉 helper 子进程（退出程序时调；代理开关不影响组网）。
func (a *App) meshStop() {
	a.meshMu.Lock()
	proc := a.meshProc
	a.meshProc = nil
	a.meshMu.Unlock()
	if proc == nil || proc.Process == nil {
		return
	}
	_ = proc.Process.Kill()
	_ = proc.Wait()
}

// meshCall：调 helper 的一个接口（POST JSON），返回解析后的 map。
func (a *App) meshCall(path string, body interface{}) (map[string]interface{}, error) {
	var r io.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		r = bytes.NewReader(b)
	}
	c := &http.Client{Timeout: 30 * time.Second}
	resp, err := c.Post(a.meshHelperURL(path), "application/json", r)
	if err != nil {
		return nil, fmt.Errorf("helper 不通：%v", err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	var v map[string]interface{}
	if err := json.Unmarshal(b, &v); err != nil {
		return nil, fmt.Errorf("helper 返回解析失败：%v", err)
	}
	return v, nil
}

// meshStatus：/api/mesh GET 用的状态（helper 缺失时如实报，不假装连上）。
func (a *App) meshStatus() map[string]interface{} {
	helper := a.meshHelperState()
	a.meshMu.Lock()
	running := a.meshProc != nil && a.meshProc.Process != nil
	lastErr := a.meshLastErr
	a.meshMu.Unlock()
	a.mu.Lock()
	hostname := a.state.MeshHostname
	ephemeral := a.state.MeshEphemeral
	exitNode := a.state.MeshExitNode
	acceptRoutes := a.state.MeshAcceptRoutes
	advertiseExitNode := a.state.MeshAdvertiseExitNode
	a.mu.Unlock()
	mesh := map[string]interface{}{"connected": false, "state": "未启动"}
	if running {
		if st, err := a.meshCall("/status", nil); err == nil {
			mesh = st
		} else {
			mesh = map[string]interface{}{"connected": false, "state": "出错", "error": err.Error()}
		}
	}
	return map[string]interface{}{
		"ok": true, "helper": helper, "helper_path": a.meshHelperPath(),
		"helper_running": running, "mesh": mesh,
		"hostname": hostname, "ephemeral": ephemeral,
		"exit_node": exitNode, "accept_routes": acceptRoutes,
		"advertise_exit_node": advertiseExitNode,
		"last_error": lastErr,
		"note": "首次启用会自动下载 helper（验哈希后才用）",
	}
}

// apiMesh：组网接口。GET 看状态；POST {action}：
//   download-helper：现在就下 helper（验哈希）；
//   start：起 helper（缺失先下载）；stop：杀掉 helper；
//   login {auth_key}：登录（key 只放内存，不写盘）；
//   logout：登出；ping {target}：测 tailnet 内延迟；
//   set-exit-node {target, allow_lan}：设出口节点。
func apiMesh(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		writeJSON(w, app.meshStatus())
		return
	}
	var req struct {
		Action    string `json:"action"`
		AuthKey   string `json:"auth_key"`
		Target    string `json:"target"`
		AllowLAN  bool   `json:"allow_lan"`
		Hostname  string `json:"hostname"`
		Ephemeral *bool  `json:"ephemeral"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": app.t("err_param")})
		return
	}
	fail := func(msg string) {
		writeJSON(w, map[string]interface{}{"ok": false, "error": msg})
	}
	switch req.Action {
	case "download-helper":
		if err := app.downloadMeshHelper(); err != nil {
			app.meshMu.Lock()
			app.meshLastErr = err.Error()
			app.meshMu.Unlock()
			fail(err.Error())
			return
		}
		app.meshMu.Lock()
		app.meshLastErr = ""
		app.meshMu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": true, "helper": "ready"})
	case "start":
		if err := app.meshStart(); err != nil {
			fail(err.Error())
			return
		}
		writeJSON(w, app.meshStatus())
	case "stop":
		app.meshStop()
		writeJSON(w, app.meshStatus())
	case "login":
		app.meshMu.Lock()
		procRunning := app.meshProc != nil && app.meshProc.Process != nil
		app.meshMu.Unlock()
		if !procRunning {
			if err := app.meshStart(); err != nil {
				fail(err.Error())
				return
			}
		}
		// auth key 只放内存，不写 app.json；有旧登录状态时可空着登录
		if strings.TrimSpace(req.AuthKey) != "" {
			app.meshMu.Lock()
			app.meshAuthKey = strings.TrimSpace(req.AuthKey)
			app.meshMu.Unlock()
		}
		app.mu.Lock()
		hostname := app.state.MeshHostname
		if strings.TrimSpace(req.Hostname) != "" {
			hostname = strings.TrimSpace(req.Hostname)
			app.state.MeshHostname = hostname
		}
		ephemeral := app.state.MeshEphemeral
		if req.Ephemeral != nil {
			ephemeral = *req.Ephemeral
			app.state.MeshEphemeral = ephemeral
		}
		acceptRoutes := app.state.MeshAcceptRoutes
		advertiseExitNode := app.state.MeshAdvertiseExitNode
		exitNode := app.state.MeshExitNode
		app.saveState()
		app.mu.Unlock()
		app.meshMu.Lock()
		authKey := app.meshAuthKey
		app.meshMu.Unlock()
		st, err := app.meshCall("/login", map[string]interface{}{
			"auth_key": authKey, "hostname": hostname,
			"ephemeral": ephemeral, "accept_routes": acceptRoutes,
			"advertise_exit_node": advertiseExitNode,
			"exit_node": exitNode,
			"exit_node_allow_lan": false,
		})
		if err != nil {
			fail(err.Error())
			return
		}
		if st["ok"] != true {
			fail(fmt.Sprint(st["error"]))
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true, "mesh": st})
	case "logout":
		app.meshMu.Lock()
		procRunning := app.meshProc != nil && app.meshProc.Process != nil
		app.meshMu.Unlock()
		if !procRunning {
			writeJSON(w, map[string]interface{}{"ok": true, "mesh": map[string]interface{}{"connected": false, "state": "未启动"}})
			return
		}
		st, err := app.meshCall("/logout", nil)
		if err != nil {
			fail(err.Error())
			return
		}
		app.meshMu.Lock()
		app.meshAuthKey = ""
		app.meshMu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": true, "mesh": st})
	case "ping":
		app.meshMu.Lock()
		procRunning := app.meshProc != nil && app.meshProc.Process != nil
		app.meshMu.Unlock()
		if !procRunning {
			fail("Tailscale 还没启动")
			return
		}
		st, err := app.meshCall("/ping", map[string]string{"target": req.Target})
		if err != nil {
			fail(err.Error())
			return
		}
		if st["ok"] != true {
			fail(fmt.Sprint(st["error"]))
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true, "ms": st["ms"]})
	case "set-exit-node":
		app.meshMu.Lock()
		procRunning := app.meshProc != nil && app.meshProc.Process != nil
		app.meshMu.Unlock()
		if !procRunning {
			fail("Tailscale 还没启动")
			return
		}
		st, err := app.meshCall("/exit-node", map[string]interface{}{"target": req.Target, "allow_lan": req.AllowLAN})
		if err != nil {
			fail(err.Error())
			return
		}
		if st["ok"] != true {
			fail(fmt.Sprint(st["error"]))
			return
		}
		app.mu.Lock()
		app.state.MeshExitNode = strings.TrimSpace(req.Target)
		app.saveState()
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": true})
	default:
		fail(app.t("err_unknown_action"))
	}
}
