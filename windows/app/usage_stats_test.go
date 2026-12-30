package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

// 匿名使用统计单测（第 2.6 步，opt-in）。
// device_id 与上报体一律用占位值，不含真实节点信息。

func TestNormalizeUsageProtocol(t *testing.T) {
	cases := map[string]string{
		"":             "none",
		"VLESS":        "vless",
		"hysteria2":    "hy2",
		"hy2":          "hy2",
		"vmess":        "vmess",
		"trojan":       "trojan",
		"shadowsocks":  "ss",
		"ss":           "ss",
		"tuic":         "tuic",
		"wireguard":    "other",
		"socks5":       "other",
		"  vless  ":    "vless",
	}
	for in, want := range cases {
		if got := normalizeUsageProtocol(in); got != want {
			t.Errorf("normalizeUsageProtocol(%q) = %q, want %q", in, got, want)
		}
	}
}

func TestBuildUsagePayload(t *testing.T) {
	got := buildUsagePayload("2.4.0", "jc-core", "hy2", "11111111-2222-3333-4444-555555555555", 1798216800)
	want := `{"app_version":"2.4.0","core":"jc-core","protocol":"hy2","device_id":"11111111-2222-3333-4444-555555555555","ts":1798216800}`
	if got != want {
		t.Errorf("buildUsagePayload = %s, want %s", got, want)
	}
	var obj map[string]interface{}
	if err := json.Unmarshal([]byte(got), &obj); err != nil {
		t.Fatalf("payload 不是合法 JSON：%v", err)
	}
	if len(obj) != 5 {
		t.Errorf("payload 应恰好 5 个字段，实际 %d 个：%v", len(obj), obj)
	}
	for _, k := range []string{"app_version", "core", "protocol", "device_id", "ts"} {
		if _, ok := obj[k]; !ok {
			t.Errorf("payload 缺字段 %s", k)
		}
	}
}

func TestNewUsageDeviceID(t *testing.T) {
	a := newUsageDeviceID()
	b := newUsageDeviceID()
	if len(a) != 36 || a[8] != '-' || a[13] != '-' || a[18] != '-' || a[23] != '-' {
		t.Errorf("device ID 应是 UUID 形态，实际 %q", a)
	}
	if a == b {
		t.Errorf("两次生成的 device ID 不应相同")
	}
}

func newTestUsageApp(t *testing.T) *App {
	t.Helper()
	return &App{dataDir: t.TempDir()}
}

func TestMaybeReportUsageStats(t *testing.T) {
	const day1, day2 = "2026-12-26", "2026-12-27"
	const nowSec = int64(1798216800)

	// 默认关闭：不发任何请求，也不生成 device ID。
	t.Run("disabled", func(t *testing.T) {
		a := newTestUsageApp(t)
		calls := 0
		out := a.maybeReportUsageStats(day1, nowSec, func(_, _ string) (int, error) {
			calls++
			return 200, nil
		})
		if out != usageDisabled {
			t.Errorf("默认关闭时应返回 usageDisabled，实际 %v", out)
		}
		if calls != 0 {
			t.Errorf("默认关闭时不应发任何请求，实际发了 %d 次", calls)
		}
		if a.state.UsageStatsDeviceID != "" {
			t.Errorf("默认关闭时不应生成 device ID")
		}
	})

	// 打开开关：只发约定的 5 个字段；成功后记下当天日期；device ID 持久化。
	t.Run("enabled", func(t *testing.T) {
		a := newTestUsageApp(t)
		a.state.UsageStatsEnabled = true
		a.state.CoreChoice = "jc-core"
		a.state.SelectedNode = "测试节点-A"
		a.proxyMaps = []interface{}{
			map[string]interface{}{"name": "测试节点-A", "type": "hysteria2"},
		}
		var bodies []string
		var urls []string
		out := a.maybeReportUsageStats(day1, nowSec, func(url, body string) (int, error) {
			urls = append(urls, url)
			bodies = append(bodies, body)
			return 200, nil
		})
		if out != usageReported {
			t.Fatalf("打开开关后应返回 usageReported，实际 %v", out)
		}
		if len(bodies) != 1 {
			t.Fatalf("打开开关后应只发一次，实际 %d 次", len(bodies))
		}
		if urls[0] != usageStatsReportURL {
			t.Errorf("上报地址应是 %s，实际 %s", usageStatsReportURL, urls[0])
		}
		var obj map[string]interface{}
		if err := json.Unmarshal([]byte(bodies[0]), &obj); err != nil {
			t.Fatalf("上报体不是合法 JSON：%v", err)
		}
		if len(obj) != 5 {
			t.Errorf("上报体应恰好 5 个字段，实际 %v", obj)
		}
		if obj["app_version"] != appVersion {
			t.Errorf("app_version 应是 %s，实际 %v", appVersion, obj["app_version"])
		}
		if obj["core"] != "jc-core" {
			t.Errorf("core 应是 jc-core，实际 %v", obj["core"])
		}
		if obj["protocol"] != "hy2" {
			t.Errorf("protocol 应是 hy2（hysteria2 归一化），实际 %v", obj["protocol"])
		}
		if obj["device_id"] == nil || obj["device_id"] == "" {
			t.Errorf("device_id 不应为空")
		}
		if obj["ts"] != float64(nowSec) {
			t.Errorf("ts 应是 %d，实际 %v", nowSec, obj["ts"])
		}
		for _, k := range []string{"node", "server", "sub", "url"} {
			if strings.Contains(bodies[0], `"`+k+`"`) {
				t.Errorf("上报体不应含字段 %s", k)
			}
		}
		if a.state.UsageStatsLastReport != day1 {
			t.Errorf("上报成功后应记下当天日期，实际 %q", a.state.UsageStatsLastReport)
		}
		if a.state.UsageStatsDeviceID == "" {
			t.Errorf("上报后 device ID 应已持久化")
		}
		// 同一天第二次：不再发。
		calls := 0
		out = a.maybeReportUsageStats(day1, nowSec, func(_, _ string) (int, error) {
			calls++
			return 200, nil
		})
		if out != usageAlreadyReported {
			t.Errorf("同一天第二次应返回 usageAlreadyReported，实际 %v", out)
		}
		if calls != 0 {
			t.Errorf("同一天第二次不应再发请求")
		}
		// 第二天：再发一次，device ID 不变。
		idBefore := a.state.UsageStatsDeviceID
		out = a.maybeReportUsageStats(day2, nowSec+86400, func(_, body string) (int, error) {
			calls++
			var o2 map[string]interface{}
			_ = json.Unmarshal([]byte(body), &o2)
			if o2["device_id"] != idBefore {
				t.Errorf("第二天上报的 device ID 应不变")
			}
			return 200, nil
		})
		if out != usageReported {
			t.Errorf("第二天应再次上报，实际 %v", out)
		}
	})

	// 没选节点：protocol 为 none。
	t.Run("no node", func(t *testing.T) {
		a := newTestUsageApp(t)
		a.state.UsageStatsEnabled = true
		var body string
		a.maybeReportUsageStats(day1, nowSec, func(_, b string) (int, error) {
			body = b
			return 200, nil
		})
		if !strings.Contains(body, `"protocol":"none"`) {
			t.Errorf("没选节点时 protocol 应是 none，上报体：%s", body)
		}
	})

	// 服务端 500：失败，不记日期。
	t.Run("server error", func(t *testing.T) {
		a := newTestUsageApp(t)
		a.state.UsageStatsEnabled = true
		out := a.maybeReportUsageStats(day1, nowSec, func(_, _ string) (int, error) {
			return 500, nil
		})
		if out != usageFailed {
			t.Errorf("服务端 500 应返回 usageFailed，实际 %v", out)
		}
		if a.state.UsageStatsLastReport != "" {
			t.Errorf("上报失败不应记日期")
		}
	})
}

func TestApiUsageStats(t *testing.T) {
	old := app
	oldURL := usageStatsReportURL
	defer func() {
		app = old
		usageStatsReportURL = oldURL
	}()
	// 开关打开后，后台 goroutine 应向（测试）端点发一次上报；指到本地服务，不碰生产端点。
	var received []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		raw, _ := io.ReadAll(r.Body)
		received = append(received, string(raw))
		w.WriteHeader(200)
		_, _ = w.Write([]byte(`{"ok": true}`))
	}))
	defer srv.Close()
	usageStatsReportURL = srv.URL + "/report"

	a := newTestUsageApp(t)
	app = a

	// GET：默认关闭。
	req := httptest.NewRequest(http.MethodGet, "/api/usage-stats", nil)
	rec := httptest.NewRecorder()
	apiUsageStats(rec, req)
	var got map[string]interface{}
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("GET 响应不是 JSON：%v", err)
	}
	if got["enabled"] != false {
		t.Errorf("默认开关应是 false，实际 %v", got["enabled"])
	}

	// POST 打开：开关持久化，并触发一次后台上报。
	req = httptest.NewRequest(http.MethodPost, "/api/usage-stats", strings.NewReader(`{"on":true}`))
	rec = httptest.NewRecorder()
	apiUsageStats(rec, req)
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil || got["ok"] != true {
		t.Fatalf("POST 打开应返回 ok:true，实际 %s", rec.Body.String())
	}
	if !a.state.UsageStatsEnabled {
		t.Errorf("POST 打开后开关应持久化为 true")
	}
	// 等后台 goroutine 上报（最多 5 秒）。
	deadline := time.Now().Add(5 * time.Second)
	for len(received) == 0 && time.Now().Before(deadline) {
		time.Sleep(50 * time.Millisecond)
	}
	if len(received) != 1 {
		t.Fatalf("打开开关后后台应上报一次，实际收到 %d 次", len(received))
	}
	var obj map[string]interface{}
	if err := json.Unmarshal([]byte(received[0]), &obj); err != nil || len(obj) != 5 {
		t.Errorf("后台上报体应恰好 5 个字段，实际 %s", received[0])
	}

	// POST 非法体：400 语义的 ok:false。
	req = httptest.NewRequest(http.MethodPost, "/api/usage-stats", strings.NewReader(`{bad`))
	rec = httptest.NewRecorder()
	apiUsageStats(rec, req)
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil || got["ok"] != false {
		t.Errorf("非法请求体应返回 ok:false，实际 %s", rec.Body.String())
	}
}
