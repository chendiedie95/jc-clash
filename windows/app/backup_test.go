package main

import "testing"

// TestDecodeBackupFileWithScanned：备份里含扫码订阅条目时，恢复校验不应
// 把 local://scanned 当远程链接验 URL（v2.3.2 修：e2e 里备份恢复被误杀）。
func TestDecodeBackupFileWithScanned(t *testing.T) {
	app := &App{dataDir: t.TempDir()}
	app.state.Subscriptions = []SubEntry{
		{Name: "测试订阅", URL: "https://example.com/sub.yaml", NodeCount: 3},
		{Name: scannedSubName, URL: scannedSubURL, NodeCount: 2},
	}
	data, err := app.exportBackupBytes()
	if err != nil {
		t.Fatalf("导出备份失败: %v", err)
	}
	key, err := app.backupKey()
	if err != nil {
		t.Fatalf("取备份密钥失败: %v", err)
	}
	payload, err := decodeBackupFile(data, key)
	if err != nil {
		t.Fatalf("含扫码订阅的备份应能解开: %v", err)
	}
	if len(payload.Subscriptions) != 2 || payload.Subscriptions[1].URL != scannedSubURL {
		t.Fatalf("解开的备份订阅得到 %v", payload.Subscriptions)
	}
	// 对照：外网 http 订阅的备份仍应被拒
	app.state.Subscriptions = []SubEntry{{Name: "坏订阅", URL: "http://example.com/sub.yaml"}}
	data, err = app.exportBackupBytes()
	if err != nil {
		t.Fatalf("导出坏备份失败: %v", err)
	}
	if _, err := decodeBackupFile(data, key); err == nil {
		t.Fatalf("外网 http 订阅的备份应被拒")
	}
}
