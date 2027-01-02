#!/bin/bash
# JC Clash v2.1 JVM 单测：SubParser + ConfigGen + GeoData + DelayTester
# + 新功能（地区识别、流量统计、出口信息、诊断、订阅合并、真活检测、
# 订阅认证、有人用节点提醒）
# 不依赖 Android API。
# 混合编译：kotlinc 先编 .kt（.java 文件只当引用源），javac 再编 .java。
set -euo pipefail
cd "$(dirname "$0")/.."

JAVA_HOME="$PWD/tools/jdk-17.0.21.1+2"
export JAVA_HOME PATH="$JAVA_HOME/bin:$PATH"
SNAKEYAML="libs/snakeyaml-2.3.jar"
KOTLIN_STDLIB="libs/kotlin-stdlib-2.2.0.jar"
ZXING="libs/zxing-core-3.5.3.jar"
# v3.0：MitM（MitmCa）需要 BouncyCastle。
BCPROV="libs/bcprov-jdk18on-1.78.1.jar"
BCPKIX="libs/bcpkix-jdk18on-1.78.1.jar"
BCUTIL="libs/bcutil-jdk18on-1.78.1.jar"
BCJARS="$BCPROV:$BCPKIX:$BCUTIL"
KOTLINC="$PWD/tools/kotlinc/bin/kotlinc"

# 纯源码（不依赖 Android API）：.kt 优先（已迁移），否则 .java
PURE_BASES="
  app/src/com/jcclash/SubParser
  app/src/com/jcclash/ConfigGen
  app/src/com/jcclash/GeoData
  app/src/com/jcclash/DelayTester
  app/src/com/jcclash/SubFetcher
  app/src/com/jcclash/BrowserSubImport
  app/src/com/jcclash/RegionUtil
  app/src/com/jcclash/TrafficStats
  app/src/com/jcclash/ExitInfo
  app/src/com/jcclash/DiagnosisRunner
  app/src/com/jcclash/SubMerge
  app/src/com/jcclash/Json
  app/src/com/jcclash/CoreVerify
  app/src/com/jcclash/NetGuard
  app/src/com/jcclash/ConnectionsClient
  app/src/com/jcclash/TrafficAlert
  app/src/com/jcclash/FavoriteNodes
  app/src/com/jcclash/ClipboardHelper
  app/src/com/jcclash/ScheduleLogic
  app/src/com/jcclash/ToggleLogic
  app/src/com/jcclash/QrScan
  app/src/com/jcclash/NodeUriParser
  app/src/com/jcclash/ScanImport
  app/src/com/jcclash/CoreUpdate
  app/src/com/jcclash/AppUpdate
  app/src/com/jcclash/FriendEvents
  app/src/com/jcclash/HiddenFriendAlert
  app/src/com/jcclash/ProtocolFilter
  app/src/com/jcclash/SubDisplay
  app/src/com/jcclash/RoutingRules
  app/src/com/jcclash/ProxyLifecycle
  app/src/com/jcclash/ToggleSound
  app/src/com/jcclash/AutoFailover
  app/src/com/jcclash/SubReminder
  app/src/com/jcclash/NodeTraffic
  app/src/com/jcclash/NodeStability
  app/src/com/jcclash/PerAppNodes
  app/src/com/jcclash/GameBoost
  app/src/com/jcclash/SubFailureAlert
  app/src/com/jcclash/NodeSwitchList
  app/src/com/jcclash/BackupCrypto
  app/src/com/jcclash/BackupFile
  app/src/com/jcclash/ProxyGroups
  app/src/com/jcclash/CustomDns
  app/src/com/jcclash/AutoOps
  app/src/com/jcclash/HistoryReports
  app/src/com/jcclash/SyncShare
  app/src/com/jcclash/PerfKit
  app/src/com/jcclash/BeautyKit
  app/src/com/jcclash/AdaptiveKit
  app/src/com/jcclash/McpServer
  app/src/com/jcclash/SmartGroups
  app/src/com/jcclash/ConnRuleBuilder
  app/src/com/jcclash/UserRules
  app/src/com/jcclash/RuleSetSubs
  app/src/com/jcclash/SubQr
  app/src/com/jcclash/BandwidthTest
  app/src/com/jcclash/TrafficThreshold
  app/src/com/jcclash/SpeedMeter
  app/src/com/jcclash/AppShortcuts
  app/src/com/jcclash/LeakCheck
  app/src/com/jcclash/StableFailover
  app/src/com/jcclash/ScenePresets
  app/src/com/jcclash/ProxyChain
  app/src/com/jcclash/ExitAlign
  app/src/com/jcclash/RuleTrace
  app/src/com/jcclash/SeamlessSwitch
  app/src/com/jcclash/DelayArchive
  app/src/com/jcclash/SsidAuto
  app/src/com/jcclash/SubDiff
  app/src/com/jcclash/NodeNotes
  app/src/com/jcclash/GlobeMath
  app/src/com/jcclash/GameRulePrompt
  app/src/com/jcclash/SubRewrite
  app/src/com/jcclash/ConfigPipeline
  app/src/com/jcclash/NodeExitProbe
  app/src/com/jcclash/NodePool
  app/src/com/jcclash/ProtocolFailover
  app/src/com/jcclash/MemStats
  app/src/com/jcclash/LanguageKit
  app/src/com/jcclash/CoreRpc
  app/src/com/jcclash/ConfigCompat
  app/src/com/jcclash/ConfigGuard
  app/src/com/jcclash/NetTest
  app/src/com/jcclash/GeoUpdate
  app/src/com/jcclash/LinkConvert
  app/src/com/jcclash/MiniJson
  app/src/com/jcclash/MitmCa
  app/src/com/jcclash/MitmModule
  app/src/com/jcclash/MitmRewrite
  app/src/com/jcclash/MitmFlow
  app/src/com/jcclash/MitmProxyServer
  app/src/com/jcclash/MitmController
  app/src/com/jcclash/DelayQueue
  app/src/com/jcclash/MemoryWatchdog
  app/src/com/jcclash/core/CoreApi
  app/src/com/jcclash/core/MihomoCore
  app/src/com/jcclash/core/JcCore
  app/src/com/jcclash/core/JcCoreCombo
  app/src/com/jcclash/core/CoreFactory
  app/src/com/jcclash/CoreChoice
  app/src/com/jcclash/UsageStats
  test/CoreChoiceTest
  test/UsageStatsTest
  test/MihomoCoreTest
  test/JcCoreTest
  test/JcCoreComboTest
  test/V237Test
  app/src/com/jcclash/ProxyMode
  app/src/com/jcclash/NetInfo
  app/src/com/jcclash/LogPanel
  app/src/com/jcclash/BentoHome
  app/src/com/jcclash/NodeMap
  app/src/com/jcclash/RuleSources
  app/src/com/jcclash/SpeedTestAlarm
  app/src/com/jcclash/SlotAlarm
  app/src/com/jcclash/RuleUpdate
  app/src/com/jcclash/WebdavSync
  app/src/com/jcclash/PerAppTraffic
  app/src/com/jcclash/LanSync
  app/src/com/jcclash/GlassKit
  test/Glass27Test
  test/V234PlusTest
  test/V235Test
  test/V234Test
  test/ParserConfigTest
  test/MoreFeaturesTest
  test/NetlogParseTest
  test/AppUpdateTest
  test/CoreUpdateTest
  test/SubFetcherAuthTest
  test/SubBypassTest
  test/BrowserSubImportTest
  test/FriendEventsTest
  test/HiddenFriendAlertTest
  test/DelayMethodsTest
  test/ProtocolFilterTest
  test/SubDisplayTest
  test/RoutingRulesTest
  test/RulesFeatureTest
  test/ProxyLifecycleTest
  test/ToggleSoundTest
  test/AutoFailoverTest
  test/SubReminderTest
  test/NodeTrafficTest
  test/NodeStabilityTest
  test/PerAppNodesTest
  test/GameBoostTest
  test/SubFailureAlertTest
  test/NodeSwitchTest
  test/BackupTest
  test/NodeUriTest
  test/ScanQrTest
  test/SubFormats272Test
  test/PerfBench272Test
  test/ConfigGuardTest
  test/NetTestTest
  test/Mcp280Test
  test/Failover280Test
  test/NodeExitProbeTest
  test/NodePoolTest
  test/ConfigPipelineTest
  test/MitmFlowTest
  test/MitmControllerTest
  test/MitmProxyTest
  test/MitmConfigTest
  test/MitmMatchRulesTest
  test/GenTestConfig
"
KT_SOURCES=()
JAVA_SOURCES=()
for b in $PURE_BASES; do
  if [ -f "$b.kt" ]; then KT_SOURCES+=("$b.kt");
  elif [ -f "$b.java" ]; then JAVA_SOURCES+=("$b.java");
  else echo "!! 缺少源码：$b（.kt/.java 都没有）" >&2; exit 1; fi
done

rm -rf test/out && mkdir -p test/out
# 2b：MihomoCore 直调 AAR 里的 Clash 类（org.json 来自 android.jar），
# 先把 AAR 的 classes.jar 抽出来进编译 classpath（幂等）。
AAR_CLASSES="test/out-aar/classes.jar"
if [ ! -f "$AAR_CLASSES" ]; then
  mkdir -p test/out-aar
  unzip -o -q libs/libmihomo-android-v0.3.23.aar classes.jar -d test/out-aar
fi
ANDROID_JAR="$PWD/../android-sdk/platforms/android-36/android.jar"
# 2b 第 4 步：JcCore 直调 gomobile 生成的 mobile.Core，
# 把 jc-core AAR 的 classes.jar 也抽出来进编译 classpath（幂等）。
JC_CORE_CLASSES="test/out-jccore/classes.jar"
if [ ! -f "$JC_CORE_CLASSES" ]; then
  mkdir -p test/out-jccore
  unzip -o -q libs/jc-core.aar classes.jar -d test/out-jccore
fi
if [ "${#KT_SOURCES[@]}" -gt 0 ]; then
  echo "== kotlinc =="
  "$KOTLINC" -jvm-target 1.8 -nowarn \
    -cp "$SNAKEYAML:$KOTLIN_STDLIB:$ZXING:$BCJARS:$AAR_CLASSES:$JC_CORE_CLASSES:$ANDROID_JAR" \
    -d test/out \
    "${KT_SOURCES[@]}" "${JAVA_SOURCES[@]}"
fi
if [ "${#JAVA_SOURCES[@]}" -gt 0 ]; then
  echo "== javac =="
  javac -encoding UTF-8 -nowarn \
    -cp "$SNAKEYAML:$KOTLIN_STDLIB:test/out" \
    -d test/out \
    "${JAVA_SOURCES[@]}"
fi

echo "== run ParserConfigTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.ParserConfigTest
echo "== run MoreFeaturesTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.MoreFeaturesTest
echo "== run NetlogParseTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.NetlogParseTest
echo "== run AppUpdateTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.AppUpdateTest
echo "== run CoreUpdateTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.CoreUpdateTest
echo "== run SubFetcherAuthTest =="
# 必须加 -Djava.net.preferIPv4Stack=true：不加时 Java 用 IPv6 套接字
# 连 127.0.0.1（IPv4 映射地址），会被沙箱网络层拐到 IPv6 出口代理
# 上，握手永远等不到响应；强制 IPv4 后回环直连才通。
java -Djava.net.preferIPv4Stack=true -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.SubFetcherAuthTest
echo "== run SubBypassTest =="
# 订阅绕开 VPN：mock 服务器回环真连要强制 IPv4。
java -Djava.net.preferIPv4Stack=true -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.SubBypassTest
echo "== run BrowserSubImportTest =="
# 浏览器导入订阅（过 Cloudflare 验证）：mock 服务器回环真连也要强制 IPv4。
java -Djava.net.preferIPv4Stack=true -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.BrowserSubImportTest
echo "== run FriendEventsTest =="
java -Djava.net.preferIPv4Stack=true -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.FriendEventsTest
echo "== run HiddenFriendAlertTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.HiddenFriendAlertTest
echo "== run DelayMethodsTest =="
java -Djava.net.preferIPv4Stack=true -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.DelayMethodsTest
echo "== run ProtocolFilterTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.ProtocolFilterTest
echo "== run SubDisplayTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.SubDisplayTest
echo "== run RoutingRulesTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.RoutingRulesTest
echo "== run RulesFeatureTest =="
# v2.5.0：小火箭式自建规则 + 规则集订阅（校验/迁移/顺序/导入导出/规则集解析）。
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.RulesFeatureTest
echo "== run ProxyLifecycleTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.ProxyLifecycleTest
echo "== run ToggleSoundTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.ToggleSoundTest
echo "== run AutoFailoverTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.AutoFailoverTest
echo "== run SubReminderTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.SubReminderTest
echo "== run NodeTrafficTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.NodeTrafficTest
echo "== run NodeStabilityTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.NodeStabilityTest
echo "== run PerAppNodesTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.PerAppNodesTest
echo "== run GameBoostTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.GameBoostTest
echo "== run SubFailureAlertTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.SubFailureAlertTest
echo "== run NodeSwitchTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.NodeSwitchTest
echo "== run BackupTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.BackupTest
echo "== run NodeUriTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.NodeUriTest
echo "== run ScanQrTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.ScanQrTest
echo "== run V234Test =="
java -Djava.net.preferIPv4Stack=true -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.V234Test
echo "== run Glass27Test =="
# 2.7 苹果液态玻璃：GlassKit 档位填充/高光/弹簧参数（纯 Kotlin）。
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.Glass27Test
echo "== run V234PlusTest =="
# v2.3.4 追加 32 项 + 2 并入 + 5 视觉：MCP/LanSync 回环真连要强制 IPv4。
java -Djava.net.preferIPv4Stack=true -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.V234PlusTest
echo "== run V235Test =="
# v2.3.5：5 个深层接线缺口 + iperf3 按需下载 + 流量今日缓存：WebDAV 回环真连要强制 IPv4。
java -Djava.net.preferIPv4Stack=true -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.V235Test
echo "== run V237Test =="
# v2.3.7：FlClash 借鉴 1–7、10 项 + 四语；回环调用要强制 IPv4。
java -Djava.net.preferIPv4Stack=true -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.V237Test
echo "== run CoreChoiceTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.CoreChoiceTest
echo "== run UsageStatsTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING:$ANDROID_JAR" com.jcclash.UsageStatsTest
echo "== run MihomoCoreTest =="
# 假 HTTP 服务器回环真连要强制 IPv4。
java -Djava.net.preferIPv4Stack=true -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING:$AAR_CLASSES:$ANDROID_JAR" com.jcclash.MihomoCoreTest
echo "== run JcCoreTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING:$JC_CORE_CLASSES:$ANDROID_JAR" com.jcclash.JcCoreTest
echo "== run SubFormats272Test =="
# v2.7.2：订阅格式扩展（sing-box JSON / URI 列表 / SIP008 / Surge [Proxy]）。
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.SubFormats272Test
echo "== run PerfBench272Test =="
# v2.7.2：性能回归（地区识别缓存 / 查表 / 批量可用率与批量记录；耗时只打印）。
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.PerfBench272Test
echo "== run ConfigGuardTest =="
# v2.7.5：切换前校验 + 失败回滚（备份/恢复/校验/回滚）。
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.ConfigGuardTest
echo "== run NetTestTest =="
# v2.7.5：网络测试页纯逻辑（域名规整/IP 解析/连接表匹配/钉规则）。
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.NetTestTest
echo "== run Mcp280Test =="
# v2.8.0：MCP 扩容 + 安全加固（18 工具/token 鉴权/脱敏/二次确认/审计）。
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.Mcp280Test
echo "== run Failover280Test =="
# v2.8.0：确认式故障转移（双目标双轮/冷却/回滚/事件记录）。
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.Failover280Test
echo "== run NodeExitProbeTest =="
# v2.8.0：逐节点出口探针（节流/缓存/当前节点实测）。
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.NodeExitProbeTest
echo "== run NodePoolTest =="
# v2.9.0：节点池 + 拼装配置（指纹/ID/刷新保留/改名修回/拼装分组）。
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.NodePoolTest
echo "== run ConfigPipelineTest =="
# v2.8.0：轻量配置管道（规则前后插/raw-yaml 合并/开关/顺序）。
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.ConfigPipelineTest
echo "== run MitmFlowTest =="
# v3.0：MitM Flows 记录（环形缓冲、去查询串、类型判定）。
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.MitmFlowTest
echo "== run MitmControllerTest =="
# v3.0：MitM 控制器状态机、CA 管理、模块持久化、局域网分享。
java -Djava.net.preferIPv4Stack=true -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING:$BCJARS" com.jcclash.MitmControllerTest
echo "== run MitmProxyTest =="
# v3.0：MitM 本地代理回环端到端（明文/HTTPS 拦截/透传/规则标记/SSE/WebSocket）。
java -Djava.net.preferIPv4Stack=true -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING:$BCJARS" com.jcclash.MitmProxyTest
echo "== run MitmConfigTest =="
# v3.0：ConfigGen 的 MitM 接线（出站、规则顺序、防环路、模式限制）。
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.MitmConfigTest
echo "== run MitmMatchRulesTest =="
# v3.0：MitmEngine.matchRules（只标记、不改动）。
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING" com.jcclash.MitmMatchRulesTest
echo "== run JcCoreComboTest =="
java -cp "test/out:$SNAKEYAML:$KOTLIN_STDLIB:$ZXING:$JC_CORE_CLASSES:$ANDROID_JAR" com.jcclash.JcCoreComboTest
echo "JVM TESTS OK"
