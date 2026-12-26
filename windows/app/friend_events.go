// friend_events.go：“有人用节点”提醒的纯逻辑（v2.3.1，与安卓 FriendEvents.kt 同一套逻辑）。
//
// 服务端是圣何塞上的事件接口（friend-events.json），走订阅同款 Basic 鉴权，
// 只有拿着订阅账号密码的人能拉到——也就是只有用户自己。
// App 每 15 分钟拉一次，有没见过的事件 id 就发一条系统通知。
//
// 隐私边界：App 里不存连接日志、不显示日志（日志只在用户自己的私有仓库里）。
// App 里只记“见过的事件 id”用来去重，重启不重复提醒。
package main

import (
	"encoding/json"
	"net/url"
	"strings"
	"time"
)

// friendEventsHost：事件接口只在圣何塞订阅的同站上。
const friendEventsHost = "sanjose.jian.loc.cc"

const friendEventsPath = "/friend-events.json"

// friendMaxSeenIDs：去重集合上限（防无限长；接口本身只留最近 100 条）。
const friendMaxSeenIDs = 200

// friendGeo 是一条连接事件的归属地（接口没给时整个 geo 为 nil）。
type friendGeo struct {
	Country string
	Region  string
	City    string
	ISP     string
}

// friendEvent 是一条连接事件。TsEpoch 是秒（接口同时给 ts 字符串与 ts_epoch）。
type friendEvent struct {
	ID      string
	TsEpoch int64
	Server  string
	Type    string
	IP      string
	Geo     *friendGeo
}

// friendEventsURL 从订阅链接推事件接口地址：只认圣何塞订阅（host 必须是
// sanjose.jian.loc.cc），scheme + host + 端口 + userinfo 原样保留，
// 路径换成 /friend-events.json。不是圣何塞订阅返回 ""。
func friendEventsURL(subURL string) string {
	if subURL == "" {
		return ""
	}
	u, err := url.Parse(subURL)
	if err != nil {
		return ""
	}
	if !strings.EqualFold(u.Scheme, "https") {
		return ""
	}
	if !strings.EqualFold(u.Hostname(), friendEventsHost) {
		return ""
	}
	var sb strings.Builder
	sb.WriteString("https://")
	if u.User != nil {
		sb.WriteString(u.User.String() + "@")
	}
	sb.WriteString(u.Hostname())
	if u.Port() != "" {
		sb.WriteString(":" + u.Port())
	}
	sb.WriteString(friendEventsPath)
	return sb.String()
}

// findSanJoseSub 在一堆订阅链接里找圣何塞那条（返回原链接，没找到返回 ""）。
func findSanJoseSub(urls []string) string {
	for _, raw := range urls {
		u, err := url.Parse(raw)
		if err != nil {
			continue
		}
		if strings.EqualFold(u.Scheme, "https") && strings.EqualFold(u.Hostname(), friendEventsHost) {
			return raw
		}
	}
	return ""
}

// parseFriendEvents 解析 {"events": [...]}。字段缺了用默认值顶上去（geo 缺了就是
// nil）；整段不是 JSON 对象、或 events 不是数组时返回错误。没 id 的条目直接跳过（没法去重）。
func parseFriendEvents(body []byte) ([]friendEvent, error) {
	var root struct {
		Events []struct {
			ID      string `json:"id"`
			Ts      string `json:"ts"`
			TsEpoch int64  `json:"ts_epoch"`
			Server  string `json:"server"`
			Type    string `json:"type"`
			IP      string `json:"ip"`
			Geo     *struct {
				Country    string `json:"country"`
				RegionName string `json:"regionName"`
				City       string `json:"city"`
				ISP        string `json:"isp"`
			} `json:"geo"`
		} `json:"events"`
	}
	if err := json.Unmarshal(body, &root); err != nil {
		return nil, err
	}
	out := []friendEvent{}
	for _, e := range root.Events {
		if e.ID == "" {
			continue
		}
		epoch := e.TsEpoch
		if epoch <= 0 {
			epoch = parseFriendISOTime(e.Ts)
		}
		var geo *friendGeo
		if e.Geo != nil {
			geo = &friendGeo{Country: e.Geo.Country, Region: e.Geo.RegionName, City: e.Geo.City, ISP: e.Geo.ISP}
		}
		out = append(out, friendEvent{ID: e.ID, TsEpoch: epoch, Server: e.Server, Type: e.Type, IP: e.IP, Geo: geo})
	}
	return out, nil
}

// parseFriendISOTime：ISO 时间转 epoch 秒；转不了返回 0（ts_epoch 优先，ISO 只是兜底）。
func parseFriendISOTime(iso string) int64 {
	if iso == "" {
		return 0
	}
	layouts := []string{
		"2006-01-02T15:04:05Z",
		"2006-01-02T15:04:05.999Z",
		"2006-01-02T15:04:05-07:00",
	}
	for _, l := range layouts {
		if t, err := time.Parse(l, iso); err == nil {
			return t.Unix()
		}
	}
	return 0
}

// filterNewFriendEvents：没见过的新事件（按 id 去重，保持接口返回的顺序）。
func filterNewFriendEvents(events []friendEvent, seen map[string]bool) []friendEvent {
	var out []friendEvent
	for _, e := range events {
		if !seen[e.ID] {
			out = append(out, e)
		}
	}
	return out
}

// pruneFriendSeenIDs：去重集合瘦身，只留还在新批次里的 id；批次为空时原样保留
// （接口偶尔回空列表不能把去重状态清掉，否则旧事件会重复提醒）。
// 超上限时只留新批次的 id。
func pruneFriendSeenIDs(seen map[string]bool, batchIDs map[string]bool) map[string]bool {
	if len(batchIDs) == 0 {
		if seen == nil {
			return map[string]bool{}
		}
		return seen
	}
	out := map[string]bool{}
	for id := range seen {
		if batchIDs[id] {
			out[id] = true
		}
	}
	for id := range batchIDs {
		out[id] = true
	}
	if len(out) > friendMaxSeenIDs {
		return batchIDs
	}
	return out
}

// friendGeoText：归属地拼成一句：国家 省 市 运营商，空的跳过；全空返回“归属地未知”。
func friendGeoText(geo *friendGeo) string {
	if geo == nil {
		return "归属地未知"
	}
	var parts []string
	for _, p := range []string{geo.Country, geo.Region, geo.City, geo.ISP} {
		if p != "" {
			parts = append(parts, p)
		}
	}
	if len(parts) == 0 {
		return "归属地未知"
	}
	return strings.Join(parts, " ")
}

// friendTypeText：事件类型说成人话。
func friendTypeText(typ string) string {
	switch typ {
	case "friend_online":
		return "朋友上线"
	case "friend_offline":
		return "朋友下线"
	case "new_ip":
		return "陌生 IP 连上"
	default:
		return "有人用节点"
	}
}

// friendServerText：服务器说成人话（目前只有 sanjose，以后接别的站直接加）。
func friendServerText(server string) string {
	switch server {
	case "sanjose":
		return "圣何塞"
	case "yunyoo":
		return "云悠"
	case "singapore":
		return "新加坡"
	case "hax":
		return "Hax"
	case "neoheberg":
		return "Neoheberg"
	default:
		if server == "" {
			return "节点"
		}
		return server
	}
}

// friendDescribe：通知正文，一行写清服务器、什么事、IP、归属地。
func friendDescribe(e friendEvent) string {
	s := friendServerText(e.Server) + " · " + friendTypeText(e.Type)
	if e.IP != "" {
		s += " · " + e.IP
	}
	s += " · " + friendGeoText(e.Geo)
	return s
}
