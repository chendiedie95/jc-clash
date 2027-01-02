package com.jcclash

/**
 * JVM 单测：v2.8.0 轻量配置管道。
 * 覆盖：步骤校验、规则前后插（顺序与开关）、raw-yaml 合并
 * （rules 追加、映射一层合并、受保护顶层键不动）、整份 YAML
 * 应用（全局先、单订阅后）、JSON 往返。
 */
object ConfigPipelineTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testValidate()
        testRuleSteps()
        testMergeRawYaml()
        testApplyToYaml()
        testApplyForCurrentSub()
        testJson()
        println("TOTAL PASSED: $passed")
    }

    private fun testValidate() {
        check(
            ConfigPipeline.validateStep(null) != null,
            "校验：空步骤不通过"
        )
        check(
            ConfigPipeline.validateStep(
                ConfigPipeline.Step("js", "x", true, "global")
            ) != null,
            "校验：JS 步骤暂缓，不接受"
        )
        check(
            ConfigPipeline.validateStep(
                ConfigPipeline.Step("prepend-rules", "", true, "global")
            ) != null,
            "校验：空内容不通过"
        )
        check(
            ConfigPipeline.validateStep(
                ConfigPipeline.Step("prepend-rules", "DOMAIN-SUFFIX,example.com", true, "global")
            ) != null,
            "校验：规则行少于三段不通过"
        )
        check(
            ConfigPipeline.validateStep(
                ConfigPipeline.Step("append-rules", "MATCH,PROXY", true, "global")
            ) == null,
            "校验：MATCH 两段合法，通过"
        )
        check(
            ConfigPipeline.validateStep(
                ConfigPipeline.Step("prepend-rules", "DOMAIN-SUFFIX,example.com,DIRECT", true, "global")
            ) == null,
            "校验：合法 prepend 步骤通过"
        )
        check(
            ConfigPipeline.validateStep(
                ConfigPipeline.Step("raw-yaml", "log-level: info\n", true, "global")
            ) == null,
            "校验：合法 raw-yaml 通过"
        )
        check(
            ConfigPipeline.validateStep(
                ConfigPipeline.Step("raw-yaml", "这不是 yaml: [", true, "global")
            ) != null,
            "校验：坏 raw-yaml 不通过"
        )
        check(
            ConfigPipeline.validateStep(
                ConfigPipeline.Step("raw-yaml", "- a\n- b\n", true, "global")
            ) != null,
            "校验：raw-yaml 顶层不是映射不通过"
        )
    }

    private fun testRuleSteps() {
        val base = listOf("GEOIP,CN,DIRECT", "MATCH,PROXY")
        val steps = listOf(
            ConfigPipeline.Step("prepend-rules", "DOMAIN-SUFFIX,a.com,DIRECT", true, "global"),
            ConfigPipeline.Step("prepend-rules", "DOMAIN-SUFFIX,b.com,REJECT", true, "global"),
            ConfigPipeline.Step("append-rules", "DOMAIN-KEYWORD,ad,REJECT", true, "global"),
            ConfigPipeline.Step("prepend-rules", "DOMAIN-SUFFIX,off.com,DIRECT", false, "global")
        )
        val out = ConfigPipeline.applyRuleSteps(base, steps)
        check(out[0] == "DOMAIN-SUFFIX,a.com,DIRECT", "规则步骤：步骤 1 的 prepend 在最前")
        check(out[1] == "DOMAIN-SUFFIX,b.com,REJECT", "规则步骤：步骤 2 的 prepend 跟在后面")
        check(out[2] == "GEOIP,CN,DIRECT", "规则步骤：原规则排在 prepend 之后")
        check(out.last() == "DOMAIN-KEYWORD,ad,REJECT", "规则步骤：append 在最后")
        check(!out.contains("DOMAIN-SUFFIX,off.com,DIRECT"), "规则步骤：关掉的步骤不执行")
        check(out.size == 5, "规则步骤：总数对得上")
        check(
            ConfigPipeline.applyRuleSteps(base, null) == base,
            "规则步骤：没步骤原样返回"
        )
    }

    private fun testMergeRawYaml() {
        val cfg = LinkedHashMap<String, Any?>()
        cfg["mode"] = "rule"
        cfg["log-level"] = "warning"
        cfg["rules"] = ArrayList(listOf("MATCH,PROXY"))
        cfg["dns"] = LinkedHashMap(mapOf("enable" to true, "nameserver" to listOf("8.8.8.8")))
        cfg["proxies"] = ArrayList(listOf("old"))
        val ok = ConfigPipeline.mergeRawYaml(
            cfg,
            "log-level: info\n" +
                "dns:\n  nameserver:\n    - 223.5.5.5\n" +
                "rules:\n  - DOMAIN-SUFFIX,x.com,DIRECT\n" +
                "proxies:\n  - hacked\n" +
                "secret: leak\n"
        )
        check(ok, "合并：合法 raw-yaml 合并成功")
        check(cfg["log-level"] == "info", "合并：标量覆盖")
        @Suppress("UNCHECKED_CAST")
        val dns = cfg["dns"] as Map<String, Any?>
        check(dns["enable"] == true, "合并：映射一层合并保留旧键")
        check((dns["nameserver"] as List<*>)[0] == "223.5.5.5", "合并：映射一层合并覆盖子键")
        @Suppress("UNCHECKED_CAST")
        val rules = cfg["rules"] as List<String>
        check(rules == listOf("MATCH,PROXY", "DOMAIN-SUFFIX,x.com,DIRECT"), "合并：rules 追加到末尾")
        @Suppress("UNCHECKED_CAST")
        val proxies = cfg["proxies"] as List<String>
        check(proxies == listOf("old"), "合并：proxies 受保护，不许 raw-yaml 动")
        check(!cfg.containsKey("secret"), "合并：secret 受保护，不许 raw-yaml 动")
        check(!ConfigPipeline.mergeRawYaml(cfg, "坏 yaml: ["), "合并：坏 raw-yaml 返回 false")
    }

    private fun testApplyToYaml() {
        val base = "mode: rule\nlog-level: warning\nrules:\n  - MATCH,PROXY\n"
        val global = listOf(
            ConfigPipeline.Step("prepend-rules", "DOMAIN-SUFFIX,g.com,DIRECT", true, "global"),
            ConfigPipeline.Step("raw-yaml", "log-level: info\n", true, "global")
        )
        val sub = listOf(
            ConfigPipeline.Step("append-rules", "DOMAIN-SUFFIX,s.com,REJECT", true, "sub:订阅1"),
            ConfigPipeline.Step("prepend-rules", "DOMAIN-SUFFIX,off.com,DIRECT", false, "sub:订阅1")
        )
        val out = ConfigPipeline.applyToYaml(base, global, sub)
        check(out.contains("log-level: info"), "整份应用：raw-yaml 生效")
        val gIdx = out.indexOf("DOMAIN-SUFFIX,g.com,DIRECT")
        val mIdx = out.indexOf("MATCH,PROXY")
        val sIdx = out.indexOf("DOMAIN-SUFFIX,s.com,REJECT")
        check(gIdx >= 0 && gIdx < mIdx, "整份应用：全局 prepend 在原规则前面")
        check(sIdx > mIdx, "整份应用：单订阅 append 在原规则后面")
        check(!out.contains("off.com"), "整份应用：关掉的单订阅步骤不执行")
        // 没步骤原样（语义相同）。
        val plain = ConfigPipeline.applyToYaml(base, null, null)
        check(plain.contains("MATCH,PROXY") && plain.contains("mode: rule"), "整份应用：没步骤内容不变")
        // 坏 raw-yaml 抛异常（调用方走守卫回滚）。
        var threw = false
        try {
            ConfigPipeline.applyToYaml(
                base,
                listOf(ConfigPipeline.Step("raw-yaml", "坏: [", true, "global")),
                null
            )
        } catch (e: Exception) {
            threw = true
        }
        check(threw, "整份应用：坏 raw-yaml 抛异常")
    }

    /**
     * 共用入口 applyForCurrentSub（MoreActivity / SubUpdateService 走这里）：
     * 全局步骤 + 当前订阅步骤生效，其他订阅的不生效；没订阅只应用全局。
     */
    private fun testApplyForCurrentSub() {
        val base = "mode: rule\nrules:\n  - MATCH,PROXY\n"
        val steps = listOf(
            ConfigPipeline.Step("prepend-rules", "DOMAIN-SUFFIX,g.com,DIRECT", true, "global"),
            ConfigPipeline.Step("append-rules", "DOMAIN-SUFFIX,s.com,REJECT", true, "sub:订阅1"),
            ConfigPipeline.Step("append-rules", "DOMAIN-SUFFIX,other.com,REJECT", true, "sub:订阅2")
        )
        val out = ConfigPipeline.applyForCurrentSub(base, steps, "订阅1")
        check(out.contains("DOMAIN-SUFFIX,g.com,DIRECT"), "共用入口：全局步骤生效")
        check(out.contains("DOMAIN-SUFFIX,s.com,REJECT"), "共用入口：当前订阅步骤生效")
        check(!out.contains("other.com"), "共用入口：其他订阅步骤不生效")
        val outNoSub = ConfigPipeline.applyForCurrentSub(base, steps, null)
        check(
            outNoSub.contains("g.com") && !outNoSub.contains("s.com"),
            "共用入口：无订阅时只应用全局"
        )
    }

    private fun testJson() {
        val steps = listOf(
            ConfigPipeline.Step("prepend-rules", "DOMAIN-SUFFIX,a.com,DIRECT", true, "global"),
            ConfigPipeline.Step("raw-yaml", "log-level: info\n", false, "sub:订阅1")
        )
        val json = ConfigPipeline.toJson(steps)
        val back = ConfigPipeline.fromJson(json)
        check(back.size == 2, "JSON：往返条数对得上")
        check(back[0].kind == "prepend-rules" && back[0].enabled, "JSON：往返第一步对得上")
        check(back[1].level == "sub:订阅1" && !back[1].enabled, "JSON：往返第二步开关与级别对得上")
        check(ConfigPipeline.fromJson("坏 json").isEmpty(), "JSON：坏 JSON 返回空列表不崩")
        check(
            ConfigPipeline.stepsFor(steps, "global").size == 1,
            "JSON：按级别取步骤"
        )
        check(
            ConfigPipeline.subLevel("订阅1") == "sub:订阅1",
            "级别：单订阅级别格式"
        )
    }
}
