package mitm

import (
	"crypto/x509"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestGenerateCA(t *testing.T) {
	ca, err := GenerateCA()
	if err != nil {
		t.Fatalf("生成 CA 失败：%v", err)
	}
	if !ca.Cert.IsCA {
		t.Fatal("生成的证书应是 CA")
	}
	if ca.Cert.Subject.CommonName != "JCGo MITM CA" {
		t.Fatalf("CA CN 应为 JCGo MITM CA，得到 %q", ca.Cert.Subject.CommonName)
	}
	if time.Until(ca.Cert.NotAfter) < 9*365*24*time.Hour {
		t.Fatal("CA 有效期应约 10 年")
	}
	if len(ca.CertPEM) == 0 || len(ca.KeyPEM) == 0 {
		t.Fatal("CA 的 PEM 不应为空")
	}
	fp := ca.Fingerprint()
	parts := strings.Split(fp, ":")
	if len(parts) != 32 {
		t.Fatalf("SHA-256 指纹应为 32 组十六进制，得到 %q", fp)
	}
}

func TestCASaveLoad(t *testing.T) {
	dir := t.TempDir()
	ca, err := GenerateCA()
	if err != nil {
		t.Fatalf("生成 CA 失败：%v", err)
	}
	if err := ca.Save(dir); err != nil {
		t.Fatalf("保存 CA 失败：%v", err)
	}
	// 私钥文件应为 0600。
	fi, err := os.Stat(filepath.Join(dir, "ca-key.pem"))
	if err != nil {
		t.Fatalf("私钥文件不存在：%v", err)
	}
	if fi.Mode().Perm() != 0o600 {
		t.Fatalf("私钥文件权限应为 0600，得到 %o", fi.Mode().Perm())
	}
	loaded, err := LoadCA(dir)
	if err != nil {
		t.Fatalf("读回 CA 失败：%v", err)
	}
	if loaded.Fingerprint() != ca.Fingerprint() {
		t.Fatal("读回的 CA 指纹与生成的不一致")
	}
	if _, err := LoadCA(t.TempDir()); err == nil {
		t.Fatal("空目录读 CA 应报错")
	}
}

func TestIssueCert(t *testing.T) {
	ca, err := GenerateCA()
	if err != nil {
		t.Fatalf("生成 CA 失败：%v", err)
	}
	cert, err := ca.Issue("api.example.com")
	if err != nil {
		t.Fatalf("签发叶子证书失败：%v", err)
	}
	if len(cert.Certificate) == 0 {
		t.Fatal("叶子证书为空")
	}
	leaf, err := x509.ParseCertificate(cert.Certificate[0])
	if err != nil {
		t.Fatalf("解析叶子证书失败：%v", err)
	}
	if len(leaf.DNSNames) != 1 || leaf.DNSNames[0] != "api.example.com" {
		t.Fatalf("叶子证书 SAN 应为 api.example.com，得到 %v", leaf.DNSNames)
	}
	// 用 CA 验叶子证书：链必须通。
	pool := x509.NewCertPool()
	pool.AddCert(ca.Cert)
	if _, err := leaf.Verify(x509.VerifyOptions{Roots: pool, DNSName: "api.example.com", CurrentTime: time.Now()}); err != nil {
		t.Fatalf("叶子证书验链失败：%v", err)
	}
	// IP 形式的 host 应进 IP SAN。
	ipCert, err := ca.Issue("127.0.0.1")
	if err != nil {
		t.Fatalf("签发 IP 证书失败：%v", err)
	}
	ipLeaf, _ := x509.ParseCertificate(ipCert.Certificate[0])
	if len(ipLeaf.IPAddresses) != 1 || ipLeaf.IPAddresses[0].String() != "127.0.0.1" {
		t.Fatalf("IP 证书应进 IP SAN，得到 %v", ipLeaf.IPAddresses)
	}
	// 同一 host 两次签发应复用缓存（同一张证书）。
	cert2, err := ca.Issue("api.example.com")
	if err != nil {
		t.Fatalf("二次签发失败：%v", err)
	}
	if string(cert.Certificate[0]) != string(cert2.Certificate[0]) {
		t.Fatal("同一 host 二次签发应复用缓存的证书")
	}
	// 非 CA 证书拒绝解析。
	badCert := &CA{}
	_ = badCert
	if _, err := ParseCA([]byte("not pem"), []byte("not pem")); err == nil {
		t.Fatal("非法 PEM 应解析失败")
	}
}
