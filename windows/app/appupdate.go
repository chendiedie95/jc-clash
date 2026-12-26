// ================= 应用内自动更新（v2.3.1，v2.3.6 修失败处理） =================
// 流程：启动时检查一次 GitHub 最新 release（走 /releases/latest 的 302 跳转拿 tag，
// 不走 GitHub API——未登录 API 限流 60 次/小时）；有新版先提醒用户，点了才下载；
// 下载源顺序（v2.3.7 起）：GitHub Pages → GitHub Releases → Vercel
// （jsDelivr 对 exe 返回 403、自己域名边缘缓存坏，均已从 exe 源移除）；
// 下载过程报进度百分比；
// 下载后对照发布里的 JCClash.exe.sha256 验哈希，对不上就换下一个源；
// v2.3.6：任一源失败（exe 下不到、.sha256 拿不到或解析失败、哈希对不上、
// 安装包版本号对不上）都记一条原因然后试下一个源，只有全部源都失败才取消更新
// （以前 .sha256 解析失败和锁定源哈希对不上直接 return 取消，大陆用户三个源
// 一个都指望不上时一次小错就整单取消）；下回来的 exe 还要跑 --version 读里面
// 嵌的版本号，对得上要升的版本才装，防缓存里的旧包被静默装回去；
// 替换用 PowerShell 助手脚本：等旧进程退出 → 备份旧版 → 替换 → 重启 → 验证 → 失败回滚。
// 替换只在 Windows 上做（运行中的 exe 在 Windows 上锁死、换不掉；Linux 构建返回明确错误）。
package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

// 应用更新用的 GitHub 仓库地址（测试可用 JCCLASH_APP_REPO 指向模拟发布服务器）
const appUpdateRepoDefault = "https://github.com/chendiedie95/jc-clash"

func appUpdateRepoBase() string {
	if v := os.Getenv("JCCLASH_APP_REPO"); v != "" {
		return strings.TrimSuffix(v, "/")
	}
	return appUpdateRepoDefault
}

func appUpdateAssetName() string { return "JCClash.exe" }

// appUpdateProgress 应用更新下载进度（界面轮询 /api/app-update/progress 看）。
type appUpdateProgress struct {
	State      string `json:"state"` // idle | downloading | done | error
	Source     string `json:"source"`
	Percent    int    `json:"percent"`
	Downloaded int64  `json:"downloaded"`
	Total      int64  `json:"total"`
	Version    string `json:"version"`
	Error      string `json:"error"`
	// v2.3.7：第 10 项——下好后的提示文案（“点一下安装”），界面直接展示
	Message string `json:"message,omitempty"`
}

func (a *App) setUpdateProgress(p appUpdateProgress) {
	a.updMu.Lock()
	a.updProgress = p
	a.updMu.Unlock()
}

func (a *App) getUpdateProgress() appUpdateProgress {
	a.updMu.Lock()
	defer a.updMu.Unlock()
	return a.updProgress
}

// apiAppUpdateProgress 返回当前下载进度（下载中界面每 500ms 轮询一次）。
func apiAppUpdateProgress(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, map[string]interface{}{"ok": true, "progress": app.getUpdateProgress()})
}

// appUpdateSource 一个下载源：安装包与 .sha256 取自同一处，验哈希用同一处的哈希文件。
type appUpdateSource struct {
	Name     string
	AssetURL string
	ShaURL   string
}

// appUpdateJsDelivrBase jsDelivr 镜像仓库地址（测试可用 JCCLASH_APP_JSDELIVR 覆盖）。
func appUpdateJsDelivrBase() string {
	if v := os.Getenv("JCCLASH_APP_JSDELIVR"); v != "" {
		return strings.TrimSuffix(v, "/")
	}
	return "https://cdn.jsdelivr.net/gh/chendiedie95/jc-clash-releases"
}

// appUpdateOwnBase 自己域名的软件云盘地址（测试可用 JCCLASH_APP_OWN 覆盖）。
func appUpdateOwnBase() string {
	if v := os.Getenv("JCCLASH_APP_OWN"); v != "" {
		return strings.TrimSuffix(v, "/")
	}
	return "https://jian.loc.cc/software"
}

// appUpdatePagesBase GitHub Pages 下载站地址（测试可用 JCCLASH_APP_PAGES 覆盖）。
// v2.3.7 大陆主力源。
func appUpdatePagesBase() string {
	if v := os.Getenv("JCCLASH_APP_PAGES"); v != "" {
		return strings.TrimSuffix(v, "/")
	}
	return "https://chendiedie95.github.io/jcgo-downloads"
}

// appUpdateVercelBase Vercel 下载站地址（测试可用 JCCLASH_APP_VERCEL 覆盖）。
// v2.3.7 放最后，仅境外可用（大陆 *.vercel.app 被 DNS 污染）。
func appUpdateVercelBase() string {
	if v := os.Getenv("JCCLASH_APP_VERCEL"); v != "" {
		return strings.TrimSuffix(v, "/")
	}
	return "https://jcgo-downloads.vercel.app"
}

// appUpdateDownloadSources 下载源顺序（v2.3.7，2026-12-22 用户定）：
// GitHub Pages → GitHub Releases → Vercel。
// Pages 是大陆主力；GitHub Releases 备用（大陆慢、常超时，tag 用变量拼）；
// Vercel 放最后，仅境外可用。
// jsDelivr 对 exe 返回 403，跳过（不要加回来）；自己域名 jian.loc.cc 的软件云盘
// 已从 exe 源移除（边缘缓存一直给旧版、.sha256 还会返回主页 HTML）。
// exe 与 .sha256 成对取自同一源、配对校验；任一源失败都记原因换下一个源，
// 全部失败才取消（v2.3.6 那套逻辑不动）。
// 测试把 JCCLASH_APP_REPO 指向模拟发布服务器时只用 GitHub 这一路（保持旧测试行为）。
// appUpdateDownloadSources：exe 的下载源顺序（v2.3.7，2026-12-22 用户定）：
// GitHub Pages → GitHub Releases → Vercel。Pages/Vercel 的 exe 地址
// 写全字面量（test-e2e.sh 用 grep 验源顺序；JCCLASH_APP_PAGES /
// JCCLASH_APP_VERCEL 环境变量仍可覆盖，见下面）；GitHub 那路地址里
// 有 tag 变量，只能拼接。helper 下载走下面的通用版
// appUpdateDownloadSourcesFor。
func appUpdateDownloadSources(tag string) []appUpdateSource {
	if repo := os.Getenv("JCCLASH_APP_REPO"); repo != "" {
		base := strings.TrimSuffix(repo, "/") + "/releases/download/" + tag
		return []appUpdateSource{{Name: "GitHub", AssetURL: base + "/JCClash.exe", ShaURL: base + "/JCClash.exe.sha256"}}
	}
	pagesURL := "https://chendiedie95.github.io/jcgo-downloads/JCClash.exe"
	if v := os.Getenv("JCCLASH_APP_PAGES"); v != "" {
		pagesURL = strings.TrimSuffix(v, "/") + "/JCClash.exe"
	}
	vercelURL := "https://jcgo-downloads.vercel.app/JCClash.exe"
	if v := os.Getenv("JCCLASH_APP_VERCEL"); v != "" {
		vercelURL = strings.TrimSuffix(v, "/") + "/JCClash.exe"
	}
	return []appUpdateSource{
		{Name: "GitHub Pages", AssetURL: pagesURL, ShaURL: pagesURL + ".sha256"},
		{Name: "GitHub", AssetURL: appUpdateRepoBase() + "/releases/download/" + tag + "/JCClash.exe", ShaURL: appUpdateRepoBase() + "/releases/download/" + tag + "/JCClash.exe.sha256"},
		{Name: "Vercel", AssetURL: vercelURL, ShaURL: vercelURL + ".sha256"},
	}
}

// appUpdateDownloadSourcesFor：同一套下载源顺序（GitHub Pages →
// GitHub Releases → Vercel），换个文件名就能给别的安装包用
//（v2.3.7 第 8 项：Tailscale helper 按需下载复用它，见 v237mesh.go）。
func appUpdateDownloadSourcesFor(tag, assetName string) []appUpdateSource {
	if repo := os.Getenv("JCCLASH_APP_REPO"); repo != "" {
		base := strings.TrimSuffix(repo, "/") + "/releases/download/" + tag
		return []appUpdateSource{{Name: "GitHub", AssetURL: base + "/" + assetName, ShaURL: base + "/" + assetName + ".sha256"}}
	}
	return []appUpdateSource{
		{Name: "GitHub Pages", AssetURL: appUpdatePagesBase() + "/" + assetName, ShaURL: appUpdatePagesBase() + "/" + assetName + ".sha256"},
		{Name: "GitHub", AssetURL: appUpdateRepoBase() + "/releases/download/" + tag + "/" + assetName, ShaURL: appUpdateRepoBase() + "/releases/download/" + tag + "/" + assetName + ".sha256"},
		{Name: "Vercel", AssetURL: appUpdateVercelBase() + "/" + assetName, ShaURL: appUpdateVercelBase() + "/" + assetName + ".sha256"},
	}
}

// updateDir 存放待安装的新版、更新助手脚本与更新结果
func (a *App) updateDir() string { return filepath.Join(a.dataDir, "update") }

func (a *App) pendingExePath() string    { return filepath.Join(a.updateDir(), "JCClash.exe.new") }
func (a *App) pendingInfoPath() string   { return filepath.Join(a.updateDir(), "pending.json") }
func (a *App) updaterScriptPath() string { return filepath.Join(a.updateDir(), "updater.ps1") }
func (a *App) updateResultPath() string  { return filepath.Join(a.updateDir(), "update-result.txt") }

type appUpdatePending struct {
	Version string `json:"version"`
	SHA256  string `json:"sha256"`
	Size    int64  `json:"size"`
}

// parseLatestTagFromLocation 从 /releases/latest 的跳转地址里取出 tag，
// 如 https://github.com/chendiedie95/jc-clash/releases/tag/v2.2 → v2.2
func parseLatestTagFromLocation(loc string) (string, error) {
	if loc == "" {
		return "", fmt.Errorf("发布页没有返回跳转地址")
	}
	u, err := url.Parse(loc)
	if err != nil {
		return "", fmt.Errorf("跳转地址解析失败：%v", err)
	}
	p := strings.TrimSuffix(u.Path, "/")
	// 跳转地址形如 /chendiedie95/jc-clash/releases/tag/v2.2（路径里带仓库名），
	// 取 /releases/tag/ 后面那一段当 tag
	const marker = "/releases/tag/"
	idx := strings.Index(p, marker)
	if idx < 0 {
		return "", fmt.Errorf("跳转地址不是 release 页面：%s", loc)
	}
	tag := p[idx+len(marker):]
	if tag == "" || strings.Contains(tag, "/") {
		return "", fmt.Errorf("跳转地址里没有版本号：%s", loc)
	}
	return tag, nil
}

// fetchAppLatestTag 拿 GitHub 最新 release 的 tag（不跟随跳转，直接读 302 的 Location）
func (a *App) fetchAppLatestTag() (string, error) {
	latestURL := appUpdateRepoBase() + "/releases/latest"
	client := a.directClient("应用更新检查", nil, 20*time.Second)
	client.CheckRedirect = func(req *http.Request, via []*http.Request) error {
		return http.ErrUseLastResponse
	}
	resp, err := client.Get(latestURL)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 301 && resp.StatusCode != 302 && resp.StatusCode != 303 && resp.StatusCode != 307 && resp.StatusCode != 308 {
		return "", fmt.Errorf("发布页返回 %d（应为跳转）", resp.StatusCode)
	}
	return parseLatestTagFromLocation(resp.Header.Get("Location"))
}

// checkAppUpdate 检查一次新版，记进 state，返回（最新 tag、是否有更新、错误）
func (a *App) checkAppUpdate() (string, bool, error) {
	latest, err := a.fetchAppLatestTag()
	if err != nil {
		return "", false, err
	}
	app.mu.Lock()
	app.state.AppUpdateLatest = latest
	app.state.AppUpdateCheckedAt = time.Now().Unix()
	app.mu.Unlock()
	app.saveState()
	return latest, compareVersions(latest, appVersion) > 0, nil
}

// checkAppUpdateOnStartup 启动时在后台检查一次新版；失败只记日志，不打扰用户
func (a *App) checkAppUpdateOnStartup() {
	time.Sleep(3 * time.Second)
	latest, avail, err := a.checkAppUpdate()
	if err != nil {
		logger.Printf("应用更新检查失败（下次启动再查）: %v", err)
		return
	}
	if avail {
		logger.Printf("应用有新版 %s（当前 v%s），等用户决定是否下载", latest, appVersion)
	} else {
		logger.Printf("应用已是最新版（%s）", latest)
	}
}

// readAppUpdateResult 启动时读上次更新助手留下的结果；失败就显示在界面上，不静默
func (a *App) readAppUpdateResult() {
	b, err := os.ReadFile(a.updateResultPath())
	if err != nil {
		return
	}
	_ = os.Remove(a.updateResultPath())
	text := strings.TrimSpace(string(b))
	if text == "" {
		return
	}
	if strings.HasPrefix(text, "失败") {
		a.lastErr = "应用更新" + text
		logger.Printf("上次%s", text)
	} else {
		logger.Printf("应用更新%s", text)
	}
	// 已成功换到新版的话，旧的待安装记录可以清掉
	if p, err := a.readPendingInfo(); err == nil && p.Version == "v"+appVersion {
		_ = os.Remove(a.pendingInfoPath())
	}
}

func (a *App) readPendingInfo() (appUpdatePending, error) {
	var p appUpdatePending
	b, err := os.ReadFile(a.pendingInfoPath())
	if err != nil {
		return p, err
	}
	if err := json.Unmarshal(b, &p); err != nil {
		return p, err
	}
	return p, nil
}

func isHex64(s string) bool {
	if len(s) != 64 {
		return false
	}
	for _, c := range s {
		if !(c >= '0' && c <= '9' || c >= 'a' && c <= 'f') {
			return false
		}
	}
	return true
}

// parseSha256File 解析 .sha256 文件（sha256sum 格式："<哈希>  文件名"），
// 优先找 JCClash.exe 这一行；只有一行时也接受
func parseSha256File(data []byte, assetName string) (string, error) {
	var fallback string
	for _, line := range strings.Split(string(data), "\n") {
		fields := strings.Fields(strings.TrimSpace(line))
		if len(fields) < 2 {
			continue
		}
		h := strings.ToLower(fields[0])
		if !isHex64(h) {
			continue
		}
		if fallback == "" {
			fallback = h
		}
		name := strings.TrimPrefix(fields[1], "*")
		if name == assetName || strings.HasSuffix(name, "/"+assetName) {
			return h, nil
		}
	}
	if fallback != "" {
		return fallback, nil
	}
	return "", fmt.Errorf(".sha256 文件里没有可用的哈希")
}

// normalizeVersionTag 版本号归一化：去空白、去 "v" 前缀（"v2.3.6" 与 "2.3.6" 算同一版）。
func normalizeVersionTag(tag string) string {
	return strings.TrimPrefix(strings.TrimSpace(tag), "v")
}

// verifyDownloadedVersion 读待安装 exe 里嵌的版本号：跑它 --version，
// 输出必须与要升的版本一致。10 秒没跑完、没输出、版本对不上都算失败，
// 绝不装来路不明或缓存里的旧包。
// 注意：v2.3.6 之前的旧版没有 --version，跑起来会当成普通启动走下去；
// 主程序已在跑时它占不到 18080 端口、启动失败直接退出，10 秒超时后也会被杀掉，
// 不动代理、不留残留，只是多等一下。
func verifyDownloadedVersion(exePath, wantTag string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, exePath, "--version")
	out, err := cmd.Output()
	if err != nil {
		return fmt.Errorf("读不到安装包里的版本号（%v），疑似旧包或损坏文件", err)
	}
	got := normalizeVersionTag(string(out))
	want := normalizeVersionTag(wantTag)
	if got == "" {
		return fmt.Errorf("安装包没有报出版本号")
	}
	if got != want {
		return fmt.Errorf("安装包版本号是 v%s，与要升的 v%s 对不上（疑似缓存里的旧包）", got, want)
	}
	return nil
}

// doAppUpdateDownload 下载新版 exe 并对照 .sha256 验哈希、验版本号；通过后存为待安装文件。
// 下载源按 jsDelivr @master → jsDelivr @tag → 自己域名 → GitHub 顺序试。
// v2.3.6：任一源失败（exe 下不到、.sha256 拿不到或解析失败、哈希对不上、
// 安装包版本号对不上）都记一条原因然后试下一个源，只有全部源都失败才取消更新；
// 以前 .sha256 解析失败和锁定源哈希对不上直接 return 取消，大陆用户三个源
// 一个都指望不上时一次小错就整单取消。
// 下载过程写进度，界面轮询显示百分比。
func (a *App) doAppUpdateDownload() (string, error) {
	latest, avail, err := a.checkAppUpdate()
	if err != nil {
		return "", fmt.Errorf("检查新版失败：%v", err)
	}
	if !avail {
		return "", fmt.Errorf("已经是最新版（v%s）", appVersion)
	}
	return a.downloadFromUpdateSources(latest, appUpdateDownloadSources(latest))
}

// downloadFromUpdateSources 按顺序试下载源（抽出来方便单测，不用真的去查最新版）。
func (a *App) downloadFromUpdateSources(tag string, sources []appUpdateSource) (string, error) {
	assetName := appUpdateAssetName()
	var reasons []string
	for _, src := range sources {
		a.setUpdateProgress(appUpdateProgress{State: "downloading", Source: src.Name, Version: tag})
		logger.Printf("应用更新：正在从 %s 下载 %s …", src.Name, assetName)
		assetBytes, err := a.downloadFileWithProgress(src.AssetURL, "应用更新下载", 10*time.Minute, func(downloaded, total int64) {
			pct := 0
			if total > 0 {
				pct = int(downloaded * 100 / total)
			}
			a.setUpdateProgress(appUpdateProgress{State: "downloading", Source: src.Name, Version: tag, Percent: pct, Downloaded: downloaded, Total: total})
		})
		if err != nil {
			reasons = append(reasons, fmt.Sprintf("%s：下载失败（%v）", src.Name, err))
			logger.Printf("应用更新：%s 下载失败，换下一个源", src.Name)
			continue
		}
		shaData, err := a.downloadFile(src.ShaURL, "应用更新下载", 30*time.Second)
		if err != nil {
			reasons = append(reasons, fmt.Sprintf("%s：.sha256 下载失败（%v）", src.Name, err))
			logger.Printf("应用更新：%s 的 .sha256 下载失败，换下一个源", src.Name)
			continue
		}
		want, err := parseSha256File(shaData, assetName)
		if err != nil {
			reasons = append(reasons, fmt.Sprintf("%s：.sha256 解析失败（%v）", src.Name, err))
			logger.Printf("应用更新：%s 的 .sha256 解析失败，换下一个源", src.Name)
			continue
		}
		h := sha256.Sum256(assetBytes)
		got := hex.EncodeToString(h[:])
		if got != want {
			reasons = append(reasons, fmt.Sprintf("%s：哈希对不上（下载的安装包与该源的 .sha256 不一致）", src.Name))
			logger.Printf("应用更新：%s 哈希对不上，换下一个源", src.Name)
			continue
		}
		if err := os.MkdirAll(a.updateDir(), 0755); err != nil {
			return "", fmt.Errorf("建更新目录失败：%v", err)
		}
		if err := os.WriteFile(a.pendingExePath(), assetBytes, 0755); err != nil {
			return "", fmt.Errorf("保存新版文件失败：%v", err)
		}
		// v2.3.6：版本号校验——读待安装文件里嵌的版本号，对得上要升的版本才装；
		// 缓存里的旧包（哈希自洽但版本是旧的）会在这里被拦下，换下一个源。
		if err := verifyDownloadedVersion(a.pendingExePath(), tag); err != nil {
			_ = os.Remove(a.pendingExePath())
			reasons = append(reasons, fmt.Sprintf("%s：%v", src.Name, err))
			logger.Printf("应用更新：%s：%v，换下一个源", src.Name, err)
			continue
		}
		info, _ := json.Marshal(appUpdatePending{Version: tag, SHA256: got, Size: int64(len(assetBytes))})
		if err := os.WriteFile(a.pendingInfoPath(), info, 0600); err != nil {
			_ = os.Remove(a.pendingExePath())
			return "", fmt.Errorf("写更新记录失败：%v", err)
		}
		a.setUpdateProgress(appUpdateProgress{State: "done", Source: src.Name, Version: tag, Percent: 100, Downloaded: int64(len(assetBytes)), Total: int64(len(assetBytes)), Message: a.t("update_downloaded")})
		logger.Printf("应用更新：%s 已从 %s 下载并验过哈希与版本号（%d 字节），等用户确认替换", tag, src.Name, len(assetBytes))
		return tag, nil
	}
	// v2.3.7：第 10 项——全部源都失败时，文案里给 GitHub release 页链接
	//（用当前版本 tag 变量拼，不写死版本号），用户可手动下载安装
	msg := "下载失败（已试过全部下载源）：" + strings.Join(reasons, "；") + "。" + appUpdateManualNote(tag)
	a.setUpdateProgress(appUpdateProgress{State: "error", Version: tag, Error: msg})
	return "", fmt.Errorf("%s", msg)
}

// buildUpdaterScript 生成更新助手脚本（PowerShell）：等旧进程退出 → 备份旧版 →
// 替换 → 重启 → 5 秒后还活着算成功；新版起不来就回滚旧版。失败原因写进结果文件，
// 程序下次启动时读出来显示在界面上，不静默失败。
func buildUpdaterScript() string {
	return `# JCGo 应用更新助手：等旧进程退出 → 备份旧版 → 替换 → 重启 → 验证 → 失败回滚
param([int]$AppPid, [string]$ExePath, [string]$NewPath, [string]$BackupPath, [string]$ResultPath)
function Write-Result([string]$text) {
  try { Set-Content -Path $ResultPath -Value $text -Encoding UTF8 } catch {}
}
try {
  $p = Get-Process -Id $AppPid -ErrorAction SilentlyContinue
  if ($p) {
    Wait-Process -Id $AppPid -Timeout 30 -ErrorAction SilentlyContinue
    $p = Get-Process -Id $AppPid -ErrorAction SilentlyContinue
  }
  if ($p) { Write-Result "失败：旧程序 30 秒还没退出，已取消更新"; exit 1 }
  if (-not (Test-Path -LiteralPath $NewPath)) { Write-Result "失败：找不到下载好的新版文件"; exit 1 }
  if (Test-Path -LiteralPath $BackupPath) { Remove-Item -LiteralPath $BackupPath -Force -ErrorAction SilentlyContinue }
  Move-Item -LiteralPath $ExePath -Destination $BackupPath -Force
  try {
    Move-Item -LiteralPath $NewPath -Destination $ExePath -Force
  } catch {
    Move-Item -LiteralPath $BackupPath -Destination $ExePath -Force -ErrorAction SilentlyContinue
    Write-Result "失败：替换文件失败，已恢复旧版。请用管理员身份运行或手动替换。"
    exit 1
  }
  $proc = $null
  try {
    $proc = Start-Process -FilePath $ExePath -PassThru -ErrorAction Stop
  } catch {
    Move-Item -LiteralPath $ExePath -Destination ($ExePath + ".failed") -Force -ErrorAction SilentlyContinue
    Move-Item -LiteralPath $BackupPath -Destination $ExePath -Force -ErrorAction SilentlyContinue
    Start-Process -FilePath $ExePath -ErrorAction SilentlyContinue
    Write-Result "失败：新版启动失败，已回滚到旧版"
    exit 1
  }
  Start-Sleep -Seconds 5
  $proc.Refresh()
  if ($proc.HasExited) {
    Move-Item -LiteralPath $ExePath -Destination ($ExePath + ".failed") -Force -ErrorAction SilentlyContinue
    Move-Item -LiteralPath $BackupPath -Destination $ExePath -Force -ErrorAction SilentlyContinue
    Start-Process -FilePath $ExePath -ErrorAction SilentlyContinue
    Write-Result "失败：新版启动后很快退出了，已回滚到旧版"
    exit 1
  }
  Write-Result "成功"
} catch {
  Write-Result ("失败：" + $_.Exception.Message)
  exit 1
}
`
}

// applyAppUpdate 用助手脚本替换 exe 并重启（只在 Windows 上做；
// 替换前再验一次待安装文件的哈希；返回新版 tag）
func (a *App) applyAppUpdate() (string, error) {
	if runtime.GOOS != "windows" {
		return "", fmt.Errorf("应用内更新替换仅支持 Windows（当前是 Linux 构建）")
	}
	pending, err := a.readPendingInfo()
	if err != nil {
		return "", fmt.Errorf("还没有下载好的新版，请先点下载更新")
	}
	newBytes, err := os.ReadFile(a.pendingExePath())
	if err != nil {
		return "", fmt.Errorf("找不到下载好的新版文件，请重新下载")
	}
	h := sha256.Sum256(newBytes)
	if hex.EncodeToString(h[:]) != pending.SHA256 {
		_ = os.Remove(a.pendingExePath())
		_ = os.Remove(a.pendingInfoPath())
		return "", fmt.Errorf("待安装文件哈希对不上，已删除，请重新下载")
	}
	exePath, err := os.Executable()
	if err != nil {
		return "", fmt.Errorf("取自身路径失败：%v", err)
	}
	if err := os.MkdirAll(a.updateDir(), 0755); err != nil {
		return "", fmt.Errorf("建更新目录失败：%v", err)
	}
	if err := os.WriteFile(a.updaterScriptPath(), []byte(buildUpdaterScript()), 0644); err != nil {
		return "", fmt.Errorf("写更新助手脚本失败：%v", err)
	}
	backupPath := exePath + ".bak"
	pid := os.Getpid()
	cmd := exec.Command("powershell", "-WindowStyle", "Hidden", "-ExecutionPolicy", "Bypass",
		"-File", a.updaterScriptPath(),
		"-AppPid", fmt.Sprint(pid),
		"-ExePath", exePath,
		"-NewPath", a.pendingExePath(),
		"-BackupPath", backupPath,
		"-ResultPath", a.updateResultPath())
	if err := cmd.Start(); err != nil {
		return "", fmt.Errorf("启动更新助手失败：%v", err)
	}
	logger.Printf("应用更新：助手已启动，正在替换为 %s，程序即将退出重启", pending.Version)
	return pending.Version, nil
}

func apiAppUpdate(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		latest, avail, err := app.checkAppUpdate()
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "检查失败：" + err.Error()})
			return
		}
		writeJSON(w, map[string]interface{}{
			"ok": true, "current": "v" + appVersion, "latest": latest,
			"update_available": avail,
			"checked_at":       formatTime(app.state.AppUpdateCheckedAt),
		})
		return
	}
	var req struct {
		Action string `json:"action"` // download | apply
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	switch req.Action {
	case "download":
		version, err := app.doAppUpdateDownload()
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		// v2.3.7：第 10 项——下好后提示“点一下安装”，并给 release 页链接备用
		writeJSON(w, map[string]interface{}{"ok": true, "version": version, "message": app.t("update_downloaded"), "release_url": appUpdateReleaseURL(version)})
	case "apply":
		version, err := app.applyAppUpdate()
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error(), "release_url": appUpdateReleaseURL(app.state.AppUpdateLatest)})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true, "version": version, "restarting": true})
		// 助手已启动，等它接手后退出本进程（先关代理、恢复系统代理）
		go func() {
			time.Sleep(500 * time.Millisecond)
			app.powerOff()
			os.Exit(0)
		}()
	default:
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
	}
}
