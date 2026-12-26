// corechoice.go：核心选择判定（2b 步骤 ③，不接自研核）。
//
// 三层判定（DESIGN.md §6.2）中的第 ① 层——共享谓词（App 侧，Windows 端）：
// IsJcCoreEligible(node) = IsVlessReality(node)，语义与 jc-core 侧
// coreapi.IsVlessReality 完全一致（type==vless 且 tls 开且 reality 公钥与
// short-id 都在；flow 为空或 xtls-r-vision/xtls-rprx-vision；network 为空或 tcp）。
// 第 ② 层是 UI 置灰（ui.html），第 ③ 层是 JcCore 适配器守卫（第 5 步，
// JcCore.Start/ApplyConfig/SelectNode 回 ErrNodeNotEligible）。
//
// 注意：适用比例重数由安卓端那路负责（G-5），这里只按 IsVlessReality 实现，
// 不重复数。重名节点结论也由安卓端出（G-9），这里不做去重。
//
// 存储：AppState.CoreChoice，键名 core_choice（两端一致），值 "mihomo" /
// "jc-core"，默认 "mihomo"（老用户升级后行为不变）。
// 回落规则（DESIGN.md §6.4，已定）：启动时节点不适用自动回落默认核心并
// 提示一次；运行中切到不适用节点不许悄悄改核心选择；自研核启动失败不自动
// 回落、只提示并给一键切回按钮——后两条的引擎侧实现在第 5 步，这里只落
// 设置项与判定，引擎仍是 mihomo。
package main

import (
	"miniclash/coreapi"
)

// 核心选择的两档取值。
const (
	// CoreChoiceMihomo 默认核心（全协议）。
	CoreChoiceMihomo = "mihomo"
	// CoreChoiceJcCore 自研核（仅 VLESS+Reality）。
	CoreChoiceJcCore = "jc-core"
)

// normalizeCoreChoice：非法/空值回落到默认核心。
func normalizeCoreChoice(s string) string {
	if s == CoreChoiceJcCore {
		return CoreChoiceJcCore
	}
	return CoreChoiceMihomo
}

// IsJcCoreEligible：一条节点 map（proxyMaps 里的结构）是否适用自研核。
// 转换复用 nodeFromMap（mihomo_core.go，DESIGN.md §5.4 的转换规则：
// 缺字段不补默认值，缺了就是缺了）。
func IsJcCoreEligible(m map[string]interface{}) bool {
	return coreapi.IsVlessReality(nodeFromMap(m))
}

// ExplainIneligible：节点不适用自研核的原因（给 UI 的置灰提示用）；
// 适用时返回 ""。检查顺序与 IsVlessReality 的判定条件一一对应。
func ExplainIneligible(m map[string]interface{}) string {
	n := nodeFromMap(m)
	switch {
	case n.Type != "vless":
		return "不是 VLESS 节点，自研核只支持 VLESS+Reality"
	case !n.TLS:
		return "未开启 TLS，自研核只支持 VLESS+Reality"
	case n.RealityPublicKey == "":
		return "没有 Reality 公钥，自研核只支持 VLESS+Reality"
	case n.RealityShortID == "":
		return "没有 Reality short-id，自研核只支持 VLESS+Reality"
	case n.Flow != "" && n.Flow != "xtls-r-vision" && n.Flow != "xtls-rprx-vision":
		return "flow 不受支持，自研核只支持空或 xtls-r-vision"
	case n.Network != "" && n.Network != "tcp":
		return "传输层不是 TCP，自研核只支持 TCP"
	default:
		return ""
	}
}

// nodeEligibility：整份节点表按名给适用性与原因（apiProxies 回给界面置灰用）。
// "自动选择"是策略组不是节点，不进表。
func nodeEligibility(maps []interface{}) (eligible map[string]bool, reasons map[string]string) {
	eligible = map[string]bool{}
	reasons = map[string]string{}
	for _, p := range maps {
		m, ok := p.(map[string]interface{})
		if !ok {
			continue
		}
		name, _ := m["name"].(string)
		if name == "" || name == autoGroupName {
			continue
		}
		if IsJcCoreEligible(m) {
			eligible[name] = true
		} else {
			eligible[name] = false
			reasons[name] = ExplainIneligible(m)
		}
	}
	return eligible, reasons
}

// selectedNodeEligibleLocked：当前选中节点是否适用自研核（调用方持 a.mu）。
// 没选中节点、节点已不在表里时返回 false（不适用）。
func (a *App) selectedNodeEligibleLocked() bool {
	if a.state.SelectedNode == "" {
		return false
	}
	for _, p := range a.proxyMaps {
		m, ok := p.(map[string]interface{})
		if !ok {
			continue
		}
		if n, _ := m["name"].(string); n == a.state.SelectedNode {
			return IsJcCoreEligible(m)
		}
	}
	return false
}

// coreChoiceNoteLocked：核心选择为自研核、但当前节点不适用时的提示
// （调用方持 a.mu）。界面不露核心名，所以这里写“默认核心”而不是名字。
// 引擎在第 5 步之前仍是默认核心——这条提示说的是“设置已记下、但当前节点
// 走不了自研核，仍用默认核心”，不切换、不改设置值。
func (a *App) coreChoiceNoteLocked() string {
	if normalizeCoreChoice(a.state.CoreChoice) != CoreChoiceJcCore {
		return ""
	}
	if a.state.SelectedNode == "" {
		return ""
	}
	if a.selectedNodeEligibleLocked() {
		return ""
	}
	return "当前节点不支持自研核，仍用默认核心；选一个 VLESS+Reality 节点后自动切过去"
}
