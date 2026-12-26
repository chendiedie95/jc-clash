package main

import (
	"bytes"
	"compress/gzip"
	"crypto/sha256"
	"encoding/hex"
	"io"
	"os"
	"path/filepath"
	"testing"

	"github.com/ulikunitz/xz"
)

// xzembed_test.go：内嵌 .xz 载荷的漂移检查。
// 核心/地理库一换版本，这里的大小与哈希常量必须同步改，否则测试失败。

func xzDecompressAll(t *testing.T, data []byte) []byte {
	t.Helper()
	zr, err := xz.NewReader(bytes.NewReader(data))
	if err != nil {
		t.Fatalf("xz 打开失败: %v", err)
	}
	b, err := io.ReadAll(io.LimitReader(zr, 200<<20))
	if err != nil {
		t.Fatalf("xz 解压失败: %v", err)
	}
	return b
}

func TestXzCoreDecompressesToExpectedSizeAndHash(t *testing.T) {
	b := xzDecompressAll(t, coreBinaryXz)
	if int64(len(b)) != coreDecompressedSize {
		t.Fatalf("核心解压后大小 %d，预期 %d（换核心版本要同步改常量）", len(b), coreDecompressedSize)
	}
	sum := sha256.Sum256(b)
	if got := hex.EncodeToString(sum[:]); got != coreExpectedSHA256() {
		t.Fatalf("核心解压后哈希对不上官方：得到 %s，预期 %s", got, coreExpectedSHA256())
	}
}

func TestXzGeodataDecompressesToExpectedSizes(t *testing.T) {
	if got := len(xzDecompressAll(t, geositeDataXz)); int64(got) != geositeDecompressedSize {
		t.Fatalf("geosite.dat 解压后大小 %d，预期 %d", got, geositeDecompressedSize)
	}
	if got := len(xzDecompressAll(t, geoipDataXz)); int64(got) != geoipDecompressedSize {
		t.Fatalf("geoip.metadb 解压后大小 %d，预期 %d", got, geoipDecompressedSize)
	}
}

func TestWriteXzToFileVerifiesSizeAndHash(t *testing.T) {
	dir := t.TempDir()
	target := filepath.Join(dir, "core")
	// 正常写：大小与哈希都对上。
	if err := writeXzToFile(coreBinaryXz, target, 0755, coreDecompressedSize, coreExpectedSHA256()); err != nil {
		t.Fatalf("正常写盘失败: %v", err)
	}
	if fi, err := os.Stat(target); err != nil || fi.Size() != coreDecompressedSize {
		t.Fatalf("写盘后大小不对: %v", err)
	}
	// 大小预期写错：拒绝且不留文件。
	bad := filepath.Join(dir, "bad-size")
	if err := writeXzToFile(coreBinaryXz, bad, 0755, coreDecompressedSize+1, ""); err == nil {
		t.Fatalf("大小不对时应拒绝")
	}
	if _, err := os.Stat(bad); !os.IsNotExist(err) {
		t.Fatalf("校验失败后不应留文件")
	}
	// 哈希写错：拒绝且不留文件。
	bad2 := filepath.Join(dir, "bad-hash")
	if err := writeXzToFile(coreBinaryXz, bad2, 0755, coreDecompressedSize, "0000000000000000000000000000000000000000000000000000000000000000"); err == nil {
		t.Fatalf("哈希不对时应拒绝")
	}
	if _, err := os.Stat(bad2); !os.IsNotExist(err) {
		t.Fatalf("哈希失败后不应留文件")
	}
	// 地理库只验大小。
	geo := filepath.Join(dir, "geosite.dat")
	if err := writeXzToFile(geositeDataXz, geo, 0644, geositeDecompressedSize, ""); err != nil {
		t.Fatalf("地理库写盘失败: %v", err)
	}
	// 损坏的 xz 数据：拒绝且不留文件。
	bad3 := filepath.Join(dir, "bad-xz")
	if err := writeXzToFile([]byte("not xz at all"), bad3, 0644, 1, ""); err == nil {
		t.Fatalf("损坏的 xz 数据应拒绝")
	}
	if _, err := os.Stat(bad3); !os.IsNotExist(err) {
		t.Fatalf("损坏数据不应留文件")
	}
}

// TestXzPayloadProtection：载荷保护——内嵌的必须是 xz 压缩的载荷，
// 不能是 gzip（或没压缩）。build.sh 一旦被人改回 gzip -9 重算 .gz、
// 或把 .xz 换成 .gz 嵌进来，这个测试直接失败；UPX 后的 exe 也会
// 跟着超 25 MiB（gzip 版核心比 xz 版大 5.8MB），构建末尾的体积
// 门也会拦住。两道防线，缺一不可。
func TestXzPayloadProtection(t *testing.T) {
	xzMagic := []byte{0xFD, '7', 'z', 'X', 'Z', 0x00}
	payloads := []struct {
		name string
		data []byte
	}{
		{"core", coreBinaryXz},
		{"geosite", geositeDataXz},
		{"geoip", geoipDataXz},
	}
	for _, p := range payloads {
		if len(p.data) < 6 || !bytes.Equal(p.data[:6], xzMagic) {
			t.Fatalf("%s 载荷不是 xz 格式（缺 xz 魔数 FD 37 7A 58 5A 00）", p.name)
		}
		// 解压后用 gzip -9（Go 标准库 BestCompression ≈ gzip -9）
		// 重压一遍：xz 必须明显更小，否则就是拿 gzip 冒充 xz。
		plain := xzDecompressAll(t, p.data)
		var gzBuf bytes.Buffer
		gw, err := gzip.NewWriterLevel(&gzBuf, gzip.BestCompression)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := gw.Write(plain); err != nil {
			t.Fatal(err)
		}
		if err := gw.Close(); err != nil {
			t.Fatal(err)
		}
		if len(p.data) >= gzBuf.Len() {
			t.Errorf("%s 载荷 %d 字节，不比 gzip -9 重压的 %d 字节小——疑似 gzip 冒充 xz（build.sh 必须用 xz -9 -e 压载荷）", p.name, len(p.data), gzBuf.Len())
		} else {
			t.Logf("%s 载荷 xz %d 字节 vs gzip -9 %d 字节，省 %d 字节", p.name, len(p.data), gzBuf.Len(), gzBuf.Len()-len(p.data))
		}
	}
	// 核心 .xz 体积上限：超了说明压法不对（gzip 版是 21,452,625 字节）
	if len(coreBinaryXz) > 17<<20 {
		t.Errorf("核心 .xz %d 字节，超过 17MB 上限（gzip 版 21,452,625；xz -9 -e 应为约 15.6MB）", len(coreBinaryXz))
	}
}
