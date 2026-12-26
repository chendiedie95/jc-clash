// failover.go：断线自动切备（v2.3.1；v2.3.5 B② 改成“稳”字优先）。
//
// 当前用的节点挂了（连续三轮测速不通），自动切到下一个能用的节点，
// 切了发一条通知告诉用户换到哪个节点了。延迟偶尔升高不换线，
// 连续三轮确认失败才换；切过去后原线路恢复了也不自动切回去，防来回横跳。
// 手动选的节点记在 AppState.ManualNode：被切走后等它恢复了也不自动切回去，
// 免得来回跳，用户自己再选。5 分钟内最多切一次，免得所有节点都坏时来回切。
// 控制器连不上（核心本身的问题）不算节点挂，交给看门狗处理。
package main

import (
	"fmt"
	"os"
	"strconv"
	"strings"
	"time"
)

// failoverNeedFails：连续几次测速不通才切备（v2.3.5 B②：2 → 3，稳字优先）。
const failoverNeedFails = 3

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

func (a *App) failoverLoop() {
	time.Sleep(15 * time.Second) // 启动后先等核心起来
	t := time.NewTicker(failoverInterval())
	defer t.Stop()
	for range t.C {
		a.failoverCheck()
	}
}

// failoverCheck 探一次当前节点：通了清零；连续三轮不通就切备。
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
	fails++
	a.mu.Lock()
	a.failCount = fails
	a.mu.Unlock()
	if fails < failoverNeedFails {
		logger.Printf("断线检测：%s 第 %d 次测不通（%s），再坏一次就切备", current, fails, res.Reason)
		return
	}
	if !lastFailover.IsZero() && time.Since(lastFailover) < failoverCooldown {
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
	a.saveState()
	logger.Printf("断线自动切备：%s 不通，已切到 %s", current, alt)
	notifyUser("已自动切换节点", fmt.Sprintf("%s 不通，已切到 %s", current, alt))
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
