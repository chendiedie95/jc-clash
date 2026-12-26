package mitm

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func mustRead(t *testing.T, name string) string {
	t.Helper()
	b, err := os.ReadFile(filepath.Join("fixtures", name))
	if err != nil {
		t.Fatalf("读样例失败：%v", err)
	}
	return string(b)
}

func TestParseSurge(t *testing.T) {
	mod := Parse("surge-demo", mustRead(t, "surge.sgmodule"))
	if mod.Format != FormatSurge {
		t.Fatalf("格式应为 surge，得到 %v", mod.Format)
	}
	if mod.Name != "去广告示例" {
		t.Fatalf("名字解析不对：%q", mod.Name)
	}
	if len(mod.Errors) != 0 {
		t.Fatalf("Surge 样例应零错误，得到：%v", mod.Errors)
	}
	if mod.Status() != "ok" {
		t.Fatalf("状态应为 ok，得到 %s", mod.Status())
	}
	if len(mod.Hostnames) != 2 {
		t.Fatalf("MITM 域名应为 2 个（排除项另计），得到 %v", mod.Hostnames)
	}
	if len(mod.Excludes) != 1 || mod.Excludes[0] != "tracker.example.com" {
		t.Fatalf("排除域名解析不对：%v", mod.Excludes)
	}
	if len(mod.URLRewrites) != 4 {
		t.Fatalf("URL 重写应为 4 条，得到 %d", len(mod.URLRewrites))
	}
	kinds := []string{"reject-dict", "reject-200", "302", "header"}
	for i, k := range kinds {
		if mod.URLRewrites[i].Kind != k {
			t.Fatalf("第 %d 条 URL 重写类型应为 %s，得到 %s", i, k, mod.URLRewrites[i].Kind)
		}
	}
	if len(mod.HeaderRws) != 4 {
		t.Fatalf("Header 重写应为 4 条，得到 %d", len(mod.HeaderRws))
	}
	if mod.HeaderRws[0].Op != "header-add" || mod.HeaderRws[0].Field != "X-Debug-Test" {
		t.Fatalf("第一条 Header 重写不对：%+v", mod.HeaderRws[0])
	}
	if mod.HeaderRws[3].Op != "header-replace-regex" || mod.HeaderRws[3].Direction != "http-response" {
		t.Fatalf("第四条 Header 重写不对：%+v", mod.HeaderRws[3])
	}
	if len(mod.BodyRws) != 1 || mod.BodyRws[0].Op != "body-replace-regex" {
		t.Fatalf("Body 重写应为 1 条 body-replace-regex，得到 %+v", mod.BodyRws)
	}
	if len(mod.MapLocals) != 1 || string(mod.MapLocals[0].Body) != `{"mock":true}` {
		t.Fatalf("map-local 解析不对：%+v", mod.MapLocals)
	}
	if len(mod.Scripts) != 1 {
		t.Fatalf("脚本应为 1 条，得到 %d", len(mod.Scripts))
	}
	if mod.Scripts[0].Executable {
		t.Fatal("脚本 Executable 必须恒为 false（本版不执行脚本）")
	}
	if mod.Scripts[0].Type != "http-response" || !mod.Scripts[0].RequiresBody {
		t.Fatalf("脚本字段解析不对：%+v", mod.Scripts[0])
	}
	if ip, ok := mod.Hosts["api.example.com"]; !ok || ip != "127.0.0.1" {
		t.Fatalf("[Host] 解析不对：%v", mod.Hosts)
	}
	if len(mod.Rules) != 1 {
		t.Fatalf("[Rule] 应保留 1 行，得到 %v", mod.Rules)
	}
}

func TestParseQuanX(t *testing.T) {
	mod := Parse("quanx-demo", mustRead(t, "quanx.conf"))
	if mod.Format != FormatQuanX {
		t.Fatalf("格式应为 quantumult-x，得到 %v", mod.Format)
	}
	if len(mod.Errors) != 0 {
		t.Fatalf("QuanX 样例应零错误，得到：%v", mod.Errors)
	}
	if len(mod.Hostnames) != 2 {
		t.Fatalf("MITM 域名应为 2 个，得到 %v", mod.Hostnames)
	}
	if len(mod.URLRewrites) != 3 {
		t.Fatalf("URL 重写应为 3 条（reject-dict、reject-200、302），得到 %d：%+v", len(mod.URLRewrites), mod.URLRewrites)
	}
	if len(mod.MapLocals) != 1 || mod.MapLocals[0].Status != 200 || string(mod.MapLocals[0].Body) != `{"echo":true}` {
		t.Fatalf("script-echo-response 应转成 map-local：%+v", mod.MapLocals)
	}
	if len(mod.Scripts) != 1 || mod.Scripts[0].Type != "script-response-body" {
		t.Fatalf("脚本应为 1 条 script-response-body，得到 %+v", mod.Scripts)
	}
	if len(mod.HeaderRws) != 2 {
		t.Fatalf("QuanX 头重写应解析成 2 条结构化规则，得到 %+v", mod.HeaderRws)
	}
	if mod.HeaderRws[0].Op != "header-replace" || mod.HeaderRws[0].Field != "User-Agent" || mod.HeaderRws[0].Value != "QuanXTest/1.0" {
		t.Fatalf("QuanX 请求头重写解析不对：%+v", mod.HeaderRws[0])
	}
	if mod.HeaderRws[1].Direction != "http-response" || mod.HeaderRws[1].Field != "Server" || mod.HeaderRws[1].Value != "JCGo" {
		t.Fatalf("QuanX 响应头重写解析不对：%+v", mod.HeaderRws[1])
	}
	if len(mod.BodyRws) != 1 {
		t.Fatalf("QuanX response-body 应解析成 1 条 Body 重写，得到 %d", len(mod.BodyRws))
	}
	if len(mod.Warnings) == 0 {
		t.Fatal("filter_local 应产生一条“只记录不执行”的警告")
	}
}

func TestParseBad(t *testing.T) {
	mod := Parse("bad", mustRead(t, "bad.sgmodule"))
	if mod.Status() != "failed" {
		t.Fatal("坏格式模块状态应为 failed")
	}
	if len(mod.Errors) < 5 {
		t.Fatalf("坏格式样例至少应有 5 个错误（域名、未知类型、坏正则、未知头操作、http 脚本、坏 IP），得到 %d：%v", len(mod.Errors), mod.Errors)
	}
	// 错规则跳过、对规则照常用：reject-200 那条应还在。
	found := false
	for _, r := range mod.URLRewrites {
		if r.Kind == "reject-200" {
			found = true
		}
	}
	if !found {
		t.Fatal("坏模块里对的那条 reject-200 规则应保留")
	}
	if len(mod.Hosts) != 0 {
		t.Fatal("坏 IP 的 [Host] 行应被丢弃")
	}
}

func TestMatchHostname(t *testing.T) {
	pos := []string{"api.example.com", "*.ads.example.com"}
	ex := []string{"tracker.example.com"}
	dis := []string{"safe.example.com"}
	cases := []struct {
		host string
		want bool
	}{
		{"api.example.com", true},
		{"x.ads.example.com", true},
		{"ads.example.com", false}, // *.ads.example.com 不含裸域
		{"tracker.example.com", false},
		{"safe.example.com", false},
		{"other.org", false},
	}
	for _, c := range cases {
		if got := MatchHostname(c.host, pos, ex, dis); got != c.want {
			t.Errorf("MatchHostname(%q) = %v，想要 %v", c.host, got, c.want)
		}
	}
	// * 兜底：单独测。
	if !MatchHostname("anything.example", []string{"*"}, nil, nil) {
		t.Error("`*` 应命中任意域名")
	}
	if MatchHostname("a.b.example.com", []string{"*.example.com"}, nil, nil) != true {
		t.Error("*.example.com 应命中 a.b.example.com")
	}
}

func TestManagerEnableRules(t *testing.T) {
	mgr := NewManager()
	bad := mgr.Add("bad", mustRead(t, "bad.sgmodule"))
	if bad.Status() != "failed" {
		t.Fatal("bad 模块应为 failed")
	}
	if err := mgr.SetEnabled("bad", true); err == nil {
		t.Fatal("failed 的模块不允许启用，应报错")
	}
	good := mgr.Add("good", mustRead(t, "surge.sgmodule"))
	if good.Status() != "ok" {
		t.Fatal("好模块应为 ok")
	}
	if !mgr.MatchesMITM("api.example.com") {
		t.Fatal("启用后 api.example.com 应在 MITM 范围内")
	}
	if err := mgr.SetEnabled("good", false); err != nil {
		t.Fatalf("停用失败：%v", err)
	}
	if mgr.MatchesMITM("api.example.com") {
		t.Fatal("停用后 api.example.com 不应在 MITM 范围内")
	}
	if ip, ok := mgr.ResolveHost("api.example.com"); ok {
		t.Fatalf("停用后 [Host] 映射应失效，得到 %s", ip)
	}
	if err := mgr.SetEnabled("good", true); err != nil {
		t.Fatalf("重新启用失败：%v", err)
	}
	if ip, ok := mgr.ResolveHost("api.example.com"); !ok || ip != "127.0.0.1" {
		t.Fatalf("[Host] 映射不对：%s %v", ip, ok)
	}
	if err := mgr.SetEnabled("no-such", true); err == nil {
		t.Fatal("对不存在的模块启用应报错")
	}
	if !strings.Contains(mgr.Get("good").Name, "去广告") {
		t.Fatal("Get 应取回模块")
	}
}
