// nodetraffic.go：按节点看流量（v2.3.1）。
//
// connLoop 收到核心的连接列表时，按连接 id 累计增量，归到 chains 里最后一个
// 已知节点名下（DIRECT/REJECT/策略组名不算）；只记当天，第二天清零；
// 存在 node-traffic.json（重启不丢）。主界面流量卡片点开后按用量排着看。
package main

import (
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"time"
)

// nodeConnSeen：上次见过的连接（id → 走的节点 + 累计字节）。
type nodeConnSeen struct {
	Node string
	Up   int64
	Down int64
}

// nodeConnSnap：一次连接快照里的一条连接（累计字节）。
type nodeConnSnap struct {
	ID   string
	Node string
	Up   int64
	Down int64
}

type nodeTrafficFile struct {
	Date  string                `json:"date"`
	Nodes map[string]trafficDay `json:"nodes"`
}

func (a *App) nodeTrafficPath() string { return filepath.Join(a.dataDir, "node-traffic.json") }

func (a *App) loadNodeTraffic() {
	a.nodeTrafficMu.Lock()
	defer a.nodeTrafficMu.Unlock()
	a.nodeTraffic = map[string]trafficDay{}
	a.nodeConnSeen = map[string]nodeConnSeen{}
	b, err := os.ReadFile(a.nodeTrafficPath())
	if err != nil {
		return
	}
	var f nodeTrafficFile
	if json.Unmarshal(b, &f) != nil {
		return
	}
	// 不是今天的数据就清零（只记当天）
	if f.Date != time.Now().Format("2006-01-02") {
		return
	}
	if f.Nodes != nil {
		a.nodeTraffic = f.Nodes
	}
	a.nodeTrafficDate = f.Date
}

func (a *App) saveNodeTrafficLocked() {
	f := nodeTrafficFile{Date: time.Now().Format("2006-01-02"), Nodes: a.nodeTraffic}
	b, err := json.Marshal(f)
	if err != nil {
		return
	}
	_ = os.WriteFile(a.nodeTrafficPath(), b, 0600)
}

// nodeOfChains：chains 里最后一个已知的节点名（DIRECT/REJECT/策略组名不算）。
func nodeOfChains(chains []string, known map[string]bool) string {
	for i := len(chains) - 1; i >= 0; i-- {
		if known[chains[i]] {
			return chains[i]
		}
	}
	return ""
}

// accumulateNodeTraffic：按连接快照算增量（纯函数，可测试）。
// seen：上次的连接 id →（节点，上行，下行）；conns：本次快照。
// 返回本次各节点增量与更新后的 seen（已关闭的连接从 seen 里清掉）。
func accumulateNodeTraffic(seen map[string]nodeConnSeen, conns []nodeConnSnap) (map[string]trafficDay, map[string]nodeConnSeen) {
	deltas := map[string]trafficDay{}
	next := map[string]nodeConnSeen{}
	for _, c := range conns {
		if c.Node == "" {
			continue
		}
		next[c.ID] = nodeConnSeen{Node: c.Node, Up: c.Up, Down: c.Down}
		prev, ok := seen[c.ID]
		if !ok || prev.Node != c.Node {
			// 新连接：计数器从 0 开始，本次快照的值就是增量
			// （连接换了节点时，旧节点剩下的尾数丢掉，新节点按当前累计值记）。
			d := deltas[c.Node]
			d.Up += c.Up
			d.Down += c.Down
			deltas[c.Node] = d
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
		d := deltas[c.Node]
		d.Up += du
		d.Down += dd
		deltas[c.Node] = d
	}
	return deltas, next
}

// accumulateNodeTrafficLocked：把一轮连接快照的增量记到今天的节点流量里
// （调用方需持有 a.mu；内部再拿 nodeTrafficMu，锁顺序固定 a.mu → nodeTrafficMu）。
func (a *App) accumulateNodeTrafficLocked(snaps []nodeConnSnap) {
	today := time.Now().Format("2006-01-02")
	a.nodeTrafficMu.Lock()
	defer a.nodeTrafficMu.Unlock()
	if a.nodeTrafficDate != today {
		a.nodeTraffic = map[string]trafficDay{}
		a.nodeConnSeen = map[string]nodeConnSeen{}
		a.nodeTrafficDate = today
	}
	if a.nodeTraffic == nil {
		a.nodeTraffic = map[string]trafficDay{}
	}
	if a.nodeConnSeen == nil {
		a.nodeConnSeen = map[string]nodeConnSeen{}
	}
	deltas, next := accumulateNodeTraffic(a.nodeConnSeen, snaps)
	a.nodeConnSeen = next
	for node, d := range deltas {
		t := a.nodeTraffic[node]
		t.Up += d.Up
		t.Down += d.Down
		a.nodeTraffic[node] = t
	}
}

// nodeTrafficToday：今天各节点的流量，按总量从大到小排。
func (a *App) nodeTrafficToday() []map[string]interface{} {
	today := time.Now().Format("2006-01-02")
	a.nodeTrafficMu.Lock()
	defer a.nodeTrafficMu.Unlock()
	if a.nodeTrafficDate != today {
		return []map[string]interface{}{}
	}
	type row struct {
		name  string
		up    int64
		down  int64
		total int64
	}
	rows := []row{}
	for n, d := range a.nodeTraffic {
		rows = append(rows, row{n, d.Up, d.Down, d.Up + d.Down})
	}
	sort.Slice(rows, func(i, j int) bool { return rows[i].total > rows[j].total })
	out := make([]map[string]interface{}, 0, len(rows))
	for _, r := range rows {
		out = append(out, map[string]interface{}{
			"name": r.name, "up": r.up, "down": r.down, "total": r.total,
			"up_text": formatBytes(r.up), "down_text": formatBytes(r.down),
		})
	}
	return out
}

func apiNodeTraffic(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, map[string]interface{}{
		"ok": true, "date": time.Now().Format("2006-01-02"), "nodes": app.nodeTrafficToday(),
	})
}

func apiTrafficDays(w http.ResponseWriter, r *http.Request) {
	app.trafficMu.Lock()
	defer app.trafficMu.Unlock()
	days := map[string]trafficDay{}
	for d, v := range app.trafficDays {
		days[d] = v
	}
	writeJSON(w, map[string]interface{}{"ok": true, "days": days})
}
