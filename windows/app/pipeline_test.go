// pipeline_test.go：v2.8.0 轻量配置管道的单测
// （步骤校验、prepend/append 顺序与开关、raw-yaml 合并与受保护键、两级顺序）。
package main

import (
	"testing"
)

func TestPipeline280Validate(t *testing.T) {
	// 未知 kind（含 JS）拒绝。
	if err := ValidatePipelineStep(PipelineStep{Kind: "js", Content: "x=1", Enabled: true, Level: "global"}); err == nil {
		t.Fatal("JS 步骤应被拒绝")
	}
	if err := ValidatePipelineStep(PipelineStep{Kind: "weird", Content: "x", Enabled: true, Level: "global"}); err == nil {
		t.Fatal("未知 kind 应被拒绝")
	}
	// 空内容拒绝。
	if err := ValidatePipelineStep(PipelineStep{Kind: PipelineKindPrepend, Content: "  ", Enabled: true, Level: "global"}); err == nil {
		t.Fatal("空内容应被拒绝")
	}
	// 规则行少于三段（MATCH/FINAL 两段除外）或含 ,, 拒绝。
	if err := ValidatePipelineStep(PipelineStep{Kind: PipelineKindAppend, Content: "DOMAIN-SUFFIX", Enabled: true, Level: "global"}); err == nil {
		t.Fatal("只有一段的规则行应被拒绝")
	}
	if err := ValidatePipelineStep(PipelineStep{Kind: PipelineKindAppend, Content: "DOMAIN-SUFFIX,example.com", Enabled: true, Level: "global"}); err == nil {
		t.Fatal("缺策略的两段规则行应被拒绝")
	}
	if err := ValidatePipelineStep(PipelineStep{Kind: PipelineKindAppend, Content: "MATCH,PROXY,EXTRA", Enabled: true, Level: "global"}); err == nil {
		t.Fatal("MATCH 三段应被拒绝（MATCH 只有两段）")
	}
	// MATCH 两段合法。
	if err := ValidatePipelineStep(PipelineStep{Kind: PipelineKindAppend, Content: "MATCH,PROXY", Enabled: true, Level: "global"}); err != nil {
		t.Fatalf("MATCH 两段应通过，实际：%v", err)
	}
	if err := ValidatePipelineStep(PipelineStep{Kind: PipelineKindAppend, Content: "DOMAIN-SUFFIX,,DIRECT", Enabled: true, Level: "global"}); err == nil {
		t.Fatal("含 ,, 的规则行应被拒绝")
	}
	// raw-yaml 解析失败或顶层非映射拒绝。
	if err := ValidatePipelineStep(PipelineStep{Kind: PipelineKindRawYAML, Content: "a: [unclosed", Enabled: true, Level: "global"}); err == nil {
		t.Fatal("解析失败的 raw-yaml 应被拒绝")
	}
	if err := ValidatePipelineStep(PipelineStep{Kind: PipelineKindRawYAML, Content: "- a\n- b\n", Enabled: true, Level: "global"}); err == nil {
		t.Fatal("顶层非映射的 raw-yaml 应被拒绝")
	}
	// 合法步骤通过。
	for _, st := range []PipelineStep{
		{Kind: PipelineKindPrepend, Content: "DOMAIN-SUFFIX,example.com,DIRECT", Enabled: true, Level: "global"},
		{Kind: PipelineKindAppend, Content: "DOMAIN-KEYWORD,ads,REJECT\nIP-CIDR,1.2.3.0/24,DIRECT", Enabled: true, Level: "sub:订阅1"},
		{Kind: PipelineKindRawYAML, Content: "dns:\n  enable: true\n", Enabled: true, Level: "global"},
	} {
		if err := ValidatePipelineStep(st); err != nil {
			t.Fatalf("合法步骤应通过（%+v），实际：%v", st, err)
		}
	}
}

func TestPipeline280RuleSteps(t *testing.T) {
	base := []string{"MATCH,PROXY"}
	steps := []PipelineStep{
		{Kind: PipelineKindPrepend, Content: "DOMAIN-SUFFIX,a.com,DIRECT", Enabled: true},
		{Kind: PipelineKindPrepend, Content: "DOMAIN-SUFFIX,b.com,DIRECT", Enabled: true},
		{Kind: PipelineKindAppend, Content: "DOMAIN-SUFFIX,c.com,REJECT", Enabled: true},
		{Kind: PipelineKindAppend, Content: "DOMAIN-SUFFIX,d.com,REJECT", Enabled: false}, // 关掉的跳过
	}
	got := ApplyPipelineRuleSteps(base, steps)
	want := []string{
		"DOMAIN-SUFFIX,a.com,DIRECT",
		"DOMAIN-SUFFIX,b.com,DIRECT",
		"MATCH,PROXY",
		"DOMAIN-SUFFIX,c.com,REJECT",
	}
	if len(got) != len(want) {
		t.Fatalf("规则应用后应为 %v，实际 %v", want, got)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("第 %d 条应为 %q，实际 %q（完整：%v）", i, want[i], got[i], got)
		}
	}
}

func TestPipeline280MergeRawYAML(t *testing.T) {
	base := map[string]interface{}{
		"rules":   []string{"MATCH,PROXY"},
		"proxies": []string{"节点A"},
		"dns":     map[string]interface{}{"enable": true, "nameserver": []interface{}{"1.1.1.1"}},
		"mode":    "rule",
	}
	raw := "rules:\n  - DOMAIN-SUFFIX,ads.com,REJECT\nproxies: [节点B]\ndns:\n  nameserver: [8.8.8.8]\n  ipv6: false\nmode: global\nipv6: true\n"
	if err := MergePipelineRawYAML(base, raw); err != nil {
		t.Fatalf("合并不应报错：%v", err)
	}
	got := base
	rules, _ := got["rules"].([]string)
	if len(rules) != 2 || rules[1] != "DOMAIN-SUFFIX,ads.com,REJECT" {
		t.Fatalf("rules 应追加，实际 %v", got["rules"])
	}
	proxies, _ := got["proxies"].([]string)
	if len(proxies) != 1 || proxies[0] != "节点A" {
		t.Fatalf("受保护键 proxies 不应被改，实际 %v", got["proxies"])
	}
	if got["mode"] != "global" {
		t.Fatalf("mode 不在受保护键里，应被 raw-yaml 覆盖，实际 %v", got["mode"])
	}
	dns, _ := got["dns"].(map[string]interface{})
	if dns["enable"] != true || dns["ipv6"] != false {
		t.Fatalf("dns 应一层深合并，实际 %v", dns)
	}
	if got["ipv6"] != true {
		t.Fatalf("普通键应覆盖，实际 ipv6=%v", got["ipv6"])
	}
}

func TestPipeline280StepsFor(t *testing.T) {
	steps := []PipelineStep{
		{Kind: PipelineKindAppend, Content: "DOMAIN-SUFFIX,sub.com,DIRECT", Enabled: true, Level: "sub:订阅1"},
		{Kind: PipelineKindPrepend, Content: "DOMAIN-SUFFIX,g.com,DIRECT", Enabled: true, Level: "global"},
		{Kind: PipelineKindAppend, Content: "DOMAIN-SUFFIX,off.com,DIRECT", Enabled: false, Level: "global"},
		{Kind: PipelineKindAppend, Content: "DOMAIN-SUFFIX,other.com,DIRECT", Enabled: true, Level: "sub:订阅2"},
	}
	got := pipelineStepsFor(steps, "订阅1")
	if len(got) != 2 {
		t.Fatalf("订阅1 应只拿到全局 + 本订阅的开启步骤，共 2 条，实际 %d：%+v", len(got), got)
	}
	if got[0].Level != "global" || got[1].Level != "sub:订阅1" {
		t.Fatalf("顺序应为全局先、单订阅后，实际 %+v", got)
	}
}
