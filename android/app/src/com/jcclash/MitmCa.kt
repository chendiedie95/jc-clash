package com.jcclash

import java.io.File
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Date
import javax.security.auth.x500.X500Principal
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

/**
 * MITM 自签 CA（安卓侧，v2.3.7 第 9 项）。
 *
 * 用 BouncyCastle（libs/bcprov-jdk18on-1.78.1.jar）生成：
 * 根 CA（ECDSA P-384，10 年，CN=JCGo MITM CA）+ 按域名签发的叶子证书
 * （ECDSA P-256，1 年，SAN）。
 *
 * 注意：
 * - 生成与保存都在本机；私钥文件只存应用私有目录，不进备份、不上传；
 * - CA 只在用户明确安装并信任后才生效（集成层负责在系统里装 CA，
 *   并把指纹展示给用户核对）；缺 CA 时 MITM 绝不启动；
 * - BouncyCastle 在真机上的 Provider 冲突风险见 INTEGRATION.md
 *   “真机待验”：Android 系统自带一个精简版 BC，直接用
 *   org.bouncycastle.* 类名可能与系统类冲突；集成时需在真机上验证，
 *   冲突则改走 SpongyCastle（改包名）或把 CA 生成放到首次启动的
 *   校验流程里。
 */
object MitmCa {
    const val CA_COMMON_NAME = "JCGo MITM CA"
    const val CERT_FILE = "ca-cert.pem"
    const val KEY_FILE = "ca-key.pem"

    data class CaBundle(
        val cert: X509Certificate,
        val privateKey: PrivateKey,
        val certPem: String,
        val keyPem: String
    ) {
        /** SHA-256 指纹（冒号分隔大写十六进制），供界面展示给用户核对。 */
        fun fingerprint(): String {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            val sum = md.digest(cert.encoded)
            return sum.joinToString(":") { "%02X".format(it) }
        }
    }

    /** 生成一个新的根 CA（ECDSA P-384，有效期 10 年）。 */
    fun generate(): CaBundle {
        val kpg = KeyPairGenerator.getInstance("EC", "BC")
        kpg.initialize(384, SecureRandom())
        val kp = kpg.generateKeyPair()
        val now = Date()
        val notBefore = Date(now.time - 3600_000L)
        val notAfter = Date(now.time + 10L * 365 * 24 * 3600_000L)
        val serial = BigInteger(128, SecureRandom())
        val issuer = X500Name("CN=$CA_COMMON_NAME,O=JCGo")
        val builder = JcaX509v3CertificateBuilder(
            issuer, serial, notBefore, notAfter, issuer, kp.public
        )
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(true))
        builder.addExtension(
            Extension.keyUsage, true,
            KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign)
        )
        val signer = JcaContentSignerBuilder("SHA384withECDSA").setProvider("BC").build(kp.private)
        val holder = builder.build(signer)
        val cert = JcaX509CertificateConverter().setProvider("BC").getCertificate(holder)
        return CaBundle(cert, kp.private, toPem(cert), toPem(kp.private))
    }

    /** 为 host 签发一张叶子证书（ECDSA P-256，1 年，SAN）。host 可以是域名或 IP。 */
    fun issue(ca: CaBundle, host: String): KeyStore {
        val kpg = KeyPairGenerator.getInstance("EC", "BC")
        kpg.initialize(256, SecureRandom())
        val leaf = kpg.generateKeyPair()
        val now = Date()
        val notBefore = Date(now.time - 3600_000L)
        val notAfter = Date(now.time + 365L * 24 * 3600_000L)
        val serial = BigInteger(128, SecureRandom())
        // 签发者必须与 CA 证书的 subject 逐字节一致，否则链验不过：
        // 直接从 CA 证书里取 holder.subject，不要用字符串重拼。
        val issuer = org.bouncycastle.cert.jcajce.JcaX509CertificateHolder(ca.cert).subject
        val subject = X500Name("CN=$host")
        val builder = JcaX509v3CertificateBuilder(
            issuer, serial, notBefore, notAfter, subject, leaf.public
        )
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(false))
        builder.addExtension(
            Extension.keyUsage, true,
            KeyUsage(KeyUsage.digitalSignature or KeyUsage.keyEncipherment)
        )
        builder.addExtension(
            Extension.extendedKeyUsage, false,
            org.bouncycastle.asn1.x509.ExtendedKeyUsage(
                org.bouncycastle.asn1.x509.KeyPurposeId.id_kp_serverAuth
            )
        )
        val san = if (isIp(host)) {
            GeneralNames(GeneralName(GeneralName.iPAddress, host))
        } else {
            GeneralNames(GeneralName(GeneralName.dNSName, host))
        }
        builder.addExtension(Extension.subjectAlternativeName, false, san)
        val signer = JcaContentSignerBuilder("SHA384withECDSA").setProvider("BC").build(ca.privateKey)
        val holder = builder.build(signer)
        val leafCert = JcaX509CertificateConverter().setProvider("BC").getCertificate(holder)
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, null)
        ks.setKeyEntry("leaf", leaf.private, null, arrayOf(leafCert, ca.cert))
        return ks
    }

    /** 保存 CA（证书 + 私钥 PEM）到 dir。私钥只放应用私有目录。 */
    fun save(ca: CaBundle, dir: File) {
        dir.mkdirs()
        File(dir, CERT_FILE).writeText(ca.certPem, Charsets.UTF_8)
        File(dir, KEY_FILE).writeText(ca.keyPem, Charsets.UTF_8)
    }

    /** 从 dir 读回之前存的 CA。 */
    fun load(dir: File): CaBundle? {
        val certFile = File(dir, CERT_FILE)
        val keyFile = File(dir, KEY_FILE)
        if (!certFile.isFile || !keyFile.isFile) return null
        val certPem = certFile.readText(Charsets.UTF_8)
        val keyPem = keyFile.readText(Charsets.UTF_8)
        return parse(certPem, keyPem)
    }

    /** 从 PEM 解析 CA。私钥支持 SEC1（EC PRIVATE KEY，与 Go 版同格式）
     * 与 PKCS8（PRIVATE KEY）两种。 */
    fun parse(certPem: String, keyPem: String): CaBundle? {
        return try {
            val cf = CertificateFactory.getInstance("X.509")
            val cert = cf.generateCertificate(certPem.byteInputStream()) as X509Certificate
            if (cert.basicConstraints < 0) return null // 不是 CA 证书
            val parser = org.bouncycastle.openssl.PEMParser(java.io.StringReader(keyPem))
            val obj = parser.readObject() ?: return null
            parser.close()
            val converter = org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter().setProvider("BC")
            val priv: PrivateKey = when (obj) {
                is org.bouncycastle.asn1.pkcs.PrivateKeyInfo -> converter.getPrivateKey(obj)
                is org.bouncycastle.asn1.sec.ECPrivateKey -> {
                    // SEC1 → 先包成 PrivateKeyInfo 再转 JCA 私钥。
                    val algId = org.bouncycastle.asn1.x509.AlgorithmIdentifier(
                        org.bouncycastle.asn1.x9.X9ObjectIdentifiers.id_ecPublicKey,
                        obj.parameters
                    )
                    val info = org.bouncycastle.asn1.pkcs.PrivateKeyInfo(algId, obj)
                    converter.getPrivateKey(info)
                }
                is org.bouncycastle.openssl.PEMKeyPair -> converter.getKeyPair(obj).private
                else -> return null
            }
            CaBundle(cert, priv, certPem, keyPem)
        } catch (_: Exception) {
            null
        }
    }

    private fun toPem(cert: X509Certificate): String {
        val b64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(cert.encoded)
        return "-----BEGIN CERTIFICATE-----\n$b64\n-----END CERTIFICATE-----\n"
    }

    private fun toPem(key: PrivateKey): String {
        // EC 私钥按 SEC1 格式存（与 Go 版的 EC PRIVATE KEY 一致）。
        val b64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(sec1Encode(key))
        return "-----BEGIN EC PRIVATE KEY-----\n$b64\n-----END EC PRIVATE KEY-----\n"
    }

    /**
     * 把 JCA 的 EC 私钥（PKCS8）转成 SEC1 DER（EC PRIVATE KEY），
     * 与 Go 版的存储格式一致，方便两端互读。
     */
    private fun sec1Encode(key: PrivateKey): ByteArray {
        val privInfo = org.bouncycastle.asn1.pkcs.PrivateKeyInfo.getInstance(key.encoded)
        // PrivateKeyInfo.privateKey 是 OCTET STRING，里面包着 SEC1 结构。
        val octets = org.bouncycastle.asn1.ASN1OctetString.getInstance(privInfo.privateKey).octets
        val ecPriv = org.bouncycastle.asn1.sec.ECPrivateKey.getInstance(octets)
        return ecPriv.encoded
    }

    private fun isIp(host: String): Boolean {
        if (host.contains(":")) return true // IPv6
        val parts = host.split(".")
        return parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
    }

    /** 注册 BouncyCastle Provider（进程启动时调一次即可）。 */
    fun ensureProvider() {
        if (java.security.Security.getProvider("BC") == null) {
            java.security.Security.addProvider(
                org.bouncycastle.jce.provider.BouncyCastleProvider()
            )
        }
    }
}
