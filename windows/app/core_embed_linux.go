//go:build linux

package main

import _ "embed"

// 核心以 xz 压缩后内嵌（v2.3.7，替代 v2.3.5 的 gzip）：
// mihomo-linux 68,096,126 字节 → xz -9 -e 17,661,440 字节
// （gzip -9 是 22,598,222 字节，见 xzembed.go 的实测）。
// 运行时流式 xz 解压写盘，边写边算哈希验真。
// 原始文件仍保留在仓里（core/mihomo-linux），build.sh 每次构建前重算 .xz。
//
//go:embed core/mihomo-linux.xz
var coreBinaryXz []byte

// coreDecompressedSize：解压后核心二进制字节数（core_checksums.go 的哈希
// 对应这个大小）。xzembed_test.go 会核对，漂移就失败。
const coreDecompressedSize = 68096126

const coreFileName = "mihomo"
