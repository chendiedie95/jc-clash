package mitm

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func testProxy(t *testing.T) (*Proxy, *Manager, *CA) {
	t.Helper()
	ca, err := GenerateCA()
	if err != nil {
		t.Fatalf("生成 CA 失败：%v", err)
	}
	mgr := NewManager()
	b, err := os.ReadFile(filepath.Join("fixtures", "surge.sgmodule"))
	if err != nil {
		t.Fatalf("读样例失败：%v", err)
	}
	mgr.Add("surge-demo", string(b))
	return &Proxy{
		CA:          ca,
		Engine:      &Engine{Manager: mgr},
		CAInstalled: true,
		Enabled:     true,
		Logger:      log.New(io.Discard, "", 0),
	}, mgr, ca
}

func TestStartRequiresCA(t *testing.T) {
	p, _, _ := testProxy(t)
	p.CAInstalled = false
	if err := p.Start("127.0.0.1:0"); !errors.Is(err, ErrCANotInstalled) {
		t.Fatalf("没装 CA 应报 ErrCANotInstalled，得到 %v", err)
	}
	p.CAInstalled = true
	p.Enabled = false
	if err := p.Start("127.0.0.1:0"); !errors.Is(err, ErrMITMDisabled) {
		t.Fatalf("开关没开应报 ErrMITMDisabled，得到 %v", err)
	}
	p.Enabled = true
	p.CA = nil
	if err := p.Start("127.0.0.1:0"); !errors.Is(err, ErrCANotInstalled) {
		t.Fatalf("CA 为空应报 ErrCANotInstalled，得到 %v", err)
	}
}

func TestPlainHTTPRewrite(t *testing.T) {
	// 上行：回显收到的头与体。
	var upstreamHits int32
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		atomic.AddInt32(&upstreamHits, 1)
		body, _ := io.ReadAll(r.Body)
		fmt.Fprintf(w, `{"ua":%q,"debug":%q,"cookie":%q,"body":%q}`, r.Header.Get("User-Agent"), r.Header.Get("X-Debug-Test"), r.Header.Get("Cookie"), string(body))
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

	// 命中 MITM 域名的明文请求：头重写应生效（User-Agent 被换、Cookie 被删、
	// X-Debug-Test 被加上），且不走 HTTPS。注意用 /v1/other：/v1/feed 会
	// 被样例的透明重写改成 https，plain 上行测不到。
	resp, err := client.Get("http://api.example.com/v1/other")
	if err != nil {
		t.Fatalf("经代理请求失败：%v", err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(resp.Body)
	if !strings.Contains(string(body), `"ua":"JCGoTest/1.0"`) {
		t.Fatalf("上行应看到改写后的 User-Agent，得到 %s", body)
	}
	if !strings.Contains(string(body), `"debug":"1"`) {
		t.Fatalf("上行应看到加上的 X-Debug-Test，得到 %s", body)
	}
	if !strings.Contains(string(body), `"cookie":""`) {
		t.Fatalf("上行不应看到 Cookie，得到 %s", body)
	}
	if atomic.LoadInt32(&upstreamHits) != 1 {
		t.Fatalf("上行应被命中 1 次，得到 %d", upstreamHits)
	}

	// 不在 MITM 表里的域名：原样转发，不改头。
	resp2, err := client.Get("http://other.org/v1/feed")
	if err != nil {
		t.Fatalf("非 MITM 请求失败：%v", err)
	}
	defer resp2.Body.Close()
	body2, _ := io.ReadAll(resp2.Body)
	if !strings.Contains(string(body2), `"ua":"Go-http-client/1.1"`) {
		t.Fatalf("非 MITM 域名不应改头，得到 %s", body2)
	}
}

func TestHTTPSMitmEndToEnd(t *testing.T) {
	// 上行 TLS 服务器：回显头，响应体含 "ad":true（等 Body 重写改掉）。
	var upstreamHits int32
	up := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		atomic.AddInt32(&upstreamHits, 1)
		w.Header().Set("Content-Type", "application/json")
		w.Header().Set("Server", "nginx/1.25")
		fmt.Fprintf(w, `{"ad":true,"ua":%q}`, r.Header.Get("User-Agent"))
	}))
	defer up.Close()
	_, upPort, _ := net.SplitHostPort(strings.TrimPrefix(up.URL, "https://"))

	var logBuf bytes.Buffer
	p, _, ca := testProxy(t)
	p.Logger = log.New(&logBuf, "", 0)
	p.UpstreamDial = func(ctx context.Context, network, addr string) (net.Conn, error) {
		d := &net.Dialer{Timeout: 5 * time.Second}
		return d.DialContext(ctx, network, "127.0.0.1:"+upPort)
	}
	// 只测试用：跳过上行自签证书校验（生产保持默认校验）。
	p.UpstreamTLSConfig = &tls.Config{InsecureSkipVerify: true}
	if err := p.Start("127.0.0.1:0"); err != nil {
		t.Fatalf("启动代理失败：%v", err)
	}
	defer p.Stop()

	// 客户端只信任我们生成的 CA。
	pool := x509.NewCertPool()
	pool.AddCert(ca.Cert)
	proxyURL, _ := url.Parse("http://" + p.Addr())
	client := &http.Client{
		Transport: &http.Transport{
			Proxy:           http.ProxyURL(proxyURL),
			TLSClientConfig: &tls.Config{RootCAs: pool},
		},
	}

	// 1. 正常 MITM：上行看到改写后的 UA，客户端收到改写后的体（ad 变 false，
	//    Server 头被换成 Apache）。
	resp, err := client.Get("https://api.example.com/v1/feed")
	if err != nil {
		t.Fatalf("MITM 请求失败：%v", err)
	}
	body, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if !strings.Contains(string(body), `"ad":false`) {
		t.Fatalf("Body 重写应把 ad 改成 false，得到 %s", body)
	}
	if !strings.Contains(string(body), `"ua":"JCGoTest/1.0"`) {
		t.Fatalf("上行应看到改写后的 User-Agent，得到 %s", body)
	}
	if got := resp.Header.Get("Server"); got != "Apache/1.25" {
		t.Fatalf("响应头重写应把 Server 里的 nginx 换成 Apache，得到 %q", got)
	}
	if atomic.LoadInt32(&upstreamHits) != 1 {
		t.Fatalf("上行应被命中 1 次，得到 %d", upstreamHits)
	}
	st := p.Stats()
	if st.Intercepted != 1 {
		t.Fatalf("Intercepted 计数应为 1，得到 %+v", st)
	}

	// 2. reject-dict：广告接口直接回 {}，上行不应被命中。
	resp2, err := client.Get("https://api.example.com/v1/ads")
	if err != nil {
		t.Fatalf("reject 请求失败：%v", err)
	}
	body2, _ := io.ReadAll(resp2.Body)
	resp2.Body.Close()
	if resp2.StatusCode != 200 || string(body2) != "{}" {
		t.Fatalf("reject-dict 应回 200 + {}，得到 %d %q", resp2.StatusCode, body2)
	}
	if atomic.LoadInt32(&upstreamHits) != 1 {
		t.Fatalf("被拒绝的请求不应到上行，命中数应仍为 1，得到 %d", upstreamHits)
	}

	// 3. 日志里绝不能出现请求/响应内容。
	if strings.Contains(logBuf.String(), "ad") && strings.Contains(logBuf.String(), "JCGoTest") {
		t.Fatalf("代理日志不应记录请求内容，日志为：%s", logBuf.String())
	}
}

func TestHTTPSWithoutCATrustFails(t *testing.T) {
	// 客户端不信任我们的 CA 时，TLS 握手必须失败——证明没有 CA 就
	// 拦截不了，不存在静默拦截。
	up := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprint(w, `{"ok":true}`)
	}))
	defer up.Close()
	_, upPort, _ := net.SplitHostPort(strings.TrimPrefix(up.URL, "https://"))

	p, _, _ := testProxy(t)
	p.UpstreamDial = func(ctx context.Context, network, addr string) (net.Conn, error) {
		d := &net.Dialer{Timeout: 5 * time.Second}
		return d.DialContext(ctx, network, "127.0.0.1:"+upPort)
	}
	p.UpstreamTLSConfig = &tls.Config{InsecureSkipVerify: true}
	if err := p.Start("127.0.0.1:0"); err != nil {
		t.Fatalf("启动代理失败：%v", err)
	}
	defer p.Stop()

	proxyURL, _ := url.Parse("http://" + p.Addr())
	client := &http.Client{
		Transport: &http.Transport{Proxy: http.ProxyURL(proxyURL)},
		Timeout:   10 * time.Second,
	}
	_, err := client.Get("https://api.example.com/v1/feed")
	if err == nil {
		t.Fatal("客户端不信任 CA 时请求应失败（证书校验不通过），却成功了")
	}
	if !strings.Contains(err.Error(), "certificate") && !strings.Contains(err.Error(), "unknown authority") {
		t.Fatalf("失败原因应与证书校验有关，得到：%v", err)
	}
}

func TestConnectPassthroughUntouched(t *testing.T) {
	// 非 MITM 域名的 CONNECT 应原样 TCP 透传：回显服务器收到什么就回什么。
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
	defer conn.Close()
	conn.SetDeadline(time.Now().Add(10 * time.Second))
	fmt.Fprintf(conn, "CONNECT other.org:443 HTTP/1.1\r\nHost: other.org:443\r\n\r\n")
	buf := make([]byte, 1024)
	n, err := conn.Read(buf)
	if err != nil {
		t.Fatalf("读 CONNECT 响应失败：%v", err)
	}
	if !strings.Contains(string(buf[:n]), "200") {
		t.Fatalf("CONNECT 应回 200，得到 %q", buf[:n])
	}
	msg := "hello-passthrough-12345"
	fmt.Fprint(conn, msg)
	n, err = conn.Read(buf)
	if err != nil {
		t.Fatalf("读回显失败：%v", err)
	}
	if string(buf[:n]) != msg {
		t.Fatalf("透传应原样回显，得到 %q", buf[:n])
	}
	st := p.Stats()
	if st.Passthrough != 1 || st.Intercepted != 0 {
		t.Fatalf("非 MITM CONNECT 应计 1 次透传、0 次拦截，得到 %+v", st)
	}
}

type echoServer struct{}

func (e *echoServer) serve(ln net.Listener) {
	for {
		c, err := ln.Accept()
		if err != nil {
			return
		}
		go func(conn net.Conn) {
			defer conn.Close()
			io.Copy(conn, conn)
		}(c)
	}
}
