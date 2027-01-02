// ================= v2.3.7：FlClash 借鉴落地（Windows 端） =================
//
// 第 1 项“核心接法”——风险评估（先写结论，再写代码）：
//   FlClash 是 Rust 核心 + 薄壳，配置以字符串进、事件回调出，UI 与核心之间
//   是一套 JSON-RPC 方法表。JCGo Windows 的核心是 mihomo 二进制，是独立进
//   程，只能通过 external-controller HTTP + 配置文件驱动，没法像 FlClash
//   那样把配置字符串直接传进进程内核心。把“Go 直调 + HTTP 控制器”全量重
//   构成“配置字符串 + 回调”等于换核心（例如改用 sing-box 库或 Concord），
//   超出一个小版本的范围，且会动到已验证的开关/测速/分流全链路，风险大于收益。
//   所以 v2.3.7 的做法是：在现有 HTTP 控制器之上搭一层结构化 RPC
//   （apiRPC，方法表按 FlClash 分类：core/config/proxy/delay/convert/
//   provider/rule/geo/traffic/dns/log/engine/tun），新功能统一走这层调，
//   旧调用点保持不动、逐步迁移。哪些方法只是“已注册、核心侧无对应接口”
//   会在方法表里如实标注，不编造。
//   TODO（给 Tailscale/MITM 那边留的钩子）：mesh.* / mitm.* 方法目前不在
//   表里，等那边核心侧有接口再接进来，不要现在硬编。
package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"runtime/debug"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"gopkg.in/yaml.v3"

	"miniclash/coreapi"
)

// ================= 多语言（v2.3.7） =================
//
// 支持四种语言：中文、英文、日语、西班牙语。默认行为：跟随系统语言。
// 系统是中文 → 中文；英文 → 英文；日文 → 日语；西班牙文 → 西班牙语；
// 系统是其他语言（德文等）→ 默认中文。设置里可手动指定
// （跟随系统 / 中文 / 英文 / 日语 / 西班牙语五档），手动选了就按手动的
// 来、持久化保存，下次打开还是那个。界面默认仍是中文（系统语言读不到时也是中文）。
//
// 跟随系统的实现方式：
//   - Windows：读 GetUserDefaultUILanguage（用户界面语言），取主语言 ID：
//     0x09（英文）→ 英文，0x04（中文）→ 中文，0x11（日文）→ 日语，
//     0x0a（西班牙文）→ 西班牙语，其他 → 中文。见 v237_syslang_windows.go。
//   - 沙箱/Linux 测试：读 LANG / LC_ALL / LANGUAGE 环境变量前缀
//     （en* → 英文，zh* → 中文，ja* → 日语，es* → 西班牙语，
//     其他 → 中文）。见 v237_syslang_other.go。
//     沙箱里测跟随系统就是改 LANG 再启动，例如 LANG=en_US.UTF-8。
//   - 测试方法：单测 TestSystemLanguageMapping 覆盖映射表；
//     e2e 里 LANG=ja_JP.UTF-8 / LANG=es_ES.UTF-8 启动一次，
//     /api/i18n 应返回对应语言包；再把语言设回 system 后重启、
//     LANG=zh_CN.UTF-8，应返回中文包。
//   - 语言包位置：四套翻译表都在 app/v237.go 的 langPack 里
//     （zh / en / ja / es 四个 map），界面经 /api/i18n 取包、
//     data-i18n 属性应用；Go 侧经 App.t(key) 取当前语言文案。

// normalizeLanguage：非法值回落到跟随系统。
func normalizeLanguage(v string) string {
	switch strings.ToLower(strings.TrimSpace(v)) {
	case "zh", "en", "ja", "es", "system", "":
		if v == "" {
			return "system"
		}
		return strings.ToLower(strings.TrimSpace(v))
	default:
		return "system"
	}
}

// mapSystemLanguage：系统语言标识 → 界面语言（"en"/"zh"/"ja"/"es"）。
// langID 是 Windows 主语言 ID（0x09 英文、0x04 中文、0x11 日文、0x0a 西班牙文）；
// tag 是语言标记/环境变量前缀（如 "en-US"、"zh_CN"、"ja_JP"、"es_ES"）。
// 不是这四种的一律回落中文。
func mapSystemLanguage(langID uint16, tag string) string {
	if langID != 0 {
		switch langID & 0x3ff {
		case 0x09:
			return "en"
		case 0x04:
			return "zh"
		case 0x11:
			return "ja"
		case 0x0a:
			return "es"
		default:
			return "zh"
		}
	}
	t := strings.ToLower(strings.TrimSpace(tag))
	t = strings.ReplaceAll(t, "_", "-")
	if strings.HasPrefix(t, "en") {
		return "en"
	}
	if strings.HasPrefix(t, "zh") {
		return "zh"
	}
	if strings.HasPrefix(t, "ja") {
		return "ja"
	}
	if strings.HasPrefix(t, "es") {
		return "es"
	}
	return "zh"
}

// effectiveLanguageLocked：根据已读出的设置算生效语言（调用方已持
// app.mu 时用，不加锁；apiSettings GET 就是这么调的——它持锁回显，
// 再调会加锁的 effectiveLanguage() 会自锁死循环，v2.3.7 曾因此挂住
// 全量单测，特此留注）。
func effectiveLanguageLocked(setting string) string {
	switch normalizeLanguage(setting) {
	case "zh", "en", "ja", "es":
		return normalizeLanguage(setting)
	default:
		return detectSystemLanguage()
	}
}

// effectiveLanguage：当前生效的界面语言（读 state.Language）。
func (a *App) effectiveLanguage() string {
	a.mu.Lock()
	setting := a.state.Language
	a.mu.Unlock()
	return effectiveLanguageLocked(setting)
}

// langPack：界面字符串语言包（中文默认 + 英文）。
// 只包“界面与通知里给用户看的字”：深色模式、音效、通知、报错、
// 新功能文案。硬编码中文迁移到这里，界面用 data-i18n / /api/i18n 取。
var langPack = map[string]map[string]string{
	"zh": {
		"app_name":                  "JCGo",
		"proxy_on":                  "代理已开启",
		"proxy_off":                 "代理已关闭",
		"nodes":                     "节点",
		"traffic":                   "流量",
		"settings":                  "设置",
		"dark_mode":                 "深色模式",
		"dark_mode_light":           "浅色",
		"dark_mode_dark":            "深色",
		"dark_mode_system":          "跟随系统",
		"sound":                     "音效",
		"sound_on":                  "开关音效",
		"notifications":             "通知",
		"language":                  "语言",
		"language_system":           "跟随系统",
		"language_zh":               "中文",
		"language_en":               "英文",
		"language_ja":               "日语",
		"language_es":               "西班牙语",
		"save":                     "保存设置",
		"language_hint":            "默认跟随系统语言（中文/英文/日语/西班牙语，其他语言默认显示中文）；手动选了就按手动的来，下次打开还是这个。",
		"error":                     "出错了",
		"save_failed":               "保存失败",
		"proxy_not_on":              "代理未开启",
		"update_downloaded":         "更新已下载完成，点一下安装",
		"update_install_failed":     "安装失败，请去 GitHub release 页手动下载安装",
		"update_all_sources_failed": "下载失败，已试过全部下载源",
		"delay_queue":               "测速队列",
		"delay_phase_queued":        "排队中",
		"delay_phase_running":       "测速中",
		"delay_phase_done":          "已完成",
		"delay_phase_cancelled":     "已取消",
		"delay_cancelled":           "测速已取消",
		"mem_watchdog_warn":         "内存占用偏高，已自动清理缓存，流量不受影响",
		"mem_watchdog_action":       "内存占用过高，已自动清理缓存并释放内存，代理不断流",
		"geo_auto_updated":          "地理数据库已自动更新",
		"config_ignored_key":        "核心不认识这个键，已忽略，不影响使用",
		"convert_failed":            "转换失败",
		"rpc_unknown_method":        "未知的方法",
		"rpc_not_supported":         "核心不支持这个操作",
		"egress_unknown":            "出口归属未知",
		"settings_saved":            "设置已保存",
		"speed_test":                "测速",
		"tap_to_install":            "点一下安装",
		"err_param": "参数错误",
		"err_missing_node_name": "缺少节点名",
		"err_missing_content": "缺少订阅内容",
		"err_missing_proxies": "缺少 proxies",
		"err_proxies_format": "proxies 格式不对",
		"err_missing_links": "缺少链接内容",
		"err_missing_type": "缺少 type",
		"err_missing_server": "缺少服务器地址",
		"err_missing_port": "缺少端口",
		"err_missing_uuid": "缺少 uuid",
		"err_missing_password": "缺少密码",
		"err_missing_cipher": "缺少加密方式",
		"err_http_no_auth": "http 节点没有账号密码，编不出来",
		"err_unsupported_encode": "不支持的协议，编不出来：%s",
		"node_unnamed": "未命名节点",
		"err_all_encode_failed": "全部节点都编不出来：%s",
		"err_bad_yaml": "订阅不是有效的 YAML",
		"err_no_decode_content": "没有可解码的内容",
		"err_decode_failed": "订阅解析失败：%s",
		"err_no_nodes_in_links": "链接列表里没有可用的节点",
		"node_default": "节点-%d",
		"key_ignored": "键 %s：核心不认识，已忽略，不影响使用",
		"err_action_convert": "action 只能是 subscription、encode 或 decode",
		"err_action_delay": "action 只能是 enqueue、cancel 或 cancel_all",
		"err_delay_not_found": "找不到这项测速",
		"mem_watchdog_warn_title": "内存占用偏高",
		"mem_watchdog_action_title": "内存占用过高",
		"err_egress_all_failed": "全部 6 个归属源都查不到",
		"err_egress_parse": "%s 返回内容解析失败",
		"mitm_title": "MITM 抓包与重写",
		"mitm_enable": "MITM 总开关",
		"mitm_status": "状态",
		"mitm_no_ca": "还没生成 CA",
		"mitm_ca_ready": "CA 已生成",
		"mitm_generate_ca": "生成 CA",
		"mitm_delete_ca": "删除 CA",
		"mitm_install_ca": "安装 CA",
		"mitm_installed_confirm": "我已按指纹核对并安装 CA",
		"mitm_fingerprint": "CA 指纹",
		"mitm_modules": "模块",
		"flows_title": "抓包",
		"flows_hint": "只看不改：实时查看本机 HTTP/HTTPS、SSE、WebSocket 流量（只记方法、域名、状态码、大小、耗时，不记查询串与正文）。MITM 默认关闭，只抓本机自己的流量。",
		"flows_empty": "暂无流量",
		"flows_clear": "清空",
		"flows_refresh": "刷新",
		"flows_ca_qr": "扫码装 CA（局域网设备）",
		"mitm_add_module": "导入模块",
		"mitm_running": "MITM 代理运行中",
		"mitm_stopped": "MITM 未运行",
		"mitm_tun_note": "TUN 模式下 MITM 代理收不到流量，需在规则里加 MITM 出站才生效",
		"mitm_install_hint": "双击证书文件按向导安装，或在命令行运行 certutil 命令；安装时核对指纹，程序不会静默装根证书",
		"err_unknown_action": "未知的操作",
		"mesh_title": "组网（Tailscale）",
		"mesh_status": "组网状态",
		"mesh_helper_missing": "helper 还没下载",
		"mesh_helper_ready": "helper 已就绪",
		"mesh_download_helper": "下载 helper",
		"mesh_login": "登录",
		"mesh_logout": "登出",
		"mesh_auth_key": "auth key",
		"mesh_auth_key_hint": "去 Tailscale 后台生成一个 auth key 粘贴进来（建议临时 key）；只放内存，不存盘",
		"mesh_hostname": "主机名",
		"mesh_ephemeral": "临时节点（退出即注销）",
		"mesh_exit_node": "出口节点",
		"mesh_ping": "测延迟",
		"mesh_not_started": "未启动",
		"mesh_need_login": "需要登录",
		"mesh_connected": "已连接",
	},
	"en": {
		"app_name":                  "JCGo",
		"proxy_on":                  "Proxy is on",
		"proxy_off":                 "Proxy is off",
		"nodes":                     "Nodes",
		"traffic":                   "Traffic",
		"settings":                  "Settings",
		"dark_mode":                 "Dark mode",
		"dark_mode_light":           "Light",
		"dark_mode_dark":            "Dark",
		"dark_mode_system":          "Follow system",
		"sound":                     "Sound",
		"sound_on":                  "Power on/off sound",
		"notifications":             "Notifications",
		"language":                  "Language",
		"language_system":           "Follow system",
		"language_zh":               "Chinese",
		"language_en":               "English",
		"language_ja":               "Japanese",
		"language_es":               "Spanish",
		"save":                     "Save settings",
		"language_hint":            "Follows the system language by default (Chinese/English/Japanese/Spanish; other languages fall back to Chinese). A manual choice is remembered.",
		"error":                     "Something went wrong",
		"save_failed":               "Failed to save",
		"proxy_not_on":              "Proxy is not on",
		"update_downloaded":         "Update downloaded. Tap to install.",
		"update_install_failed":     "Install failed. Please download it manually from the GitHub releases page.",
		"update_all_sources_failed": "Download failed. All sources were tried.",
		"delay_queue":               "Speed test queue",
		"delay_phase_queued":        "Queued",
		"delay_phase_running":       "Testing",
		"delay_phase_done":          "Done",
		"delay_phase_cancelled":     "Cancelled",
		"delay_cancelled":           "Speed test cancelled",
		"mem_watchdog_warn":         "Memory usage is high. Cache was cleared automatically; your traffic is unaffected.",
		"mem_watchdog_action":       "Memory usage is too high. Cache was cleared and memory was freed automatically; the proxy stays connected.",
		"geo_auto_updated":          "Geo database updated automatically",
		"config_ignored_key":        "The core does not recognize this key. It was ignored and does not affect use.",
		"convert_failed":            "Conversion failed",
		"rpc_unknown_method":        "Unknown method",
		"rpc_not_supported":         "The core does not support this operation",
		"egress_unknown":            "Egress location unknown",
		"settings_saved":            "Settings saved",
		"speed_test":                "Speed test",
		"tap_to_install":            "Tap to install",
		"err_param": "Invalid parameters",
		"err_missing_node_name": "Missing node name",
		"err_missing_content": "Missing subscription content",
		"err_missing_proxies": "Missing proxies",
		"err_proxies_format": "Invalid proxies format",
		"err_missing_links": "Missing link content",
		"err_missing_type": "Missing type",
		"err_missing_server": "Missing server address",
		"err_missing_port": "Missing port",
		"err_missing_uuid": "Missing UUID",
		"err_missing_password": "Missing password",
		"err_missing_cipher": "Missing cipher",
		"err_http_no_auth": "HTTP node has no username/password, cannot encode",
		"err_unsupported_encode": "Unsupported protocol, cannot encode: %s",
		"node_unnamed": "Unnamed node",
		"err_all_encode_failed": "All nodes failed to encode: %s",
		"err_bad_yaml": "Subscription is not valid YAML",
		"err_no_decode_content": "Nothing to decode",
		"err_decode_failed": "Subscription parse failed: %s",
		"err_no_nodes_in_links": "No usable nodes in the link list",
		"node_default": "Node %d",
		"key_ignored": "Key %s: not recognized by the core, ignored, safe to use",
		"err_action_convert": "action must be subscription, encode or decode",
		"err_action_delay": "action must be enqueue, cancel or cancel_all",
		"err_delay_not_found": "Delay test not found",
		"mem_watchdog_warn_title": "High memory usage",
		"mem_watchdog_action_title": "Memory usage too high",
		"err_egress_all_failed": "All 6 geo sources failed",
		"err_egress_parse": "Failed to parse response from %s",
		"mitm_title": "MITM capture & rewrite",
		"mitm_enable": "MITM master switch",
		"mitm_status": "Status",
		"mitm_no_ca": "No CA generated yet",
		"mitm_ca_ready": "CA generated",
		"mitm_generate_ca": "Generate CA",
		"mitm_delete_ca": "Delete CA",
		"mitm_install_ca": "Install CA",
		"mitm_installed_confirm": "I have checked the fingerprint and installed the CA",
		"mitm_fingerprint": "CA fingerprint",
		"mitm_modules": "Modules",
		"flows_title": "Capture",
		"flows_hint": "View-only: live HTTP/HTTPS, SSE and WebSocket traffic on this device (method, host, status, size and duration only \u2014 no query strings or bodies). MITM is off by default and only captures this device\u2019s own traffic.",
		"flows_empty": "No traffic yet",
		"flows_clear": "Clear",
		"flows_refresh": "Refresh",
		"flows_ca_qr": "Scan to install CA (LAN device)",
		"mitm_add_module": "Import module",
		"mitm_running": "MITM proxy is running",
		"mitm_stopped": "MITM is not running",
		"mitm_tun_note": "In TUN mode the MITM proxy receives no traffic; add a MITM outbound in the rules to make it work",
		"mitm_install_hint": "Double-click the certificate file and follow the wizard, or run the certutil command; check the fingerprint when installing. The app never installs a root certificate silently.",
		"err_unknown_action": "Unknown action",
		"mesh_title": "Mesh (Tailscale)",
		"mesh_status": "Mesh status",
		"mesh_helper_missing": "Helper not downloaded yet",
		"mesh_helper_ready": "Helper ready",
		"mesh_download_helper": "Download helper",
		"mesh_login": "Log in",
		"mesh_logout": "Log out",
		"mesh_auth_key": "auth key",
		"mesh_auth_key_hint": "Generate an auth key in the Tailscale admin panel and paste it here (an ephemeral key is recommended). It stays in memory only and is never saved to disk.",
		"mesh_hostname": "Hostname",
		"mesh_ephemeral": "Ephemeral node (removed on exit)",
		"mesh_exit_node": "Exit node",
		"mesh_ping": "Ping",
		"mesh_not_started": "Not started",
		"mesh_need_login": "Login required",
		"mesh_connected": "Connected",
	},
	"ja": {
		"app_name":                  "JCGo",
		"proxy_on":                  "プロキシがオンです",
		"proxy_off":                 "プロキシがオフです",
		"nodes":                     "ノード",
		"traffic":                   "トラフィック",
		"settings":                  "設定",
		"dark_mode":                 "ダークモード",
		"dark_mode_light":           "ライト",
		"dark_mode_dark":            "ダーク",
		"dark_mode_system":          "システムに従う",
		"sound":                     "サウンド",
		"sound_on":                  "電源オン/オフ音",
		"notifications":             "通知",
		"language":                  "言語",
		"language_system":           "システムに従う",
		"language_zh":               "中国語",
		"language_en":               "英語",
		"language_ja":               "日本語",
		"language_es":               "スペイン語",
		"save":                     "設定を保存",
		"language_hint":            "既定ではシステム言語に従います（中国語/英語/日本語/スペイン語、それ以外は中国語）。手動で選んだ言語が記憶されます。",
		"error":                     "エラーが発生しました",
		"save_failed":               "保存に失敗しました",
		"proxy_not_on":              "プロキシがオンになっていません",
		"update_downloaded":         "アップデートをダウンロードしました。タップしてインストールしてください。",
		"update_install_failed":     "インストールに失敗しました。GitHubのリリースページから手動でダウンロードしてください。",
		"update_all_sources_failed": "ダウンロードに失敗しました。すべてのソースを試しました。",
		"delay_queue":               "速度テストのキュー",
		"delay_phase_queued":        "待機中",
		"delay_phase_running":       "テスト中",
		"delay_phase_done":          "完了",
		"delay_phase_cancelled":     "キャンセル済み",
		"delay_cancelled":           "速度テストをキャンセルしました",
		"mem_watchdog_warn":         "メモリ使用量が多めです。キャッシュを自動でクリアしました。通信には影響ありません。",
		"mem_watchdog_action":       "メモリ使用量が多すぎます。キャッシュをクリアしてメモリを解放しました。プロキシは接続したままです。",
		"geo_auto_updated":          "地理データベースを自動更新しました",
		"config_ignored_key":        "このキーはコアが認識しません。無視されましたが、使用には影響ありません。",
		"convert_failed":            "変換に失敗しました",
		"rpc_unknown_method":        "不明なメソッドです",
		"rpc_not_supported":         "この操作はコアがサポートしていません",
		"egress_unknown":            "出口の所在地は不明です",
		"settings_saved":            "設定を保存しました",
		"speed_test":                "速度テスト",
		"tap_to_install":            "タップしてインストール",
		"err_param": "パラメータが正しくありません",
		"err_missing_node_name": "ノード名がありません",
		"err_missing_content": "サブスクリプション内容がありません",
		"err_missing_proxies": "proxies がありません",
		"err_proxies_format": "proxies の形式が正しくありません",
		"err_missing_links": "リンク内容がありません",
		"err_missing_type": "type がありません",
		"err_missing_server": "サーバーアドレスがありません",
		"err_missing_port": "ポートがありません",
		"err_missing_uuid": "UUID がありません",
		"err_missing_password": "パスワードがありません",
		"err_missing_cipher": "暗号化方式がありません",
		"err_http_no_auth": "HTTP ノードにユーザー名とパスワードがないため変換できません",
		"err_unsupported_encode": "サポートされていないプロトコルです、変換できません：%s",
		"node_unnamed": "名前のないノード",
		"err_all_encode_failed": "すべてのノードの変換に失敗しました：%s",
		"err_bad_yaml": "サブスクリプションは有効な YAML ではありません",
		"err_no_decode_content": "デコードする内容がありません",
		"err_decode_failed": "サブスクリプションの解析に失敗しました：%s",
		"err_no_nodes_in_links": "リンク一覧に利用可能なノードがありません",
		"node_default": "ノード%d",
		"key_ignored": "キー %s：コアが認識しないため無視しました、問題ありません",
		"err_action_convert": "action は subscription、encode、decode のいずれかです",
		"err_action_delay": "action は enqueue、cancel、cancel_all のいずれかです",
		"err_delay_not_found": "測定が見つかりません",
		"mem_watchdog_warn_title": "メモリ使用量が多めです",
		"mem_watchdog_action_title": "メモリ使用量が多すぎます",
		"err_egress_all_failed": "6 つの取得元すべて失敗しました",
		"err_egress_parse": "%s の応答の解析に失敗しました",
		"mitm_title": "MITM キャプチャと書き換え",
		"mitm_enable": "MITM メインスイッチ",
		"mitm_status": "状態",
		"mitm_no_ca": "CA はまだ生成されていません",
		"mitm_ca_ready": "CA を生成しました",
		"mitm_generate_ca": "CA を生成",
		"mitm_delete_ca": "CA を削除",
		"mitm_install_ca": "CA をインストール",
		"mitm_installed_confirm": "指紋を確認して CA をインストールしました",
		"mitm_fingerprint": "CA の指紋",
		"mitm_modules": "モジュール",
		"flows_title": "キャプチャ",
		"flows_hint": "見るだけ：この端末の HTTP/HTTPS・SSE・WebSocket トラフィックをリアルタイム表示（メソッド、ドメイン、ステータス、サイズ、所要時間のみ。クエリや本文は記録しません）。MITM は既定でオフ、この端末自身の通信のみ対象です。",
		"flows_empty": "トラフィックはまだありません",
		"flows_clear": "クリア",
		"flows_refresh": "更新",
		"flows_ca_qr": "CA をスキャンでインストール（LAN 端末）",
		"mitm_add_module": "モジュールをインポート",
		"mitm_running": "MITM プロキシが動作中です",
		"mitm_stopped": "MITM は動作していません",
		"mitm_tun_note": "TUN モードでは MITM プロキシにトラフィックが届きません。有効にするにはルールに MITM アウトバウンドを追加してください",
		"mitm_install_hint": "証明書ファイルをダブルクリックしてウィザードに従うか、certutil コマンドを実行してください。インストール時に指紋を確認してください。アプリがルート証明書を無断でインストールすることはありません。",
		"err_unknown_action": "不明な操作です",
		"mesh_title": "メッシュ（Tailscale）",
		"mesh_status": "メッシュの状態",
		"mesh_helper_missing": "ヘルパーはまだダウンロードされていません",
		"mesh_helper_ready": "ヘルパーの準備ができました",
		"mesh_download_helper": "ヘルパーをダウンロード",
		"mesh_login": "ログイン",
		"mesh_logout": "ログアウト",
		"mesh_auth_key": "auth key",
		"mesh_auth_key_hint": "Tailscale の管理画面で auth key を生成して貼り付けてください（一時的なキーがおすすめ）。メモリにのみ保持し、保存しません。",
		"mesh_hostname": "ホスト名",
		"mesh_ephemeral": "一時ノード（終了時に削除）",
		"mesh_exit_node": "出口ノード",
		"mesh_ping": "遅延を測る",
		"mesh_not_started": "未起動",
		"mesh_need_login": "ログインが必要です",
		"mesh_connected": "接続済み",
	},
	"es": {
		"app_name":                  "JCGo",
		"proxy_on":                  "El proxy está activado",
		"proxy_off":                 "El proxy está desactivado",
		"nodes":                     "Nodos",
		"traffic":                   "Tráfico",
		"settings":                  "Ajustes",
		"dark_mode":                 "Modo oscuro",
		"dark_mode_light":           "Claro",
		"dark_mode_dark":            "Oscuro",
		"dark_mode_system":          "Seguir el sistema",
		"sound":                     "Sonido",
		"sound_on":                  "Sonido de encendido/apagado",
		"notifications":             "Notificaciones",
		"language":                  "Idioma",
		"language_system":           "Seguir el sistema",
		"language_zh":               "Chino",
		"language_en":               "Inglés",
		"language_ja":               "Japonés",
		"language_es":               "Español",
		"save":                     "Guardar ajustes",
		"language_hint":            "Sigue el idioma del sistema por defecto (chino/inglés/japonés/español; otros idiomas usan chino). La elección manual se recuerda.",
		"error":                     "Se produjo un error",
		"save_failed":               "No se pudo guardar",
		"proxy_not_on":              "El proxy no está activado",
		"update_downloaded":         "Actualización descargada. Toca para instalar.",
		"update_install_failed":     "La instalación falló. Descárgala manualmente desde la página de releases de GitHub.",
		"update_all_sources_failed": "La descarga falló. Se probaron todas las fuentes.",
		"delay_queue":               "Cola de pruebas de velocidad",
		"delay_phase_queued":        "En cola",
		"delay_phase_running":       "Probando",
		"delay_phase_done":          "Completado",
		"delay_phase_cancelled":     "Cancelado",
		"delay_cancelled":           "Prueba de velocidad cancelada",
		"mem_watchdog_warn":         "El uso de memoria es alto. La caché se limpió automáticamente; tu tráfico no se ve afectado.",
		"mem_watchdog_action":       "El uso de memoria es demasiado alto. La caché se limpió y se liberó memoria automáticamente; el proxy sigue conectado.",
		"geo_auto_updated":          "Base de datos geográfica actualizada automáticamente",
		"config_ignored_key":        "El núcleo no reconoce esta clave. Se ignoró y no afecta el uso.",
		"convert_failed":            "La conversión falló",
		"rpc_unknown_method":        "Método desconocido",
		"rpc_not_supported":         "El núcleo no admite esta operación",
		"egress_unknown":            "Ubicación de salida desconocida",
		"settings_saved":            "Ajustes guardados",
		"speed_test":                "Prueba de velocidad",
		"tap_to_install":            "Toca para instalar",
		"err_param": "Parámetros no válidos",
		"err_missing_node_name": "Falta el nombre del nodo",
		"err_missing_content": "Falta el contenido de la suscripción",
		"err_missing_proxies": "Faltan los proxies",
		"err_proxies_format": "Formato de proxies no válido",
		"err_missing_links": "Falta el contenido del enlace",
		"err_missing_type": "Falta el tipo",
		"err_missing_server": "Falta la dirección del servidor",
		"err_missing_port": "Falta el puerto",
		"err_missing_uuid": "Falta el UUID",
		"err_missing_password": "Falta la contraseña",
		"err_missing_cipher": "Falta el método de cifrado",
		"err_http_no_auth": "El nodo HTTP no tiene usuario ni contraseña, no se puede codificar",
		"err_unsupported_encode": "Protocolo no compatible, no se puede codificar: %s",
		"node_unnamed": "Nodo sin nombre",
		"err_all_encode_failed": "No se pudo codificar ningún nodo: %s",
		"err_bad_yaml": "La suscripción no es YAML válido",
		"err_no_decode_content": "No hay contenido para decodificar",
		"err_decode_failed": "Error al analizar la suscripción: %s",
		"err_no_nodes_in_links": "No hay nodos utilizables en la lista de enlaces",
		"node_default": "Nodo %d",
		"key_ignored": "Clave %s: el núcleo no la reconoce, se ignoró, no afecta el uso",
		"err_action_convert": "action debe ser subscription, encode o decode",
		"err_action_delay": "action debe ser enqueue, cancel o cancel_all",
		"err_delay_not_found": "Prueba de latencia no encontrada",
		"mem_watchdog_warn_title": "Uso de memoria alto",
		"mem_watchdog_action_title": "Uso de memoria demasiado alto",
		"err_egress_all_failed": "Las 6 fuentes de geolocalización fallaron",
		"err_egress_parse": "Error al analizar la respuesta de %s",
		"mitm_title": "Captura y reescritura MITM",
		"mitm_enable": "Interruptor principal MITM",
		"mitm_status": "Estado",
		"mitm_no_ca": "Aún no se ha generado la CA",
		"mitm_ca_ready": "CA generada",
		"mitm_generate_ca": "Generar CA",
		"mitm_delete_ca": "Eliminar CA",
		"mitm_install_ca": "Instalar CA",
		"mitm_installed_confirm": "He comprobado la huella e instalado la CA",
		"mitm_fingerprint": "Huella de la CA",
		"mitm_modules": "Módulos",
		"flows_title": "Captura",
		"flows_hint": "Solo lectura: tr\u00e1fico HTTP/HTTPS, SSE y WebSocket en vivo de este dispositivo (solo m\u00e9todo, dominio, estado, tama\u00f1o y duraci\u00f3n; sin consultas ni cuerpos). MITM est\u00e1 desactivado por defecto y solo captura el tr\u00e1fico de este dispositivo.",
		"flows_empty": "A\u00fan no hay tr\u00e1fico",
		"flows_clear": "Limpiar",
		"flows_refresh": "Actualizar",
		"flows_ca_qr": "Escanear para instalar la CA (dispositivo LAN)",
		"mitm_add_module": "Importar módulo",
		"mitm_running": "El proxy MITM está en ejecución",
		"mitm_stopped": "MITM no está en ejecución",
		"mitm_tun_note": "En modo TUN el proxy MITM no recibe tráfico; añade una salida MITM en las reglas para que funcione",
		"mitm_install_hint": "Haz doble clic en el certificado y sigue el asistente, o ejecuta el comando certutil; comprueba la huella al instalar. La app nunca instala un certificado raíz en silencio.",
		"err_unknown_action": "Acción desconocida",
		"mesh_title": "Malla (Tailscale)",
		"mesh_status": "Estado de la malla",
		"mesh_helper_missing": "El helper aún no se ha descargado",
		"mesh_helper_ready": "Helper listo",
		"mesh_download_helper": "Descargar helper",
		"mesh_login": "Iniciar sesión",
		"mesh_logout": "Cerrar sesión",
		"mesh_auth_key": "auth key",
		"mesh_auth_key_hint": "Genera una auth key en el panel de Tailscale y pégala aquí (se recomienda una clave temporal). Solo queda en memoria, nunca se guarda en disco.",
		"mesh_hostname": "Nombre de host",
		"mesh_ephemeral": "Nodo temporal (se elimina al salir)",
		"mesh_exit_node": "Nodo de salida",
		"mesh_ping": "Medir latencia",
		"mesh_not_started": "Sin iniciar",
		"mesh_need_login": "Inicio de sesión requerido",
		"mesh_connected": "Conectado",
	},
}

// t：取当前生效语言的字符串；缺 key 时回落中文，再缺就返回 key 本身。
func (a *App) t(key string) string {
	lang := "zh"
	if a != nil {
		lang = a.effectiveLanguage()
	}
	if m, ok := langPack[lang]; ok {
		if s, ok := m[key]; ok {
			return s
		}
	}
	if s, ok := langPack["zh"][key]; ok {
		return s
	}
	return key
}

// tLang：指定语言取字符串（给不需要 App 实例的地方用）。
func tLang(lang, key string) string {
	if m, ok := langPack[lang]; ok {
		if s, ok := m[key]; ok {
			return s
		}
	}
	if s, ok := langPack["zh"][key]; ok {
		return s
	}
	return key
}

// tLangf：指定语言取带参数的字符串（%s / %d 占位，如 key_ignored）。
func tLangf(lang, key string, args ...interface{}) string {
	return fmt.Sprintf(tLang(lang, key), args...)
}

// tf：当前生效语言取带参数的字符串。
func (a *App) tf(key string, args ...interface{}) string {
	lang := "zh"
	if a != nil {
		lang = a.effectiveLanguage()
	}
	return tLangf(lang, key, args...)
}

// apiI18n：返回当前生效语言的语言包（界面启动时取一次）。
func apiI18n(w http.ResponseWriter, r *http.Request) {
	lang := app.effectiveLanguage()
	pack := langPack[lang]
	writeJSON(w, map[string]interface{}{"ok": true, "lang": lang, "strings": pack})
}

// apiLanguage：GET 读语言设置；POST 保存（system/zh/en/ja/es 五档）。
func apiLanguage(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		setting := normalizeLanguage(app.state.Language)
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{
			"ok": true, "language": setting,
			"effective": app.effectiveLanguage(),
			"system":    detectSystemLanguage(),
		})
		return
	}
	var req struct {
		Language string `json:"language"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": app.t("error")})
		return
	}
	lang := normalizeLanguage(req.Language)
	app.mu.Lock()
	app.state.Language = lang
	app.mu.Unlock()
	app.saveState()
	writeJSON(w, map[string]interface{}{"ok": true, "language": lang, "effective": app.effectiveLanguage()})
}

// ================= 第 1 项：结构化 RPC 层 =================

type rpcMethodInfo struct {
	Method   string `json:"method"`
	Category string `json:"category"`
	Status   string `json:"status"` // implemented：已接现有逻辑；unimplemented：核心侧无对应接口
	Note     string `json:"note"`
}

// rpcMethodTable：FlClash 方法表分类（只列 JCGo 这一层有的；
// mesh.* / mitm.* 等核心侧没有的接口不列进来、不编造）。
var rpcMethodTable = []rpcMethodInfo{
	{"core.hello", "core", "implemented", "返回应用名与版本"},
	{"core.stats", "core", "implemented", "界面与核心进程 RSS"},
	{"config.validate", "config", "implemented", "mihomo -t 校验配置"},
	{"config.read", "config", "implemented", "读当前 config.yaml 摘要与被忽略的键"},
	{"proxy.groups", "proxy", "implemented", "节点列表"},
	{"delay.test", "delay", "implemented", "单个节点测速（走现有 delayNode）"},
	{"convert.subscription", "convert", "implemented", "订阅内容解析成节点"},
	{"convert.encodeLinks", "convert", "implemented", "节点编码成分享链接"},
	{"convert.decodeLinks", "convert", "implemented", "分享链接解码成节点"},
	{"provider.list", "provider", "implemented", "订阅列表"},
	{"rule.list", "rule", "implemented", "当前分流规则"},
	{"geo.update", "geo", "implemented", "从 meta-rules-dat 更新地理数据库"},
	{"traffic.watch", "traffic", "implemented", "当前流量与内存"},
	{"dns.clearCache", "dns", "unimplemented", "mihomo 控制器没有清 DNS 缓存接口"},
	{"log.watch", "log", "implemented", "最近一条错误与地理库回退提示"},
	{"engine.state", "engine", "implemented", "代理开关状态"},
	{"engine.start", "engine", "implemented", "开代理（走现有 powerOnWithFallback）"},
	{"engine.stop", "engine", "implemented", "关代理（走现有 powerOff）"},
	{"tun.start", "tun", "unimplemented", "TUN 开关走界面提权流程，不经 RPC 直接开"},
}

// rpcCategories：方法表分类顺序（照 FlClash 的分类）。
var rpcCategories = []string{"core", "config", "proxy", "delay", "convert", "provider", "rule", "geo", "traffic", "dns", "log", "engine", "tun"}

func apiRPCMethods(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, map[string]interface{}{"ok": true, "categories": rpcCategories, "methods": rpcMethodTable})
}

// rpcStringParam：从 params 里取字符串参数。
func rpcStringParam(params map[string]interface{}, key string) string {
	if params == nil {
		return ""
	}
	if v, ok := params[key]; ok {
		if s, ok := v.(string); ok {
			return s
		}
	}
	return ""
}

// dispatchRPC：按方法名分发；返回 (result, error)。error 非空时
// 调用方按 ok:false 回，错误文案用当前语言。
func (a *App) dispatchRPC(method string, params map[string]interface{}) (interface{}, error) {
	switch method {
	case "core.hello":
		return map[string]interface{}{"app": appName, "version": "v" + appVersion, "core": "mihomo"}, nil
	case "core.stats":
		uiMB := appMemMB()
		coreMB := coreMemMB()
		return map[string]interface{}{"ui_mb": uiMB, "core_mb": coreMB}, nil
	case "config.validate":
		// 2b 步骤 ⑥：改调当前在用的核心（组合适配器：引擎与前端各验一遍）。
		if err := a.currentCore().Validate(context.Background(), coreapi.CoreConfig{}); err != nil {
			return nil, err
		}
		return map[string]interface{}{"valid": true}, nil
	case "config.read":
		a.mu.Lock()
		warnings := append([]string{}, a.configWarnings...)
		a.mu.Unlock()
		size := int64(-1)
		if fi, err := os.Stat(a.coreWorkDir() + string(os.PathSeparator) + "config.yaml"); err == nil {
			size = fi.Size()
		}
		return map[string]interface{}{"size": size, "ignored_keys": warnings}, nil
	case "proxy.groups":
		a.mu.Lock()
		names := append([]string{}, a.proxies...)
		a.mu.Unlock()
		return map[string]interface{}{"proxies": names}, nil
	case "delay.test":
		name := rpcStringParam(params, "name")
		if name == "" {
			return nil, fmt.Errorf("%s", a.t("err_missing_node_name"))
		}
		// 2b 步骤 ②：delayNodeCached → delayConnect → MihomoCore.TestDelay。
		res := a.delayNodeCached(name, &delayBatch{}, false)
		return map[string]interface{}{"node": name, "ms": res.MS, "method": res.Method, "reason": res.Reason}, nil
	case "convert.subscription":
		text := rpcStringParam(params, "content")
		if text == "" {
			return nil, fmt.Errorf("%s", a.t("err_missing_content"))
		}
		proxies, names, err := parseSubscriptionBytes([]byte(text))
		if err != nil {
			return nil, err
		}
		// 与安卓 LinkConvert.convertSubscription 一致：返回被核心忽略的键
		//（apiConvert 的 subscription 分支早就有 ignored_keys，RPC 这边
		// v2.3.7 第一版漏了，2026-12-22 对齐补上）。
		return map[string]interface{}{"proxies": proxies, "names": names, "ignored_keys": scanConfigYAML([]byte(text), a.effectiveLanguage())}, nil
	case "convert.encodeLinks":
		raw, ok := params["proxies"]
		if !ok {
			return nil, fmt.Errorf("%s", a.t("err_missing_proxies"))
		}
		list, ok := raw.([]interface{})
		if !ok {
			return nil, fmt.Errorf("%s", a.t("err_proxies_format"))
		}
		links, failed, err := encodeShareLinks(list, a.effectiveLanguage())
		if err != nil {
			return nil, err
		}
		return map[string]interface{}{"links": links, "failed": failed}, nil
	case "convert.decodeLinks":
		text := rpcStringParam(params, "content")
		if text == "" {
			return nil, fmt.Errorf("%s", a.t("err_missing_links"))
		}
		// 走新实现 decodeLinks（与安卓 LinkConvert.decodeLinks 镜像：
		// 整段 base64 订阅、YAML 行混进链接、坏行只跳过那行并记 skipped），
		// 不要用旧的 parseURIList（它不懂 base64 整段与 YAML 混入，
		// 也没有 skipped 列表）。
		proxies, names, skipped, err := decodeLinks(text, a.effectiveLanguage())
		if err != nil {
			return nil, err
		}
		return map[string]interface{}{"proxies": proxies, "names": names, "skipped": skipped}, nil
	case "provider.list":
		a.mu.Lock()
		subs := append([]SubEntry{}, a.state.Subscriptions...)
		a.mu.Unlock()
		return map[string]interface{}{"subscriptions": subs}, nil
	case "rule.list":
		a.mu.Lock()
		mode := a.state.Mode
		geoReady := !a.geoFallback
		ads := !a.state.AdsBlockOff
		lite := a.state.GeoLite
		a.mu.Unlock()
		rules := rulesFor(mode, geoReady, ads)
		if lite {
			rules = liteRules(ads)
		}
		return map[string]interface{}{"mode": mode, "rules": rules}, nil
	case "geo.update":
		if err := a.updateGeoDataV2(); err != nil {
			return nil, err
		}
		return map[string]interface{}{"updated": true}, nil
	case "traffic.watch":
		// 2b 步骤 ⑥：改调当前在用的核心（组合适配器透传前端的累计值）。
		snap, _ := a.currentCore().Traffic(context.Background())
		return map[string]interface{}{
			"up": snap.UpTotal, "down": snap.DownTotal,
			"ui_mb": appMemMB(), "core_mb": coreMemMB(),
		}, nil
	case "dns.clearCache":
		return nil, fmt.Errorf("%s", a.t("rpc_not_supported"))
	case "log.watch":
		a.mu.Lock()
		defer a.mu.Unlock()
		return map[string]interface{}{"last_error": a.lastErr, "geo_message": a.geoMsg}, nil
	case "engine.state":
		a.mu.Lock()
		defer a.mu.Unlock()
		return map[string]interface{}{"running": a.running}, nil
	case "engine.start":
		// 2b 步骤 ②：powerOnWithFallback 内部已改调 MihomoCore.Start；
		// TUN 回落仍在这里外层处理。
		if warn, err := a.powerOnWithFallback(); err != nil {
			return nil, err
		} else if warn != "" {
			return map[string]interface{}{"running": true, "warning": warn}, nil
		}
		return map[string]interface{}{"running": true}, nil
	case "engine.stop":
		// 2b 步骤 ②：powerOff 内部已改调 MihomoCore.Stop。
		a.powerOff()
		return map[string]interface{}{"running": false}, nil
	case "tun.start":
		return nil, fmt.Errorf("%s", a.t("rpc_not_supported"))
	default:
		return nil, fmt.Errorf("%s：%s", a.t("rpc_unknown_method"), method)
	}
}

func apiRPC(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Method string                 `json:"method"`
		Params map[string]interface{} `json:"params"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": app.t("err_param")})
		return
	}
	known := false
	for _, m := range rpcMethodTable {
		if m.Method == req.Method {
			known = true
			break
		}
	}
	if !known {
		writeJSON(w, map[string]interface{}{"ok": false, "error": app.t("rpc_unknown_method") + "：" + req.Method})
		return
	}
	res, err := app.dispatchRPC(req.Method, req.Params)
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true, "method": req.Method, "result": res})
}

// ================= 第 2 项：配置兼容（未知键显式忽略 + 留说明） =================

type configWarning struct {
	Key  string `json:"key"`
	Note string `json:"note"`
}

// knownConfigKeys：Clash/mihomo 顶层键（核心认识的）。订阅 YAML 里出现
// 这些以外的顶层键时，核心会忽略，App 在这里记一句话说明，写进诊断与日志。
var knownConfigKeys = map[string]bool{
	"mixed-port": true, "port": true, "socks-port": true, "redir-port": true,
	"tproxy-port": true, "allow-lan": true, "bind-address": true, "mode": true,
	"log-level": true, "ipv6": true, "external-controller": true,
	"external-controller-pipe": true, "external-controller-unix": true,
	"external-controller-tls": true, "external-ui": true, "secret": true,
	"authentication": true, "skip-auth-prefixes": true, "dns": true,
	"proxies": true, "proxy-groups": true, "rules": true,
	"rule-providers": true, "proxy-providers": true, "hosts": true,
	"profile": true, "geoip-format": true, "geodata-mode": true,
	"geodata-loader": true, "geosite-matcher": true, "tcp-concurrent": true,
	"interface-name": true, "routing-mark": true, "sniffing": true,
	"tun": true, "experimental": true, "unified-delay": true,
	"find-process-mode": true, "global-client-fingerprint": true,
	"keep-alive-interval": true, "global-ua": true, "lan-allowed-ips": true,
	"lan-disallowed-ips": true, "clash-for-android": true,
	"etag-support": true, "lgbm-update-interval": true,
}

// scanConfigYAML：扫订阅 YAML 的顶层键，未知键逐条记说明（不报错、不静默丢）。
func scanConfigYAML(data []byte, lang string) []string {
	var top map[string]interface{}
	if err := json.Unmarshal(data, &top); err != nil {
		// 不是 JSON 就当 YAML 解析；都失败说明不是 Clash YAML，直接返回空
		//（调用方 parseSubscriptionBytes 会另行报错，这里不重复报错）。
		var y map[string]interface{}
		if err := yamlUnmarshal(data, &y); err != nil {
			return nil
		}
		top = y
	}
	var out []string
	var keys []string
	for k := range top {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	for _, k := range keys {
		if !knownConfigKeys[k] {
			out = append(out, tLangf(lang, "key_ignored", strconv.Quote(k)))
		}
	}
	return out
}

// yamlUnmarshal：包一层 yaml 解析（main.go 已引 gopkg.in/yaml.v3，
// 这里用同一份解析器，避免重复引包出错时散在各处）。
func yamlUnmarshal(data []byte, v interface{}) error {
	return yaml.Unmarshal(data, v)
}

// apiConfigCheck：POST {yaml}，返回被忽略的键与说明（诊断用）。
func apiConfigCheck(w http.ResponseWriter, r *http.Request) {
	var req struct {
		YAML string `json:"yaml"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": app.t("err_param")})
		return
	}
	warnings := scanConfigYAML([]byte(req.YAML), app.effectiveLanguage())
	writeJSON(w, map[string]interface{}{"ok": true, "ignored_keys": warnings})
}

// ================= 第 4 项：订阅/链接转换放核心层 =================
//
// convert.subscription / encodeLinks / decodeLinks：Go 共享模块，
// 行为定义以安卓端 LinkConvert.kt（v2.3.7）为准，两端严格镜像：
// 字段映射与 NodeUriParser.parse 严格对应，encode 出来的链接必须能
// 被 parse 原样解析回来（往返一致）；trusttunnel 没有标准分享链接
// 格式，编不出来、明确报错。UI 只管展示，不再自己拼链接。
//
// 编码细节（与安卓一致）：
//   - URL 编码用 QueryEscape 再把 + 换成 %20（安卓 URLEncoder 同款）；
//   - 查询串按插入顺序拼（不用 url.Values，它会按字母排序）；
//   - IPv6 服务器加方括号；
//   - vmess 用最小有序 JSON（键按安卓 LinkedHashMap 的顺序），
//     base64 用 URL-safe 无 padding；
//   - ss 用 base64(方式:密码)@host:port（安卓第 1 种写法）；
//   - tuic / socks5 / http 的 userinfo 整个 urlEncode（uuid:密码里
//     的冒号编成 %3A，解析端要先解开再按冒号拆——见 parseTuicURI 等）。

// shareURLEscape：URLEncoder 风格（空格 → %20，不是 +）。
func shareURLEscape(s string) string {
	return strings.ReplaceAll(url.QueryEscape(s), "+", "%20")
}

// shareHostPort：IPv6 加方括号。
func shareHostPort(server string, port int) string {
	if strings.Contains(server, ":") {
		return "[" + server + "]:" + strconv.Itoa(port)
	}
	return server + ":" + strconv.Itoa(port)
}

// shareQuery：按插入顺序拼查询串（[][2]string 保序）。
func shareQuery(q [][2]string) string {
	if len(q) == 0 {
		return ""
	}
	var b strings.Builder
	b.WriteString("?")
	for i, kv := range q {
		if i > 0 {
			b.WriteString("&")
		}
		b.WriteString(shareURLEscape(kv[0]))
		b.WriteString("=")
		b.WriteString(shareURLEscape(kv[1]))
	}
	return b.String()
}

// shareAlpn：alpn 字段（[]interface{} / []string / string）→ 逗号串。
func shareAlpn(v interface{}) string {
	switch t := v.(type) {
	case []interface{}:
		var parts []string
		for _, p := range t {
			parts = append(parts, fmt.Sprint(p))
		}
		return strings.Join(parts, ",")
	case []string:
		return strings.Join(t, ",")
	case string:
		return t
	default:
		return ""
	}
}

// shareMapOpts：取节点 map 里的子 map（ws-opts / grpc-opts / http-opts / reality-opts）。
func shareMapOpts(m map[string]interface{}, key string) map[string]interface{} {
	if v, ok := m[key].(map[string]interface{}); ok {
		return v
	}
	return nil
}

// shareOptsHost：ws-opts / http-opts 里 headers.Host 的取值。
func shareOptsHost(opts map[string]interface{}) string {
	if opts == nil {
		return ""
	}
	if h, ok := opts["headers"].(map[string]interface{}); ok {
		if s, ok := h["Host"].(string); ok {
			return s
		}
	}
	if h, ok := opts["headers"].(map[string]string); ok {
		return h["Host"]
	}
	return ""
}

// shareBool：节点 map 里的布尔字段（bool 或 "true"/"1"）。
func shareBool(m map[string]interface{}, key string) bool {
	switch v := m[key].(type) {
	case bool:
		return v
	case string:
		return v == "true" || v == "1"
	default:
		return false
	}
}

// putShareTLSQuery：TLS 相关字段 → 查询参数（与安卓 putTlsQuery 镜像）。
func putShareTLSQuery(q *[][2]string, m map[string]interface{}) {
	if !shareBool(m, "tls") {
		return
	}
	if reality := shareMapOpts(m, "reality-opts"); reality != nil {
		*q = append(*q, [2]string{"security", "reality"})
		if s, _ := reality["public-key"].(string); s != "" {
			*q = append(*q, [2]string{"pbk", s})
		}
		if s, _ := reality["short-id"].(string); s != "" {
			*q = append(*q, [2]string{"sid", s})
		}
	} else {
		*q = append(*q, [2]string{"security", "tls"})
	}
	if s, _ := m["servername"].(string); s != "" {
		*q = append(*q, [2]string{"sni", s})
	}
	if s, _ := m["fingerprint"].(string); s != "" {
		*q = append(*q, [2]string{"fp", s})
	}
	if s := shareAlpn(m["alpn"]); s != "" {
		*q = append(*q, [2]string{"alpn", s})
	}
}

// putShareTransportQuery：传输层字段 → 查询参数（与安卓 putTransportQuery 镜像）。
func putShareTransportQuery(q *[][2]string, m map[string]interface{}) {
	network, _ := m["network"].(string)
	switch strings.ToLower(network) {
	case "ws":
		*q = append(*q, [2]string{"type", "ws"})
		ws := shareMapOpts(m, "ws-opts")
		if ws != nil {
			if s, _ := ws["path"].(string); s != "" {
				*q = append(*q, [2]string{"path", s})
			}
			if h := shareOptsHost(ws); h != "" {
				*q = append(*q, [2]string{"host", h})
			}
		}
	case "grpc":
		*q = append(*q, [2]string{"type", "grpc"})
		if g := shareMapOpts(m, "grpc-opts"); g != nil {
			if s, _ := g["grpc-service-name"].(string); s != "" {
				*q = append(*q, [2]string{"serviceName", s})
			}
		}
	case "http":
		*q = append(*q, [2]string{"type", "http"})
		if h := shareMapOpts(m, "http-opts"); h != nil {
			switch p := h["path"].(type) {
			case []interface{}:
				if len(p) > 0 {
					*q = append(*q, [2]string{"path", fmt.Sprint(p[0])})
				}
			case []string:
				if len(p) > 0 {
					*q = append(*q, [2]string{"path", p[0]})
				}
			case string:
				if p != "" {
					*q = append(*q, [2]string{"path", p})
				}
			}
			if host := shareOptsHost(h); host != "" {
				*q = append(*q, [2]string{"host", host})
			}
		}
	}
}

// shareJSONValue：最小 JSON 编码的一个值（string / int / bool / 有序对象 / 列表）。
func shareJSONValue(v interface{}) string {
	switch t := v.(type) {
	case nil:
		return "null"
	case string:
		b, _ := json.Marshal(t)
		return string(b)
	case int:
		return strconv.Itoa(t)
	case int64:
		return strconv.FormatInt(t, 10)
	case float64:
		return strconv.FormatFloat(t, 'f', -1, 64)
	case bool:
		if t {
			return "true"
		}
		return "false"
	case [][2]interface{}:
		return shareJSONOrdered(t)
	case []interface{}:
		var parts []string
		for _, item := range t {
			parts = append(parts, shareJSONValue(item))
		}
		return "[" + strings.Join(parts, ",") + "]"
	default:
		b, _ := json.Marshal(fmt.Sprint(v))
		return string(b)
	}
}

// shareJSONOrdered：最小有序 JSON 编码（键按插入顺序；与安卓 encodeJson 镜像）。
func shareJSONOrdered(pairs [][2]interface{}) string {
	var b strings.Builder
	b.WriteString("{")
	for i, kv := range pairs {
		if i > 0 {
			b.WriteString(",")
		}
		kb, _ := json.Marshal(fmt.Sprint(kv[0]))
		b.Write(kb)
		b.WriteString(":")
		b.WriteString(shareJSONValue(kv[1]))
	}
	b.WriteString("}")
	return b.String()
}

// encodeShareLink：一个节点 map → 一条分享链接（字段映射与安卓 encodeOne 镜像）。
func encodeShareLink(m map[string]interface{}, lang string) (string, error) {
	typ, _ := m["type"].(string)
	typ = strings.ToLower(typ)
	if typ == "" {
		return "", fmt.Errorf("%s", tLang(lang, "err_missing_type"))
	}
	name, _ := m["name"].(string)
	server, _ := m["server"].(string)
	if server == "" {
		return "", fmt.Errorf("%s", tLang(lang, "err_missing_server"))
	}
	port, ok := proxyPortOf(m["port"])
	if !ok {
		return "", fmt.Errorf("%s", tLang(lang, "err_missing_port"))
	}
	if name == "" {
		name = fmt.Sprintf("%s:%d", server, port)
	}
	frag := "#" + shareURLEscape(name)
	hostport := shareHostPort(server, port)
	switch typ {
	case "vless":
		uuid, _ := m["uuid"].(string)
		if uuid == "" {
			return "", fmt.Errorf("%s", tLang(lang, "err_missing_uuid"))
		}
		var q [][2]string
		if s, _ := m["encryption"].(string); s != "" {
			q = append(q, [2]string{"encryption", s})
		}
		if s, _ := m["flow"].(string); s != "" {
			q = append(q, [2]string{"flow", s})
		}
		putShareTLSQuery(&q, m)
		putShareTransportQuery(&q, m)
		return "vless://" + shareURLEscape(uuid) + "@" + hostport + shareQuery(q) + frag, nil
	case "vmess":
		uuid, _ := m["uuid"].(string)
		if uuid == "" {
			return "", fmt.Errorf("%s", tLang(lang, "err_missing_uuid"))
		}
		network, _ := m["network"].(string)
		if network == "" {
			network = "tcp"
		}
		pairs := [][2]interface{}{
			{"v", "2"},
			{"ps", name},
			{"add", server},
			{"port", port},
			{"id", uuid},
		}
		if aid, err := toInt(m["alterId"]); err == nil {
			pairs = append(pairs, [2]interface{}{"aid", aid})
		}
		if s, _ := m["cipher"].(string); s != "" {
			pairs = append(pairs, [2]interface{}{"scy", s})
		}
		pairs = append(pairs, [2]interface{}{"net", network})
		pairs = append(pairs, [2]interface{}{"type", "none"})
		if shareBool(m, "tls") {
			pairs = append(pairs, [2]interface{}{"tls", "tls"})
			if s, _ := m["servername"].(string); s != "" {
				pairs = append(pairs, [2]interface{}{"sni", s})
			}
			if s, _ := m["fingerprint"].(string); s != "" {
				pairs = append(pairs, [2]interface{}{"fp", s})
			}
			if s := shareAlpn(m["alpn"]); s != "" {
				pairs = append(pairs, [2]interface{}{"alpn", s})
			}
		}
		if network == "ws" {
			if ws := shareMapOpts(m, "ws-opts"); ws != nil {
				if s, _ := ws["path"].(string); s != "" {
					pairs = append(pairs, [2]interface{}{"path", s})
				}
				if h := shareOptsHost(ws); h != "" {
					pairs = append(pairs, [2]interface{}{"host", h})
				}
			}
		}
		if network == "grpc" {
			if g := shareMapOpts(m, "grpc-opts"); g != nil {
				if s, _ := g["grpc-service-name"].(string); s != "" {
					pairs = append(pairs, [2]interface{}{"path", s})
				}
			}
		}
		js := shareJSONOrdered(pairs)
		return "vmess://" + base64.RawURLEncoding.EncodeToString([]byte(js)), nil
	case "trojan":
		pass, _ := m["password"].(string)
		if pass == "" {
			return "", fmt.Errorf("%s", tLang(lang, "err_missing_password"))
		}
		var q [][2]string
		if s, _ := m["sni"].(string); s != "" {
			q = append(q, [2]string{"sni", s})
		}
		if s := shareAlpn(m["alpn"]); s != "" {
			q = append(q, [2]string{"alpn", s})
		}
		if shareBool(m, "skip-cert-verify") {
			q = append(q, [2]string{"allowInsecure", "1"})
		}
		putShareTransportQuery(&q, m)
		return "trojan://" + shareURLEscape(pass) + "@" + hostport + shareQuery(q) + frag, nil
	case "ss", "shadowsocks":
		method, _ := m["cipher"].(string)
		if method == "" {
			return "", fmt.Errorf("%s", tLang(lang, "err_missing_cipher"))
		}
		pass, _ := m["password"].(string)
		if pass == "" {
			return "", fmt.Errorf("%s", tLang(lang, "err_missing_password"))
		}
		creds := base64.RawURLEncoding.EncodeToString([]byte(method + ":" + pass))
		var q [][2]string
		if plugin, _ := m["plugin"].(string); plugin != "" {
			pluginStr := plugin
			if opts := shareMapOpts(m, "plugin-opts"); opts != nil {
				keys := make([]string, 0, len(opts))
				for k := range opts {
					keys = append(keys, k)
				}
				sort.Strings(keys)
				for _, k := range keys {
					pluginStr += ";" + k + "=" + fmt.Sprint(opts[k])
				}
			}
			q = append(q, [2]string{"plugin", pluginStr})
		}
		return "ss://" + creds + "@" + hostport + shareQuery(q) + frag, nil
	case "hysteria2", "hy2":
		pass, _ := m["password"].(string)
		if pass == "" {
			return "", fmt.Errorf("%s", tLang(lang, "err_missing_password"))
		}
		var q [][2]string
		if s, _ := m["sni"].(string); s != "" {
			q = append(q, [2]string{"sni", s})
		}
		if s := shareAlpn(m["alpn"]); s != "" {
			q = append(q, [2]string{"alpn", s})
		}
		if s, _ := m["obfs"].(string); s != "" {
			q = append(q, [2]string{"obfs", s})
		}
		if s, _ := m["obfs-password"].(string); s != "" {
			q = append(q, [2]string{"obfs-password", s})
		}
		if shareBool(m, "skip-cert-verify") {
			q = append(q, [2]string{"insecure", "1"})
		}
		return "hysteria2://" + shareURLEscape(pass) + "@" + hostport + shareQuery(q) + frag, nil
	case "tuic":
		uuid, _ := m["uuid"].(string)
		if uuid == "" {
			return "", fmt.Errorf("%s", tLang(lang, "err_missing_uuid"))
		}
		pass, _ := m["password"].(string)
		if pass == "" {
			return "", fmt.Errorf("%s", tLang(lang, "err_missing_password"))
		}
		var q [][2]string
		if s, _ := m["sni"].(string); s != "" {
			q = append(q, [2]string{"sni", s})
		}
		if s := shareAlpn(m["alpn"]); s != "" {
			q = append(q, [2]string{"alpn", s})
		}
		if s, _ := m["congestion-controller"].(string); s != "" {
			q = append(q, [2]string{"congestion-control", s})
		}
		if s, _ := m["udp-relay-mode"].(string); s != "" {
			q = append(q, [2]string{"udp-relay-mode", s})
		}
		return "tuic://" + shareURLEscape(uuid+":"+pass) + "@" + hostport + shareQuery(q) + frag, nil
	case "anytls":
		pass, _ := m["password"].(string)
		if pass == "" {
			return "", fmt.Errorf("%s", tLang(lang, "err_missing_password"))
		}
		var q [][2]string
		if s, _ := m["sni"].(string); s != "" {
			q = append(q, [2]string{"sni", s})
		}
		if s := shareAlpn(m["alpn"]); s != "" {
			q = append(q, [2]string{"alpn", s})
		}
		if shareBool(m, "skip-cert-verify") {
			q = append(q, [2]string{"insecure", "1"})
		}
		return "anytls://" + shareURLEscape(pass) + "@" + hostport + shareQuery(q) + frag, nil
	case "socks5", "socks":
		user, _ := m["username"].(string)
		pass, _ := m["password"].(string)
		ui := ""
		if user != "" {
			ui = shareURLEscape(user+":"+pass) + "@"
		}
		return "socks5://" + ui + hostport + frag, nil
	case "http":
		user, _ := m["username"].(string)
		pass, _ := m["password"].(string)
		if user == "" {
			return "", fmt.Errorf("%s", tLang(lang, "err_http_no_auth"))
		}
		return "http://" + shareURLEscape(user+":"+pass) + "@" + hostport + frag, nil
	default:
		// trusttunnel 没有标准分享链接格式，编不出来（与安卓一致）
		return "", fmt.Errorf("%s", tLangf(lang, "err_unsupported_encode", typ))
	}
}

// encodeShareLinks：节点列表 → 分享链接列表 + 编不出来的节点（名字 + 原因，
// 与安卓 EncodeResult 一致：部分成功时链接与失败原因都返回）。
func encodeShareLinks(proxies []interface{}, lang string) (links []string, failed []string, err error) {
	for _, p := range proxies {
		m, ok := p.(map[string]interface{})
		if !ok {
			continue
		}
		link, err := encodeShareLink(m, lang)
		if err != nil {
			name, _ := m["name"].(string)
			if name == "" {
				name = tLang(lang, "node_unnamed")
			}
			failed = append(failed, name+"："+err.Error())
			continue
		}
		links = append(links, link)
	}
	if len(links) == 0 && len(failed) > 0 {
		return nil, failed, fmt.Errorf("%s", tLangf(lang, "err_all_encode_failed", strings.Join(failed, "；")))
	}
	return links, failed, nil
}

// parseSubscriptionYAMLOnly：只按 Clash YAML 解析（明文或 base64 包一层），
// 不回落到链接列表——与安卓 SubParser.parse 一致（decodeLinks 的 YAML
// 分支就这么调；链接列表由 decodeLinks 自己逐行处理）。
func parseSubscriptionYAMLOnly(data []byte, lang string) ([]interface{}, []string, error) {
	if proxies, names, err := parseYAMLProxies(data); err == nil {
		return proxies, names, nil
	}
	if decoded, derr := b64decode(strings.TrimSpace(string(data))); derr == nil {
		if proxies, names, err := parseYAMLProxies(decoded); err == nil {
			return proxies, names, nil
		}
	}
	return nil, nil, fmt.Errorf("%s", tLang(lang, "err_bad_yaml"))
}

// decodeLinks：多行分享链接文本 → 节点（与安卓 LinkConvert.decodeLinks 镜像：
// 整段是 base64 订阅时先解开按订阅处理；混进订阅 YAML 行时整段按订阅处理；
// 坏行只跳过那行，原因记进 skipped）。
func decodeLinks(content string, lang string) (proxies []interface{}, names []string, skipped []string, err error) {
	trimmed := strings.TrimSpace(content)
	if trimmed == "" {
		return nil, nil, nil, fmt.Errorf("%s", tLang(lang, "err_no_decode_content"))
	}
	// 整段是 base64 订阅（没有 ://，也不是 YAML）：先解开，按订阅处理。
	// 与安卓一致先按 YAML 解；Go 额外保留 base64 链接列表的回落（真实订阅
	// 常用这种格式，安卓 decodeLinks 那里会直接报失败——见汇报里的差异说明）。
	if !strings.Contains(trimmed, "://") && !strings.Contains(trimmed, "proxies") {
		if decoded, derr := b64decode(trimmed); derr == nil {
			if p, n, serr := parseSubscriptionYAMLOnly(decoded, lang); serr == nil {
				return p, n, nil, nil
			}
			if p, n, serr := parseURIList(decoded); serr == nil {
				return p, n, nil, nil
			}
		}
	}
	for _, line := range strings.Split(content, "\n") {
		l := strings.TrimSpace(line)
		if l == "" || strings.HasPrefix(l, "#") {
			continue
		}
		// 订阅 YAML 混在链接里时整段按订阅处理（只按 YAML 解，不回落链接列表，
		// 与安卓 SubParser.parse 一致；混进来的链接行不会被“抢救”出来）
		if strings.HasPrefix(l, "proxies:") || strings.HasPrefix(l, "port:") || strings.HasPrefix(l, "mixed-port:") {
			p, n, serr := parseSubscriptionYAMLOnly([]byte(content), lang)
			if serr != nil {
				return nil, nil, []string{tLangf(lang, "err_decode_failed", serr.Error())}, serr
			}
			return p, n, nil, nil
		}
		m, perr := parseProxyURI(l)
		if perr != nil {
			shown := l
			if r := []rune(shown); len(r) > 40 {
				shown = string(r[:40]) + "…"
			}
			skipped = append(skipped, shown+"："+perr.Error())
			continue
		}
		name, _ := m["name"].(string)
		if name == "" {
			name = tLangf(lang, "node_default", len(proxies)+1)
			m["name"] = name
		}
		proxies = append(proxies, m)
		names = append(names, name)
	}
	if len(proxies) == 0 {
		return nil, nil, skipped, fmt.Errorf("%s", tLang(lang, "err_no_nodes_in_links"))
	}
	return proxies, names, skipped, nil
}

// apiConvert：POST {action: subscription|encode|decode, ...}。
// subscription：{content} 订阅文本 → 节点；
// encode：{proxies} 节点列表 → 分享链接；
// decode：{content} 链接文本 → 节点。
func apiConvert(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Action  string        `json:"action"`
		Content string        `json:"content"`
		Proxies []interface{} `json:"proxies"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": app.t("err_param")})
		return
	}
	switch req.Action {
	case "subscription":
		proxies, names, err := parseSubscriptionBytes([]byte(req.Content))
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": app.t("convert_failed") + "：" + err.Error()})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true, "proxies": proxies, "names": names, "ignored_keys": scanConfigYAML([]byte(req.Content), app.effectiveLanguage())})
	case "encode":
		links, failed, err := encodeShareLinks(req.Proxies, app.effectiveLanguage())
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error(), "failed": failed})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true, "links": links, "failed": failed})
	case "decode":
		proxies, names, skipped, err := decodeLinks(req.Content, app.effectiveLanguage())
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": app.t("convert_failed") + "：" + err.Error(), "skipped": skipped})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true, "proxies": proxies, "names": names, "skipped": skipped})
	default:
		writeJSON(w, map[string]interface{}{"ok": false, "error": app.t("err_action_convert")})
	}
}

// ================= 第 5 项：测速任务队列 =================
//
// 照 FlClash 的 PendingDelayTests + DelayTestPhase + cancelDelayTests：
// 排队、有阶段显示（queued/running/done/cancelled）、可取消。
// 界面点“测速”不再直接全量并发测，而是进队列逐个测；取消只取消还没
// 测完的，不动已经出结果的；正在测的那一个测完当前节点即停。

type delayQueueItem struct {
	ID     int          `json:"id"`
	Node   string       `json:"node"`
	Phase  string       `json:"phase"` // queued | running | done | cancelled
	Result *delayResult `json:"result,omitempty"`
}

type delayQueue struct {
	mu      sync.Mutex
	items   []*delayQueueItem
	nextID  int
	running bool
	app     *App
}

func newDelayQueue(a *App) *delayQueue {
	return &delayQueue{app: a}
}

// enqueue：节点进队列，返回每项的 id；已在队列里（queued/running）的跳过。
func (q *delayQueue) enqueue(nodes []string) []int {
	q.mu.Lock()
	defer q.mu.Unlock()
	var ids []int
	for _, n := range nodes {
		dup := false
		for _, it := range q.items {
			if it.Node == n && (it.Phase == "queued" || it.Phase == "running") {
				dup = true
				break
			}
		}
		if dup {
			continue
		}
		q.nextID++
		it := &delayQueueItem{ID: q.nextID, Node: n, Phase: "queued"}
		q.items = append(q.items, it)
		ids = append(ids, it.ID)
	}
	return ids
}

// cancel：取消一项（只对 queued 的生效；running 的等当前节点测完即停）。
// 返回是否找到该项。
func (q *delayQueue) cancel(id int) bool {
	q.mu.Lock()
	defer q.mu.Unlock()
	for _, it := range q.items {
		if it.ID == id {
			if it.Phase == "queued" {
				it.Phase = "cancelled"
			} else if it.Phase == "running" {
				it.Phase = "cancelled"
			}
			return true
		}
	}
	return false
}

// cancelAll：取消全部未完成的。
func (q *delayQueue) cancelAll() int {
	q.mu.Lock()
	defer q.mu.Unlock()
	n := 0
	for _, it := range q.items {
		if it.Phase == "queued" || it.Phase == "running" {
			it.Phase = "cancelled"
			n++
		}
	}
	return n
}

// status：队列快照（只留最近 200 项，免得一直涨）。
func (q *delayQueue) status() []*delayQueueItem {
	q.mu.Lock()
	defer q.mu.Unlock()
	items := q.items
	if len(items) > 200 {
		items = items[len(items)-200:]
	}
	out := make([]*delayQueueItem, len(items))
	for i, it := range items {
		cp := *it
		out[i] = &cp
	}
	return out
}

// pendingCount：还没测完的项数。
func (q *delayQueue) pendingCount() int {
	q.mu.Lock()
	defer q.mu.Unlock()
	n := 0
	for _, it := range q.items {
		if it.Phase == "queued" || it.Phase == "running" {
			n++
		}
	}
	return n
}

// start：启动 worker（只启动一次）。逐个测；取消了的跳过。
func (q *delayQueue) start() {
	q.mu.Lock()
	if q.running {
		q.mu.Unlock()
		return
	}
	q.running = true
	q.mu.Unlock()
	go q.loop()
}

func (q *delayQueue) loop() {
	for {
		q.mu.Lock()
		var next *delayQueueItem
		for _, it := range q.items {
			if it.Phase == "queued" {
				next = it
				break
			}
		}
		if next == nil {
			q.mu.Unlock()
			time.Sleep(500 * time.Millisecond)
			continue
		}
		next.Phase = "running"
		q.mu.Unlock()
		res := q.app.delayNodeCached(next.Node, &delayBatch{}, true)
		q.mu.Lock()
		if next.Phase == "cancelled" {
			// 测的过程中被取消：结果丢弃，不记 done
			q.mu.Unlock()
			continue
		}
		r := res
		next.Result = &r
		next.Phase = "done"
		q.mu.Unlock()
	}
}

// apiDelayQueue：GET 看队列；POST {action: enqueue|cancel|cancel_all, nodes|id}。
func apiDelayQueue(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		writeJSON(w, map[string]interface{}{"ok": true, "items": app.delayQueue.status(), "pending": app.delayQueue.pendingCount()})
		return
	}
	var req struct {
		Action string   `json:"action"`
		Nodes  []string `json:"nodes"`
		ID     int      `json:"id"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": app.t("err_param")})
		return
	}
	switch req.Action {
	case "enqueue":
		if len(req.Nodes) == 0 {
			writeJSON(w, map[string]interface{}{"ok": false, "error": app.t("err_missing_node_name")})
			return
		}
		ids := app.delayQueue.enqueue(req.Nodes)
		writeJSON(w, map[string]interface{}{"ok": true, "ids": ids, "pending": app.delayQueue.pendingCount()})
	case "cancel":
		if !app.delayQueue.cancel(req.ID) {
			writeJSON(w, map[string]interface{}{"ok": false, "error": app.t("err_delay_not_found")})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true, "cancelled": req.ID})
	case "cancel_all":
		n := app.delayQueue.cancelAll()
		writeJSON(w, map[string]interface{}{"ok": true, "cancelled": n})
	default:
		writeJSON(w, map[string]interface{}{"ok": false, "error": app.t("err_action_delay")})
	}
}

// ================= 第 6 项：内存看门狗 =================
//
// 监控核心 + UI 的 RSS（现有 rss_windows.go / rss_linux.go 的真 RSS）。
// v2.3.5 已把内存压到 100MB 目标线，这是下一道防线：
//   - 合计 ≤300MB：ok，什么都不做；
//   - 300MB < 合计 ≤500MB：warn，记日志 + 通知用户一次（1 小时内不重复）；
//   - 合计 >500MB：action，记日志 + 通知用户 + 安全的降内存动作
//     （runtime GC + 释放 OS 内存 + 清测速缓存，不动核心进程）；
//   - 绝不能静默断用户流量：看门狗永远不关代理、不杀核心、不重启。

const (
	memWatchdogWarnMB   = 300
	memWatchdogActionMB = 500
)

// memWatchdogLevel：纯函数，合计内存 → 级别（ok/warn/action）。
// 读不到（-1）按未知处理，不误报。
func memWatchdogLevel(uiMB, coreMB int64) string {
	total := int64(0)
	known := false
	if uiMB >= 0 {
		total += uiMB
		known = true
	}
	if coreMB >= 0 {
		total += coreMB
		known = true
	}
	if !known {
		return "ok"
	}
	if total > memWatchdogActionMB {
		return "action"
	}
	if total > memWatchdogWarnMB {
		return "warn"
	}
	return "ok"
}

// memWatchdogSafeAction：安全的降内存动作（不碰核心进程、不动代理）。
func (a *App) memWatchdogSafeAction() {
	debug.FreeOSMemory()
	a.delayCacheMu.Lock()
	a.delayCache = map[string]delayCacheEntry{}
	a.delayCacheMu.Unlock()
}

// memWatchdogLoop：每 60 秒查一次（JCCLASH_MEMWATCH_SECONDS 可覆盖，≥10 秒）。
func (a *App) memWatchdogLoop() {
	interval := 60 * time.Second
	if v := os.Getenv("JCCLASH_MEMWATCH_SECONDS"); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n >= 10 {
			interval = time.Duration(n) * time.Second
		}
	}
	t := time.NewTicker(interval)
	defer t.Stop()
	for range t.C {
		a.memWatchdogCheck()
	}
}

func (a *App) memWatchdogCheck() {
	uiMB := appMemMB()
	coreMB := coreMemMB()
	level := memWatchdogLevel(uiMB, coreMB)
	a.mu.Lock()
	lastLevel := a.memWatchLevel
	lastNotify := a.memWatchNotifiedAt
	a.memWatchLevel = level
	a.memWatchUI = uiMB
	a.memWatchCore = coreMB
	a.mu.Unlock()
	switch level {
	case "warn":
		if lastLevel != "warn" || time.Since(lastNotify) > time.Hour {
			logger.Printf("内存看门狗：合计 %dMB（界面 %dMB + 核心 %dMB），超过 %dMB，已通知用户", uiMB+coreMB, uiMB, coreMB, memWatchdogWarnMB)
			notifyUser(a.t("mem_watchdog_warn_title"), a.t("mem_watchdog_warn"))
			a.mu.Lock()
			a.memWatchNotifiedAt = time.Now()
			a.mu.Unlock()
		}
	case "action":
		logger.Printf("内存看门狗：合计 %dMB（界面 %dMB + 核心 %dMB），超过 %dMB，正在安全降内存（GC + 清缓存，不动代理）", uiMB+coreMB, uiMB, coreMB, memWatchdogActionMB)
		a.memWatchdogSafeAction()
		if time.Since(lastNotify) > time.Hour {
			notifyUser(a.t("mem_watchdog_action_title"), a.t("mem_watchdog_action"))
			a.mu.Lock()
			a.memWatchNotifiedAt = time.Now()
			a.mu.Unlock()
		}
	}
}

// apiMemWatchdog：看门狗状态（界面性能卡片用）。
func apiMemWatchdog(w http.ResponseWriter, r *http.Request) {
	app.mu.Lock()
	level := app.memWatchLevel
	uiMB := app.memWatchUI
	coreMB := app.memWatchCore
	app.mu.Unlock()
	if level == "" {
		level = memWatchdogLevel(appMemMB(), coreMemMB())
	}
	writeJSON(w, map[string]interface{}{
		"ok": true, "level": level,
		"ui_mb": uiMB, "core_mb": coreMB,
		"warn_mb": memWatchdogWarnMB, "action_mb": memWatchdogActionMB,
		"note": "超限只做 GC + 清缓存并通知，绝不关代理、不杀核心",
	})
}

// ================= 第 7 项：出口 IP 归属多源回落 =================
//
// 照抄 FlClash 的 6 个源轮着查，第一个查到的为准：
// ip-api.com/json/、api.country.is、api.ip.sb/geoip、api.ipapi.is/、
// api.ipquery.io/、get.geojs.io/v1/ip/geo.json。
// 各家返回字段名不一样（country/country_name、isp/org/organization、
// ip/query、嵌套的 location/isp），用通用解析器逐个字段试。

var egressGeoSources = []struct {
	Name string
	URL  string
}{
	{"ip-api.com", "http://ip-api.com/json/"},
	{"api.country.is", "https://api.country.is/"},
	{"api.ip.sb", "https://api.ip.sb/geoip"},
	{"api.ipapi.is", "https://api.ipapi.is/"},
	{"api.ipquery.io", "https://api.ipquery.io/"},
	{"get.geojs.io", "https://get.geojs.io/v1/ip/geo.json"},
}

// parseEgressGeoJSON：通用解析各家归属 JSON，返回 (ip, country, org, ok)。
func parseEgressGeoJSON(body []byte) (string, string, string, bool) {
	var m map[string]interface{}
	if err := json.Unmarshal(body, &m); err != nil {
		return "", "", "", false
	}
	if s, ok := m["status"].(string); ok && s != "" && s != "success" {
		return "", "", "", false
	}
	getStr := func(mm map[string]interface{}, keys ...string) string {
		for _, k := range keys {
			if v, ok := mm[k].(string); ok && v != "" {
				return v
			}
		}
		return ""
	}
	ip := getStr(m, "ip", "query")
	country := getStr(m, "country", "country_name", "country_code")
	org := getStr(m, "isp", "org", "organization", "organisation", "asn_org")
	// 嵌套：ipquery.io 的 location.country / isp.isp
	if country == "" {
		if loc, ok := m["location"].(map[string]interface{}); ok {
			country = getStr(loc, "country", "country_name", "country_code")
		}
	}
	if org == "" {
		if isp, ok := m["isp"].(map[string]interface{}); ok {
			org = getStr(isp, "isp", "org", "organization")
		}
	}
	if ip == "" {
		return "", "", "", false
	}
	return ip, country, org, true
}

// lookupEgressGeo：按 6 个源顺序轮着查，第一个成功的为准；
// fetch 由调用方提供（生产走代理查，单测走假数据）。
// 返回结果与用到的源名。
func lookupEgressGeo(lang string, fetch func(rawURL string) ([]byte, error)) (egressResult, string, error) {
	var lastErr error
	for _, src := range egressGeoSources {
		b, err := fetch(src.URL)
		if err != nil {
			lastErr = err
			continue
		}
		ip, country, org, ok := parseEgressGeoJSON(b)
		if !ok {
			lastErr = fmt.Errorf("%s", tLangf(lang, "err_egress_parse", src.Name))
			continue
		}
		return egressResult{OK: true, IP: maskIP(ip), Country: country, Org: org, Source: src.Name}, src.Name, nil
	}
	if lastErr == nil {
		lastErr = fmt.Errorf("%s", tLang(lang, "err_egress_all_failed"))
	}
	return egressResult{}, "", lastErr
}

// ================= 第 3 项：地理数据库内置 + 自动更新 =================
//
// v2.3.7 更新（压体积）：包里只内置精简版，完整版首次启动时后台下载。
//   - 内置精简版：geosite-jcgo-lite.dat（官方 lite 24 类 + 补的
//     CATEGORY-ADS-ALL，共 25 类，207,592 字节）+ geoip-lite.metadb
//     （官方 lite，409,779 字节）；xz 合计约 141KB，完整版 gzip
//     合计 5,639,930 字节。mihomo -t 已验证精简版能加载全部四条
//     懒人规则（PRIVATE/category-ads-all/CN + GEOIP,CN），
//     242ms 通过（完整版 1169ms）；精简版 CN 只有 3691 条域名
//     （完整版 110177 条），小众国内域名可能直连不上——完整版
//     后台下好后自动换回去。内容与哈希见 app/geodata/LITE.md，
//     生成脚本见 tools/build-lite-geosite.py。
//   - 完整版后台下载：首次启动约 1 分钟后，后台从
//     MetaCubeX/meta-rules-dat 的 releases/download/latest/ 下
//     geosite.dat（4.3MB）+ geoip.metadb（8.5MB），走已有的
//     updateGeoDataV2；下好写 geodata-variant.json（full），
//     规则模式下重启核心生效；下失败就保持精简版、下次启动再试，
//     不报错、不拦启动。内存只会更省，不会回到 v2.3.4 的 147MB
//     （v2.3.5 的压缩内嵌 + memconservative 做法没动，v2.3.7 只是把
//     压缩算法从 gzip 换成 xz，见 xzembed.go）。
//   - 注意：这里的“精简版”是包里内置的那份；v2.3.5 的 GeoLite
//     运行态选项是另一回事（不用 GEOSITE 规则、只留 GEOIP CN，
//     给老机器省内存），两者别混淆。
//
// geodataVariantInfo：核心工作目录里的地理库版本标记。
type geodataVariantInfo struct {
	Variant   string `json:"variant"` // lite | full
	UpdatedAt int64  `json:"updated_at"`
}

func geodataVariantFile(dir string) string {
	return filepath.Join(dir, "geodata-variant.json")
}

// geodataVariant：读版本标记（没有/坏了都算 lite）。
func geodataVariant(dir string) string {
	b, err := os.ReadFile(geodataVariantFile(dir))
	if err != nil {
		return "lite"
	}
	var v geodataVariantInfo
	if err := json.Unmarshal(b, &v); err != nil {
		return "lite"
	}
	if v.Variant == "full" {
		return "full"
	}
	return "lite"
}

func writeGeodataVariant(dir, variant string) {
	b, _ := json.Marshal(geodataVariantInfo{Variant: variant, UpdatedAt: time.Now().Unix()})
	_ = os.WriteFile(geodataVariantFile(dir), b, 0644)
}

// geoFullDownloadFunc：完整版地理库的实际下载步骤（默认走
// updateGeoDataV2，从 meta-rules-dat 下 geosite.dat + geoip.metadb）。
// 测试隔离用：单测把它换成桩，不碰网络、不下 13MB 文件；用完恢复。
var geoFullDownloadFunc = func(a *App) error { return a.updateGeoDataV2() }

// geoFullStartupDelay：启动后等多久再后台下完整版（默认 60 秒；
// JCCLASH_GEO_FULL_SECONDS 可覆盖，≥10 秒）。测试可把这个变量改成 0，
// 免得每个用例等 60 秒。
var geoFullStartupDelay = 60 * time.Second

// geoFullDelay：本次启动要等的延迟（环境变量优先于默认值）。
func geoFullDelay() time.Duration {
	if v := os.Getenv("JCCLASH_GEO_FULL_SECONDS"); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n >= 10 {
			return time.Duration(n) * time.Second
		}
	}
	return geoFullStartupDelay
}

// geoFullDownloadOnce：下一次完整版（防重入；失败只记日志、不打扰）。
// 下好后记 GeoFullAt，规则模式下重启核心让完整版生效。
func (a *App) geoFullDownloadOnce() {
	a.geoFullMu.Lock()
	if a.geoFullRunning {
		a.geoFullMu.Unlock()
		return
	}
	a.geoFullRunning = true
	a.geoFullMu.Unlock()
	defer func() {
		a.geoFullMu.Lock()
		a.geoFullRunning = false
		a.geoFullMu.Unlock()
	}()
	// GeoLite 运行态选项开着时不下完整版（用户要的就是省内存）
	a.mu.Lock()
	lite := a.state.GeoLite
	a.mu.Unlock()
	if lite {
		return
	}
	if err := geoFullDownloadFunc(a); err != nil {
		logger.Printf("完整版地理库后台下载失败（继续用精简版）: %v", err)
		return
	}
	a.mu.Lock()
	a.state.GeoFullAt = time.Now().Unix()
	running := a.running
	mode := a.state.Mode
	a.mu.Unlock()
	a.saveState()
	logger.Println("完整版地理库后台下载完成，已换成完整版")
	if running && normalizeMode(mode) == modeRule {
		if err := a.rewriteAndRestart(); err != nil {
			logger.Printf("完整版地理库已下好，但重启核心失败: %v", err)
		}
	}
}

// geoFullDownloadOnStartup：启动后等核心先用精简版起来，再后台
// 下完整版（默认等 60 秒；JCCLASH_GEO_FULL_SECONDS 可覆盖，≥10 秒）。
// 已下过（GeoFullAt != 0）就不再下。
func (a *App) geoFullDownloadOnStartup() {
	time.Sleep(geoFullDelay())
	a.mu.Lock()
	done := a.state.GeoFullAt != 0
	a.mu.Unlock()
	if done {
		return
	}
	if geodataVariant(a.coreWorkDir()) == "full" {
		// 标记在、时间没记（旧版本升上来的）：补记时间，不重下
		a.mu.Lock()
		a.state.GeoFullAt = time.Now().Unix()
		a.mu.Unlock()
		a.saveState()
		return
	}
	a.geoFullDownloadOnce()
}

// geodataEmbeddedInfo：内嵌地理数据库信息（诊断/界面用）。
func (a *App) geodataEmbeddedInfo() map[string]interface{} {
	variant := "lite"
	fullAt := int64(0)
	if a != nil {
		variant = geodataVariant(a.coreWorkDir())
		a.mu.Lock()
		fullAt = a.state.GeoFullAt
		a.mu.Unlock()
	}
	return map[string]interface{}{
		"embedded":       true,
		"variant":        variant,
		"geosite_bytes":  geositeDecompressedSize,
		"geoip_bytes":    geoipDecompressedSize,
		"source":         geodataReleaseBase,
		"auto_update":    true,
		"full_downloaded_at": fullAt,
		"lite_note":      "包里内置的是精简版（geosite 25 类 + geoip-lite，xz 合计约 141KB）；完整版首次启动时后台下载，下好自动换回去",
	}
}

// ================= 第 10 项：更新兜底文案 =================
//
// jsDelivr 优先 + 回落链不动（v2.3.6 修好的逻辑一字不改）；只补文案：
//   - 下好后提示“点一下安装”（写进下载进度与下载接口返回）；
//   - 装不上 / 全部源都失败时，给 GitHub release 页链接（用当前版本
//     tag 变量拼，不写死版本号）。

// appUpdateReleaseURL：当前要升版本的 GitHub release 页地址。
func appUpdateReleaseURL(tag string) string {
	return appUpdateRepoBase() + "/releases/tag/" + tag
}

// appUpdateManualNote：手动下载兜底文案（双语：当前语言 + 英文原文）。
func appUpdateManualNote(tag string) string {
	u := appUpdateReleaseURL(tag)
	return app.t("update_install_failed") + "：" + u
}
