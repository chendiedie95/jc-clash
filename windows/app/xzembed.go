package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"io"
	"os"
	"runtime"
	"strings"

	"github.com/ulikunitz/xz"
)

// xzembed.go：内嵌 .xz 载荷的解压写盘（v2.3.7，替代 v2.3.5 的 gzip）。
//
// 为什么是 xz 不是 gzip/zopfli（2026-12-22 沙箱实测）：
//   - mihomo-windows-amd64.exe 61,185,024 字节：gzip -9 → 21,452,625；
//     zopfli --i15（5 分 37 秒）→ 21,448,941，只省 3,684 字节；
//     xz -9 -e（50 秒）→ 15,633,368，省 5,819,257 字节。
//   - mihomo-linux 61,939,838 字节：gzip -9 → 22,598,222；
//     xz -9 -e → 15,856,560，省 6,741,662 字节。
//   - 地理库精简版：gzip 合计 218,121 字节 → xz 合计 140,864 字节。
//   - gzip -9 在这份二进制上已接近最优，zopfli 榨不出东西；xz 的
//     LZMA2 字典更大，才是真正省体积的路子。没有这个切换，UPX 后的
//     exe 是 26,325,504 字节，超 25 MiB 上限 111,104 字节，MITM 再
//     嵌进来还要再超约 0.8 MiB——怎么都压不下去。
//   - 解压用纯 Go 的 github.com/ulikunitz/xz（无 cgo，Windows/Linux
//     通用）；解压仍是流式、边读边写边算哈希，峰值内存只有 32KB 缓冲，
//     与 gzip 版同一路数。xz 解压 61MB 约 1 秒，只在启动解压核心时跑一次。
//   - 旧的 gzip 做法没有保留：载荷只认 .xz（见 xzembed_test.go 的
//     “载荷保护”测试：内嵌 .xz 必须带 xz 魔数、且比 gzip -9 重压的
//     结果小；谁用 gzip 重算了 .gz、或把 .xz 换回 .gz，测试直接失败）。
//   - v2.3.4 的“原样嵌 75MB 载荷”旧嵌法没有回来：还是压缩后内嵌，
//     只是压缩算法从 gzip 换成 xz；界面进程 RSS 不受影响。

// coreExpectedSHA256：按平台取解压后核心的官方哈希（core_checksums.go）。
func coreExpectedSHA256() string {
	if runtime.GOOS == "windows" {
		return coreSHA256Windows
	}
	return coreSHA256Linux
}

// writeXzToFile：把 xz 字节流解压写到 target（perm 权限），同时校验：
// 解压后大小必须等于 wantSize；wantSHA256 非空时还要哈希对上。
// 校验失败时删掉 target，不留半截文件。
func writeXzToFile(xzData []byte, target string, perm os.FileMode, wantSize int64, wantSHA256 string) error {
	zr, err := xz.NewReader(bytes.NewReader(xzData))
	if err != nil {
		return fmt.Errorf("解压数据损坏: %v", err)
	}
	f, err := os.OpenFile(target, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, perm)
	if err != nil {
		return err
	}
	h := sha256.New()
	w := io.MultiWriter(f, h)
	n, err := io.CopyBuffer(w, zr, make([]byte, 32*1024))
	_ = f.Close()
	if err != nil {
		_ = os.Remove(target)
		return fmt.Errorf("解压写盘失败: %v", err)
	}
	if n != wantSize {
		_ = os.Remove(target)
		return fmt.Errorf("解压后大小不对：得到 %d 字节，预期 %d 字节", n, wantSize)
	}
	if wantSHA256 != "" {
		if got := hex.EncodeToString(h.Sum(nil)); !strings.EqualFold(got, wantSHA256) {
			_ = os.Remove(target)
			return fmt.Errorf("解压后哈希对不上（文件可能被篡改）")
		}
	}
	return nil
}
