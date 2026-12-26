//go:build windows

package main

import _ "embed"

// 核心以 xz 压缩后内嵌（v2.3.7，替代 v2.3.5 的 gzip）：
// mihomo-windows-amd64.exe 67,503,104 字节 → xz -9 -e 17,456,376 字节
// （gzip -9 是 21,452,625 字节；zopfli 只比 gzip 多省 3,684 字节，
// 见 xzembed.go 的实测）。运行时流式 xz 解压写盘，边写边算哈希验真。
// 原始文件仍保留在仓里（core/win/mihomo-windows-amd64.exe），
// build.sh 每次构建前重算 .xz。
//
//go:embed core/win/mihomo-windows-amd64.exe.xz
var coreBinaryXz []byte

// coreDecompressedSize：解压后核心二进制字节数。xzembed_test.go 会核对。
const coreDecompressedSize = 67503104

const coreFileName = "mihomo.exe"
