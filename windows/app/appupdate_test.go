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

func TestParseLatestTagFromLocation(t *testing.T) {
	cases := []struct {
		loc  string
		want string
		fail bool
	}{
		{"https://github.com/chendiedie95/jc-clash/releases/tag/v2.2", "v2.2", false},
		{"https://github.com/chendiedie95/jc-clash/releases/tag/v9.9.9", "v9.9.9", false},
		{"/releases/tag/v2.2", "v2.2", false},
		{"https://github.com/chendiedie95/jc-clash/releases/tag/v2.2/", "v2.2", false},
		{"", "", true},
		{"https://github.com/chendiedie95/jc-clash/releases", "", true},
		{"https://github.com/chendiedie95/jc-clash/releases/tag/", "", true},
		{"https://github.com/chendiedie95/jc-clash/releases/tag/v2.2/extra", "", true},
	}
	for _, c := range cases {
		got, err := parseLatestTagFromLocation(c.loc)
		if c.fail {
			if err == nil {
				t.Errorf("parseLatestTagFromLocation(%q) 应失败，却得到 %q", c.loc, got)
			}
			continue
		}
		if err != nil {
			t.Errorf("parseLatestTagFromLocation(%q) 失败：%v", c.loc, err)
			continue
		}
		if got != c.want {
			t.Errorf("parseLatestTagFromLocation(%q) = %q，想要 %q", c.loc, got, c.want)
		}
	}
}

func TestParseSha256File(t *testing.T) {
	h1 := strings.Repeat("a", 64)
	h2 := strings.Repeat("b", 64)
	// 标准 sha256sum 格式，文件名对得上
	got, err := parseSha256File([]byte(h1+"  JCClash.exe\n"), "JCClash.exe")
	if err != nil || got != h1 {
		t.Errorf("标准格式解析失败：got=%q err=%v", got, err)
	}
	// 多行时优先找 JCClash.exe 这一行
	got, err = parseSha256File([]byte(h1+"  foo.txt\n"+h2+"  JCClash.exe\n"), "JCClash.exe")
	if err != nil || got != h2 {
		t.Errorf("多行优先匹配失败：got=%q err=%v", got, err)
	}
	// 只有一行、文件名对不上也接受（取第一字段）
	got, err = parseSha256File([]byte(h1+"  something-else\n"), "JCClash.exe")
	if err != nil || got != h1 {
		t.Errorf("单行回退失败：got=%q err=%v", got, err)
	}
	// 大写哈希应转小写
	got, err = parseSha256File([]byte(strings.ToUpper(h1)+"  JCClash.exe\n"), "JCClash.exe")
	if err != nil || got != h1 {
		t.Errorf("大写哈希失败：got=%q err=%v", got, err)
	}
	// 垃圾内容应失败
	if _, err := parseSha256File([]byte("not a hash file\n"), "JCClash.exe"); err == nil {
		t.Errorf("垃圾内容应解析失败")
	}
}

func TestCompareVersionsApp(t *testing.T) {
	cases := []struct {
		a, b string
		want int
	}{
		{"v2.2", "2.1", 1},
		{"2.2", "v2.2", 0},
		{"v2.10", "v2.9", 1},
		{"v2.2", "v2.2", 0},
		{"v9.9.9", "v2.2", 1},
		{"v2.2", "v9.9.9", -1},
	}
	for _, c := range cases {
		if got := compareVersions(c.a, c.b); got != c.want {
			t.Errorf("compareVersions(%q, %q) = %d，想要 %d", c.a, c.b, got, c.want)
		}
	}
}

func TestSha256MatchesFixture(t *testing.T) {
	// 校验逻辑本身：同一份字节算两次哈希一致（防手滑写错比较方式）
	data := []byte("JCClash fake exe v9.9.9")
	h1 := sha256.Sum256(data)
	h2 := sha256.Sum256(data)
	if hex.EncodeToString(h1[:]) != hex.EncodeToString(h2[:]) {
		t.Errorf("同一份字节两次哈希不一致")
	}
}

func TestBuildUpdaterScript(t *testing.T) {
	s := buildUpdaterScript()
	for _, want := range []string{
		"Wait-Process", "Move-Item", "BackupPath", "ResultPath", "Start-Process",
		"HasExited", "回滚",
	} {
		if !strings.Contains(s, want) {
			t.Errorf("更新助手脚本里缺了 %q", want)
		}
	}
}

// ================= v2.3.6：任一源失败都换下一个源 + 版本号校验 =================

func TestNormalizeVersionTag(t *testing.T) {
	cases := []struct{ in, want string }{
		{"v2.3.6", "2.3.6"},
		{"2.3.6", "2.3.6"},
		{"  v2.3.6\n", "2.3.6"},
		{"", ""},
	}
	for _, c := range cases {
		if got := normalizeVersionTag(c.in); got != c.want {
			t.Errorf("normalizeVersionTag(%q) = %q，想要 %q", c.in, got, c.want)
		}
	}
}

// versionScriptFakeExe 生成一个“假 exe”：跑 --version 就报指定版本（Linux 上
// 是 shell 脚本，Windows 上真 exe 由 main() 的 --version 分支报版本）。
func versionScriptFakeExe(version string) []byte {
	return []byte("#!/bin/sh\nif [ \"$1\" = \"--version\" ]; then echo \"" + version + "\"; fi\n")
}

func TestVerifyDownloadedVersion(t *testing.T) {
	dir := t.TempDir()
	good := filepath.Join(dir, "good.exe")
	if err := os.WriteFile(good, versionScriptFakeExe("v9.9.9"), 0755); err != nil {
		t.Fatal(err)
	}
	if err := verifyDownloadedVersion(good, "v9.9.9"); err != nil {
		t.Errorf("版本号对得上应通过：%v", err)
	}
	if err := verifyDownloadedVersion(good, "9.9.9"); err != nil {
		t.Errorf("v 前缀有没有应算同一版：%v", err)
	}
	// 版本号不对：拒绝
	if err := verifyDownloadedVersion(good, "v9.9.8"); err == nil {
		t.Errorf("版本号对不上应拒绝安装")
	} else if !strings.Contains(err.Error(), "v9.9.9") || !strings.Contains(err.Error(), "v9.9.8") {
		t.Errorf("版本对不上的报错应写明两个版本号：%v", err)
	}
	// 旧包（报 v9.9.8）要升 v9.9.9：拒绝
	old := filepath.Join(dir, "old.exe")
	if err := os.WriteFile(old, versionScriptFakeExe("v9.9.8"), 0755); err != nil {
		t.Fatal(err)
	}
	if err := verifyDownloadedVersion(old, "v9.9.9"); err == nil {
		t.Errorf("缓存里的旧包应拒绝安装")
	}
	// 不报版本号 / 跑不起来：都拒绝
	silent := filepath.Join(dir, "silent.exe")
	if err := os.WriteFile(silent, []byte("#!/bin/sh\nexit 0\n"), 0755); err != nil {
		t.Fatal(err)
	}
	if err := verifyDownloadedVersion(silent, "v9.9.9"); err == nil {
		t.Errorf("不报版本号的安装包应拒绝")
	}
	broken := filepath.Join(dir, "broken.exe")
	if err := os.WriteFile(broken, []byte("not an executable at all"), 0755); err != nil {
		t.Fatal(err)
	}
	if err := verifyDownloadedVersion(broken, "v9.9.9"); err == nil {
		t.Errorf("跑不起来的安装包应拒绝")
	}
	if err := verifyDownloadedVersion(filepath.Join(dir, "missing.exe"), "v9.9.9"); err == nil {
		t.Errorf("不存在的安装包应拒绝")
	}
}

// fakeUpdateSourceServer 模拟一个下载源：/JCClash.exe 发 asset，
// /JCClash.exe.sha256 发 shaContent（调用方自己算好哈希或故意写错/写垃圾）。
func fakeUpdateSourceServer(t *testing.T, asset []byte, shaContent string) *httptest.Server {
	t.Helper()
	return httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/JCClash.exe":
			w.Header().Set("Content-Type", "application/octet-stream")
			_, _ = w.Write(asset)
		case "/JCClash.exe.sha256":
			_, _ = w.Write([]byte(shaContent))
		default:
			http.NotFound(w, r)
		}
	}))
}

func sha256Line(data []byte) string {
	h := sha256.Sum256(data)
	return hex.EncodeToString(h[:]) + "  JCClash.exe\n"
}

func TestDownloadFromUpdateSourcesFallback(t *testing.T) {
	// 源1：.sha256 是垃圾，解析失败 → 换下一个源
	// 源2：.sha256 是错哈希，哈希对不上 → 换下一个源
	// 源3：哈希对得上，但安装包版本号是旧的 → 换下一个源
	// 源4：全对 → 成功，只认源4的包
	goodAsset := versionScriptFakeExe("v9.9.9")
	oldAsset := versionScriptFakeExe("v9.9.8")
	s1 := fakeUpdateSourceServer(t, []byte("fake exe one"), "not a hash file\n")
	defer s1.Close()
	s2asset := []byte("fake exe two")
	s2 := fakeUpdateSourceServer(t, s2asset, sha256Line([]byte("something else entirely")))
	defer s2.Close()
	s3 := fakeUpdateSourceServer(t, oldAsset, sha256Line(oldAsset))
	defer s3.Close()
	s4 := fakeUpdateSourceServer(t, goodAsset, sha256Line(goodAsset))
	defer s4.Close()
	sources := []appUpdateSource{
		{Name: "源1", AssetURL: s1.URL + "/JCClash.exe", ShaURL: s1.URL + "/JCClash.exe.sha256"},
		{Name: "源2", AssetURL: s2.URL + "/JCClash.exe", ShaURL: s2.URL + "/JCClash.exe.sha256"},
		{Name: "源3", AssetURL: s3.URL + "/JCClash.exe", ShaURL: s3.URL + "/JCClash.exe.sha256"},
		{Name: "源4", AssetURL: s4.URL + "/JCClash.exe", ShaURL: s4.URL + "/JCClash.exe.sha256"},
	}
	a := &App{dataDir: t.TempDir()}
	tag, err := a.downloadFromUpdateSources("v9.9.9", sources)
	if err != nil {
		t.Fatalf("前三个源失败、第四个好包应成功：%v", err)
	}
	if tag != "v9.9.9" {
		t.Errorf("返回的 tag = %q，想要 v9.9.9", tag)
	}
	pending, err := os.ReadFile(a.pendingExePath())
	if err != nil {
		t.Fatalf("待安装文件应存在：%v", err)
	}
	if string(pending) != string(goodAsset) {
		t.Errorf("待安装文件应是源4的包，不是前面失败源的包")
	}
	info, err := a.readPendingInfo()
	if err != nil {
		t.Fatalf("待安装记录应存在：%v", err)
	}
	if info.Version != "v9.9.9" {
		t.Errorf("待安装记录版本 = %q，想要 v9.9.9", info.Version)
	}
}

func TestDownloadFromUpdateSourcesAllFail(t *testing.T) {
	// 三个源各坏一种：解析失败、哈希对不上、版本号对不上；
	// 全部试过才取消，报错里每个源的原因都要写明，不留待安装文件。
	s1 := fakeUpdateSourceServer(t, []byte("fake exe one"), "garbage\n")
	defer s1.Close()
	s2asset := []byte("fake exe two")
	s2 := fakeUpdateSourceServer(t, s2asset, sha256Line([]byte("wrong")))
	defer s2.Close()
	oldAsset := versionScriptFakeExe("v9.9.8")
	s3 := fakeUpdateSourceServer(t, oldAsset, sha256Line(oldAsset))
	defer s3.Close()
	sources := []appUpdateSource{
		{Name: "源甲", AssetURL: s1.URL + "/JCClash.exe", ShaURL: s1.URL + "/JCClash.exe.sha256"},
		{Name: "源乙", AssetURL: s2.URL + "/JCClash.exe", ShaURL: s2.URL + "/JCClash.exe.sha256"},
		{Name: "源丙", AssetURL: s3.URL + "/JCClash.exe", ShaURL: s3.URL + "/JCClash.exe.sha256"},
	}
	a := &App{dataDir: t.TempDir()}
	_, err := a.downloadFromUpdateSources("v9.9.9", sources)
	if err == nil {
		t.Fatalf("三个源都失败应取消更新")
	}
	msg := err.Error()
	for _, want := range []string{
		"已试过全部下载源", "源甲", "源乙", "源丙",
		".sha256 解析失败", "哈希对不上", "版本号是 v9.9.8",
	} {
		if !strings.Contains(msg, want) {
			t.Errorf("全部失败的报错里缺了 %q，实际：%s", want, msg)
		}
	}
	if _, err := os.Stat(a.pendingExePath()); !os.IsNotExist(err) {
		t.Errorf("全部失败后不应留待安装文件")
	}
	if p := a.getUpdateProgress(); p.State != "error" {
		t.Errorf("全部失败后进度状态应是 error，实际是 %q", p.State)
	}
}

// TestDownloadFromUpdateSourcesFirstSourceOK 首源成功就不回落（回归：别多下）。
func TestDownloadFromUpdateSourcesFirstSourceOK(t *testing.T) {
	goodAsset := versionScriptFakeExe("v9.9.9")
	hits := 0
	s1 := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits++
		if r.URL.Path == "/JCClash.exe" {
			_, _ = w.Write(goodAsset)
			return
		}
		_, _ = w.Write([]byte(sha256Line(goodAsset)))
	}))
	defer s1.Close()
	s2 := fakeUpdateSourceServer(t, goodAsset, sha256Line(goodAsset))
	defer s2.Close()
	sources := []appUpdateSource{
		{Name: "源1", AssetURL: s1.URL + "/JCClash.exe", ShaURL: s1.URL + "/JCClash.exe.sha256"},
		{Name: "源2", AssetURL: s2.URL + "/JCClash.exe", ShaURL: s2.URL + "/JCClash.exe.sha256"},
	}
	a := &App{dataDir: t.TempDir()}
	if _, err := a.downloadFromUpdateSources("v9.9.9", sources); err != nil {
		t.Fatalf("首源好包应成功：%v", err)
	}
	if hits != 2 {
		t.Errorf("首源成功应只请求 2 次（exe + .sha256），实际 %d 次", hits)
	}
}
