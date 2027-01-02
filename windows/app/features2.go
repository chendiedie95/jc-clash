package main

// features2.go：v2.1 追加的 9 个功能 —— 流量提醒、定时开关、深色模式（状态）、
// 托盘快捷开关（后端）、剪贴板识别订阅（后端配合）、扫码导入订阅、收藏节点、
// 开机自启、核心自动更新。全部只在本地运行，不上传任何数据。

import (
	"archive/zip"
	"bytes"
	"compress/gzip"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	_ "image/jpeg"
	_ "image/png"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"time"

	"github.com/makiuchi-d/gozxing"
	"github.com/makiuchi-d/gozxing/qrcode"

	"miniclash/coreapi"
)

// ================= 1. 流量提醒 =================

// trafficAlertInfo 算本月代理流量有没有到提醒线。
// 配额默认 100GB，阈值默认 80%，提醒默认开（TrafficAlertOff=true 才是关）。
func (a *App) trafficAlertInfo() (alert bool, used, quota int64, pct int) {
	quotaGB := a.state.TrafficQuotaGB
	if quotaGB <= 0 {
		quotaGB = 100
	}
	quota = int64(quotaGB) * 1024 * 1024 * 1024
	pct = a.state.TrafficAlertPct
	if pct <= 0 {
		pct = 80
	}
	if pct > 100 {
		pct = 100
	}
	up, down := a.monthTraffic()
	used = up + down
	alert = !a.state.TrafficAlertOff && used >= quota*int64(pct)/100
	return alert, used, quota, pct
}

// ================= 2. 定时开关 =================

func parseHHMM(s string) (int, bool) {
	parts := strings.Split(s, ":")
	if len(parts) != 2 {
		return 0, false
	}
	h, err1 := strconv.Atoi(parts[0])
	m, err2 := strconv.Atoi(parts[1])
	if err1 != nil || err2 != nil || h < 0 || h > 23 || m < 0 || m > 59 {
		return 0, false
	}
	return h*60 + m, true
}

// schedDesired 按时间段算现在代理该开还是该关（支持跨夜，比如 22:00–07:00）
func schedDesired(on, off string, now time.Time) bool {
	onMin, ok1 := parseHHMM(on)
	offMin, ok2 := parseHHMM(off)
	if !ok1 || !ok2 || onMin == offMin {
		return false
	}
	cur := now.Hour()*60 + now.Minute()
	if onMin < offMin {
		return cur >= onMin && cur < offMin
	}
	return cur >= onMin || cur < offMin
}

// schedLoop 每 10 秒看一次时间，到点自动开/关代理
func (a *App) schedLoop() {
	tick := 10 * time.Second
	if v := os.Getenv("JCCLASH_SCHED_TICK"); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n >= 2 {
			tick = time.Duration(n) * time.Second
		}
	}
	t := time.NewTicker(tick)
	defer t.Stop()
	for range t.C {
		a.mu.Lock()
		enabled := a.state.SchedEnabled
		on, off := a.state.SchedOn, a.state.SchedOff
		running := a.running
		a.mu.Unlock()
		if !enabled {
			continue
		}
		want := schedDesired(on, off, time.Now())
		if want == running {
			continue
		}
		if want {
			if _, err := a.powerOnWithFallback(); err != nil {
				logger.Printf("定时开关：到点应开启代理，但启动失败: %v", err)
			} else {
				logger.Println("定时开关：到点已自动开启代理")
			}
		} else {
			a.powerOff()
			logger.Println("定时开关：到点已自动关闭代理")
		}
	}
}

// ================= 7. 收藏节点 =================

// orderProxies 把收藏的节点排前面（保持原有顺序），自动选择组永远放最后
func (a *App) orderProxies(names []string) []string {
	favSet := map[string]bool{}
	for _, f := range a.state.Favorites {
		favSet[f] = true
	}
	var favs, rest, auto []string
	for _, n := range names {
		if n == autoGroupName {
			auto = append(auto, n)
			continue
		}
		if favSet[n] {
			favs = append(favs, n)
		} else {
			rest = append(rest, n)
		}
	}
	out := append(favs, rest...)
	out = append(out, auto...)
	return out
}

func apiFavorites(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		defer app.mu.Unlock()
		favs := app.state.Favorites
		if favs == nil {
			favs = []string{}
		}
		writeJSON(w, map[string]interface{}{"ok": true, "favorites": favs})
		return
	}
	var req struct {
		Name string `json:"name"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Name == "" {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	if req.Name == autoGroupName {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "自动选择组不能收藏"})
		return
	}
	app.mu.Lock()
	found := false
	kept := app.state.Favorites[:0]
	for _, f := range app.state.Favorites {
		if f == req.Name {
			found = true
			continue
		}
		kept = append(kept, f)
	}
	favored := false
	if found {
		app.state.Favorites = kept
	} else {
		// 只收藏当前订阅里有的节点
		known := false
		for _, n := range app.proxies {
			if n == req.Name {
				known = true
				break
			}
		}
		if !known {
			app.mu.Unlock()
			writeJSON(w, map[string]interface{}{"ok": false, "error": "没有这个节点"})
			return
		}
		app.state.Favorites = append(app.state.Favorites, req.Name)
		favored = true
	}
	favs := app.state.Favorites
	app.mu.Unlock()
	app.saveState()
	writeJSON(w, map[string]interface{}{"ok": true, "favorites": favs, "favored": favored})
}

// selectNode 切节点（界面 /api/select 与托盘菜单共用；用户手动选的）。
// 手动选的节点记到 ManualNode（断线自动切备不改它，恢复也不自动切回去）。
func (a *App) selectNode(name string) error {
	// 2b 第 5 步（§6.4，不改设置值）：
	// a) 自研核模式下、当前跑的是默认核心（之前回落过）、目标节点适用时，
	//    不断流切换换不来自研核（出站引擎不同），改走重启，让启动时工厂
	//    重新选核心；切回自研核后代理、测速、流量都走组合适配器。
	// b) 不断流切换被组合适配器拒绝（ErrNodeNotEligible：目标是“自动选择”
	//    或不适用节点）时，按老规矩重启——启动时工厂按新节点重新选核心
	//    （回落默认核心），设置值保持“自研核”不变。
	// 其余情况走原来的不断流切换；自动切备（selectNodeInternal）不走这里。
	a.mu.Lock()
	choiceIsJc := normalizeCoreChoice(a.state.CoreChoice) == CoreChoiceJcCore
	running := a.running
	runningIsCombo := false
	if rc, ok := a.runningCore.(*JcCoreCombo); ok && rc != nil {
		runningIsCombo = true
	}
	eligible := a.nodeEligibleByNameLocked(name)
	a.mu.Unlock()
	if choiceIsJc && running && !runningIsCombo && eligible {
		a.mu.Lock()
		a.state.SelectedNode = name
		a.state.ManualNode = name
		a.state.FailoverFrom = ""
		a.mu.Unlock()
		a.saveState()
		a.powerOff()
		_, err := a.powerOnWithFallback()
		if err == nil {
			a.applyNodeDNSOnSwitch(name)
		}
		return err
	}
	if err := a.ctlSelect(name); err != nil {
		if errors.Is(err, coreapi.ErrNodeNotEligible) {
			a.mu.Lock()
			a.state.SelectedNode = name
			a.state.ManualNode = name
			a.state.FailoverFrom = ""
			a.mu.Unlock()
			a.saveState()
			a.powerOff()
			_, err2 := a.powerOnWithFallback()
			if err2 == nil {
				a.applyNodeDNSOnSwitch(name)
			}
			return err2
		}
		return err
	}
	a.mu.Lock()
	a.state.SelectedNode = name
	a.state.ManualNode = name
	a.state.FailoverFrom = ""
	a.mu.Unlock()
	a.saveState()
	// v2.3.5（A⑧）：开了“切节点时应用专属 DNS”才换 DNS（会重启核心）
	a.applyNodeDNSOnSwitch(name)
	return nil
}

// selectNodeInternal 内部切节点（断线自动切备、游戏加速用；不动手动选择记录）。
func (a *App) selectNodeInternal(name string) error {
	if err := a.ctlSelect(name); err != nil {
		return err
	}
	a.mu.Lock()
	a.state.SelectedNode = name
	a.mu.Unlock()
	a.saveState()
	// v2.3.5（A⑧）：开了“切节点时应用专属 DNS”才换 DNS（会重启核心）
	a.applyNodeDNSOnSwitch(name)
	return nil
}

// ================= 订阅导入（/api/subscription 与扫码导入共用） =================

// doImportSubscription 导入一条订阅并重启核心
// v2.7.5：应用前备份配置；应用失败或应用后起不来时恢复旧配置再起。
func (a *App) doImportSubscription(rawURL string) (count int, warn string, err error) {
	a.refreshMu.Lock()
	defer a.refreshMu.Unlock()
	wasRunning := a.running
	if wasRunning {
		a.powerOff()
	}
	if err := a.backupCoreConfig(); err != nil {
		if wasRunning {
			_, _ = a.powerOnWithFallback()
		}
		return 0, "", fmt.Errorf("备份当前配置失败: %v", err)
	}
	if err := a.applySubscription(rawURL); err != nil {
		a.lastErr = err.Error()
		a.restoreConfigAfterFailedApply()
		if wasRunning {
			_, _ = a.powerOnWithFallback()
		}
		return 0, "", err
	}
	a.lastErr = ""
	warn, err = a.powerOnWithFallback()
	if err != nil {
		a.restoreConfigAfterFailedApply()
		if _, err2 := a.powerOnWithFallback(); err2 != nil {
			return 0, "", fmt.Errorf("新订阅应用后启动失败，已恢复旧配置（恢复后启动也失败: %v；原错误: %v）", err2, err)
		}
		return 0, "", fmt.Errorf("新订阅应用后启动失败，已恢复旧配置: %v", err)
	}
	a.discardCoreConfigBackup()
	return len(a.proxies), warn, nil
}

// ================= 浏览器导入订阅（/api/cf-import/* 共用） =================

// doImportSubscriptionBytes 用给定的页面正文导入一条订阅并重启核心。
// 浏览器过验证拿到的正文走这里；纯 HTTP 拉取的仍走 doImportSubscription。
// v2.7.5：同 doImportSubscription，应用前备份、失败恢复旧配置。
func (a *App) doImportSubscriptionBytes(rawURL string, body []byte) (count int, warn string, err error) {
	a.refreshMu.Lock()
	defer a.refreshMu.Unlock()
	wasRunning := a.running
	if wasRunning {
		a.powerOff()
	}
	if err := a.backupCoreConfig(); err != nil {
		if wasRunning {
			_, _ = a.powerOnWithFallback()
		}
		return 0, "", fmt.Errorf("备份当前配置失败: %v", err)
	}
	if err := a.applySubscriptionBytes(rawURL, body); err != nil {
		a.lastErr = err.Error()
		a.restoreConfigAfterFailedApply()
		if wasRunning {
			_, _ = a.powerOnWithFallback()
		}
		return 0, "", err
	}
	a.lastErr = ""
	warn, err = a.powerOnWithFallback()
	if err != nil {
		a.restoreConfigAfterFailedApply()
		if _, err2 := a.powerOnWithFallback(); err2 != nil {
			return 0, "", fmt.Errorf("新订阅应用后启动失败，已恢复旧配置（恢复后启动也失败: %v；原错误: %v）", err2, err)
		}
		return 0, "", fmt.Errorf("新订阅应用后启动失败，已恢复旧配置: %v", err)
	}
	a.discardCoreConfigBackup()
	return len(a.proxies), warn, nil
}

// ================= 6. 扫码导入订阅/节点（从图片文件识别二维码） =================

func apiQRImport(w http.ResponseWriter, r *http.Request) {
	if err := r.ParseMultipartForm(10 << 20); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "图片太大了（最多 10MB）"})
		return
	}
	f, _, err := r.FormFile("image")
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "没有收到图片文件"})
		return
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, 10<<20))
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "读图片失败"})
		return
	}
	img, _, err := image.Decode(bytes.NewReader(data))
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "图片解不开（只支持 PNG/JPEG）"})
		return
	}
	text, err := decodeQR(img)
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "图片里没有认出二维码：" + err.Error()})
		return
	}
	text = strings.TrimSpace(text)
	// 二维码内容分三类（v2.3.2，照安卓 ScanImport）：订阅链接 / 单节点 / 不合法。
	// v2.3.1 之前这里只认订阅链接，单节点码一律被拒。
	outcome := classifyScanned(text)
	switch outcome.kind {
	case scanSubscription:
		count, warn, err := app.doImportSubscription(outcome.url)
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		resp := map[string]interface{}{"ok": true, "count": count, "url": outcome.url}
		if warn != "" {
			resp["warning"] = warn
		}
		writeJSON(w, resp)
	case scanNodes:
		count, selected, warn, err := app.importScannedNodes(outcome.proxies, outcome.skipped)
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		resp := map[string]interface{}{"ok": true, "count": count, "sub": scannedSubName, "selected": selected}
		if warn != "" {
			resp["warning"] = warn
		}
		writeJSON(w, resp)
	default:
		writeJSON(w, map[string]interface{}{"ok": false, "error": outcome.reason})
	}
}

// decodeQR 从图片里解一个二维码（先 Hybrid 二值化，不行再试 GlobalHistogram）
func decodeQR(img image.Image) (string, error) {
	bitmap, err := gozxing.NewBinaryBitmapFromImage(img)
	if err != nil {
		return "", err
	}
	reader := qrcode.NewQRCodeReader()
	result, err := reader.Decode(bitmap, nil)
	if err == nil {
		return result.GetText(), nil
	}
	// 换一种二值化再试一次
	src := gozxing.NewLuminanceSourceFromImage(img)
	bitmap2, err2 := gozxing.NewBinaryBitmap(gozxing.NewGlobalHistgramBinarizer(src))
	if err2 != nil {
		return "", err
	}
	result, err2 = reader.Decode(bitmap2, nil)
	if err2 != nil {
		return "", err
	}
	return result.GetText(), nil
}

// ================= 9. 核心自动更新 =================

const currentCoreVersion = "v1.19.36"

// mihomoReleasesAPI 官方最新 release 页（走 /releases/latest 的 302 跳转拿 tag，
// 不走 GitHub API——未登录 API 限流 60 次/小时）。
const mihomoReleasesAPI = "https://github.com/MetaCubeX/mihomo/releases/latest"

func mihomoReleasesAPIURL() string {
	if v := os.Getenv("JCCLASH_MIHOMO_API"); v != "" {
		return v
	}
	return mihomoReleasesAPI
}

// corePagesBase / coreJianBase / coreVercelBase 核心下载镜像站地址
//（测试可用 JCCLASH_CORE_PAGES / JCCLASH_CORE_JIAN / JCCLASH_CORE_VERCEL 覆盖，
//与应用更新的 JCCLASH_APP_PAGES / JCCLASH_APP_VERCEL 同款用法）。
func corePagesBase() string {
	if v := os.Getenv("JCCLASH_CORE_PAGES"); v != "" {
		return strings.TrimSuffix(v, "/")
	}
	return "https://chendiedie95.github.io/jcgo-downloads"
}

func coreJianBase() string {
	if v := os.Getenv("JCCLASH_CORE_JIAN"); v != "" {
		return strings.TrimSuffix(v, "/")
	}
	return "https://jian.loc.cc/software"
}

func coreVercelBase() string {
	if v := os.Getenv("JCCLASH_CORE_VERCEL"); v != "" {
		return strings.TrimSuffix(v, "/")
	}
	return "https://jcgo-downloads.vercel.app"
}

// coreGitHubBase 官方 GitHub 仓库地址（测试可用 JCCLASH_CORE_GITHUB 指向模拟服务器）。
func coreGitHubBase() string {
	if v := os.Getenv("JCCLASH_CORE_GITHUB"); v != "" {
		return strings.TrimSuffix(v, "/")
	}
	return "https://github.com/MetaCubeX/mihomo"
}

// coreDownloadSources 核心下载源顺序：GitHub Pages → jian.loc.cc →
// GitHub 官方 → Vercel。Pages/Vercel/jian.loc.cc 三源的包与 .sha256 取自同一处；
// GitHub 官方源的包走 /releases/download/{tag}/，ShaURL 为空——mihomo
// v1.19.36 的 release 里没有 checksums 文件（127 个资产全筛过，含 checksum/
// sha/sum 字样的只有 version.txt），官方源改走“下载两次比对哈希”验真
//（见 downloadCoreFromSources），不调 GitHub API 拿 digest。
// 复用 appUpdateSource（与应用更新器同一结构：安装包与哈希文件成对、配对校验）。
func coreDownloadSources(tag string) []appUpdateSource {
	assetName := coreAssetName(tag)
	mirror := func(base string) appUpdateSource {
		assetURL := base + "/" + assetName
		return appUpdateSource{AssetURL: assetURL, ShaURL: assetURL + ".sha256"}
	}
	pages := mirror(corePagesBase())
	pages.Name = "GitHub Pages"
	jian := mirror(coreJianBase())
	jian.Name = "jian.loc.cc"
	ghBase := coreGitHubBase() + "/releases/download/" + tag
	vercel := mirror(coreVercelBase())
	vercel.Name = "Vercel"
	return []appUpdateSource{
		pages,
		jian,
		// GitHub 官方源没有哈希文件（ShaURL 为空），走下载两次比对哈希
		{Name: "GitHub", AssetURL: ghBase + "/" + assetName, ShaURL: ""},
		vercel,
	}
}

type coreVersionFile struct {
	Version string `json:"version"`
	SHA256  string `json:"sha256"`
}

func (a *App) coreVersionPath() string { return filepath.Join(a.coreWorkDir(), "version.json") }

// pinnedCoreHash 读本地存档的新版核心哈希（核心更新时写入；没有就返回空）
func (a *App) pinnedCoreHash() string {
	b, err := os.ReadFile(a.coreVersionPath())
	if err != nil {
		return ""
	}
	var v coreVersionFile
	if json.Unmarshal(b, &v) != nil {
		return ""
	}
	return v.SHA256
}

// fetchLatestCoreTag 从官方 release 页取最新版 tag：GET /releases/latest，
// 不跟随跳转，直接读 302 的 Location（复用应用更新器的 parseLatestTagFromLocation）。
func (a *App) fetchLatestCoreTag() (string, error) {
	client := a.directClient("核心更新检查", nil, 20*time.Second)
	client.CheckRedirect = func(req *http.Request, via []*http.Request) error {
		return http.ErrUseLastResponse
	}
	resp, err := client.Get(mihomoReleasesAPIURL())
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 301 && resp.StatusCode != 302 && resp.StatusCode != 303 && resp.StatusCode != 307 && resp.StatusCode != 308 {
		return "", fmt.Errorf("官方发布页返回 %d（应为跳转）", resp.StatusCode)
	}
	return parseLatestTagFromLocation(resp.Header.Get("Location"))
}

// coreAssetName 当前平台的官方发布包名（与 v1.19.36 的命名一致）
func coreAssetName(tag string) string {
	if runtime.GOOS == "windows" {
		return "mihomo-windows-amd64-" + tag + ".zip"
	}
	return "mihomo-linux-amd64-" + tag + ".gz"
}

// compareVersions 比版本号（v1.19.36 这种），返回 -1/0/1
func compareVersions(a, b string) int {
	pa := strings.TrimPrefix(a, "v")
	pb := strings.TrimPrefix(b, "v")
	as := strings.Split(pa, ".")
	bs := strings.Split(pb, ".")
	for i := 0; i < len(as) && i < len(bs); i++ {
		ai, _ := strconv.Atoi(strings.TrimSpace(as[i]))
		bi, _ := strconv.Atoi(strings.TrimSpace(bs[i]))
		if ai < bi {
			return -1
		}
		if ai > bi {
			return 1
		}
	}
	if len(as) < len(bs) {
		return -1
	}
	if len(as) > len(bs) {
		return 1
	}
	return 0
}

// parseCoreChecksum 从哈希文件里找指定发布包的哈希：先按 "<哈希> <文件名>" 的行
// 精确匹配文件名（镜像 .sha256 单行适用；多行哈希文件也适用）；文件里
// 只有一行有效哈希时也接受（单行 .sha256 文件名对不上的兜底，与应用更新器同款）。
func parseCoreChecksum(data []byte, assetName string) (string, error) {
	var fallback string
	validLines := 0
	for _, line := range strings.Split(string(data), "\n") {
		fields := strings.Fields(strings.TrimSpace(line))
		if len(fields) < 2 {
			continue
		}
		h := strings.ToLower(fields[0])
		if !isHex64(h) {
			continue
		}
		validLines++
		if fallback == "" {
			fallback = h
		}
		name := strings.TrimPrefix(fields[1], "*")
		if name == assetName || strings.HasSuffix(name, "/"+assetName) {
			return h, nil
		}
	}
	if validLines == 1 && fallback != "" {
		return fallback, nil
	}
	return "", fmt.Errorf("哈希文件里没有 %s 这一项", assetName)
}

// verifyCoreAssetHash 对照某源的哈希文件验发布包的哈希
func verifyCoreAssetHash(assetBytes, shaData []byte, assetName string) error {
	want, err := parseCoreChecksum(shaData, assetName)
	if err != nil {
		return err
	}
	h := sha256.Sum256(assetBytes)
	if hex.EncodeToString(h[:]) != want {
		return fmt.Errorf("哈希对不上该源的哈希文件，文件可能被篡改，已取消从该源更新")
	}
	return nil
}

// downloadCoreFromSources 按顺序试核心下载源（抽出来方便单测，不用真的去查最新版）。
// 镜像源（ShaURL 非空）：先下哈希文件、再下发布包，对照哈希；任一步失败记原因
// （源名 + 原因）换下一源。GitHub 官方源（ShaURL 为空）：release 里没有 checksums
// 文件，改下载两次比对哈希，对不上也记原因换下一源。全部失败才报错，
// 错误里列出每个源的原因。拿到通过校验的包才返回。
func (a *App) downloadCoreFromSources(tag string, sources []appUpdateSource) ([]byte, error) {
	assetName := coreAssetName(tag)
	var reasons []string
	for _, src := range sources {
		logger.Printf("核心更新：正在从 %s 下载 %s …", src.Name, assetName)
		if src.ShaURL == "" {
			// GitHub 官方源：没有哈希文件可对照，下载两次比对哈希验真
			assetBytes, err := a.downloadFile(src.AssetURL, "核心更新下载", 10*time.Minute)
			if err != nil {
				reasons = append(reasons, fmt.Sprintf("%s：下载失败（%v）", src.Name, err))
				logger.Printf("核心更新：%s 下载失败，换下一个源", src.Name)
				continue
			}
			again, err := a.downloadFile(src.AssetURL, "核心更新下载", 10*time.Minute)
			if err != nil {
				reasons = append(reasons, fmt.Sprintf("%s：二次下载校验失败（%v）", src.Name, err))
				logger.Printf("核心更新：%s 二次下载失败，换下一个源", src.Name)
				continue
			}
			h1 := sha256.Sum256(assetBytes)
			h2 := sha256.Sum256(again)
			if h1 != h2 {
				reasons = append(reasons, fmt.Sprintf("%s：两次下载的哈希对不上，文件可能损坏", src.Name))
				logger.Printf("核心更新：%s 两次下载的哈希对不上，换下一个源", src.Name)
				continue
			}
			logger.Printf("核心更新：已从 %s 下载两次比对一致", src.Name)
			return assetBytes, nil
		}
		shaData, err := a.downloadFile(src.ShaURL, "核心更新下载", 30*time.Second)
		if err != nil {
			reasons = append(reasons, fmt.Sprintf("%s：哈希文件下载失败（%v）", src.Name, err))
			logger.Printf("核心更新：%s 的哈希文件下载失败，换下一个源", src.Name)
			continue
		}
		// 先解析哈希文件：解析失败就不下包，直接换下一个源
		if _, err := parseCoreChecksum(shaData, assetName); err != nil {
			reasons = append(reasons, fmt.Sprintf("%s：哈希文件解析失败（%v）", src.Name, err))
			logger.Printf("核心更新：%s 的哈希文件解析失败，换下一个源", src.Name)
			continue
		}
		assetBytes, err := a.downloadFile(src.AssetURL, "核心更新下载", 10*time.Minute)
		if err != nil {
			reasons = append(reasons, fmt.Sprintf("%s：下载失败（%v）", src.Name, err))
			logger.Printf("核心更新：%s 下载失败，换下一个源", src.Name)
			continue
		}
		if err := verifyCoreAssetHash(assetBytes, shaData, assetName); err != nil {
			reasons = append(reasons, fmt.Sprintf("%s：%v", src.Name, err))
			logger.Printf("核心更新：%s：%v，换下一个源", src.Name, err)
			continue
		}
		logger.Printf("核心更新：已从 %s 下载并验过哈希", src.Name)
		return assetBytes, nil
	}
	return nil, fmt.Errorf("下载失败（已试过全部下载源）：%s", strings.Join(reasons, "；"))
}

func apiCoreUpdate(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		latest, err := app.fetchLatestCoreTag()
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "检查失败：" + err.Error()})
			return
		}
		app.mu.Lock()
		current := app.state.CoreVersion
		if current == "" {
			current = currentCoreVersion
		}
		app.state.CoreUpdateLatest = latest
		app.state.CoreUpdateCheckedAt = time.Now().Unix()
		app.mu.Unlock()
		app.saveState()
		writeJSON(w, map[string]interface{}{
			"ok": true, "current": current, "latest": latest,
			"update_available": compareVersions(latest, current) > 0,
			"checked_at":       formatTime(app.state.CoreUpdateCheckedAt),
		})
		return
	}
	var req struct {
		Action string `json:"action"` // download
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Action != "download" {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	version, err := app.doCoreUpdate()
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true, "version": version})
}

// doCoreUpdate 下载新版核心、验哈希、替换、重启；失败自动回滚旧版。
// 下载走多源回落（GitHub Pages → jian.loc.cc → GitHub 官方 → Vercel），
// 镜像源先下哈希文件、再下发布包并对照哈希，GitHub 官方源下载两次比对哈希；
// 后续解包、备份替换、重启验证、失败回滚、写 version.json 的流程不动。
func (a *App) doCoreUpdate() (string, error) {
	latest, err := a.fetchLatestCoreTag()
	if err != nil {
		return "", fmt.Errorf("检查新版失败：%v", err)
	}
	a.mu.Lock()
	current := a.state.CoreVersion
	if current == "" {
		current = currentCoreVersion
	}
	a.mu.Unlock()
	if compareVersions(latest, current) <= 0 {
		return "", fmt.Errorf("已经是最新版（%s）", current)
	}
	assetName := coreAssetName(latest)
	// 1. 多源回落下载发布包（镜像源先下哈希文件、再下包并对照哈希；GitHub 官方源下载两次比对哈希）
	assetBytes, err := a.downloadCoreFromSources(latest, coreDownloadSources(latest))
	if err != nil {
		return "", err
	}
	// 2. 解出新核心二进制并算哈希
	newBinary, err := extractCoreBinary(assetBytes, assetName)
	if err != nil {
		return "", fmt.Errorf("解包失败：%v", err)
	}
	newHash := sha256.Sum256(newBinary)
	newHashHex := hex.EncodeToString(newHash[:])
	// 3. 先停核心（Windows 下运行中的 exe 换不掉），再备份、替换
	wasRunning := false
	a.mu.Lock()
	wasRunning = a.running
	a.mu.Unlock()
	if wasRunning {
		a.powerOff()
	}
	corePath := a.corePath()
	backupPath := corePath + ".bak"
	versionPath := a.coreVersionPath()
	versionBackupPath := versionPath + ".bak"
	oldBinary, _ := os.ReadFile(corePath)
	_ = os.WriteFile(backupPath, oldBinary, 0755)
	oldVersion, _ := os.ReadFile(versionPath)
	if oldVersion != nil {
		_ = os.WriteFile(versionBackupPath, oldVersion, 0600)
	}
	rollback := func() {
		_ = os.WriteFile(corePath, oldBinary, 0755)
		if oldVersion != nil {
			_ = os.WriteFile(versionPath, oldVersion, 0600)
		} else {
			_ = os.Remove(versionPath)
		}
	}
	if err := os.WriteFile(corePath, newBinary, 0755); err != nil {
		rollback()
		if wasRunning {
			_, _ = a.powerOnWithFallback()
		}
		return "", fmt.Errorf("替换核心文件失败：%v", err)
	}
	vf, _ := json.Marshal(coreVersionFile{Version: latest, SHA256: newHashHex})
	if err := os.WriteFile(versionPath, vf, 0600); err != nil {
		rollback()
		if wasRunning {
			_, _ = a.powerOnWithFallback()
		}
		return "", fmt.Errorf("写版本存档失败：%v", err)
	}
	// 4. 重启验证；新核心起不来就回滚旧版
	if wasRunning {
		if _, err := a.powerOnWithFallback(); err != nil {
			logger.Printf("核心更新：新版 %s 启动失败，正在回滚旧版: %v", latest, err)
			rollback()
			if _, err2 := a.powerOnWithFallback(); err2 != nil {
				return "", fmt.Errorf("新版启动失败，且回滚后旧版也没起来：%v（请手动重启程序）", err2)
			}
			return "", fmt.Errorf("新版 %s 启动失败，已回滚到旧版 %s", latest, current)
		}
	}
	a.mu.Lock()
	a.state.CoreVersion = latest
	a.state.CoreUpdateLatest = latest
	a.state.CoreUpdateCheckedAt = time.Now().Unix()
	a.mu.Unlock()
	a.saveState()
	logger.Printf("核心更新完成：%s → %s", current, latest)
	return latest, nil
}

// downloadFile 程序自己下载一个文件（走联网白名单）
func (a *App) downloadFile(rawURL, purpose string, timeout time.Duration) ([]byte, error) {
	u, err := url.Parse(rawURL)
	if err != nil {
		return nil, err
	}
	client := a.directClient(purpose, []string{u.Hostname()}, timeout)
	resp, err := client.Get(rawURL)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return nil, fmt.Errorf("下载返回 %d", resp.StatusCode)
	}
	return io.ReadAll(io.LimitReader(resp.Body, 100<<20))
}

// downloadFileWithProgress 程序自己下载一个文件（走联网白名单），边下边报进度。
// onProgress 在每读到一块数据后回调（已下字节数、总字节数，总字节数未知时为 -1）。
func (a *App) downloadFileWithProgress(rawURL, purpose string, timeout time.Duration, onProgress func(downloaded, total int64)) ([]byte, error) {
	u, err := url.Parse(rawURL)
	if err != nil {
		return nil, err
	}
	client := a.directClient(purpose, []string{u.Hostname()}, timeout)
	resp, err := client.Get(rawURL)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return nil, fmt.Errorf("下载返回 %d", resp.StatusCode)
	}
	total := resp.ContentLength // 没有 Content-Length 时为 -1
	var buf bytes.Buffer
	tmp := make([]byte, 32*1024)
	var downloaded int64
	for {
		n, err := resp.Body.Read(tmp)
		if n > 0 {
			if buf.Len()+n > 100<<20 {
				return nil, fmt.Errorf("下载的文件超过 100MB，已取消")
			}
			buf.Write(tmp[:n])
			downloaded += int64(n)
			if onProgress != nil {
				onProgress(downloaded, total)
			}
		}
		if err != nil {
			if err == io.EOF {
				break
			}
			return nil, err
		}
	}
	return buf.Bytes(), nil
}

// extractCoreBinary 从官方发布包（.gz 或 .zip）里解出核心二进制
func extractCoreBinary(assetBytes []byte, assetName string) ([]byte, error) {
	if strings.HasSuffix(assetName, ".gz") {
		zr, err := gzip.NewReader(bytes.NewReader(assetBytes))
		if err != nil {
			return nil, err
		}
		defer zr.Close()
		return io.ReadAll(io.LimitReader(zr, 200<<20))
	}
	if strings.HasSuffix(assetName, ".zip") {
		zr, err := zip.NewReader(bytes.NewReader(assetBytes), int64(len(assetBytes)))
		if err != nil {
			return nil, err
		}
		for _, f := range zr.File {
			if strings.HasSuffix(strings.ToLower(f.Name), ".exe") {
				rc, err := f.Open()
				if err != nil {
					return nil, err
				}
				defer rc.Close()
				return io.ReadAll(io.LimitReader(rc, 200<<20))
			}
		}
		return nil, fmt.Errorf("zip 包里没有找到 exe")
	}
	return nil, fmt.Errorf("不支持的发布包格式：%s", assetName)
}

// sortedStrings 排序（托盘节点菜单用）
func sortedStrings(in []string) []string {
	out := append([]string{}, in...)
	sort.Strings(out)
	return out
}

// ================= 8. 开机自启 =================

func apiAutostart(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		enabled, err := autostartEnabled()
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true, "enabled": enabled, "supported": autostartSupported()})
		return
	}
	var req struct {
		On bool `json:"on"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	if err := setAutostart(req.On); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	app.mu.Lock()
	app.state.Autostart = req.On
	app.mu.Unlock()
	app.saveState()
	writeJSON(w, map[string]interface{}{"ok": true, "enabled": req.On})
}
