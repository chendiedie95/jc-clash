package main

import _ "embed"

// 分流数据库精简版（v2.3.7，内置进 exe 开箱即用）：
//   geosite-jcgo-lite.dat 207,592 字节 → xz 约 50KB；
//   geoip-lite.metadb     409,779 字节 → xz 约 90KB。
//   合计 xz 约 141KB（gzip 合计 218,121 字节；完整版 gzip 合计
//   5,639,930 字节，下完整版时走原始文件，不走压缩）。
//   换精简版是为把 UPX 后的 exe 压到 25 MiB 以下（Cloudflare Pages
//   单文件上限）：压缩数据 UPX 基本压不动，完整版嵌进去 UPX 后仍有
//   29.8 MiB。精简版内容见 app/geodata/LITE.md：geosite 25 类
//   （官方 lite 24 类 + 补的 CATEGORY-ADS-ALL，广告拦截要用），
//   geoip 是官方 lite 版（CN 网段 + 少量服务网段，App 的规则只用
//   GEOIP,CN，够用）。完整版首次启动时后台下载（见 v237.go 的
//   geoFullDownloadOnStartup），下好自动换回去；内存只会更省，
//   不会回到 v2.3.4 的 147MB。
// 原始文件仍保留在仓里，build.sh 每次构建前重算 .xz。
//
//go:embed geodata/geosite-jcgo-lite.dat.xz
var geositeDataXz []byte

//go:embed geodata/geoip-lite.metadb.xz
var geoipDataXz []byte

// 解压后字节数（只验大小，不钉哈希；xzembed_test.go 会核对）。
const (
	geositeDecompressedSize = 207592
	geoipDecompressedSize   = 409779
)
