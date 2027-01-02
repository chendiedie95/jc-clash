package mitm

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"
)

// v3.0：代理实录 Flows（回环端到端：明文 HTTP、HTTPS MITM、CONNECT 透传）。

func TestFlowsHTTPRecorded(t *testing.T) {
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		fmt.Fprint(w, `{"ok":true}`)
	}))
	defer up.Close()
	_, upPort, _ := net.SplitHostPort(strings.TrimPrefix(up.URL, "http://"))

	p, _, _ := testProxy(t)
	p.UpstreamDial = func(ctx context.Context, network, addr string) (net.Conn, error) {
		d := &net.Dialer{Timeout: 5 * time.Second}
		return d.DialContext(ctx, network, "127.0.0.1:"+upPort)
	}
	if err := p.Start("127.0.0.1:0"); err != nil {
		t.Fatalf("启动代理失败：%v", err)
	}
	defer p.Stop()

	proxyURL, _ := url.Parse("http://" + p.Addr())
	client := &http.Client{Transport: &http.Transport{Proxy: http.ProxyURL(proxyURL)}}
	// 查询串里带敏感 token：Flows 里绝不能出现。
	resp, err := client.Get("http://api.example.com/v1/other?token=secret123&x=1")
	if err != nil {
		t.Fatalf("经代理请求失败：%v", err)
	}
	io.ReadAll(resp.Body)
	resp.Body.Close()

	flows := p.Flows().Snapshot()
	if len(flows) != 1 {
		t.Fatalf("应记 1 条 Flow，得到 %d", len(flows))
	}
	f := flows[0]
	if f.Method != "GET" || f.Host != "api.example.com" {
		t.Fatalf("方法/域名不对，得到 %+v", f)
	}
	if f.Path != "/v1/other" {
		t.Fatalf("路径不应含查询串，得到 %q", f.Path)
	}
	if strings.Contains(f.Path, "secret123") {
		t.Fatalf("Flow 里绝不能出现查询串里的 token，得到 %q", f.Path)
	}
	if f.Status != 200 || f.Kind != FlowKindHTTP || !f.Intercepted {
		t.Fatalf("状态/类型/拦截标记不对，得到 %+v", f)
	}
	if len(f.Rules) == 0 {
		t.Fatalf("api.example.com 的头重写应被标出来，得到 %v", f.Rules)
	}
	if f.DurationMs < 0 {
		t.Fatalf("耗时不应为负，得到 %d", f.DurationMs)
	}
}

func TestFlowsHTTPSIntercepted(t *testing.T) {
	up := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		fmt.Fprint(w, `{"ad":true}`)
	}))
	defer up.Close()
	_, upPort, _ := net.SplitHostPort(strings.TrimPrefix(up.URL, "https://"))

	p, _, ca := testProxy(t)
	p.UpstreamDial = func(ctx context.Context, network, addr string) (net.Conn, error) {
		d := &net.Dialer{Timeout: 5 * time.Second}
		return d.DialContext(ctx, network, "127.0.0.1:"+upPort)
	}
	p.UpstreamTLSConfig = &tls.Config{InsecureSkipVerify: true}
	if err := p.Start("127.0.0.1:0"); err != nil {
		t.Fatalf("启动代理失败：%v", err)
	}
	defer p.Stop()

	pool := x509.NewCertPool()
	pool.AddCert(ca.Cert)
	proxyURL, _ := url.Parse("http://" + p.Addr())
	client := &http.Client{Transport: &http.Transport{
		Proxy:           http.ProxyURL(proxyURL),
		TLSClientConfig: &tls.Config{RootCAs: pool},
	}}
	resp, err := client.Get("https://api.example.com/v1/feed")
	if err != nil {
		t.Fatalf("MITM 请求失败：%v", err)
	}
	io.ReadAll(resp.Body)
	resp.Body.Close()

	flows := p.Flows().Snapshot()
	if len(flows) != 1 {
		t.Fatalf("应记 1 条 Flow，得到 %d", len(flows))
	}
	f := flows[0]
	if f.Scheme != "https" || f.Kind != FlowKindHTTPS || !f.Intercepted {
		t.Fatalf("HTTPS Flow 应标 https/拦截，得到 %+v", f)
	}
	if f.Status != 200 {
		t.Fatalf("状态应为 200，得到 %d", f.Status)
	}
	if len(f.Rules) == 0 {
		t.Fatalf("v1/feed 的重写规则应被标出来，得到 %v", f.Rules)
	}
	// SSE 判定：上行返回 event-stream 时 kind 应为 sse（用 DetectKind 单独验，
	// 这里只验 Flow 里的 Content-Type 不进记录：响应体绝不存）。
	if f.RespBytes <= 0 {
		t.Fatalf("响应字节数应大于 0，得到 %d", f.RespBytes)
	}
}

func TestFlowsTunnelRecorded(t *testing.T) {
	echo := &echoServer{}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("起回显服务器失败：%v", err)
	}
	defer ln.Close()
	go echo.serve(ln)
	_, echoPort, _ := net.SplitHostPort(ln.Addr().String())

	p, _, _ := testProxy(t)
	p.UpstreamDial = func(ctx context.Context, network, addr string) (net.Conn, error) {
		d := &net.Dialer{Timeout: 5 * time.Second}
		return d.DialContext(ctx, network, "127.0.0.1:"+echoPort)
	}
	if err := p.Start("127.0.0.1:0"); err != nil {
		t.Fatalf("启动代理失败：%v", err)
	}
	defer p.Stop()

	conn, err := net.Dial("tcp", p.Addr())
	if err != nil {
		t.Fatalf("连代理失败：%v", err)
	}
	conn.SetDeadline(time.Now().Add(10 * time.Second))
	fmt.Fprintf(conn, "CONNECT other.org:443 HTTP/1.1\r\nHost: other.org:443\r\n\r\n")
	buf := make([]byte, 1024)
	n, err := conn.Read(buf)
	if err != nil || !strings.Contains(string(buf[:n]), "200") {
		t.Fatalf("CONNECT 应回 200，得到 %q / %v", buf[:n], err)
	}
	msg := "hello-tunnel-flow"
	fmt.Fprint(conn, msg)
	n, err = conn.Read(buf)
	if err != nil || string(buf[:n]) != msg {
		t.Fatalf("透传应原样回显，得到 %q / %v", buf[:n], err)
	}
	conn.Close()
	// 等透传两头的 pipe 收尾、Flow 补上字节与耗时（最多等 2 秒）。
	deadline := time.Now().Add(2 * time.Second)
	var f *Flow
	for time.Now().Before(deadline) {
		flows := p.Flows().Snapshot()
		if len(flows) == 1 && flows[0].RespBytes > 0 {
			f = flows[0]
			break
		}
		time.Sleep(50 * time.Millisecond)
	}
	if f == nil {
		t.Fatalf("透传 Flow 没记上或字节数没补上，当前：%v", p.Flows().Snapshot())
	}
	if f.Kind != FlowKindTunnel || f.Intercepted {
		t.Fatalf("透传 Flow 应为 tunnel/不拦截，得到 %+v", f)
	}
	if f.Host != "other.org" {
		t.Fatalf("透传 Flow 域名应为 other.org，得到 %q", f.Host)
	}
	if f.ReqBytes != int64(len(msg)) || f.RespBytes != int64(len(msg)) {
		t.Fatalf("透传字节数应各为 %d，得到上行 %d / 下行 %d", len(msg), f.ReqBytes, f.RespBytes)
	}
	if len(f.Rules) != 0 {
		t.Fatalf("透传 Flow 不应有命中规则，得到 %v", f.Rules)
	}
}
