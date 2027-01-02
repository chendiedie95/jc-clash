// failover.go：断线自动切备（v2.3.1；v2.3.5 B② 改成“稳”字优先；
// v2.8.0 确认式故障转移：双目标双轮确认 + 切换后验证回滚 + 事件可撤销）。
//
// 当前用的节点挂了（双目标双轮都失败），自动切到下一个能用的节点，
// 切了发一条通知告诉用户换到哪个节点了。延迟偶尔升高不换线，
// 双轮确认失败才换；切过去后原线路恢复了也不自动切回去，防来回横跳。
// 手动选的节点记在 AppState.ManualNode：被切走后等它恢复了也不自动切回去，
// 免得来回跳，用户自己再选。5 分钟内最多切一次，免得所有节点都坏时来回切。
// 控制器连不上（核心本身的问题）不算节点挂，交给看门狗处理。
//
// v2.8.0 三道保险（与安卓 AutoFailover 一致）：
// ① 双目标：Google + Cloudflare generate_204，一轮里两个都失败才记一轮；
//    任一通了就算活，单目标抖动不误切；没探到（控制器连不上）不计数；
// ② 双轮：连续两轮双目标失败才切备；
// ③ 切换后验证：新节点双目标都不通就自动切回原节点，记 rolledBack；
// ④ 事件记下来（最多 50 条，随状态存盘），可撤销（revertFailover）。
// 应用层切备只针对手动选的节点；mihomo 自带的 fallback / url-test
// 自动组让核心自己管，这里不碰（AUTO_GROUP_NAME 不参与）。
package main

import (
	"fmt"
	"os"
	"strconv"
	"strings"
	"time"
)

// failoverNeedRounds：连续几轮“双目标都失败”才切备（v2.8.0：
// 单目标 3 次 → 双目标 2 轮；任一目标通了就算活，误切更少）。
const failoverNeedRounds = 2

// failoverCooldown：两次自动切备之间至少隔这么久。
const failoverCooldown = 5 * time.Minute

// failoverInterval：平时多久探一次当前节点（默认 90 秒；测试可用环境变量覆盖）。
func failoverInterval() time.Duration {
	if v := os.Getenv("JCCLASH_FAILOVER_SECONDS"); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n >= 5 {
			return time.Duration(n) * time.Second
		}
	}
	return 90 * time.Second
}

// 双目标探针地址（与安卓 AutoFailover.PROBE_URL_* 一致）。
const (
	failoverProbeGoogle     = "https://www.gstatic.com/generate_204"
	failoverProbeCloudflare = "https://cp.cloudflare.com/generate_204"
)

// failoverMaxEvents：故障转移事件最多记几条（超限丢最旧）。
const failoverMaxEvents = 50

// FailoverEvent：一次自动切备的记录。
type FailoverEvent struct {
	Time       int64  `json:"t"`
	From       string `json:"from"`
	To         string `json:"to"`
	Reason     string `json:"reason"`
	RolledBack bool   `json:"rolled_back"`
	Reverted   bool   `json:"reverted"`
}

func (a *App) failoverLoop() {
	time.Sleep(15 * time.Second) // 启动后先等核心起来
	t := time.NewTicker(failoverInterval())
	defer t.Stop()
	for range t.C {
		a.failoverCheck()
	}
}

// probeDualTargets：经指定节点分别拉 Google 与 Cloudflare generate_204。
// 返回 (googleOk, cloudflareOk)：nil = 该目标没探到（控制器连不上等），不计数。
func (a *App) probeDualTargets(name string) (googleOk, cloudflareOk *bool) {
	probe := func(u string) *bool {
		ms, reason := a.delayConnect(name, u, &delayBatch{})
		if ms >= 0 {
			ok := true
			return &ok
		}
		if strings.Contains(reason, "控制器连不上") {
			return nil
		}
		ok := false
		return &ok
	}
	return probe(failoverProbeGoogle), probe(failoverProbeCloudflare)
}

// dualRoundFailed：一轮双目标探针的结果。
// failed=true：两个目标都有结论且都失败 → 这一轮算失败；
// inconclusive=true：两个目标都没探到，不计数、不误判。
func dualRoundFailed(googleOk, cloudflareOk *bool) (failed bool, inconclusive bool) {
	// 任一目标没探到（控制器连不上等）都不计数：只算“两个目标都有结论”
	// 的轮次，避免半轮探针误触发切换。
	if googleOk == nil || cloudflareOk == nil {
		return false, true
	}
	if *googleOk || *cloudflareOk {
		return false, false
	}
	return true, false
}

// newNodeDead：切备后验证新节点（与安卓 AutoFailover.newNodeDead 一致）：
// 两个目标都有结论且都失败才算新节点挂了。
func newNodeDead(googleOk, cloudflareOk *bool) bool {
	failed, inconclusive := dualRoundFailed(googleOk, cloudflareOk)
	return failed && !inconclusive
}

// recordFailoverEvent：记一次切备事件（最多 50 条，超限丢最旧，随状态存盘）。
func (a *App) recordFailoverEvent(from, to, reason string) {
	a.mu.Lock()
	ev := FailoverEvent{Time: time.Now().UnixMilli(), From: from, To: to, Reason: reason}
	a.state.FailoverEvents = append(a.state.FailoverEvents, ev)
	if len(a.state.FailoverEvents) > failoverMaxEvents {
		a.state.FailoverEvents = a.state.FailoverEvents[len(a.state.FailoverEvents)-failoverMaxEvents:]
	}
	a.mu.Unlock()
	a.saveState()
}

// markLatestFailoverRolledBack：最新一条切备事件标成“验证不通已回滚”。
func (a *App) markLatestFailoverRolledBack() {
	a.mu.Lock()
	if n := len(a.state.FailoverEvents); n > 0 {
		a.state.FailoverEvents[n-1].RolledBack = true
	}
	a.mu.Unlock()
	a.saveState()
}

// markLatestFailoverReverted：最新一条切备事件标成“用户撤销了”。
func (a *App) markLatestFailoverReverted() {
	a.mu.Lock()
	if n := len(a.state.FailoverEvents); n > 0 {
		a.state.FailoverEvents[n-1].Reverted = true
	}
	a.mu.Unlock()
	a.saveState()
}

// revertFailover：撤销上次自动切备（切回被切走的原节点）。
// 原节点取 FailoverFrom；没有、已是当前节点、或不在订阅里时返回 false。
func (a *App) revertFailover() bool {
	a.mu.Lock()
	from := a.state.FailoverFrom
	current := a.state.SelectedNode
	a.mu.Unlock()
	if from == "" || from == current {
		return false
	}
	known := from == autoGroupName
	if !known {
		a.mu.Lock()
		for _, n := range a.proxies {
			if n == from {
				known = true
				break
			}
		}
		a.mu.Unlock()
	}
	if !known {
		return false
	}
	if err := a.selectNodeInternal(from); err != nil {
		return false
	}
	a.mu.Lock()
	a.state.FailoverFrom = ""
	a.mu.Unlock()
	a.markLatestFailoverReverted()
	a.saveState()
	notifyUser("已切回原节点", "故障转移已撤销，切回 "+from)
	return true
}

// failoverCheck 探一次当前节点：通了清零；双目标双轮都失败才切备。
func (a *App) failoverCheck() {
	a.mu.Lock()
	running := a.running
	current := a.state.SelectedNode
	manual := a.state.ManualNode
	lastFailover := a.lastFailoverAt
	fails := a.failCount
	a.mu.Unlock()
	if !running || current == "" || current == autoGroupName {
		return
	}
	res := a.delayNode(current, &delayBatch{})
	a.recordStability(current, res.MS)
	if res.MS >= 0 {
		if fails != 0 {
			a.mu.Lock()
			a.failCount = 0
			a.mu.Unlock()
		}
		return
	}
	// 控制器连不上是核心的问题（看门狗会处理），不算节点挂
	if strings.Contains(res.Reason, "控制器连不上") {
		return
	}
	// v2.8.0：常规测速不通 → 跑一轮双目标确认探针；两个目标都失败
	// 才记一轮失败，任一通了算活，没探到不计数。
	gOk, cOk := a.probeDualTargets(current)
	failed, inconclusive := dualRoundFailed(gOk, cOk)
	if inconclusive {
		return
	}
	if !failed {
		a.mu.Lock()
		a.failCount = 0
		a.mu.Unlock()
		return
	}
	fails++
	a.mu.Lock()
	a.failCount = fails
	a.mu.Unlock()
	if fails < failoverNeedRounds {
		logger.Printf("断线检测：%s 双目标第 %d 轮不通，再坏一轮就切备", current, fails)
		return
	}
	if !lastFailover.IsZero() && time.Since(lastFailover) < failoverCooldown {
		// 冷却期内攒的轮数作废：窗口过后要重新攒两轮才触发，
		// 否则窗口一过、再失败一轮就立刻切，冷却等于没起作用
		// （与安卓 AutoFailover.Tracker.recordRound 同一语义）。
		a.mu.Lock()
		a.failCount = 0
		a.mu.Unlock()
		return
	}
	// 用户中途手动换节点了就不再切（别把新选的节点切走）。
	a.mu.Lock()
	stillCurrent := a.state.SelectedNode == current
	a.mu.Unlock()
	if !stillCurrent {
		a.mu.Lock()
		a.failCount = 0
		a.mu.Unlock()
		return
	}
	alt := a.pickFailoverTarget(current, manual)
	if alt == "" {
		logger.Printf("断线检测：%s 不通，但没有其他能用的节点，不切", current)
		return
	}
	if err := a.selectNodeInternal(alt); err != nil {
		logger.Printf("断线自动切备失败: %v", err)
		return
	}
	a.mu.Lock()
	a.failCount = 0
	a.lastFailoverAt = time.Now()
	a.state.FailoverFrom = current
	a.mu.Unlock()
	a.recordFailoverEvent(current, alt, "双目标双轮确认失败")
	a.saveState()
	logger.Printf("断线自动切备：%s 不通，已切到 %s", current, alt)
	notifyUser("已自动切换节点", fmt.Sprintf("%s 不通，已切到 %s", current, alt))
	// v2.8.0：切换后验证新节点真通，不通自动回滚。
	a.verifyFailoverSwitch(current, alt)
}

// verifyFailoverSwitch：切备后马上探新节点双目标；都失败就切回原节点。
func (a *App) verifyFailoverSwitch(from, to string) {
	a.mu.Lock()
	current := a.state.SelectedNode
	running := a.running
	a.mu.Unlock()
	if !running || current != to {
		return
	}
	gOk, cOk := a.probeDualTargets(to)
	if !newNodeDead(gOk, cOk) {
		return
	}
	a.mu.Lock()
	stillCurrent := a.state.SelectedNode == to
	a.mu.Unlock()
	if !stillCurrent {
		return
	}
	if err := a.selectNodeInternal(from); err != nil {
		logger.Printf("切备验证失败、回滚失败: %v", err)
		return
	}
	a.markLatestFailoverRolledBack()
	a.mu.Lock()
	a.state.FailoverFrom = ""
	a.mu.Unlock()
	a.saveState()
	logger.Printf("切备验证：%s 不通，已切回 %s", to, from)
	notifyUser("新节点验证不通，已切回", fmt.Sprintf("%s 不通，已切回 %s", to, from))
}

// pickFailoverTarget：从除 current 外的节点里挑一个能用的。
// 排序见 rankFailoverCandidates：用户拖的优先级 → 协议不同优先 → 延迟最低；
// 手动选的节点最后才考虑——它恢复了也不自动切回去，
// 除非它是唯一能用的（总比没节点强）。
func (a *App) pickFailoverTarget(current, manual string) string {
	a.mu.Lock()
	var candidates []string
	for _, n := range a.proxies {
		if n == current || n == autoGroupName {
			continue
		}
		candidates = append(candidates, n)
	}
	order := append([]string{}, a.state.FailoverOrder...)
	a.mu.Unlock()
	if len(candidates) == 0 {
		return ""
	}
	batch := &delayBatch{}
	type probeRes struct {
		name string
		ms   int
	}
	ch := make(chan probeRes, len(candidates))
	for _, n := range candidates {
		go func(n string) {
			r := a.delayNode(n, batch)
			a.recordStability(n, r.MS)
			ch <- probeRes{n, r.MS}
		}(n)
	}
	delays := map[string]int{}
	for i := 0; i < len(candidates); i++ {
		pr := <-ch
		delays[pr.name] = pr.ms
	}
	return rankFailoverCandidates(delays, candidates, current, manual, a.proxyTypeOf, order)
}

// pickBestNodeForTest 供测试用：从 delays 里挑延迟最低的候选（不含 current）。
func pickBestNodeForTest(delays map[string]int, candidates []string, current, manual string) string {
	best := ""
	bestMs := 0
	bestManual := ""
	bestManualMs := 0
	for _, n := range candidates {
		if n == current {
			continue
		}
		d, ok := delays[n]
		if !ok || d < 0 {
			continue
		}
		if n == manual {
			if bestManual == "" || d < bestManualMs {
				bestManual, bestManualMs = n, d
			}
			continue
		}
		if best == "" || d < bestMs {
			best, bestMs = n, d
		}
	}
	if best != "" {
		return best
	}
	return bestManual
}
