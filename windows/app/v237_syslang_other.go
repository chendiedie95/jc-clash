//go:build !windows

package main

import "os"

// v237_syslang_other.go：非 Windows（沙箱/Linux 测试）上读环境变量
// 判定系统语言：LANG / LC_ALL / LANGUAGE 前缀 en* → 英文，
// zh* → 中文，ja* → 日语，es* → 西班牙语，其他或读不到 → 中文（默认中文）。
func detectSystemLanguage() string {
	for _, k := range []string{"LC_ALL", "LANG", "LANGUAGE"} {
		if v := os.Getenv(k); v != "" {
			return mapSystemLanguage(0, v)
		}
	}
	return "zh"
}
