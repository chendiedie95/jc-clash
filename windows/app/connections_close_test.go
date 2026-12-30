package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"strings"
	"testing"
)

// 假 mihomo 控制器：只记最后一次 DELETE 的路径与鉴权头。
type fakeCtl struct {
	method, path, auth string
	calls              int
}

func (f *fakeCtl) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	f.method, f.path, f.auth = r.Method, r.URL.Path, r.Header.Get("Authorization")
	f.calls++
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write([]byte(`{}`))
}

func setCtlApp(t *testing.T, ctl *fakeCtl) func() {
	t.Helper()
	srv := httptest.NewServer(ctl)
	t.Cleanup(srv.Close)
	u, err := url.Parse(srv.URL)
	if err != nil {
		t.Fatal(err)
	}
	_, port, ok := strings.Cut(u.Host, ":")
	if !ok || port == "" {
		t.Fatalf("解析测试服务器地址失败：%s", srv.URL)
	}
	p, err := strconv.Atoi(port)
	if err != nil {
		t.Fatal(err)
	}
	// 注意：恢复函数要交回调用方 defer，不能在这里 defer——
	// 在这里 defer 会在 setCtlApp 返回时就把 app 恢复成 nil。
	return setTestApp(t, &App{running: true, ctlPort: p, secret: "test-secret"})
}

func TestCloseOneConnection(t *testing.T) {
	ctl := &fakeCtl{}
	defer setCtlApp(t, ctl)()
	req := httptest.NewRequest(http.MethodDelete, "/api/connections/abc-123", nil)
	rec := httptest.NewRecorder()
	apiCloseConnection(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("状态码 = %d，想要 200", rec.Code)
	}
	var v map[string]interface{}
	if err := json.Unmarshal(rec.Body.Bytes(), &v); err != nil {
		t.Fatalf("响应不是 JSON：%v", err)
	}
	if v["ok"] != true {
		t.Fatalf("ok 应是 true，实际：%s", rec.Body.String())
	}
	if ctl.method != "DELETE" || ctl.path != "/connections/abc-123" {
		t.Errorf("控制器收到 %s %s，想要 DELETE /connections/abc-123", ctl.method, ctl.path)
	}
	if ctl.auth != "Bearer test-secret" {
		t.Errorf("鉴权头 = %q，想要 Bearer test-secret", ctl.auth)
	}
}

func TestCloseAllConnections(t *testing.T) {
	ctl := &fakeCtl{}
	defer setCtlApp(t, ctl)()
	req := httptest.NewRequest(http.MethodDelete, "/api/connections", nil)
	rec := httptest.NewRecorder()
	apiConnections(rec, req) // 精确路径上的 DELETE = 断开全部
	if ctl.method != "DELETE" || ctl.path != "/connections" {
		t.Errorf("控制器收到 %s %s，想要 DELETE /connections", ctl.method, ctl.path)
	}
	var v map[string]interface{}
	if err := json.Unmarshal(rec.Body.Bytes(), &v); err != nil {
		t.Fatalf("响应不是 JSON：%v", err)
	}
	if v["ok"] != true {
		t.Fatalf("ok 应是 true，实际：%s", rec.Body.String())
	}
}

func TestCloseConnectionNotRunning(t *testing.T) {
	defer setTestApp(t, &App{running: false})()
	req := httptest.NewRequest(http.MethodDelete, "/api/connections/x", nil)
	rec := httptest.NewRecorder()
	apiCloseConnection(rec, req)
	if !strings.Contains(rec.Body.String(), "代理未开启") {
		t.Fatalf("没开代理时应报错，实际：%s", rec.Body.String())
	}
}

func TestCloseConnectionWrongMethod(t *testing.T) {
	defer setTestApp(t, &App{running: true})()
	req := httptest.NewRequest(http.MethodGet, "/api/connections/x", nil)
	rec := httptest.NewRecorder()
	apiCloseConnection(rec, req)
	if !strings.Contains(rec.Body.String(), "仅支持 DELETE") {
		t.Fatalf("GET 时应拒绝，实际：%s", rec.Body.String())
	}
}
