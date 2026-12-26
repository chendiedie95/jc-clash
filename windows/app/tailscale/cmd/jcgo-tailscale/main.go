// Command jcgo-tailscale 是 JCGo 的 Tailscale helper 二进制（独立进程）。
//
// 为什么是独立二进制而不是嵌进主 exe：tailscale.com 链接后 UPX 还要
// +5.35 MiB，主 exe 的 25 MiB 预算装不下（见 app/tailscale/README.md
// 的体积实测）。helper 在用户首次启用组网时才从 GitHub release 按需
// 下载（验哈希后运行），主 exe 不含 tsnet。
//
// 本进程只在本机回环上服务（127.0.0.1:18099，--port 可改），接口：
//   GET  /health          存活检查（主程序起进程后轮询它）
//   GET  /status          组网状态（Connected 只有真连上才为 true）
//   POST /login           {auth_key, hostname, ephemeral, accept_routes,
//                          advertise_exit_node, exit_node, exit_node_allow_lan}
//   POST /logout          登出并关闭节点
//   POST /exit-node       {target, allow_lan}
//   POST /ping            {target} → {ms}
//   POST /lookup          {host} → {addrs}
//   --version             打印版本号就退出（主程序用它校验下载的 helper）
//
// auth key 只进内存：命令行不带 key，日志里也不出现（tailscale 包内
// 已脱敏）。没有 key 又没有旧登录状态时 /login 直接报需要登录，
// 绝不假装连上。真登录/真连通需用户在真机上填 auth key 后验。
package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"log"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"sync"
	"syscall"
	"time"

	"miniclash/tailscale"
)

const version = "2.3.7"

var (
	node   *tailscale.Node
	nodeMu sync.Mutex
)

func writeJSON(w http.ResponseWriter, v interface{}) {
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(v)
}

func fail(w http.ResponseWriter, err error) {
	writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
}

func statusResponse(w http.ResponseWriter, r *http.Request) {
	nodeMu.Lock()
	n := node
	nodeMu.Unlock()
	if n == nil {
		writeJSON(w, map[string]interface{}{"ok": true, "connected": false, "state": "未启动", "backend_state": "NoState"})
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
	defer cancel()
	st := n.Status(ctx)
	writeJSON(w, map[string]interface{}{
		"ok": true, "connected": st.Connected, "state": st.State,
		"backend_state": st.BackendState, "ip": st.SelfIP,
		"hostname": st.Hostname, "tailnet": st.Tailnet,
		"dns_suffix": st.DNSSuffix, "exit_node": st.ExitNode,
		"exit_node_online": st.ExitNodeOnline, "peers": st.Peers,
		"auth_url": st.AuthURL, "error": st.Error,
	})
}

func loginHandler(dir string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		var req struct {
			AuthKey           string `json:"auth_key"`
			Hostname          string `json:"hostname"`
			Ephemeral         bool   `json:"ephemeral"`
			AcceptRoutes      bool   `json:"accept_routes"`
			AdvertiseExitNode bool   `json:"advertise_exit_node"`
			ExitNode          string `json:"exit_node"`
			ExitNodeAllowLAN  bool   `json:"exit_node_allow_lan"`
		}
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
			fail(w, fmt.Errorf("参数错误"))
			return
		}
		nodeMu.Lock()
		defer nodeMu.Unlock()
		if node != nil {
			// 已启动：不再重复登录，直接返回当前状态
			st := node.Status(r.Context())
			writeJSON(w, map[string]interface{}{"ok": true, "connected": st.Connected, "state": st.State, "ip": st.SelfIP, "auth_url": st.AuthURL})
			return
		}
		n := tailscale.New(tailscale.Config{
			Dir: dir, Hostname: req.Hostname, AuthKey: req.AuthKey,
			Ephemeral: req.Ephemeral, AcceptRoutes: req.AcceptRoutes,
			AdvertiseExitNode: req.AdvertiseExitNode,
			ExitNode:          req.ExitNode, ExitNodeAllowLAN: req.ExitNodeAllowLAN,
		})
		ctx, cancel := context.WithTimeout(r.Context(), 120*time.Second)
		defer cancel()
		if err := n.Start(ctx); err != nil {
			fail(w, err)
			return
		}
		node = n
		st := n.Status(r.Context())
		writeJSON(w, map[string]interface{}{"ok": true, "connected": st.Connected, "state": st.State, "ip": st.SelfIP, "auth_url": st.AuthURL})
	}
}

func logoutHandler(w http.ResponseWriter, r *http.Request) {
	nodeMu.Lock()
	defer nodeMu.Unlock()
	if node == nil {
		writeJSON(w, map[string]interface{}{"ok": true, "state": "未启动"})
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
	defer cancel()
	_ = node.Logout(ctx)
	_ = node.Close()
	node = nil
	writeJSON(w, map[string]interface{}{"ok": true, "state": "未启动"})
}

func exitNodeHandler(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Target   string `json:"target"`
		AllowLAN bool   `json:"allow_lan"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		fail(w, fmt.Errorf("参数错误"))
		return
	}
	nodeMu.Lock()
	n := node
	nodeMu.Unlock()
	if n == nil {
		fail(w, tailscale.ErrNotStarted)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
	defer cancel()
	if err := n.SetExitNode(ctx, strings.TrimSpace(req.Target), req.AllowLAN); err != nil {
		fail(w, err)
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true})
}

func pingHandler(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Target string `json:"target"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		fail(w, fmt.Errorf("参数错误"))
		return
	}
	nodeMu.Lock()
	n := node
	nodeMu.Unlock()
	if n == nil {
		fail(w, tailscale.ErrNotStarted)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
	defer cancel()
	ms, err := n.Ping(ctx, strings.TrimSpace(req.Target))
	if err != nil {
		fail(w, err)
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true, "ms": ms})
}

func lookupHandler(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Host string `json:"host"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		fail(w, fmt.Errorf("参数错误"))
		return
	}
	nodeMu.Lock()
	n := node
	nodeMu.Unlock()
	if n == nil {
		fail(w, tailscale.ErrNotStarted)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	defer cancel()
	addrs, err := n.LookupIP(ctx, strings.TrimSpace(req.Host))
	if err != nil {
		fail(w, err)
		return
	}
	out := make([]string, 0, len(addrs))
	for _, a := range addrs {
		out = append(out, a.String())
	}
	writeJSON(w, map[string]interface{}{"ok": true, "addrs": out})
}

func main() {
	port := flag.Int("port", 18099, "本机 HTTP 监听端口（只绑 127.0.0.1）")
	dir := flag.String("dir", "", "tsnet 状态目录（默认 %APPDATA%/JCGo/tailscale）")
	showVersion := flag.Bool("version", false, "打印版本号就退出")
	flag.Parse()
	if *showVersion {
		fmt.Println("jcgo-tailscale v" + version)
		return
	}
	if *dir == "" {
		*dir = tailscale.StateDir()
	}
	log.SetOutput(os.Stderr)
	log.SetPrefix("jcgo-tailscale: ")
	mux := http.NewServeMux()
	mux.HandleFunc("/health", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, map[string]interface{}{"ok": true, "version": "v" + version})
	})
	mux.HandleFunc("/status", statusResponse)
	mux.HandleFunc("/login", loginHandler(*dir))
	mux.HandleFunc("/logout", logoutHandler)
	mux.HandleFunc("/exit-node", exitNodeHandler)
	mux.HandleFunc("/ping", pingHandler)
	mux.HandleFunc("/lookup", lookupHandler)
	srv := &http.Server{
		Addr:         fmt.Sprintf("127.0.0.1:%d", *port),
		Handler:      mux,
		ReadHeaderTimeout: 10 * time.Second,
	}
	go func() {
		ch := make(chan os.Signal, 1)
		signal.Notify(ch, syscall.SIGINT, syscall.SIGTERM)
		<-ch
		nodeMu.Lock()
		n := node
		node = nil
		nodeMu.Unlock()
		if n != nil {
			_ = n.Close()
		}
		_ = srv.Close()
	}()
	log.Printf("监听 127.0.0.1:%d，状态目录 %s", *port, *dir)
	if err := srv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
		log.Fatalf("监听失败：%v", err)
	}
}
