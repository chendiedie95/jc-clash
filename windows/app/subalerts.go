// subalerts.go：订阅到期/流量提醒（A2）与订阅拉取失败提醒（B5），v2.3.1。
//
// A2：订阅信息里有到期日或剩余流量（subscription-userinfo 头）时，
// 到期前 3 天、剩余流量不到 10% 各提醒一次；没有这些信息的订阅不提醒，不瞎报。
// 提醒过一次后记下来，条件解除（比如续费了）才重置，下次再满足时再报。
//
// B5：订阅自动更新失败（拉不到、401、解析失败）时发一条通知，告诉用户
// 是哪个订阅失败了、什么原因；连续失败不刷屏，一天同一个订阅最多报一次。
// 只管自动更新（定时任务/启动时更新），手动点“更新”失败时界面上已经能看到，不再弹通知。
package main

import (
	"fmt"
	"os"
	"strconv"
	"strings"
	"time"
)

// subAlertCheck：按 userinfo 算要不要提醒（纯函数，可测试）。
// expireSoon：到期日在 3 天内（含已到期）；lowTraffic：剩余流量不到总量的 10%。
func subAlertCheck(info *subUserInfo, nowUnix int64) (expireSoon, lowTraffic bool) {
	if info == nil {
		return false, false
	}
	if info.Expire > 0 && info.Expire-nowUnix <= 3*86400 {
		expireSoon = true
	}
	if info.Total > 0 {
		left := info.Total - info.Upload - info.Download
		if left < 0 {
			left = 0
		}
		if left*10 < info.Total {
			lowTraffic = true
		}
	}
	return
}

// subAlertInterval：定期扫订阅提醒的间隔（默认 1 小时；测试可用环境变量覆盖）。
func subAlertInterval() time.Duration {
	if v := os.Getenv("JCCLASH_SUBALERT_SECONDS"); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n >= 5 {
			return time.Duration(n) * time.Second
		}
	}
	return time.Hour
}

func (a *App) subAlertLoop() {
	time.Sleep(30 * time.Second) // 启动后先等订阅恢复
	a.checkSubAlerts()
	t := time.NewTicker(subAlertInterval())
	defer t.Stop()
	for range t.C {
		a.checkSubAlerts()
	}
}

// checkSubAlerts 扫一遍订阅，到期/流量满足条件就发通知（各一次；条件解除后重置）。
func (a *App) checkSubAlerts() {
	a.mu.Lock()
	subs := append([]SubEntry{}, a.state.Subscriptions...)
	warnedE := a.state.SubWarnedExpire
	warnedT := a.state.SubWarnedTraffic
	a.mu.Unlock()
	if warnedE == nil {
		warnedE = map[string]int64{}
	}
	if warnedT == nil {
		warnedT = map[string]bool{}
	}
	now := time.Now().Unix()
	changed := false
	for _, s := range subs {
		info := parseSubUserInfo(s.UserInfo)
		if info == nil {
			continue
		}
		name := subDisplayName(s.Name, s.URL)
		expireSoon, lowTraffic := subAlertCheck(info, now)
		if expireSoon {
			// 按“订阅 + 到期日”记，续费换了到期日会再提醒一次
			if warnedE[s.URL] != info.Expire {
				warnedE[s.URL] = info.Expire
				changed = true
				var msg string
				switch {
				case info.Expire <= now:
					msg = fmt.Sprintf("%s 已到期", name)
				case info.Expire-now < 86400:
					msg = fmt.Sprintf("%s 今天到期", name)
				default:
					msg = fmt.Sprintf("%s %d 天后到期", name, (info.Expire-now)/86400)
				}
				notifyUser("订阅快到期了", msg)
			}
		}
		if lowTraffic {
			if !warnedT[s.URL] {
				warnedT[s.URL] = true
				changed = true
				left := info.Total - info.Upload - info.Download
				if left < 0 {
					left = 0
				}
				pct := 0
				if info.Total > 0 {
					pct = int(left * 100 / info.Total)
				}
				notifyUser("订阅流量快用完了", fmt.Sprintf("%s 剩余流量不足 10%%（还剩 %s，约 %d%%）", name, formatGB(left), pct))
			}
		} else if warnedT[s.URL] {
			warnedT[s.URL] = false
			changed = true
		}
	}
	if changed {
		a.mu.Lock()
		a.state.SubWarnedExpire = warnedE
		a.state.SubWarnedTraffic = warnedT
		a.mu.Unlock()
		a.saveState()
	}
}

// subFailShort：订阅失败原因缩写（通知里一句话说清）。
func subFailShort(errMsg string) string {
	e := errMsg
	switch {
	case strings.Contains(e, "401"):
		return "账号验证失败（401）"
	case strings.Contains(e, "404"):
		return "订阅地址不存在（404）"
	case strings.Contains(e, "没有可用的节点"):
		return "订阅里没有可用节点"
	case strings.Contains(e, "timeout") || strings.Contains(e, "超时") || strings.Contains(e, "timed out"):
		return "拉取超时"
	case strings.Contains(e, "解析失败"):
		return "订阅解析失败"
	default:
		if len([]rune(e)) > 40 {
			return string([]rune(e)[:40]) + "…"
		}
		return e
	}
}

// subFailNotifyDue：同一订阅一天最多报一次（纯函数，可测试）。
func subFailNotifyDue(notified map[string]string, rawURL, today string) bool {
	if notified == nil {
		return true
	}
	return notified[rawURL] != today
}

// noteSubFailure：记一次自动更新失败并通知（一天同一订阅一次）。
func (a *App) noteSubFailure(rawURL, errMsg string) {
	name := subDisplayName("", rawURL)
	if name == "订阅" {
		name = subMaskURL(rawURL)
	}
	today := time.Now().Format("2006-01-02")
	a.mu.Lock()
	if a.state.SubFailNotified == nil {
		a.state.SubFailNotified = map[string]string{}
	}
	if a.state.SubFailNotified[rawURL] == today {
		a.mu.Unlock()
		return
	}
	a.state.SubFailNotified[rawURL] = today
	a.mu.Unlock()
	a.saveState()
	notifyUser("订阅更新失败", fmt.Sprintf("%s 更新失败：%s", name, subFailShort(errMsg)))
}

// reportAutoSubFailures：自动更新失败后，按模式报出失败的订阅。
// 单订阅模式报当前那条；聚合模式报 applyAggregated 里记下的失败列表。
func (a *App) reportAutoSubFailures(err error) {
	a.mu.Lock()
	aggregated := a.state.Aggregated
	subURL := a.state.SubscriptionURL
	failures := append([]subFailErr{}, a.lastAggFailures...)
	a.mu.Unlock()
	if aggregated {
		if len(failures) == 0 {
			return
		}
		for _, f := range failures {
			a.noteSubFailure(f.URL, f.Err)
		}
		return
	}
	if subURL == "" {
		return
	}
	msg := ""
	if err != nil {
		msg = err.Error()
	}
	a.noteSubFailure(subURL, msg)
}

// subFailErr：聚合更新里某条订阅的失败记录。
type subFailErr struct {
	URL string
	Err string
}
