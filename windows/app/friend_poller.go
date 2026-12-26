// friend_poller.go：“有人用节点”提醒轮询（v2.3.1）。
//
// 只做提醒，不存日志（连接日志只在用户自己的私有仓库里，App 里不留）。
// 去重只记事件 id（AppState.FriendSeenIDs），重启不重复提醒。
// 首次成功拉取只记基线、不补发历史提醒，不然头一次会一下子刷几十条。
//
// 拉取失败（没网、401、超时、解析坏了）都静悄悄，下次再试，不弹错。
package main

import (
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"time"
)

// friendPollInterval 轮询间隔（默认 15 分钟；测试可用 JCCLASH_FRIEND_POLL_SECONDS 覆盖）。
func friendPollInterval() time.Duration {
	if v := os.Getenv("JCCLASH_FRIEND_POLL_SECONDS"); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n >= 2 {
			return time.Duration(n) * time.Second
		}
	}
	return 15 * time.Minute
}

// friendEventsURLOverride 测试用：直接指定事件接口地址（不走订阅推导）。
func friendEventsURLOverride() string {
	return os.Getenv("JCCLASH_FRIEND_EVENTS_URL")
}

// friendPollLoop 每 15 分钟拉一次圣何塞事件接口，新事件发系统通知。
func (a *App) friendPollLoop() {
	time.Sleep(10 * time.Second) // 启动后先等界面起来
	for {
		a.friendPollOnce()
		time.Sleep(friendPollInterval())
	}
}

// friendPollOnce 拉一次并处理新事件。开关关着、没有圣何塞订阅、
// 拉取失败时都静悄悄返回，不抛异常。
func (a *App) friendPollOnce() {
	a.mu.Lock()
	enabled := !a.state.FriendAlertOff
	firstSync := !a.state.FriendFirstSync
	seen := map[string]bool{}
	for _, id := range a.state.FriendSeenIDs {
		seen[id] = true
	}
	var subURLs []string
	for _, s := range a.state.Subscriptions {
		subURLs = append(subURLs, s.URL)
	}
	if a.state.SubscriptionURL != "" {
		subURLs = append(subURLs, a.state.SubscriptionURL)
	}
	a.mu.Unlock()
	if !enabled {
		return
	}
	eventsURL := friendEventsURLOverride()
	var subURL string
	if eventsURL == "" {
		subURL = findSanJoseSub(subURLs)
		if subURL == "" {
			return
		}
		eventsURL = friendEventsURL(subURL)
		if eventsURL == "" {
			return
		}
	}
	body, err := a.fetchFriendEvents(eventsURL, subURL)
	if err != nil {
		logger.Printf("节点提醒：拉取失败（下次再试）: %v", err)
		return
	}
	events, err := parseFriendEvents(body)
	if err != nil {
		logger.Printf("节点提醒：解析失败（下次再试）: %v", err)
		return
	}
	fresh := filterNewFriendEvents(events, seen)
	batchIDs := map[string]bool{}
	for _, e := range events {
		batchIDs[e.ID] = true
	}
	kept := pruneFriendSeenIDs(seen, batchIDs)
	keptList := make([]string, 0, len(kept))
	for id := range kept {
		keptList = append(keptList, id)
	}
	a.mu.Lock()
	a.state.FriendSeenIDs = keptList
	a.state.FriendFirstSync = true
	a.mu.Unlock()
	a.saveState()
	if firstSync {
		logger.Printf("节点提醒：首次同步 %d 条事件（只记基线，不补发提醒）", len(events))
		return
	}
	for _, e := range fresh {
		logger.Printf("节点提醒：%s", friendDescribe(e))
		notifyFriendEvent(friendTypeText(e.Type), friendDescribe(e))
	}
}

// fetchFriendEvents 拉事件接口：认证头复用订阅链接里的 userinfo → Basic（订阅同款）。
func (a *App) fetchFriendEvents(eventsURL, subURL string) ([]byte, error) {
	u, err := url.Parse(eventsURL)
	if err != nil {
		return nil, err
	}
	client := a.directClient("节点提醒", []string{u.Hostname()}, 15*time.Second)
	req, err := http.NewRequest("GET", eventsURL, nil)
	if err != nil {
		return nil, err
	}
	// 认证用的账号密码：优先订阅链接里的 userinfo，其次事件地址自己带的 userinfo
	var user, pass string
	if subURL != "" {
		if su, err := url.Parse(subURL); err == nil && su.User != nil {
			user = su.User.Username()
			pass, _ = su.User.Password()
		}
	}
	if user == "" && u.User != nil {
		user = u.User.Username()
		pass, _ = u.User.Password()
	}
	if user != "" {
		req.SetBasicAuth(user, pass)
	}
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return nil, fmt.Errorf("事件接口返回 %d", resp.StatusCode)
	}
	return io.ReadAll(io.LimitReader(resp.Body, 1<<20))
}
