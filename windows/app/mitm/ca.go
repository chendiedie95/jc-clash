package mitm

import (
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"errors"
	"fmt"
	"math/big"
	"net"
	"os"
	"path/filepath"
	"sync"
	"time"
)

// CA 是 JCGo 的 MITM 自签根证书。
//
// 生成与保存都在本机；私钥文件 0600 权限。CA 只在用户明确安装并信任
// 后才生效——proxy.go 的 Start 会检查 CAInstalled，缺 CA 时拒绝启动，
// 绝不静默拦截。
type CA struct {
	Cert    *x509.Certificate
	Key     crypto.Signer
	CertPEM []byte
	KeyPEM  []byte

	mu    sync.Mutex
	cache map[string]tls.Certificate
}

// GenerateCA 生成一个新的根 CA（ECDSA P-384，有效期 10 年）。
// CommonName 固定为 JCGo MITM CA，便于用户在系统证书列表里认出来。
func GenerateCA() (*CA, error) {
	key, err := ecdsa.GenerateKey(elliptic.P384(), rand.Reader)
	if err != nil {
		return nil, fmt.Errorf("生成 CA 密钥失败：%w", err)
	}
	serial, err := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 128))
	if err != nil {
		return nil, fmt.Errorf("生成 CA 序列号失败：%w", err)
	}
	now := time.Now()
	tmpl := &x509.Certificate{
		SerialNumber: serial,
		Subject: pkix.Name{
			CommonName:   "JCGo MITM CA",
			Organization: []string{"JCGo"},
		},
		NotBefore:             now.Add(-time.Hour),
		NotAfter:              now.Add(10 * 365 * 24 * time.Hour),
		KeyUsage:              x509.KeyUsageCertSign | x509.KeyUsageCRLSign,
		BasicConstraintsValid: true,
		IsCA:                  true,
		MaxPathLenZero:        true,
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		return nil, fmt.Errorf("签发 CA 证书失败：%w", err)
	}
	cert, err := x509.ParseCertificate(der)
	if err != nil {
		return nil, fmt.Errorf("解析 CA 证书失败：%w", err)
	}
	keyDer, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		return nil, fmt.Errorf("编码 CA 私钥失败：%w", err)
	}
	ca := &CA{
		Cert:    cert,
		Key:     key,
		CertPEM: pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}),
		KeyPEM:  pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDer}),
		cache:   map[string]tls.Certificate{},
	}
	return ca, nil
}

// Save 把 CA 证书与私钥存到 dir（ca-cert.pem / ca-key.pem，私钥 0600）。
func (ca *CA) Save(dir string) error {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return fmt.Errorf("建 CA 目录失败：%w", err)
	}
	if err := os.WriteFile(filepath.Join(dir, "ca-cert.pem"), ca.CertPEM, 0o644); err != nil {
		return fmt.Errorf("写 CA 证书失败：%w", err)
	}
	if err := os.WriteFile(filepath.Join(dir, "ca-key.pem"), ca.KeyPEM, 0o600); err != nil {
		return fmt.Errorf("写 CA 私钥失败：%w", err)
	}
	return nil
}

// LoadCA 从 dir 读回之前存的 CA。
func LoadCA(dir string) (*CA, error) {
	certPEM, err := os.ReadFile(filepath.Join(dir, "ca-cert.pem"))
	if err != nil {
		return nil, fmt.Errorf("读 CA 证书失败：%w", err)
	}
	keyPEM, err := os.ReadFile(filepath.Join(dir, "ca-key.pem"))
	if err != nil {
		return nil, fmt.Errorf("读 CA 私钥失败：%w", err)
	}
	return ParseCA(certPEM, keyPEM)
}

// ParseCA 从 PEM 解析 CA。
func ParseCA(certPEM, keyPEM []byte) (*CA, error) {
	cb, _ := pem.Decode(certPEM)
	if cb == nil {
		return nil, errors.New("CA 证书 PEM 解码失败")
	}
	cert, err := x509.ParseCertificate(cb.Bytes)
	if err != nil {
		return nil, fmt.Errorf("CA 证书解析失败：%w", err)
	}
	if !cert.IsCA {
		return nil, errors.New("该证书不是 CA 证书")
	}
	kb, _ := pem.Decode(keyPEM)
	if kb == nil {
		return nil, errors.New("CA 私钥 PEM 解码失败")
	}
	key, err := x509.ParseECPrivateKey(kb.Bytes)
	if err != nil {
		return nil, fmt.Errorf("CA 私钥解析失败：%w", err)
	}
	return &CA{Cert: cert, Key: key, CertPEM: certPEM, KeyPEM: keyPEM, cache: map[string]tls.Certificate{}}, nil
}

// Fingerprint 返回 CA 证书的 SHA-256 指纹（冒号分隔大写十六进制），
// 供界面展示给用户核对（安装 CA 时认准指纹，防被掉包）。
func (ca *CA) Fingerprint() string {
	return Fingerprint(ca.Cert)
}

// Fingerprint 算一本证书的 SHA-256 指纹。
func Fingerprint(cert *x509.Certificate) string {
	sum := sha256.Sum256(cert.Raw)
	parts := make([]string, len(sum))
	for i, b := range sum {
		parts[i] = fmt.Sprintf("%02X", b)
	}
	out := ""
	for i, p := range parts {
		if i > 0 {
			out += ":"
		}
		out += p
	}
	return out
}

// Issue 为 host 签发一张叶子证书（ECDSA P-256，有效期 1 年，带 SAN）。
// 同一 host 的证书会缓存复用。host 可以是域名或 IP。
func (ca *CA) Issue(host string) (tls.Certificate, error) {
	ca.mu.Lock()
	defer ca.mu.Unlock()
	if c, ok := ca.cache[host]; ok {
		return c, nil
	}
	leafKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return tls.Certificate{}, fmt.Errorf("生成叶子密钥失败：%w", err)
	}
	serial, err := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 128))
	if err != nil {
		return tls.Certificate{}, fmt.Errorf("生成叶子序列号失败：%w", err)
	}
	now := time.Now()
	tmpl := &x509.Certificate{
		SerialNumber: serial,
		Subject:      pkix.Name{CommonName: host},
		NotBefore:    now.Add(-time.Hour),
		NotAfter:     now.Add(365 * 24 * time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature | x509.KeyUsageKeyEncipherment,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	if ip := net.ParseIP(host); ip != nil {
		tmpl.IPAddresses = []net.IP{ip}
	} else {
		tmpl.DNSNames = []string{host}
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, ca.Cert, &leafKey.PublicKey, ca.Key)
	if err != nil {
		return tls.Certificate{}, fmt.Errorf("签发 %s 的证书失败：%w", host, err)
	}
	leafDER, err := x509.MarshalECPrivateKey(leafKey)
	if err != nil {
		return tls.Certificate{}, fmt.Errorf("编码叶子私钥失败：%w", err)
	}
	cert, err := tls.X509KeyPair(
		pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}),
		pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: leafDER}),
	)
	if err != nil {
		return tls.Certificate{}, fmt.Errorf("组装 %s 的证书失败：%w", host, err)
	}
	ca.cache[host] = cert
	return cert, nil
}
