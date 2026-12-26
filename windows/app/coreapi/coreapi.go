// Package coreapi 是 JCGo 自研核抽象层在 Windows 端的落点。
//
// 接口与结构本身不在这里重复定义：直接引用 jc-core 的 coreapi 包
// （github.com/chendiedie95/jc-core/coreapi，见 DESIGN.md §3.3；
// app/go.mod 里用 replace 指到 ~/workspace/jc-core）。
// 本包只做类型别名，让 App 侧代码写 coreapi.Core / coreapi.Node 即可，
// 同时保证两端（Windows 与 jc-core）用的永远是同一份接口定义。
// mihomo 适配器在 app/mihomo_core.go（package main），实现这里的 Core 接口。
package coreapi

import (
	jccoreapi "github.com/chendiedie95/jc-core/coreapi"
)

// 哨兵错误（与 jc-core coreapi 同一份）。
var (
	ErrNotSupported    = jccoreapi.ErrNotSupported
	ErrNotRunning      = jccoreapi.ErrNotRunning
	ErrAlreadyRunning  = jccoreapi.ErrAlreadyRunning
	ErrNodeNotEligible = jccoreapi.ErrNodeNotEligible
	ErrInvalidConfig   = jccoreapi.ErrInvalidConfig
)

// 状态、模式、测速方法。
type (
	State       = jccoreapi.State
	Mode        = jccoreapi.Mode
	DelayMethod = jccoreapi.DelayMethod
)

const (
	StateIdle     = jccoreapi.StateIdle
	StateStarting = jccoreapi.StateStarting
	StateRunning  = jccoreapi.StateRunning
	StateStopping = jccoreapi.StateStopping

	ModeRule   = jccoreapi.ModeRule
	ModeGlobal = jccoreapi.ModeGlobal
	ModeDirect = jccoreapi.ModeDirect

	DelayMethodAuto    = jccoreapi.DelayMethodAuto
	DelayMethodConnect = jccoreapi.DelayMethodConnect
	DelayMethodTCP     = jccoreapi.DelayMethodTCP
	DelayMethodICMP    = jccoreapi.DelayMethodICMP
)

// 结构与接口。
type (
	Node            = jccoreapi.Node
	CoreConfig      = jccoreapi.CoreConfig
	DelayResult     = jccoreapi.DelayResult
	TrafficSnapshot = jccoreapi.TrafficSnapshot
	Connection      = jccoreapi.Connection
	LogEvent        = jccoreapi.LogEvent
	Capabilities    = jccoreapi.Capabilities
	Core            = jccoreapi.Core
	CoreUpdater     = jccoreapi.CoreUpdater
)

// IsVlessReality 自研核准入判定（与 jc-core 侧同一份语义，见 DESIGN.md §6.2）。
func IsVlessReality(n Node) bool { return jccoreapi.IsVlessReality(n) }
