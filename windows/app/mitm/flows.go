// ================= v3.0：MitM Flows（抓包查看） =================
//
// Flow 是一条抓到的流量的元数据记录：
//   - 只记元数据（方法、域名、路径、状态码、大小、耗时、类型、
//     命中的改写规则），绝不记 URL 查询串、请求体、响应体；
//   - HTTPS 只在 TLS 终结后才看得到内层请求（仍只记元数据，不存内容）；
//     透传的 CONNECT 只记域名与字节数；
//   - 只存本机内存（环形缓冲，最多 200 条），不落盘、不上传；
//     关掉 MitM 即停，进程退出即丢。
package mitm

import (
	"net/url"
	"strings"
	"sync"
	"time"
)

// FlowKind：流量的类型。
const (
	FlowKindHTTP      = "http"      // 明文 HTTP
	FlowKindHTTPS     = "https"     // TLS 终结后看到的 HTTPS 内层请求
	FlowKindSSE       = "sse"       // text/event-stream
	FlowKindWebSocket = "websocket" // 101 升级
	FlowKindTunnel    = "tunnel"    // 非 MITM 域名的 CONNECT 透传（只记元数据）
)

// Flow 是一条流量记录（只含元数据）。
type Flow struct {
	ID          int64    `json:"id"`
	StartedAtMs int64    `json:"ts"`          // 开始时间戳（毫秒）
	Method      string   `json:"method"`      // GET / POST / CONNECT（透传时）
	Host        string   `json:"host"`        // 域名或 host:port
	Path        string   `json:"path"`        // 不含查询串的路径；透传时为空
	Scheme      string   `json:"scheme"`      // http / https / tunnel
	Status      int      `json:"status"`      // 响应状态码；透传/失败时为 0
	ReqBytes    int64    `json:"req_bytes"`   // 请求体字节数（透传时为上行字节）
	RespBytes   int64    `json:"resp_bytes"`  // 响应体字节数（透传时为下行字节）
	DurationMs  int64    `json:"duration_ms"` // 耗时（毫秒）；透传完成前为 0
	Kind        string   `json:"kind"`        // http / https / sse / websocket / tunnel
	Intercepted bool     `json:"intercepted"` // 是否经过 TLS 终结
	Rules       []string `json:"rules"`       // 命中的改写规则（标签，只标记、不改写是 v3.0 的“只看”）
	Error       string   `json:"error"`       // 失败原因（空表示成功）
}

// MaxFlows 是环形缓冲上限。
const MaxFlows = 200

// FlowStore 是线程安全的环形缓冲：新记录进来、满了丢最旧的。
type FlowStore struct {
	mu     sync.Mutex
	flows  []*Flow
	nextID int64
}

// Add 加入一条记录，返回它的指针（调用方可在传输结束后再补字节/耗时）。
func (s *FlowStore) Add(f *Flow) *Flow {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.nextID++
	f.ID = s.nextID
	if f.StartedAtMs == 0 {
		f.StartedAtMs = time.Now().UnixMilli()
	}
	if f.Rules == nil {
		f.Rules = []string{}
	}
	s.flows = append(s.flows, f)
	for len(s.flows) > MaxFlows {
		s.flows = s.flows[1:]
	}
	return f
}

// Touch 在持锁的情况下改一条已存记录的字段（透传结束时补字节/耗时用）。
func (s *FlowStore) Touch(f *Flow, fn func(*Flow)) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, cur := range s.flows {
		if cur == f {
			fn(cur)
			return
		}
	}
}

// Snapshot 返回当前全部记录的拷贝（新的在后）。
func (s *FlowStore) Snapshot() []*Flow {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([]*Flow, len(s.flows))
	for i, f := range s.flows {
		cp := *f
		cp.Rules = append([]string(nil), f.Rules...)
		out[i] = &cp
	}
	return out
}

// Clear 清空记录。
func (s *FlowStore) Clear() {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.flows = nil
}

// Len 返回当前记录数。
func (s *FlowStore) Len() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return len(s.flows)
}

// StripQuery 去掉 URL 里的查询串与 fragment，只留 scheme://host/path。
// 隐私：查询串里常带 token / 会话参数，Flows 里不记。
func StripQuery(rawURL string) string {
	u, err := url.Parse(rawURL)
	if err != nil {
		// 解析失败时手动截掉 ? 与 # 之后的部分。
		if i := strings.IndexAny(rawURL, "?#"); i >= 0 {
			return rawURL[:i]
		}
		return rawURL
	}
	u.RawQuery = ""
	u.ForceQuery = false
	u.Fragment = ""
	u.RawFragment = ""
	return u.String()
}

// PathOf 取 URL 里不含查询串的路径部分（Flows 列表显示用）。
func PathOf(rawURL string) string {
	u, err := url.Parse(rawURL)
	if err != nil {
		if i := strings.IndexAny(rawURL, "?#"); i >= 0 {
			return rawURL[:i]
		}
		return rawURL
	}
	p := u.EscapedPath()
	if p == "" {
		p = "/"
	}
	return p
}

// DetectKind 按请求/响应头判断流量类型：
//   - Upgrade: websocket + 101 → websocket；
//   - 响应 Content-Type: text/event-stream → sse；
//   - 其余按 scheme 分 http / https。
func DetectKind(scheme string, reqUpgrade string, respStatus int, respContentType string) string {
	if strings.EqualFold(strings.TrimSpace(reqUpgrade), "websocket") && respStatus == 101 {
		return FlowKindWebSocket
	}
	ct := strings.ToLower(strings.TrimSpace(respContentType))
	if i := strings.Index(ct, ";"); i >= 0 {
		ct = strings.TrimSpace(ct[:i])
	}
	if ct == "text/event-stream" {
		return FlowKindSSE
	}
	if scheme == "https" {
		return FlowKindHTTPS
	}
	return FlowKindHTTP
}
