// failover280_test.go：v2.8.0 确认式故障转移的单测
// （双目标双轮判定、切换后验证、事件记录与撤销、回滚标记）。
package main

import (
	"testing"
)

func boolPtr(b bool) *bool { return &b }

func TestFailover280DualRound(t *testing.T) {
	// 双目标都失败才算一轮失败。
	if f, inc := dualRoundFailed(boolPtr(false), boolPtr(false)); !f || inc {
		t.Fatalf("双目标都失败应算一轮失败，实际 failed=%v inconclusive=%v", f, inc)
	}
	// 任一目标通就不算失败。
	if f, _ := dualRoundFailed(boolPtr(true), boolPtr(false)); f {
		t.Fatal("Google 通了就不应算一轮失败")
	}
	if f, _ := dualRoundFailed(boolPtr(false), boolPtr(true)); f {
		t.Fatal("Cloudflare 通了就不应算一轮失败")
	}
	// 没探到（控制器连不上等）不计数。
	if _, inc := dualRoundFailed(nil, nil); !inc {
		t.Fatal("都没探到应算无结论")
	}
	if f, inc := dualRoundFailed(boolPtr(false), nil); f || !inc {
		t.Fatalf("只探到一半应算无结论、不计数，实际 failed=%v inconclusive=%v", f, inc)
	}
}

func TestFailover280NewNodeDead(t *testing.T) {
	if !newNodeDead(boolPtr(false), boolPtr(false)) {
		t.Fatal("新节点双目标都失败应判死")
	}
	if newNodeDead(boolPtr(true), boolPtr(false)) {
		t.Fatal("新节点任一目标通就不应判死")
	}
	if newNodeDead(nil, nil) {
		t.Fatal("新节点没探到不应判死（不误回滚）")
	}
}

func TestFailover280Events(t *testing.T) {
	a := &App{state: AppState{}}
	a.recordFailoverEvent("节点A", "节点B", "双目标双轮确认失败")
	if len(a.state.FailoverEvents) != 1 {
		t.Fatalf("应记 1 条事件，实际 %d", len(a.state.FailoverEvents))
	}
	ev := a.state.FailoverEvents[0]
	if ev.From != "节点A" || ev.To != "节点B" || ev.RolledBack || ev.Reverted {
		t.Fatalf("事件字段不对：%+v", ev)
	}
	// 标记回滚与撤销。
	a.markLatestFailoverRolledBack()
	if !a.state.FailoverEvents[0].RolledBack {
		t.Fatal("markLatestFailoverRolledBack 应打上回滚标记")
	}
	a.markLatestFailoverReverted()
	if !a.state.FailoverEvents[0].Reverted {
		t.Fatal("markLatestFailoverReverted 应打上撤销标记")
	}
	// 50 条上限：多记 55 条，最旧的被丢掉。
	for i := 0; i < 55; i++ {
		a.recordFailoverEvent("节点A", "节点B", "test")
	}
	if len(a.state.FailoverEvents) != 50 {
		t.Fatalf("事件上限应为 50 条，实际 %d", len(a.state.FailoverEvents))
	}
}

func TestFailover280RevertGuards(t *testing.T) {
	// 没有原节点：不可撤销。
	a := &App{state: AppState{SelectedNode: "节点B"}}
	if a.revertFailover() {
		t.Fatal("没有 FailoverFrom 时 revertFailover 应返回 false")
	}
	// 原节点不在订阅里：不可撤销。
	a.state.FailoverFrom = "节点X"
	a.proxies = []string{"节点A", "节点B"}
	if a.revertFailover() {
		t.Fatal("原节点不在订阅里时 revertFailover 应返回 false")
	}
	// 原节点就是当前节点：不可撤销。
	a.state.FailoverFrom = "节点B"
	if a.revertFailover() {
		t.Fatal("原节点就是当前节点时 revertFailover 应返回 false")
	}
	// 原节点在订阅里但核心没跑：切不回去，返回 false 且原节点记录保留。
	a.state.FailoverFrom = "节点A"
	if a.revertFailover() {
		t.Fatal("核心没跑时 revertFailover 应返回 false")
	}
	if a.state.FailoverFrom != "节点A" {
		t.Fatal("回滚失败时 FailoverFrom 应保留，留待下次再试")
	}
}
