// nodepool.go：v2.9.0 节点池 + 拼装配置（轻量版，对标 Verge 的 Composed Profile）。
//
// 各订阅的节点汇进一个池；用户跨订阅挑节点拼一个自定义分组
// （select / url-test），刷新订阅后靠节点 ID 认得出同一节点，
// 收藏和测速记录不丢。先不做完整 composed.yaml 配方与 dialer
// 链式中继，那是进阶。
//
// 节点 ID 的做法（lock 式，与安卓 NodePool.kt 对齐）：
// - ID 由节点身份指纹派生：type / server / port / uuid / password /
//   username / cipher / sni / auth-key 等身份字段拼成规范串，SHA-256
//   取前 12 位十六进制，前缀 "n-"。同一节点（哪怕改了名）永远是
//   同一个 ID；名字不进指纹，改名不断链。
// - 池里每条记录同时记着该节点在各订阅里的名字（lock）：订阅刷新后
//   先按名字找 lock，找不到再按指纹找——改了名的节点靠指纹认回来，
//   名字按新订阅更新；收藏、测速、探针这些按名存的记录，靠改名映射
//   （旧名 → 新名）修回来。
// - 指纹只存哈希，不存密码原文；日志里不打印指纹以外的身份字段。
//
// 拼装分组（ComposedGroup）：成员存节点 ID，不存名字；生成配置时按
// 池里当前的名字解析，不在当前节点列表里的成员直接丢掉（并计数），
// 不让坏成员拦住核心启动；名字与内置组冲突的组不建。
// 类型只支持 select 与 url-test（拼装分组的核心用途是手动选或自动
// 选最快；fallback / load-balance 走自建策略组）。
//
// 持久化：池与分组存在 AppState 里（state.json 的 node_pool /
// composed_groups），随 saveState 一起落盘。
package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"sort"
	"strings"
	"time"
)

// NodePoolEntry：池里一条节点记录。
type NodePoolEntry struct {
	ID          string `json:"id"`           // 节点 ID（"n-" + 指纹前 12 位），全局稳定
	SubKey      string `json:"sub_key"`      // 来源订阅的键（订阅 URL；扫码/本地为 "local"）
	Name        string `json:"name"`         // 该节点在来源订阅里的当前名字（lock）
	Type        string `json:"type"`
	Server      string `json:"server"`
	Port        int    `json:"port"`
	Fingerprint string `json:"fingerprint"`  // 身份指纹（SHA-256 十六进制全串，不含名字）
	FirstSeenMs int64  `json:"first_seen_ms"`
	LastSeenMs  int64  `json:"last_seen_ms"`
}

// ComposedGroup：拼装分组（跨订阅挑节点拼成的自定义组）。
type ComposedGroup struct {
	Name      string   `json:"name"`
	Type      string   `json:"type"` // "select" 或 "url-test"
	MemberIDs []string `json:"member_ids"` // 成员节点 ID（按池里的顺序，不存名字）
}

// nodePoolRefreshReport：一次订阅刷新的结果。
type nodePoolRefreshReport struct {
	Added   int
	Kept    int
	Renamed map[string]string // 旧名 → 新名（收藏/测速记录靠这个修回来）
	Removed []string          // 本订阅里消失的节点名（池里记录还在）
}

// nodePoolFingerprintFields：身份字段（按固定顺序拼规范串；名字不进指纹）。
var nodePoolFingerprintFields = []string{
	"type", "server", "port", "uuid", "password", "username",
	"cipher", "sni", "servername", "auth-key", "flow", "network",
}

func nodePoolStr(m map[string]interface{}, key string) string {
	if m == nil {
		return ""
	}
	if v, ok := m[key]; ok && v != nil {
		return strings.TrimSpace(fmt.Sprint(v))
	}
	return ""
}

// nodeFingerprint：节点身份指纹（SHA-256 十六进制全串）。
func nodeFingerprint(m map[string]interface{}) string {
	var sb strings.Builder
	for _, f := range nodePoolFingerprintFields {
		sb.WriteString(f)
		sb.WriteString("=")
		sb.WriteString(nodePoolStr(m, f))
		sb.WriteString("\n")
	}
	sum := sha256.Sum256([]byte(sb.String()))
	return hex.EncodeToString(sum[:])
}

// nodeIDForFingerprint：指纹 → 节点 ID（"n-" + 前 12 位十六进制）。
func nodeIDForFingerprint(fp string) string {
	if len(fp) >= 12 {
		return "n-" + fp[:12]
	}
	return "n-" + fp
}

// nodeIDFor：直接给一个节点算 ID（不进池）。
func nodeIDFor(m map[string]interface{}) string {
	return nodeIDForFingerprint(nodeFingerprint(m))
}

// nodePool：池本体（内存里一份，由 AppState.NodePool 重建）。
type nodePool struct {
	byID map[string]*NodePoolEntry
	lock map[string]string // 订阅键 + "\n" + 名字 → 节点 ID
}

func newNodePool(entries []NodePoolEntry) *nodePool {
	p := &nodePool{byID: map[string]*NodePoolEntry{}, lock: map[string]string{}}
	for i := range entries {
		e := entries[i]
		p.byID[e.ID] = &e
		p.lock[e.SubKey+"\n"+e.Name] = e.ID
	}
	return p
}

func (p *nodePool) entries() []NodePoolEntry {
	out := make([]NodePoolEntry, 0, len(p.byID))
	for _, e := range p.byID {
		out = append(out, *e)
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].SubKey != out[j].SubKey {
			return out[i].SubKey < out[j].SubKey
		}
		return out[i].Name < out[j].Name
	})
	return out
}

func (p *nodePool) getByID(id string) *NodePoolEntry { return p.byID[id] }

// idForName：按名字找节点 ID（先按 lock，找不到按当前名字扫池）。
func (p *nodePool) idForName(subKey, name string) string {
	if id, ok := p.lock[subKey+"\n"+name]; ok {
		return id
	}
	for _, e := range p.byID {
		if e.Name == name {
			return e.ID
		}
	}
	return ""
}

// allNameToID：全部订阅的名字 → ID（重名时先出现的为准）。
func (p *nodePool) allNameToID() map[string]string {
	out := map[string]string{}
	for _, e := range p.byID {
		if _, ok := out[e.Name]; !ok {
			out[e.Name] = e.ID
		}
	}
	return out
}

// resolve：把一个节点解析进池（新建或更新），返回它的 ID。
func (p *nodePool) resolve(subKey string, proxy map[string]interface{}, nowMs int64) string {
	name := nodePoolStr(proxy, "name")
	if name == "" {
		return ""
	}
	fp := nodeFingerprint(proxy)
	id := nodeIDForFingerprint(fp)
	lockKey := subKey + "\n" + name
	p.lock[lockKey] = id
	if existing, ok := p.byID[id]; ok {
		existing.SubKey = subKey
		existing.Name = name
		existing.LastSeenMs = nowMs
		// 改名后清掉该订阅里指着这个 ID 的旧名字 lock，
		// 否则下次刷新还会把旧名当成“改名”再报一次。
		for k, v := range p.lock {
			if v == id && strings.HasPrefix(k, subKey+"\n") && k != lockKey {
				delete(p.lock, k)
			}
		}
		return id
	}
	port := 0
	fmt.Sscanf(nodePoolStr(proxy, "port"), "%d", &port)
	p.byID[id] = &NodePoolEntry{
		ID: id, SubKey: subKey, Name: name,
		Type: strings.ToLower(nodePoolStr(proxy, "type")),
		Server: nodePoolStr(proxy, "server"), Port: port,
		Fingerprint: fp, FirstSeenMs: nowMs, LastSeenMs: nowMs,
	}
	return id
}

// refresh：一次订阅刷新（新建/保留/改名/消失；消失的记录不删）。
func (p *nodePool) refresh(subKey string, proxies []interface{}, nowMs int64) nodePoolRefreshReport {
	before := map[string]string{}
	for k, v := range p.lock {
		if strings.HasPrefix(k, subKey+"\n") {
			before[k[len(subKey)+1:]] = v
		}
	}
	seen := map[string]bool{}
	report := nodePoolRefreshReport{Renamed: map[string]string{}}
	for _, raw := range proxies {
		m, ok := raw.(map[string]interface{})
		if !ok {
			continue
		}
		name := nodePoolStr(m, "name")
		if name == "" {
			continue
		}
		_, existed := p.byID[nodeIDFor(m)]
		id := p.resolve(subKey, m, nowMs)
		if id == "" {
			continue
		}
		seen[id] = true
		if existed {
			report.Kept++
		} else {
			report.Added++
		}
	}
	for oldName, oldID := range before {
		e := p.byID[oldID]
		if e == nil {
			continue
		}
		if e.SubKey == subKey && e.Name != oldName && seen[oldID] {
			report.Renamed[oldName] = e.Name
		}
	}
	for oldName, oldID := range before {
		if _, ok := report.Renamed[oldName]; ok {
			continue
		}
		e := p.byID[oldID]
		if e == nil {
			continue
		}
		if e.SubKey == subKey && !seen[oldID] {
			report.Removed = append(report.Removed, oldName)
		}
	}
	sort.Strings(report.Removed)
	return report
}

// resolveMembers：拼装分组成员 ID → 当前名字（丢掉已不在的，返回丢掉数）。
func (g ComposedGroup) resolveMembers(p *nodePool, allNames []string) ([]string, int) {
	known := map[string]bool{}
	for _, n := range allNames {
		known[n] = true
	}
	var names []string
	dropped := 0
	seen := map[string]bool{}
	for _, id := range g.MemberIDs {
		e := p.getByID(id)
		if e == nil || !known[e.Name] || seen[e.Name] {
			dropped++
			continue
		}
		seen[e.Name] = true
		names = append(names, e.Name)
	}
	return names, dropped
}

// toGroupMap：拼装分组转 mihomo proxy-groups 里的条目（成员已解析成名字）。
func (g ComposedGroup) toGroupMap(memberNames []string) map[string]interface{} {
	m := map[string]interface{}{
		"name": g.Name, "type": g.Type,
		"proxies": append([]interface{}{}, toIfaceSlice(memberNames)...),
	}
	if g.Type == "url-test" {
		m["url"] = "https://www.gstatic.com/generate_204"
		m["interval"] = 300
		m["tolerance"] = 50
		m["lazy"] = true
	}
	return m
}

func toIfaceSlice(in []string) []interface{} {
	out := make([]interface{}, len(in))
	for i, s := range in {
		out[i] = s
	}
	return out
}

// validateComposedGroup：校验拼装分组（纯函数，可单测）。
func validateComposedGroup(g ComposedGroup, p *nodePool, allNames []string) error {
	name := strings.TrimSpace(g.Name)
	if name == "" {
		return fmt.Errorf("分组名字不能为空")
	}
	if builtinGroupNames[name] {
		return fmt.Errorf("名字与内置组冲突，请换个名字")
	}
	if g.Type != "select" && g.Type != "url-test" {
		return fmt.Errorf("拼装分组类型只能是手动选或自动选最快")
	}
	if len(g.MemberIDs) == 0 {
		return fmt.Errorf("拼装分组至少要选一个节点")
	}
	if len(g.MemberIDs) > 64 {
		return fmt.Errorf("拼装分组最多 64 个节点")
	}
	if p != nil {
		names, dropped := g.resolveMembers(p, allNames)
		if len(names) == 0 {
			return fmt.Errorf("成员节点都不在当前订阅里")
		}
		if dropped > 0 {
			return fmt.Errorf("有 %d 个成员不在当前订阅里，会被跳过", dropped)
		}
	}
	return nil
}

// --- App 接线 ---

// nodePoolLocked：按 state.NodePool 重建内存池（调用方需持 a.mu）。
func (a *App) nodePoolLocked() *nodePool {
	return newNodePool(a.state.NodePool)
}

// nodePoolIDForNameLocked：按名字找节点 ID（调用方需持 a.mu）。
func (a *App) nodePoolIDForNameLocked(subKey, name string) string {
	return a.nodePoolLocked().idForName(subKey, name)
}

// currentSubKeyLocked：当前订阅的池键（调用方需持 a.mu）。
func (a *App) currentSubKeyLocked() string {
	if a.state.Aggregated {
		return "aggregate"
	}
	if a.state.SubscriptionURL != "" {
		return a.state.SubscriptionURL
	}
	return "local"
}

// refreshNodePool：订阅节点列表更新后刷新节点池；改名时把收藏、
// 测速历史、探针缓存里的旧名修回新名。调用方不用持锁。
func (a *App) refreshNodePool(subKey string, proxies []interface{}) {
	a.mu.Lock()
	pool := a.nodePoolLocked()
	report := pool.refresh(subKey, proxies, time.Now().UnixMilli())
	a.state.NodePool = pool.entries()
	// 探针缓存改键：名字 → ID（改名后还认得出同一节点；旧缓存第一次
	// 启动时也在 main 里迁过，这里是刷新后的增量改键）。
	a.rekeyNodeExitLocked(pool.allNameToID())
	// 收藏按改名修回新名（只修改了名的；同名换节点的旧收藏不串）。
	if len(report.Renamed) > 0 {
		fixed := make([]string, 0, len(a.state.Favorites))
		changed := false
		for _, n := range a.state.Favorites {
			if nn, ok := report.Renamed[n]; ok {
				fixed = append(fixed, nn)
				changed = true
			} else {
				fixed = append(fixed, n)
			}
		}
		if changed {
			a.state.Favorites = fixed
		}
		// 测速历史（delay-history.json，按名存）旧名改新名。
		a.renameDelayHistoryLocked(report.Renamed)
	}
	a.mu.Unlock()
	if len(report.Renamed) > 0 || len(report.Removed) > 0 {
		a.saveState()
	}
}

// renameDelayHistoryLocked：测速历史里旧名改新名（调用方需持 a.mu）。
func (a *App) renameDelayHistoryLocked(renamed map[string]string) {
	if len(renamed) == 0 {
		return
	}
	a.delayHistoryMu.Lock()
	defer a.delayHistoryMu.Unlock()
	changed := false
	for oldName, newName := range renamed {
		if entries, ok := a.delayHistory[oldName]; ok {
			a.delayHistory[newName] = append(a.delayHistory[newName], entries...)
			delete(a.delayHistory, oldName)
			changed = true
		}
	}
	if changed {
		a.saveDelayHistory()
	}
}

// rekeyNodeExitLocked：探针缓存键从名字改成节点 ID（调用方需持 a.mu）。
func (a *App) rekeyNodeExitLocked(nameToID map[string]string) {
	if a.state.NodeExit == nil {
		return
	}
	moved := map[string]NodeExitInfo{}
	for k, v := range a.state.NodeExit {
		if id, ok := nameToID[k]; ok && id != k {
			v.ID = id
			moved[id] = v
		} else {
			moved[k] = v
		}
	}
	a.state.NodeExit = moved
}

// composedGroupMaps：拼装分组解析成 proxy-groups 条目
// （成员按池里当前名字，丢掉已不在的）。与 writeCoreConfig 其余
// 部分一样直接读 state（不另拿锁；调用方保证不在持锁时调它）。
func (a *App) composedGroupMaps(names []string) []interface{} {
	pool := a.nodePoolLocked()
	var out []interface{}
	for _, g := range a.state.ComposedGroups {
		members, _ := g.resolveMembers(pool, names)
		if len(members) == 0 {
			continue
		}
		m := g.toGroupMap(members)
		if g.Type == "url-test" {
			m["url"] = a.effectiveDelayURL()
		}
		out = append(out, m)
	}
	return out
}

// nodePoolJSONLocked：节点池 + 拼装分组的 JSON（界面/CLI 用；调用方需持 a.mu）。
func (a *App) nodePoolJSONLocked() map[string]interface{} {
	pool := a.nodePoolLocked()
	entries := pool.entries()
	// 按订阅分组返回池（界面按订阅列节点、勾成员拼分组）。
	subs := map[string]interface{}{}
	for _, e := range entries {
		label := e.SubKey
		if label == "local" {
			label = "本地 / 扫码节点"
		} else if label == "aggregate" {
			label = "聚合订阅"
		}
		g, ok := subs[e.SubKey].(map[string]interface{})
		if !ok {
			g = map[string]interface{}{"label": label, "nodes": []interface{}{}}
			subs[e.SubKey] = g
		}
		g["nodes"] = append(g["nodes"].([]interface{}), map[string]interface{}{
			"id": e.ID, "name": e.Name, "type": e.Type,
		})
	}
	groups := make([]map[string]interface{}, 0, len(a.state.ComposedGroups))
	for _, g := range a.state.ComposedGroups {
		members, dropped := g.resolveMembers(pool, append([]string{}, a.proxies...))
		groups = append(groups, map[string]interface{}{
			"name": g.Name, "type": g.Type,
			"member_ids": g.MemberIDs, "members": members, "dropped": dropped,
			"member_count": len(members),
		})
	}
	return map[string]interface{}{
		"subscriptions": subs, "groups": groups,
		"pool_size": len(entries), "group_count": len(groups),
	}
}

// apiNodePool：节点池 + 拼装分组接口。
// GET：返回池与分组；POST {action:"create-group",name,type,member_ids}
// 建拼装分组；POST {action:"delete-group",name} 删分组。
func apiNodePool(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		resp := app.nodePoolJSONLocked()
		app.mu.Unlock()
		resp["ok"] = true
		writeJSON(w, resp)
		return
	}
	var req struct {
		Action    string   `json:"action"` // create-group | delete-group
		Name      string   `json:"name"`
		Type      string   `json:"type"`
		MemberIDs []string `json:"member_ids"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	switch req.Action {
	case "create-group":
		g := ComposedGroup{Name: strings.TrimSpace(req.Name), Type: strings.TrimSpace(req.Type), MemberIDs: req.MemberIDs}
		if g.Type == "" {
			g.Type = "select"
		}
		app.mu.Lock()
		pool := app.nodePoolLocked()
		err := validateComposedGroup(g, pool, append([]string{}, app.proxies...))
		if err == nil {
			for _, old := range app.state.ComposedGroups {
				if old.Name == g.Name {
					err = fmt.Errorf("已有同名拼装分组，换个名字")
					break
				}
			}
		}
		if err == nil && len(app.state.ComposedGroups) >= 8 {
			err = fmt.Errorf("拼装分组最多 8 个")
		}
		if err != nil {
			app.mu.Unlock()
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		app.state.ComposedGroups = append(app.state.ComposedGroups, g)
		app.mu.Unlock()
		app.saveState()
		// 拼装分组进配置：重写并重启核心生效（和自建策略组同一套）。
		if err := app.rewriteAndRestart(); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "分组已保存，但重写配置失败：" + err.Error()})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true, "name": g.Name})
	case "delete-group":
		name := strings.TrimSpace(req.Name)
		app.mu.Lock()
		kept := app.state.ComposedGroups[:0]
		found := false
		for _, g := range app.state.ComposedGroups {
			if g.Name == name {
				found = true
				continue
			}
			kept = append(kept, g)
		}
		app.state.ComposedGroups = kept
		app.mu.Unlock()
		if !found {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "没有这个拼装分组"})
			return
		}
		app.saveState()
		// 分组删了也要重写配置，不然核心里还留着。
		if err := app.rewriteAndRestart(); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "分组已删，但重写配置失败：" + err.Error()})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true})
	default:
		writeJSON(w, map[string]interface{}{"ok": false, "error": "未知操作"})
	}
}
