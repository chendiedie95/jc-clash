package main

import (
	"crypto/sha256"
	"encoding/hex"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// ================= v2.3.7 第 8 项：Tailscale helper =================

func postMesh(t *testing.T, body string) map[string]interface{} {
	t.Helper()
	req := httptest.NewRequest(http.MethodPost, "/api/mesh", strings.NewReader(body))
	rec := httptest.NewRecorder()
	apiMesh(rec, req)
	return decodeOK(t, rec)
}

func getMesh(t *testing.T) map[string]interface{} {
	t.Helper()
	req := httptest.NewRequest(http.MethodGet, "/api/mesh", nil)
	rec := httptest.NewRecorder()
	apiMesh(rec, req)
	return decodeOK(t, rec)
}

// mockHelperServer：模拟 GitHub release 服务器（JCCLASH_APP_REPO 指向它
// 时只走 GitHub 这一路）。asset 是 helper 文件内容，sha 是它对应的
// .sha256 文本；想模拟失败就让 handler 返回 404。
func mockHelperServer(t *testing.T, asset []byte, sha string, status int) *httptest.Server {
	t.Helper()
	return httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if status != http.StatusOK {
			w.WriteHeader(status)
			return
		}
		if strings.HasSuffix(r.URL.Path, ".sha256") {
			_, _ = w.Write([]byte(sha))
			return
		}
		_, _ = w.Write(asset)
	}))
}

func TestMeshStatusWithoutHelper(t *testing.T) {
	defer setTestApp(t, &App{dataDir: t.TempDir()})()
	st := getMesh(t)
	if st["ok"] != true {
		t.Fatalf("GET /api/mesh 应 ok：%v", st)
	}
	if st["helper"] != "missing" {
		t.Errorf("没下过 helper 时状态应为 missing，得到 %v", st["helper"])
	}
	mesh, _ := st["mesh"].(map[string]interface{})
	if mesh["connected"] != false {
		t.Errorf("helper 缺失时绝不能显示已连接：%v", mesh)
	}
	if mesh["state"] != "未启动" {
		t.Errorf("helper 缺失时组网状态应为“未启动”，得到 %v", mesh["state"])
	}
}

func TestMeshHelperDownloadSuccess(t *testing.T) {
	asset := []byte("fake-helper-binary-content")
	sum := sha256.Sum256(asset)
	sha := hex.EncodeToString(sum[:]) + "  jcgo-tailscale\n"
	srv := mockHelperServer(t, asset, sha, http.StatusOK)
	defer srv.Close()
	t.Setenv("JCCLASH_APP_REPO", srv.URL)
	dir := t.TempDir()
	a := &App{dataDir: dir}
	defer setTestApp(t, a)()
	if err := a.downloadMeshHelper(); err != nil {
		t.Fatalf("下载 helper 应成功：%v", err)
	}
	got, err := os.ReadFile(a.meshHelperPath())
	if err != nil {
		t.Fatalf("helper 文件应存在：%v", err)
	}
	if string(got) != string(asset) {
		t.Error("helper 文件内容不对")
	}
	if a.meshHelperState() != "ready" {
		t.Errorf("下载后 helper 状态应为 ready，得到 %q", a.meshHelperState())
	}
}

func TestMeshHelperDownloadHashMismatch(t *testing.T) {
	asset := []byte("fake-helper-binary-content")
	// .sha256 里是另一个哈希 → 应拒绝，不留文件
	sha := strings.Repeat("0", 64) + "  jcgo-tailscale\n"
	srv := mockHelperServer(t, asset, sha, http.StatusOK)
	defer srv.Close()
	t.Setenv("JCCLASH_APP_REPO", srv.URL)
	a := &App{dataDir: t.TempDir()}
	defer setTestApp(t, a)()
	if err := a.downloadMeshHelper(); err == nil {
		t.Fatal("哈希对不上时下载应失败")
	} else if !strings.Contains(err.Error(), "哈希对不上") {
		t.Errorf("错误应提到哈希对不上，得到 %v", err)
	}
	if _, err := os.Stat(a.meshHelperPath()); !os.IsNotExist(err) {
		t.Error("哈希失败后不应留下 helper 文件")
	}
}

func TestMeshHelperDownloadAllSourcesFail(t *testing.T) {
	srv := mockHelperServer(t, nil, "", http.StatusNotFound)
	defer srv.Close()
	t.Setenv("JCCLASH_APP_REPO", srv.URL)
	a := &App{dataDir: t.TempDir()}
	defer setTestApp(t, a)()
	err := a.downloadMeshHelper()
	if err == nil {
		t.Fatal("全部源都失败时下载应报错")
	}
	if !strings.Contains(err.Error(), "全部下载源") {
		t.Errorf("错误应说明已试过全部下载源，得到 %v", err)
	}
}

// TestMeshHelperStartAndStatus：用真实 helper 二进制（Linux 版，
// /tmp/jcgo-tailscale-linux，由构建步骤产出）起子进程：
// /health 通、状态如实报未启动、无 key 登录立刻报需要登录（不挂起、
// 不假装连上）。需要真 helper 文件；没有就跳过（构建时再验）。
func TestMeshHelperStartAndStatus(t *testing.T) {
	helperBin := "/tmp/jcgo-tailscale-linux"
	if _, err := os.Stat(helperBin); err != nil {
		t.Skip("没有 Linux helper 二进制（先构建：cd app/tailscale && go build -o /tmp/jcgo-tailscale-linux ./cmd/jcgo-tailscale）")
	}
	dir := t.TempDir()
	a := &App{dataDir: dir}
	defer setTestApp(t, a)()
	if err := os.MkdirAll(a.meshHelperDir(), 0755); err != nil {
		t.Fatal(err)
	}
	data, err := os.ReadFile(helperBin)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(a.meshHelperPath(), data, 0755); err != nil {
		t.Fatal(err)
	}
	defer a.meshStop()
	if err := a.meshStart(); err != nil {
		t.Fatalf("启动 helper 应成功：%v", err)
	}
	st := getMesh(t)
	if st["helper"] != "ready" || st["helper_running"] != true {
		t.Errorf("helper 应为 ready + 运行中，得到 %v", st)
	}
	mesh, _ := st["mesh"].(map[string]interface{})
	if mesh["connected"] != false || mesh["state"] != "未启动" {
		t.Errorf("没登录时组网状态应为未启动、未连接，得到 %v", mesh)
	}
	// 无 key、无旧状态：登录应立刻报需要登录
	res := postMesh(t, `{"action":"login","auth_key":""}`)
	if res["ok"] != false {
		t.Errorf("无 key 登录应失败，得到 %v", res)
	} else if !strings.Contains(res["error"].(string), "auth key") {
		t.Errorf("无 key 登录错误应提到 auth key，得到 %v", res["error"])
	}
	// ping 也应明确报没启动，而不是编个延迟
	res = postMesh(t, `{"action":"ping","target":"test-node"}`)
	if res["ok"] != false {
		t.Errorf("没连上时 ping 应失败，得到 %v", res)
	}
}

// TestMeshLoginWithoutHelper：helper 缺失时点登录 → 应报下载失败，
// 绝不假装连上（模拟服务器 404，下载立刻失败，不拖时间）。
func TestMeshLoginWithoutHelper(t *testing.T) {
	srv := mockHelperServer(t, nil, "", http.StatusNotFound)
	defer srv.Close()
	t.Setenv("JCCLASH_APP_REPO", srv.URL)
	dir := t.TempDir()
	a := &App{dataDir: dir}
	defer setTestApp(t, a)()
	res := postMesh(t, `{"action":"login","auth_key":"tskey-auth-fake123"}`)
	if res["ok"] != false {
		t.Errorf("helper 缺失时登录应失败，得到 %v", res)
	}
	if errStr, _ := res["error"].(string); !strings.Contains(errStr, "下载失败") {
		t.Errorf("helper 缺失时登录错误应提到下载失败，得到 %q", errStr)
	}
	// auth key 不应进内存（登录都没开始）、也不应写进 app.json
	if a.meshAuthKey != "" {
		t.Error("helper 缺失时登录失败，auth key 不应留在内存里")
	}
	if b, err := os.ReadFile(filepath.Join(dir, "app.json")); err == nil && strings.Contains(string(b), "tskey-auth-fake123") {
		t.Error("auth key 不应写进 app.json")
	}
}
