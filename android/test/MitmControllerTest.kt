package com.jcclash

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

/**
 * JVM 单测：MitM 控制器状态机与 CA 管理（v3.0）。
 * 不联网；局域网分享走 127.0.0.1 回环验证。
 * 用法：java -Djava.net.preferIPv4Stack=true -cp ... com.jcclash.MitmControllerTest
 */
object MitmControllerTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    private fun tmpDir(): File {
        val d = File("test/out/mitm-ctrl-" + System.nanoTime())
        d.mkdirs()
        return d
    }

    private val MODULE_TEXT = """#!name=ads-test
[MITM]
hostname = api.test, *.ads.test
[URL Rewrite]
^https?://api\.test/ads - reject-dict
"""

    @JvmStatic
    fun main(args: Array<String>) {
        testStateMachine()
        testCaFingerprint()
        testModulePersistence()
        testCaShare()
        println("MitmControllerTest: $passed passed")
    }

    private fun testStateMachine() {
        val dir = tmpDir()
        val c = MitmController(dir)
        check(c.state() == MitmController.State.NEEDS_CA, "没 CA 时状态 NEEDS_CA")
        val errNoCa = c.enable()
        check(errNoCa != null && errNoCa.contains("CA"), "没 CA 开不了：$errNoCa")
        check(c.generateCa() == null, "生成 CA 成功")
        check(c.caExists(), "CA 文件在磁盘上")
        check(c.state() == MitmController.State.NEEDS_INSTALL, "有 CA 没确认安装时 NEEDS_INSTALL")
        val errNoInstall = c.enable()
        check(errNoInstall != null && errNoInstall.contains("安装"), "没确认安装开不了：$errNoInstall")
        c.confirmInstalled()
        check(c.enable() == null, "CA + 确认安装后能开")
        check(c.state() == MitmController.State.RUNNING, "开了就是 RUNNING")
        check(c.isRunning(), "代理在监听")
        c.disable()
        check(!c.isRunning(), "关了代理就停")
        check(c.state() == MitmController.State.OFF, "关了回到 OFF")
        c.deleteCa()
        check(!c.caExists(), "删 CA 后文件没了")
        check(c.state() == MitmController.State.NEEDS_CA, "删 CA 后回到 NEEDS_CA")
    }

    private fun testCaFingerprint() {
        val dir = tmpDir()
        val c = MitmController(dir)
        check(c.caFingerprint().isEmpty(), "没 CA 时指纹为空")
        c.generateCa()
        val fp = c.caFingerprint()
        // SHA-256：64 位十六进制 + 31 个冒号 = 95 字符。
        check(fp.length == 95 && fp.matches(Regex("([0-9A-F]{2}:){31}[0-9A-F]{2}")), "指纹格式正确：$fp")
        // 证书能被标准 CertificateFactory 解析。
        val certBytes = File(dir, MitmController.CA_CERT_NAME).readBytes()
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(certBytes.inputStream()) as java.security.cert.X509Certificate
        check(cert.subjectX500Principal.name.contains("JCGo MITM CA"), "CA 主体是 JCGo MITM CA")
    }

    private fun testModulePersistence() {
        val dir = tmpDir()
        val c1 = MitmController(dir)
        val mod = c1.addModule("ads-test", MODULE_TEXT)
        check(mod.errors.isEmpty(), "模块解析无错")
        check(c1.mitmHostnames().contains("api.test"), "模块域名进 MITM 表")
        check(c1.saveModules() == null, "保存模块成功")
        // 新实例读盘恢复。
        val c2 = MitmController(dir)
        check(c2.loadModules() == null, "读盘模块成功")
        check(c2.mitmHostnames().contains("api.test"), "重启后模块还在")
        check(c2.mitmManager().get("ads-test") != null, "重启后能按名取到模块")
        c2.removeModule("ads-test")
        val c3 = MitmController(dir)
        c3.loadModules()
        check(c3.mitmManager().get("ads-test") == null, "删了模块就没了")
    }

    private fun testCaShare() {
        val dir = tmpDir()
        val c = MitmController(dir)
        check(c.startShare() == "还没生成 CA：请先生成 CA", "没 CA 开不了分享")
        c.generateCa()
        val lanIp = c.lanIpv4()
        if (lanIp.isEmpty()) {
            check(c.startShare() == "拿不到局域网 IP：请先连 Wi-Fi", "没局域网 IP 时如实报错")
            println("SKIP: 没有局域网 IP，跳过分享下载断言")
            return
        }
        check(c.caShareUrl() == "http://$lanIp:${MitmProxyServer.CA_SHARE_PORT}/${MitmController.CA_CERT_NAME}", "分享 URL 格式对")
        check(c.startShare() == null, "分享能启动")
        try {
            // 回环下载证书：与磁盘文件一致。
            val url = java.net.URL("http://127.0.0.1:${MitmProxyServer.CA_SHARE_PORT}/${MitmController.CA_CERT_NAME}")
            val conn = url.openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            check(conn.responseCode == 200, "证书能下载（200）")
            val downloaded = conn.inputStream.readBytes()
            val onDisk = File(dir, MitmController.CA_CERT_NAME).readBytes()
            check(downloaded.contentEquals(onDisk), "下载的证书与磁盘一致")
            // 私钥绝不能被下载。
            val keyUrl = java.net.URL("http://127.0.0.1:${MitmProxyServer.CA_SHARE_PORT}/${MitmController.CA_KEY_NAME}")
            val keyConn = keyUrl.openConnection() as java.net.HttpURLConnection
            keyConn.connectTimeout = 5000
            keyConn.readTimeout = 5000
            check(keyConn.responseCode == 404, "私钥路径 404（绝不暴露）")
        } finally {
            c.stopShare()
        }
        check(!c.isSharing(), "停分享后不再 serve")
    }

    /** 测试用的信任测试 CA 的 SSLSocketFactory（只供 MitmProxyTest 用）。 */
    fun trustFactoryFor(ca: MitmCa.CaBundle): SSLSocketFactory {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType())
        ks.load(null, null)
        ks.setCertificateEntry("ca", ca.cert)
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(ks)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, tmf.trustManagers, SecureRandom())
        return ctx.socketFactory
    }

    /** 测试用的服务端 SSLContext（叶子证书由测试 CA 签发）。 */
    fun serverContextFor(ca: MitmCa.CaBundle, host: String): SSLContext {
        val ks = MitmCa.issue(ca, host)
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        try {
            kmf.init(ks, null)
        } catch (_: Exception) {
            kmf.init(ks, CharArray(0))
        }
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(kmf.keyManagers, null, SecureRandom())
        return ctx
    }
}
