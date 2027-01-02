package main

import "testing"

func TestNormalizeCloseBehavior(t *testing.T) {
	if got := normalizeCloseBehavior(""); got != CloseBehaviorTray {
		t.Fatalf("空值应回落到 tray，实际 %q", got)
	}
	if got := normalizeCloseBehavior("bogus"); got != CloseBehaviorTray {
		t.Fatalf("非法值应回落到 tray，实际 %q", got)
	}
	if got := normalizeCloseBehavior("quit"); got != CloseBehaviorQuit {
		t.Fatalf("quit 应原样保留，实际 %q", got)
	}
	if got := normalizeCloseBehavior("ask"); got != CloseBehaviorAsk {
		t.Fatalf("ask 应原样保留，实际 %q", got)
	}
}

func TestCloseAction(t *testing.T) {
	if got := closeAction(""); got != "tray" {
		t.Fatalf("默认应藏托盘，实际 %q", got)
	}
	if got := closeAction("tray"); got != "tray" {
		t.Fatalf("tray 应藏托盘，实际 %q", got)
	}
	if got := closeAction("quit"); got != "quit" {
		t.Fatalf("quit 应退出，实际 %q", got)
	}
	if got := closeAction("ask"); got != "ask" {
		t.Fatalf("ask 应问一次，实际 %q", got)
	}
}

func TestApplyCloseChoice(t *testing.T) {
	cases := []struct {
		choice   string
		action   string
		remember bool
		behavior string
	}{
		{"留在托盘", "tray", false, ""},
		{"退出程序", "quit", false, ""},
		{"留在托盘并记住", "tray", true, CloseBehaviorTray},
		{"退出程序并记住", "quit", true, CloseBehaviorQuit},
		{"取消", "cancel", false, ""},
		{"", "cancel", false, ""},
	}
	for _, c := range cases {
		action, remember, behavior := applyCloseChoice(c.choice)
		if action != c.action || remember != c.remember || behavior != c.behavior {
			t.Fatalf("选择 %q 应得 (%q,%v,%q)，实际 (%q,%v,%q)",
				c.choice, c.action, c.remember, c.behavior,
				action, remember, behavior)
		}
	}
}
