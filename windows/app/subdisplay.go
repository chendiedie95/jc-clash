// subdisplay.go：订阅下拉菜单的展示逻辑（v2.3.1，与安卓 SubDisplay.kt 同一套逻辑）。
//
// 订阅名：按 host 认自家订阅（圣何塞 / 云悠 / TT / 家宽 / 机场），不认的直接用存下来的名字。
// 链接：只在确认删除这类地方展示，且账号密码那段打码（****），只显域名和路径；
// 下拉菜单的行里根本不显示链接。
// 剩余流量 / 到期日：取订阅服务器回的 subscription-userinfo 头
// （upload/download/total/expire），服务器不给就显示“未提供”——自家订阅服务器
// 不发这个头，只有机场这类标准订阅后端会发，不编数字。
// 上次更新时间：订阅导入/更新时记下的时间。
package main

import (
	"fmt"
	"net/url"
	"strconv"
	"strings"
	"time"
)

// subUserInfo 是 subscription-userinfo 头的解析结果（字节数；expire 为秒级时间戳，0=没有）。
type subUserInfo struct {
	Upload   int64
	Download int64
	Total    int64
	Expire   int64
}

// subKnownNames：自家订阅 host → 菜单里显示的名字。
var subKnownNames = map[string]string{
	"sanjose.jian.loc.cc":                  "圣何塞订阅",
	"yunyoo.jian.loc.cc":                   "云悠订阅",
	"tt.jian.loc.cc":                       "TT订阅",
	"aged-field-h8bstb4p.sin.unikraft.app": "家宽订阅",
	"dl.7800000.xyz":                       "机场订阅",
}

// subDisplayName：订阅名，先按链接的 host 认自家订阅，不认的用存下来的名字。
func subDisplayName(storedName, rawURL string) string {
	if rawURL != "" {
		if u, err := url.Parse(rawURL); err == nil {
			if known, ok := subKnownNames[strings.ToLower(u.Hostname())]; ok {
				return known
			}
		}
	}
	if storedName != "" {
		return storedName
	}
	return "订阅"
}

// subMaskURL：链接打码。有账号密码（userinfo）时那段换成 ****，只留域名和路径；
// 本来就没账号密码的原样返回；解析失败的把 "://...@" 那段盖掉，绝不明文摆出来。
func subMaskURL(rawURL string) string {
	if rawURL == "" {
		return ""
	}
	if u, err := url.Parse(rawURL); err == nil {
		if u.User == nil {
			return rawURL
		}
		var sb strings.Builder
		sb.WriteString(u.Scheme + "://****@" + u.Hostname())
		if u.Port() != "" {
			sb.WriteString(":" + u.Port())
		}
		sb.WriteString(u.Path)
		if u.RawQuery != "" {
			sb.WriteString("?" + u.RawQuery)
		}
		return sb.String()
	}
	if i := strings.Index(rawURL, "://"); i >= 0 {
		rest := rawURL[i+3:]
		if j := strings.Index(rest, "@"); j >= 0 {
			return rawURL[:i+3] + "****@" + rest[j+1:]
		}
	}
	return rawURL
}

// parseSubUserInfo 解析 subscription-userinfo 头：
// "upload=123; download=456; total=789; expire=1700000000"。
// 头为空、一个键都不认时返回 nil；缺的字段按 0 算。
func parseSubUserInfo(header string) *subUserInfo {
	if strings.TrimSpace(header) == "" {
		return nil
	}
	info := &subUserInfo{}
	seen := false
	for _, part := range strings.Split(header, ";") {
		kv := strings.SplitN(strings.TrimSpace(part), "=", 2)
		if len(kv) != 2 {
			continue
		}
		v, err := strconv.ParseInt(strings.TrimSpace(kv[1]), 10, 64)
		if err != nil {
			continue
		}
		switch strings.ToLower(strings.TrimSpace(kv[0])) {
		case "upload":
			info.Upload = v
			seen = true
		case "download":
			info.Download = v
			seen = true
		case "total":
			info.Total = v
			seen = true
		case "expire":
			info.Expire = v
			seen = true
		}
	}
	if !seen {
		return nil
	}
	return info
}

// formatGB：字节数 → GB 文案，10GB 以上取整（如 642GB），以下留一位小数。
func formatGB(bytes int64) string {
	gb := float64(bytes) / 1024 / 1024 / 1024
	if gb >= 10 {
		return fmt.Sprintf("%.0fGB", gb)
	}
	s := fmt.Sprintf("%.1fGB", gb)
	if strings.HasSuffix(s, ".0GB") {
		return strings.TrimSuffix(s, ".0GB") + "GB"
	}
	return s
}

// subRemainingText：剩余流量文案，total>0 才有，否则返回 ""（调用方不显示这一段）。
func subRemainingText(info *subUserInfo) string {
	if info == nil || info.Total <= 0 {
		return ""
	}
	left := info.Total - info.Upload - info.Download
	if left < 0 {
		left = 0
	}
	return "剩余 " + formatGB(left)
}

// subExpireText：到期日文案，expire>0 才有，否则返回 ""。
func subExpireText(info *subUserInfo) string {
	if info == nil || info.Expire <= 0 {
		return ""
	}
	return "到期 " + time.Unix(info.Expire, 0).Format("2006-01-02")
}

// subRelativeUpdateTime：上次更新的相对时间：刚刚 / X 分钟前 / X 小时前 / MM-dd HH:mm。
func subRelativeUpdateTime(mtimeUnix, nowUnix int64) string {
	diff := nowUnix - mtimeUnix
	if diff < 60 {
		return "刚刚"
	}
	if diff < 3600 {
		return fmt.Sprintf("%d 分钟前", diff/60)
	}
	if diff < 86400 {
		return fmt.Sprintf("%d 小时前", diff/3600)
	}
	return time.Unix(mtimeUnix, 0).Format("01-02 15:04")
}

// subBuildLine：下拉菜单里一行的小字：
// “4 个节点 · 剩余 206GB · 2 小时前更新”
// “25 个节点 · 到期 2027-01-01 · 2 小时前更新”
// “10 个节点 · 12-21 09:00 更新”（服务器没给流量头时）
// mtimeUnix<=0（没更新过）时不带更新时间那段。
func subBuildLine(nodeCount int, info *subUserInfo, mtimeUnix, nowUnix int64) string {
	parts := []string{fmt.Sprintf("%d 个节点", nodeCount)}
	if t := subRemainingText(info); t != "" {
		parts = append(parts, t)
	}
	if t := subExpireText(info); t != "" {
		parts = append(parts, t)
	}
	if mtimeUnix > 0 {
		parts = append(parts, subRelativeUpdateTime(mtimeUnix, nowUnix)+"更新")
	}
	return strings.Join(parts, " · ")
}
