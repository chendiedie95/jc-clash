package com.jcclash

/**
 * JVM 单测：配置一键备份（.jcgo 文件）。
 * 覆盖：导出→恢复往返、订阅链接加密（文件里找不到明文账号密码）、
 * 密码不对恢复失败、文件被改过校验失败、版本号不对拒绝恢复。
 */
object BackupTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testRoundTrip()
        testWrongPassword()
        testTampered()
        testBadFormat()
        println("TOTAL PASSED: $passed")
    }

    private fun testRoundTrip() {
        val settings = mapOf("mode" to "rule", "theme_mode" to "dark", "fav_nodes" to "节点A,节点B")
        val subs = listOf(
            BackupFile.Sub(
                "云悠订阅",
                "https://user123:secret456@example.com/sub?token=abc"
            ),
            BackupFile.Sub("圣何塞订阅", "https://example.com/sub2")
        )
        val text = BackupFile.build(settings, subs, "备份密码123", 1780000000000L)
        check(!text.contains("secret456"), "备份：文件里没有明文密码")
        check(!text.contains("user123:secret456"), "备份：文件里没有明文账号密码")
        check(!text.contains("token=abc"), "备份：文件里没有明文 token")
        val parsed = BackupFile.parse(text, "备份密码123")
        check(parsed.settings == settings, "备份：设置恢复回来")
        check(parsed.subs.size == 2, "备份：两条订阅恢复回来")
        check(
            parsed.subs[0].url == "https://user123:secret456@example.com/sub?token=abc",
            "备份：订阅链接解密后与原来一致"
        )
        check(parsed.subs[1].name == "圣何塞订阅", "备份：订阅名恢复回来")
        // 加密每次盐不同：同一内容两次导出不一样，但都能恢复
        val text2 = BackupFile.build(settings, subs, "备份密码123", 1780000000000L)
        check(text != text2, "备份：每次导出密文不同（随机盐）")
        check(BackupFile.parse(text2, "备份密码123").subs[0].url == subs[0].url, "备份：第二次导出的也能恢复")
    }

    private fun testWrongPassword() {
        val text = BackupFile.build(
            mapOf("mode" to "rule"),
            listOf(BackupFile.Sub("订阅", "https://example.com/sub")),
            "正确密码",
            1780000000000L
        )
        var threw = false
        try {
            BackupFile.parse(text, "错误密码")
        } catch (e: Exception) {
            threw = true
        }
        check(threw, "备份：密码不对恢复失败")
    }

    private fun testTampered() {
        val text = BackupFile.build(
            mapOf("mode" to "rule"),
            listOf(BackupFile.Sub("订阅", "https://example.com/sub")),
            "密码",
            1780000000000L
        )
        // 改 data 里的一个字符（改设置值），校验和对不上
        val i = text.indexOf("\"mode\":\"rule\"")
        check(i >= 0, "备份：测试前置条件（找到设置值）")
        val tampered = text.substring(0, i + 8) + "x" + text.substring(i + 9)
        var threw = false
        try {
            BackupFile.parse(tampered, "密码")
        } catch (e: Exception) {
            threw = true
        }
        check(threw, "备份：文件被改过校验失败，不恢复")
    }

    private fun testBadFormat() {
        var threw = false
        try {
            BackupFile.parse("这不是备份文件", "密码")
        } catch (e: Exception) {
            threw = true
        }
        check(threw, "备份：不是备份文件拒绝恢复")
        val wrongVersion = BackupFile.build(mapOf(), listOf(), "密码", 1780000000000L)
            .replace("\"version\":1", "\"version\":99")
        var threw2 = false
        try {
            BackupFile.parse(wrongVersion, "密码")
        } catch (e: Exception) {
            threw2 = true
        }
        check(threw2, "备份：版本号不对拒绝恢复")
    }
}
