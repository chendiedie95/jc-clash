package main

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"miniclash/coreapi"
)

func TestNormalizeProbeDomain(t *testing.T) {
	ok := []string{"example.com", "https://www.google.com/", "http://sub.example.co.uk:8080/path", "EXAMPLE.COM.", "a.b-cd.example.com"}
	for _, in := range ok {
		if _, err := normalizeProbeDomain(in); err != nil {
			t.Fatalf("应接受 %q: %v", in, err)
		}
	}
	if d, err := normalizeProbeDomain("https://www.Google.com/x?y=1"); err != nil || d != "www.google.com" {
		t.Fatalf("规整结果不对: %q %v", d, err)
	}
	bad := []string{"", "  ", "not a domain", "example", "example..com", "-bad.com", "exa_mple.com"}
	for _, in := range bad {
		if _, err := normalizeProbeDomain(in); err == nil {
			t.Fatalf("应拒绝 %q", in)
		}
	}
}

func TestFetchIP(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprint(w, `{"ip":"203.0.113.7"}`)
	}))
	defer srv.Close()
	ip, ms, err := fetchIP(srv.Client(), srv.URL)
	if err != nil {
		t.Fatalf("fetchIP 失败: %v", err)
	}
	if ip != "203.0.113.7" {
		t.Fatalf("IP 不对: %q", ip)
	}
	if ms < 0 {
		t.Fatalf("耗时不应是 -1（成功时）: %d", ms)
	}
}

func TestFetchIPBadBody(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprint(w, `not json`)
	}))
	defer srv.Close()
	ip, ms, err := fetchIP(srv.Client(), srv.URL)
	if err == nil || ip != "" || ms != -1 {
		t.Fatalf("坏内容应返回未知（ip 为空、ms -1、带错误），实际 ip=%q ms=%d err=%v", ip, ms, err)
	}
}

func TestProbeURL(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(204)
	}))
	defer srv.Close()
	status, ms, err := probeURL(srv.Client(), srv.URL)
	if err != nil || status != 204 || ms < 0 {
		t.Fatalf("探针结果不对: status=%d ms=%d err=%v", status, ms, err)
	}
}

func TestProbeURLTimeout(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		time.Sleep(3 * time.Second)
	}))
	defer srv.Close()
	client := srv.Client()
	client.Timeout = 200 * time.Millisecond
	status, ms, err := probeURL(client, srv.URL)
	if err == nil || status != 0 || ms != -1 {
		t.Fatalf("超时应返回未知（status 0、ms -1、带错误），实际 status=%d ms=%d err=%v", status, ms, err)
	}
}

func TestIsIPv6(t *testing.T) {
	if !isIPv6("2001:db8::1") {
		t.Fatalf("2001:db8::1 应是 IPv6")
	}
	if isIPv6("203.0.113.7") {
		t.Fatalf("203.0.113.7 不应是 IPv6")
	}
	if isIPv6("not-an-ip") {
		t.Fatalf("非法 IP 不应是 IPv6")
	}
}

func TestIpOutcomeV6Filter(t *testing.T) {
	// api64 返回了 IPv4 时，v6 那格应报未知，而不是把 v4 填进 v6
	out := ipOutcomeFrom(func() (string, int64, error) {
		return "203.0.113.7", 12, nil
	}, true)
	if out.IP != "" || out.Ms != -1 || out.Error == "" {
		t.Fatalf("v6 拿到 v4 地址时应报未知，实际 %+v", out)
	}
	out = ipOutcomeFrom(func() (string, int64, error) {
		return "2001:db8::1", 12, nil
	}, true)
	if out.IP != "2001:db8::1" || out.Ms != 12 || out.Error != "" {
		t.Fatalf("v6 正常时应返回 IP，实际 %+v", out)
	}
}

func TestMatchRouteConn(t *testing.T) {
	now := time.Now()
	conns := []coreapi.Connection{
		{ID: "1", Host: "other.com", Rule: "DIRECT", StartedAt: now},
		{ID: "2", Host: "sub.example.com", Rule: "PROXY", Chains: []string{"节点选择", "hk-node"}, StartedAt: now},
		{ID: "3", Host: "example.com", Rule: "PROXY", Chains: []string{"节点选择", "jp-node"}, StartedAt: now},
	}
	c := matchRouteConn("example.com", conns)
	if c == nil || c.ID != "3" {
		t.Fatalf("精确匹配应命中 example.com 那条，实际 %+v", c)
	}
	c = matchRouteConn("sub.example.com", conns)
	if c == nil || c.ID != "2" {
		t.Fatalf("子域名应命中 sub.example.com，实际 %+v", c)
	}
	// 只有子域名连接时，后缀匹配也应命中
	c = matchRouteConn("example.com", conns[:2])
	if c == nil || c.ID != "2" {
		t.Fatalf("无精确匹配时后缀匹配应命中，实际 %+v", c)
	}
	if c := matchRouteConn("nomatch.org", conns); c != nil {
		t.Fatalf("没匹配时应返回 nil，实际 %+v", c)
	}
}
