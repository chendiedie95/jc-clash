package com.jcclash

import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.Yaml

/**
 * 生成 mihomo 的 config.yaml。
 * 纯 Kotlin（不依赖 Android API），可在 JVM 上单测。
 *
 * v2：
 * - 模式：rule（规则）/ global（全局）/ direct（直连）三档，由界面切换；
 * - 策略组：PROXY（手动选节点）+ GLOBAL（全局模式用）+ 自动选择
 *   （url-test，按延迟自动挑最快节点）；节点列表第一项就是“自动选择”；
 * - external-controller 开在 127.0.0.1:9090，界面测延迟走核心自带的
 *   REST 接口（/proxies/{节点}/delay），不用另外实现各协议测速。
 * - DNS 用 fake-ip，走 TUN 时由核心接管 DNS。
 * 配置里不写 tun:，TUN 由 MiniVpnService 拿 VpnService 的 fd
 * 直接调 Clash.startTUN() 建立。
 *
 * v2.1（分流规则）：
 * - rule 模式且 Geo 数据库就绪时，rules 按顺序匹配：
 *   GEOSITE,PRIVATE,DIRECT（局域网/私有地址直连）
 *   → GEOSITE,CATEGORY-ADS-ALL,REJECT（广告拦截；放 CN 前面，
 *   不然国内广告域名会被 CN 规则先匹配走直连，拦不住）
 *   → GEOSITE,CN,DIRECT（国内网站直连）
 *   → GEOIP,CN,DIRECT,no-resolve（国内 IP 直连）
 *   → MATCH,PROXY（其余兜底走代理）。
 * - Geo 数据库（geosite.dat + geoip.metadb，MetaCubeX meta-rules-dat，
 *   随 APK 打包在 assets 里，启动时拷到 home 目录）缺失或损坏时，
 *   rule 模式自动退回只有 MATCH,PROXY 的保底规则，保证核心一定能起来，
 *   界面会提示一句。global / direct 模式不动。
 * v2.3（分流规则可选 + 广告拦截开关）：
 * - rule 模式的 rules 由 RoutingRules.rulesFor 算：广告开用 RULES_FULL，
 *   广告关用 RULES_NO_ADS（去掉拦截那条，其余分流不变）。
 * - buildConfig 加 4 参数版（..., geoReady, adBlock）；3 参数版默认
 *   adBlock = true，旧调用（单测、e2e）行为不变。
 *
 * 由 ConfigGen.java 迁移而来：类名、包名、公开接口不变。
 */
class ConfigGen private constructor() {

    companion object {
        const val GROUP_NAME = "PROXY"
        const val GLOBAL_GROUP_NAME = "GLOBAL"

        /** url-test 自动选择策略组的名字，也是节点列表第一项。 */
        const val AUTO_GROUP_NAME = "自动选择"
        const val MIXED_PORT = 7890

        /** v3.0：MitM 本地代理端口（进程内 MitmProxyServer 监听，与 Windows 端一致）。 */
        const val MITM_PROXY_PORT = 18089

        /** v3.0：MitM 出站名（mihomo 配置里的 http 出站，把 MITM 域名流量引到本地代理）。 */
        const val MITM_OUTBOUND = "JCGo-MITM"

        /** 核心外部控制端口（本机回环，供界面测延迟用）。 */
        const val CONTROLLER_PORT = 9090

        /** 延迟测试地址（mihomo 默认测速地址）。 */
        const val DELAY_TEST_URL = "https://www.gstatic.com/generate_204"

        const val MODE_RULE = "rule"
        const val MODE_GLOBAL = "global"
        const val MODE_DIRECT = "direct"

        /** rule 模式 + Geo 数据库就绪时的完整分流规则（按顺序匹配）。 */
        @JvmField
        val RULES_FULL: List<String> = listOf(
            "GEOSITE,PRIVATE,DIRECT",
            "GEOSITE,CATEGORY-ADS-ALL,REJECT",
            "GEOSITE,CN,DIRECT",
            "GEOIP,CN,DIRECT,no-resolve",
            "MATCH,$GROUP_NAME"
        )

        /** 懒人规则 + 广告拦截关掉：完整规则去掉拦截那条，其余分流不变。 */
        @JvmField
        val RULES_NO_ADS: List<String> = listOf(
            "GEOSITE,PRIVATE,DIRECT",
            "GEOSITE,CN,DIRECT",
            "GEOIP,CN,DIRECT,no-resolve",
            "MATCH,$GROUP_NAME"
        )

        /** 保底规则：Geo 数据库缺失/损坏时只用这一条，保证核心一定能起来。 */
        @JvmField
        val RULES_FALLBACK: List<String> = listOf("MATCH,$GROUP_NAME")

        /** 默认 rule 模式生成配置（兼容 v1 调用）。 */
        @JvmStatic
        fun buildConfig(proxies: List<Map<String, Any?>>): String {
            return buildConfig(proxies, MODE_RULE, false)
        }

        /**
         * 生成完整的 config.yaml 文本。mode 取 rule / global / direct。
         * geoReady=false 时是 fail-safe 默认：rule 模式也只用保底规则，
         * 调用方不知道 Geo 数据库状态时核心也不会因为缺数据库起不来。
         */
        @JvmStatic
        fun buildConfig(proxies: List<Map<String, Any?>>, mode: String): String {
            return buildConfig(proxies, mode, false)
        }

        /** 生成完整的 config.yaml 文本。geoReady 表示 Geo 数据库是否就绪。 */
        @JvmStatic
        fun buildConfig(
            proxies: List<Map<String, Any?>>,
            mode: String,
            geoReady: Boolean
        ): String {
            return buildConfig(proxies, mode, geoReady, true)
        }

        /** 生成完整的 config.yaml 文本。adBlock=false 时懒人规则去掉广告拦截。 */
        @JvmStatic
        fun buildConfig(
            proxies: List<Map<String, Any?>>,
            mode: String,
            geoReady: Boolean,
            adBlock: Boolean
        ): String {
            return buildConfig(proxies, mode, geoReady, adBlock, emptyList())
        }

        /**
         * 生成完整的 config.yaml 文本。perAppRules 是分应用指定节点
         * 的 PROCESS-NAME 规则（PerAppNodes.rulesFor 算出来的），
         * 只在 rule 模式下拼到 rules 最前面（global / direct 模式
         * 核心忽略全部规则，拼了也没用）。
         * v2.3.4：extraGroups 是用户自建策略组（ProxyGroups），
         * dnsSetting 是自定义 DNS（CustomDns）；两者为空时行为与旧版一致。
         */
        @JvmStatic
        fun buildConfig(
            proxies: List<Map<String, Any?>>,
            mode: String,
            geoReady: Boolean,
            adBlock: Boolean,
            perAppRules: List<String>
        ): String {
            return buildConfigFull(proxies, mode, geoReady, adBlock, perAppRules, emptyList(), null)
        }

        /** v2.3.4：带自建策略组 + 自定义 DNS 的完整版。 */
        @JvmStatic
        fun buildConfigWithGroups(
            proxies: List<Map<String, Any?>>,
            mode: String,
            geoReady: Boolean,
            adBlock: Boolean,
            perAppRules: List<String>,
            extraGroups: List<ProxyGroups.GroupDef>,
            dnsSetting: CustomDns.DnsSetting?
        ): String {
            return buildConfigFull(
                proxies, mode, geoReady, adBlock, perAppRules, extraGroups, dnsSetting
            )
        }

        /**
         * v2.3.4 追加：带网站规则 + 自建规则 + 链式代理 + 当前节点 DNS 的完整版。
         * siteRules：按网站选节点（拼进 rules 最前面）；
         * extraRules：自建规则（连接记录建的、游戏直连的，优先级最高）；
         * chainOverrides：链式代理的 dialer-proxy 覆盖；
         * activeDns：当前节点单独指定的 DNS（没设就用 dnsSetting）。
         * 四个参数都有默认值，老调用方不用改。
         */
        @JvmStatic
        fun buildConfigWithGroups(
            proxies: List<Map<String, Any?>>,
            mode: String,
            geoReady: Boolean,
            adBlock: Boolean,
            perAppRules: List<String>,
            extraGroups: List<ProxyGroups.GroupDef>,
            dnsSetting: CustomDns.DnsSetting?,
            siteRules: List<SmartGroups.SiteRule>,
            extraRules: List<String>,
            chainOverrides: Map<String, String>,
            activeDns: CustomDns.DnsSetting?
        ): String {
            return buildConfigFull(
                proxies, mode, geoReady, adBlock, perAppRules, extraGroups, dnsSetting,
                siteRules, extraRules, chainOverrides, activeDns,
                emptyList(), emptyList()
            )
        }

        /** v2.5.0：带规则集订阅的 buildConfigWithGroups。 */
        @JvmStatic
        fun buildConfigWithGroups(
            proxies: List<Map<String, Any?>>,
            mode: String,
            geoReady: Boolean,
            adBlock: Boolean,
            perAppRules: List<String>,
            extraGroups: List<ProxyGroups.GroupDef>,
            dnsSetting: CustomDns.DnsSetting?,
            siteRules: List<SmartGroups.SiteRule>,
            extraRules: List<String>,
            chainOverrides: Map<String, String>,
            activeDns: CustomDns.DnsSetting?,
            ruleProviders: List<Map<String, Any?>>,
            ruleSetRules: List<String>,
            healthTolerance: Int = 50,
            healthLazy: Boolean = true,
            ipv6Mode: Int = 0,
            composedGroups: List<Map<String, Any?>> = emptyList(),
            mitmEnabled: Boolean = false,
            mitmHostnames: List<String> = emptyList()
        ): String {
            return buildConfigFull(
                proxies, mode, geoReady, adBlock, perAppRules, extraGroups, dnsSetting,
                siteRules, extraRules, chainOverrides, activeDns,
                ruleProviders, ruleSetRules,
                healthTolerance, healthLazy, ipv6Mode, composedGroups,
                mitmEnabled, mitmHostnames
            )
        }

        @JvmStatic
        fun buildConfigFull(
            proxies: List<Map<String, Any?>>,
            mode: String,
            geoReady: Boolean,
            adBlock: Boolean,
            perAppRules: List<String>,
            extraGroups: List<ProxyGroups.GroupDef>,
            dnsSetting: CustomDns.DnsSetting?
        ): String {
            return buildConfigFull(
                proxies, mode, geoReady, adBlock, perAppRules, extraGroups, dnsSetting,
                emptyList(), emptyList(), emptyMap(), null
            )
        }

        @JvmStatic
        fun buildConfigFull(
            proxies: List<Map<String, Any?>>,
            mode: String,
            geoReady: Boolean,
            adBlock: Boolean,
            perAppRules: List<String>,
            extraGroups: List<ProxyGroups.GroupDef>,
            dnsSetting: CustomDns.DnsSetting?,
            siteRules: List<SmartGroups.SiteRule>,
            extraRules: List<String>,
            chainOverrides: Map<String, String>,
            activeDns: CustomDns.DnsSetting?
        ): String {
            return buildConfigFull(
                proxies, mode, geoReady, adBlock, perAppRules, extraGroups, dnsSetting,
                siteRules, extraRules, chainOverrides, activeDns,
                emptyList(), emptyList()
            )
        }

        /**
         * v2.5.0：带规则集订阅的完整版。
         * ruleProviders：RuleSetSubs.providerMap 出来的条目（带 "name" 键，
         * 写配置时 name 当 rule-providers 的 key、不进 value）；
         * ruleSetRules：RULE-SET,名字,策略 的规则行。
         * rule 模式下的 rules 顺序：自建规则（extraRules）→ 规则集
         * （ruleSetRules）→ 网站规则 → 分应用规则 → 懒人规则。
         * 健康检查与 IPv6（v2.6.0，三个参数都有默认值，老调用方不用改）：
         * healthTolerance：url-test 组容差（毫秒），默认 50；
         * healthLazy：url-test 组 lazy，默认 true（组里没活跃流量时不测速，省电）；
         * ipv6Mode：0=自动（当前行为：核心与 DNS 都不用 IPv6），
         * 1=禁用 IPv6（同自动，写死），2=偏好 IPv4（核心可用 IPv6，
         * DNS 只解析 A 记录，连接优先走 IPv4）。
         * v2.9.0：composedGroups 是拼装分组解析好的 proxy-groups
         * 条目（NodePool.ComposedGroup.toGroupMap 出来的，成员已是
         * 当前节点名、不在的已丢掉）；为空时行为与旧版一致。
         */
        /** v3.0：MitM 接线——mitmEnabled 为真且有域名时，配置里加一个
         * JCGo-MITM 出站（http 类型，指到本地 127.0.0.1:18089 代理），
         * rule 模式下再把 MITM 域名规则插到 rules 里。global / direct
         * 模式下核心忽略 rules，出站建了也不会被命中（Flows 页与
         * MitM 页会如实提示这条局限）。
         */
        @JvmStatic
        fun buildConfigFull(
            proxies: List<Map<String, Any?>>,
            mode: String,
            geoReady: Boolean,
            adBlock: Boolean,
            perAppRules: List<String>,
            extraGroups: List<ProxyGroups.GroupDef>,
            dnsSetting: CustomDns.DnsSetting?,
            siteRules: List<SmartGroups.SiteRule>,
            extraRules: List<String>,
            chainOverrides: Map<String, String>,
            activeDns: CustomDns.DnsSetting?,
            ruleProviders: List<Map<String, Any?>>,
            ruleSetRules: List<String>,
            healthTolerance: Int = 50,
            healthLazy: Boolean = true,
            ipv6Mode: Int = 0,
            composedGroups: List<Map<String, Any?>> = emptyList(),
            mitmEnabled: Boolean = false,
            mitmHostnames: List<String> = emptyList()
        ): String {
            val effectiveMode = if (mode == MODE_RULE || mode == MODE_GLOBAL || mode == MODE_DIRECT) {
                mode
            } else {
                MODE_RULE
            }
            // v3.0 兜底：没显式传 MitM 参数的调用方（如 MoreActivity 的
            // applyRuleChange）也按运行时单例的当前状态接线，免得 MitM
            // 开着时改一条规则就把接线丢了；显式传了参数的以参数为准。
            val runtimeMitm = MitmRuntime.get()
            val runtimeMitmOn = runtimeMitm != null && runtimeMitm.isEnabled() && runtimeMitm.isInstalledConfirmed()
            val effMitmEnabled = mitmEnabled || runtimeMitmOn
            val effMitmHostnames = if (mitmHostnames.isNotEmpty()) mitmHostnames else (runtimeMitm?.mitmHostnames() ?: emptyList())
            val names = SubParser.names(proxies)

            val cfg = LinkedHashMap<String, Any?>()
            cfg["mixed-port"] = MIXED_PORT
            cfg["bind-address"] = "127.0.0.1"
            cfg["allow-lan"] = false
            cfg["mode"] = effectiveMode
            // 省内存：日志只记 warning 以上，info 级的逐连接日志不写
            cfg["log-level"] = "warning"
            // IPv6 策略（v2.6.0）：0=自动、1=禁用都关 IPv6（当前行为）；
            // 2=偏好 IPv4 才开核心 IPv6，DNS 仍只解析 A 记录。
            cfg["ipv6"] = ipv6Mode == 2
            cfg["external-controller"] = "127.0.0.1:$CONTROLLER_PORT"

            val dns = LinkedHashMap<String, Any?>()
            dns["enable"] = true
            dns["ipv6"] = false
            dns["enhanced-mode"] = "fake-ip"
            dns["fake-ip-range"] = "198.18.0.1/16"
            // 注意：不要加 fallback——mihomo 的 fallback 默认带 geoip 过滤，
            // 启动时就必须下载 GeoIP 数据库（手机上首次启动会多一次下载，
            // 没网时直接导致核心起不来）。只用 nameserver 就够了。
            // v2.3.4：自定义 DNS（DoH/DoT/明文）在这里换 nameserver，
            // 没设就用默认的 1.1.1.1 / 8.8.8.8。
            // v2.3.4 追加：当前节点单独指定了 DNS 就用它的。
            dns["nameserver"] = ArrayList(
                CustomDns.nameservers(activeDns ?: dnsSetting)
            )
            cfg["dns"] = dns

            // v2.3.4 追加：链式代理——按 dialer-proxy 覆盖给链上的
            // 节点加出站指向（不改原 map，复制一份再写）。
            val effectiveProxies = ArrayList<Map<String, Any?>>()
            for (p in proxies) {
                val name = p["name"]?.toString()
                val hop = if (name != null) chainOverrides[name] else null
                if (hop == null) {
                    effectiveProxies.add(p)
                } else {
                    val copy = LinkedHashMap<String, Any?>(p)
                    copy["dialer-proxy"] = hop
                    effectiveProxies.add(copy)
                }
            }
            // v2.4.2：Tailscale 节点补 state-dir（tsnet 状态目录）。
            // 不填时核心默认用 home 目录下的 tailscale；两个 Tailscale
            // 节点共用一个 state-dir 会互相顶掉（同一个节点身份），
            // 所以缺的按顺序补 tailscale、tailscale-2、…；相对路径由
            // 核心按 home 目录解析，落在 App 私有目录里；用户自己
            // 写了 state-dir 的不动。注意：这里不改 effectiveProxies
            // 原列表，只改最终进配置的那份。
            val tsProxies = ArrayList<Map<String, Any?>>(effectiveProxies.size)
            var tsCount = 0
            for (p in effectiveProxies) {
                if (p["type"]?.toString()?.trim()?.lowercase() != "tailscale") {
                    tsProxies.add(p)
                    continue
                }
                val sd = p["state-dir"]?.toString()?.trim()
                if (!sd.isNullOrEmpty()) {
                    tsProxies.add(p)
                    continue
                }
                tsCount++
                val copy = LinkedHashMap<String, Any?>(p)
                copy["state-dir"] = if (tsCount == 1) "tailscale" else "tailscale-$tsCount"
                tsProxies.add(copy)
            }
            // v3.0：MitM 出站（只在开启且有域名时加；不进 url-test 组
            // 成员、不参与节点选择，只做本地代理入口）。
            val mitmActive = effMitmEnabled && effMitmHostnames.any { it.isNotBlank() }
            if (mitmActive) {
                val mitmOutbound = LinkedHashMap<String, Any?>()
                mitmOutbound["name"] = MITM_OUTBOUND
                mitmOutbound["type"] = "http"
                mitmOutbound["server"] = "127.0.0.1"
                mitmOutbound["port"] = MITM_PROXY_PORT
                tsProxies.add(mitmOutbound)
            }
            cfg["proxies"] = ArrayList(tsProxies)

            // 自动选择：url-test 组，每 5 分钟测一次，容差与 lazy 走设置项
            //（默认 50ms / lazy 开；lazy 开时组里没活跃流量就不测速，省电）。
            val auto = LinkedHashMap<String, Any?>()
            auto["name"] = AUTO_GROUP_NAME
            auto["type"] = "url-test"
            auto["url"] = DELAY_TEST_URL
            auto["interval"] = 300
            auto["tolerance"] = healthTolerance
            auto["lazy"] = healthLazy
            auto["proxies"] = ArrayList(names)

            // 手动选节点：成员第一位就是“自动选择”，选它等于交给 url-test
            val selectable = ArrayList<Any?>()
            selectable.add(AUTO_GROUP_NAME)
            selectable.addAll(names)
            val group = LinkedHashMap<String, Any?>()
            group["name"] = GROUP_NAME
            group["type"] = "select"
            group["proxies"] = selectable
            // 全局模式走 GLOBAL 组，成员与 PROXY 相同
            val global = LinkedHashMap<String, Any?>()
            global["name"] = GLOBAL_GROUP_NAME
            global["type"] = "select"
            global["proxies"] = ArrayList(selectable)

            val groups = ArrayList<Map<String, Any?>>()
            groups.add(auto)
            groups.add(group)
            groups.add(global)
            // v2.3.4：用户自建策略组（url-test / fallback / load-balance / select）
            for (d in extraGroups) groups.add(ProxyGroups.toYamlMap(d))
            // v2.9.0：拼装分组（跨订阅拼的自定义组；成员已解析成当前
            // 节点名，名字撞内置组或成员为空的调用方已过滤，这里只做
            // 最后一道防线：名字/类型/成员不对的直接跳过）。
            for (g in composedGroups) {
                val gName = g["name"]?.toString() ?: continue
                if (gName == AUTO_GROUP_NAME || gName == GROUP_NAME || gName == GLOBAL_GROUP_NAME) continue
                val gType = g["type"]?.toString() ?: continue
                if (gType != "select" && gType != "url-test") continue
                @Suppress("UNCHECKED_CAST")
                val members = (g["proxies"] as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList()
                if (members.isEmpty()) continue
                if (members.any { !names.contains(it) }) continue
                groups.add(g)
            }
            cfg["proxy-groups"] = groups

            // rule 模式：Geo 数据库就绪用完整分流规则（广告开关决定有没有
            // 拦截那条），否则只用保底规则；global 模式核心自动走 GLOBAL 组；
            // direct 模式核心忽略全部规则，全部直连。global / direct 的
            // rules 内容保持 v2 原样不动。分应用指定节点的规则放最前面。
            // v2.3.4 追加：自建规则（连接记录建的、游戏直连）优先级最高，
            // 其次是按网站选节点的规则，再是分应用规则。
            // v2.5.0：规则集订阅（RULE-SET）排在自建规则之后、网站规则之前。
            // v3.0：MitM 域名规则排在自建规则之后、规则集之前；环路防线
            // （SRC-IP 127.0.0.1/32 → PROXY）永远放最前面——MitM 代理
            // 自己的上行 SOCKS5 拨号来自 127.0.0.1，必须直接进 PROXY 组，
            // 不能再被 MITM 域名规则送回 MitM 出站形成环路。
            val rules = ArrayList<String>()
            if (effectiveMode == MODE_RULE) {
                if (mitmActive) {
                    rules.add("SRC-IP-CIDR,127.0.0.1/32,$GROUP_NAME,no-resolve")
                }
                rules.addAll(extraRules)
                if (mitmActive) {
                    // 具体域名规则放这里（自建规则之后、规则集之前）。
                    rules.addAll(mitmSpecificRulesFor(effMitmHostnames))
                }
                rules.addAll(ruleSetRules)
                rules.addAll(SmartGroups.siteRulesToConfig(siteRules))
                rules.addAll(perAppRules)
                if (mitmActive) {
                    // 通配 `*` 的 MATCH 单独放这里（规则集/网站/分应用
                    // 规则之后、懒人规则之前）：具体规则先匹配，剩余
                    // 流量才进 MITM；放 MITM 块里会把规则集的去广告
                    // 等规则全吞掉（v3.0 修正，见 MitmConfigTest.testWildcardLast）。
                    mitmWildcardRule(effMitmHostnames)?.let { rules.add(it) }
                }
            }
            rules.addAll(RoutingRules.rulesFor(effectiveMode, geoReady, adBlock))
            cfg["rules"] = ArrayList(rules)

            // v2.5.0：规则集订阅的 rule-providers（启用的才有；name 当 key）。
            if (ruleProviders.isNotEmpty()) {
                val providers = LinkedHashMap<String, Any?>()
                for (p in ruleProviders) {
                    val name = p["name"]?.toString()?.trim() ?: continue
                    if (name.isEmpty()) continue
                    val entry = LinkedHashMap<String, Any?>()
                    for ((k, v) in p) if (k != "name") entry[k] = v
                    providers[name] = entry
                }
                if (providers.isNotEmpty()) cfg["rule-providers"] = providers
            }

            val opts = DumperOptions()
            opts.defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
            opts.setAllowUnicode(true)
            return Yaml(opts).dump(cfg)
        }

        /**
         * v3.0：把 MITM 域名表转成 mihomo 规则行。
         * - `*.example.com` / `example.com` → DOMAIN-SUFFIX,example.com,JCGo-MITM
         * - 纯 IPv4 → IP-CIDR,<ip>/32,JCGo-MITM
         * - `*` → MATCH,JCGo-MITM（放全部 MITM 规则的最后；拼装时不
         *   直接用这个函数——通配 MATCH 要挪到规则集/网站/分应用规
         *   则之后，见 buildConfigFull 里的 mitmWildcardRule 调用）。
         */
        @JvmStatic
        fun mitmRulesFor(hostnames: List<String>): List<String> {
            val out = ArrayList(mitmSpecificRulesFor(hostnames))
            mitmWildcardRule(hostnames)?.let { out.add(it) }
            return out
        }

        /** v3.0：MITM 具体域名规则（不含通配 MATCH），拼装时放规则集之前。 */
        @JvmStatic
        fun mitmSpecificRulesFor(hostnames: List<String>): List<String> {
            val out = ArrayList<String>()
            for (raw in hostnames) {
                val host = raw.trim()
                if (host.isEmpty() || host == "*") continue
                when {
                    host.startsWith("*.") -> out.add("DOMAIN-SUFFIX,${host.substring(2)},$MITM_OUTBOUND")
                    host.matches(Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$")) -> out.add("IP-CIDR,$host/32,$MITM_OUTBOUND")
                    else -> out.add("DOMAIN-SUFFIX,$host,$MITM_OUTBOUND")
                }
            }
            return out
        }

        /** v3.0：通配 `*` 时的兜底规则 MATCH,JCGo-MITM；没有 `*` 返回 null。 */
        @JvmStatic
        fun mitmWildcardRule(hostnames: List<String>): String? =
            if (hostnames.any { it.trim() == "*" }) "MATCH,$MITM_OUTBOUND" else null

        /**
         * quickSetup / setupConfig 用的 selected-map JSON：
         * {"selected-map":{"PROXY":"节点名","GLOBAL":"节点名"}}。
         * 节点名也可以是“自动选择”。
         */
        @JvmStatic
        fun selectedMapJson(nodeName: String?): String {
            return "{\"selected-map\":{\"" + GROUP_NAME + "\":" + jsonQuote(nodeName) +
                ",\"" + GLOBAL_GROUP_NAME + "\":" + jsonQuote(nodeName) + "}}"
        }

        /**
         * 指向自研核 SOCKS5 入口的 mihomo 节点条目（2b 第 5 步，DESIGN.md §5.4）。
         * 只有名字、类型、回环地址与端口——没有 uuid / 公钥 / short-id，
         * 敏感参数只走结构化通道进自研核，不进配置文件。
         */
        @JvmStatic
        fun socks5Proxy(name: String, port: Int): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            m["name"] = name
            m["type"] = "socks5"
            m["server"] = "127.0.0.1"
            m["port"] = port
            return m
        }

        /**
         * 把节点表里选中节点换成 socks5 条目（按名匹配，只换一条；
         * 没命中、端口非法时原样返回）。输入不改动，其余节点原样。
         */
        @JvmStatic
        fun replaceSelectedWithSocks5(
            proxies: List<Map<String, Any?>>,
            selectedName: String?,
            port: Int
        ): List<Map<String, Any?>> {
            if (selectedName.isNullOrEmpty() || port < 1 || port > 65535) return proxies
            val out = ArrayList<Map<String, Any?>>(proxies.size)
            var replaced = false
            for (p in proxies) {
                if (!replaced && p["name"]?.toString() == selectedName) {
                    out.add(socks5Proxy(selectedName, port))
                    replaced = true
                } else {
                    out.add(p)
                }
            }
            return out
        }

        /**
         * 整份 config.yaml 文本里的选中节点换成 socks5 条目
         * （组合启动时重写磁盘配置用；其余顶层键、策略组、规则、
         * DNS 都不动）。解析失败抛异常，调用方保留原文件、不写坏配置。
         */
        @JvmStatic
        fun replaceSelectedWithSocks5Yaml(
            yamlText: String,
            selectedName: String?,
            port: Int
        ): String {
            val loaded = Yaml().load<Any>(yamlText)
                as? LinkedHashMap<String, Any?>
                ?: throw Exception("配置解析失败")
            @Suppress("UNCHECKED_CAST")
            val proxies = (loaded["proxies"] as? List<*>)
                ?.mapNotNull { it as? Map<String, Any?> } ?: emptyList()
            loaded["proxies"] = ArrayList(replaceSelectedWithSocks5(proxies, selectedName, port))
            val opts = DumperOptions()
            opts.defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
            opts.setAllowUnicode(true)
            return Yaml(opts).dump(loaded)
        }

        /** 最小 JSON 字符串转义（只处理引号、反斜杠与控制字符）。 */
        @JvmStatic
        fun jsonQuote(s: String?): String {
            if (s == null) return "\"\""
            val sb = StringBuilder("\"")
            for (c in s) {
                when (c) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> {
                        if (c.code < 0x20) sb.append(String.format("\\u%04x", c.code))
                        else sb.append(c)
                    }
                }
            }
            return sb.append("\"").toString()
        }
    }
}
