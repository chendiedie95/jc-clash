package main

// 匿名使用统计（第 2.6 步，opt-in，自愿上报）。
//
// - 开关默认关闭（UsageStatsEnabled 缺省 false）。只有用户在设置页手动打开后
//   才上报；关闭时不发送任何请求。
// - 上报字段只有 5 个：app_version（App 版本）、core（mihomo / jc-core）、
//   protocol（当前节点协议）、device_id（本地生成的随机匿名 UUID，不关联任何身份）、
//   ts（Unix 秒时间戳）。不上报节点地址、订阅内容、浏览记录。
// - 频率：每天一次（按 UTC 日期去重）；打开开关当天立即补发一次，之后每次启动
//   时检查一次。网络失败不记日期，下次启动再试。
// - 接收端：https://usage-stats.jccio.com/report（云悠自建，不用第三方统计服务）。

import (
	"bytes"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"
)

// usageStatsReportURL 上报端点（云悠自建接收端）。
// 用 var 而不用 const：单测可把它指到本地 httptest 服务，避免碰生产端点。
var usageStatsReportURL = "https://usage-stats.jccio.com/report"

// usageStatsOutcome maybeReportUsageStats 的结果。
type usageStatsOutcome int

const (
	usageDisabled usageStatsOutcome = iota
	usageAlreadyReported
	usageReported
	usageFailed
)

// normalizeUsageProtocol 把节点 type 归一化到服务端白名单：已知协议照写，
// 未知 → "other"，没选节点 → "none"。
func normalizeUsageProtocol(raw string) string {
	switch strings.ToLower(strings.TrimSpace(raw)) {
	case "":
		return "none"
	case "vless":
		return "vless"
	case "hysteria2", "hy2":
		return "hy2"
	case "vmess":
		return "vmess"
	case "trojan":
		return "trojan"
	case "shadowsocks", "ss":
		return "ss"
	case "tuic":
		return "tuic"
	default:
		return "other"
	}
}

// buildUsagePayload 拼上报 JSON。字段全是受控字符，仍做最小转义以防万一。
func buildUsagePayload(appVersion, core, protocol, deviceID string, tsSec int64) string {
	esc := func(s string) string {
		s = strings.ReplaceAll(s, "\\", "\\\\")
		return strings.ReplaceAll(s, "\"", "\\\"")
	}
	return fmt.Sprintf(
		`{"app_version":"%s","core":"%s","protocol":"%s","device_id":"%s","ts":%d}`,
		esc(appVersion), esc(core), esc(protocol), esc(deviceID), tsSec,
	)
}

// newUsageDeviceID 生成随机匿名设备 ID（UUID v4 形态，不含任何身份信息）。
func newUsageDeviceID() string {
	var b [16]byte
	if _, err := rand.Read(b[:]); err != nil {
		// 随机源不可用时退回时间戳派生（仍不含身份信息；极小概率碰撞只影响计数）。
		return fmt.Sprintf("fallback-%d", time.Now().UnixNano())
	}
	b[6] = (b[6] & 0x0f) | 0x40
	b[8] = (b[8] & 0x3f) | 0x80
	hexed := hex.EncodeToString(b[:])
	return hexed[0:8] + "-" + hexed[8:12] + "-" + hexed[12:16] + "-" + hexed[16:20] + "-" + hexed[20:32]
}

// postUsageJSON 真实上报：POST JSON，返回 HTTP 状态码。
func postUsageJSON(url, body string) (int, error) {
	client := &http.Client{Timeout: 10 * time.Second}
	resp, err := client.Post(url, "application/json", bytes.NewBufferString(body))
	if err != nil {
		return 0, err
	}
	_, _ = io.Copy(io.Discard, resp.Body)
	_ = resp.Body.Close()
	return resp.StatusCode, nil
}

// usageTodayUTC 今天的 UTC 日期（yyyy-MM-dd），用于每天一次去重。
func usageTodayUTC() string {
	return time.Now().UTC().Format("2006-01-02")
}

// currentUsageProtocol 当前选中节点的协议（归一化后）；没选节点或解析失败返回 "none"。
func (a *App) currentUsageProtocol() string {
	a.mu.Lock()
	selected := a.state.SelectedNode
	proxies := a.proxyMaps
	a.mu.Unlock()
	for _, p := range proxies {
		m, ok := p.(map[string]interface{})
		if !ok {
			continue
		}
		name, _ := m["name"].(string)
		if name == selected {
			t, _ := m["type"].(string)
			return normalizeUsageProtocol(t)
		}
	}
	return "none"
}

// maybeReportUsageStats 按规则上报一次（每天一次）。
// - 开关关 → usageDisabled，不发任何请求；
// - 今天已报过 → usageAlreadyReported；
// - 2xx → 记下今天日期，usageReported；
// - 非 2xx 或网络异常 → usageFailed，不记日期，下次再试。
// post 与 today/nowSec 可注入，便于单测；生产调用传 nil/"" 用默认值。
// 必须在后台 goroutine 里调用（内部做网络 I/O）。
func (a *App) maybeReportUsageStats(
	today string,
	nowSec int64,
	post func(url, body string) (int, error),
) usageStatsOutcome {
	if post == nil {
		post = postUsageJSON
	}
	if today == "" {
		today = usageTodayUTC()
	}
	if nowSec == 0 {
		nowSec = time.Now().Unix()
	}
	a.mu.Lock()
	enabled := a.state.UsageStatsEnabled
	lastReport := a.state.UsageStatsLastReport
	deviceID := a.state.UsageStatsDeviceID
	core := normalizeCoreChoice(a.state.CoreChoice)
	a.mu.Unlock()
	if !enabled {
		return usageDisabled
	}
	if lastReport == today {
		return usageAlreadyReported
	}
	if deviceID == "" {
		deviceID = newUsageDeviceID()
		a.mu.Lock()
		a.state.UsageStatsDeviceID = deviceID
		a.mu.Unlock()
		a.saveState()
	}
	protocol := a.currentUsageProtocol()
	body := buildUsagePayload(appVersion, core, protocol, deviceID, nowSec)
	code, err := post(usageStatsReportURL, body)
	if err != nil || code < 200 || code >= 300 {
		return usageFailed
	}
	a.mu.Lock()
	a.state.UsageStatsLastReport = today
	a.mu.Unlock()
	a.saveState()
	return usageReported
}

// apiUsageStats 匿名使用统计开关（/api/usage-stats）。
// GET 返回当前开关；POST {"on": bool} 改开关；打开时立即在后台补发一次。
func apiUsageStats(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		enabled := app.state.UsageStatsEnabled
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": true, "enabled": enabled})
		return
	}
	var req struct {
		On bool `json:"on"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	app.mu.Lock()
	app.state.UsageStatsEnabled = req.On
	app.mu.Unlock()
	app.saveState()
	if req.On {
		go app.maybeReportUsageStats("", 0, nil)
	}
	writeJSON(w, map[string]interface{}{"ok": true, "enabled": req.On})
}
