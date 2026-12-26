// Package mitm 解析并执行与 Surge / Quantumult X / Stash 兼容的 MITM 模块。
//
// 只做解析 + 校验 + 管理 + 可安全落地的重写子集（URL 重写、Header 重写、
// Body 正则替换、map-local、hosts 映射）。脚本（Script）只解析不执行：
// 执行需要内嵌 JS 引擎（Go 侧是 goja、安卓侧是 QuickJS JNI），本版未引入，
// 见 README.md 的缺口清单。
//
// 安全红线：
//   - TLS 拦截默认关闭，只有用户明确安装自签 CA 后才开（见 proxy.go）；
//   - 抓到的请求/响应内容只留本机，绝不上传；日志只记计数与主机名，
//     不记 URL 查询串、不记任何请求体/响应体；
//   - 订阅只走 HTTPS 与本模块无关，但模块里的远程脚本 URL 也只接受
//     https（http 脚本 URL 视为解析错误）。
package mitm

import (
	"fmt"
	"net/netip"
	"regexp"
	"strconv"
	"strings"
)

// Format 是模块文件的来源格式。Stash 的模块与 Surge 同格式，归为 Surge。
type Format int

const (
	FormatUnknown Format = iota
	FormatSurge          // Surge / Stash（.sgmodule）
	FormatQuanX          // Quantumult X（[rewrite_local] / [mitm]）
)

func (f Format) String() string {
	switch f {
	case FormatSurge:
		return "surge"
	case FormatQuanX:
		return "quantumult-x"
	default:
		return "unknown"
	}
}

// ParseError 是一条解析错误（带行号）。解析是宽容的：一条规则错了只记
// 错误、跳过该规则，不让整个模块报废；但 Module.Status() 会是 failed。
type ParseError struct {
	Line int
	Msg  string
}

func (e ParseError) Error() string { return fmt.Sprintf("第 %d 行：%s", e.Line, e.Msg) }

// URLRewrite 是一条 URL 重写规则（Surge [URL Rewrite] / QuanX rewrite_local）。
// Kind：reject、reject-200、reject-img、reject-tinygif、reject-dict、
// reject-array、302、307、header（透明重写，默认）。
type URLRewrite struct {
	RawPattern  string
	Pattern     *regexp.Regexp
	Replacement string
	Kind        string
	Line        int
}

// HeaderRewrite 是一条 Header 重写规则（Surge [Header Rewrite] /
// QuanX rewrite_local 的 request-header / response-header）。
// Op：header-add、header-del、header-replace、header-replace-regex、
// raw-regex（QuanX 的 (\r\n) 形式，见 RawRegex）。
type HeaderRewrite struct {
	Direction   string // http-request 或 http-response
	RawPattern  string
	Pattern     *regexp.Regexp
	Op          string
	Field       string
	Value       string // header-add / header-replace 的新值
	Regex       string // header-replace-regex 的正则
	Replacement string // header-replace-regex 的替换模板
	RawRegex    string // raw-regex：对原始头块做的正则
	RawRepl     string // raw-regex：替换模板
	Line        int
}

// BodyRewrite 是一条 Body 正则替换规则（Surge [Body Rewrite]）。
type BodyRewrite struct {
	Direction   string // http-response（目前只做响应体）
	RawPattern  string
	Pattern     *regexp.Regexp
	Op          string // body-replace（字面）或 body-replace-regex
	Regex       string
	Replacement string
	Line        int
}

// MapLocal 是一条本地映射（Surge [Map Local] / QuanX script-echo-response）。
type MapLocal struct {
	RawPattern string
	Pattern    *regexp.Regexp
	Status     int
	Body       []byte
	ContentTyp string
	FilePath   string // 非空时表示返回该文件内容（运行时读取，限 1MB）
	Line       int
}

// ScriptRef 是一条脚本引用。Executable 恒为 false：本版只解析、不执行
// 也不下载脚本（执行需要 JS 引擎，见 README.md）。
type ScriptRef struct {
	Name         string
	Type         string // http-request / http-response / cron / event / generic 等
	RawPattern   string
	Pattern      *regexp.Regexp
	ScriptPath   string // 本地相对路径，或 https URL（http 一律拒绝）
	RequiresBody bool
	Timeout      int // 秒，0 表示未指定
	Executable   bool
	Line         int
}

// Module 是一个解析好的模块文件。
type Module struct {
	Name        string
	Desc        string
	Author      string
	Icon        string
	Format      Format
	Hostnames   []string // MITM 正向域名（含 *. 前缀与 *）
	Excludes    []string // MITM 里 - 前缀的排除域名
	Disabled    []string // hostname-disabled
	General     map[string]string
	URLRewrites []URLRewrite
	HeaderRws   []HeaderRewrite
	BodyRws     []BodyRewrite
	MapLocals   []MapLocal
	Scripts     []ScriptRef
	Hosts       map[string]string
	Rules       []string // [Rule] 原始行（路由是 mihomo 核心的事，这里只存不执行）
	Warnings    []string // 不致命的问题（如不支持的语法、未展开的 arguments）
	Errors      []ParseError
}

// Status 是模块状态：ok / failed（有解析错误）。failed 的模块不启用。
func (m *Module) Status() string {
	if len(m.Errors) > 0 {
		return "failed"
	}
	return "ok"
}

// Parse 解析一份模块文件内容。name 为模块名（用于报错与管理）。
func Parse(name, content string) *Module {
	p := &parser{mod: &Module{Name: name, General: map[string]string{}, Hosts: map[string]string{}}}
	p.parse(content)
	return p.mod
}

type parser struct {
	mod     *Module
	section string // 当前小节（小写）
	seenQ   bool   // 见过 QuanX 特征
}

var rejectKinds = map[string]bool{
	"reject": true, "reject-200": true, "reject-img": true,
	"reject-tinygif": true, "reject-dict": true, "reject-array": true,
}

func (p *parser) parse(content string) {
	content = strings.ReplaceAll(content, "\r\n", "\n")
	lines := strings.Split(content, "\n")
	for i, raw := range lines {
		ln := i + 1
		line := strings.TrimSpace(raw)
		// 元数据 #!name= 等必须先于通用注释判断：它也以 # 开头。
		if strings.HasPrefix(line, "#!") {
			p.meta(line, ln)
			continue
		}
		if line == "" || strings.HasPrefix(line, "#") || strings.HasPrefix(line, ";") || strings.HasPrefix(line, "//") {
			continue
		}
		// 小节头 [xxx]
		if strings.HasPrefix(line, "[") && strings.HasSuffix(line, "]") {
			p.section = strings.ToLower(strings.TrimSpace(line[1 : len(line)-1]))
			// 注意：[MITM] 小写后也是 "mitm"，不能拿它当 QuanX 特征；
			// QuanX 的特征是 [rewrite_local] / [filter_local]。
			if p.section == "rewrite_local" || p.section == "filter_local" {
				p.seenQ = true
			}
			continue
		}
		p.dispatch(line, ln)
	}
	if p.seenQ && p.mod.Format == FormatUnknown {
		p.mod.Format = FormatQuanX
	}
	if p.mod.Format == FormatUnknown {
		p.mod.Format = FormatSurge
	}
	if strings.Contains(content, "{{{") {
		p.mod.Warnings = append(p.mod.Warnings, "模块含 {{{arguments}}} 占位符，未做参数展开：启用前需先填参数值")
	}
}

func (p *parser) meta(line string, ln int) {
	kv := strings.TrimPrefix(line, "#!")
	k, v, ok := strings.Cut(kv, "=")
	if !ok {
		return
	}
	switch strings.ToLower(strings.TrimSpace(k)) {
	case "name":
		p.mod.Name = strings.TrimSpace(v)
	case "desc":
		p.mod.Desc = strings.TrimSpace(v)
	case "author":
		p.mod.Author = strings.TrimSpace(v)
	case "icon":
		p.mod.Icon = strings.TrimSpace(v)
	case "arguments":
		p.mod.Warnings = append(p.mod.Warnings, fmt.Sprintf("第 %d 行：#!arguments 声明的参数未展开，模块按原样解析", ln))
	}
}

func (p *parser) err(ln int, format string, args ...any) {
	p.mod.Errors = append(p.mod.Errors, ParseError{Line: ln, Msg: fmt.Sprintf(format, args...)})
}

func (p *parser) warn(format string, args ...any) {
	p.mod.Warnings = append(p.mod.Warnings, fmt.Sprintf(format, args...))
}

func (p *parser) compile(pattern string, ln int) *regexp.Regexp {
	re, err := regexp.Compile(pattern)
	if err != nil {
		p.err(ln, "正则编译失败 %q：%v（Go 用 RE2，不支持前瞻/后顾等 ICU 语法）", pattern, err)
		return nil
	}
	return re
}

func (p *parser) dispatch(line string, ln int) {
	switch p.section {
	case "mitm":
		p.mitm(line, ln)
	case "url rewrite", "rewrite":
		if p.seenQ {
			p.quanxRewrite(line, ln)
		} else {
			p.surgeURLRewrite(line, ln)
		}
	case "rewrite_local":
		p.quanxRewrite(line, ln)
	case "header rewrite":
		p.headerRewrite(line, ln)
	case "body rewrite":
		p.bodyRewrite(line, ln)
	case "map local":
		p.mapLocal(line, ln)
	case "script":
		p.script(line, ln)
	case "host":
		p.host(line, ln)
	case "rule":
		p.mod.Rules = append(p.mod.Rules, line)
	case "general":
		p.general(line, ln)
	case "filter_local":
		p.mod.Rules = append(p.mod.Rules, line)
		p.warn("第 %d 行：[filter_local] 规则只记录不执行（主机级过滤不在本版重写范围）", ln)
	default:
		// 没有小节头的裸行：按 Surge [URL Rewrite] 猜一次，猜不中就警告。
		if p.section == "" {
			p.surgeURLRewrite(line, ln)
			return
		}
		p.warn("第 %d 行：未知小节 [%s]，该行已忽略", ln, p.section)
	}
}

func (p *parser) general(line string, ln int) {
	k, v, ok := strings.Cut(line, "=")
	if !ok {
		p.err(ln, "[General] 行格式不对，应为 key = value：%q", line)
		return
	}
	p.mod.General[strings.TrimSpace(k)] = strings.TrimSpace(stripInlineComment(v))
}

func (p *parser) mitm(line string, ln int) {
	k, v, ok := strings.Cut(line, "=")
	if !ok {
		p.err(ln, "[MITM] 行格式不对，应为 key = value：%q", line)
		return
	}
	key := strings.ToLower(strings.TrimSpace(k))
	val := strings.TrimSpace(stripInlineComment(v))
	switch key {
	case "hostname", "hostname-disabled":
		// 支持 %APPEND% / %INSERT% 前缀（模块里是追加语义，这里只取列表本身）
		val = strings.TrimSpace(strings.TrimPrefix(strings.TrimPrefix(val, "%APPEND%"), "%INSERT%"))
		hosts := splitComma(val)
		for _, h := range hosts {
			if h == "" {
				continue
			}
			if !validHostnamePattern(h) {
				p.err(ln, "域名格式不对：%q（可用 *、*.example.com、example.com，- 前缀表示排除）", h)
				continue
			}
			if strings.HasPrefix(h, "-") {
				p.mod.Excludes = append(p.mod.Excludes, strings.TrimPrefix(h, "-"))
			} else if key == "hostname-disabled" {
				p.mod.Disabled = append(p.mod.Disabled, h)
			} else {
				p.mod.Hostnames = append(p.mod.Hostnames, h)
			}
		}
	case "enable", "h2", "skip-server-cert-verify", "ca-p12", "ca-passphrase":
		// 记录但不执行：skip-server-cert-verify 涉及安全，永不由模块开启。
		if key == "skip-server-cert-verify" {
			p.warn("第 %d 行：skip-server-cert-verify 被模块要求，已忽略（只能由用户在设置里手动开）", ln)
		}
		p.mod.General["mitm."+key] = val
	default:
		p.mod.General["mitm."+key] = val
	}
}

func (p *parser) host(line string, ln int) {
	k, v, ok := strings.Cut(line, "=")
	if !ok {
		p.err(ln, "[Host] 行格式不对，应为 域名 = IP：%q", line)
		return
	}
	domain := strings.TrimSpace(k)
	ip := strings.TrimSpace(stripInlineComment(v))
	if !validHostnamePattern(domain) || strings.HasPrefix(domain, "-") {
		p.err(ln, "[Host] 域名格式不对：%q", domain)
		return
	}
	if _, err := netip.ParseAddr(ip); err != nil {
		p.err(ln, "[Host] IP 格式不对：%q", ip)
		return
	}
	p.mod.Hosts[domain] = ip
}

// surgeURLRewrite 解析 Surge [URL Rewrite] 行：
// pattern replacement type（type 可省，默认 header；两字段时第二字段是
// reject 家族则为拒绝，否则为透明重写目标）。
func (p *parser) surgeURLRewrite(line string, ln int) {
	fields := splitQuoted(line)
	if len(fields) < 2 || len(fields) > 3 {
		p.err(ln, "[URL Rewrite] 行格式不对，应为“正则 目标 [类型]”：%q", line)
		return
	}
	pattern := unquote(fields[0])
	kind := "header"
	repl := ""
	switch len(fields) {
	case 2:
		if rejectKinds[fields[1]] {
			kind = fields[1]
		} else {
			repl = fields[1]
		}
	case 3:
		repl = fields[1]
		kind = fields[2]
	}
	if repl == "-" {
		repl = ""
	}
	if !rejectKinds[kind] && kind != "302" && kind != "307" && kind != "header" {
		p.err(ln, "[URL Rewrite] 未知的重写类型 %q（可用 reject 家族 / 302 / 307 / header）：%q", kind, line)
		return
	}
	re := p.compile(pattern, ln)
	if re == nil {
		return
	}
	p.mod.URLRewrites = append(p.mod.URLRewrites, URLRewrite{
		RawPattern: pattern, Pattern: re, Replacement: repl, Kind: kind, Line: ln,
	})
}

// quanxRewrite 解析 QuanX [rewrite_local] 行：pattern url <动词> [参数...]。
func (p *parser) quanxRewrite(line string, ln int) {
	fields := splitQuoted(line)
	if len(fields) < 3 || fields[1] != "url" {
		p.err(ln, "[rewrite_local] 行格式不对，应为“正则 url 动词 [参数]”：%q", line)
		return
	}
	pattern := unquote(fields[0])
	verb := fields[2]
	rest := fields[3:]
	switch {
	case rejectKinds[verb]:
		re := p.compile(pattern, ln)
		if re == nil {
			return
		}
		p.mod.URLRewrites = append(p.mod.URLRewrites, URLRewrite{RawPattern: pattern, Pattern: re, Kind: verb, Line: ln})
	case verb == "302" || verb == "307":
		if len(rest) < 1 {
			p.err(ln, "[rewrite_local] %s 缺少跳转目标：%q", verb, line)
			return
		}
		re := p.compile(pattern, ln)
		if re == nil {
			return
		}
		p.mod.URLRewrites = append(p.mod.URLRewrites, URLRewrite{RawPattern: pattern, Pattern: re, Replacement: rest[0], Kind: verb, Line: ln})
	case strings.HasPrefix(verb, "script-"):
		p.quanxScript(pattern, verb, rest, line, ln)
	case verb == "request-header" || verb == "response-header":
		p.quanxHeader(pattern, verb, rest, line, ln)
	case verb == "request-body" || verb == "response-body":
		// response-body / request-body：两参数时按正则替换处理。
		if len(rest) < 2 {
			p.warn("第 %d 行：%s 参数不足，已忽略：%q", ln, verb, line)
			return
		}
		re := p.compile(pattern, ln)
		if re == nil {
			return
		}
		dir := "http-request"
		if verb == "response-body" {
			dir = "http-response"
		}
		p.mod.BodyRws = append(p.mod.BodyRws, BodyRewrite{
			Direction: dir, RawPattern: pattern, Pattern: re,
			Op: "body-replace-regex", Regex: rest[0], Replacement: rest[1], Line: ln,
		})
	default:
		p.warn("第 %d 行：不支持的 rewrite_local 动词 %q，已忽略", ln, verb)
	}
}

func (p *parser) quanxScript(pattern, verb string, rest []string, line string, ln int) {
	if verb == "script-echo-response" {
		// script-echo-response <状态码> [body...]：本地模拟响应。
		status := 200
		body := ""
		if len(rest) > 0 {
			if n, err := strconv.Atoi(rest[0]); err == nil {
				status = n
				body = strings.Join(rest[1:], " ")
			} else {
				body = strings.Join(rest, " ")
			}
		}
		re := p.compile(pattern, ln)
		if re == nil {
			return
		}
		ct := "text/plain"
		if strings.HasPrefix(strings.TrimSpace(body), "{") || strings.HasPrefix(strings.TrimSpace(body), "[") {
			ct = "application/json"
		}
		p.mod.MapLocals = append(p.mod.MapLocals, MapLocal{
			RawPattern: pattern, Pattern: re, Status: status,
			Body: []byte(body), ContentTyp: ct, Line: ln,
		})
		return
	}
	if len(rest) < 1 {
		p.err(ln, "[rewrite_local] %s 缺少脚本地址：%q", verb, line)
		return
	}
	re := p.compile(pattern, ln)
	if re == nil {
		return
	}
	kind := verb // script-request-body / script-response-body / script-request-header / script-response-header
	p.mod.Scripts = append(p.mod.Scripts, ScriptRef{
		Type: kind, RawPattern: pattern, Pattern: re,
		ScriptPath: rest[0], Executable: false, Line: ln,
	})
}

// quanxHeader 解析 QuanX 的头重写：
// pattern url request-header <正则> request-header <替换>
// 正则通常是 (\r\n)Name:.+(\r\n) 的形式。
func (p *parser) quanxHeader(pattern, verb string, rest []string, line string, ln int) {
	if len(rest) < 3 || rest[1] != "request-header" && rest[1] != "response-header" {
		p.err(ln, "[rewrite_local] %s 头重写格式不对，应为“正则 request-header 替换”：%q", verb, line)
		return
	}
	re := p.compile(pattern, ln)
	if re == nil {
		return
	}
	dir := "http-request"
	if verb == "response-header" {
		dir = "http-response"
	}
	// 常见形式 (\r\n)Name:.+(\r\n) + $1Name: 新值$2：尽量解析成结构化规则。
	// 注意替换值里可能含空格（"QuanXTest/1.0$2" 前有空格），要把剩余字段拼回来。
	rawRe, rawRepl := rest[0], strings.Join(rest[2:], " ")
	if field, value, ok := parseQuanXHeaderTrick(rawRe, rawRepl); ok {
		p.mod.HeaderRws = append(p.mod.HeaderRws, HeaderRewrite{
			Direction: dir, RawPattern: pattern, Pattern: re,
			Op: "header-replace", Field: field, Value: value, Line: ln,
		})
		return
	}
	p.mod.HeaderRws = append(p.mod.HeaderRws, HeaderRewrite{
		Direction: dir, RawPattern: pattern, Pattern: re,
		Op: "raw-regex", RawRegex: rawRe, RawRepl: rawRepl, Line: ln,
	})
}

// quanxCRLFText 是 QuanX 头重写惯用写法里的括号 + 反斜杠 r + 反斜杠 n
// ——4 个字面字符（反斜杠、r、反斜杠、n），不是真的回车换行。
// 用字节值拼出来，避免源码里的转义歧义。
var quanxCRLFText = "(" + string([]byte{92, 114, 92, 110}) + ")"

// parseQuanXHeaderTrick 解析 QuanX 头重写惯用写法，拆成结构化的字段名与新值。
func parseQuanXHeaderTrick(rawRe, rawRepl string) (field, value string, ok bool) {
	if !strings.HasPrefix(rawRe, quanxCRLFText) {
		return "", "", false
	}
	rest := strings.TrimPrefix(rawRe, quanxCRLFText)
	name, tail, found := strings.Cut(rest, ":")
	if !found {
		return "", "", false
	}
	name = strings.TrimSpace(name)
	if name == "" || !strings.Contains(tail, ".+") {
		return "", "", false
	}
	// rawRepl 形如 $1User-Agent: xxx$2
	repl := rawRepl
	repl = strings.TrimPrefix(repl, "$1")
	repl = strings.TrimSuffix(repl, "$2")
	f2, v2, found2 := strings.Cut(repl, ":")
	if !found2 || strings.TrimSpace(f2) != name {
		return "", "", false
	}
	return name, strings.TrimSpace(v2), true
}

// headerRewrite 解析 Surge [Header Rewrite] 行：
// [http-request|http-response] pattern op field [value [regex replacement]]
func (p *parser) headerRewrite(line string, ln int) {
	fields := splitQuoted(line)
	dir := "http-request"
	if len(fields) > 0 && (fields[0] == "http-request" || fields[0] == "http-response") {
		dir = fields[0]
		fields = fields[1:]
	}
	if len(fields) < 3 {
		p.err(ln, "[Header Rewrite] 行格式不对，应为“[方向] 正则 操作 字段 [值]”：%q", line)
		return
	}
	pattern, op, field := unquote(fields[0]), fields[1], fields[2]
	switch op {
	case "header-add", "header-del", "header-replace", "header-replace-regex":
	default:
		p.err(ln, "[Header Rewrite] 未知的操作 %q（可用 header-add / header-del / header-replace / header-replace-regex）：%q", op, line)
		return
	}
	if op == "header-add" || op == "header-replace" {
		if len(fields) < 4 {
			p.err(ln, "[Header Rewrite] %s 缺少新值：%q", op, line)
			return
		}
	}
	if op == "header-replace-regex" && len(fields) < 5 {
		p.err(ln, "[Header Rewrite] header-replace-regex 缺少正则与替换模板：%q", line)
		return
	}
	re := p.compile(pattern, ln)
	if re == nil {
		return
	}
	hr := HeaderRewrite{Direction: dir, RawPattern: pattern, Pattern: re, Op: op, Field: field, Line: ln}
	if len(fields) >= 4 {
		hr.Value = fields[3]
	}
	if op == "header-replace-regex" {
		hr.Regex, hr.Replacement = fields[3], fields[4]
	}
	p.mod.HeaderRws = append(p.mod.HeaderRws, hr)
}

// bodyRewrite 解析 Surge [Body Rewrite] 行：
// [http-response] pattern body-replace-regex regex replacement
// 或 pattern body-replace old new（字面替换）。
func (p *parser) bodyRewrite(line string, ln int) {
	fields := splitQuoted(line)
	dir := "http-response"
	if len(fields) > 0 && (fields[0] == "http-request" || fields[0] == "http-response") {
		dir = fields[0]
		fields = fields[1:]
	}
	if len(fields) < 2 {
		p.err(ln, "[Body Rewrite] 行格式不对：%q", line)
		return
	}
	pattern, op := unquote(fields[0]), fields[1]
	switch op {
	case "body-replace-regex":
		if len(fields) < 4 {
			p.err(ln, "[Body Rewrite] body-replace-regex 缺少正则与替换模板：%q", line)
			return
		}
		re := p.compile(pattern, ln)
		if re == nil {
			return
		}
		p.mod.BodyRws = append(p.mod.BodyRws, BodyRewrite{
			Direction: dir, RawPattern: pattern, Pattern: re,
			Op: op, Regex: fields[2], Replacement: fields[3], Line: ln,
		})
	case "body-replace":
		if len(fields) < 4 {
			p.err(ln, "[Body Rewrite] body-replace 缺少旧串与新串：%q", line)
			return
		}
		re := p.compile(pattern, ln)
		if re == nil {
			return
		}
		p.mod.BodyRws = append(p.mod.BodyRws, BodyRewrite{
			Direction: dir, RawPattern: pattern, Pattern: re,
			Op: op, Regex: fields[2], Replacement: fields[3], Line: ln,
		})
	default:
		p.warn("第 %d 行：[Body Rewrite] 不支持的操作 %q（本版只做 body-replace / body-replace-regex，json-jq 等未做），已忽略", ln, op)
	}
}

// mapLocal 解析 Surge [Map Local] 行：pattern data="..." 或 pattern 文件路径。
func (p *parser) mapLocal(line string, ln int) {
	fields := splitQuoted(line)
	if len(fields) < 2 {
		p.err(ln, "[Map Local] 行格式不对，应为“正则 data=\"内容\" 或 正则 文件路径”：%q", line)
		return
	}
	pattern := unquote(fields[0])
	re := p.compile(pattern, ln)
	if re == nil {
		return
	}
	ml := MapLocal{RawPattern: pattern, Pattern: re, Status: 200, ContentTyp: "text/plain", Line: ln}
	second := fields[1]
	if strings.HasPrefix(second, "data=") {
		body := strings.TrimPrefix(second, "data=")
		body = unquote(body)
		// 真实模块里 JSON 常写成 data="{\"k\":1}"：把转义的引号还原。
		body = strings.ReplaceAll(body, `\"`, `"`)
		ml.Body = []byte(body)
		if strings.HasPrefix(strings.TrimSpace(body), "{") || strings.HasPrefix(strings.TrimSpace(body), "[") {
			ml.ContentTyp = "application/json"
		}
	} else {
		ml.FilePath = second
	}
	p.mod.MapLocals = append(p.mod.MapLocals, ml)
}

// script 解析 Surge [Script] 行：
// name = type=..., pattern=..., script-path=..., requires-body=..., timeout=...
func (p *parser) script(line string, ln int) {
	name, rest, ok := strings.Cut(line, "=")
	if !ok {
		p.err(ln, "[Script] 行格式不对，应为“名字 = type=..., pattern=..., script-path=...”：%q", line)
		return
	}
	sr := ScriptRef{Name: strings.TrimSpace(name), Executable: false, Line: ln}
	for _, kv := range strings.Split(rest, ",") {
		k, v, ok := strings.Cut(strings.TrimSpace(kv), "=")
		if !ok {
			continue
		}
		k, v = strings.ToLower(strings.TrimSpace(k)), strings.TrimSpace(v)
		switch k {
		case "type":
			sr.Type = v
		case "pattern":
			sr.RawPattern = v
			sr.Pattern = p.compile(v, ln)
		case "script-path":
			sr.ScriptPath = v
		case "requires-body":
			sr.RequiresBody = v == "true" || v == "1"
		case "timeout":
			if n, err := strconv.Atoi(v); err == nil {
				sr.Timeout = n
			}
		}
	}
	if sr.Type == "" || sr.Pattern == nil || sr.ScriptPath == "" {
		p.err(ln, "[Script] 缺少 type / pattern / script-path：%q", line)
		return
	}
	if strings.HasPrefix(sr.ScriptPath, "http://") {
		p.err(ln, "[Script] 脚本地址只接受 https 或本地路径，不接受 http：%q", sr.ScriptPath)
		return
	}
	p.mod.Scripts = append(p.mod.Scripts, sr)
}

// --- 小工具 ---

// splitQuoted 按空白切分，尊重双引号（引号内的空白不切分）。
func splitQuoted(s string) []string {
	var out []string
	var cur strings.Builder
	inQuote := false
	for _, r := range s {
		switch {
		case r == '"':
			inQuote = !inQuote
			cur.WriteRune(r)
		case (r == ' ' || r == '\t') && !inQuote:
			if cur.Len() > 0 {
				out = append(out, cur.String())
				cur.Reset()
			}
		default:
			cur.WriteRune(r)
		}
	}
	if cur.Len() > 0 {
		out = append(out, cur.String())
	}
	return out
}

func unquote(s string) string {
	if len(s) >= 2 && strings.HasPrefix(s, `"`) && strings.HasSuffix(s, `"`) {
		return s[1 : len(s)-1]
	}
	return s
}

func splitComma(s string) []string {
	parts := strings.Split(s, ",")
	out := make([]string, 0, len(parts))
	for _, pt := range parts {
		if t := strings.TrimSpace(pt); t != "" {
			out = append(out, t)
		}
	}
	return out
}

// stripInlineComment 去掉 key=value 行里 " #..." 形式的尾注。
func stripInlineComment(s string) string {
	if i := strings.Index(s, " #"); i >= 0 {
		return strings.TrimSpace(s[:i])
	}
	return strings.TrimSpace(s)
}

// validHostnamePattern 校验 MITM 域名写法：*、*.example.com、example.com、
// -*.example.com（排除时 - 已去掉，调用方保证）。
func validHostnamePattern(h string) bool {
	h = strings.TrimPrefix(h, "-")
	if h == "" || h == "*" {
		return h == "*"
	}
	if strings.HasPrefix(h, "*.") {
		h = h[2:]
	}
	if strings.ContainsAny(h, " /\\") || strings.Count(h, "*") > 0 {
		return false
	}
	labels := strings.Split(h, ".")
	if len(labels) < 1 {
		return false
	}
	for _, lb := range labels {
		if lb == "" {
			return false
		}
		for _, r := range lb {
			if !(r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || r == '-') {
				return false
			}
		}
	}
	return true
}

// MatchHostname 判断 host 是否命中 MITM 域名表（正向命中且不在排除表里）。
// disabled 表里的域名也不命中。
func MatchHostname(host string, positive, excludes, disabled []string) bool {
	host = strings.ToLower(strings.TrimSpace(host))
	host = strings.TrimSuffix(host, ".")
	for _, d := range disabled {
		if hostnameOne(host, d) {
			return false
		}
	}
	for _, e := range excludes {
		if hostnameOne(host, e) {
			return false
		}
	}
	for _, pt := range positive {
		if hostnameOne(host, pt) {
			return true
		}
	}
	return false
}

func hostnameOne(host, pattern string) bool {
	pattern = strings.ToLower(strings.TrimSpace(pattern))
	if pattern == "*" {
		return true
	}
	if strings.HasPrefix(pattern, "*.") {
		suffix := pattern[1:] // .example.com
		return strings.HasSuffix(host, suffix) && len(host) > len(suffix)
	}
	return host == pattern
}
