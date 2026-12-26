// v234.go：JCGo v2.3.4 新增功能（与安卓端对齐；Windows 做不了的按任务要求
// 用等价办法处理，见各处注释）。
//
// 功能：策略组（F1）、定时自动测速+自动切最快（F2）、节点延迟走势图（F3）、
// 规则订阅自动更新（F4）、配置云同步 WebDAV（F5）、按时间段自动换节点（F6）、
// 诊断包导出（F7）、每周节点体检报告（F8）、托盘快捷换节点+桌面快捷方式（F9）、
// 分应用流量排行（F10，域名排行近似版）、扫码分享单个节点（F11）、
// 自定义 DNS（F12）、延迟超标提醒（F13）、流量月报（F14）。
// 优化：内存上限（O1，main.go）、启动耗时统计（O2）、订阅重试退避（O7）、
// 测速缓存（O8，delay.go）、日志轮转（O9）、首次启动引导（O10）。
// 美化：换肤（B1）、图标变体（B2）、毛玻璃（B3，ui.html）、流量滚动动画（B4，
// ui.html）、空状态插画（B5，ui.html）、开关动画（B6）、深色跟日出日落（B7）、
// 字号调节（B8）、窗口自适应（B9，ui.html）、测速并发自适应（B10，main.go）、
// 大订阅解析加速（B11，main.go）、无障碍（B12，ui.html）。
// 液态玻璃（L1，ui.html，默认关=轻量）。
// 老问题：SIGTERM 杀掉残留核心（main.go 信号处理 + core.pid + 启动清理）。
package main

import (
	"archive/zip"
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"math"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/skip2/go-qrcode"
)

// ================= F1 策略组 =================

// ProxyGroup：用户自建的 mihomo 策略组。
type ProxyGroup struct {
	Name     string   `json:"name"`     // 组名（不能撞内置三组）
	Type     string   `json:"type"`     // select/url-test/fallback/load-balance
	Proxies  []string `json:"proxies"`  // 成员节点名
	URL      string   `json:"url"`      // url-test/fallback/load-balance 的检测地址
	Interval int      `json:"interval"` // 检测间隔（秒，0=300）
}

var builtinGroupNames = map[string]bool{
	groupName: true, autoGroupName: true, globalGroupName: true,
}

// validateProxyGroup：组名/类型/成员校验（纯函数，可测试）。
func validateProxyGroup(g ProxyGroup, knownNodes []string) error {
	name := strings.TrimSpace(g.Name)
	if name == "" {
		return fmt.Errorf("组名不能为空")
	}
	if builtinGroupNames[name] {
		return fmt.Errorf("组名 %q 与内置组重名", name)
	}
	switch g.Type {
	case "select", "url-test", "fallback", "load-balance":
	default:
		return fmt.Errorf("策略组类型只能是 select、url-test、fallback、load-balance")
	}
	if len(g.Proxies) == 0 {
		return fmt.Errorf("策略组至少要有一个节点")
	}
	known := map[string]bool{}
	for _, n := range knownNodes {
		known[n] = true
	}
	// 成员可以是节点，也可以是其他策略组名（mihomo 允许组嵌套）
	for _, p := range g.Proxies {
		if p == "" {
			return fmt.Errorf("策略组成员不能为空")
		}
		if !known[p] && !builtinGroupNames[p] {
			return fmt.Errorf("策略组成员 %q 不在节点列表里", p)
		}
	}
	if g.Type != "select" && g.URL != "" {
		if err := validDelayURL(g.URL); err != nil {
			return fmt.Errorf("检测地址不对：%v", err)
		}
	}
	if g.Interval < 0 || g.Interval > 86400 {
		return fmt.Errorf("检测间隔请填 0–86400 秒")
	}
	return nil
}

func apiProxyGroups(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		groups := app.state.ProxyGroups
		if groups == nil {
			groups = []ProxyGroup{}
		}
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": true, "groups": groups})
		return
	}
	var req struct {
		Action string     `json:"action"` // add/delete/select
		Group  ProxyGroup `json:"group"`
		Name   string     `json:"name"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	switch req.Action {
	case "add":
		app.mu.Lock()
		names := append([]string{}, app.proxies...)
		app.mu.Unlock()
		if err := validateProxyGroup(req.Group, names); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		app.mu.Lock()
		found := false
		for i := range app.state.ProxyGroups {
			if app.state.ProxyGroups[i].Name == req.Group.Name {
				app.state.ProxyGroups[i] = req.Group
				found = true
			}
		}
		if !found {
			app.state.ProxyGroups = append(app.state.ProxyGroups, req.Group)
		}
		app.mu.Unlock()
		app.saveState()
		if err := app.rewriteAndRestart(); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "策略组已保存，但重写配置失败: " + err.Error()})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true})
	case "delete":
		app.mu.Lock()
		out := app.state.ProxyGroups[:0]
		for _, g := range app.state.ProxyGroups {
			if g.Name != req.Name {
				out = append(out, g)
			}
		}
		app.state.ProxyGroups = out
		app.mu.Unlock()
		app.saveState()
		if err := app.rewriteAndRestart(); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "策略组已删除，但重写配置失败: " + err.Error()})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true})
	case "select":
		// 选策略组就是把控制器里的“节点选择”切到这个组
		if err := app.selectNode(req.Name); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true})
	default:
		writeJSON(w, map[string]interface{}{"ok": false, "error": "未知操作"})
	}
}

// ================= F3 节点延迟走势图 =================

// latencyTrendPoint：某节点某一天的延迟走势点（从 stability.go 的
// stabilityDay 里算：Sum/N 就是当天平均延迟；OK/Fail 是当天通/不通次数）。
type latencyTrendPoint struct {
	Date  string `json:"date"`
	AvgMs int    `json:"avg_ms"` // -1 表示当天没测通过
	OK    int    `json:"ok"`
	Fail  int    `json:"fail"`
}

// latencyTrend：一个节点近 days 天的走势（纯函数，可测试）。
func latencyTrend(days map[string]stabilityDay, now time.Time, windowDays int) []latencyTrendPoint {
	if windowDays <= 0 || windowDays > 30 {
		windowDays = 7
	}
	out := make([]latencyTrendPoint, 0, windowDays)
	for i := windowDays - 1; i >= 0; i-- {
		d := now.AddDate(0, 0, -i).Format("2006-01-02")
		s, ok := days[d]
		if !ok {
			out = append(out, latencyTrendPoint{Date: d, AvgMs: -1})
			continue
		}
		avg := -1
		if s.N > 0 {
			avg = int(s.Sum / int64(s.N))
		}
		out = append(out, latencyTrendPoint{Date: d, AvgMs: avg, OK: s.OK, Fail: s.Fail})
	}
	return out
}

// snapshotStability：stability 数据的深拷贝（周报/月报/走势生成时用，
// 拷贝完再算，避免边读边被 recordStability 写、map 竞态）。
func (a *App) snapshotStability() map[string]map[string]stabilityDay {
	a.stabilityMu.Lock()
	defer a.stabilityMu.Unlock()
	out := make(map[string]map[string]stabilityDay, len(a.stability))
	for node, days := range a.stability {
		cp := make(map[string]stabilityDay, len(days))
		for d, s := range days {
			cp[d] = s
		}
		out[node] = cp
	}
	return out
}

func apiLatencyTrend(w http.ResponseWriter, r *http.Request) {
	node := r.URL.Query().Get("node")
	days := 7
	if v := r.URL.Query().Get("days"); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n >= 1 && n <= 30 {
			days = n
		}
	}
	if node == "" {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "请指定节点"})
		return
	}
	data := app.snapshotStability()[node]
	writeJSON(w, map[string]interface{}{
		"ok": true, "node": node, "days": days,
		"points": latencyTrend(data, time.Now(), days),
	})
}

// ================= F4 规则订阅自动更新（geosite/geoip） =================

// geodataReleaseURL：MetaCubeX/meta-rules-dat 的 latest 文件地址（与内嵌
// 数据库同一来源）。下载走联网白名单（github.com → 跳转到
// objects.githubusercontent.com，两个都在白名单里）。
const geodataReleaseBase = "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/"

// updateGeoData：老入口，现直接走 v2.3.5 的 updateGeoDataV2（数据源 + lite）。
func (a *App) updateGeoData() error {
	return a.updateGeoDataV2()
}

func apiGeodata(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		on := app.state.GeoAutoUpdate
		updated := app.state.GeoUpdatedAt
		app.mu.Unlock()
		info := app.geodataEmbeddedInfo()
		writeJSON(w, map[string]interface{}{
			"ok": true, "auto_update": on, "updated_at": formatTime(updated),
			"embedded": info["embedded"], "variant": info["variant"],
			"geosite_bytes": info["geosite_bytes"],
			"geoip_bytes": info["geoip_bytes"], "source": info["source"],
			"full_downloaded_at": info["full_downloaded_at"],
			"lite_note": info["lite_note"],
		})
		return
	}
	if err := app.updateGeoData(); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	// 规则模式下重启核心让新数据库生效（其他模式下数据库本来就没加载）
	if app.running && app.state.Mode == modeRule {
		if err := app.rewriteAndRestart(); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "规则订阅已更新，但重启核心失败: " + err.Error()})
			return
		}
	}
	writeJSON(w, map[string]interface{}{"ok": true})
}

// geoUpdateLoop：开了自动更新就每周查一次（启动后先等 10 分钟再查，
// 别一启动就联网；测试可用 JCCLASH_GEO_UPDATE_SECONDS 覆盖间隔）。
func (a *App) geoUpdateLoop() {
	interval := 7 * 24 * time.Hour
	if v := os.Getenv("JCCLASH_GEO_UPDATE_SECONDS"); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n >= 60 {
			interval = time.Duration(n) * time.Second
		}
	}
	time.Sleep(10 * time.Minute)
	t := time.NewTicker(time.Hour)
	defer t.Stop()
	for range t.C {
		app.mu.Lock()
		on := app.state.GeoAutoUpdate
		last := app.lastGeoUpdate
		app.mu.Unlock()
		if !on {
			continue
		}
		if !last.IsZero() && time.Since(last) < interval {
			continue
		}
		if err := app.updateGeoDataV2(); err != nil {
			logger.Printf("规则订阅自动更新失败: %v", err)
			continue
		}
		app.mu.Lock()
		app.lastGeoUpdate = time.Now()
		app.mu.Unlock()
		logger.Println("规则订阅自动更新成功")
		if app.running && app.state.Mode == modeRule {
			_ = app.rewriteAndRestart()
		}
	}
}

// ================= F5 配置云同步（WebDAV） =================
//
// 备份 key 是 per-machine 随机生成的 backup.key，换机器恢复不了——
// 所以云同步不用 backup.key：整包配置用用户在 App 里设的同步密码派生
// 密钥（PBKDF2-SHA256，盐存在云端文件里），换机器输入同一密码就能恢复。
// 同步密码本身存在本机时用 backup.key 加密（只存本机）；换机器后要重新输。
// 同步内容与一键备份同一套 payload（设置+订阅+收藏+自定义规则+应用分流）。
// WebDAV 地址只认 https（本地测试地址除外），账号密码走 Basic 认证。

const cloudSyncFileName = "jcgo-cloud-sync.json"
const cloudSyncSaltLen = 16

// pbkdf2SHA256：标准 PBKDF2-HMAC-SHA256（不用引 x/crypto，自己写 20 行）。
func pbkdf2SHA256(password, salt []byte, iter, keyLen int) []byte {
	prf := hmac.New(sha256.New, password)
	hashLen := prf.Size()
	numBlocks := (keyLen + hashLen - 1) / hashLen
	var dk []byte
	for block := 1; block <= numBlocks; block++ {
		prf.Reset()
		prf.Write(salt)
		var n [4]byte
		binary.BigEndian.PutUint32(n[:], uint32(block))
		prf.Write(n[:])
		u := prf.Sum(nil)
		t := make([]byte, len(u))
		copy(t, u)
		for i := 1; i < iter; i++ {
			prf.Reset()
			prf.Write(u)
			u = prf.Sum(nil)
			for j := range t {
				t[j] ^= u[j]
			}
		}
		dk = append(dk, t...)
	}
	return dk[:keyLen]
}

// cloudSyncFile：云端同步文件（JSON）。
type cloudSyncFile struct {
	Format     string `json:"format"` // "jcgo-cloud-sync"
	Version    int    `json:"version"` // 1
	ExportedAt int64  `json:"exported_at"`
	Salt       string `json:"salt"`  // base64，PBKDF2 盐
	Nonce      string `json:"nonce"` // base64，GCM nonce
	Data       string `json:"data"`  // base64，AES-256-GCM 密文
}

// encryptCloudPayload：用密码派生密钥加密备份 payload。
func encryptCloudPayload(payload backupPayload, password string) ([]byte, error) {
	plain, err := json.Marshal(payload)
	if err != nil {
		return nil, err
	}
	salt := make([]byte, cloudSyncSaltLen)
	if _, err := rand.Read(salt); err != nil {
		return nil, err
	}
	key := pbkdf2SHA256([]byte(password), salt, 100000, 32)
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	nonce := make([]byte, gcm.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return nil, err
	}
	sealed := gcm.Seal(nil, nonce, plain, nil)
	f := cloudSyncFile{
		Format: "jcgo-cloud-sync", Version: 1, ExportedAt: time.Now().Unix(),
		Salt:  base64.StdEncoding.EncodeToString(salt),
		Nonce: base64.StdEncoding.EncodeToString(nonce),
		Data:  base64.StdEncoding.EncodeToString(sealed),
	}
	return json.MarshalIndent(f, "", "  ")
}

// decryptCloudPayload：用密码解开云端同步文件。
func decryptCloudPayload(data []byte, password string) (backupPayload, error) {
	var payload backupPayload
	var f cloudSyncFile
	if err := json.Unmarshal(data, &f); err != nil {
		return payload, fmt.Errorf("云端同步文件不是有效的 JCGo 同步文件")
	}
	if f.Format != "jcgo-cloud-sync" || f.Version != 1 {
		return payload, fmt.Errorf("云端同步文件格式不对")
	}
	salt, err := base64.StdEncoding.DecodeString(f.Salt)
	if err != nil {
		return payload, fmt.Errorf("云端同步文件损坏：盐解码失败")
	}
	sealed, err := base64.StdEncoding.DecodeString(f.Data)
	if err != nil {
		return payload, fmt.Errorf("云端同步文件损坏：数据解码失败")
	}
	nonce, err := base64.StdEncoding.DecodeString(f.Nonce)
	if err != nil {
		return payload, fmt.Errorf("云端同步文件损坏：解密参数不对")
	}
	key := pbkdf2SHA256([]byte(password), salt, 100000, 32)
	block, err := aes.NewCipher(key)
	if err != nil {
		return payload, err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return payload, err
	}
	plain, err := gcm.Open(nil, nonce, sealed, nil)
	if err != nil {
		return payload, fmt.Errorf("解密失败：同步密码不对，或文件已损坏")
	}
	if err := json.Unmarshal(plain, &payload); err != nil {
		return payload, fmt.Errorf("云端同步文件损坏：内容解析失败")
	}
	return payload, nil
}

// webdavURL：拼 WebDAV 文件地址（地址后面拼文件名）。
func webdavFileURL(base string) string {
	return strings.TrimRight(base, "/") + "/" + cloudSyncFileName
}

func validWebDAVURL(rawURL string) error {
	u, err := url.Parse(rawURL)
	if err != nil {
		return err
	}
	if u.Scheme != "https" && !(u.Scheme == "http" && isLoopbackHost(u.Hostname())) {
		return fmt.Errorf("WebDAV 地址必须用 https（本地测试地址除外）")
	}
	if u.Hostname() == "" {
		return fmt.Errorf("WebDAV 地址缺少 host")
	}
	return nil
}

func isLoopbackHost(h string) bool {
	return h == "localhost" || h == "127.0.0.1" || h == "::1"
}

// webdavRequest：带 Basic 认证的 WebDAV 请求（PUT/GET）。
func (a *App) webdavRequest(method, rawURL, user, pass string, body []byte) ([]byte, int, error) {
	var rd io.Reader
	if body != nil {
		rd = bytes.NewReader(body)
	}
	req, err := http.NewRequest(method, rawURL, rd)
	if err != nil {
		return nil, 0, err
	}
	if user != "" || pass != "" {
		req.SetBasicAuth(user, pass)
	}
	if method == "PUT" {
		req.Header.Set("Content-Type", "application/json")
	}
	client := &http.Client{Timeout: 30 * time.Second}
	resp, err := client.Do(req)
	if err != nil {
		return nil, 0, err
	}
	defer resp.Body.Close()
	out, err := io.ReadAll(io.LimitReader(resp.Body, 10<<20))
	return out, resp.StatusCode, err
}

// webdavPassword：取保存的同步密码（本机 backup.key 解密）；没存过返回 ""。
func (a *App) webdavPassword() string {
	a.mu.Lock()
	enc := a.state.WebDAVPassEnc
	a.mu.Unlock()
	if enc == "" {
		return ""
	}
	key, err := a.backupKey()
	if err != nil {
		return ""
	}
	raw, err := base64.StdEncoding.DecodeString(enc)
	if err != nil || len(raw) < 12 {
		return ""
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return ""
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return ""
	}
	plain, err := gcm.Open(nil, raw[:12], raw[12:], nil)
	if err != nil {
		return ""
	}
	return string(plain)
}

// saveWebDAVPassword：同步密码用本机 backup.key 加密后存 state（只存本机）。
func (a *App) saveWebDAVPassword(pass string) error {
	key, err := a.backupKey()
	if err != nil {
		return err
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return err
	}
	nonce := make([]byte, gcm.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return err
	}
	sealed := gcm.Seal(nil, nonce, []byte(pass), nil)
	out := append(append([]byte{}, nonce...), sealed...)
	a.mu.Lock()
	a.state.WebDAVPassEnc = base64.StdEncoding.EncodeToString(out)
	a.mu.Unlock()
	a.saveState()
	return nil
}

func apiCloudSync(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Action   string `json:"action"` // push/pull
		URL      string `json:"url"`
		User     string `json:"user"`
		Password string `json:"password"`
		Save     bool   `json:"save"` // 是否把地址/账号/密码存下来
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	if req.URL == "" {
		app.mu.Lock()
		req.URL = app.state.WebDAVURL
		req.User = app.state.WebDAVUser
		app.mu.Unlock()
		req.Password = app.webdavPassword()
	}
	if req.URL == "" {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "请先填 WebDAV 地址"})
		return
	}
	if err := validWebDAVURL(req.URL); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	if req.Password == "" {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "请填同步密码（换机器恢复就靠这个密码，丢了云端备份解不开）"})
		return
	}
	if req.Save {
		app.mu.Lock()
		app.state.WebDAVURL = req.URL
		app.state.WebDAVUser = req.User
		app.mu.Unlock()
		app.saveState()
		if err := app.saveWebDAVPassword(req.Password); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "保存同步密码失败: " + err.Error()})
			return
		}
	}
	fileURL := webdavFileURL(req.URL)
	switch req.Action {
	case "push":
		a := app
		a.mu.Lock()
		payload := backupPayload{
			Settings:      a.state,
			Subscriptions: a.state.Subscriptions,
			Favorites:     a.state.Favorites,
			CustomRules:   a.state.CustomRules,
			AppRoutes:     a.state.AppRoutes,
		}
		a.mu.Unlock()
		data, err := encryptCloudPayload(payload, req.Password)
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "加密失败: " + err.Error()})
			return
		}
		_, code, err := app.webdavRequest("PUT", fileURL, req.User, req.Password, data)
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "上传失败: " + err.Error()})
			return
		}
		if code >= 300 {
			writeJSON(w, map[string]interface{}{"ok": false, "error": fmt.Sprintf("WebDAV 服务器返回 %d，上传失败", code)})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true})
	case "pull":
		data, code, err := app.webdavRequest("GET", fileURL, req.User, req.Password, nil)
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "下载失败: " + err.Error()})
			return
		}
		if code == 404 {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "云端还没有同步文件，先在别的机器上点“上传到云端”"})
			return
		}
		if code >= 300 {
			writeJSON(w, map[string]interface{}{"ok": false, "error": fmt.Sprintf("WebDAV 服务器返回 %d，下载失败", code)})
			return
		}
		payload, err := decryptCloudPayload(data, req.Password)
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		// 恢复：同一套备份恢复逻辑（只换密钥来源）；注意：云端文件里的
		// WebDAVPassEnc 是另一台机器的 backup.key 加密的，本机解不开——
		// 恢复后把本机刚输的密码重新加密存下，别把别人的密文留下来。
		app.mu.Lock()
		app.state = payload.Settings
		app.state.Subscriptions = payload.Subscriptions
		app.state.Favorites = payload.Favorites
		app.state.CustomRules = payload.CustomRules
		app.state.AppRoutes = payload.AppRoutes
		app.state.WebDAVURL = req.URL
		app.state.WebDAVUser = req.User
		app.mu.Unlock()
		app.saveState()
		_ = app.saveWebDAVPassword(req.Password)
		if app.state.Aggregated {
			_, _, err := app.applyAggregated()
			if err != nil {
				writeJSON(w, map[string]interface{}{"ok": false, "error": "云端配置已恢复，但订阅重新拉取失败：" + err.Error()})
				return
			}
		} else if app.state.SubscriptionURL != "" {
			wasRunning := app.running
			if wasRunning {
				app.powerOff()
			}
			if err := app.applySubscription(app.state.SubscriptionURL); err != nil {
				writeJSON(w, map[string]interface{}{"ok": false, "error": "云端配置已恢复，但订阅重新拉取失败：" + err.Error()})
				return
			}
			if wasRunning {
				if _, err := app.powerOnWithFallback(); err != nil {
					writeJSON(w, map[string]interface{}{"ok": false, "error": "云端配置已恢复，但代理启动失败：" + err.Error()})
					return
				}
			}
		}
		writeJSON(w, map[string]interface{}{"ok": true})
	default:
		writeJSON(w, map[string]interface{}{"ok": false, "error": "未知操作"})
	}
}

// ================= F6 按时间段自动换节点 =================

// TimeNodeRule：每天某时间段用指定节点（支持跨夜，如 22:00–07:00）。
type TimeNodeRule struct {
	Start string `json:"start"` // "HH:MM"
	End   string `json:"end"`   // "HH:MM"
	Node  string `json:"node"`
}

// validTimeNodeRule：时间段与节点校验（纯函数，可测试）。
func validTimeNodeRule(r TimeNodeRule, knownNodes []string) error {
	if _, ok := parseHHMM(r.Start); !ok {
		return fmt.Errorf("开始时间 %q 格式不对（应为 08:00 这种）", r.Start)
	}
	if _, ok := parseHHMM(r.End); !ok {
		return fmt.Errorf("结束时间 %q 格式不对（应为 23:00 这种）", r.End)
	}
	if r.Start == r.End {
		return fmt.Errorf("开始和结束时间不能一样")
	}
	if r.Node == "" {
		return fmt.Errorf("请选节点")
	}
	for _, n := range knownNodes {
		if n == r.Node {
			return nil
		}
	}
	return fmt.Errorf("节点 %q 不在列表里", r.Node)
}

// timeNodeMatch：现在落在哪个时间段规则里（返回节点名，没有返回 ""；
// 纯函数，可测试；跨夜规则按 schedDesired 同一套路算）。
func timeNodeMatch(rules []TimeNodeRule, now time.Time) string {
	for _, r := range rules {
		if schedDesired(r.Start, r.End, now) {
			return r.Node
		}
	}
	return ""
}

func apiTimeNodes(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		rules := app.state.TimeNodeRules
		if rules == nil {
			rules = []TimeNodeRule{}
		}
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": true, "rules": rules})
		return
	}
	var req struct {
		Rules []TimeNodeRule `json:"rules"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	app.mu.Lock()
	names := append([]string{}, app.proxies...)
	app.mu.Unlock()
	for _, r := range req.Rules {
		if err := validTimeNodeRule(r, names); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
	}
	app.mu.Lock()
	app.state.TimeNodeRules = req.Rules
	app.mu.Unlock()
	app.saveState()
	writeJSON(w, map[string]interface{}{"ok": true})
}

// timeNodeLoop：每 30 秒看一次时间段，到点自动换节点（只在代理开着时换；
// 同一时间段只换一次，换完记下来，免得每 30 秒重复切）。
func (a *App) timeNodeLoop() {
	t := time.NewTicker(30 * time.Second)
	defer t.Stop()
	for range t.C {
		a.mu.Lock()
		rules := append([]TimeNodeRule{}, a.state.TimeNodeRules...)
		running := a.running
		current := a.state.SelectedNode
		lastKey := a.lastTimeNodeKey
		a.mu.Unlock()
		if !running || len(rules) == 0 {
			continue
		}
		want := timeNodeMatch(rules, time.Now())
		if want == "" || want == current {
			continue
		}
		key := want + "@" + time.Now().Format("2006-01-02 15:04")
		if key == lastKey {
			continue
		}
		if err := a.selectNode(want); err != nil {
			logger.Printf("按时间换节点失败（想切到 %q）: %v", want, err)
			continue
		}
		a.mu.Lock()
		a.lastTimeNodeKey = key
		a.mu.Unlock()
		logger.Printf("按时间换节点：已切到 %q", want)
		notifyUser("JCGo", "按时间换节点：已切到“"+want+"”")
	}
}

// ================= F12 自定义 DNS =================

// validDNSServer：DNS 服务器校验（纯函数，可测试）。
// 普通：IP（如 223.5.5.5）；DoH：https://…/dns-query；DoT：tls://host。
func validDNSServer(s string) error {
	s = strings.TrimSpace(s)
	if s == "" {
		return fmt.Errorf("DNS 服务器不能为空")
	}
	if strings.HasPrefix(s, "https://") {
		u, err := url.Parse(s)
		if err != nil || u.Hostname() == "" {
			return fmt.Errorf("%q 不是有效的 DoH 地址", s)
		}
		return nil
	}
	if strings.HasPrefix(s, "tls://") {
		h := strings.TrimPrefix(s, "tls://")
		if strings.Split(h, ":")[0] == "" {
			return fmt.Errorf("%q 不是有效的 DoT 地址", s)
		}
		return nil
	}
	if ip := net.ParseIP(s); ip != nil {
		return nil
	}
	return fmt.Errorf("%q 不是有效的 DNS 服务器（填 IP，或 https://… 的 DoH、tls://… 的 DoT）", s)
}

// ================= F7 诊断包一键导出 =================

// apiDiagPack：把日志、配置、测速结果打一个 zip 包下载（只含本机诊断信息，
// 不含订阅链接里的账号密码以外的敏感内容——配置里有节点信息，包只发给
// 用户自己保存/分享，别发给陌生人）。
func apiDiagPack(w http.ResponseWriter, r *http.Request) {
	var buf bytes.Buffer
	zw := zip.NewWriter(&buf)
	add := func(name, path string, tail int64) {
		b, err := os.ReadFile(path)
		if err != nil {
			return
		}
		if tail > 0 && int64(len(b)) > tail {
			b = b[len(b)-int(tail):]
		}
		f, err := zw.Create(name)
		if err != nil {
			return
		}
		_, _ = f.Write(b)
	}
	add("app.log", filepath.Join(app.dataDir, "app.log"), 200<<10)
	add("core.log", filepath.Join(app.coreWorkDir(), "core.log"), 200<<10)
	add("config.yaml", filepath.Join(app.coreWorkDir(), "config.yaml"), 0)
	add("stability.json", filepath.Join(app.dataDir, "stability.json"), 0)
	add("node-traffic.json", filepath.Join(app.dataDir, "node-traffic.json"), 0)
	// 状态快照（不含 secret）
	app.mu.Lock()
	status := map[string]interface{}{
		"version":      appVersion,
		"running":      app.running,
		"mode":         app.state.Mode,
		"current_node": app.state.SelectedNode,
		"node_count":   len(app.proxies),
		"mix_port":     app.mixPort,
		"ctl_port":     app.ctlPort,
		"ui_port":      app.uiPort,
		"startup_ms":   app.startupMs,
		"mem_mb":       appMemMB(),
		"exported_at":  time.Now().Format(time.RFC3339),
	}
	app.mu.Unlock()
	if b, err := json.MarshalIndent(status, "", "  "); err == nil {
		f, _ := zw.Create("status.json")
		_, _ = f.Write(b)
	}
	if err := zw.Close(); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "打包失败: " + err.Error()})
		return
	}
	name := "jcgo-diag-" + time.Now().Format("20060102-1504") + ".zip"
	w.Header().Set("Content-Type", "application/zip")
	w.Header().Set("Content-Disposition", `attachment; filename="`+name+`"`)
	w.Header().Set("Content-Length", strconv.Itoa(buf.Len()))
	_, _ = w.Write(buf.Bytes())
}

// ================= F8 每周节点体检报告 / F14 流量月报 =================

// weeklyReportData：一周体检报告（数据留 30 天：只保留最近 4 份）。
type weeklyReportData struct {
	Week     string             `json:"week"` // "2026-12-21"（周一日期）
	Nodes    []nodeHealthRow    `json:"nodes"`
	Best     string             `json:"best"`     // 最稳节点
	Worst    string             `json:"worst"`    // 老掉线节点
	Summary  string             `json:"summary"`  // 一句话总结
	GeneratedAt int64           `json:"generated_at"`
}

type nodeHealthRow struct {
	Name         string  `json:"name"`
	Availability float64 `json:"availability"` // 近 7 天可用率 0~1
	AvgMs        int     `json:"avg_ms"`       // 近 7 天平均延迟，-1=没数据
	Score        int     `json:"score"`        // 0~100
	Advice       string  `json:"advice"`
}

// nodeHealthScore：节点评分（纯函数，可测试）：可用率占 80 分，延迟占 20 分
// （<150ms 满分，>800ms 0 分，中间线性）。
func nodeHealthScore(avail float64, avgMs int) int {
	s := int(avail * 80)
	if avgMs < 0 {
		return s
	}
	latScore := 20
	switch {
	case avgMs <= 150:
		latScore = 20
	case avgMs >= 800:
		latScore = 0
	default:
		latScore = 20 - (avgMs-150)*20/650
	}
	return s + latScore
}

// healthAdvice：按可用率与延迟给一句话建议（纯函数，可测试）。
func healthAdvice(avail float64, avgMs int) string {
	if avail < 0.5 {
		return "老掉线，建议换掉"
	}
	if avail < 0.9 {
		return "偶尔掉线，备用可以"
	}
	if avgMs > 500 {
		return "很稳但有点慢"
	}
	if avgMs >= 0 && avgMs < 150 {
		return "又稳又快，主力首选"
	}
	return "稳定可用"
}

// buildWeeklyReport：从 stability 数据生成一周体检（纯逻辑部分可测试）。
func buildWeeklyReport(stability map[string]map[string]stabilityDay, now time.Time) weeklyReportData {
	weekStart := now.AddDate(0, 0, -int((int(now.Weekday())+6)%7)).Format("2006-01-02")
	rep := weeklyReportData{Week: weekStart, GeneratedAt: now.Unix()}
	cutoff := now.AddDate(0, 0, -availabilityWindowDays+1).Format("2006-01-02")
	for node, days := range stability {
		ok, fail, sum, n := 0, 0, int64(0), 0
		for d, s := range days {
			if d < cutoff {
				continue
			}
			ok += s.OK
			fail += s.Fail
			sum += s.Sum
			n += s.N
		}
		if ok+fail == 0 {
			continue
		}
		avail := float64(ok) / float64(ok+fail)
		avg := -1
		if n > 0 {
			avg = int(sum / int64(n))
		}
		rep.Nodes = append(rep.Nodes, nodeHealthRow{
			Name: node, Availability: avail, AvgMs: avg,
			Score: nodeHealthScore(avail, avg), Advice: healthAdvice(avail, avg),
		})
	}
	sort.Slice(rep.Nodes, func(i, j int) bool { return rep.Nodes[i].Score > rep.Nodes[j].Score })
	if len(rep.Nodes) > 0 {
		rep.Best = rep.Nodes[0].Name
		rep.Worst = rep.Nodes[len(rep.Nodes)-1].Name
		if rep.Nodes[0].Score >= 90 {
			rep.Summary = "最稳的是“" + rep.Best + "”，本周节点整体状态不错。"
		} else {
			rep.Summary = "最稳的是“" + rep.Best + "”，最差的是“" + rep.Worst + "”，建议把老掉线的换掉。"
		}
	} else {
		rep.Summary = "这周还没测速数据，先点一次“测速”再来看体检报告。"
	}
	return rep
}

func (a *App) weeklyReportPath() string { return filepath.Join(a.dataDir, "weekly-report.json") }

func (a *App) saveWeeklyReport(rep weeklyReportData) {
	a.reportMu.Lock()
	defer a.reportMu.Unlock()
	a.weeklyReport = &rep
	b, err := json.MarshalIndent(rep, "", "  ")
	if err != nil {
		return
	}
	_ = os.WriteFile(a.weeklyReportPath(), b, 0600)
}

func (a *App) loadWeeklyReport() {
	b, err := os.ReadFile(a.weeklyReportPath())
	if err != nil {
		return
	}
	var rep weeklyReportData
	if json.Unmarshal(b, &rep) != nil {
		return
	}
	// 超过 30 天的旧报告不用（报告本身只留最近一份文件，生成时覆盖）
	if time.Since(time.Unix(rep.GeneratedAt, 0)) > 30*24*time.Hour {
		return
	}
	a.reportMu.Lock()
	a.weeklyReport = &rep
	a.reportMu.Unlock()
}

func apiWeeklyReport(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodPost {
		// 手动生成一份
		rep := buildWeeklyReport(app.snapshotStability(), time.Now())
		app.saveWeeklyReport(rep)
		writeJSON(w, map[string]interface{}{"ok": true, "report": rep})
		return
	}
	app.reportMu.Lock()
	rep := app.weeklyReport
	app.reportMu.Unlock()
	if rep == nil {
		writeJSON(w, map[string]interface{}{"ok": true, "report": nil})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true, "report": rep})
}

// monthlyReportData：月报（月底生成一份，文件按月分开存）。
type monthlyReportData struct {
	Month       string `json:"month"` // "2026-12"
	TrafficUp   int64  `json:"traffic_up"`
	TrafficDown int64  `json:"traffic_down"`
	TopNodes    []nodeTrafficRow `json:"top_nodes"` // 当月按节点流量前 5
	BestNode    string `json:"best_node"`           // 当月最稳节点
	Summary     string `json:"summary"`
	GeneratedAt int64  `json:"generated_at"`
}

type nodeTrafficRow struct {
	Name  string `json:"name"`
	Total int64  `json:"total"`
	Text  string `json:"text"`
}

// buildMonthlyReport：从流量日历 + 稳定性数据生成月报（纯逻辑部分可测试）。
func buildMonthlyReport(month string, days map[string]trafficDay, stability map[string]map[string]stabilityDay, nodeTotals map[string]int64, now time.Time) monthlyReportData {
	rep := monthlyReportData{Month: month, GeneratedAt: now.Unix()}
	for d, v := range days {
		if strings.HasPrefix(d, month) {
			rep.TrafficUp += v.Up
			rep.TrafficDown += v.Down
		}
	}
	type row struct {
		name  string
		total int64
	}
	rows := []row{}
	for n, t := range nodeTotals {
		rows = append(rows, row{n, t})
	}
	sort.Slice(rows, func(i, j int) bool { return rows[i].total > rows[j].total })
	for i, r := range rows {
		if i >= 5 {
			break
		}
		rep.TopNodes = append(rep.TopNodes, nodeTrafficRow{Name: r.name, Total: r.total, Text: formatBytes(r.total)})
	}
	// 当月最稳节点：用 30 天可用率里最高的
	best, bestRate := "", -1.0
	for node, d := range stability {
		if rate, ok := availability7d(d, now); ok && rate > bestRate {
			best, bestRate = node, rate
		}
	}
	rep.BestNode = best
	rep.Summary = fmt.Sprintf("%s 共用流量 ↑%s ↓%s；用得最多的是“%s”；最稳的是“%s”。",
		month, formatBytes(rep.TrafficUp), formatBytes(rep.TrafficDown),
		firstOrDash(topNodeName(rep.TopNodes)), firstOrDash(best))
	return rep
}

func firstOrDash(s string) string {
	if s == "" {
		return "—"
	}
	return s
}

func topNodeName(rows []nodeTrafficRow) string {
	if len(rows) == 0 {
		return ""
	}
	return rows[0].Name
}

func (a *App) monthlyReportPath(month string) string {
	return filepath.Join(a.dataDir, "monthly-report-"+month+".json")
}

func apiMonthlyReport(w http.ResponseWriter, r *http.Request) {
	month := r.URL.Query().Get("month")
	if month == "" {
		month = time.Now().Format("2006-01")
	}
	if r.Method == http.MethodPost {
		rep := app.buildMonthlyReportFor(month)
		writeJSON(w, map[string]interface{}{"ok": true, "report": rep})
		return
	}
	b, err := os.ReadFile(app.monthlyReportPath(month))
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": true, "report": nil})
		return
	}
	var rep monthlyReportData
	if json.Unmarshal(b, &rep) != nil {
		writeJSON(w, map[string]interface{}{"ok": true, "report": nil})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true, "report": rep})
}

// buildMonthlyReportFor：给指定月份生成并存盘（月报数据：流量日历是 90 天内的，
// 按节点流量只有当天——所以“当月按节点流量”用当天数据近似，报告里会写明）。
func (a *App) buildMonthlyReportFor(month string) monthlyReportData {
	app.trafficMu.Lock()
	days := map[string]trafficDay{}
	for d, v := range app.trafficDays {
		days[d] = v
	}
	app.trafficMu.Unlock()
	stab := app.snapshotStability()
	nodeTotals := map[string]int64{}
	for _, r := range app.nodeTrafficToday() {
		if t, ok := r["total"].(int64); ok {
			nodeTotals[r["name"].(string)] = t
		}
	}
	rep := buildMonthlyReport(month, days, stab, nodeTotals, time.Now())
	b, err := json.MarshalIndent(rep, "", "  ")
	if err == nil {
		_ = os.WriteFile(a.monthlyReportPath(month), b, 0600)
	}
	a.reportMu.Lock()
	a.monthlyReport = &rep
	a.reportMu.Unlock()
	return rep
}

// reportLoop：每周一体检、每月 1 号出上月月报（每天凌晨 1 点检查一次）。
func (a *App) reportLoop() {
	time.Sleep(30 * time.Second)
	t := time.NewTicker(time.Hour)
	defer t.Stop()
	for range t.C {
		now := time.Now()
		if now.Hour() != 1 {
			continue
		}
		// 每周一体检
		if now.Weekday() == time.Monday {
			app.mu.Lock()
			last := app.lastWeeklyGen
			app.mu.Unlock()
			if last.IsZero() || now.Sub(last) > 6*24*time.Hour {
				rep := buildWeeklyReport(app.snapshotStability(), now)
				app.saveWeeklyReport(rep)
				app.mu.Lock()
				app.lastWeeklyGen = now
				app.mu.Unlock()
				logger.Println("每周节点体检报告已生成")
			}
		}
		// 每月 1 号生成上月月报
		prev := now.AddDate(0, -1, 0).Format("2006-01")
		app.mu.Lock()
		done := app.lastMonthlyGen
		app.mu.Unlock()
		if done != prev {
			rep := app.buildMonthlyReportFor(prev)
			_ = rep
			app.mu.Lock()
			app.lastMonthlyGen = prev
			app.mu.Unlock()
			logger.Printf("流量月报已生成：%s", prev)
		}
	}
}

// ================= F9 桌面快捷方式 =================

// apiShortcut：创建桌面快捷方式（Windows：桌面上放 JCGo.lnk，双击启动；
// Linux：明确提示只支持 Windows）。
func apiShortcut(w http.ResponseWriter, r *http.Request) {
	if err := createDesktopShortcut(); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true})
}

// ================= F10 分应用流量排行（域名排行近似版） =================
//
// 说明：Windows 上按进程/应用分流量要走系统连接表 + 进程名，但经过代理的
// 流量在系统层面全是 mihomo 核心进程的连接，分不到应用头上；mihomo 的
// /connections 也没有进程名字段。所以这里做“按连接目标域名排行”的近似版：
// 哪个域名（网站/服务）走的流量最多，一眼能看出来。进程级排行做不到，
// 不编数据，界面上会写明是按域名排的。
type domainConnSnap struct {
	ID     string
	Domain string
	Up     int64
	Down   int64
}

type domainConnSeen struct {
	Domain string
	Up     int64
	Down   int64
}

// domainOfHost：连接 host → 域名（纯函数，可测试）：去端口，IP 原样返回，
// 域名取最后两段（如 www.example.com → example.com）。
func domainOfHost(host string) string {
	h := host
	if hh, _, err := net.SplitHostPort(h); err == nil {
		h = hh
	}
	h = strings.TrimSpace(strings.ToLower(h))
	if h == "" {
		return ""
	}
	if ip := net.ParseIP(h); ip != nil {
		return h
	}
	parts := strings.Split(h, ".")
	if len(parts) >= 2 {
		return strings.Join(parts[len(parts)-2:], ".")
	}
	return h
}

// accumulateDomainTraffic：按连接快照算域名增量（纯函数，复用
// accumulateNodeTraffic 同一套“按连接 id 记增量”的套路）。
func accumulateDomainTraffic(seen map[string]domainConnSeen, conns []domainConnSnap) (map[string]trafficDay, map[string]domainConnSeen) {
	deltas := map[string]trafficDay{}
	next := map[string]domainConnSeen{}
	for _, c := range conns {
		if c.Domain == "" {
			continue
		}
		next[c.ID] = domainConnSeen{Domain: c.Domain, Up: c.Up, Down: c.Down}
		prev, ok := seen[c.ID]
		if !ok || prev.Domain != c.Domain {
			d := deltas[c.Domain]
			d.Up += c.Up
			d.Down += c.Down
			deltas[c.Domain] = d
			continue
		}
		du, dd := c.Up-prev.Up, c.Down-prev.Down
		if du < 0 {
			du = 0
		}
		if dd < 0 {
			dd = 0
		}
		if du == 0 && dd == 0 {
			continue
		}
		d := deltas[c.Domain]
		d.Up += du
		d.Down += dd
		deltas[c.Domain] = d
	}
	return deltas, next
}

func (a *App) accumulateDomainTrafficLocked(snaps []domainConnSnap) {
	today := time.Now().Format("2006-01-02")
	a.domainTrafficMu.Lock()
	defer a.domainTrafficMu.Unlock()
	if a.domainTrafficDate != today {
		a.domainTraffic = map[string]trafficDay{}
		a.domainConnSeen = map[string]domainConnSeen{}
		a.domainTrafficDate = today
	}
	if a.domainTraffic == nil {
		a.domainTraffic = map[string]trafficDay{}
	}
	if a.domainConnSeen == nil {
		a.domainConnSeen = map[string]domainConnSeen{}
	}
	deltas, next := accumulateDomainTraffic(a.domainConnSeen, snaps)
	a.domainConnSeen = next
	for dom, d := range deltas {
		t := a.domainTraffic[dom]
		t.Up += d.Up
		t.Down += d.Down
		a.domainTraffic[dom] = t
	}
}

func apiDomainTraffic(w http.ResponseWriter, r *http.Request) {
	a := app
	a.domainTrafficMu.Lock()
	defer a.domainTrafficMu.Unlock()
	type row struct {
		domain string
		up     int64
		down   int64
		total  int64
	}
	rows := []row{}
	for dom, d := range a.domainTraffic {
		rows = append(rows, row{dom, d.Up, d.Down, d.Up + d.Down})
	}
	sort.Slice(rows, func(i, j int) bool { return rows[i].total > rows[j].total })
	if len(rows) > 20 {
		rows = rows[:20]
	}
	out := make([]map[string]interface{}, 0, len(rows))
	for _, r := range rows {
		out = append(out, map[string]interface{}{
			"domain": r.domain, "up": r.up, "down": r.down, "total": r.total,
			"up_text": formatBytes(r.up), "down_text": formatBytes(r.down),
		})
	}
	writeJSON(w, map[string]interface{}{
		"ok": true, "date": time.Now().Format("2006-01-02"), "domains": out,
		"note": "按连接目标域名排行（近似版）：Windows 上经过代理的流量在系统层面全是核心进程的连接，分不到应用头上，所以按域名排，不编进程数据。",
	})
}

// ================= F11 扫码分享单个节点 =================
//
// 把一个节点生成二维码图片（PNG），手机扫码就能导入到别的客户端。
// 是 scanimport.go 的反向功能：那边是扫码认 URI，这边是把节点拼成 URI
// 再画成二维码。只支持常见协议拼得出来的几种；AnyTLS/TrustTunnel 等
// 拼不全的明确报错，不编链接。

// nodeURI：按节点名拼分享 URI（纯逻辑，可测试）。
func (a *App) nodeURI(name string) (string, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	for _, p := range a.proxyMaps {
		m, ok := p.(map[string]interface{})
		if !ok {
			continue
		}
		if n, _ := m["name"].(string); n == name {
			return proxyMapToURI(m)
		}
	}
	return "", fmt.Errorf("找不到节点 %q", name)
}

func strField(m map[string]interface{}, keys ...string) string {
	for _, k := range keys {
		if v, _ := m[k].(string); v != "" {
			return v
		}
	}
	return ""
}

func intField(m map[string]interface{}, key string) int {
	n, _ := toInt(m[key])
	return n
}

// proxyMapToURI：Clash 节点 map → 分享 URI（纯函数，可测试）。
func proxyMapToURI(m map[string]interface{}) (string, error) {
	name, _ := m["name"].(string)
	typ, _ := m["type"].(string)
	server := strField(m, "server")
	port := intField(m, "port")
	if server == "" || port <= 0 {
		return "", fmt.Errorf("节点缺少服务器地址或端口")
	}
	frag := "#" + url.PathEscape(name)
	switch strings.ToLower(typ) {
	case "vless":
		uuid := strField(m, "uuid")
		if uuid == "" {
			return "", fmt.Errorf("VLESS 节点缺少 uuid")
		}
		q := url.Values{}
		q.Set("encryption", "none")
		if tls, _ := m["tls"].(bool); tls {
			q.Set("security", "tls")
			if sni := strField(m, "servername", "sni"); sni != "" {
				q.Set("sni", sni)
			}
		}
		if netw := strField(m, "network"); netw != "" {
			q.Set("type", netw)
			if netw == "ws" {
				if ws, ok := m["ws-opts"].(map[string]interface{}); ok {
					if p := strField(ws, "path"); p != "" {
						q.Set("path", p)
					}
					if hd, ok := ws["headers"].(map[string]interface{}); ok {
						if h := strField(hd, "Host"); h != "" {
							q.Set("host", h)
						}
					}
				}
			}
		}
		if flow := strField(m, "flow"); flow != "" {
			q.Set("flow", flow)
		}
		return "vless://" + uuid + "@" + server + ":" + strconv.Itoa(port) + "?" + q.Encode() + frag, nil
	case "vmess":
		uuid := strField(m, "uuid")
		if uuid == "" {
			return "", fmt.Errorf("VMess 节点缺少 uuid")
		}
		vm := map[string]interface{}{
			"v": "2", "ps": name, "add": server, "port": strconv.Itoa(port),
			"id": uuid, "aid": 0, "net": "tcp", "type": "none", "host": "", "path": "", "tls": "",
		}
		if aid := intField(m, "alterId"); aid > 0 {
			vm["aid"] = aid
		}
		if netw := strField(m, "network"); netw != "" {
			vm["net"] = netw
		}
		if _, ok := m["tls"]; ok {
			if tls, _ := m["tls"].(bool); tls {
				vm["tls"] = "tls"
				if sni := strField(m, "servername", "sni"); sni != "" {
					vm["sni"] = sni
				}
			}
		}
		if netw := strField(m, "network"); netw == "ws" {
			if ws, ok := m["ws-opts"].(map[string]interface{}); ok {
				vm["path"] = strField(ws, "path")
				if hd, ok := ws["headers"].(map[string]interface{}); ok {
					vm["host"] = strField(hd, "Host")
				}
			}
		}
		b, _ := json.Marshal(vm)
		return "vmess://" + base64.StdEncoding.EncodeToString(b), nil
	case "trojan":
		pw := strField(m, "password")
		if pw == "" {
			return "", fmt.Errorf("Trojan 节点缺少密码")
		}
		q := url.Values{}
		if sni := strField(m, "sni", "servername"); sni != "" {
			q.Set("sni", sni)
		}
		qs := ""
		if len(q) > 0 {
			qs = "?" + q.Encode()
		}
		return "trojan://" + pw + "@" + server + ":" + strconv.Itoa(port) + qs + frag, nil
	case "ss":
		method := strField(m, "cipher")
		pw := strField(m, "password")
		if method == "" || pw == "" {
			return "", fmt.Errorf("SS 节点缺少加密方式或密码")
		}
		raw := method + ":" + pw + "@" + server + ":" + strconv.Itoa(port)
		return "ss://" + base64.StdEncoding.EncodeToString([]byte(raw)) + frag, nil
	case "hysteria2", "hy2":
		pw := strField(m, "password")
		if pw == "" {
			return "", fmt.Errorf("Hysteria2 节点缺少密码")
		}
		q := url.Values{}
		if sni := strField(m, "sni", "servername"); sni != "" {
			q.Set("sni", sni)
		}
		if obfs := strField(m, "obfs-password"); obfs != "" {
			q.Set("obfs-password", obfs)
		}
		qs := ""
		if len(q) > 0 {
			qs = "?" + q.Encode()
		}
		return "hysteria2://" + pw + "@" + server + ":" + strconv.Itoa(port) + qs + frag, nil
	case "tuic":
		uuid := strField(m, "uuid")
		pw := strField(m, "password")
		if uuid == "" || pw == "" {
			return "", fmt.Errorf("TUIC 节点缺少 uuid 或密码")
		}
		q := url.Values{}
		if sni := strField(m, "sni", "servername"); sni != "" {
			q.Set("sni", sni)
		}
		qs := ""
		if len(q) > 0 {
			qs = "?" + q.Encode()
		}
		return "tuic://" + uuid + ":" + pw + "@" + server + ":" + strconv.Itoa(port) + qs + frag, nil
	case "socks5", "socks":
		user := strField(m, "username")
		pw := strField(m, "password")
		auth := ""
		if user != "" {
			auth = url.QueryEscape(user)
			if pw != "" {
				auth += ":" + url.QueryEscape(pw)
			}
			auth += "@"
		}
		return "socks5://" + auth + server + ":" + strconv.Itoa(port) + frag, nil
	case "http":
		user := strField(m, "username")
		pw := strField(m, "password")
		auth := ""
		if user != "" {
			auth = url.QueryEscape(user)
			if pw != "" {
				auth += ":" + url.QueryEscape(pw)
			}
			auth += "@"
		}
		scheme := "http"
		if tls, _ := m["tls"].(bool); tls {
			scheme = "https"
		}
		return scheme + "://" + auth + server + ":" + strconv.Itoa(port) + frag, nil
	default:
		return "", fmt.Errorf("协议 %q 暂不支持二维码分享", typ)
	}
}

// qrcodeEncode：生成二维码 PNG（包一层，方便单测；底层是 skip2/go-qrcode）。
func qrcodeEncode(content string) ([]byte, error) {
	return qrcode.Encode(content, qrcode.Medium, 256)
}

// apiQRNode：返回单个节点的二维码 PNG（?name=节点名；附带 URI 文本在响应头里，
// 界面展示用；PNG 256x256，中等纠错）。
func apiQRNode(w http.ResponseWriter, r *http.Request) {
	name := r.URL.Query().Get("name")
	if name == "" {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "请指定节点"})
		return
	}
	uri, err := app.nodeURI(name)
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	png, err := qrcodeEncode(uri)
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "生成二维码失败: " + err.Error()})
		return
	}
	w.Header().Set("Content-Type", "image/png")
	w.Header().Set("Content-Length", strconv.Itoa(len(png)))
	w.Header().Set("X-Node-URI", uri)
	_, _ = w.Write(png)
}

// ================= 性能 / 外观接口 =================

// appMemMB：当前界面进程常驻内存（MB，真 RSS；O1 性能指标）。
// v2.3.5 之前用 runtime MemStats.Sys，会低估（不含镜像映射的内存）。
func appMemMB() int64 {
	return selfRSSMB()
}

func apiPerf(w http.ResponseWriter, r *http.Request) {
	var ms runtime.MemStats
	runtime.ReadMemStats(&ms)
	writeJSON(w, map[string]interface{}{
		"ok":            true,
		"version":       appVersion,
		"startup_ms":    app.startupMs,
		"mem_sys_mb":    ms.Sys >> 20,
		"mem_heap_mb":   ms.HeapAlloc >> 20,
		"goroutines":    runtime.NumGoroutine(),
		"delay_workers": app.delayWorkerCount(),
		"crashed_last":  app.crashedLast,
	})
}

// apiIconVariant：换托盘图标变体（B2）：把内嵌图标按色相偏移重算后换上
// （exe 文件自身的图标换不了，那是编译时嵌死的；换的是托盘图标与界面标题图标）。
func apiIconVariant(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Variant string `json:"variant"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	switch req.Variant {
	case "", "blue", "pink", "green", "purple", "orange":
	default:
		writeJSON(w, map[string]interface{}{"ok": false, "error": "图标只能是蓝、粉、绿、紫、橙"})
		return
	}
	app.mu.Lock()
	app.state.IconVariant = req.Variant
	app.mu.Unlock()
	app.saveState()
	applyIconVariant(req.Variant)
	writeJSON(w, map[string]interface{}{"ok": true})
}

// ================= F2 定时自动测速 + 自动切最快节点 =================

// autoSpeedLoop：按设置的间隔定时测速（默认关；间隔 0=关）。
func (a *App) autoSpeedLoop() {
	t := time.NewTicker(time.Minute)
	defer t.Stop()
	for range t.C {
		a.autoSpeedCheck()
	}
}

// autoSpeedCheck：到点了就测一次（纯逻辑，单测可直接调 autoSpeedOnce）。
func (a *App) autoSpeedCheck() {
	a.mu.Lock()
	on := a.state.AutoSpeedEnabled
	minutes := a.state.AutoSpeedMinutes
	last := a.lastAutoSpeedAt
	running := a.running
	a.mu.Unlock()
	if !on || minutes <= 0 || !running {
		return
	}
	if !last.IsZero() && time.Since(last) < time.Duration(minutes)*time.Minute {
		return
	}
	a.mu.Lock()
	a.lastAutoSpeedAt = time.Now()
	a.mu.Unlock()
	a.autoSpeedOnce()
}

// autoSpeedOnce：测全部节点，挑最快的；开了自动切、且最快比当前快 50ms 以上
// 才切（免得在两个差不多快的节点之间来回跳）。
func (a *App) autoSpeedOnce() {
	delays, _, _ := app.measureAllDelaysForce(true)
	a.mu.Lock()
	current := app.state.SelectedNode
	switchOn := app.state.AutoSpeedSwitch
	a.mu.Unlock()
	best, bestMs := "", -1
	for name, ms := range delays {
		if name == autoGroupName || ms < 0 {
			continue
		}
		if bestMs < 0 || ms < bestMs {
			best, bestMs = name, ms
		}
	}
	if best == "" {
		logger.Println("定时自动测速：没有能用的节点")
		return
	}
	curMs := delays[current]
	logger.Printf("定时自动测速：最快 %q %dms（当前 %q %dms）", best, bestMs, current, curMs)
	if !switchOn || best == current {
		return
	}
	if curMs >= 0 && bestMs > curMs-50 {
		return
	}
	if err := app.selectNode(best); err != nil {
		logger.Printf("定时自动测速：自动切节点失败: %v", err)
		return
	}
	logger.Printf("定时自动测速：已自动切到最快节点 %q", best)
	notifyUser("JCGo", fmt.Sprintf("定时自动测速：已切到最快节点“%s”（%dms）", best, bestMs))
}

// ================= F13 延迟超标提醒 =================

// latencyAlertLoop：每 5 分钟探一次当前节点，延迟超过阈值就提醒换节点
// （Windows 通知；同一节点 30 分钟内只提醒一次，免得刷屏）。
func (a *App) latencyAlertLoop() {
	interval := 5 * time.Minute
	if v := os.Getenv("JCCLASH_LATENCY_ALERT_SECONDS"); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n >= 10 {
			interval = time.Duration(n) * time.Second
		}
	}
	t := time.NewTicker(interval)
	defer t.Stop()
	for range t.C {
		a.latencyAlertCheck()
	}
}

func (a *App) latencyAlertCheck() {
	a.mu.Lock()
	on := a.state.LatencyAlertEnabled
	threshold := a.state.LatencyAlertMs
	running := a.running
	current := a.state.SelectedNode
	lastAt := a.lastLatencyAlert
	lastNode := a.lastLatencyAlertN
	a.mu.Unlock()
	if !on || threshold <= 0 || !running || current == "" || current == autoGroupName {
		return
	}
	if !lastAt.IsZero() && lastNode == current && time.Since(lastAt) < 30*time.Minute {
		return
	}
	res := a.delayNode(current, &delayBatch{})
	if res.MS < 0 || res.MS <= threshold {
		return
	}
	a.mu.Lock()
	a.lastLatencyAlert = time.Now()
	a.lastLatencyAlertN = current
	a.mu.Unlock()
	msg := fmt.Sprintf("当前节点“%s”延迟 %dms，超过了 %dms 的提醒线，可以换个更快的节点。", current, res.MS, threshold)
	logger.Println("延迟超标提醒：" + msg)
	notifyUser("JCGo", msg)
}

// ================= O7 订阅更新失败自动重试（退避重试） =================

// backoffDelays：重试间隔（纯函数，可测试）：第 1 次 2 秒、第 2 次 8 秒、
// 第 3 次 30 秒；测试可用 JCCLASH_RETRY_DELAYS_MS="10,10" 覆盖。
func backoffDelays() []time.Duration {
	if v := os.Getenv("JCCLASH_RETRY_DELAYS_MS"); v != "" {
		parts := strings.Split(v, ",")
		out := []time.Duration{}
		for _, p := range parts {
			if n, err := strconv.Atoi(strings.TrimSpace(p)); err == nil && n >= 0 {
				out = append(out, time.Duration(n)*time.Millisecond)
			}
		}
		if len(out) > 0 {
			return out
		}
	}
	return []time.Duration{2 * time.Second, 8 * time.Second, 30 * time.Second}
}

// retryWithBackoff：按退避间隔重试 fn（最多 len(delays)+1 次；纯逻辑，可测试）。
func retryWithBackoff(delays []time.Duration, fn func() error) error {
	var err error
	for i := 0; i <= len(delays); i++ {
		if err = fn(); err == nil {
			return nil
		}
		if i < len(delays) {
			time.Sleep(delays[i])
		}
	}
	return err
}

// ================= O9 日志自动清理 =================

// rotateLogFile：日志超过 maxBytes 就轮转（.1/.2/.3 三代，超了删最老的）。
func rotateLogFile(path string, maxBytes int64, keep int) {
	fi, err := os.Stat(path)
	if err != nil || fi.Size() <= maxBytes {
		return
	}
	for i := keep - 1; i >= 1; i-- {
		old := fmt.Sprintf("%s.%d", path, i)
		neu := fmt.Sprintf("%s.%d", path, i+1)
		if _, err := os.Stat(old); err == nil {
			if i+1 > keep {
				_ = os.Remove(old)
			} else {
				_ = os.Rename(old, neu)
			}
		}
	}
	_ = os.Rename(path, path+".1")
}

// cleanOldLogs：删 30 天前的轮转日志。
func cleanOldLogs(dir string, olderThan time.Duration) {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return
	}
	now := time.Now()
	for _, e := range entries {
		name := e.Name()
		if !strings.Contains(name, ".log.") {
			continue
		}
		if fi, err := e.Info(); err == nil && now.Sub(fi.ModTime()) > olderThan {
			_ = os.Remove(filepath.Join(dir, name))
		}
	}
}

// logRotateLoop：每天检查一次日志大小与旧日志。
func (a *App) logRotateLoop() {
	t := time.NewTicker(24 * time.Hour)
	defer t.Stop()
	for range t.C {
		rotateLogFile(filepath.Join(a.dataDir, "app.log"), 5<<20, 3)
		rotateLogFile(filepath.Join(a.coreWorkDir(), "core.log"), 5<<20, 3)
		cleanOldLogs(a.dataDir, 30*24*time.Hour)
		cleanOldLogs(a.coreWorkDir(), 30*24*time.Hour)
	}
}

// ================= B7 深色模式跟日出日落 =================

// sunriseSunset：按经纬度算今天的日出/日落（地方时，NOAA 近似算法，
// 误差几分钟；纯函数，可测试）。返回（日出，日落）；极昼极夜返回零值。
func sunriseSunset(lat, lng float64, now time.Time) (time.Time, time.Time) {
	// 时区按经度取整（lng/15 四舍五入）：算的是“当地地方时”的日出日落，
	// 不依赖机器所在时区（沙箱是 UTC，用户在武汉 +8，用机器时区会算错）。
	tzHours := math.Round(lng / 15)
	day := now.YearDay()
	lngHour := lng / 15
	calc := func(isSunrise bool) (time.Time, bool) {
		t := float64(day)
		if isSunrise {
			t += (6 - lngHour) / 24
		} else {
			t += (18 - lngHour) / 24
		}
		m := 0.9856*t - 3.289
		l := m + 1.916*math.Sin(deg2rad(m)) + 0.020*math.Sin(deg2rad(2*m)) + 282.634
		l = math.Mod(l, 360)
		if l < 0 {
			l += 360
		}
		ra := rad2deg(math.Atan(0.91764 * math.Tan(deg2rad(l))))
		ra = math.Mod(ra, 360)
		if ra < 0 {
			ra += 360
		}
		lQuad := math.Floor(l/90) * 90
		raQuad := math.Floor(ra/90) * 90
		ra += lQuad - raQuad
		ra /= 15
		sinDec := 0.39782 * math.Sin(deg2rad(l))
		cosDec := math.Cos(math.Asin(sinDec))
		cosH := (math.Cos(deg2rad(90.833)) - sinDec*math.Sin(deg2rad(lat))) / (cosDec * math.Cos(deg2rad(lat)))
		if cosH > 1 || cosH < -1 {
			return time.Time{}, false
		}
		h := rad2deg(math.Acos(cosH))
		if isSunrise {
			h = 360 - h
		}
		h /= 15
		t2 := h + ra - 0.06571*t - 6.622
		ut := t2 - lngHour
		ut = math.Mod(ut, 24)
		if ut < 0 {
			ut += 24
		}
		local := ut + tzHours
		local = math.Mod(local, 24)
		if local < 0 {
			local += 24
		}
		hour := int(local)
		min := int((local - float64(hour)) * 60)
		return time.Date(now.Year(), now.Month(), now.Day(), hour, min, 0, 0, now.Location()), true
	}
	sunrise, ok1 := calc(true)
	sunset, ok2 := calc(false)
	if !ok1 || !ok2 {
		return time.Time{}, time.Time{}
	}
	return sunrise, sunset
}

func deg2rad(d float64) float64 { return d * math.Pi / 180 }
func rad2deg(r float64) float64 { return r * 180 / math.Pi }

// darkNow：现在该不该深色（B7）：开了“跟日出日落”就按日出日落算，
// 否则返回 false（由系统/手动主题决定）。
func (a *App) darkNow() bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.darkNowLocked()
}

// darkNowLocked：darkNow 的不加锁版（调用方已持有 a.mu 时用，如 apiStatus）。
func (a *App) darkNowLocked() bool {
	if !a.state.DarkAutoSun {
		return false
	}
	lat, lng := a.state.Latitude, a.state.Longitude
	if lat == 0 && lng == 0 {
		lat, lng = 30.59, 114.30 // 默认武汉
	}
	sunrise, sunset := sunriseSunset(lat, lng, time.Now())
	if sunrise.IsZero() || sunset.IsZero() {
		return false
	}
	now := time.Now()
	return now.After(sunset) || now.Before(sunrise)
}

// ================= SIGTERM 修残留核心 / 保活 =================

func (a *App) corePidPath() string { return filepath.Join(a.coreWorkDir(), "core.pid") }

// cleanupStaleCore：启动时清理上次残留的核心（v2.3.2 起的老问题：
// App 被 SIGTERM 杀掉时核心进程残留，占着 7890/9090，下次启动 freePort
// 漂到 7891）。core.pid 里记的是核心 pid；进程还在且确实是 mihomo 才杀，
// 不是就只删 pid 文件（别的程序占了端口不归我们管）。
func (a *App) cleanupStaleCore() {
	b, err := os.ReadFile(a.corePidPath())
	if err != nil {
		return
	}
	pid, err := strconv.Atoi(strings.TrimSpace(string(b)))
	if err != nil || pid <= 0 {
		_ = os.Remove(a.corePidPath())
		return
	}
	if !isPidMihomo(pid) {
		_ = os.Remove(a.corePidPath())
		return
	}
	logger.Printf("清理上次残留的核心进程（pid %d）…", pid)
	if err := killPid(pid); err != nil {
		logger.Printf("清理残留核心失败: %v", err)
		return
	}
	_ = os.Remove(a.corePidPath())
	// 等端口释放干净再往下走，否则 freePort 还是会漂
	a.waitPortsFree(5 * time.Second)
}

// isPidMihomo：pid 对应的进程是不是 mihomo（Linux 读 /proc/<pid>/cmdline；
// Windows 读 tasklist，看映像名是不是 mihomo.exe）。
func isPidMihomo(pid int) bool {
	if runtime.GOOS == "windows" {
		return isPidMihomoWindows(pid)
	}
	b, err := os.ReadFile(fmt.Sprintf("/proc/%d/cmdline", pid))
	if err != nil {
		return false
	}
	return strings.Contains(string(b), "mihomo")
}

func isPidMihomoWindows(pid int) bool {
	out, err := exec.Command("tasklist", "/FI", fmt.Sprintf("PID eq %d", pid), "/FO", "CSV", "/NH").Output()
	if err != nil {
		return false
	}
	return strings.Contains(strings.ToLower(string(out)), "mihomo.exe")
}

// killPid：杀掉一个进程（跨平台：Linux 发 SIGTERM 等 2 秒再 SIGKILL；
// Windows 用 taskkill /F）。
func killPid(pid int) error {
	if runtime.GOOS == "windows" {
		return exec.Command("taskkill", "/F", "/PID", strconv.Itoa(pid)).Run()
	}
	p, err := os.FindProcess(pid)
	if err != nil {
		return err
	}
	_ = p.Signal(syscall.SIGTERM)
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if _, err := os.Stat(fmt.Sprintf("/proc/%d", pid)); os.IsNotExist(err) {
			return nil
		}
		time.Sleep(100 * time.Millisecond)
	}
	return p.Kill()
}

// watchdogRestartAllowed：重拉次数上限判断（纯函数，可测试；
// 实现在 watchdog_windows.go 的 watchdogAllowRestart 里用它）。
func watchdogRestartAllowed(count, max int) bool {
	return count < max
}

// maybeStartWatchdog：Windows 下起看门狗子进程（O5 保活；Linux 下是空操作，
// 见 watchdog_other.go）。父进程异常退出（running.flag 还在）时由它重拉
// 起来；干净退出时 flag 已删，看门狗直接退出。
func maybeStartWatchdog() {
	if os.Getenv("JCCLASH_NO_WATCHDOG") != "" {
		return
	}
	startWatchdogChild()
}
