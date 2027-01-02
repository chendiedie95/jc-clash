// cli.go：v2.9.0 本地 CLI（Windows/Linux 先行）：
//   jcgo cli status / nodes / connections / doctor [--json] [--port N]
//
// 给脚本和噜噜用：查状态不用开 App。复用现有的本地 REST 接口
// （/api/status、/api/proxies、/api/connections、/api/diag），
// 不另起一套；只读本机回环，不对外暴露。
// 安卓先不做（adb 不方便）。
//
// 找运行中的实例：--port 或 JCGO_UI_PORT 指定端口；否则读启动时
// 写下的 ui.port 文件；再不行就扫 18080–18179（/api/status 能
// 通就是 JCGo）。App 没在跑时明确报错，退出码 2（与参数错误 1 区分）。
//
// 退出码：0 正常；1 参数/请求错误（doctor 有检查项失败也是 1）；
// 2 JCGo 没在跑。
package main

import (
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"sort"
	"strconv"
	"strings"
	"time"
)

const (
	cliExitOK       = 0
	cliExitError    = 1
	cliExitNotRunning = 2
)

var cliHTTPClient = &http.Client{Timeout: 65 * time.Second}

// cliUsage：用法说明。
func cliUsage() string {
	return `用法：jcgo cli <命令> [--json] [--port 端口]

命令：
  status       运行状态（版本、开关、当前节点、模式、上下行、今日流量）
  nodes        节点列表（名字、协议、当前标记、出口归属）
  connections  当前连接（域名、规则、链路、上下行、时长）
  doctor       一键诊断（网站连通性、流媒体解锁、泄漏、下载测速）

选项：
  --json       输出原始 JSON（给脚本解析）
  --port N     指定 JCGo 界面端口（默认自动找：ui.port 文件 → 扫 18080–18179）
  --help       显示本说明

注意：CLI 只读本机上正在跑的 JCGo；没在跑时退出码 2。`
}

// runCLI：CLI 入口（main 里 os.Args[1]=="cli" 时调），返回进程退出码。
func runCLI(args []string) int {
	jsonOut := false
	port := 0
	var cmd string
	for _, a := range args {
		switch {
		case a == "--json":
			jsonOut = true
		case a == "--help" || a == "-h":
			fmt.Println(cliUsage())
			return cliExitOK
		case strings.HasPrefix(a, "--port="):
			n, err := strconv.Atoi(strings.TrimPrefix(a, "--port="))
			if err != nil || n < 1 || n > 65535 {
				fmt.Fprintln(os.Stderr, "端口不对："+a)
				return cliExitError
			}
			port = n
		case strings.HasPrefix(a, "--port"):
			fmt.Fprintln(os.Stderr, "端口请写成 --port=18080")
			return cliExitError
		case strings.HasPrefix(a, "-"):
			fmt.Fprintf(os.Stderr, "未知选项：%s\n%s\n", a, cliUsage())
			return cliExitError
		case cmd == "":
			cmd = a
		default:
			fmt.Fprintf(os.Stderr, "多余参数：%s\n%s\n", a, cliUsage())
			return cliExitError
		}
	}
	if cmd == "" {
		fmt.Fprintln(os.Stderr, cliUsage())
		return cliExitError
	}
	if cmd != "status" && cmd != "nodes" && cmd != "connections" && cmd != "doctor" {
		fmt.Fprintf(os.Stderr, "未知命令：%s\n%s\n", cmd, cliUsage())
		return cliExitError
	}
	if port == 0 {
		if env := strings.TrimSpace(os.Getenv("JCGO_UI_PORT")); env != "" {
			if n, err := strconv.Atoi(env); err == nil && n >= 1 && n <= 65535 {
				port = n
			}
		}
	}
	if port == 0 {
		p, err := cliFindUIPort()
		if err != nil {
			fmt.Fprintln(os.Stderr, "JCGo 没在跑（找不到界面端口）：先启动 JCGo 再用 cli")
			return cliExitNotRunning
		}
		port = p
	}
	base := fmt.Sprintf("http://127.0.0.1:%d", port)
	switch cmd {
	case "status":
		return cliStatus(base, jsonOut)
	case "nodes":
		return cliNodes(base, jsonOut)
	case "connections":
		return cliConnections(base, jsonOut)
	case "doctor":
		return cliDoctor(base, jsonOut)
	}
	return cliExitError
}

// cliFindUIPort：找运行中实例的界面端口（ui.port 文件 → 扫 18080–18179）。
func cliFindUIPort() (int, error) {
	if b, err := os.ReadFile(uiPortFilePath()); err == nil {
		if n, err := strconv.Atoi(strings.TrimSpace(string(b))); err == nil && n >= 1 && n <= 65535 {
			if cliProbePort(n) {
				return n, nil
			}
		}
	}
	for p := uiPortPref; p < uiPortPref+100; p++ {
		if cliProbePort(p) {
			return p, nil
		}
	}
	return 0, fmt.Errorf("找不到运行中的 JCGo")
}

// uiPortFilePath：启动时写的界面端口文件（dataDir/ui.port）。
func uiPortFilePath() string {
	return dataDir() + string(os.PathSeparator) + "ui.port"
}

// writeUIPortFile：启动时把界面端口写文件（CLI 靠它找实例；
// 文件过期不要紧，CLI 每次都拿 /api/status 验活）。
func writeUIPortFile(port int) {
	_ = os.WriteFile(uiPortFilePath(), []byte(strconv.Itoa(port)), 0600)
}

// cliProbePort：该端口是不是 JCGo（/api/status 通且带 app_version）。
func cliProbePort(port int) bool {
	body, err := cliGet(fmt.Sprintf("http://127.0.0.1:%d/api/status", port), 2*time.Second)
	if err != nil {
		return false
	}
	var v map[string]interface{}
	if json.Unmarshal(body, &v) != nil {
		return false
	}
	_, ok := v["app_version"]
	return ok
}

// cliGet：GET 一把（超时可配），非 200 也当错。
func cliGet(url string, timeout time.Duration) ([]byte, error) {
	client := cliHTTPClient
	if timeout > 0 {
		client = &http.Client{Timeout: timeout}
	}
	resp, err := client.Get(url)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("HTTP %d", resp.StatusCode)
	}
	return io.ReadAll(io.LimitReader(resp.Body, 4<<20))
}

// cliFetchJSON：GET 一个接口并解析成 map。
func cliFetchJSON(base, path string) (map[string]interface{}, error) {
	body, err := cliGet(base+path, 0)
	if err != nil {
		return nil, err
	}
	var v map[string]interface{}
	if err := json.Unmarshal(body, &v); err != nil {
		return nil, fmt.Errorf("解析响应失败：%v", err)
	}
	return v, nil
}

// cliPrintJSON：--json 时原样输出（给脚本解析）。
func cliPrintJSON(v map[string]interface{}) int {
	b, _ := json.MarshalIndent(v, "", "  ")
	fmt.Println(string(b))
	return cliExitOK
}

// cliNotRunning：接口说代理没开（status 除外，status 本身就是状态）。
func cliNotRunning(v map[string]interface{}) bool {
	if ok, _ := v["ok"].(bool); !ok {
		if msg, _ := v["error"].(string); strings.Contains(msg, "代理未开启") {
			return true
		}
	}
	return false
}

func cliStr(v map[string]interface{}, key string) string {
	s, _ := v[key].(string)
	return s
}

func cliBool(v map[string]interface{}, key string) bool {
	b, _ := v[key].(bool)
	return b
}

// cliStatus：运行状态。
func cliStatus(base string, jsonOut bool) int {
	v, err := cliFetchJSON(base, "/api/status")
	if err != nil {
		fmt.Fprintln(os.Stderr, "连不上 JCGo："+err.Error())
		return cliExitNotRunning
	}
	if jsonOut {
		return cliPrintJSON(v)
	}
	fmt.Printf("JCGo %s\n", cliStr(v, "app_version"))
	fmt.Printf("状态：%s\n", cliRunningText(cliBool(v, "running")))
	fmt.Printf("当前节点：%s\n", cliNonEmpty(cliStr(v, "current"), "—"))
	fmt.Printf("模式：%s\n", cliStr(v, "mode"))
	fmt.Printf("上下行：↑%s ↓%s\n", cliStr(v, "speedUp"), cliStr(v, "speedDown"))
	fmt.Printf("今日流量：↑%s ↓%s\n", cliStr(v, "today_up"), cliStr(v, "today_down"))
	fmt.Printf("节点数：%v\n", v["nodeCount"])
	if e := cliStr(v, "error"); e != "" {
		fmt.Printf("最近错误：%s\n", e)
	}
	return cliExitOK
}

func cliRunningText(running bool) string {
	if running {
		return "运行中"
	}
	return "已停止"
}

func cliNonEmpty(s, fallback string) string {
	if s == "" {
		return fallback
	}
	return s
}

// cliNodes：节点列表。
func cliNodes(base string, jsonOut bool) int {
	v, err := cliFetchJSON(base, "/api/proxies")
	if err != nil {
		fmt.Fprintln(os.Stderr, "连不上 JCGo："+err.Error())
		return cliExitNotRunning
	}
	if jsonOut {
		return cliPrintJSON(v)
	}
	if cliNotRunning(v) {
		fmt.Println("代理未开启，先启动代理再列节点")
		return cliExitNotRunning
	}
	proxies, _ := v["proxies"].([]interface{})
	types, _ := v["types"].(map[string]interface{})
	exits, _ := v["node_exit"].(map[string]interface{})
	ids, _ := v["node_pool_ids"].(map[string]interface{})
	current := cliStr(v, "current")
	names := make([]string, 0, len(proxies))
	for _, p := range proxies {
		if s, ok := p.(string); ok {
			names = append(names, s)
		}
	}
	sort.Strings(names)
	fmt.Printf("节点（%d 个，当前：%s）\n", len(names), cliNonEmpty(current, "—"))
	for _, n := range names {
		mark := " "
		if n == current {
			mark = "*"
		}
		typ, _ := types[n].(string)
		exit := ""
		if e, ok := exits[cliNodeExitKey(ids, n)].(map[string]interface{}); ok && cliBool(e, "ok") {
			exit = " 出口：" + cliStr(e, "country")
			if org := cliStr(e, "org"); org != "" {
				exit += " · " + org
			}
		}
		fmt.Printf("%s %-28s %-12s%s\n", mark, n, typ, exit)
	}
	return cliExitOK
}

// cliNodeExitKey：节点名 → 探针缓存的键（节点 ID；没有映射时回落到名字）。
func cliNodeExitKey(ids map[string]interface{}, name string) string {
	if ids != nil {
		if id, ok := ids[name].(string); ok && id != "" {
			return id
		}
	}
	return name
}

// cliConnections：当前连接。
func cliConnections(base string, jsonOut bool) int {
	v, err := cliFetchJSON(base, "/api/connections")
	if err != nil {
		fmt.Fprintln(os.Stderr, "连不上 JCGo："+err.Error())
		return cliExitNotRunning
	}
	if jsonOut {
		return cliPrintJSON(v)
	}
	if !cliBool(v, "running") {
		fmt.Println("代理未开启，没有连接")
		return cliExitNotRunning
	}
	list, _ := v["connections"].([]interface{})
	fmt.Printf("连接（%d 条）\n", len(list))
	for _, item := range list {
		c, ok := item.(map[string]interface{})
		if !ok {
			continue
		}
		up, _ := c["upload"].(float64)
		down, _ := c["download"].(float64)
		dur, _ := c["duration"].(float64)
		fmt.Printf("- %s [%s] %s ↑%s ↓%s %ds\n",
			cliStr(c, "host"), cliStr(c, "rule"), cliStr(c, "chains"),
			formatBytes(int64(up)), formatBytes(int64(down)), int64(dur))
	}
	return cliExitOK
}

// cliDoctor：一键诊断。
func cliDoctor(base string, jsonOut bool) int {
	v, err := cliFetchJSON(base, "/api/diag")
	if err != nil {
		fmt.Fprintln(os.Stderr, "连不上 JCGo："+err.Error())
		return cliExitNotRunning
	}
	if jsonOut {
		return cliPrintJSON(v)
	}
	if cliNotRunning(v) {
		fmt.Println("代理未开启，先启动代理再诊断")
		return cliExitNotRunning
	}
	fmt.Printf("诊断（节点：%s，%s）\n", cliStr(v, "node"), cliStr(v, "at"))
	failed := 0
	items, _ := v["items"].([]interface{})
	for _, item := range items {
		it, ok := item.(map[string]interface{})
		if !ok {
			continue
		}
		mark := "✓"
		if !cliBool(it, "ok") {
			mark = "✗"
			failed++
		}
		fmt.Printf("%s %s：%s\n", mark, cliStr(it, "name"), cliStr(it, "detail"))
	}
	if failed > 0 {
		fmt.Printf("有 %d 项没通过\n", failed)
		return cliExitError
	}
	fmt.Println("全部通过")
	return cliExitOK
}
