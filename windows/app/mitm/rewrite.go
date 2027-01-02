package mitm

import (
	"bytes"
	"fmt"
	"net/http"
	"net/url"
	"os"
	"regexp"
	"strings"
	"sync"
)

// Manager 管理多个模块：解析、启用/停用、汇总 MITM 域名。
type Manager struct {
	mu      sync.Mutex
	modules map[string]*Module
	enabled map[string]bool
}

// NewManager 新建空管理器。
func NewManager() *Manager {
	return &Manager{modules: map[string]*Module{}, enabled: map[string]bool{}}
}

// Add 解析并加入一个模块。解析失败（Errors 非空）时模块照样存下来，
// 但默认不启用，调用方看 Status() 决定。
func (m *Manager) Add(name, content string) *Module {
	mod := Parse(name, content)
	m.mu.Lock()
	defer m.mu.Unlock()
	m.modules[name] = mod
	m.enabled[name] = len(mod.Errors) == 0
	return mod
}

// Remove 删掉一个模块。
func (m *Manager) Remove(name string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	delete(m.modules, name)
	delete(m.enabled, name)
}

// SetEnabled 启用/停用模块。failed 的模块不允许启用。
func (m *Manager) SetEnabled(name string, on bool) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	mod, ok := m.modules[name]
	if !ok {
		return fmt.Errorf("没有这个模块：%s", name)
	}
	if on && len(mod.Errors) > 0 {
		return fmt.Errorf("模块 %s 解析失败（%d 个错误），不能启用", name, len(mod.Errors))
	}
	m.enabled[name] = on
	return nil
}

// Get 取一个模块（不存在返回 nil）。
func (m *Manager) Get(name string) *Module {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.modules[name]
}

// List 列出全部模块名。
func (m *Manager) List() []string {
	m.mu.Lock()
	defer m.mu.Unlock()
	out := make([]string, 0, len(m.modules))
	for name := range m.modules {
		out = append(out, name)
	}
	return out
}

// EnabledModules 返回已启用的模块（按名字排序不保证，按加入顺序也不保证；
// 引擎按模块加入顺序应用规则，调用方如需定序应自行维护）。
func (m *Manager) EnabledModules() []*Module {
	m.mu.Lock()
	defer m.mu.Unlock()
	out := []*Module{}
	for name, mod := range m.modules {
		if m.enabled[name] {
			out = append(out, mod)
		}
	}
	return out
}

// Hostnames 汇总已启用模块的 MITM 域名（正向、排除、禁用三张表）。
func (m *Manager) Hostnames() (positive, excludes, disabled []string) {
	for _, mod := range m.EnabledModules() {
		positive = append(positive, mod.Hostnames...)
		excludes = append(excludes, mod.Excludes...)
		disabled = append(disabled, mod.Disabled...)
	}
	return positive, excludes, disabled
}

// MatchesMITM 判断 host 是否在已启用模块的 MITM 范围内。
func (m *Manager) MatchesMITM(host string) bool {
	positive, excludes, disabled := m.Hostnames()
	return MatchHostname(host, positive, excludes, disabled)
}

// ResolveHost 查 [Host] 映射（域名 -> IP），命中返回 IP。
func (m *Manager) ResolveHost(host string) (string, bool) {
	for _, mod := range m.EnabledModules() {
		if ip, ok := mod.Hosts[strings.ToLower(host)]; ok {
			return ip, true
		}
	}
	return "", false
}

// HTTPRequest 是引擎处理的请求模型（与 net/http 解耦，方便单测与复用）。
type HTTPRequest struct {
	Method string
	URL    string // 完整 URL，如 https://api.example.com/v1/feed?x=1
	Header http.Header
	Body   []byte
}

// HTTPResponse 是引擎处理的响应模型。
type HTTPResponse struct {
	Status     int
	Header     http.Header
	Body       []byte
	ContentTyp string
}

// RequestOutcome 是 ProcessRequest 的结果。
// Action：forward（原样放行）、reject（直接回包）、
// redirect（302/307）、maplocal（本地模拟响应）。
type RequestOutcome struct {
	Action   string
	Response *HTTPResponse // reject / maplocal 时非空
	NewURL   string        // 透明重写后的 URL（forward 时若被改写则非空）
	Header   http.Header   // 应用请求头重写后的头
}

// Engine 是重写引擎：对已启用模块按顺序应用规则。
// 语义（与 Surge/QuanX 一致）：URL 重写与 map-local 只取首条命中；
// Header 重写与 Body 重写全部执行，按顺序来。
type Engine struct {
	Manager     *Manager
	MaxBodySize int // Body 重写上限，默认 1MB；超了跳过 Body 重写
}

// DefaultMaxBodySize 是 Body 重写的默认上限。
const DefaultMaxBodySize = 1 << 20

func (e *Engine) maxBody() int {
	if e.MaxBodySize <= 0 {
		return DefaultMaxBodySize
	}
	return e.MaxBodySize
}

var gif1x1 = []byte{
	0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0x01, 0x00, 0x01, 0x00, 0x80, 0x00,
	0x00, 0x00, 0x00, 0x00, 0xff, 0xff, 0xff, 0x21, 0xf9, 0x04, 0x01, 0x00,
	0x00, 0x00, 0x00, 0x2c, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00,
	0x00, 0x02, 0x02, 0x44, 0x01, 0x00, 0x3b,
}

func rejectResponse(kind string) *HTTPResponse {
	switch kind {
	case "reject":
		return &HTTPResponse{Status: 404, Header: http.Header{}, Body: []byte{}}
	case "reject-200":
		return &HTTPResponse{Status: 200, Header: http.Header{}, Body: []byte{}}
	case "reject-img", "reject-tinygif":
		h := http.Header{}
		h.Set("Content-Type", "image/gif")
		return &HTTPResponse{Status: 200, Header: h, Body: gif1x1, ContentTyp: "image/gif"}
	case "reject-dict":
		h := http.Header{}
		h.Set("Content-Type", "application/json")
		return &HTTPResponse{Status: 200, Header: h, Body: []byte("{}"), ContentTyp: "application/json"}
	case "reject-array":
		h := http.Header{}
		h.Set("Content-Type", "application/json")
		return &HTTPResponse{Status: 200, Header: h, Body: []byte("[]"), ContentTyp: "application/json"}
	default:
		return &HTTPResponse{Status: 404, Header: http.Header{}, Body: []byte{}}
	}
}

// MatchRules 只做规则匹配、不改动任何内容：返回命中 req 的规则标签
// （v3.0 “只看不改”：Flows 页用它标出命中规则的请求，真正的改写与
// 断点不在本版做）。语义与 ProcessRequest/ProcessResponse 的匹配
// 顺序一致：URL 重写与 map-local 只取首条命中，Header/Body 全部列出。
// respContentType 为空时不匹配 Body 规则（不知道响应类型）。
func (e *Engine) MatchRules(req *HTTPRequest, respContentType string) []string {
	var out []string
	mods := e.Manager.EnabledModules()

	// 1. URL 重写：首条命中即停。
outerURL:
	for _, mod := range mods {
		for _, r := range mod.URLRewrites {
			if !r.Pattern.MatchString(req.URL) {
				continue
			}
			out = append(out, mod.Name+" · URL重写 "+r.RawPattern+" → "+r.Kind)
			break outerURL
		}
	}
	// 2. 请求头重写：全部列出。
	for _, mod := range mods {
		for _, hr := range mod.HeaderRws {
			if hr.Direction != "http-request" {
				continue
			}
			if !hr.Pattern.MatchString(req.URL) {
				continue
			}
			out = append(out, mod.Name+" · 请求头重写 "+hr.RawPattern+" ("+hr.Op+")")
		}
	}
	// 3. map-local：首条命中即停。
outerMap:
	for _, mod := range mods {
		for _, ml := range mod.MapLocals {
			if !ml.Pattern.MatchString(req.URL) {
				continue
			}
			out = append(out, mod.Name+" · 本地映射 "+ml.RawPattern)
			break outerMap
		}
	}
	// 4. 响应头重写：全部列出。
	for _, mod := range mods {
		for _, hr := range mod.HeaderRws {
			if hr.Direction != "http-response" {
				continue
			}
			if !hr.Pattern.MatchString(req.URL) {
				continue
			}
			out = append(out, mod.Name+" · 响应头重写 "+hr.RawPattern+" ("+hr.Op+")")
		}
	}
	// 5. Body 重写：只在文本类响应上匹配。
	if respContentType != "" && isTextContent(respContentType) {
		for _, mod := range mods {
			for _, br := range mod.BodyRws {
				if br.Direction != "http-response" {
					continue
				}
				if !br.Pattern.MatchString(req.URL) {
					continue
				}
				out = append(out, mod.Name+" · Body重写 "+br.RawPattern+" ("+br.Op+")")
			}
		}
	}
	if out == nil {
		out = []string{}
	}
	return out
}

// ProcessRequest 对请求应用 URL 重写、请求头重写、map-local。
func (e *Engine) ProcessRequest(req *HTTPRequest) *RequestOutcome {
	hdr := req.Header.Clone()
	if hdr == nil {
		hdr = http.Header{}
	}
	out := &RequestOutcome{Action: "forward", NewURL: req.URL, Header: hdr}
	mods := e.Manager.EnabledModules()

	// 1. URL 重写：首条命中即停。透明重写只替换匹配到的部分，其余保留
	//    （与 Surge 一致：pattern 不带 .* 时只换匹配段）。
	for _, mod := range mods {
		matched := false
		for _, r := range mod.URLRewrites {
			if !r.Pattern.MatchString(req.URL) {
				continue
			}
			matched = true
			switch r.Kind {
			case "reject", "reject-200", "reject-img", "reject-tinygif", "reject-dict", "reject-array":
				out.Action = "reject"
				out.Response = rejectResponse(r.Kind)
			case "302", "307":
				status := 302
				if r.Kind == "307" {
					status = 307
				}
				target := r.Pattern.ReplaceAllString(req.URL, r.Replacement)
				h := http.Header{}
				h.Set("Location", target)
				out.Action = "redirect"
				out.Response = &HTTPResponse{Status: status, Header: h, Body: []byte{}}
			case "header":
				out.NewURL = r.Pattern.ReplaceAllString(req.URL, r.Replacement)
				// 透明重写后 Host 头要跟上新地址。
				if u, err := url.Parse(out.NewURL); err == nil && u.Host != "" {
					hdr.Set("Host", u.Host)
				}
			}
			break
		}
		if matched {
			break
		}
	}
	if out.Action == "reject" || out.Action == "redirect" {
		return out
	}

	// 2. 请求头重写：全部执行。
	for _, mod := range mods {
		for _, hr := range mod.HeaderRws {
			if hr.Direction != "http-request" {
				continue
			}
			if !hr.Pattern.MatchString(req.URL) {
				continue
			}
			applyHeaderRewrite(hdr, hr)
		}
	}

	// 3. map-local：首条命中即停。
	for _, mod := range mods {
		for _, ml := range mod.MapLocals {
			if !ml.Pattern.MatchString(req.URL) {
				continue
			}
			body := ml.Body
			ct := ml.ContentTyp
			if ml.FilePath != "" {
				data, err := os.ReadFile(ml.FilePath)
				if err != nil {
					out.Action = "reject"
					out.Response = &HTTPResponse{Status: 404, Header: http.Header{}, Body: []byte("map-local 文件读不到")}
					return out
				}
				if len(data) > DefaultMaxBodySize {
					out.Action = "reject"
					out.Response = &HTTPResponse{Status: 413, Header: http.Header{}, Body: []byte("map-local 文件超过 1MB")}
					return out
				}
				body = data
			}
			h := http.Header{}
			if ct != "" {
				h.Set("Content-Type", ct)
			}
			out.Action = "maplocal"
			out.Response = &HTTPResponse{Status: ml.Status, Header: h, Body: body, ContentTyp: ct}
			return out
		}
	}
	return out
}

// ProcessResponse 对响应应用响应头重写与 Body 重写。
// 只有文本类 Content-Type 才做 Body 重写；二进制与超大体直接跳过。
func (e *Engine) ProcessResponse(req *HTTPRequest, resp *HTTPResponse) *HTTPResponse {
	hdr := resp.Header.Clone()
	if hdr == nil {
		hdr = http.Header{}
	}
	out := &HTTPResponse{Status: resp.Status, Header: hdr, Body: resp.Body, ContentTyp: resp.ContentTyp}
	mods := e.Manager.EnabledModules()

	for _, mod := range mods {
		for _, hr := range mod.HeaderRws {
			if hr.Direction != "http-response" {
				continue
			}
			if !hr.Pattern.MatchString(req.URL) {
				continue
			}
			applyHeaderRewrite(hdr, hr)
		}
	}

	ct := out.ContentTyp
	if ct == "" {
		ct = hdr.Get("Content-Type")
	}
	if isTextContent(ct) && len(out.Body) <= e.maxBody() {
		body := string(out.Body)
		for _, mod := range mods {
			for _, br := range mod.BodyRws {
				if br.Direction != "http-response" {
					continue
				}
				if !br.Pattern.MatchString(req.URL) {
					continue
				}
				switch br.Op {
				case "body-replace":
					body = strings.ReplaceAll(body, br.Regex, br.Replacement)
				case "body-replace-regex":
					if re, err := regexp.Compile(br.Regex); err == nil {
						body = re.ReplaceAllString(body, br.Replacement)
					}
				}
			}
		}
		out.Body = []byte(body)
		hdr.Del("Content-Length")
	}
	return out
}

func isTextContent(ct string) bool {
	ct = strings.ToLower(strings.TrimSpace(ct))
	if i := strings.Index(ct, ";"); i >= 0 {
		ct = strings.TrimSpace(ct[:i])
	}
	switch ct {
	case "text/plain", "text/html", "text/css", "text/javascript",
		"application/json", "application/javascript", "application/xml",
		"text/xml", "application/x-www-form-urlencoded":
		return true
	}
	return strings.HasPrefix(ct, "text/") || strings.HasSuffix(ct, "+json")
}

// applyHeaderRewrite 执行一条头重写。Content-Length / Transfer-Encoding
// 不允许改（会破坏分帧），直接跳过。
func applyHeaderRewrite(hdr http.Header, hr HeaderRewrite) {
	switch hr.Op {
	case "header-add":
		if isFramingHeader(hr.Field) {
			return
		}
		hdr.Add(hr.Field, hr.Value)
	case "header-del":
		if isFramingHeader(hr.Field) {
			return
		}
		hdr.Del(hr.Field)
	case "header-replace":
		if isFramingHeader(hr.Field) {
			return
		}
		if _, ok := hdr[http.CanonicalHeaderKey(hr.Field)]; ok {
			hdr.Set(hr.Field, hr.Value)
		}
	case "header-replace-regex":
		if isFramingHeader(hr.Field) {
			return
		}
		re, err := regexp.Compile(hr.Regex)
		if err != nil {
			return
		}
		if vals, ok := hdr[http.CanonicalHeaderKey(hr.Field)]; ok {
			for i, v := range vals {
				vals[i] = re.ReplaceAllString(v, hr.Replacement)
			}
			hdr[http.CanonicalHeaderKey(hr.Field)] = vals
		}
	case "raw-regex":
		// QuanX 的 (\r\n) 写法：对原始头块做正则替换再解析回来。
		raw := serializeHeaders(hdr)
		re, err := regexp.Compile(hr.RawRegex)
		if err != nil {
			return
		}
		raw = re.ReplaceAllString(raw, hr.RawRepl)
		nh := parseHeaderBlock(raw)
		for k := range hdr {
			delete(hdr, k)
		}
		for k, vs := range nh {
			hdr[k] = vs
		}
	}
}

func isFramingHeader(field string) bool {
	f := strings.ToLower(strings.TrimSpace(field))
	return f == "content-length" || f == "transfer-encoding"
}

func serializeHeaders(hdr http.Header) string {
	var b bytes.Buffer
	for k, vs := range hdr {
		for _, v := range vs {
			b.WriteString(k)
			b.WriteString(": ")
			b.WriteString(v)
			b.WriteString("\r\n")
		}
	}
	return b.String()
}

func parseHeaderBlock(raw string) http.Header {
	hdr := http.Header{}
	for _, line := range strings.Split(raw, "\r\n") {
		if line == "" {
			continue
		}
		k, v, ok := strings.Cut(line, ":")
		if !ok {
			continue
		}
		hdr.Add(strings.TrimSpace(k), strings.TrimSpace(v))
	}
	return hdr
}
