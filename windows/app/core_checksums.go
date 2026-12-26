package main

// mihomo 核心二进制的官方 SHA256（v1.19.36，默认 amd64 构建）。
//
// 来源：MetaCubeX/mihomo 官方 GitHub release（v1.19.36，2026-12-24 发布）。
// 注意：该 release 没有公布 checksums.txt，所以这里的哈希是直接从官方 release
// 下载原包、解压后算出来的：
//   - mihomo-linux-amd64-v1.19.36.gz（25,122,169 字节）→ 解出 mihomo
//   - mihomo-windows-amd64-v1.19.36.zip（24,829,029 字节）→ 解出 mihomo-windows-amd64.exe
//
// 核对方法：任何人都可以从上面两个官方地址重新下载、解压、算 SHA256 对照。
// 内嵌进程序的两个核心文件与官方原包逐字节一致（2026-12-26 核对过）。
const (
	coreSHA256Linux   = "63e07c9ba9de49c6f5433bfeb4690a4b79e7542f1c8f50f14d708b3399fbeff9"
	coreSHA256Windows = "f57bb7a7989c0a47aa48d397d0a7bd389e04780a1d2021afb34ad84da851d9aa"
)
