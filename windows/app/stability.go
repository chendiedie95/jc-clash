// stability.go：节点稳定性记录（v2.3.1）。
//
// 测速时顺手记，不单独跑任务：每次测速（手动测速、真活检测、断线检测探针）
// 的结果记一条（通/不通 + 延迟）。节点卡片上显示“近 7 天可用率 xx%”；
// 7 天内一次都没测过的节点不显示这行，不瞎写。
// 数据只留最近 30 天，存在 stability.json（重启不丢）。
package main

import (
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"time"
)

// stabilityDay：一个节点一天的测速统计。
type stabilityDay struct {
	OK   int   `json:"ok"`    // 测通的次数
	Fail int   `json:"fail"`  // 测不通的次数
	Sum  int64 `json:"sumMs"` // 成功延迟总和（毫秒）
	N    int   `json:"n"`     // 有延迟的成功次数（Sum/N = 平均延迟）
}

type stabilityFile struct {
	Days map[string]map[string]stabilityDay `json:"days"` // 节点名 → 日期 → 统计
}

// stabilityRetentionDays：稳定性数据保留天数。
const stabilityRetentionDays = 30

// availabilityWindowDays：卡片上“近 7 天可用率”的窗口。
const availabilityWindowDays = 7

func (a *App) stabilityPath() string { return filepath.Join(a.dataDir, "stability.json") }

func (a *App) loadStability() {
	a.stabilityMu.Lock()
	defer a.stabilityMu.Unlock()
	a.stability = map[string]map[string]stabilityDay{}
	b, err := os.ReadFile(a.stabilityPath())
	if err != nil {
		return
	}
	var f stabilityFile
	if json.Unmarshal(b, &f) != nil || f.Days == nil {
		return
	}
	a.stability = f.Days
	a.pruneStabilityLocked(time.Now())
}

func (a *App) saveStabilityLocked() {
	f := stabilityFile{Days: a.stability}
	b, err := json.Marshal(f)
	if err != nil {
		return
	}
	_ = os.WriteFile(a.stabilityPath(), b, 0600)
}

// pruneStabilityLocked 删掉 30 天以前的数据（调用方需持有 stabilityMu）。
func (a *App) pruneStabilityLocked(now time.Time) {
	cutoff := now.AddDate(0, 0, -stabilityRetentionDays).Format("2006-01-02")
	for node, days := range a.stability {
		for d := range days {
			if d < cutoff {
				delete(days, d)
			}
		}
		if len(days) == 0 {
			delete(a.stability, node)
		}
	}
}

// recordStability 记一次测速结果（ms < 0 表示不通）。节点卡片的可用率就从这里算。
func (a *App) recordStability(node string, ms int) {
	if node == "" || node == autoGroupName {
		return
	}
	a.stabilityMu.Lock()
	defer a.stabilityMu.Unlock()
	if a.stability == nil {
		a.stability = map[string]map[string]stabilityDay{}
	}
	today := time.Now().Format("2006-01-02")
	days := a.stability[node]
	if days == nil {
		days = map[string]stabilityDay{}
		a.stability[node] = days
	}
	d := days[today]
	if ms >= 0 {
		d.OK++
		d.Sum += int64(ms)
		d.N++
	} else {
		d.Fail++
	}
	days[today] = d
	a.pruneStabilityLocked(time.Now())
	a.saveStabilityLocked()
}

// availability7d：近 7 天可用率（纯函数，可测试）。
// 返回（可用率 0~1，有没有数据）。7 天内一次都没测过返回 has=false。
func availability7d(days map[string]stabilityDay, now time.Time) (float64, bool) {
	if len(days) == 0 {
		return 0, false
	}
	cutoff := now.AddDate(0, 0, -availabilityWindowDays+1).Format("2006-01-02")
	ok, fail := 0, 0
	for d, s := range days {
		if d < cutoff {
			continue
		}
		ok += s.OK
		fail += s.Fail
	}
	if ok+fail == 0 {
		return 0, false
	}
	return float64(ok) / float64(ok+fail), true
}

// stability7d：一个节点近 7 天的可用率（界面画卡片用）。
func (a *App) stability7d(node string) (float64, bool) {
	a.stabilityMu.Lock()
	defer a.stabilityMu.Unlock()
	return availability7d(a.stability[node], time.Now())
}

// stabilitySnapshot：全部节点近 7 天可用率（只有 7 天内测过的节点才有条目）。
func (a *App) stabilitySnapshot() map[string]float64 {
	a.stabilityMu.Lock()
	defer a.stabilityMu.Unlock()
	now := time.Now()
	out := map[string]float64{}
	for node, days := range a.stability {
		if rate, ok := availability7d(days, now); ok {
			out[node] = rate
		}
	}
	return out
}

func apiStability(w http.ResponseWriter, r *http.Request) {
	snap := app.stabilitySnapshot()
	writeJSON(w, map[string]interface{}{"ok": true, "stability": snap})
}
