package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"miniclash/mitm"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// ================= v2.3.7 第 9 项：MITM 集成 =================

func postMitm(t *testing.T, body string) *httptest.ResponseRecorder {
	t.Helper()
	req := httptest.NewRequest(http.MethodPost, "/api/mitm", strings.NewReader(body))
	rec := httptest.NewRecorder()
	apiMitm(rec, req)
	return rec
}

func getMitm(t *testing.T) map[string]interface{} {
	t.Helper()
	req := httptest.NewRequest(http.MethodGet, "/api/mitm", nil)
	rec := httptest.NewRecorder()
	apiMitm(rec, req)
	return decodeOK(t, rec)
}

func TestMitmAPIStatusEmpty(t *testing.T) {
	defer setTestApp(t, &App{dataDir: t.TempDir()})()
	st := getMitm(t)
	if st["ok"] != true {
		t.Fatalf("GET /api/mitm 应 ok：%v", st)
	}
	if st["enabled"] != false || st["running"] != false {
		t.Errorf("初始 MITM 应为关闭/未运行：%v", st)
	}
	if st["ca_exists"] != false {
		t.Errorf("初始不应有 CA：%v", st)
	}
	if st["proxy_routed"] != false {
		t.Errorf("未运行时 proxy_routed 应为 false：%v", st)
	}
}

func TestMitmGenerateCA(t *testing.T) {
	dir := t.TempDir()
	defer setTestApp(t, &App{dataDir: dir})()
	rec := postMitm(t, `{"action":"generate-ca"}`)
	res := decodeOK(t, rec)
	if res["ok"] != true {
		t.Fatalf("生成 CA 应成功：%s", rec.Body.String())
	}
	fp, _ := res["fingerprint"].(string)
	if fp == "" {
		t.Error("生成 CA 应返回指纹")
	}
	for _, f := range []string{"ca-cert.pem", "ca-key.pem"} {
		if fi, err := os.Stat(filepath.Join(dir, "mitm", f)); err != nil || fi.Size() == 0 {
			t.Errorf("CA 文件 %s 应存在：%v", f, err)
		}
	}
	if fi, err := os.Stat(filepath.Join(dir, "mitm", "ca-key.pem")); err == nil {
		if fi.Mode().Perm() != 0600 {
			t.Errorf("CA 私钥应为 0600，实际 %o", fi.Mode().Perm())
		}
	}
	// 已有 CA 时再生成应拒绝（先删再生成）
	rec = postMitm(t, `{"action":"generate-ca"}`)
	res = decodeOK(t, rec)
	if res["ok"] != false {
		t.Errorf("已有 CA 时再生成应拒绝：%s", rec.Body.String())
	}
	// 删除 CA
	rec = postMitm(t, `{"action":"delete-ca"}`)
	if decodeOK(t, rec)["ok"] != true {
		t.Fatalf("删除 CA 应成功：%s", rec.Body.String())
	}
	if _, err := os.Stat(filepath.Join(dir, "mitm", "ca-cert.pem")); !os.IsNotExist(err) {
		t.Error("删除 CA 后证书文件不应存在")
	}
}

func TestMitmEnableWithoutCA(t *testing.T) {
	defer setTestApp(t, &App{dataDir: t.TempDir(), running: true, mixPort: 7890})()
	rec := postMitm(t, `{"action":"set-enabled","enabled":true}`)
	st := decodeOK(t, rec)
	if st["running"] != false {
		t.Errorf("没装 CA 时开 MITM 不应运行：%v", st)
	}
	errStr, _ := st["error"].(string)
	if !strings.Contains(errStr, "CA") {
		t.Errorf("没装 CA 时错误应提到 CA，得到 %q", errStr)
	}
}

func TestMitmEnableWithCA(t *testing.T) {
	dir := t.TempDir()
	a := &App{dataDir: dir, running: true, mixPort: 7890}
	defer setTestApp(t, a)()
	if decodeOK(t, postMitm(t, `{"action":"generate-ca"}`))["ok"] != true {
		t.Fatal("生成 CA 失败")
	}
	// 只生成、没确认安装：仍不启动
	rec := postMitm(t, `{"action":"set-enabled","enabled":true}`)
	if st := decodeOK(t, rec); st["running"] != false {
		t.Errorf("没确认安装 CA 时不应启动：%v", st)
	}
	// 确认安装 → 应启动（Linux 下 setSystemProxy 是空操作）
	rec = postMitm(t, `{"action":"mark-ca-installed","installed":true}`)
	st := decodeOK(t, rec)
	if st["running"] != true {
		t.Fatalf("确认安装后开 MITM 应运行：%s", rec.Body.String())
	}
	if st["addr"] != mitmListenAddr {
		t.Errorf("MITM 应监听 %s，得到 %v", mitmListenAddr, st["addr"])
	}
	// 监听端口真能连上
	conn, err := net.DialTimeout("tcp", mitmListenAddr, 2*time.Second)
	if err != nil {
		t.Fatalf("MITM 监听端口连不上：%v", err)
	}
	conn.Close()
	// 关掉：代理停、系统代理切回（Linux 下是空操作，不断言）
	rec = postMitm(t, `{"action":"set-enabled","enabled":false}`)
	if st := decodeOK(t, rec); st["running"] != false {
		t.Errorf("关 MITM 后应停掉：%v", st)
	}
}

func TestMitmModules(t *testing.T) {
	dir := t.TempDir()
	defer setTestApp(t, &App{dataDir: dir})()
	content, err := os.ReadFile("mitm/fixtures/surge.sgmodule")
	if err != nil {
		t.Fatal(err)
	}
	body, _ := json.Marshal(map[string]string{"action": "add-module", "name": "去广告示例", "content": string(content)})
	rec := postMitm(t, string(body))
	res := decodeOK(t, rec)
	if res["ok"] != true || res["status"] != "ok" {
		t.Fatalf("导入 Surge 模块应成功且状态 ok：%s", rec.Body.String())
	}
	st := getMitm(t)
	modules, _ := st["modules"].([]interface{})
	if len(modules) != 1 {
		t.Fatalf("应有 1 个模块，得到 %v", st["modules"])
	}
	m := modules[0].(map[string]interface{})
	if m["name"] != "去广告示例" || m["enabled"] != true {
		t.Errorf("模块应默认启用（解析通过），得到 %v", m)
	}
	if m["rules"] == nil || m["rules"].(float64) == 0 {
		t.Errorf("模块应有规则数，得到 %v", m)
	}
	// 停用
	rec = postMitm(t, `{"action":"set-module","name":"去广告示例","enabled":false}`)
	if decodeOK(t, rec)["ok"] != true {
		t.Fatalf("停用模块应成功：%s", rec.Body.String())
	}
	// 坏模块：能导入、状态 failed、不许启用
	bad, _ := os.ReadFile("mitm/fixtures/bad.sgmodule")
	body, _ = json.Marshal(map[string]string{"action": "add-module", "name": "坏模块", "content": string(bad)})
	rec = postMitm(t, string(body))
	res = decodeOK(t, rec)
	if res["ok"] != true || res["status"] != "failed" {
		t.Fatalf("坏模块应导入成功但状态 failed：%s", rec.Body.String())
	}
	rec = postMitm(t, `{"action":"set-module","name":"坏模块","enabled":true}`)
	if decodeOK(t, rec)["ok"] != false {
		t.Errorf("解析失败的模块不许启用：%s", rec.Body.String())
	}
	// 持久化：新 App 同一 dataDir 应读回模块与启用状态
	a2 := &App{dataDir: dir}
	st2 := func() map[string]interface{} {
		old := app
		app = a2
		defer func() { app = old }()
		return getMitm(t)
	}()
	modules2, _ := st2["modules"].([]interface{})
	if len(modules2) != 2 {
		t.Fatalf("重启后应读回 2 个模块，得到 %v", st2["modules"])
	}
	for _, mm := range modules2 {
		mm2 := mm.(map[string]interface{})
		if mm2["name"] == "去广告示例" && mm2["enabled"] != false {
			t.Errorf("重启后去广告示例应保持停用，得到 %v", mm2)
		}
		if mm2["name"] == "坏模块" && mm2["status"] != "failed" {
			t.Errorf("重启后坏模块状态应仍为 failed，得到 %v", mm2)
		}
	}
	// 删除
	rec = postMitm(t, `{"action":"remove-module","name":"坏模块"}`)
	if decodeOK(t, rec)["ok"] != true {
		t.Fatalf("删除模块应成功：%s", rec.Body.String())
	}
	if st := getMitm(t); len(st["modules"].([]interface{})) != 1 {
		t.Errorf("删除后应剩 1 个模块，得到 %v", st["modules"])
	}
}

// TestMitmUpstreamDialViaSocks5：MITM 上行经核心 SOCKS5 拨号。
// 起一个假 SOCKS5 服务（只做握手 + CONNECT 应答），断言 MITM 上行
// 真的向它发了 CONNECT 到目标地址，而不是直连目标。
func TestMitmUpstreamDialViaSocks5(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	gotTarget := make(chan string, 1)
	go func() {
		conn, err := ln.Accept()
		if err != nil {
			return
		}
		defer conn.Close()
		buf := make([]byte, 3)
		if _, err := io.ReadFull(conn, buf); err != nil {
			return
		}
		_, _ = conn.Write([]byte{0x05, 0x00})
		hdr := make([]byte, 4)
		if _, err := io.ReadFull(conn, hdr); err != nil {
			return
		}
		if hdr[3] != 0x03 {
			return
		}
		lb := make([]byte, 1)
		if _, err := io.ReadFull(conn, lb); err != nil {
			return
		}
		host := make([]byte, int(lb[0])+2)
		if _, err := io.ReadFull(conn, host); err != nil {
			return
		}
		port := int(host[len(host)-2])<<8 | int(host[len(host)-1])
		gotTarget <- fmt.Sprintf("%s:%d", string(host[:len(host)-2]), port)
		_, _ = conn.Write([]byte{0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 80})
		// 保持连接一会儿，让拨号方确认拿到连接
		time.Sleep(200 * time.Millisecond)
	}()
	a := &App{mixPort: func() int {
		_, port, _ := net.SplitHostPort(ln.Addr().String())
		var p int
		fmt.Sscanf(port, "%d", &p)
		return p
	}()}
	c, err := a.mitmUpstreamDial(context.Background(), "tcp", "api.example.com:443")
	if err != nil {
		t.Fatalf("MITM 上行拨号失败：%v", err)
	}
	defer c.Close()
	select {
	case target := <-gotTarget:
		if target != "api.example.com:443" {
			t.Errorf("SOCKS5 应收到 CONNECT api.example.com:443，得到 %q", target)
		}
	case <-time.After(5 * time.Second):
		t.Error("假 SOCKS5 没收到 CONNECT")
	}
}

func TestMitmDoesNotBreakPowerOff(t *testing.T) {
	// MITM 开着时 powerOff 不应卡住、代理应停、MITM 应停。
	dir := t.TempDir()
	a := &App{dataDir: dir, running: true, mixPort: 7890}
	defer setTestApp(t, a)()
	if decodeOK(t, postMitm(t, `{"action":"generate-ca"}`))["ok"] != true {
		t.Fatal("生成 CA 失败")
	}
	postMitm(t, `{"action":"mark-ca-installed","installed":true}`)
	postMitm(t, `{"action":"set-enabled","enabled":true}`)
	if st := getMitm(t); st["running"] != true {
		t.Fatalf("MITM 应在运行：%v", st)
	}
	a.powerOff()
	if a.mitmProxy != nil {
		t.Error("powerOff 后 MITM 代理应停掉")
	}
	if a.running {
		t.Error("powerOff 后 running 应为 false")
	}
	// 再 powerOn 不应因 MITM 报错（没订阅时 powerOn 本来就会因没节点失败，
	// 这里只确认不是 MITM 的错：错误应是“还没有导入订阅”）
	err := a.powerOn()
	if err == nil || !strings.Contains(err.Error(), "还没有导入订阅") {
		t.Errorf("powerOn 应因没订阅失败，而不是 MITM，得到 %v", err)
	}
}

// ================= v3.0：Flows 查看 + 扫码装 CA =================

func getMitmFlows(t *testing.T) map[string]interface{} {
	t.Helper()
	req := httptest.NewRequest(http.MethodGet, "/api/mitm/flows", nil)
	rec := httptest.NewRecorder()
	apiMitmFlows(rec, req)
	return decodeOK(t, rec)
}

func TestMitmFlowsAPI(t *testing.T) {
	dir := t.TempDir()
	a := &App{dataDir: dir, running: true, mixPort: 7890}
	defer setTestApp(t, a)()
	// 没开 MITM：running=false、flows 为空。
	st := getMitmFlows(t)
	if st["ok"] != true || st["running"] != false {
		t.Fatalf("没开 MITM 时 Flows 应 ok + 未运行：%v", st)
	}
	if flows, _ := st["flows"].([]interface{}); len(flows) != 0 {
		t.Fatalf("没开 MITM 时 Flows 应为空，得到 %d 条", len(flows))
	}
	// 开 MITM（生成 CA + 确认安装 + 开开关）：running=true、flows 为空。
	if decodeOK(t, postMitm(t, `{"action":"generate-ca"}`))["ok"] != true {
		t.Fatal("生成 CA 失败")
	}
	postMitm(t, `{"action":"mark-ca-installed","installed":true}`)
	postMitm(t, `{"action":"set-enabled","enabled":true}`)
	st = getMitmFlows(t)
	if st["running"] != true {
		t.Fatalf("开 MITM 后 Flows 应为运行中：%v", st)
	}
	// 往代理里塞一条 Flow（不走真实流量，直接记）：接口应能看到它。
	a.mitmProxy.Flows().Add(&mitm.Flow{Method: "GET", Host: "api.example.com", Path: "/v1/feed", Scheme: "https", Status: 200, Kind: mitm.FlowKindHTTPS, Intercepted: true, Rules: []string{"demo · URL重写 ^x → header"}})
	st = getMitmFlows(t)
	flows, _ := st["flows"].([]interface{})
	if len(flows) != 1 {
		t.Fatalf("应看到 1 条 Flow，得到 %d", len(flows))
	}
	f0, _ := flows[0].(map[string]interface{})
	if f0["host"] != "api.example.com" || f0["status"] != float64(200) {
		t.Fatalf("Flow 内容不对：%v", f0)
	}
	// 清空：再查应为空。
	req := httptest.NewRequest(http.MethodPost, "/api/mitm/flows", strings.NewReader(`{"action":"clear"}`))
	rec := httptest.NewRecorder()
	apiMitmFlows(rec, req)
	if decodeOK(t, rec)["ok"] != true {
		t.Fatalf("清空 Flows 应成功：%s", rec.Body.String())
	}
	if flows, _ := getMitmFlows(t)["flows"].([]interface{}); len(flows) != 0 {
		t.Fatalf("清空后 Flows 应为空，得到 %d 条", len(flows))
	}
	// 状态接口里也应有 flow_count。
	if st := getMitm(t); st["flow_count"] == nil {
		t.Fatalf("状态里应有 flow_count：%v", st)
	}
}

func TestMitmCaQRAPI(t *testing.T) {
	dir := t.TempDir()
	a := &App{dataDir: dir}
	defer setTestApp(t, a)()
	defer func() {
		app.mu.Lock()
		app.mitmStopCaShareLocked()
		app.mu.Unlock()
	}()
	// 没 CA：应明确报错。
	req := httptest.NewRequest(http.MethodGet, "/api/mitm/ca-qr", nil)
	rec := httptest.NewRecorder()
	apiMitmCaQR(rec, req)
	if res := decodeOK(t, rec); res["ok"] != false {
		t.Fatalf("没 CA 时 ca-qr 应失败：%v", res)
	}
	// 生成 CA 后再查。
	if decodeOK(t, postMitm(t, `{"action":"generate-ca"}`))["ok"] != true {
		t.Fatal("生成 CA 失败")
	}
	rec = httptest.NewRecorder()
	apiMitmCaQR(rec, req)
	res := decodeOK(t, rec)
	if res["ok"] != true {
		t.Fatalf("有 CA 时 ca-qr 应成功：%s", rec.Body.String())
	}
	// 沙箱可能没有局域网 IP：有地址时才验二维码与下载。
	urlStr, _ := res["url"].(string)
	qrB64, _ := res["qr_png_base64"].(string)
	if urlStr != "" {
		if !strings.HasSuffix(urlStr, "/ca-cert.pem") {
			t.Fatalf("安装地址应以 /ca-cert.pem 结尾，得到 %q", urlStr)
		}
		if qrB64 == "" {
			t.Fatal("有安装地址时应返回二维码 PNG（base64）")
		}
		// 真去下载：应拿到与磁盘上一致的证书。沙箱里连本机局域网 IP
		// 不通（流量会被沙箱网络层拐走），走回环取同一份服务验证。
		certOnDisk, err := os.ReadFile(filepath.Join(dir, "mitm", "ca-cert.pem"))
		if err != nil {
			t.Fatalf("读磁盘证书失败：%v", err)
		}
		httpClient := &http.Client{Timeout: 5 * time.Second}
		loopbackURL := fmt.Sprintf("http://127.0.0.1:%d/ca-cert.pem", mitmCaSharePort)
		resp, err := httpClient.Get(loopbackURL)
		if err != nil {
			t.Fatalf("下载 CA 证书失败：%v", err)
		}
		defer resp.Body.Close()
		got, _ := io.ReadAll(resp.Body)
		if string(got) != string(certOnDisk) {
			t.Fatalf("下载的证书与磁盘上的不一致（%d vs %d 字节）", len(got), len(certOnDisk))
		}
		// 分享服务只 serve 证书：别的路径应 404。
		resp2, err := httpClient.Get(fmt.Sprintf("http://127.0.0.1:%d/ca-key.pem", mitmCaSharePort))
		if err != nil {
			t.Fatalf("探私钥路径失败：%v", err)
		}
		defer resp2.Body.Close()
		if resp2.StatusCode != http.StatusNotFound {
			t.Fatalf("私钥路径应 404，得到 %d", resp2.StatusCode)
		}
	} else {
		t.Log("本机没有局域网 IP，跳过二维码下载验证（只验了接口返回）")
	}
	// 删 CA 后分享应停：再调应失败。
	postMitm(t, `{"action":"delete-ca"}`)
	rec = httptest.NewRecorder()
	apiMitmCaQR(rec, req)
	if res := decodeOK(t, rec); res["ok"] != false {
		t.Fatalf("删 CA 后 ca-qr 应失败：%v", res)
	}
}
