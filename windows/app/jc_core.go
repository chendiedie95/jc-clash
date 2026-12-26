// jc_core.go：自研核的 Windows 同进程适配器（2b 第 4 步）。
//
// api.JcCore 本身已实现 coreapi.Core（DESIGN.md §5.2 的独立引擎形态：
// SOCKS5 入口 + VLESS+Reality 出站 + 流量累计）；本文件只做一层薄包装，
// 给 App 侧一个统一的构造入口（NewJcCore）与 SocksAddr 透传。
// 组合适配器（mihomo 前端 + jc-core 出站，DESIGN.md §5.2）是第 5 步的
// 工作，不在这里接线：本文件不碰 powerOn/powerOff，不改默认核心选择。
package main

import (
	jcapi "github.com/chendiedie95/jc-core/api"

	"miniclash/coreapi"
)

// JcCore 自研核的同进程实现：内嵌 api.JcCore，直接满足 coreapi.Core。
type JcCore struct {
	*jcapi.JcCore
}

// NewJcCore 新建一个自研核实例（默认 AAD/Key 组合与上行填充，
// 即 api.New 的零值：AADZeroed + KeyPlain，上行全程填充）。
func NewJcCore() *JcCore {
	return &JcCore{JcCore: jcapi.New(0, 0)}
}

// SocksAddr SOCKS5 入口地址（例如 "127.0.0.1:12345"）；未启动返回 ""。
// 供第 5 步生成 mihomo 配置里的 socks5 条目用（DESIGN.md §5.4）。
func (j *JcCore) SocksAddr() string {
	return j.JcCore.SocksAddr()
}

var _ coreapi.Core = (*JcCore)(nil)
