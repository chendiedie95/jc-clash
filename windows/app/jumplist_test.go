// jumplist_test.go：任务栏跳转列表 + 快捷动作的单测（v2.3.5）。
//
// 沙箱无 Windows：COM 真实调用测不了，这里只覆盖能跑的逻辑——
// 任务表、参数解析、虚表序号常量、非 Windows 桩的明确报错、
// 快捷动作转发（用本地 httptest 假实例验转发逻辑）。
package main

import (
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"runtime"
	"strings"
	"testing"
)

// 任务表：三项，与开始菜单快捷方式一致，全中文。
func TestJumpListTasks(t *testing.T) {
	tasks := jumpListTasks()
	if len(tasks) != 3 {
		t.Fatalf("任务表应有 3 项，实际 %d", len(tasks))
	}
	want := []struct{ title, args string }{
		{"打开界面", ""},
		{"开关代理", "--toggle"},
		{"切换到最快节点", "--fastest"},
	}
	for i, w := range want {
		if tasks[i].Title != w.title || tasks[i].Args != w.args {
			t.Fatalf("任务 %d 应为 %q/%q，实际 %+v", i, w.title, w.args, tasks[i])
		}
		if tasks[i].Desc == "" {
			t.Fatalf("任务 %d 说明不能为空", i)
		}
	}
}

// 参数解析：只认 --toggle / --fastest，其余忽略。
func TestParseQuickAction(t *testing.T) {
	cases := []struct {
		args []string
		want string
	}{
		{[]string{"--toggle"}, "toggle"},
		{[]string{"--fastest"}, "fastest"},
		{[]string{}, ""},
		{[]string{"--elevated-tun"}, ""},
		{[]string{"--parent-pid=123"}, ""},
		{[]string{"--elevated-tun", "--toggle"}, "toggle"},
		{[]string{"--bogus"}, ""},
		{[]string{"--toggle", "--fastest"}, "toggle"}, // 先出现的为准
	}
	for _, c := range cases {
		if got := parseQuickAction(c.args); got != c.want {
			t.Fatalf("parseQuickAction(%v) = %q，应为 %q", c.args, got, c.want)
		}
	}
}

// 虚表序号：按 Windows SDK 头文件（ShObjIdl.h / ShObjIdl_core.h）
// 与 Chromium jumplist.cc 的顺序定死，错一位真机上就调错方法。
// 这里把序号钉住，改虚表时测试会先叫。
func TestJumpListVtblIndices(t *testing.T) {
	// ICustomDestinationList：IUnknown(0~2) 后依次是
	// SetAppID, BeginList, AppendCategory, AppendKnownCategory,
	// AddUserTasks, CommitList, GetRemovedDestinations, DeleteList, AbortList
	if cdlSetAppID != 3 || cdlBeginList != 4 || cdlAddUserTasks != 7 || cdlCommitList != 8 {
		t.Fatalf("ICustomDestinationList 虚表序号不对：SetAppID=%d BeginList=%d AddUserTasks=%d CommitList=%d",
			cdlSetAppID, cdlBeginList, cdlAddUserTasks, cdlCommitList)
	}
	// IShellLinkW：IUnknown(0~2) 后 GetPath=3 … SetPath=20
	if slSetDescription != 7 || slSetWorkingDirectory != 9 || slSetArguments != 11 ||
		slSetShowCmd != 15 || slSetIconLocation != 17 || slSetPath != 20 {
		t.Fatal("IShellLinkW 虚表序号不对")
	}
	// IObjectArray：IUnknown(0~2) 后 GetCount=3, GetAt=4
	if oaGetCount != 3 || oaGetAt != 4 {
		t.Fatal("IObjectArray 虚表序号不对")
	}
}

// 非 Windows 桩：明确报“仅 Windows”，不假装做了。
func TestApplyJumpListNonWindows(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("Windows 下跳过桩测试")
	}
	if jumpListAvailable() {
		t.Fatal("Linux 下 jumpListAvailable 应为 false")
	}
	err := applyJumpList()
	if err == nil || !strings.Contains(err.Error(), "仅支持 Windows") {
		t.Fatalf("Linux 下 applyJumpList 应明确报仅支持 Windows，实际 %v", err)
	}
}

// 快捷动作转发：本地假一个已在跑的实例（httptest），
// forwardQuickAction 应探到它并把 toggle 转过去。
// 注意：这里直接测 probe/post 两个小函数，不碰全局端口扫描
// （扫描 18080~18089 在测试机上可能撞到真服务）。
func TestForwardQuickActionHelpers(t *testing.T) {
	var gotPower string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/status":
			w.Header().Set("Content-Type", "application/json")
			fmt.Fprint(w, `{"ok":true,"running":true}`)
		case "/api/power":
			var req struct {
				On bool `json:"on"`
			}
			_ = json.NewDecoder(r.Body).Decode(&req)
			gotPower = fmt.Sprintf("on=%v", req.On)
			w.Header().Set("Content-Type", "application/json")
			fmt.Fprint(w, `{"ok":true}`)
		case "/api/select-fastest":
			w.Header().Set("Content-Type", "application/json")
			fmt.Fprint(w, `{"ok":true,"node":"测试节点","delay_ms":42}`)
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()
	port := srv.Listener.Addr().(*net.TCPAddr).Port

	found, running := probeRunningInstance(port)
	if !found || !running {
		t.Fatalf("应探到假实例且 running=true，实际 found=%v running=%v", found, running)
	}
	if _, err := postJSONToInstance(port, "/api/power", map[string]bool{"on": false}); err != nil {
		t.Fatalf("转发 /api/power 应成功：%v", err)
	}
	if gotPower != "on=false" {
		t.Fatalf("转发过去的应是 on=false（running=true 时反着关），实际 %q", gotPower)
	}
	if _, err := postJSONToInstance(port, "/api/select-fastest", map[string]interface{}{}); err != nil {
		t.Fatalf("转发 /api/select-fastest 应成功：%v", err)
	}
}

// /api/select-fastest：代理没开时明确报错，不编节点。
func TestAPISelectFastestNotRunning(t *testing.T) {
	a := &App{running: false, proxies: []string{"节点A"}}
	defer setTestApp(t, a)()
	rec := postJSON(t, apiSelectFastest, "/api/select-fastest", "{}")
	if !strings.Contains(rec.Body.String(), "代理未开启") {
		t.Fatalf("代理没开时应明确说没开：%s", rec.Body.String())
	}
}
