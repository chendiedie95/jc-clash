// v2.7.2 新增订阅格式：sing-box JSON、Surge/Loon/Quantumult X [Proxy]、SIP008。
// 三种都只负责“解析成 proxies + names”，与 parseYAMLProxies / parseURIList
// 返回的形态一致，下游 applyParsedSubscription 与核心配置生成不用动。
// 解析不到的节点跳过并记日志，不会让整个导入失败；三种都解析不出才报错。
// 注意：v237.go 的 parseSubscriptionYAMLOnly 只认 YAML（供订阅合并/差异预览用），
// 不要把它改成通用入口；新格式只挂在 parseSubscriptionBytes 的分发链上。
package main

import (
	"encoding/json"
	"fmt"
	"strconv"
	"strings"

	"gopkg.in/yaml.v3"
)

// parseExtraSubscriptionFormats 依次试三种新格式，任一成功即返回。
func parseExtraSubscriptionFormats(data []byte) ([]interface{}, []string, error) {
	if proxies, names, err := parseSingBoxJSON(data); err == nil {
		return proxies, names, nil
	}
	if proxies, names, err := parseSurgeProxySection(data); err == nil {
		return proxies, names, nil
	}
	if proxies, names, err := parseSIP008(data); err == nil {
		return proxies, names, nil
	}
	return nil, nil, fmt.Errorf("不是 sing-box JSON、Surge/Loon/QX 配置或 SIP008")
}

// looksLikeClashYAML：内容是不是带 proxies 顶层键的 Clash YAML。
// fetchSubscription 里只对 YAML 跑 scanConfigYAML（未知顶层键提示），
// sing-box JSON 等新格式不跑，免得把 "outbounds" 这类合法键当“未知键”报出来。
func looksLikeClashYAML(data []byte) bool {
	var doc map[string]interface{}
	if err := yaml.Unmarshal(data, &doc); err != nil {
		return false
	}
	_, ok := doc["proxies"]
	return ok
}

// ---------- sing-box JSON ----------

// parseSingBoxJSON 解析 sing-box 配置：只取 outbounds 里的节点，
// 协议按 knownProxyTypes 映射（selector/urltest/direct/block/dns 等非节点出站跳过）。
func parseSingBoxJSON(data []byte) ([]interface{}, []string, error) {
	var doc map[string]interface{}
	if err := json.Unmarshal(data, &doc); err != nil {
		return nil, nil, err
	}
	raw, ok := doc["outbounds"].([]interface{})
	if !ok || len(raw) == 0 {
		return nil, nil, fmt.Errorf("不是 sing-box 配置（没有 outbounds）")
	}
	var proxies []interface{}
	var names []string
	skipped := 0
	for i, item := range raw {
		ob, ok := item.(map[string]interface{})
		if !ok {
			skipped++
			continue
		}
		typ, _ := ob["type"].(string)
		nt, ok := normalizeProxyType(typ)
		if !ok {
			skipped++
			logger.Printf("跳过不支持的 sing-box 出站 %q（类型 %s）", strVal(ob["tag"]), typ)
			continue
		}
		name := strVal(ob["tag"])
		if name == "" {
			name = fmt.Sprintf("节点-%d", i+1)
		}
		m := map[string]interface{}{"name": name, "type": nt}
		server, _ := ob["server"].(string)
		port, _ := toInt(ob["server_port"])
		m["server"] = server
		m["port"] = port
		switch nt {
		case "ss":
			m["cipher"] = strVal(ob["method"])
			m["password"] = strVal(ob["password"])
			if plugin := strVal(ob["plugin"]); plugin != "" {
				m["plugin"] = plugin
				if opts, ok := ob["plugin_opts"].(map[string]interface{}); ok && len(opts) > 0 {
					m["plugin-opts"] = opts
				}
			}
		case "vmess":
			m["uuid"] = strVal(ob["uuid"])
			if v, err := toInt(ob["alter_id"]); err == nil {
				m["alterId"] = v
			}
			if s := strVal(ob["security"]); s != "" {
				m["cipher"] = s
			}
		case "vless":
			m["uuid"] = strVal(ob["uuid"])
			if s := strVal(ob["flow"]); s != "" {
				m["flow"] = s
			}
		case "trojan":
			m["password"] = strVal(ob["password"])
		case "socks5":
			m["username"] = strVal(ob["username"])
			m["password"] = strVal(ob["password"])
		case "http":
			m["username"] = strVal(ob["username"])
			m["password"] = strVal(ob["password"])
		case "hysteria2":
			m["password"] = strVal(ob["password"])
			if v, ok := ob["obfs"].(map[string]interface{}); ok {
				if t := strVal(v["type"]); t != "" {
					m["obfs"] = t
				}
				if p := strVal(v["password"]); p != "" {
					m["obfs-password"] = p
				}
			} else if s := strVal(ob["obfs"]); s != "" {
				m["obfs"] = s
			}
			if p := strVal(ob["obfs_password"]); p != "" {
				m["obfs-password"] = p
			}
		case "tuic":
			m["uuid"] = strVal(ob["uuid"])
			m["password"] = strVal(ob["password"])
			if s := strVal(ob["congestion_control"]); s != "" {
				m["congestion-controller"] = s
			}
			if s := strVal(ob["udp_relay_mode"]); s != "" {
				m["udp-relay-mode"] = s
			}
		case "anytls":
			m["password"] = strVal(ob["password"])
		case "snell":
			m["psk"] = strVal(ob["psk"])
			if v, err := toInt(ob["version"]); err == nil {
				m["version"] = v
			}
			if v, ok := ob["obfs"].(map[string]interface{}); ok {
				opts := map[string]interface{}{}
				if t := strVal(v["type"]); t != "" {
					opts["mode"] = t
				}
				if h := strVal(v["host"]); h != "" {
					opts["host"] = h
				}
				if len(opts) > 0 {
					m["obfs-opts"] = opts
				}
			}
		}
		applySingBoxTLS(m, ob["tls"])
		applySingBoxTransport(m, ob["transport"])
		if err := validateProxyFields(nt, m); err != nil {
			skipped++
			logger.Printf("跳过 sing-box 节点 %q（协议 %s）: %v", name, typ, err)
			continue
		}
		names = append(names, name)
		proxies = append(proxies, m)
	}
	if skipped > 0 {
		logger.Printf("sing-box 解析：跳过 %d 个出站", skipped)
	}
	if len(proxies) == 0 {
		return nil, nil, fmt.Errorf("sing-box 配置里没有可用节点（跳过 %d 个）", skipped)
	}
	return proxies, names, nil
}

// applySingBoxTLS 把 sing-box 的 tls 对象（enabled/server_name/insecure/alpn/
// utls.fingerprint/reality）转成 mihomo 字段；tls 不是对象或没开就不动。
func applySingBoxTLS(m map[string]interface{}, tlsVal interface{}) {
	tlsMap, ok := tlsVal.(map[string]interface{})
	if !ok {
		return
	}
	enabled, _ := tlsMap["enabled"].(bool)
	if !enabled {
		return
	}
	m["tls"] = true
	if s := strVal(tlsMap["server_name"]); s != "" {
		m["servername"] = s
	}
	if v, _ := tlsMap["insecure"].(bool); v {
		m["skip-cert-verify"] = true
	}
	if arr, ok := tlsMap["alpn"].([]interface{}); ok && len(arr) > 0 {
		var alpn []string
		for _, a := range arr {
			if s, ok := a.(string); ok && s != "" {
				alpn = append(alpn, s)
			}
		}
		if len(alpn) > 0 {
			m["alpn"] = alpn
		}
	}
	if utls, ok := tlsMap["utls"].(map[string]interface{}); ok {
		if fp := strVal(utls["fingerprint"]); fp != "" {
			m["fingerprint"] = fp
		}
	}
	if reality, ok := tlsMap["reality"].(map[string]interface{}); ok {
		ro := map[string]interface{}{}
		if pk := strVal(reality["public_key"]); pk != "" {
			ro["public-key"] = pk
		}
		if sid := strVal(reality["short_id"]); sid != "" {
			ro["short-id"] = sid
		}
		if len(ro) > 0 {
			m["reality-opts"] = ro
		}
	}
}

// applySingBoxTransport 把 sing-box 的 transport 对象（ws/grpc/http）转成
// mihomo 的 ws-opts / grpc-opts / http-opts；没有 transport 就不动。
func applySingBoxTransport(m map[string]interface{}, trVal interface{}) {
	tr, ok := trVal.(map[string]interface{})
	if !ok {
		return
	}
	headers := map[string]string{}
	if h, ok := tr["headers"].(map[string]interface{}); ok {
		for k, v := range h {
			switch hv := v.(type) {
			case string:
				headers[k] = hv
			case []interface{}:
				if len(hv) > 0 {
					if s, ok := hv[0].(string); ok {
						headers[k] = s
					}
				}
			}
		}
	}
	switch strVal(tr["type"]) {
	case "ws":
		opts := map[string]interface{}{}
		if p := strVal(tr["path"]); p != "" {
			opts["path"] = p
		}
		if len(headers) > 0 {
			opts["headers"] = headers
		}
		if len(opts) > 0 {
			m["ws-opts"] = opts
		}
	case "grpc":
		if sn := strVal(tr["service_name"]); sn != "" {
			m["grpc-opts"] = map[string]interface{}{"grpc-service-name": sn}
		}
	case "http":
		opts := map[string]interface{}{}
		if p := strVal(tr["path"]); p != "" {
			opts["path"] = []string{p}
		}
		if len(headers) > 0 {
			opts["headers"] = headers
		}
		if len(opts) > 0 {
			m["http-opts"] = opts
		}
	}
}

// ---------- Surge / Loon / Quantumult X [Proxy] ----------

// parseSurgeProxySection 解析 Surge/Loon/QX 配置里的 [Proxy] 分段，
// 行格式：名字 = 类型, 服务器, 端口, key=value, …
// 注释行（# 或 // 开头）与空行跳过；[Proxy] 之后遇到下一个 [分段] 即结束。
func parseSurgeProxySection(data []byte) ([]interface{}, []string, error) {
	lines := strings.Split(string(data), "\n")
	inSection := false
	found := false
	var proxies []interface{}
	var names []string
	skipped := 0
	for _, raw := range lines {
		line := strings.TrimSpace(raw)
		if line == "" || strings.HasPrefix(line, "#") || strings.HasPrefix(line, "//") {
			continue
		}
		if strings.HasPrefix(line, "[") {
			if strings.EqualFold(line, "[Proxy]") {
				inSection = true
				found = true
			} else if inSection {
				break
			}
			continue
		}
		if !inSection {
			continue
		}
		eq := strings.Index(line, "=")
		if eq < 0 {
			skipped++
			continue
		}
		name := strings.TrimSpace(line[:eq])
		rest := strings.TrimSpace(line[eq+1:])
		if name == "" || rest == "" {
			skipped++
			continue
		}
		m, err := parseSurgeProxyLine(name, rest)
		if err != nil {
			skipped++
			logger.Printf("跳过 Surge/Loon/QX 节点 %q: %v", name, err)
			continue
		}
		names = append(names, name)
		proxies = append(proxies, m)
	}
	if !found {
		return nil, nil, fmt.Errorf("没有 [Proxy] 分段")
	}
	if skipped > 0 {
		logger.Printf("Surge/Loon/QX 解析：跳过 %d 行", skipped)
	}
	if len(proxies) == 0 {
		return nil, nil, fmt.Errorf("[Proxy] 里没有可用节点（跳过 %d 行）", skipped)
	}
	return proxies, names, nil
}

// parseSurgeProxyLine 解析一行 “类型, 服务器, 端口, key=value, …”。
func parseSurgeProxyLine(name, rest string) (map[string]interface{}, error) {
	parts := strings.Split(rest, ",")
	for i := range parts {
		parts[i] = strings.TrimSpace(parts[i])
	}
	if len(parts) < 3 {
		return nil, fmt.Errorf("格式不对（要 类型, 服务器, 端口）")
	}
	typ := strings.ToLower(parts[0])
	nt, ok := normalizeProxyType(typ)
	if !ok {
		return nil, fmt.Errorf("不支持的类型 %s", parts[0])
	}
	server := parts[1]
	port, err := strconv.Atoi(parts[2])
	if err != nil || port <= 0 || port > 65535 {
		return nil, fmt.Errorf("端口不对 %q", parts[2])
	}
	params := map[string]string{}
	for _, kv := range parts[3:] {
		kvs := strings.SplitN(kv, "=", 2)
		if len(kvs) != 2 {
			continue
		}
		params[strings.ToLower(strings.TrimSpace(kvs[0]))] = strings.Trim(strings.TrimSpace(kvs[1]), `"'`)
	}
	m := map[string]interface{}{"name": name, "type": nt, "server": server, "port": port}
	// TLS / SNI / 跳过证书校验（各协议通用）
	if params["tls"] == "true" || typ == "https" {
		m["tls"] = true
	}
	if sni := firstNonEmpty(params["sni"], params["servername"]); sni != "" {
		m["servername"] = sni
	}
	if params["skip-cert-verify"] == "true" {
		m["skip-cert-verify"] = true
	}
	if alpn := params["alpn"]; alpn != "" {
		m["alpn"] = strings.Split(alpn, ",")
	}
	if fp := params["fingerprint"]; fp != "" {
		m["fingerprint"] = fp
	}
	applySurgeNetwork(m, params)
	switch nt {
	case "ss":
		m["cipher"] = firstNonEmpty(params["encrypt-method"], params["cipher"], params["method"])
		m["password"] = params["password"]
		if obfs := params["obfs"]; obfs != "" {
			m["plugin"] = "obfs-local"
			opts := map[string]interface{}{"mode": obfs}
			if h := params["obfs-host"]; h != "" {
				opts["host"] = h
			}
			m["plugin-opts"] = opts
		}
	case "vmess":
		m["uuid"] = firstNonEmpty(params["username"], params["uuid"])
		if v := params["alterid"]; v != "" {
			if n, err := strconv.Atoi(v); err == nil {
				m["alterId"] = n
			}
		}
		if c := params["cipher"]; c != "" {
			m["cipher"] = c
		}
	case "vless":
		m["uuid"] = firstNonEmpty(params["username"], params["uuid"])
		if f := params["flow"]; f != "" {
			m["flow"] = f
		}
		if params["reality"] == "true" {
			ro := map[string]interface{}{}
			if pk := params["public-key"]; pk != "" {
				ro["public-key"] = pk
			}
			if sid := params["short-id"]; sid != "" {
				ro["short-id"] = sid
			}
			if len(ro) > 0 {
				m["reality-opts"] = ro
			}
		}
	case "trojan":
		m["password"] = params["password"]
	case "hysteria2":
		m["password"] = params["password"]
		if obfs := params["obfs"]; obfs != "" {
			m["obfs"] = obfs
		}
		if p := params["obfs-password"]; p != "" {
			m["obfs-password"] = p
		}
	case "tuic":
		m["uuid"] = firstNonEmpty(params["uuid"], params["username"])
		m["password"] = params["password"]
		if cc := firstNonEmpty(params["congestion-controller"], params["congestion_control"]); cc != "" {
			m["congestion-controller"] = cc
		}
		if urm := firstNonEmpty(params["udp-relay-mode"], params["udp_relay_mode"]); urm != "" {
			m["udp-relay-mode"] = urm
		}
	case "socks5", "http":
		m["username"] = params["username"]
		m["password"] = params["password"]
	case "snell":
		m["psk"] = params["psk"]
		if v := params["version"]; v != "" {
			if n, err := strconv.Atoi(v); err == nil {
				m["version"] = n
			}
		}
		if obfs := params["obfs"]; obfs != "" {
			opts := map[string]interface{}{"mode": obfs}
			if h := params["obfs-host"]; h != "" {
				opts["host"] = h
			}
			m["obfs-opts"] = opts
		}
	case "anytls":
		m["password"] = params["password"]
	}
	if err := validateProxyFields(nt, m); err != nil {
		return nil, err
	}
	return m, nil
}

// applySurgeNetwork：ws=true / network=ws|grpc 时拼 ws-opts / grpc-opts。
// ws-headers 是 "Host: example.com, User-Agent: x" 这种冒号分隔的串。
func applySurgeNetwork(m map[string]interface{}, params map[string]string) {
	network := params["network"]
	if network == "" && params["ws"] == "true" {
		network = "ws"
	}
	headers := map[string]string{}
	if wh := params["ws-headers"]; wh != "" {
		for _, h := range strings.Split(wh, ",") {
			kvs := strings.SplitN(strings.TrimSpace(h), ":", 2)
			if len(kvs) == 2 && strings.TrimSpace(kvs[0]) != "" {
				headers[strings.TrimSpace(kvs[0])] = strings.TrimSpace(kvs[1])
			}
		}
	}
	switch network {
	case "ws":
		opts := map[string]interface{}{}
		if p := params["ws-path"]; p != "" {
			opts["path"] = p
		}
		if len(headers) > 0 {
			opts["headers"] = headers
		}
		if len(opts) > 0 {
			m["ws-opts"] = opts
		}
		m["network"] = "ws"
	case "grpc":
		if sn := firstNonEmpty(params["grpc-service-name"], params["service-name"], params["service_name"]); sn != "" {
			m["grpc-opts"] = map[string]interface{}{"grpc-service-name": sn}
		}
		m["network"] = "grpc"
	}
}

// ---------- SIP008 ----------

// sip008Server 是 SIP008 里 servers 数组的一项（plugin_opts 可能是字符串也可能是对象）。
type sip008Server struct {
	Server     string          `json:"server"`
	ServerPort int             `json:"server_port"`
	Method     string          `json:"method"`
	Password   string          `json:"password"`
	Remarks    string          `json:"remarks"`
	Plugin     string          `json:"plugin"`
	PluginOpts json.RawMessage `json:"plugin_opts"`
}

// parseSIP008 解析 ss:// 链接：base64 解出来是含 servers 数组的 JSON 就逐个展开。
func parseSIP008(data []byte) ([]interface{}, []string, error) {
	s := strings.TrimSpace(string(data))
	if !strings.HasPrefix(strings.ToLower(s), "ss://") {
		return nil, nil, fmt.Errorf("不是 SIP008（不是 ss:// 链接）")
	}
	rest := s[len("ss://"):]
	if i := strings.Index(rest, "#"); i >= 0 {
		rest = rest[:i]
	}
	raw, err := b64decode(strings.TrimSpace(rest))
	if err != nil {
		return nil, nil, fmt.Errorf("SIP008 解码失败: %v", err)
	}
	var doc struct {
		Servers []sip008Server `json:"servers"`
	}
	if err := json.Unmarshal(raw, &doc); err != nil {
		return nil, nil, fmt.Errorf("SIP008 不是 JSON: %v", err)
	}
	if len(doc.Servers) == 0 {
		return nil, nil, fmt.Errorf("SIP008 里没有 servers")
	}
	var proxies []interface{}
	var names []string
	skipped := 0
	for i, sv := range doc.Servers {
		name := sv.Remarks
		if name == "" {
			name = fmt.Sprintf("SIP008-节点-%d", i+1)
		}
		m := map[string]interface{}{
			"name": name, "type": "ss", "server": sv.Server, "port": sv.ServerPort,
			"cipher": sv.Method, "password": sv.Password,
		}
		if sv.Plugin != "" {
			m["plugin"] = sv.Plugin
			if len(sv.PluginOpts) > 0 {
				var optsStr string
				if err := json.Unmarshal(sv.PluginOpts, &optsStr); err == nil {
					applySSPlugin(m, optsStr)
				} else {
					var optsMap map[string]interface{}
					if err := json.Unmarshal(sv.PluginOpts, &optsMap); err == nil && len(optsMap) > 0 {
						m["plugin-opts"] = optsMap
					}
				}
			}
		}
		if err := validateProxyFields("ss", m); err != nil {
			skipped++
			logger.Printf("跳过 SIP008 节点 %q: %v", name, err)
			continue
		}
		names = append(names, name)
		proxies = append(proxies, m)
	}
	if skipped > 0 {
		logger.Printf("SIP008 解析：跳过 %d 个节点", skipped)
	}
	if len(proxies) == 0 {
		return nil, nil, fmt.Errorf("SIP008 里没有可用节点（跳过 %d 个）", skipped)
	}
	return proxies, names, nil
}

// ---------- 小工具 ----------

func strVal(v interface{}) string {
	s, _ := v.(string)
	return s
}

func firstNonEmpty(vals ...string) string {
	for _, v := range vals {
		if v != "" {
			return v
		}
	}
	return ""
}
