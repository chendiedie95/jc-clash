// nodeexit_test.go：v2.8.0 逐节点出口探针的单测
// （节流、批量挑选、最小临时配置生成、显示文本）。
package main

import (
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestNodeExit280ShouldProbe(t *testing.T) {
	now := int64(10_000_000)
	// 缓存期内不探（哪怕手动）。
	if shouldProbeNodeExit(true, true, true, now, now-1000) {
		t.Fatal("缓存期内不应重探")
	}
	// 过了 1 小时：手动可探。
	if !shouldProbeNodeExit(false, false, true, now, now-3600*1000-1) {
		t.Fatal("手动触发且缓存过期时应可探")
	}
	// 过了 1 小时：收藏可探。
	if !shouldProbeNodeExit(true, false, false, now, now-3600*1000-1) {
		t.Fatal("收藏节点且缓存过期时应可探")
	}
	// 过了 1 小时：当前分组可探。
	if !shouldProbeNodeExit(false, true, false, now, now-3600*1000-1) {
		t.Fatal("当前分组节点且缓存过期时应可探")
	}
	// 过了 1 小时：既不收藏也不在当前分组、非手动，不探。
	if shouldProbeNodeExit(false, false, false, now, now-3600*1000-1) {
		t.Fatal("普通节点非手动不应自动探")
	}
	// 从没测过（lastProbe=0）：收藏可探。
	if !shouldProbeNodeExit(true, false, false, now, 0) {
		t.Fatal("从没测过的收藏节点应可探")
	}
}

func TestNodeExit280PickBatch(t *testing.T) {
	now := int64(10_000_000)
	cands := []nodeExitCandidate{
		{Name: "普通1"}, {Name: "收藏1", Favorite: true},
		{Name: "分组1", InGroup: true}, {Name: "手动1", Manual: true},
		{Name: "已测", Favorite: true},
	}
	lastProbe := map[string]int64{"已测": now - 1000} // 缓存期内，跳过
	got := pickNodeExitBatch(cands, lastProbe, now)
	want := []string{"手动1", "收藏1", "分组1"}
	if len(got) != len(want) {
		t.Fatalf("批量应为 %v，实际 %v", want, got)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("第 %d 个应为 %q，实际 %q", i, want[i], got[i])
		}
	}
	// 上限 10 个。
	var many []nodeExitCandidate
	for i := 0; i < 15; i++ {
		many = append(many, nodeExitCandidate{Name: "收藏", Favorite: true})
	}
	// 名字要不同才都算候选。
	many = nil
	for i := 0; i < 15; i++ {
		many = append(many, nodeExitCandidate{Name: string(rune('A' + i)), Favorite: true})
	}
	if got := pickNodeExitBatch(many, nil, now); len(got) != 10 {
		t.Fatalf("一批最多 10 个，实际 %d", len(got))
	}
}

func TestNodeExit280TempConfig(t *testing.T) {
	def := map[string]interface{}{
		"name": "节点A", "type": "vless", "server": "1.2.3.4", "port": 443,
	}
	cfg := buildNodeExitTempConfig(def, "节点A", 18080)
	if cfg["mixed-port"] != 18080 {
		t.Fatalf("临时配置 mixed-port 应为 18080，实际 %v", cfg["mixed-port"])
	}
	proxies, ok := cfg["proxies"].([]interface{})
	if !ok || len(proxies) != 1 {
		t.Fatalf("临时配置应只含目标节点一个代理，实际 %v", cfg["proxies"])
	}
	rules, ok := cfg["rules"].([]interface{})
	if !ok || len(rules) != 1 || rules[0] != "MATCH,PROXY" {
		t.Fatalf("临时配置规则应为 MATCH,PROXY，实际 %v", cfg["rules"])
	}
	groups, ok := cfg["proxy-groups"].([]interface{})
	if !ok || len(groups) != 1 {
		t.Fatalf("临时配置应只有一个 PROXY 策略组，实际 %v", cfg["proxy-groups"])
	}
	g, _ := groups[0].(map[string]interface{})
	if g["name"] != "PROXY" || g["type"] != "select" {
		t.Fatalf("策略组应为 PROXY/select，实际 %v", g)
	}
}

func TestNodeExit280DisplayText(t *testing.T) {
	if s := (NodeExitInfo{OK: false}).DisplayText(); s != "未测" {
		t.Fatalf("没测过应显示“未测”，实际 %q", s)
	}
	if s := (NodeExitInfo{OK: true, Country: "美国", Org: "AS55990 Hostinger"}).DisplayText(); s != "美国 · AS55990 Hostinger" {
		t.Fatalf("显示应为“国家 · 运营商”，实际 %q", s)
	}
	if s := (NodeExitInfo{OK: true, Country: "日本"}).DisplayText(); s != "日本" {
		t.Fatalf("无运营商时只显示国家，实际 %q", s)
	}
}

// TestNodeExit280StatusNoDeadlock：v2.8.0 回归——apiStatus 持 app.mu 时
// 调 nodeExitJSON 会自锁死（/api/status 永远不返回，e2e 全挂）。
// 修复后 apiStatus 调不拿锁的 nodeExitJSONLocked；这里跑一次带超时的
// handler，超时没返回就失败（别让死锁把整个 go test 拖死）。
func TestNodeExit280StatusNoDeadlock(t *testing.T) {
	a := &App{state: AppState{NodeExit: map[string]NodeExitInfo{
		"节点A": {Node: "节点A", Country: "美国", Org: "AS123", MaskedIP: "1.2.x.x", OK: true},
	}}}
	defer setTestApp(t, a)()
	done := make(chan string, 1)
	go func() {
		rec := httptest.NewRecorder()
		req := httptest.NewRequest("GET", "/api/status", nil)
		apiStatus(rec, req)
		done <- rec.Body.String()
	}()
	select {
	case body := <-done:
		if !strings.Contains(body, "node_exit") {
			t.Fatalf("/api/status 应含 node_exit，实际：%s", body)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("/api/status 5 秒没返回（疑似自锁死）")
	}
}
