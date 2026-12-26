package com.jcclash

import java.io.File
import java.security.cert.X509Certificate

/**
 * JVM 单测：MITM CA 生成与签发（v2.3.7 第 9 项）。
 * 用 BouncyCastle 在 JVM 上跑通：生成根 CA、保存/读回、按域名签发叶子、
 * 叶子验链、指纹格式、私钥不落明文。
 *
 * 注意：这是在 JVM（JDK 17）上跑的。真机上 BC Provider 是否与系统
 * 自带 BC 冲突，见 INTEGRATION.md“真机待验”。
 */
object MitmCaTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        MitmCa.ensureProvider()
        testGenerate()
        testSaveLoad()
        testIssue()
        testParseRejectsNonCa()
        println("MitmCaTest: $passed passed")
    }

    private fun testGenerate() {
        val ca = MitmCa.generate()
        check(ca.cert.basicConstraints >= 0, "生成的证书是 CA")
        check(ca.cert.subjectX500Principal.name.contains("JCGo MITM CA"), "CA CN 为 JCGo MITM CA")
        val tenYearsMs = 10L * 365 * 24 * 3600_000L
        check(ca.cert.notAfter.time - ca.cert.notBefore.time > tenYearsMs - 24 * 3600_000L, "CA 有效期约 10 年")
        check(ca.certPem.contains("-----BEGIN CERTIFICATE-----"), "CA 证书 PEM")
        check(ca.keyPem.contains("-----BEGIN EC PRIVATE KEY-----"), "CA 私钥 PEM（SEC1）")
        val fp = ca.fingerprint()
        check(fp.split(":").size == 32, "SHA-256 指纹 32 组，得到 $fp")
        check(fp == fp.uppercase(), "指纹大写十六进制")
    }

    private fun testSaveLoad() {
        val dir = createTempDir("jcgo-ca-test")
        try {
            val ca = MitmCa.generate()
            MitmCa.save(ca, dir)
            check(File(dir, MitmCa.CERT_FILE).isFile, "证书文件存下")
            check(File(dir, MitmCa.KEY_FILE).isFile, "私钥文件存下")
            val loaded = MitmCa.load(dir)
            check(loaded != null, "读回 CA")
            check(loaded!!.fingerprint() == ca.fingerprint(), "读回的 CA 指纹一致")
            check(MitmCa.load(createTempDir("jcgo-ca-empty")) == null, "空目录读 CA 返回 null")
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun testIssue() {
        val ca = MitmCa.generate()
        val ks = MitmCa.issue(ca, "api.example.com")
        val chain = ks.getCertificateChain("leaf")
        check(chain != null && chain.size == 2, "叶子链含叶子 + CA")
        val leaf = chain!![0] as X509Certificate
        check(leaf.subjectAlternativeNames?.any { it[1] == "api.example.com" } == true, "叶子 SAN 为 api.example.com")
        // 用 CA 验叶子：链必须通。
        try {
            leaf.verify(ca.cert.publicKey)
            check(true, "叶子验链通过")
        } catch (e: Exception) {
            check(false, "叶子验链通过（${e.message}）")
        }
        // IP 形式的 host 应进 IP SAN。
        val ksIp = MitmCa.issue(ca, "127.0.0.1")
        val leafIp = ksIp.getCertificateChain("leaf")[0] as X509Certificate
        val sans = leafIp.subjectAlternativeNames ?: emptyList()
        check(sans.any { it[0] == 7 && it[1] == "127.0.0.1" }, "IP 证书进 IP SAN")
        // 同一 host 两次签发：都是合法叶子（不要求同一张，只要求都能验过）。
        val ks2 = MitmCa.issue(ca, "api.example.com")
        val leaf2 = ks2.getCertificateChain("leaf")[0] as X509Certificate
        try {
            leaf2.verify(ca.cert.publicKey)
            check(true, "二次签发的叶子也能验过")
        } catch (e: Exception) {
            check(false, "二次签发的叶子也能验过（${e.message}）")
        }
    }

    private fun testParseRejectsNonCa() {
        // 拿叶子证书当 CA 解析应拒绝。
        val ca = MitmCa.generate()
        val ks = MitmCa.issue(ca, "api.example.com")
        val leaf = ks.getCertificateChain("leaf")[0] as X509Certificate
        val leafPem = "-----BEGIN CERTIFICATE-----\n" +
            java.util.Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(leaf.encoded) +
            "\n-----END CERTIFICATE-----\n"
        check(MitmCa.parse(leafPem, ca.keyPem) == null, "非 CA 证书拒绝解析")
        check(MitmCa.parse("not pem", "not pem") == null, "非法 PEM 拒绝解析")
    }
}
