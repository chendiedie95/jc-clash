// iperf3_test.go：iperf3 下载验哈希、JSON 解析、SOCKS 中继的单测（v2.3.5）。
//
// 沙箱无 Windows：跑不了 iperf3.exe，但中继与下载逻辑是纯 Go，
// 在 Linux 下用本地桩验证；真机跑通标待验。
// 端到端（真 iperf3 客户端 + 真 mihomo 核心 SOCKS5 + 本地 iperf3 服务端）
// 在 test-e2e.sh 里做。
package main

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"
)

// --- JSON 解析 ---

const iperf3TCPFixture = `{
  "start": {"test_start": {"protocol": "TCP"}},
  "end": {
    "sum_sent": {"bits_per_second": 123456789.0, "jitter_ms": 0, "lost_percent": 0},
    "sum_received": {"bits_per_second": 987654321.0, "jitter_ms": 0, "lost_percent": 0}
  }
}`

const iperf3UDPFixure = `iperf3 额外日志行
{
  "end": {
    "sum_sent": {"bits_per_second": 20000000.0, "jitter_ms": 1.5, "lost_percent": 0.5},
    "sum_received": {"bits_per_second": 19500000.0, "jitter_ms": 2.25, "lost_percent": 1.75}
  }
}
尾部日志行`

func TestParseIperf3JSONTCP(t *testing.T) {
	down, up, jitter, lost, err := parseIperf3JSON([]byte(iperf3TCPFixture), false)
	if err != nil {
		t.Fatalf("TCP JSON 应解析成功：%v", err)
	}
	if down < 987.6 || down > 987.7 {
		t.Fatalf("下载应为约 987.65 Mbps，实际 %f", down)
	}
	if up < 123.4 || up > 123.5 {
		t.Fatalf("上传应为约 123.46 Mbps，实际 %f", up)
	}
	if jitter != 0 || lost != 0 {
		t.Fatalf("TCP 不应有抖动/丢包，实际 jitter=%f lost=%f", jitter, lost)
	}
}

func TestParseIperf3JSONUDP(t *testing.T) {
	down, up, jitter, lost, err := parseIperf3JSON([]byte(iperf3UDPFixure), true)
	if err != nil {
		t.Fatalf("UDP JSON 应解析成功（前后有日志行也要能取）：%v", err)
	}
	if down < 19.4 || down > 19.6 {
		t.Fatalf("UDP 下载应为约 19.5 Mbps，实际 %f", down)
	}
	if up < 19.9 || up > 20.1 {
		t.Fatalf("UDP 上传应为约 20.0 Mbps，实际 %f", up)
	}
	if jitter < 2.2 || jitter > 2.3 {
		t.Fatalf("UDP 抖动应为 2.25ms，实际 %f", jitter)
	}
	if lost < 1.7 || lost > 1.8 {
		t.Fatalf("UDP 丢包率应为 1.75%%，实际 %f", lost)
	}
}

func TestParseIperf3JSONBad(t *testing.T) {
	if _, _, _, _, err := parseIperf3JSON([]byte("not json at all"), false); err == nil {
		t.Fatal("非 JSON 应报错")
	}
	if _, _, _, _, err := parseIperf3JSON([]byte(""), false); err == nil {
		t.Fatal("空输出应报错")
	}
}

// --- 下载验哈希 ---

// TestEnsureIperf3Download：本地 httptest 假装下载源，
// 哈希对上才落盘、对不上就拒绝（删临时文件、不留坏包）。
func TestEnsureIperf3Download(t *testing.T) {
	fakeBin := []byte("fake-iperf3-binary-for-test-only")
	sum := sha256.Sum256(fakeBin)
	wantHash := hex.EncodeToString(sum[:])
	oldHash := iperf3SHA256
	oldLinuxHash := iperf3SHA256Linux
	iperf3SHA256 = wantHash
	iperf3SHA256Linux = wantHash
	defer func() { iperf3SHA256 = oldHash; iperf3SHA256Linux = oldLinuxHash }()

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write(fakeBin)
	}))
	defer srv.Close()
	oldEnv := os.Getenv("JCCLASH_IPERF3_URL")
	_ = os.Setenv("JCCLASH_IPERF3_URL", srv.URL)
	defer os.Setenv("JCCLASH_IPERF3_URL", oldEnv)

	a := &App{dataDir: t.TempDir()}
	got, err := a.ensureIperf3()
	if err != nil {
		t.Fatalf("哈希对上的下载应成功：%v", err)
	}
	b, err := os.ReadFile(got)
	if err != nil || string(b) != string(fakeBin) {
		t.Fatalf("落盘内容应与下载一致：%v", err)
	}
	if _, err := os.Stat(got + ".tmp"); !os.IsNotExist(err) {
		t.Fatal("不应留下 .tmp 临时文件")
	}
	// 第二次应直接用本地的，不再下载。
	got2, err := a.ensureIperf3()
	if err != nil || got2 != got {
		t.Fatalf("第二次应直接用本地已验过的文件：%v %q", err, got2)
	}
}

// TestEnsureIperf3BadHash：源给的二进制哈希对不上 → 拒绝，本地不留文件。
func TestEnsureIperf3BadHash(t *testing.T) {
	oldHash := iperf3SHA256
	oldLinuxHash := iperf3SHA256Linux
	iperf3SHA256 = strings.Repeat("a", 64) // 故意错的哈希
	iperf3SHA256Linux = strings.Repeat("a", 64)
	defer func() { iperf3SHA256 = oldHash; iperf3SHA256Linux = oldLinuxHash }()

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte("tampered-binary"))
	}))
	defer srv.Close()
	oldEnv := os.Getenv("JCCLASH_IPERF3_URL")
	_ = os.Setenv("JCCLASH_IPERF3_URL", srv.URL)
	defer os.Setenv("JCCLASH_IPERF3_URL", oldEnv)

	a := &App{dataDir: t.TempDir()}
	if _, err := a.ensureIperf3(); err == nil {
		t.Fatal("哈希对不上的下载必须拒绝")
	} else if !strings.Contains(err.Error(), "哈希") {
		t.Fatalf("错误应明确说哈希：%v", err)
	}
	if _, err := os.Stat(a.iperf3Path()); !os.IsNotExist(err) {
		t.Fatal("哈希对不上时本地不应留下二进制")
	}
	if _, err := os.Stat(a.iperf3Path() + ".tmp"); !os.IsNotExist(err) {
		t.Fatal("哈希对不上时不应留下 .tmp")
	}
}

// TestEnsureIperf3NoHash：哈希没钉死时拒绝下载（不许拿没验过的二进制）。
// 按平台取哈希，所以两个平台的哈希都要清掉才算“没钉死”。
func TestEnsureIperf3NoHash(t *testing.T) {
	oldHash := iperf3SHA256
	oldLinuxHash := iperf3SHA256Linux
	iperf3SHA256 = ""
	iperf3SHA256Linux = ""
	defer func() { iperf3SHA256 = oldHash; iperf3SHA256Linux = oldLinuxHash }()
	a := &App{dataDir: t.TempDir()}
	if _, err := a.ensureIperf3(); err == nil || !strings.Contains(err.Error(), "哈希") {
		t.Fatalf("哈希未钉死时应拒绝：%v", err)
	}
}

// connectedEchoUDP：回显 UDP 服务端（测试用）。
// 真 UDP 服务端（iperf3）从监听端口回包；沙箱拦未连接套接字的 WriteToUDP，
// 所以收到第一个包后用 SyscallConn 把监听套接字 connect 到发送方，
// 之后回包就从监听端口出，和真服务端行为一致。
func connectedEchoUDP(t *testing.T) (*net.UDPConn, int) {
	t.Helper()
	echo, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	port := echo.LocalAddr().(*net.UDPAddr).Port
	go func() {
		buf := make([]byte, 65535)
		connected := false
		for {
			n, addr, err := echo.ReadFromUDP(buf)
			if err != nil {
				return
			}
			if !connected {
				_ = connectUDPToPeer(echo, addr)
				connected = true
			}
			if _, err := echo.Write(buf[:n]); err != nil {
				return
			}
		}
	}()
	return echo, port
}

// --- SOCKS5 中继（本地桩） ---

// stubSocks5：最小 SOCKS5 桩——握手 + CONNECT 直连目标；
// UDP ASSOCIATE 建一个中继 UDP 口，包原样转发到目标、回包原样返回。
type stubSocks5 struct {
	ln       net.Listener
	udpAddrs map[string]*net.UDPConn // 每条 ASSOCIATE 的中继口
	closed   bool
}

func newStubSocks5(t *testing.T) *stubSocks5 {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("桩监听失败：%v", err)
	}
	s := &stubSocks5{ln: ln, udpAddrs: map[string]*net.UDPConn{}}
	go s.serve()
	return s
}

func (s *stubSocks5) addr() string { return s.ln.Addr().String() }

func (s *stubSocks5) close() {
	s.closed = true
	s.ln.Close()
	for _, c := range s.udpAddrs {
		c.Close()
	}
}

func (s *stubSocks5) serve() {
	for {
		conn, err := s.ln.Accept()
		if err != nil {
			return
		}
		go s.handle(conn)
	}
}

func (s *stubSocks5) handle(conn net.Conn) {
	defer conn.Close()
	// 握手
	buf := make([]byte, 3)
	if _, err := io.ReadFull(conn, buf); err != nil {
		return
	}
	if buf[0] != 0x05 {
		return
	}
	if _, err := conn.Write([]byte{0x05, 0x00}); err != nil {
		return
	}
	// 请求头
	hdr := make([]byte, 4)
	if _, err := io.ReadFull(conn, hdr); err != nil {
		return
	}
	cmd, atyp := hdr[1], hdr[3]
	var host string
	var port int
	switch atyp {
	case 0x01:
		b := make([]byte, 6)
		if _, err := io.ReadFull(conn, b); err != nil {
			return
		}
		host = net.IP(b[:4]).String()
		port = int(b[4])<<8 | int(b[5])
	case 0x03:
		lb := make([]byte, 1)
		if _, err := io.ReadFull(conn, lb); err != nil {
			return
		}
		b := make([]byte, int(lb[0])+2)
		if _, err := io.ReadFull(conn, b); err != nil {
			return
		}
		host = string(b[:len(b)-2])
		port = int(b[len(b)-2])<<8 | int(b[len(b)-1])
	default:
		return
	}
	switch cmd {
	case 0x01: // CONNECT
		up, err := net.DialTimeout("tcp", fmt.Sprintf("%s:%d", host, port), 5*time.Second)
		if err != nil {
			_, _ = conn.Write([]byte{0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
			return
		}
		defer up.Close()
		_, _ = conn.Write([]byte{0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0})
		done := make(chan struct{}, 2)
		go func() { _, _ = io.Copy(up, conn); done <- struct{}{} }()
		go func() { _, _ = io.Copy(conn, up); done <- struct{}{} }()
		<-done
	case 0x03: // UDP ASSOCIATE
		relay, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0})
		if err != nil {
			return
		}
		s.udpAddrs[relay.LocalAddr().String()] = relay
		ra := relay.LocalAddr().(*net.UDPAddr)
		ip := ra.IP.To4()
		_, _ = conn.Write([]byte{0x05, 0x00, 0x00, 0x01, ip[0], ip[1], ip[2], ip[3], byte(ra.Port >> 8), byte(ra.Port)})
		// 转发循环：收到的包去 SOCKS 头、发给包头里的目标；回包加 SOCKS 头、还给客户端。
		// 回包必须从 relay 监听端口出（客户端套接字是 connect 到中继地址的），
		// 收到第一个包就把 relay connect 到客户端，之后 relay.Write 从监听端口发。
		buf := make([]byte, 65535)
		var clientAddr *net.UDPAddr
		var toTarget *net.UDPConn
		for {
			n, addr, err := relay.ReadFromUDP(buf)
			if err != nil {
				return
			}
			if clientAddr == nil {
				clientAddr = addr
				_ = connectUDPToPeer(relay, addr)
			}
			if addr.String() == clientAddr.String() {
				// 客户端发来的包：目标在包头里（ASSOCIATE 请求里的地址是 0.0.0.0:0，不能用）。
				host, port, payload, err := parseSocksUDPHeader(buf[:n])
				if err != nil {
					continue
				}
				target := &net.UDPAddr{IP: net.ParseIP(host), Port: port}
				if target.IP == nil {
					// 域名目标：先解析。
					ips, err := net.DefaultResolver.LookupIPAddr(nil, host)
					if err != nil || len(ips) == 0 {
						continue
					}
					target.IP = ips[0].IP
				}
				if toTarget == nil || toTarget.RemoteAddr().String() != target.String() {
					if cc, err := net.DialUDP("udp", nil, target); err == nil {
						toTarget = cc
						// 目标的回包回到 toTarget 这个已连接套接字上（不是 relay 监听口），
						// 另起一个 goroutine 在这里读回包、包 SOCKS 头、经 relay 从监听端口还给客户端。
						go func(tc *net.UDPConn) {
							rb := make([]byte, 65535)
							for {
								m, err := tc.Read(rb)
								if err != nil {
									return
								}
								hdr := socksUDPHeader(target.IP.String(), target.Port, rb[:m])
								_, _ = relay.Write(hdr)
							}
						}(cc)
					} else {
						continue
					}
				}
				if _, err := toTarget.Write(payload); err != nil {
					continue
				}
			}
			// 目标回来的包走 toTarget 那边的 goroutine；relay 监听口上只收客户端的包。
		}
	}
}

// TestSOCKSRelayTCP：TCP 中继——数据经桩 SOCKS5 到 echo 服务端再回来。
func TestSOCKSRelayTCP(t *testing.T) {
	echo, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer echo.Close()
	go func() {
		for {
			c, err := echo.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer c.Close()
				buf := make([]byte, 4096)
				for {
					n, err := c.Read(buf)
					if n > 0 {
						_, _ = c.Write(buf[:n])
					}
					if err != nil {
						return
					}
				}
			}(c)
		}
	}()
	stub := newStubSocks5(t)
	defer stub.close()

	echoAddr := echo.Addr().(*net.TCPAddr)
	relayAddr, closeRelay, err := startSOCKSRelay(stub.addr(), "127.0.0.1", echoAddr.Port)
	if err != nil {
		t.Fatalf("起 TCP 中继失败：%v", err)
	}
	defer closeRelay()
	conn, err := net.DialTimeout("tcp", relayAddr, 5*time.Second)
	if err != nil {
		t.Fatalf("连中继失败：%v", err)
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := conn.Write([]byte("hello-relay")); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 64)
	n, err := conn.Read(buf)
	if err != nil || string(buf[:n]) != "hello-relay" {
		t.Fatalf("中继回显不对：%q %v", string(buf[:n]), err)
	}
}

// TestSOCKSRelayUDP：UDP 中继——包经桩 SOCKS5 UDP ASSOCIATE 到 echo 再回来。
func TestSOCKSRelayUDP(t *testing.T) {
	echo, echoPort := connectedEchoUDP(t)
	defer echo.Close()
	stub := newStubSocks5(t)
	defer stub.close()

	relayAddr, closeRelay, err := startSOCKSUDPRelay(stub.addr(), "127.0.0.1", echoPort)
	if err != nil {
		t.Fatalf("起 UDP 中继失败：%v", err)
	}
	defer closeRelay()
	ra, err := net.ResolveUDPAddr("udp", relayAddr)
	if err != nil {
		t.Fatal(err)
	}
	conn, err := net.DialUDP("udp", nil, ra)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := conn.Write([]byte("udp-ping")); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 64)
	n, err := conn.Read(buf)
	if err != nil || string(buf[:n]) != "udp-ping" {
		t.Fatalf("UDP 中继回显不对：%q %v", string(buf[:n]), err)
	}
}

// TestStartIperfRelaySamePort：iperf3 的 TCP 与 UDP 必须走同一本机端口。
func TestStartIperfRelaySamePort(t *testing.T) {
	stub := newStubSocks5(t)
	defer stub.close()
	addr, closeRelay, err := startIperfRelay(stub.addr(), "127.0.0.1", 5201, true)
	if err != nil {
		t.Fatalf("起 iperf 中继失败：%v", err)
	}
	defer closeRelay()
	_, portStr, err := net.SplitHostPort(addr)
	if err != nil {
		t.Fatal(err)
	}
	// 同一端口上 TCP 与 UDP 都能连上（TCP 握手成功即算通；UDP 无连接，验监听在）。
	tcpConn, err := net.DialTimeout("tcp", addr, 3*time.Second)
	if err != nil {
		t.Fatalf("TCP 中继端口 %s 连不上：%v", portStr, err)
	}
	tcpConn.Close()
	udpAddr, err := net.ResolveUDPAddr("udp", addr)
	if err != nil {
		t.Fatal(err)
	}
	udpConn, err := net.DialUDP("udp", nil, udpAddr)
	if err != nil {
		t.Fatalf("UDP 中继端口 %s 打不开：%v", portStr, err)
	}
	udpConn.Close()
}

// TestAPIiperf3Get：GET 返回二进制状态与上次结果（没测过就是 tested=false）。
func TestAPIiperf3Get(t *testing.T) {
	a := &App{dataDir: t.TempDir()}
	defer setTestApp(t, a)()
	rec := getJSON(t, apiIperf3, "/api/iperf3")
	if !strings.Contains(rec.Body.String(), "iperf3") {
		t.Fatalf("GET 应返回 iperf3 状态：%s", rec.Body.String())
	}
	if !strings.Contains(rec.Body.String(), `"tested":false`) {
		t.Fatalf("没测过时 tested 应为 false：%s", rec.Body.String())
	}
	// 二进制不存在时 binary_ready=false，不许假装就绪。
	if !strings.Contains(rec.Body.String(), `"binary_ready":false`) {
		t.Fatalf("二进制不在时 binary_ready 应为 false：%s", rec.Body.String())
	}
}

// TestRunIperf3NotRunning：代理没开时明确报错。
func TestRunIperf3NotRunning(t *testing.T) {
	a := &App{running: false}
	if _, err := a.runIperf3("", 0, 10, false); err == nil || !strings.Contains(err.Error(), "代理未开启") {
		t.Fatalf("代理没开时应明确说没开：%v", err)
	}
}
