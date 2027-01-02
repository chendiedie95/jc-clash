package mitm

import (
	"bufio"
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"
)

// ErrCANotInstalled：CA 没装好时拒绝启动 MITM。绝不静默拦截。
var ErrCANotInstalled = errors.New("MITM 未开启：自签 CA 还没安装并信任。请先在设置里生成 CA、按指纹核对后安装到系统信任列表，再打开 MITM 开关")

// ErrMITMDisabled：开关没开。
var ErrMITMDisabled = errors.New("MITM 开关没开")

// Proxy 是本地 MITM 代理：
//   - 明文 HTTP：按引擎规则重写后转发；
//   - HTTPS（CONNECT）：只对已启用模块 MITM 域名表里的 host 做 TLS 终结，
//     其余 host 原样 TCP 透传，绝不拦截；
//   - 上行出口由 UpstreamDial 决定：生产环境应指向 mihomo 混合端口
//     （SOCKS5/HTTP），让流量继续走代理；单测里直接拨测。
//
// 日志只记计数与主机名，不记 URL 查询串、不记请求体/响应体。
type Proxy struct {
	CA          *CA
	Engine      *Engine
	CAInstalled bool // 用户是否已安装并信任 CA
	Enabled     bool // MITM 总开关（默认 false）

	// UpstreamDial 是上行拨号。nil 时用直连 net.Dialer。
	UpstreamDial func(ctx context.Context, network, addr string) (net.Conn, error)

	// UpstreamTLSConfig 是上行 TLS 配置（仅测试用；生产保持 nil，
	// 用系统根证书校验上行，绝不跳过校验）。
	UpstreamTLSConfig *tls.Config

	Logger *log.Logger

	// Flows 是抓到的流量记录（v3.0：只记元数据，环形缓冲 200 条）。
	flows   *FlowStore
	flowsMu sync.Mutex

	mu    sync.Mutex
	stats Stats
	srv   *http.Server
	ln    net.Listener
}

// Flows 返回流量记录库（按需建；独立锁，不与 stats 的 p.mu 混用）。
func (p *Proxy) Flows() *FlowStore {
	p.flowsMu.Lock()
	defer p.flowsMu.Unlock()
	if p.flows == nil {
		p.flows = &FlowStore{}
	}
	return p.flows
}

// recordFlow 记一条已完成的流量（只记元数据，不记查询串与正文）。
func (p *Proxy) recordFlow(f *Flow) {
	p.Flows().Add(f)
}

// Stats 是代理计数（只计数，不含任何内容）。
type Stats struct {
	Requests    int // 收到的请求数
	Intercepted int // 做过 TLS 终结的 CONNECT 数
	Passthrough int // 非 MITM 域名直接透传的 CONNECT 数
	Rejected    int // 被规则拒绝的请求数
	Errors      int
}

// Stats 返回当前计数快照。
func (p *Proxy) Stats() Stats {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.stats
}

func (p *Proxy) logf(format string, args ...any) {
	if p.Logger != nil {
		p.Logger.Printf(format, args...)
	}
}

func (p *Proxy) bump(f func(*Stats)) {
	p.mu.Lock()
	defer p.mu.Unlock()
	f(&p.stats)
}

func (p *Proxy) dialer() func(ctx context.Context, network, addr string) (net.Conn, error) {
	if p.UpstreamDial != nil {
		return p.UpstreamDial
	}
	d := &net.Dialer{Timeout: 10 * time.Second}
	return d.DialContext
}

// Start 在 addr（如 127.0.0.1:18080）上启动 MITM 代理。
// CA 没装或开关没开时直接报错，不启动、不拦截。
func (p *Proxy) Start(addr string) error {
	if !p.Enabled {
		return ErrMITMDisabled
	}
	if !p.CAInstalled || p.CA == nil {
		return ErrCANotInstalled
	}
	if p.Engine == nil || p.Engine.Manager == nil {
		return errors.New("MITM 引擎未初始化")
	}
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return fmt.Errorf("MITM 代理监听 %s 失败：%w", addr, err)
	}
	p.ln = ln
	p.srv = &http.Server{Handler: p, ReadHeaderTimeout: 10 * time.Second}
	go func() {
		if err := p.srv.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
			p.logf("MITM 代理异常退出：%v", err)
		}
	}()
	return nil
}

// Stop 停掉代理。
func (p *Proxy) Stop() error {
	if p.srv == nil {
		return nil
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	return p.srv.Shutdown(ctx)
}

// Addr 返回监听地址。
func (p *Proxy) Addr() string {
	if p.ln == nil {
		return ""
	}
	return p.ln.Addr().String()
}

// ServeHTTP 是代理入口：CONNECT 走 MITM/透传分支，其余走明文 HTTP 分支。
func (p *Proxy) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodConnect {
		p.handleConnect(w, r)
		return
	}
	p.handleHTTP(w, r)
}

// handleHTTP：明文 HTTP。只对 MITM 域名表里的 host 应用重写规则，
// 其余 host 原样转发。v3.0：每条请求记一条 Flow（只记元数据）。
func (p *Proxy) handleHTTP(w http.ResponseWriter, r *http.Request) {
	start := time.Now()
	p.bump(func(s *Stats) { s.Requests++ })
	host := r.URL.Host
	if host == "" {
		host = r.Host
	}
	flow := &Flow{
		Method: r.Method, Host: host, Path: PathOf(r.URL.String()),
		Scheme: "http", Kind: FlowKindHTTP,
	}
	record := func(status int, reqBytes, respBytes int64, errMsg string) {
		flow.Status = status
		flow.ReqBytes = reqBytes
		flow.RespBytes = respBytes
		flow.DurationMs = time.Since(start).Milliseconds()
		flow.Error = errMsg
		p.recordFlow(flow)
	}
	body, err := io.ReadAll(io.LimitReader(r.Body, DefaultMaxBodySize+1))
	if err != nil {
		p.bump(func(s *Stats) { s.Errors++ })
		record(502, 0, 0, "读请求体失败")
		http.Error(w, "读请求体失败", http.StatusBadGateway)
		return
	}
	r.Body.Close()

	mitm := p.Engine.Manager.MatchesMITM(host)
	req := &HTTPRequest{Method: r.Method, URL: r.URL.String(), Header: r.Header.Clone(), Body: body}
	flow.Intercepted = mitm
	fwdReq := req
	if mitm {
		out := p.Engine.ProcessRequest(req)
		switch out.Action {
		case "reject":
			p.bump(func(s *Stats) { s.Rejected++ })
			flow.Rules = p.Engine.MatchRules(req, "")
			flow.Status = out.Response.Status
			flow.RespBytes = int64(len(out.Response.Body))
			flow.DurationMs = time.Since(start).Milliseconds()
			p.recordFlow(flow)
			writeResponse(w, out.Response)
			return
		case "redirect":
			flow.Rules = p.Engine.MatchRules(req, "")
			flow.Status = out.Response.Status
			flow.RespBytes = int64(len(out.Response.Body))
			flow.DurationMs = time.Since(start).Milliseconds()
			p.recordFlow(flow)
			writeResponse(w, out.Response)
			return
		case "maplocal":
			flow.Rules = p.Engine.MatchRules(req, "")
			flow.Status = out.Response.Status
			flow.RespBytes = int64(len(out.Response.Body))
			flow.DurationMs = time.Since(start).Milliseconds()
			p.recordFlow(flow)
			writeResponse(w, out.Response)
			return
		}
		// 转发用改写后的 URL/头；但 ProcessResponse 要拿原始请求匹配
		// 规则（Surge 的 Body/Header 规则按客户端原始 URL 匹配）。
		f := *req
		f.URL = out.NewURL
		f.Header = out.Header
		fwdReq = &f
	}

	resp, err := p.forwardPlain(r.Context(), fwdReq)
	if err != nil {
		p.bump(func(s *Stats) { s.Errors++ })
		p.logf("上行请求失败 host=%s err=%v", host, err)
		record(502, int64(len(body)), 0, "上行请求失败")
		http.Error(w, "上行请求失败", http.StatusBadGateway)
		return
	}
	defer resp.Body.Close()
	respBody, err := io.ReadAll(io.LimitReader(resp.Body, DefaultMaxBodySize+1))
	if err != nil {
		p.bump(func(s *Stats) { s.Errors++ })
		record(502, int64(len(body)), 0, "读响应体失败")
		http.Error(w, "读响应体失败", http.StatusBadGateway)
		return
	}
	out := &HTTPResponse{Status: resp.StatusCode, Header: resp.Header.Clone(), Body: respBody, ContentTyp: resp.Header.Get("Content-Type")}
	ct := out.ContentTyp
	if mitm {
		out = p.Engine.ProcessResponse(req, out)
	}
	flow.Rules = p.Engine.MatchRules(req, ct)
	flow.Kind = DetectKind("http", r.Header.Get("Upgrade"), out.Status, out.ContentTyp)
	record(out.Status, int64(len(body)), int64(len(out.Body)), "")
	writeResponse(w, out)
}

func (p *Proxy) forwardPlain(ctx context.Context, req *HTTPRequest) (*http.Response, error) {
	tr := &http.Transport{
		DialContext:           p.dialer(),
		TLSClientConfig:       &tls.Config{InsecureSkipVerify: false},
		DisableKeepAlives:     true,
		ResponseHeaderTimeout: 15 * time.Second,
	}
	upReq, err := http.NewRequestWithContext(ctx, req.Method, req.URL, strings.NewReader(string(req.Body)))
	if err != nil {
		return nil, err
	}
	upReq.Header = req.Header.Clone()
	upReq.Header.Del("Proxy-Connection")
	upReq.Header.Del("Proxy-Authorization")
	// 上行不用代理自己的头；Host 由 URL 定。
	upReq.RequestURI = ""
	return tr.RoundTrip(upReq)
}

// handleConnect：CONNECT 方法。host 在 MITM 表里才做 TLS 终结，
// 否则原样 TCP 透传（不解密、不记录内容）。
func (p *Proxy) handleConnect(w http.ResponseWriter, r *http.Request) {
	host := r.Host
	h, _, err := net.SplitHostPort(host)
	if err != nil {
		h = host
	}
	if !p.Engine.Manager.MatchesMITM(h) {
		p.bump(func(s *Stats) { s.Passthrough++ })
		p.tunnelTCP(w, r, host)
		return
	}
	p.bump(func(s *Stats) { s.Intercepted++ })
	p.mitmTLS(w, r, h, host)
}

// tunnelTCP：盲 TCP 隧道（CONNECT 透传）。v3.0：记一条 tunnel
// Flow（只记域名、字节数、耗时，不解密、不记内容）。
func (p *Proxy) tunnelTCP(w http.ResponseWriter, r *http.Request, addr string) {
	start := time.Now()
	hj, ok := w.(http.Hijacker)
	if !ok {
		http.Error(w, "不支持 Hijack", http.StatusInternalServerError)
		return
	}
	clientConn, _, err := hj.Hijack()
	if err != nil {
		http.Error(w, "Hijack 失败", http.StatusInternalServerError)
		return
	}
	hostOnly, _, _ := net.SplitHostPort(addr)
	if hostOnly == "" {
		hostOnly = addr
	}
	flow := &Flow{
		Method: "CONNECT", Host: hostOnly, Scheme: "tunnel",
		Kind: FlowKindTunnel, Intercepted: false,
	}
	flow = p.Flows().Add(flow)
	upConn, err := p.dialer()(r.Context(), "tcp", addr)
	if err != nil {
		p.bump(func(s *Stats) { s.Errors++ })
		p.logf("透传拨号失败 host=%s err=%v", addr, err)
		clientConn.Close()
		p.Flows().Touch(flow, func(f *Flow) {
			f.DurationMs = time.Since(start).Milliseconds()
			f.Error = "透传拨号失败"
		})
		return
	}
	clientConn.Write([]byte("HTTP/1.1 200 Connection Established\r\n\r\n"))
	up := &countingConn{Conn: upConn}
	down := &countingConn{Conn: clientConn}
	done := make(chan struct{}, 2)
	go func() { pipe(down, up); done <- struct{}{} }()
	go func() { pipe(up, down); done <- struct{}{} }()
	<-done
	<-done
	p.Flows().Touch(flow, func(f *Flow) {
		// up.n 是从上行读到的字节（下行），down.n 是从客户端读到的（上行）。
		f.ReqBytes = down.n
		f.RespBytes = up.n
		f.DurationMs = time.Since(start).Milliseconds()
	})
}

// countingConn 记经过字节数的 Conn 包装（透传流量统计用）。
type countingConn struct {
	net.Conn
	n int64
}

func (c *countingConn) Read(b []byte) (int, error) {
	n, err := c.Conn.Read(b)
	c.n += int64(n)
	return n, err
}

func pipe(dst, src net.Conn) {
	defer dst.Close()
	defer src.Close()
	io.Copy(dst, src)
}

// mitmTLS：对 host 做 TLS 终结，解密后按引擎规则处理，再用 TLS 拨上行。
func (p *Proxy) mitmTLS(w http.ResponseWriter, r *http.Request, host, addr string) {
	hj, ok := w.(http.Hijacker)
	if !ok {
		http.Error(w, "不支持 Hijack", http.StatusInternalServerError)
		return
	}
	clientConn, _, err := hj.Hijack()
	if err != nil {
		http.Error(w, "Hijack 失败", http.StatusInternalServerError)
		return
	}
	clientConn.Write([]byte("HTTP/1.1 200 Connection Established\r\n\r\n"))

	tlsCfg := &tls.Config{
		GetCertificate: func(hi *tls.ClientHelloInfo) (*tls.Certificate, error) {
			cert, err := p.CA.Issue(hi.ServerName)
			if err != nil {
				return nil, err
			}
			return &cert, nil
		},
	}
	_ = host
	tlsConn := tls.Server(clientConn, tlsCfg)
	if err := tlsConn.Handshake(); err != nil {
		p.bump(func(s *Stats) { s.Errors++ })
		p.logf("与客户端 TLS 握手失败 host=%s err=%v", addr, err)
		clientConn.Close()
		return
	}
	defer tlsConn.Close()

	br := bufio.NewReader(tlsConn)
	for {
		reqStart := time.Now()
		inner, err := http.ReadRequest(br)
		if err != nil {
			if err != io.EOF {
				p.logf("读解密后请求失败 host=%s err=%v", addr, err)
			}
			return
		}
		p.bump(func(s *Stats) { s.Requests++ })
		// 内层请求是 origin-form：补全 URL。默认 443 端口不写进 URL，
		// 否则 ^https?://api.example.com/... 这类规则匹配不上。
		inner.URL.Scheme = "https"
		if _, port, err := net.SplitHostPort(addr); err == nil && port != "" && port != "443" {
			inner.URL.Host = addr
		} else {
			inner.URL.Host = host
		}
		flow := &Flow{
			Method: inner.Method, Host: host, Path: PathOf(inner.URL.String()),
			Scheme: "https", Kind: FlowKindHTTPS, Intercepted: true,
		}
		record := func(status int, reqBytes, respBytes int64, ct, errMsg string) {
			flow.Status = status
			flow.ReqBytes = reqBytes
			flow.RespBytes = respBytes
			flow.DurationMs = time.Since(reqStart).Milliseconds()
			flow.Kind = DetectKind("https", inner.Header.Get("Upgrade"), status, ct)
			flow.Error = errMsg
			p.recordFlow(flow)
		}
		body, err := io.ReadAll(io.LimitReader(inner.Body, DefaultMaxBodySize+1))
		if err != nil {
			p.bump(func(s *Stats) { s.Errors++ })
			record(502, 0, 0, "", "读解密后请求体失败")
			return
		}
		inner.Body.Close()

		req := &HTTPRequest{Method: inner.Method, URL: inner.URL.String(), Header: inner.Header.Clone(), Body: body}
		flow.Rules = p.Engine.MatchRules(req, "")
		out := p.Engine.ProcessRequest(req)
		var resp *HTTPResponse
		switch out.Action {
		case "reject":
			p.bump(func(s *Stats) { s.Rejected++ })
			resp = out.Response
		case "redirect", "maplocal":
			resp = out.Response
		default:
			// 转发用改写后的 URL/头；ProcessResponse 仍拿原始 req 匹配规则。
			fwd := *req
			fwd.URL = out.NewURL
			fwd.Header = out.Header
			resp, err = p.forwardTLS(r.Context(), &fwd, addr)
			if err != nil {
				p.bump(func(s *Stats) { s.Errors++ })
				p.logf("上行 TLS 请求失败 host=%s err=%v", addr, err)
				resp = &HTTPResponse{Status: 502, Header: http.Header{}, Body: []byte("上行请求失败")}
				record(502, int64(len(body)), int64(len(resp.Body)), "", "上行 TLS 请求失败")
				writeResponseTo(tlsConn, resp)
				return
			}
			resp = p.Engine.ProcessResponse(req, resp)
			flow.Rules = p.Engine.MatchRules(req, resp.ContentTyp)
		}
		record(resp.Status, int64(len(body)), int64(len(resp.Body)), resp.ContentTyp, "")
		writeResponseTo(tlsConn, resp)
		if inner.Close {
			return
		}
	}
}

// forwardTLS：用 TLS 拨上行（经 UpstreamDial），发请求、读响应。
func (p *Proxy) forwardTLS(ctx context.Context, req *HTTPRequest, addr string) (*HTTPResponse, error) {
	raw, err := p.dialer()(ctx, "tcp", addr)
	if err != nil {
		return nil, err
	}
	hostOnly, _, _ := net.SplitHostPort(addr)
	if hostOnly == "" {
		hostOnly = addr
	}
	tlsCfg := &tls.Config{ServerName: hostOnly}
	if p.UpstreamTLSConfig != nil {
		tlsCfg = p.UpstreamTLSConfig
		tlsCfg = tlsCfg.Clone()
		tlsCfg.ServerName = hostOnly
	}
	tlsConn := tls.Client(raw, tlsCfg)
	if err := tlsConn.HandshakeContext(ctx); err != nil {
		raw.Close()
		return nil, err
	}
	defer tlsConn.Close()

	upReq, err := http.NewRequestWithContext(ctx, req.Method, req.URL, strings.NewReader(string(req.Body)))
	if err != nil {
		return nil, err
	}
	upReq.Header = req.Header.Clone()
	upReq.RequestURI = ""
	if err := upReq.Write(tlsConn); err != nil {
		return nil, err
	}
	br := bufio.NewReader(tlsConn)
	upResp, err := http.ReadResponse(br, upReq)
	if err != nil {
		return nil, err
	}
	defer upResp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(upResp.Body, DefaultMaxBodySize+1))
	if err != nil {
		return nil, err
	}
	return &HTTPResponse{Status: upResp.StatusCode, Header: upResp.Header.Clone(), Body: body, ContentTyp: upResp.Header.Get("Content-Type")}, nil
}

func writeResponse(w http.ResponseWriter, resp *HTTPResponse) {
	for k, vs := range resp.Header {
		for _, v := range vs {
			w.Header().Add(k, v)
		}
	}
	if resp.ContentTyp != "" {
		w.Header().Set("Content-Type", resp.ContentTyp)
	}
	w.WriteHeader(resp.Status)
	w.Write(resp.Body)
}

func writeResponseTo(conn net.Conn, resp *HTTPResponse) {
	hdr := resp.Header.Clone()
	if hdr == nil {
		hdr = http.Header{}
	}
	if resp.ContentTyp != "" {
		hdr.Set("Content-Type", resp.ContentTyp)
	}
	hdr.Set("Content-Length", fmt.Sprintf("%d", len(resp.Body)))
	hdr.Set("Connection", "keep-alive")
	var b strings.Builder
	fmt.Fprintf(&b, "HTTP/1.1 %d %s\r\n", resp.Status, http.StatusText(resp.Status))
	for k, vs := range hdr {
		for _, v := range vs {
			fmt.Fprintf(&b, "%s: %s\r\n", k, v)
		}
	}
	b.WriteString("\r\n")
	conn.Write([]byte(b.String()))
	conn.Write(resp.Body)
}
