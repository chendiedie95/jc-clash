package main

// 核心自动更新多源回落单测：源列表顺序与 URL 构造、跳转解析、
// 单源哈希失败进下一源、全部失败时错误含各源原因。

import (
	"crypto/sha256"
	"encoding/hex"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
)

// fakeCoreSourceServer 模拟一个核心下载源：/mihomo-*.gz 发 asset，
// 同名 + .sha256 发 shaContent（调用方自己算好哈希或故意写错/写垃圾）；
// 404 时两个路径都返回 404。返回服务器与各路径的命中次数。
func fakeCoreSourceServer(t *testing.T, asset []byte, shaContent string, shaStatus, assetStatus int) (*httptest.Server, *int, *int) {
	t.Helper()
	shaHits, assetHits := 0, 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.HasSuffix(r.URL.Path, ".sha256") || strings.HasSuffix(r.URL.Path, "checksums.txt") {
			shaHits++
			if shaStatus != 200 {
				http.NotFound(w, r)
				return
			}
			_, _ = w.Write([]byte(shaContent))
			return
		}
		assetHits++
		if assetStatus != 200 {
			http.NotFound(w, r)
			return
		}
		_, _ = w.Write(asset)
	}))
	return srv, &shaHits, &assetHits
}

func coreSha256Line(data []byte, assetName string) string {
	h := sha256.Sum256(data)
	return hex.EncodeToString(h[:]) + "  " + assetName + "\n"
}

func TestCoreDownloadSourcesOrder(t *testing.T) {
	t.Setenv("JCCLASH_CORE_PAGES", "http://pages.example")
	t.Setenv("JCCLASH_CORE_JIAN", "http://jian.example")
	t.Setenv("JCCLASH_CORE_GITHUB", "http://github.example/MetaCubeX/mihomo")
	t.Setenv("JCCLASH_CORE_VERCEL", "http://vercel.example")
	tag := "v9.9.9"
	assetName := coreAssetName(tag)
	sources := coreDownloadSources(tag)
	wantNames := []string{"GitHub Pages", "jian.loc.cc", "GitHub", "Vercel"}
	if len(sources) != len(wantNames) {
		t.Fatalf("源数量 = %d，想要 %d", len(sources), len(wantNames))
	}
	for i, want := range wantNames {
		if sources[i].Name != want {
			t.Errorf("源 %d 名字 = %q，想要 %q", i, sources[i].Name, want)
		}
	}
	// 顺序：Pages → jian.loc.cc → GitHub 官方 → Vercel
	if sources[0].AssetURL != "http://pages.example/"+assetName {
		t.Errorf("Pages 源包地址 = %q", sources[0].AssetURL)
	}
	if sources[0].ShaURL != "http://pages.example/"+assetName+".sha256" {
		t.Errorf("Pages 源哈希地址 = %q", sources[0].ShaURL)
	}
	if sources[1].AssetURL != "http://jian.example/"+assetName {
		t.Errorf("jian.loc.cc 源包地址 = %q", sources[1].AssetURL)
	}
	if sources[1].ShaURL != "http://jian.example/"+assetName+".sha256" {
		t.Errorf("jian.loc.cc 源哈希地址 = %q", sources[1].ShaURL)
	}
	// GitHub 官方源：包走 /releases/download/{tag}/，没有哈希文件（ShaURL 为空），
	// 走下载两次比对哈希——v1.19.35 的 release 里没有 checksums 文件
	if sources[2].AssetURL != "http://github.example/MetaCubeX/mihomo/releases/download/"+tag+"/"+assetName {
		t.Errorf("GitHub 源包地址 = %q", sources[2].AssetURL)
	}
	if sources[2].ShaURL != "" {
		t.Errorf("GitHub 源不应有哈希文件地址（release 里没有 checksums），实际 ShaURL = %q", sources[2].ShaURL)
	}
	if sources[3].AssetURL != "http://vercel.example/"+assetName {
		t.Errorf("Vercel 源包地址 = %q", sources[3].AssetURL)
	}
	if sources[3].ShaURL != "http://vercel.example/"+assetName+".sha256" {
		t.Errorf("Vercel 源哈希地址 = %q", sources[3].ShaURL)
	}
}

func TestCoreDownloadSourcesDefaults(t *testing.T) {
	// 不设环境变量时用默认镜像地址；包名按平台走 coreAssetName（Linux 是 .gz，Windows 是 .zip）
	os.Unsetenv("JCCLASH_CORE_PAGES")
	os.Unsetenv("JCCLASH_CORE_JIAN")
	os.Unsetenv("JCCLASH_CORE_GITHUB")
	os.Unsetenv("JCCLASH_CORE_VERCEL")
	tag := "v1.19.36"
	assetName := coreAssetName(tag)
	sources := coreDownloadSources(tag)
	if len(sources) != 4 {
		t.Fatalf("默认源数量 = %d，想要 4", len(sources))
	}
	if sources[0].AssetURL != "https://chendiedie95.github.io/jcgo-downloads/"+assetName {
		t.Errorf("默认 Pages 源 = %q", sources[0].AssetURL)
	}
	if sources[1].AssetURL != "https://jian.loc.cc/software/"+assetName {
		t.Errorf("默认 jian.loc.cc 源 = %q", sources[1].AssetURL)
	}
	if sources[2].AssetURL != "https://github.com/MetaCubeX/mihomo/releases/download/"+tag+"/"+assetName {
		t.Errorf("默认 GitHub 源 = %q", sources[2].AssetURL)
	}
	if sources[2].ShaURL != "" {
		t.Errorf("默认 GitHub 源不应有哈希文件地址，实际 ShaURL = %q", sources[2].ShaURL)
	}
	if sources[3].AssetURL != "https://jcgo-downloads.vercel.app/"+assetName {
		t.Errorf("默认 Vercel 源 = %q", sources[3].AssetURL)
	}
	// zip 与 gz 两种包名都由 coreAssetName 按平台定：Linux 构建下是 .gz
	if !strings.HasSuffix(assetName, ".gz") && !strings.HasSuffix(assetName, ".zip") {
		t.Errorf("包名后缀不对：%q", assetName)
	}
}

func TestParseCoreChecksum(t *testing.T) {
	assetName := coreAssetName("v9.9.9")
	h1 := strings.Repeat("a", 64)
	h2 := strings.Repeat("b", 64)
	// 多行哈希文件：精确匹配本包那一行
	got, err := parseCoreChecksum([]byte(h1+"  mihomo-linux-amd64-v1.19.35.gz\n"+h2+"  "+assetName+"\n"), assetName)
	if err != nil || got != h2 {
		t.Errorf("多行精确匹配失败：got=%q err=%v", got, err)
	}
	// 镜像 .sha256 单行：文件名对得上
	got, err = parseCoreChecksum([]byte(h1+"  "+assetName+"\n"), assetName)
	if err != nil || got != h1 {
		t.Errorf("单行解析失败：got=%q err=%v", got, err)
	}
	// 单行、文件名对不上也接受（只有一行有效哈希时取它）
	got, err = parseCoreChecksum([]byte(h1+"  something-else\n"), assetName)
	if err != nil || got != h1 {
		t.Errorf("单行回退失败：got=%q err=%v", got, err)
	}
	// 大写哈希应转小写
	got, err = parseCoreChecksum([]byte(strings.ToUpper(h1)+"  "+assetName+"\n"), assetName)
	if err != nil || got != h1 {
		t.Errorf("大写哈希失败：got=%q err=%v", got, err)
	}
	// 多行、没有本包那一行：应报错，不能拿别的包的哈希顶替
	if _, err := parseCoreChecksum([]byte(h1+"  other-a\n"+h2+"  other-b\n"), assetName); err == nil {
		t.Errorf("多行里没有本包应报错")
	} else if !strings.Contains(err.Error(), assetName) {
		t.Errorf("缺项报错应写明包名：%v", err)
	}
	// 垃圾内容应失败
	if _, err := parseCoreChecksum([]byte("not a hash file\n"), assetName); err == nil {
		t.Errorf("垃圾内容应解析失败")
	}
}

func TestFetchLatestCoreTagRedirect(t *testing.T) {
	// 302 跳转拿 tag，不走 GitHub API
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/releases/latest" {
			w.Header().Set("Location", "http://127.0.0.1/releases/tag/v9.9.9")
			w.WriteHeader(302)
			return
		}
		http.NotFound(w, r)
	}))
	defer srv.Close()
	t.Setenv("JCCLASH_MIHOMO_API", srv.URL+"/releases/latest")
	a := &App{}
	tag, err := a.fetchLatestCoreTag()
	if err != nil {
		t.Fatalf("302 跳转应拿到 tag：%v", err)
	}
	if tag != "v9.9.9" {
		t.Errorf("tag = %q，想要 v9.9.9", tag)
	}
	// 非跳转（200）应报错，不静默当成最新版
	srv2 := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(`{"tag_name":"v9.9.9"}`))
	}))
	defer srv2.Close()
	t.Setenv("JCCLASH_MIHOMO_API", srv2.URL+"/releases/latest")
	if _, err := a.fetchLatestCoreTag(); err == nil {
		t.Errorf("发布页返回 200（不是跳转）应报错")
	} else if !strings.Contains(err.Error(), "跳转") {
		t.Errorf("非跳转报错应说明应为跳转：%v", err)
	}
}

func TestDownloadCoreFromSourcesFallback(t *testing.T) {
	assetName := coreAssetName("v9.9.9")
	goodAsset := []byte("fake core package v9.9.9")
	// 源1：.sha256 是垃圾，解析失败 → 换下一个源（且因为先下哈希再下包，不应请求包）
	s1, s1sha, s1asset := fakeCoreSourceServer(t, goodAsset, "not a hash file\n", 200, 200)
	defer s1.Close()
	// 源2：哈希文件是错哈希，下包后对照不上 → 换下一个源
	s2, _, _ := fakeCoreSourceServer(t, goodAsset, coreSha256Line([]byte("something else"), assetName), 200, 200)
	defer s2.Close()
	// 源3：哈希文件 404 → 换下一个源
	s3, _, _ := fakeCoreSourceServer(t, goodAsset, "", 404, 200)
	defer s3.Close()
	// 源4：哈希对得上 → 成功，只认源4的包
	s4, _, _ := fakeCoreSourceServer(t, goodAsset, coreSha256Line(goodAsset, assetName), 200, 200)
	defer s4.Close()
	sources := []appUpdateSource{
		{Name: "源1", AssetURL: s1.URL + "/" + assetName, ShaURL: s1.URL + "/" + assetName + ".sha256"},
		{Name: "源2", AssetURL: s2.URL + "/" + assetName, ShaURL: s2.URL + "/" + assetName + ".sha256"},
		{Name: "源3", AssetURL: s3.URL + "/" + assetName, ShaURL: s3.URL + "/" + assetName + ".sha256"},
		{Name: "源4", AssetURL: s4.URL + "/" + assetName, ShaURL: s4.URL + "/" + assetName + ".sha256"},
	}
	a := &App{}
	got, err := a.downloadCoreFromSources("v9.9.9", sources)
	if err != nil {
		t.Fatalf("前三个源失败、第四个好包应成功：%v", err)
	}
	if string(got) != string(goodAsset) {
		t.Errorf("应返回源4的好包")
	}
	if *s1sha != 1 || *s1asset != 0 {
		t.Errorf("哈希文件解析失败的源应只请求哈希文件 1 次、不请求包，实际哈希 %d 次、包 %d 次", *s1sha, *s1asset)
	}
}

func TestDownloadCoreFromSourcesAllFail(t *testing.T) {
	assetName := coreAssetName("v9.9.9")
	// 三个源各坏一种：哈希 404、哈希对不上、包 404；
	// 全部试过才取消，报错里每个源的原因都要写明
	s1, _, _ := fakeCoreSourceServer(t, []byte("x"), "", 404, 200)
	defer s1.Close()
	s2asset := []byte("fake core two")
	s2, _, _ := fakeCoreSourceServer(t, s2asset, coreSha256Line([]byte("wrong"), assetName), 200, 200)
	defer s2.Close()
	s3, _, _ := fakeCoreSourceServer(t, []byte("x"), coreSha256Line([]byte("x"), assetName), 200, 404)
	defer s3.Close()
	sources := []appUpdateSource{
		{Name: "源甲", AssetURL: s1.URL + "/" + assetName, ShaURL: s1.URL + "/" + assetName + ".sha256"},
		{Name: "源乙", AssetURL: s2.URL + "/" + assetName, ShaURL: s2.URL + "/" + assetName + ".sha256"},
		{Name: "源丙", AssetURL: s3.URL + "/" + assetName, ShaURL: s3.URL + "/" + assetName + ".sha256"},
	}
	a := &App{}
	_, err := a.downloadCoreFromSources("v9.9.9", sources)
	if err == nil {
		t.Fatalf("三个源都失败应取消更新")
	}
	msg := err.Error()
	for _, want := range []string{
		"已试过全部下载源", "源甲", "源乙", "源丙",
		"哈希文件下载失败", "哈希对不上",
	} {
		if !strings.Contains(msg, want) {
			t.Errorf("全部失败的报错里缺了 %q，实际：%s", want, msg)
		}
	}
}

// flakyCoreSourceServer 模拟 GitHub 官方源（ShaURL 为空）：每次下包轮流返回
// 两份不同的内容，模拟两次下载对不上的情况；stable=true 时每次都返回同一份。
func flakyCoreSourceServer(t *testing.T, first, second []byte, stable bool) (*httptest.Server, *int) {
	t.Helper()
	hits := 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits++
		if stable || hits%2 == 1 {
			_, _ = w.Write(first)
			return
		}
		_, _ = w.Write(second)
	}))
	return srv, &hits
}

func TestDownloadCoreFromSourcesGitHubDoubleDownload(t *testing.T) {
	assetName := coreAssetName("v9.9.9")
	goodAsset := []byte("fake core package v9.9.9")
	// GitHub 官方源（ShaURL 为空）：两次下载内容一致 → 成功，且包正好请求 2 次
	s1, s1hits := flakyCoreSourceServer(t, goodAsset, []byte("different"), true)
	defer s1.Close()
	a := &App{}
	got, err := a.downloadCoreFromSources("v9.9.9", []appUpdateSource{
		{Name: "GitHub", AssetURL: s1.URL + "/" + assetName, ShaURL: ""},
	})
	if err != nil {
		t.Fatalf("两次下载一致应成功：%v", err)
	}
	if string(got) != string(goodAsset) {
		t.Errorf("应返回下载到的包")
	}
	if *s1hits != 2 {
		t.Errorf("双下载验真应请求包 2 次，实际 %d 次", *s1hits)
	}
	// 两次下载内容不一样 → 记原因换下一个镜像源，镜像源好包成功
	s2, _ := flakyCoreSourceServer(t, goodAsset, []byte("different content"), false)
	defer s2.Close()
	s3, _, _ := fakeCoreSourceServer(t, goodAsset, coreSha256Line(goodAsset, assetName), 200, 200)
	defer s3.Close()
	got, err = a.downloadCoreFromSources("v9.9.9", []appUpdateSource{
		{Name: "GitHub", AssetURL: s2.URL + "/" + assetName, ShaURL: ""},
		{Name: "镜像", AssetURL: s3.URL + "/" + assetName, ShaURL: s3.URL + "/" + assetName + ".sha256"},
	})
	if err != nil {
		t.Fatalf("GitHub 两次下载对不上、镜像好包应成功：%v", err)
	}
	if string(got) != string(goodAsset) {
		t.Errorf("应返回镜像源的好包")
	}
	// 两个源都坏：双下载对不上 + 哈希文件 404，报错里两种原因都要有
	s4, _, _ := fakeCoreSourceServer(t, goodAsset, "", 404, 200)
	defer s4.Close()
	_, err = a.downloadCoreFromSources("v9.9.9", []appUpdateSource{
		{Name: "GitHub", AssetURL: s2.URL + "/" + assetName, ShaURL: ""},
		{Name: "镜像", AssetURL: s4.URL + "/" + assetName, ShaURL: s4.URL + "/" + assetName + ".sha256"},
	})
	if err == nil {
		t.Fatalf("两个源都失败应取消更新")
	}
	for _, want := range []string{"已试过全部下载源", "GitHub", "镜像", "两次下载的哈希对不上", "哈希文件下载失败"} {
		if !strings.Contains(err.Error(), want) {
			t.Errorf("全部失败的报错里缺了 %q，实际：%s", want, err.Error())
		}
	}
}

func TestDownloadCoreFromSourcesFirstSourceOK(t *testing.T) {
	assetName := coreAssetName("v9.9.9")
	goodAsset := []byte("fake core package v9.9.9")
	shaHits, assetHits := 0, 0
	s1 := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.HasSuffix(r.URL.Path, ".sha256") {
			shaHits++
			_, _ = w.Write([]byte(coreSha256Line(goodAsset, assetName)))
			return
		}
		assetHits++
		_, _ = w.Write(goodAsset)
	}))
	defer s1.Close()
	s2, _, _ := fakeCoreSourceServer(t, goodAsset, coreSha256Line(goodAsset, assetName), 200, 200)
	defer s2.Close()
	sources := []appUpdateSource{
		{Name: "源1", AssetURL: s1.URL + "/" + assetName, ShaURL: s1.URL + "/" + assetName + ".sha256"},
		{Name: "源2", AssetURL: s2.URL + "/" + assetName, ShaURL: s2.URL + "/" + assetName + ".sha256"},
	}
	a := &App{}
	if _, err := a.downloadCoreFromSources("v9.9.9", sources); err != nil {
		t.Fatalf("首源好包应成功：%v", err)
	}
	if shaHits != 1 || assetHits != 1 {
		t.Errorf("首源成功应只请求哈希 1 次、包 1 次，实际哈希 %d 次、包 %d 次", shaHits, assetHits)
	}
}
