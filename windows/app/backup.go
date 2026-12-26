// backup.go：配置一键备份（v2.3.1）。
//
// 设置 + 订阅 + 收藏节点 + 自定义规则 + 应用分流打包成一个文件（.jcgo 格式，就是个 JSON），
// 一键导出、一键恢复。导出文件里订阅链接的账号密码不写明文：整包配置用 AES-256-GCM
// 加密，密钥是本机随机生成的 backup.key（只存本机 0600，不进备份文件）。
// 恢复前先校验文件完整（sha256 + GCM 标签验真），坏文件不恢复、提示用户。
package main

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// backupPayload：备份包里的配置（整包加密，文件里看不到明文）。
type backupPayload struct {
	Settings      AppState     `json:"settings"`
	Subscriptions []SubEntry   `json:"subscriptions"`
	Favorites     []string     `json:"favorites"`
	CustomRules   []CustomRule `json:"custom_rules"`
	AppRoutes     []AppRoute   `json:"app_routes"`
}

// backupFile：.jcgo 文件本身（JSON）。
type backupFile struct {
	Format     string `json:"format"`  // "jcgo-backup"
	Version    int    `json:"version"` // 1
	ExportedAt int64  `json:"exported_at"`
	SHA256     string `json:"sha256"` // data（密文）的 sha256
	Nonce      string `json:"nonce"`  // base64
	Data       string `json:"data"`   // base64 密文
}

func (a *App) backupKeyPath() string { return filepath.Join(a.dataDir, "backup.key") }

// backupKey：本机备份密钥（32 字节随机，0600 存本机；读不到就生成一把）。
func (a *App) backupKey() ([]byte, error) {
	if b, err := os.ReadFile(a.backupKeyPath()); err == nil && len(b) == 32 {
		return b, nil
	}
	key := make([]byte, 32)
	if _, err := rand.Read(key); err != nil {
		return nil, err
	}
	if err := os.WriteFile(a.backupKeyPath(), key, 0600); err != nil {
		return nil, err
	}
	return key, nil
}

// exportBackupBytes：导出备份文件字节（调用方负责写盘/发给浏览器下载）。
func (a *App) exportBackupBytes() ([]byte, error) {
	key, err := a.backupKey()
	if err != nil {
		return nil, err
	}
	a.mu.Lock()
	payload := backupPayload{
		Settings:      a.state,
		Subscriptions: a.state.Subscriptions,
		Favorites:     a.state.Favorites,
		CustomRules:   a.state.CustomRules,
		AppRoutes:     a.state.AppRoutes,
	}
	a.mu.Unlock()
	plain, err := json.Marshal(payload)
	if err != nil {
		return nil, err
	}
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
	sum := sha256.Sum256(sealed)
	f := backupFile{
		Format: "jcgo-backup", Version: 1, ExportedAt: time.Now().Unix(),
		SHA256: hex.EncodeToString(sum[:]),
		Nonce:  base64.StdEncoding.EncodeToString(nonce),
		Data:   base64.StdEncoding.EncodeToString(sealed),
	}
	return json.MarshalIndent(f, "", "  ")
}

// decodeBackupFile：解开并校验备份文件（纯解码部分，可单独测试）。
// 校验顺序：JSON 结构 → 格式/版本 → sha256 → GCM 解密（标签验真）→ 内容解析 → 订阅链接格式。
func decodeBackupFile(data []byte, key []byte) (backupPayload, error) {
	var payload backupPayload
	var f backupFile
	if err := json.Unmarshal(data, &f); err != nil {
		return payload, fmt.Errorf("备份文件不是有效的 .jcgo 文件")
	}
	if f.Format != "jcgo-backup" || f.Version != 1 {
		return payload, fmt.Errorf("备份文件格式不对（不是 JCGo v1 备份）")
	}
	sealed, err := base64.StdEncoding.DecodeString(f.Data)
	if err != nil {
		return payload, fmt.Errorf("备份文件损坏：数据解码失败")
	}
	sum := sha256.Sum256(sealed)
	if hex.EncodeToString(sum[:]) != f.SHA256 {
		return payload, fmt.Errorf("备份文件损坏：校验和不对")
	}
	nonce, err := base64.StdEncoding.DecodeString(f.Nonce)
	if err != nil {
		return payload, fmt.Errorf("备份文件损坏：解密参数不对")
	}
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
		return payload, fmt.Errorf("备份文件损坏或密钥不对：解密失败")
	}
	if err := json.Unmarshal(plain, &payload); err != nil {
		return payload, fmt.Errorf("备份文件损坏：内容解析失败")
	}
	for _, s := range payload.Subscriptions {
		if s.URL == "" {
			return payload, fmt.Errorf("备份文件损坏：有订阅没有链接")
		}
		if s.URL == scannedSubURL {
			continue // 扫码订阅是本地文件，不是远程链接，不用验 URL（v2.3.2）
		}
		if err := validSubscriptionURL(s.URL); err != nil {
			return payload, fmt.Errorf("备份文件里的订阅链接不对：%v", err)
		}
	}
	return payload, nil
}

// importBackupBytes：恢复备份（先校验，坏文件不恢复；恢复后按订阅重新拉配置并重启核心）。
func (a *App) importBackupBytes(data []byte) error {
	key, err := a.backupKey()
	if err != nil {
		return err
	}
	payload, err := decodeBackupFile(data, key)
	if err != nil {
		return err
	}
	a.mu.Lock()
	a.state = payload.Settings
	a.state.Subscriptions = payload.Subscriptions
	a.state.Favorites = payload.Favorites
	a.state.CustomRules = payload.CustomRules
	a.state.AppRoutes = payload.AppRoutes
	a.mu.Unlock()
	a.saveState()
	// 订阅变了：按恢复后的订阅重新拉配置（和导入订阅同一套路）
	if a.state.Aggregated {
		_, _, err := a.applyAggregated()
		return err
	}
	if a.state.SubscriptionURL != "" {
		wasRunning := a.running
		if wasRunning {
			a.powerOff()
		}
		if err := a.applySubscription(a.state.SubscriptionURL); err != nil {
			return fmt.Errorf("备份已恢复，但订阅重新拉取失败：%v", err)
		}
		if wasRunning {
			if _, err := a.powerOnWithFallback(); err != nil {
				return fmt.Errorf("备份已恢复，但代理启动失败：%v", err)
			}
		}
		return nil
	}
	return a.rewriteAndRestart()
}

func apiBackupExport(w http.ResponseWriter, r *http.Request) {
	data, err := app.exportBackupBytes()
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	name := "jcgo-backup-" + time.Now().Format("20060102-1504") + ".jcgo"
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Content-Disposition", `attachment; filename="`+name+`"`)
	w.Header().Set("Content-Length", fmt.Sprintf("%d", len(data)))
	_, _ = w.Write(data)
}

func apiBackupImport(w http.ResponseWriter, r *http.Request) {
	// 两种传法都认：浏览器 FormData 文件上传，或 JSON {"file": "文件内容"}（界面用后者）。
	ct := r.Header.Get("Content-Type")
	var data []byte
	if strings.HasPrefix(ct, "multipart/form-data") {
		if err := r.ParseMultipartForm(10 << 20); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "备份文件太大了（最多 10MB）"})
			return
		}
		f, _, err := r.FormFile("file")
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "没有收到备份文件"})
			return
		}
		defer f.Close()
		data, err = io.ReadAll(io.LimitReader(f, 10<<20))
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "读取备份文件失败"})
			return
		}
	} else {
		var req struct {
			File string `json:"file"`
		}
		body, err := io.ReadAll(io.LimitReader(r.Body, 10<<20))
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "读取备份文件失败"})
			return
		}
		if err := json.Unmarshal(body, &req); err != nil || req.File == "" {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "没有收到备份文件"})
			return
		}
		data = []byte(req.File)
	}
	if err := app.importBackupBytes(data); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true})
}
