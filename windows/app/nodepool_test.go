package main

import (
	"strings"
	"testing"
)

func testNodePoolProxy(name, typ, server string, port int, uuid string) map[string]interface{} {
	return map[string]interface{}{
		"name": name, "type": typ, "server": server, "port": port, "uuid": uuid,
	}
}

func TestNodePoolFingerprintStable(t *testing.T) {
	a := testNodePoolProxy("香港-01", "vless", "1.2.3.4", 443, "u-111")
	b := testNodePoolProxy("香港-01-改名", "vless", "1.2.3.4", 443, "u-111")
	if nodeFingerprint(a) != nodeFingerprint(b) {
		t.Fatal("改名不改指纹")
	}
	if nodeIDFor(a) != nodeIDFor(b) {
		t.Fatal("改名不断链，ID 应相同")
	}
	if !strings.HasPrefix(nodeIDFor(a), "n-") || len(nodeIDFor(a)) != 14 {
		t.Fatalf("ID 格式应为 n- + 12 位十六进制，实际 %q", nodeIDFor(a))
	}
	c := testNodePoolProxy("香港-01", "vless", "1.2.3.4", 443, "u-222")
	if nodeIDFor(a) == nodeIDFor(c) {
		t.Fatal("uuid 不同 ID 应不同")
	}
	d := testNodePoolProxy("香港-01", "vless", "5.6.7.8", 443, "u-111")
	if nodeIDFor(a) == nodeIDFor(d) {
		t.Fatal("服务器不同 ID 应不同")
	}
}

func TestNodePoolRefreshRename(t *testing.T) {
	p := newNodePool(nil)
	now := int64(10_000_000)
	r1 := p.refresh("subA", []interface{}{
		testNodePoolProxy("香港-01", "vless", "1.2.3.4", 443, "u-111"),
		testNodePoolProxy("日本-01", "vless", "2.3.4.5", 443, "u-222"),
	}, now)
	if r1.Added != 2 || r1.Kept != 0 {
		t.Fatalf("首次刷新应 2 新增，实际 added=%d kept=%d", r1.Added, r1.Kept)
	}
	if len(p.entries()) != 2 {
		t.Fatalf("池里应 2 条，实际 %d", len(p.entries()))
	}
	r2 := p.refresh("subA", []interface{}{
		testNodePoolProxy("香港-01-新", "vless", "1.2.3.4", 443, "u-111"),
		testNodePoolProxy("日本-01", "vless", "2.3.4.5", 443, "u-222"),
	}, now+1000)
	if r2.Added != 0 || r2.Kept != 2 {
		t.Fatalf("改名后刷新应 0 新增 2 保留，实际 added=%d kept=%d", r2.Added, r2.Kept)
	}
	if r2.Renamed["香港-01"] != "香港-01-新" {
		t.Fatalf("刷新应认出改名，实际 %v", r2.Renamed)
	}
	if len(r2.Removed) != 0 {
		t.Fatalf("改名不算消失，实际 %v", r2.Removed)
	}
	if len(p.entries()) != 2 {
		t.Fatalf("改名后池里应还是 2 条，实际 %d", len(p.entries()))
	}
	// 第二次同样刷新不再重复报改名
	r3 := p.refresh("subA", []interface{}{
		testNodePoolProxy("香港-01-新", "vless", "1.2.3.4", 443, "u-111"),
		testNodePoolProxy("日本-01", "vless", "2.3.4.5", 443, "u-222"),
	}, now+2000)
	if len(r3.Renamed) != 0 {
		t.Fatalf("重复刷新不应再报改名，实际 %v", r3.Renamed)
	}
}

func TestNodePoolRefreshSameNameNewNode(t *testing.T) {
	p := newNodePool(nil)
	now := int64(20_000_000)
	p.refresh("subA", []interface{}{
		testNodePoolProxy("香港-01", "vless", "1.2.3.4", 443, "u-111"),
	}, now)
	oldID := nodeIDFor(testNodePoolProxy("香港-01", "vless", "1.2.3.4", 443, "u-111"))
	r := p.refresh("subA", []interface{}{
		testNodePoolProxy("香港-01", "vless", "1.2.3.4", 443, "u-999"),
	}, now+1000)
	newID := nodeIDFor(testNodePoolProxy("香港-01", "vless", "1.2.3.4", 443, "u-999"))
	if oldID == newID {
		t.Fatal("同名换节点 ID 应不同")
	}
	if r.Added != 1 {
		t.Fatalf("同名换节点应算 1 个新增，实际 %d", r.Added)
	}
	if len(r.Renamed) != 0 {
		t.Fatalf("同名换节点不算改名，实际 %v", r.Renamed)
	}
	if len(p.entries()) != 2 {
		t.Fatalf("旧节点记录应保留，池里应 2 条，实际 %d", len(p.entries()))
	}
	r2 := p.refresh("subA", []interface{}{}, now+2000)
	found := false
	for _, n := range r2.Removed {
		if n == "香港-01" {
			found = true
		}
	}
	if !found {
		t.Fatalf("订阅删节点后应报消失，实际 %v", r2.Removed)
	}
}

func TestNodePoolComposedGroup(t *testing.T) {
	p := newNodePool(nil)
	now := int64(30_000_000)
	p.refresh("subA", []interface{}{
		testNodePoolProxy("香港-01", "vless", "1.2.3.4", 443, "u-111"),
		testNodePoolProxy("日本-01", "vless", "2.3.4.5", 443, "u-222"),
	}, now)
	p.refresh("subB", []interface{}{
		testNodePoolProxy("美国-01", "vless", "9.9.9.9", 443, "u-333"),
	}, now)
	idHk := nodeIDFor(testNodePoolProxy("香港-01", "vless", "1.2.3.4", 443, "u-111"))
	idUs := nodeIDFor(testNodePoolProxy("美国-01", "vless", "9.9.9.9", 443, "u-333"))
	g := ComposedGroup{Name: "我的组合", Type: "url-test", MemberIDs: []string{idHk, idUs, "n-deadbeef0000"}}
	allNames := []string{"香港-01", "日本-01", "美国-01"}
	names, dropped := g.resolveMembers(p, allNames)
	if len(names) != 2 || names[0] != "香港-01" || names[1] != "美国-01" {
		t.Fatalf("跨订阅按 ID 解析成名字失败，实际 %v", names)
	}
	if dropped != 1 {
		t.Fatalf("不在的成员应丢掉并计数 1，实际 %d", dropped)
	}
	m := g.toGroupMap(names)
	if m["name"] != "我的组合" || m["type"] != "url-test" {
		t.Fatalf("转配置名字类型不对：%v", m)
	}
	if m["url"] == nil {
		t.Fatal("url-test 应带测速地址")
	}
	g2 := ComposedGroup{Name: "手动组", Type: "select", MemberIDs: []string{idHk}}
	if _, ok := g2.toGroupMap([]string{"香港-01"})["url"]; ok {
		t.Fatal("select 不应带测速地址")
	}
}

func TestNodePoolValidateGroup(t *testing.T) {
	p := newNodePool(nil)
	now := int64(40_000_000)
	p.refresh("subA", []interface{}{
		testNodePoolProxy("香港-01", "vless", "1.2.3.4", 443, "u-111"),
	}, now)
	idHk := nodeIDFor(testNodePoolProxy("香港-01", "vless", "1.2.3.4", 443, "u-111"))
	ok := ComposedGroup{Name: "我的组合", Type: "select", MemberIDs: []string{idHk}}
	if err := validateComposedGroup(ok, p, []string{"香港-01"}); err != nil {
		t.Fatalf("合法分组应校验通过：%v", err)
	}
	if err := validateComposedGroup(ComposedGroup{Name: "GLOBAL", Type: "select", MemberIDs: []string{idHk}}, p, []string{"香港-01"}); err == nil {
		t.Fatal("名字撞内置组应不通过")
	}
	if err := validateComposedGroup(ComposedGroup{Name: "x", Type: "fallback", MemberIDs: []string{idHk}}, p, []string{"香港-01"}); err == nil {
		t.Fatal("拼装分组只支持 select/url-test")
	}
	if err := validateComposedGroup(ComposedGroup{Name: "x", Type: "select", MemberIDs: nil}, p, []string{"香港-01"}); err == nil {
		t.Fatal("空成员应不通过")
	}
	if err := validateComposedGroup(ComposedGroup{Name: "x", Type: "select", MemberIDs: []string{"n-deadbeef0000"}}, p, []string{"香港-01"}); err == nil || !strings.Contains(err.Error(), "不在当前订阅") {
		t.Fatalf("成员全不在时应报错说明原因，实际 %v", err)
	}
}

func TestNodePoolEntriesRoundTrip(t *testing.T) {
	p := newNodePool(nil)
	now := int64(50_000_000)
	p.refresh("subA", []interface{}{
		testNodePoolProxy("香港-01", "vless", "1.2.3.4", 443, "u-111"),
		testNodePoolProxy("日本-01", "vless", "2.3.4.5", 443, "u-222"),
	}, now)
	entries := p.entries()
	p2 := newNodePool(entries)
	if len(p2.entries()) != 2 {
		t.Fatalf("池重建后应 2 条，实际 %d", len(p2.entries()))
	}
	if p2.idForName("subA", "香港-01") != nodeIDFor(testNodePoolProxy("香港-01", "vless", "1.2.3.4", 443, "u-111")) {
		t.Fatal("池重建后 lock 应能按名字认节点")
	}
}
