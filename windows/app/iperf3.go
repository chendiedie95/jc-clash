// iperf3.go：真 iperf3 带宽测试（v2.3.5）。
//
// v2.3.5 之前只有 speed.cloudflare.com 实测的等效实现（见 v235.go 的 A⑥），
// UDP 模式明确做不了。这版把 iperf3 本体做实在：
//
//   - 二进制来源：ESnet 官方源码（github.com/esnet/iperf，3.19 版），
//     沙箱里用 mingw-w64 从源码交叉编译出 Windows 版（见
//     ~/workspace/iperf3-build/BUILD.md）。不塞任何第三方来路不明的二进制，
//     不打破“核心哈希验真”的防后门承诺。
//   - 分发：不嵌进 exe（省体积），按需下载。下载源顺序与应用更新一致
//     （jsDelivr @master → jsDelivr @tag → 自己域名 → GitHub），
//     哈希钉死在代码里（iperf3SHA256），下载后验哈希才用，对不上就换源、
//     全对不上就失败，绝不静默装来路不明的东西。下载走联网白名单
//     （cdn.jsdelivr.net / jian.loc.cc 已加进 features.go 的白名单）。
//   - 测速路径：iperf3 本身不懂代理。TCP 与 UDP 都经核心 SOCKS5 混杂端口
//     中继（socksrelay.go），流量走当前选中的节点；TCP 控制连接、TCP 数据流、
//     UDP 数据包全在同一条中继上。测的是节点真实带宽，不是本机直连。
//   - 拿不到二进制 / 服务器连不上时如实报错，并提示用已有的
//     speed.cloudflare.com 实测（/api/bandwidth）代替，不编数字。
//   - 结果标明用的哪种方法（iperf3-tcp / iperf3-udp），UDP 还报抖动与丢包率。
//
// 沙箱无 Windows：Windows 二进制跑不了，只能验到“能编译出 PE、哈希对上、
// 下载与中继逻辑在 Linux 下通”；真机跑通标待验。Linux 下用同源码编出的
// iperf3 做 e2e 验证（test-e2e.sh 里有 TCP + UDP 两节）。

package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"
)

// iperf3Version：从官方源码编出的版本（esnet/iperf 3.19）。
const iperf3Version = "3.19"

// iperf3SHA256：Windows 版 iperf3.exe 的 SHA256（构建时填入，见 BUILD.md）。
// 发版时把构建产物原样传到下载源，哈希必须与这里一致，否则下载后验不过。
// 未填（空）时拒绝下载——不许拿没验过哈希的二进制。
// 用 var 而不用 const：单测需要临时换一个测试二进制的哈希；
// 运行时代码任何地方都不许改它。
var iperf3SHA256 = "7f1d80f74b7018bc784770528677013318bd9eb064c80c96a346c09ddf5797f0"

// iperf3SHA256Linux：Linux 版 iperf3 的 SHA256（同源码 gcc 原生编，见
// ~/workspace/iperf3-build/linuxbuild）。只用于 Linux 测试版的 e2e；
// 正式发版只发 Windows 版，这个值不参与发版校验。
var iperf3SHA256Linux = "b88d8aa8b8f0ccfe607574800580c9f6e56d10c9a2cf89423ab0b54e84e2745f"

// iperf3ExpectedSHA256：按平台取钉死的哈希。
func iperf3ExpectedSHA256() string {
	if runtime.GOOS == "windows" {
		return iperf3SHA256
	}
	return iperf3SHA256Linux
}

// iperf3AssetName：下载的文件名。
func iperf3AssetName() string {
	if runtime.GOOS == "windows" {
		return "iperf3.exe"
	}
	return "iperf3"
}

// iperf3Dir：iperf3 二进制存放目录（数据目录下）。
func (a *App) iperf3Dir() string { return filepath.Join(a.dataDir, "iperf3") }

// iperf3Path：本地 iperf3 二进制路径。
func (a *App) iperf3Path() string { return filepath.Join(a.iperf3Dir(), iperf3AssetName()) }

// iperf3DownloadSources：下载源顺序（与应用更新一致；测试可用
// JCCLASH_IPERF3_URL 指向单个模拟服务器）。
func iperf3DownloadSources() []string {
	if v := os.Getenv("JCCLASH_IPERF3_URL"); v != "" {
		return []string{strings.TrimSuffix(v, "/") + "/" + iperf3AssetName()}
	}
	tag := "v" + appVersion
	jsd := appUpdateJsDelivrBase()
	return []string{
		jsd + "@master/" + iperf3AssetName(),
		jsd + "@" + tag + "/" + iperf3AssetName(),
		appUpdateOwnBase() + "/" + iperf3AssetName(),
		appUpdateRepoBase() + "/releases/download/" + tag + "/" + iperf3AssetName(),
	}
}

// iperf3PublicServers：公开 iperf3 服务器（默认按顺序试，哪个通测哪个）。
// 都是公开测试用的 iperf3 服务端（iperf3 协议本身不加密、不传隐私数据，
// 只测带宽）。用户可在请求里指定自己的服务器。
var iperf3PublicServers = []struct {
	Host string
	Port int
}{
	{"iperf.he.net", 5201},
	{"iperf3.moji.fr", 5201},
	{"speedtest.serverius.net", 5002},
}

// verifyIperf3Hash：校验文件哈希是否与代码里钉死的哈希一致（按平台取）。
func verifyIperf3Hash(path string) error {
	want := iperf3ExpectedSHA256()
	if want == "" {
		return fmt.Errorf("iperf3 哈希未钉死（构建时未填入），拒绝使用")
	}
	b, err := os.ReadFile(path)
	if err != nil {
		return fmt.Errorf("读 iperf3 文件失败: %v", err)
	}
	sum := sha256.Sum256(b)
	if hex.EncodeToString(sum[:]) != strings.ToLower(want) {
		return fmt.Errorf("iperf3 哈希对不上（文件可能被篡改或不是发版时构建的那一份）")
	}
	return nil
}

// ensureIperf3：拿到可用的 iperf3 二进制。本地有且哈希对上就直接用；
// 否则按源顺序下载，验哈希后落盘。下载失败 / 哈希全对不上就报错。
func (a *App) ensureIperf3() (string, error) {
	path := a.iperf3Path()
	if _, err := os.Stat(path); err == nil {
		if err := verifyIperf3Hash(path); err == nil {
			return path, nil
		}
		// 本地文件哈希对不上：删掉重下，不将就用。
		_ = os.Remove(path)
	}
	if iperf3ExpectedSHA256() == "" {
		return "", fmt.Errorf("iperf3 还没准备好：构建哈希未填入，无法验证下载的二进制")
	}
	if err := os.MkdirAll(a.iperf3Dir(), 0755); err != nil {
		return "", fmt.Errorf("建 iperf3 目录失败: %v", err)
	}
	var lastErr error
	for _, src := range iperf3DownloadSources() {
		logger.Printf("iperf3：正在从 %s 下载…", src)
		b, err := a.downloadFileWithProgress(src, "iperf3 下载", 5*time.Minute, nil)
		if err != nil {
			lastErr = fmt.Errorf("下载失败：%v", err)
			logger.Printf("iperf3：%s，换下一个源", lastErr)
			continue
		}
		tmp := path + ".tmp"
		if err := os.WriteFile(tmp, b, 0755); err != nil {
			lastErr = fmt.Errorf("写临时文件失败：%v", err)
			continue
		}
		if err := verifyIperf3Hash(tmp); err != nil {
			_ = os.Remove(tmp)
			lastErr = fmt.Errorf("哈希对不上：%v", err)
			logger.Printf("iperf3：%s，换下一个源", lastErr)
			continue
		}
		if err := os.Rename(tmp, path); err != nil {
			_ = os.Remove(tmp)
			lastErr = fmt.Errorf("落盘失败：%v", err)
			continue
		}
		logger.Printf("iperf3：已下载并验过哈希（%s）", path)
		return path, nil
	}
	if lastErr == nil {
		lastErr = fmt.Errorf("没有可用的下载源")
	}
	return "", fmt.Errorf("iperf3 下载失败（%v）；可先用 speed.cloudflare.com 实测代替", lastErr)
}

// iperf3Result：一次 iperf3 测速的结果。
type iperf3Result struct {
	Method     string  `json:"method"`      // iperf3-tcp / iperf3-udp
	Server     string  `json:"server"`      // 用的服务器
	Node       string  `json:"node"`        // 当前节点
	DownMbps   float64 `json:"down_mbps"`   // 下载（服务端→客户端）
	UpMbps     float64 `json:"up_mbps"`     // 上传（客户端→服务端）
	JitterMs   float64 `json:"jitter_ms"`   // UDP 抖动（TCP 为 0）
	LostPct    float64 `json:"lost_percent"` // UDP 丢包率（TCP 为 0）
	DurationS  int     `json:"duration_s"`
	ThroughTCP bool    `json:"through_proxy"` // 是否经代理节点测的
}

// iperf3JSON：iperf3 -J 输出里用到的部分。
type iperf3JSON struct {
	End struct {
		SumSent struct {
			BitsPerSecond float64 `json:"bits_per_second"`
			JitterMs      float64 `json:"jitter_ms"`
			LostPercent   float64 `json:"lost_percent"`
		} `json:"sum_sent"`
		SumReceived struct {
			BitsPerSecond float64 `json:"bits_per_second"`
			JitterMs      float64 `json:"jitter_ms"`
			LostPercent   float64 `json:"lost_percent"`
		} `json:"sum_received"`
	} `json:"end"`
}

// parseIperf3JSON：解析 iperf3 -J 的输出。
func parseIperf3JSON(out []byte, udp bool) (downMbps, upMbps, jitterMs, lostPct float64, err error) {
	var j iperf3JSON
	// iperf3 有时会在 JSON 前后输出少量日志行：取第一个 { 到最后一个 }。
	start := bytes.IndexByte(out, '{')
	end := bytes.LastIndexByte(out, '}')
	if start < 0 || end < 0 || end <= start {
		return 0, 0, 0, 0, fmt.Errorf("iperf3 没有输出 JSON")
	}
	if err := json.Unmarshal(out[start:end+1], &j); err != nil {
		return 0, 0, 0, 0, fmt.Errorf("iperf3 输出解析失败: %v", err)
	}
	// 客户端视角：sum_sent=上传，sum_received=下载。
	upMbps = j.End.SumSent.BitsPerSecond / 1e6
	downMbps = j.End.SumReceived.BitsPerSecond / 1e6
	if udp {
		jitterMs = j.End.SumReceived.JitterMs
		lostPct = j.End.SumReceived.LostPercent
	}
	return downMbps, upMbps, jitterMs, lostPct, nil
}

// startIperfRelay：为 iperf3 起 TCP+UDP 同端口中继（iperf3 的控制连接与
// UDP 数据走同一个 host:port，所以两边必须绑在同一个本机端口上）。
// 返回本机地址（127.0.0.1:端口）与关闭函数。
func startIperfRelay(viaAddr, targetHost string, targetPort int, udp bool) (string, func(), error) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return "", nil, fmt.Errorf("起 TCP 中继监听失败: %v", err)
	}
	port := ln.Addr().(*net.TCPAddr).Port
	addr := serveSOCKSRelay(ln, viaAddr, targetHost, targetPort)
	closers := []func(){func() { ln.Close() }}
	if udp {
		udpConn, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: port})
		if err != nil {
			ln.Close()
			return "", nil, fmt.Errorf("起 UDP 中继监听失败: %v", err)
		}
		udpClose, err := serveSOCKSUDPRelay(udpConn, viaAddr, targetHost, targetPort)
		if err != nil {
			udpConn.Close()
			ln.Close()
			return "", nil, err
		}
		closers = append(closers, udpClose)
	}
	_ = addr
	return fmt.Sprintf("127.0.0.1:%d", port), func() {
		for _, c := range closers {
			c()
		}
	}, nil
}

// runIperf3：跑一次 iperf3（TCP 或 UDP），经当前节点测指定服务器。
// seconds：测试时长（默认 10 秒）；server 为空时按公开服务器顺序试。
func (a *App) runIperf3(server string, port, seconds int, udp bool) (iperf3Result, error) {
	if !a.running {
		return iperf3Result{}, fmt.Errorf("代理未开启，先开代理再测带宽")
	}
	if seconds <= 0 {
		seconds = 10
	}
	if seconds > 30 {
		seconds = 30
	}
	bin, err := a.ensureIperf3()
	if err != nil {
		return iperf3Result{}, err
	}
	via := fmt.Sprintf("127.0.0.1:%d", a.mixPort)
	node := a.state.SelectedNode

	// 候选服务器：指定的优先，否则按公开列表顺序试。
	type srv struct {
		host string
		port int
	}
	var candidates []srv
	if server != "" {
		p := port
		if p <= 0 {
			p = 5201
		}
		candidates = []srv{{server, p}}
	} else {
		for _, s := range iperf3PublicServers {
			candidates = append(candidates, srv{s.Host, s.Port})
		}
	}
	var lastErr error
	for _, c := range candidates {
		relayAddr, closeRelay, err := startIperfRelay(via, c.host, c.port, udp)
		if err != nil {
			lastErr = err
			continue
		}
		res, err := a.runIperf3Once(bin, relayAddr, seconds, udp)
		closeRelay()
		if err != nil {
			lastErr = fmt.Errorf("服务器 %s:%d：%v", c.host, c.port, err)
			logger.Printf("iperf3：%s，换下一个服务器", lastErr)
			continue
		}
		res.Server = fmt.Sprintf("%s:%d", c.host, c.port)
		res.Node = node
		res.ThroughTCP = true
		return res, nil
	}
	if lastErr == nil {
		lastErr = fmt.Errorf("没有可用的 iperf3 服务器")
	}
	return iperf3Result{}, fmt.Errorf("iperf3 测速失败（%v）；可先用 speed.cloudflare.com 实测代替", lastErr)
}

// runIperf3Once：对一个中继地址跑一次 iperf3 客户端。
func (a *App) runIperf3Once(bin, relayAddr string, seconds int, udp bool) (iperf3Result, error) {
	host, portStr, err := net.SplitHostPort(relayAddr)
	if err != nil {
		return iperf3Result{}, fmt.Errorf("中继地址不对：%v", err)
	}
	port, _ := strconv.Atoi(portStr)
	args := []string{"-c", host, "-p", strconv.Itoa(port), "-t", strconv.Itoa(seconds), "-J"}
	if udp {
		// UDP 目标带宽：默认 1Mbps 太低，测不出节点真实速度；取 20Mbps。
		args = append(args, "-u", "-b", "20M")
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(seconds+20)*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, bin, args...)
	var outBuf, errBuf bytes.Buffer
	cmd.Stdout = &outBuf
	cmd.Stderr = &errBuf
	method := "iperf3-tcp"
	if udp {
		method = "iperf3-udp"
	}
	if err := cmd.Run(); err != nil {
		msg := strings.TrimSpace(errBuf.String())
		if msg == "" {
			msg = err.Error()
		}
		return iperf3Result{}, fmt.Errorf("iperf3 运行失败：%s", msg)
	}
	down, up, jitter, lost, err := parseIperf3JSON(outBuf.Bytes(), udp)
	if err != nil {
		return iperf3Result{}, err
	}
	return iperf3Result{
		Method: method, DownMbps: down, UpMbps: up,
		JitterMs: jitter, LostPct: lost, DurationS: seconds,
	}, nil
}

// apiIperf3：GET 查上次结果与二进制状态；POST 跑一次 iperf3。
// POST 参数：{server?: string, port?: int, seconds?: int, udp?: bool}。
func apiIperf3(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		last := app.lastIperf3
		app.mu.Unlock()
		bin := app.iperf3Path()
		_, statErr := os.Stat(bin)
		hashOK := statErr == nil && verifyIperf3Hash(bin) == nil
		resp := map[string]interface{}{
			"ok": true, "version": iperf3Version,
			"binary_ready": hashOK,
			"binary_path":  bin,
			"servers":      iperf3PublicServers,
			"note":         "iperf3 二进制按需下载（验哈希后才用），不嵌进 exe；测速经当前节点走 SOCKS5 中继。",
		}
		if last != nil {
			resp["tested"] = true
			resp["result"] = last
		} else {
			resp["tested"] = false
		}
		writeJSON(w, resp)
		return
	}
	var req struct {
		Server  string `json:"server"`
		Port    int    `json:"port"`
		Seconds int    `json:"seconds"`
		UDP     bool   `json:"udp"`
	}
	_ = json.NewDecoder(r.Body).Decode(&req)
	res, err := app.runIperf3(req.Server, req.Port, req.Seconds, req.UDP)
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	app.mu.Lock()
	app.lastIperf3 = &res
	app.mu.Unlock()
	writeJSON(w, map[string]interface{}{"ok": true, "result": res})
}
