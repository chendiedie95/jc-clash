package main

import (
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"testing"
)

func cliTestServer(t *testing.T, routes map[string]string) *httptest.Server {
	t.Helper()
	mux := http.NewServeMux()
	for path, body := range routes {
		b := body
		mux.HandleFunc(path, func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			w.Write([]byte(b))
		})
	}
	srv := httptest.NewServer(mux)
	t.Cleanup(srv.Close)
	return srv
}

func cliTestBase(srv *httptest.Server) string {
	u, _ := url.Parse(srv.URL)
	return "http://" + u.Host
}

func TestCLIUsageAndBadArgs(t *testing.T) {
	if got := runCLI(nil); got != cliExitError {
		t.Fatalf("无参数应退出 1，实际 %d", got)
	}
	if got := runCLI([]string{"--help"}); got != cliExitOK {
		t.Fatalf("--help 应退出 0，实际 %d", got)
	}
	if got := runCLI([]string{"bogus"}); got != cliExitError {
		t.Fatalf("未知命令应退出 1，实际 %d", got)
	}
	if got := runCLI([]string{"status", "--port=abc"}); got != cliExitError {
		t.Fatalf("端口写错应退出 1，实际 %d", got)
	}
	if got := runCLI([]string{"status", "--port", "18080"}); got != cliExitError {
		t.Fatalf("--port 不带等号应退出 1，实际 %d", got)
	}
}

func TestCLIProbePort(t *testing.T) {
	good := cliTestServer(t, map[string]string{
		"/api/status": `{"ok":true,"app_version":"2.9.0","running":false}`,
	})
	u, _ := url.Parse(good.URL)
	_, portStr, _ := net.SplitHostPort(u.Host)
	port, _ := strconv.Atoi(portStr)
	if !cliProbePort(port) {
		t.Fatal("带 app_version 的 /api/status 应被认出是 JCGo")
	}
	bad := cliTestServer(t, map[string]string{
		"/api/status": `{"ok":true}`,
	})
	ub, _ := url.Parse(bad.URL)
	_, portStrB, _ := net.SplitHostPort(ub.Host)
	portB, _ := strconv.Atoi(portStrB)
	if cliProbePort(portB) {
		t.Fatal("没有 app_version 的响应不应被认出")
	}
}

func TestCLIFindUIPortViaFile(t *testing.T) {
	tmp := t.TempDir()
	t.Setenv("HOME", tmp)
	srv := cliTestServer(t, map[string]string{
		"/api/status": `{"ok":true,"app_version":"2.9.0","running":true}`,
	})
	u, _ := url.Parse(srv.URL)
	_, portStr, _ := net.SplitHostPort(u.Host)
	port, _ := strconv.Atoi(portStr)
	if err := os.MkdirAll(filepath.Join(tmp, ".config", "jcclash"), 0700); err != nil {
		t.Fatal(err)
	}
	writeUIPortFile(port)
	found, err := cliFindUIPort()
	if err != nil {
		t.Fatalf("应从 ui.port 文件找到端口：%v", err)
	}
	if found != port {
		t.Fatalf("找到的端口应是 %d，实际 %d", port, found)
	}
}

func TestCLIStatus(t *testing.T) {
	srv := cliTestServer(t, map[string]string{
		"/api/status": `{"ok":true,"app_version":"2.9.0","running":true,"current":"香港-01","mode":"rule","speedUp":"1.2 MB/s","speedDown":"3.4 MB/s","today_up":"100 MB","today_down":"500 MB","nodeCount":12}`,
	})
	base := cliTestBase(srv)
	if got := cliStatus(base, true); got != cliExitOK {
		t.Fatalf("status --json 应退出 0，实际 %d", got)
	}
	if got := cliStatus(base, false); got != cliExitOK {
		t.Fatalf("status 应退出 0，实际 %d", got)
	}
}

func TestCLIStatusNotRunning(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// 假装是个别的服务：/api/status 返回非 JSON
		w.Write([]byte("not jcgo"))
	}))
	srv.Close()
	if got := cliStatus(cliTestBase(srv), false); got != cliExitNotRunning {
		t.Fatalf("连不上应退出 2，实际 %d", got)
	}
}

func TestCLINodes(t *testing.T) {
	srv := cliTestServer(t, map[string]string{
		"/api/proxies": `{"ok":true,"proxies":["日本-01","香港-01"],"current":"香港-01","types":{"香港-01":"vless","日本-01":"vmess"},"node_exit":{"n-aaaabbbbcccc":{"node":"香港-01","country":"HK","org":"Example","ok":true}},"node_pool_ids":{"香港-01":"n-aaaabbbbcccc"}}`,
	})
	base := cliTestBase(srv)
	if got := cliNodes(base, false); got != cliExitOK {
		t.Fatalf("nodes 应退出 0，实际 %d", got)
	}
	if got := cliNodes(base, true); got != cliExitOK {
		t.Fatalf("nodes --json 应退出 0，实际 %d", got)
	}
}

func TestCLINodeExitKey(t *testing.T) {
	ids := map[string]interface{}{"香港-01": "n-aaaabbbbcccc"}
	if got := cliNodeExitKey(ids, "香港-01"); got != "n-aaaabbbbcccc" {
		t.Fatalf("有映射应按 ID 查，实际 %q", got)
	}
	if got := cliNodeExitKey(ids, "日本-01"); got != "日本-01" {
		t.Fatalf("没映射应回落到名字，实际 %q", got)
	}
	if got := cliNodeExitKey(nil, "香港-01"); got != "香港-01" {
		t.Fatalf("无映射表应回落到名字，实际 %q", got)
	}
}

func TestCLIConnections(t *testing.T) {
	srv := cliTestServer(t, map[string]string{
		"/api/connections": `{"ok":true,"running":true,"connections":[{"id":"1","host":"www.google.com","rule":"PROXY","chains":"香港-01","upload":1024,"download":2048,"duration":30}]}`,
	})
	if got := cliConnections(cliTestBase(srv), false); got != cliExitOK {
		t.Fatalf("connections 应退出 0，实际 %d", got)
	}
}

func TestCLIDoctor(t *testing.T) {
	okSrv := cliTestServer(t, map[string]string{
		"/api/diag": `{"ok":true,"node":"香港-01","at":"2027-01-02 17:00:00","items":[{"name":"谷歌","ok":true,"detail":"通"},{"name":"YouTube","ok":true,"detail":"通"}]}`,
	})
	if got := cliDoctor(cliTestBase(okSrv), false); got != cliExitOK {
		t.Fatalf("全部通过应退出 0，实际 %d", got)
	}
	badSrv := cliTestServer(t, map[string]string{
		"/api/diag": `{"ok":true,"node":"香港-01","at":"2027-01-02 17:00:00","items":[{"name":"谷歌","ok":true,"detail":"通"},{"name":"Netflix 解锁","ok":false,"detail":"被拦"}]}`,
	})
	if got := cliDoctor(cliTestBase(badSrv), false); got != cliExitError {
		t.Fatalf("有检查项失败应退出 1，实际 %d", got)
	}
}
