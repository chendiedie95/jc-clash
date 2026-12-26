#!/bin/bash
# JC Clash v2 核心端到端测试：mihomo Linux 二进制 + 本地 xray VLESS 服务器。
# 测的是 App 生成的 config.yaml（规则/全局/直连三档）+ 外部控制接口的延迟查询。
# UUID 每次随机生成；xray 出口走沙箱自带的 egress 代理（v1 的办法）。
# 注意：这里只验证核心与配置，真机上的安装/启动/TUN 仍需在手机上实测。
set -euo pipefail
cd "$(dirname "$0")"

# 端口预检：Windows 版的测试核心也用 7890/9090/10086，若被占着直接报错，
# 别等到核心绑端口失败才看出来。
for P in 10086 10087 7890 9090; do
  if (echo > /dev/tcp/127.0.0.1/$P) 2>/dev/null; then
    echo "FAIL: 端口 $P 已被占用（可能是别的测试核心在跑），请先停掉再跑 e2e"
    exit 1
  fi
done

JAVA_HOME="$PWD/../../tools/jdk-17.0.21.1+2"
export JAVA_HOME PATH="$JAVA_HOME/bin:$PATH"
SNAKEYAML="../../libs/snakeyaml-2.3.jar"
KOTLIN_STDLIB="../../libs/kotlin-stdlib-2.2.0.jar"
KOTLINC="$PWD/../../tools/kotlinc/bin/kotlinc"
PASSED=0
FAILED=0

check() {
  local name="$1"; shift
  if "$@" >/dev/null 2>&1; then
    PASSED=$((PASSED+1)); echo "PASS: $name"
  else
    FAILED=$((FAILED+1)); echo "FAIL: $name"
  fi
}

cleanup() {
  [ -n "${XRAY_PID:-}" ] && kill "$XRAY_PID" 2>/dev/null || true
  [ -n "${MIHOMO_PID:-}" ] && kill "$MIHOMO_PID" 2>/dev/null || true
}
trap cleanup EXIT

# ---- 1. 随机 UUID，生成 xray 配置与三档 mihomo 配置 ----
UUID="$(cat /proc/sys/kernel/random/uuid)"
echo "UUID=$UUID" > test-uuid.txt
OLD_UUID="353f644d-de84-4402-a4e5-b761aaef3a25"
sed "s/$OLD_UUID/$UUID/g" xray-config.json > xray-run.json
sed "s/$OLD_UUID/$UUID/g" xray-config-egress.json > xray-egress-run.json

rm -rf test-classes home-v2 && mkdir -p test-classes home-v2
# 混合编译：.kt 优先（已迁移），否则 .java；kotlinc 先编，javac 再编。
E2E_BASES="
  ../../app/src/com/jcclash/SubParser
  ../../app/src/com/jcclash/ConfigGen
  ../../app/src/com/jcclash/CoreChoice
  ../../app/src/com/jcclash/ProxyGroups
  ../../app/src/com/jcclash/CustomDns
  ../../app/src/com/jcclash/RoutingRules
  ../../app/src/com/jcclash/DelayTester
  ../../app/src/com/jcclash/NetGuard
  ../../app/src/com/jcclash/SubFetcher
  ../../app/src/com/jcclash/SmartGroups
  ../../app/src/com/jcclash/ProxyChain
  ../../app/src/com/jcclash/NodeUriParser
  ../../app/src/com/jcclash/ConfigCompat
  ../../app/src/com/jcclash/LinkConvert
  ../../app/src/com/jcclash/CoreRpc
  ../../app/src/com/jcclash/core/CoreApi
  ../../app/src/com/jcclash/core/MihomoCore
  ../../app/src/com/jcclash/core/JcCore
  ../../app/src/com/jcclash/core/JcCoreCombo
  ../../app/src/com/jcclash/core/CoreFactory
  ../../app/src/com/jcclash/ConfigGen
  ../../app/src/com/jcclash/CoreUpdate
  ../../app/src/com/jcclash/CoreVerify
  ../../app/src/com/jcclash/ConnectionsClient
  ../../app/src/com/jcclash/Json
  ../../app/src/com/jcclash/LogPanel
  ../../app/src/com/jcclash/SeamlessSwitch
  ../../app/src/com/jcclash/GeoData
  ../../app/src/com/jcclash/GeoUpdate
  ../../app/src/com/jcclash/SyncShare
  ../../app/src/com/jcclash/BackupCrypto
  ../../app/src/com/jcclash/MemStats
  ../../app/src/com/jcclash/PerfKit
  ../../app/src/com/jcclash/LanguageKit
  ../../app/src/com/jcclash/DelayQueue
  ../../app/src/com/jcclash/MemoryWatchdog
  ../GenTestConfig
  V237E2eCheck
"
E2E_KT=()
E2E_JAVA=()
for b in $E2E_BASES; do
  if [ -f "$b.kt" ]; then E2E_KT+=("$b.kt");
  elif [ -f "$b.java" ]; then E2E_JAVA+=("$b.java");
  else echo "!! 缺少源码：$b" >&2; exit 1; fi
done
if [ "${#E2E_KT[@]}" -gt 0 ]; then
  # 2b：MihomoCore 直调 AAR 里的 Clash 类，先把 classes.jar 抽出来（幂等）。
  AAR_CLASSES="test-classes-aar/classes.jar"
  if [ ! -f "$AAR_CLASSES" ]; then
    mkdir -p test-classes-aar
    unzip -o -q ../../libs/libmihomo-android-v0.3.22.aar classes.jar -d test-classes-aar
  fi
  # 2b 第 4 步：JcCore 直调 gomobile 生成的 mobile.Core，
  # 把 jc-core AAR 的 classes.jar 也抽出来进编译 classpath（幂等）。
  JC_CORE_CLASSES="test-classes-jccore/classes.jar"
  if [ ! -f "$JC_CORE_CLASSES" ]; then
    mkdir -p test-classes-jccore
    unzip -o -q ../../libs/jc-core.aar classes.jar -d test-classes-jccore
  fi
  "$KOTLINC" -jvm-target 1.8 -nowarn -cp "$SNAKEYAML:$KOTLIN_STDLIB:$AAR_CLASSES:$JC_CORE_CLASSES" -d test-classes \
    "${E2E_KT[@]}" "${E2E_JAVA[@]}"
fi
if [ "${#E2E_JAVA[@]}" -gt 0 ]; then
  javac -encoding UTF-8 -nowarn -cp "$SNAKEYAML:$KOTLIN_STDLIB:test-classes" -d test-classes \
    "${E2E_JAVA[@]}"
fi
E2E_CP="test-classes:$SNAKEYAML:$KOTLIN_STDLIB:$AAR_CLASSES:$JC_CORE_CLASSES"
java -cp "$E2E_CP" com.jcclash.GenTestConfig "$UUID" config-rule.yaml rule > gen-rule.log
java -cp "$E2E_CP" com.jcclash.GenTestConfig "$UUID" config-global.yaml global > gen-global.log
java -cp "$E2E_CP" com.jcclash.GenTestConfig "$UUID" config-direct.yaml direct > gen-direct.log

# ---- 1b. v2.3.7：ConfigCompat / CoreRpc / LinkConvert / GeoUpdate / LanguageKit ----
if java -cp "$E2E_CP" com.jcclash.V237E2eCheck > v237-e2e.log 2>&1; then
  V237N=$(grep -c "^PASS:" v237-e2e.log || true)
  PASSED=$((PASSED+V237N))
  echo "PASS: v2.3.7 e2e 检查 $V237N 项全过"
else
  FAILED=$((FAILED+1))
  echo "FAIL: v2.3.7 e2e 检查失败（见 v237-e2e.log）"
  cat v237-e2e.log
fi
grep -q "type: url-test" config-rule.yaml && echo "PASS: rule 配置含 url-test 自动选择组" && PASSED=$((PASSED+1))
grep -q "external-controller: 127.0.0.1:9090" config-rule.yaml && echo "PASS: rule 配置开了外部控制端口" && PASSED=$((PASSED+1))

# ---- 2. 起 xray（VLESS 入站 10086，出口走 egress）----
./bin/xray -c xray-egress-run.json > xray-v2.log 2>&1 &
XRAY_PID=$!
for _ in $(seq 1 20); do
  (echo > /dev/tcp/127.0.0.1/10086) 2>/dev/null && break
  sleep 0.5
done
check "xray 10086 端口已监听" bash -c '(echo > /dev/tcp/127.0.0.1/10086) 2>/dev/null'

# ---- 3. 起 mihomo（rule 模式）----
./bin/mihomo -d home-v2 -f config-rule.yaml > mihomo-v2.log 2>&1 &
MIHOMO_PID=$!
for _ in $(seq 1 20); do
  (echo > /dev/tcp/127.0.0.1/7890) 2>/dev/null && break
  sleep 0.5
done
check "mihomo mixed-port 7890 已监听" bash -c '(echo > /dev/tcp/127.0.0.1/7890) 2>/dev/null'
for _ in $(seq 1 20); do
  (echo > /dev/tcp/127.0.0.1/9090) 2>/dev/null && break
  sleep 0.5
done
check "mihomo 外部控制 9090 已监听" bash -c '(echo > /dev/tcp/127.0.0.1/9090) 2>/dev/null'

# ---- 4. 走代理上网 ----
CODE=$(curl -s --max-time 25 --proxy http://127.0.0.1:7890 -o /dev/null -w "%{http_code}" https://example.com 2>/dev/null || true)
[ "$CODE" = "200" ] && echo "PASS: 经 VLESS 代理访问 example.com 返回 200" && PASSED=$((PASSED+1)) || { echo "FAIL: 经代理访问 example.com 返回 $CODE"; FAILED=$((FAILED+1)); }

# ---- 5. 外部控制接口：延迟查询与策略组 ----
DELAY_JSON=$(curl -s --max-time 20 "http://127.0.0.1:9090/proxies/%E6%9C%AC%E5%9C%B0%E6%B5%8B%E8%AF%95-VLESS/delay?url=https://www.gstatic.com/generate_204&timeout=5000" || echo "")
echo "delay response: $DELAY_JSON"
DELAY_MS=$(echo "$DELAY_JSON" | grep -oE '"delay": *[0-9]+' | grep -oE '[0-9]+' || echo 0)
if [ -n "$DELAY_MS" ] && [ "$DELAY_MS" -gt 0 ]; then
  echo "PASS: 延迟接口返回 ${DELAY_MS}ms" && PASSED=$((PASSED+1))
else
  echo "FAIL: 延迟接口未返回有效毫秒数" && FAILED=$((FAILED+1))
fi
PROXIES_JSON=$(curl -s --max-time 10 http://127.0.0.1:9090/proxies || echo "")
echo "$PROXIES_JSON" | grep -q "自动选择" && echo "PASS: /proxies 里有自动选择组" && PASSED=$((PASSED+1)) || { echo "FAIL: /proxies 里没有自动选择组"; FAILED=$((FAILED+1)); }
echo "$PROXIES_JSON" | grep -q "URLTest" && echo "PASS: 自动选择组类型是 URLTest" && PASSED=$((PASSED+1)) || { echo "FAIL: 自动选择组类型不是 URLTest"; FAILED=$((FAILED+1)); }
MODE_JSON=$(curl -s --max-time 10 http://127.0.0.1:9090/configs || echo "")
echo "$MODE_JSON" | grep -q '"mode":"rule"' && echo "PASS: /configs 显示 rule 模式" && PASSED=$((PASSED+1)) || { echo "FAIL: /configs 未显示 rule 模式"; FAILED=$((FAILED+1)); }

# ---- 5b. VMess 连通性：/delay 走 VMess 节点 + 强制切到 VMess 再上网 ----
VMESS_DELAY=$(curl -s --max-time 20 "http://127.0.0.1:9090/proxies/%E6%9C%AC%E5%9C%B0%E6%B5%8B%E8%AF%95-VMess/delay?url=https://www.gstatic.com/generate_204&timeout=5000" || echo "")
echo "vmess delay response: $VMESS_DELAY"
VMESS_MS=$(echo "$VMESS_DELAY" | grep -oE '"delay": *[0-9]+' | grep -oE '[0-9]+' || echo 0)
if [ -n "$VMESS_MS" ] && [ "$VMESS_MS" -gt 0 ]; then
  echo "PASS: VMess 节点延迟接口返回 ${VMESS_MS}ms" && PASSED=$((PASSED+1))
else
  echo "FAIL: VMess 节点延迟接口未返回有效毫秒数"; FAILED=$((FAILED+1))
fi
# 强制自动选择组切到 VMess，走一遍真实流量，再切回 VLESS
curl -s --max-time 10 -X PUT http://127.0.0.1:9090/proxies/%E8%87%AA%E5%8A%A8%E9%80%89%E6%8B%A9 -H 'Content-Type: application/json' -d '{"name":"本地测试-VMess"}' > /dev/null
sleep 1
CODE_VM=$(curl -s --max-time 25 --proxy http://127.0.0.1:7890 -o /dev/null -w "%{http_code}" https://example.com 2>/dev/null || true)
if [ "$CODE_VM" = "200" ]; then
  echo "PASS: 强制切到 VMess 后访问 example.com 返回 200（流量走了 VMess）" && PASSED=$((PASSED+1))
else
  echo "FAIL: 强制切到 VMess 后访问 example.com 返回 $CODE_VM"; FAILED=$((FAILED+1))
fi
curl -s --max-time 10 -X PUT http://127.0.0.1:9090/proxies/%E8%87%AA%E5%8A%A8%E9%80%89%E6%8B%A9 -H 'Content-Type: application/json' -d '{"name":"本地测试-VLESS"}' > /dev/null

# ---- 5c. AnyTLS（只做配置级验证：没有真实服务器，不测连通）----
echo "$PROXIES_JSON" | grep -q "本地测试-AnyTLS" && echo "PASS: /proxies 里有 AnyTLS 节点" && PASSED=$((PASSED+1)) || { echo "FAIL: /proxies 里没有 AnyTLS 节点"; FAILED=$((FAILED+1)); }
grep -q "anytls" config-rule.yaml && echo "PASS: 生成的配置含 anytls 类型" && PASSED=$((PASSED+1)) || { echo "FAIL: 生成的配置缺 anytls"; FAILED=$((FAILED+1)); }
grep -q "vmess" config-rule.yaml && echo "PASS: 生成的配置含 vmess 类型" && PASSED=$((PASSED+1)) || { echo "FAIL: 生成的配置缺 vmess"; FAILED=$((FAILED+1)); }

# ---- 6. 反向验证：停掉 xray，代理必须不通 ----
kill "$XRAY_PID" 2>/dev/null || true
XRAY_PID=""
sleep 1
CODE2=$(curl -s --max-time 15 --proxy http://127.0.0.1:7890 -o /dev/null -w "%{http_code}" https://example.com 2>/dev/null || true)
[ "$CODE2" = "000" ] && echo "PASS: 停掉 xray 后代理返回 000（流量确实走了 VLESS，不是直连）" && PASSED=$((PASSED+1)) || { echo "FAIL: 停掉 xray 后代理仍返回 $CODE2"; FAILED=$((FAILED+1)); }

# ---- 7. global / direct 模式能正常启动 ----
kill "$MIHOMO_PID" 2>/dev/null || true
MIHOMO_PID=""
sleep 1
./bin/mihomo -d home-v2 -f config-global.yaml > mihomo-global.log 2>&1 &
MIHOMO_PID=$!
for _ in $(seq 1 20); do (echo > /dev/tcp/127.0.0.1/9090) 2>/dev/null && break; sleep 0.5; done
MG=$(curl -s --max-time 10 http://127.0.0.1:9090/configs || echo "")
echo "$MG" | grep -q '"mode":"global"' && echo "PASS: global 模式启动，/configs 显示 global" && PASSED=$((PASSED+1)) || { echo "FAIL: global 模式未生效"; FAILED=$((FAILED+1)); }
kill "$MIHOMO_PID" 2>/dev/null || true
MIHOMO_PID=""
sleep 1
./bin/mihomo -d home-v2 -f config-direct.yaml > mihomo-direct.log 2>&1 &
MIHOMO_PID=$!
for _ in $(seq 1 20); do (echo > /dev/tcp/127.0.0.1/9090) 2>/dev/null && break; sleep 0.5; done
MD=$(curl -s --max-time 10 http://127.0.0.1:9090/configs || echo "")
echo "$MD" | grep -q '"mode":"direct"' && echo "PASS: direct 模式启动，/configs 显示 direct" && PASSED=$((PASSED+1)) || { echo "FAIL: direct 模式未生效"; FAILED=$((FAILED+1)); }

# ---- 8. 分流规则验证（geo 完整规则，靠 xray access log 区分路径）----
# 先停掉前面段落的旧 xray/mihomo（端口 10086/7890/9090 要让给带 access log 的新实例）
kill "$XRAY_PID" 2>/dev/null || true
kill "$MIHOMO_PID" 2>/dev/null || true
XRAY_PID=""; MIHOMO_PID=""
sleep 1
# 重启 xray：这次带 access log；再起 mihomo（rule + geo 数据库已就绪）
python3 -c "
import json
cfg = json.load(open('xray-egress-run.json'))
cfg['log'] = {'loglevel': 'warning', 'access': '$PWD/xray-access.log'}
json.dump(cfg, open('xray-access-run.json', 'w'))
"
./bin/xray -c xray-access-run.json > xray-access-v2.log 2>&1 &
XRAY_PID=$!
for _ in $(seq 1 20); do (echo > /dev/tcp/127.0.0.1/10086) 2>/dev/null && break; sleep 0.5; done
rm -rf home-geo && mkdir -p home-geo
cp ../../app/assets/geosite.dat ../../app/assets/geoip.metadb home-geo/
java -cp "$E2E_CP" com.jcclash.GenTestConfig "$UUID" config-rule-geo.yaml rule geo > gen-rule-geo.log
grep -q "GEOSITE,CN,DIRECT" config-rule-geo.yaml && echo "PASS: geo 规则配置含 GEOSITE,CN,DIRECT" && PASSED=$((PASSED+1)) || { echo "FAIL: geo 配置缺 GEOSITE,CN"; FAILED=$((FAILED+1)); }
grep -q "GEOSITE,CATEGORY-ADS-ALL,REJECT" config-rule-geo.yaml && echo "PASS: geo 规则配置含广告拦截" && PASSED=$((PASSED+1)) || { echo "FAIL: geo 配置缺广告拦截"; FAILED=$((FAILED+1)); }
grep -q "GEOIP,CN,DIRECT,no-resolve" config-rule-geo.yaml && echo "PASS: geo 规则配置含 GEOIP,CN,DIRECT" && PASSED=$((PASSED+1)) || { echo "FAIL: geo 配置缺 GEOIP,CN"; FAILED=$((FAILED+1)); }
./bin/mihomo -d home-geo -f config-rule-geo.yaml > mihomo-geo.log 2>&1 &
MIHOMO_PID=$!
for _ in $(seq 1 20); do (echo > /dev/tcp/127.0.0.1/7890) 2>/dev/null && break; sleep 0.5; done
for _ in $(seq 1 20); do (echo > /dev/tcp/127.0.0.1/9090) 2>/dev/null && break; sleep 0.5; done
: > xray-access.log
CODE_EX=$(curl -s --max-time 25 --proxy http://127.0.0.1:7890 -o /dev/null -w "%{http_code}" https://example.com 2>/dev/null || true)
if [ "$CODE_EX" = "200" ] && grep -q "example.com" xray-access.log; then
  echo "PASS: 国外域名 example.com 走代理（200 且进了 xray 日志）" && PASSED=$((PASSED+1))
else
  echo "FAIL: example.com 未走代理（code=$CODE_EX）" && FAILED=$((FAILED+1))
fi
CODE_BD=$(curl -s --max-time 25 --proxy http://127.0.0.1:7890 -o /dev/null -w "%{http_code}" https://www.baidu.com 2>/dev/null || true)
if [ "$CODE_BD" = "200" ] && ! grep -q "baidu.com" xray-access.log; then
  echo "PASS: 国内域名 baidu.com 直连（200 且没进 xray 日志）" && PASSED=$((PASSED+1))
else
  echo "FAIL: baidu.com 未直连（code=$CODE_BD）" && FAILED=$((FAILED+1))
fi
CODE_AD=$(curl -s --max-time 20 --proxy http://127.0.0.1:7890 -o /dev/null -w "%{http_code}" https://googleads.g.doubleclick.net/ 2>/dev/null || true)
if [ "$CODE_AD" = "000" ] && ! grep -q "doubleclick" xray-access.log; then
  echo "PASS: 广告域名 doubleclick 被拦截（000 且没进 xray 日志）" && PASSED=$((PASSED+1))
else
  echo "FAIL: 广告域名未被拦截（code=$CODE_AD）" && FAILED=$((FAILED+1))
fi
CODE_IP=$(curl -s --max-time 20 --proxy http://127.0.0.1:7890 -o /dev/null -w "%{http_code}" http://223.5.5.5/ 2>/dev/null || true)
if [ "$CODE_IP" = "404" ] && ! grep -q "223.5.5.5" xray-access.log; then
  echo "PASS: 国内 IP 223.5.5.5 直连（404 且没进 xray 日志）" && PASSED=$((PASSED+1))
else
  echo "FAIL: 国内 IP 未直连（code=$CODE_IP）" && FAILED=$((FAILED+1))
fi

# ---- 8b. 广告拦截关掉：配置里没有拦截规则，广告域名改走代理 ----
java -cp "$E2E_CP" com.jcclash.GenTestConfig "$UUID" config-rule-noads.yaml rule geo noads > gen-rule-noads.log
if grep -q "CATEGORY-ADS-ALL" config-rule-noads.yaml; then
  echo "FAIL: 关广告后配置里还有广告拦截规则"; FAILED=$((FAILED+1))
else
  echo "PASS: 关广告后配置里没有广告拦截规则"; PASSED=$((PASSED+1))
fi
grep -q "GEOSITE,CN,DIRECT" config-rule-noads.yaml && echo "PASS: 关广告后配置仍有 GEOSITE,CN,DIRECT" && PASSED=$((PASSED+1)) || { echo "FAIL: 关广告后配置缺 GEOSITE,CN"; FAILED=$((FAILED+1)); }
kill "$MIHOMO_PID" 2>/dev/null || true
MIHOMO_PID=""
sleep 1
./bin/mihomo -d home-geo -f config-rule-noads.yaml > mihomo-noads.log 2>&1 &
MIHOMO_PID=$!
for _ in $(seq 1 20); do (echo > /dev/tcp/127.0.0.1/7890) 2>/dev/null && break; sleep 0.5; done
for _ in $(seq 1 20); do (echo > /dev/tcp/127.0.0.1/9090) 2>/dev/null && break; sleep 0.5; done
: > xray-access.log
CODE_AD2=$(curl -s --max-time 20 --proxy http://127.0.0.1:7890 -o /dev/null -w "%{http_code}" https://googleads.g.doubleclick.net/ 2>/dev/null || true)
if [ "$CODE_AD2" != "000" ] && grep -q "doubleclick" xray-access.log; then
  echo "PASS: 广告拦截关掉后 doubleclick 走代理（$CODE_AD2 且进了 xray 日志）" && PASSED=$((PASSED+1))
else
  echo "FAIL: 广告拦截关掉后 doubleclick 未走代理（code=$CODE_AD2）" && FAILED=$((FAILED+1))
fi

# ---- 9. 诊断与出口用的地址（curl 走测试代理，等价验证）----
CODE_G=$(curl -s --max-time 20 --proxy http://127.0.0.1:7890 -o /dev/null -w "%{http_code}" https://www.google.com/generate_204 2>/dev/null || true)
[ "$CODE_G" = "204" ] && echo "PASS: 诊断目标 Google generate_204 经代理返回 204" && PASSED=$((PASSED+1)) || { echo "FAIL: Google generate_204 返回 $CODE_G"; FAILED=$((FAILED+1)); }
CODE_GH=$(curl -s --max-time 20 --proxy http://127.0.0.1:7890 -o /dev/null -w "%{http_code}" https://github.com 2>/dev/null || true)
[ "$CODE_GH" = "200" ] && echo "PASS: 诊断目标 GitHub 经代理返回 200" && PASSED=$((PASSED+1)) || { echo "FAIL: GitHub 返回 $CODE_GH"; FAILED=$((FAILED+1)); }
IPINFO=$(curl -s --max-time 20 --proxy http://127.0.0.1:7890 https://ipinfo.io/json 2>/dev/null || echo "")
echo "$IPINFO" | grep -q '"country"' && echo "PASS: 出口查询 ipinfo.io 经代理返回国家字段" && PASSED=$((PASSED+1)) || { echo "FAIL: ipinfo.io 未返回国家字段"; FAILED=$((FAILED+1)); }
CODE_DL=$(curl -s --max-time 30 --proxy http://127.0.0.1:7890 -o /dev/null -w "%{http_code}" "https://speed.cloudflare.com/__down?bytes=1000000" 2>/dev/null || true)
[ "$CODE_DL" = "200" ] && echo "PASS: 下载测速地址经代理返回 200" && PASSED=$((PASSED+1)) || { echo "FAIL: 下载测速地址返回 $CODE_DL"; FAILED=$((FAILED+1)); }
NFLIX_CODE=$(curl -s --max-time 20 --proxy http://127.0.0.1:7890 -o /dev/null -w "%{http_code}" https://www.netflix.com/title/80018499 2>/dev/null || true)
echo "INFO: 流媒体 Netflix 经代理返回 HTTP $NFLIX_CODE（只记录，不判定解锁状态随出口 IP 而定）"

# ---- 10. 连接记录：/connections 快照 + WebSocket 流 ----
# 用 httpbin.org/delay/10 保持一条 10 秒的长连接（Cloudflare __down 端点对
# 100MB 以上的下载直接回 403，大文件下载留不住连接；delay/10 是 httpbin
# 允许的最大延迟）。轮询快照最多 12 秒，直到连接出现为止。
curl -s --max-time 30 --proxy http://127.0.0.1:7890 -o /dev/null "https://httpbin.org/delay/10" &
DL_PID=$!
FOUND_DL=0
for _ in $(seq 1 12); do
  CONN_JSON=$(curl -s --max-time 10 http://127.0.0.1:9090/connections || echo "")
  if echo "$CONN_JSON" | grep -q "httpbin.org"; then FOUND_DL=1; break; fi
  sleep 1
done
echo "$CONN_JSON" | grep -q '"connections"' && echo "PASS: /connections 快照返回 connections 字段" && PASSED=$((PASSED+1)) || { echo "FAIL: /connections 快照无 connections 字段"; FAILED=$((FAILED+1)); }
[ "$FOUND_DL" = "1" ] && echo "PASS: 快照里有正在进行的 httpbin.org 连接" && PASSED=$((PASSED+1)) || { echo "FAIL: 快照里没有 httpbin.org 连接"; FAILED=$((FAILED+1)); }
echo "$CONN_JSON" | grep -q '"rule":"Match"' && echo "PASS: 快照里连接的规则是 Match" && PASSED=$((PASSED+1)) || { echo "FAIL: 快照里连接的规则不是 Match"; FAILED=$((FAILED+1)); }
if python3 ws-connections.py 2 15; then
  echo "PASS: /connections WebSocket 流返回合法快照" && PASSED=$((PASSED+1))
else
  echo "FAIL: /connections WebSocket 流异常" && FAILED=$((FAILED+1))
fi
kill "$DL_PID" 2>/dev/null || true

# ---- 11. 保底规则：无数据库目录也能启动，rule 模式照常跑 ----
kill "$MIHOMO_PID" 2>/dev/null || true
MIHOMO_PID=""
kill "$XRAY_PID" 2>/dev/null || true
XRAY_PID=""
sleep 1
rm -rf home-nogeo && mkdir -p home-nogeo
./bin/mihomo -d home-nogeo -f config-rule.yaml > mihomo-nogeo.log 2>&1 &
MIHOMO_PID=$!
for _ in $(seq 1 20); do (echo > /dev/tcp/127.0.0.1/9090) 2>/dev/null && break; sleep 0.5; done
MN=$(curl -s --max-time 10 http://127.0.0.1:9090/configs || echo "")
echo "$MN" | grep -q '"mode":"rule"' && echo "PASS: 无数据库时保底配置启动，/configs 显示 rule" && PASSED=$((PASSED+1)) || { echo "FAIL: 保底配置未启动"; FAILED=$((FAILED+1)); }
kill "$MIHOMO_PID" 2>/dev/null || true
MIHOMO_PID=""
sleep 1
# 负控制（信息性，不计 FAIL）：完整规则配置放在无数据库目录下，看核心是启动还是拒绝
rm -rf home-nogeo2 && mkdir -p home-nogeo2
./bin/mihomo -d home-nogeo2 -f config-rule-geo.yaml > mihomo-nogeo2.log 2>&1 &
MIHOMO_PID=$!
sleep 3
if (echo > /dev/tcp/127.0.0.1/9090) 2>/dev/null; then
  echo "INFO: 完整规则配置在无数据库目录下：核心照常启动（mihomo 懒加载数据库）"
else
  echo "INFO: 完整规则配置在无数据库目录下：核心启动失败（需数据库才起得来）"
fi
kill "$MIHOMO_PID" 2>/dev/null || true
MIHOMO_PID=""

# ---- 11. v2.3.4：自建策略组（fallback）+ 自定义 DoH DNS ----
kill "$MIHOMO_PID" 2>/dev/null || true
MIHOMO_PID=""
sleep 1
java -cp "$E2E_CP" com.jcclash.GenTestConfig "$UUID" config-groups.yaml rule nogeo "" groups > gen-groups.log
grep -q "备用组" config-groups.yaml && echo "PASS: 自建策略组配置含备用组" && PASSED=$((PASSED+1)) || { echo "FAIL: 配置缺备用组"; FAILED=$((FAILED+1)); }
grep -q "type: fallback" config-groups.yaml && echo "PASS: 备用组类型是 fallback" && PASSED=$((PASSED+1)) || { echo "FAIL: 备用组类型不是 fallback"; FAILED=$((FAILED+1)); }
grep -q "https://dns.example.com/dns-query" config-groups.yaml && echo "PASS: 配置含自定义 DoH DNS" && PASSED=$((PASSED+1)) || { echo "FAIL: 配置缺自定义 DoH DNS"; FAILED=$((FAILED+1)); }
rm -rf home-groups && mkdir -p home-groups
./bin/mihomo -d home-groups -f config-groups.yaml > mihomo-groups.log 2>&1 &
MIHOMO_PID=$!
for _ in $(seq 1 20); do (echo > /dev/tcp/127.0.0.1/9090) 2>/dev/null && break; sleep 0.5; done
PG_JSON=$(curl -s --max-time 10 http://127.0.0.1:9090/proxies 2>/dev/null || echo "")
echo "$PG_JSON" | grep -q "备用组" && echo "PASS: /proxies 里有备用组" && PASSED=$((PASSED+1)) || { echo "FAIL: /proxies 里没有备用组"; FAILED=$((FAILED+1)); }
echo "$PG_JSON" | grep -q "Fallback" && echo "PASS: 备用组类型是 Fallback" && PASSED=$((PASSED+1)) || { echo "FAIL: 备用组类型不是 Fallback"; FAILED=$((FAILED+1)); }

# ---- 12. v2.3.4 追加：智能配置（网站规则 + 链式 dialer-proxy + 专属 DoH）----
kill "$MIHOMO_PID" 2>/dev/null || true
MIHOMO_PID=""
sleep 1
java -cp "$E2E_CP" com.jcclash.GenTestConfig "$UUID" config-smart.yaml rule nogeo "" smart > gen-smart.log
grep -q "DOMAIN-SUFFIX,example.com,本地测试-VLESS" config-smart.yaml && echo "PASS: 智能配置含网站规则" && PASSED=$((PASSED+1)) || { echo "FAIL: 智能配置缺网站规则"; FAILED=$((FAILED+1)); }
grep -q "dialer-proxy" config-smart.yaml && echo "PASS: 智能配置含链式 dialer-proxy" && PASSED=$((PASSED+1)) || { echo "FAIL: 智能配置缺 dialer-proxy"; FAILED=$((FAILED+1)); }
grep -q "https://dns.cloudflare.com/dns-query" config-smart.yaml && echo "PASS: 智能配置含专属 DoH" && PASSED=$((PASSED+1)) || { echo "FAIL: 智能配置缺专属 DoH"; FAILED=$((FAILED+1)); }
rm -rf home-smart && mkdir -p home-smart
./bin/mihomo -d home-smart -f config-smart.yaml > mihomo-smart.log 2>&1 &
MIHOMO_PID=$!
for _ in $(seq 1 20); do (echo > /dev/tcp/127.0.0.1/9090) 2>/dev/null && break; sleep 0.5; done
SM_JSON=$(curl -s --max-time 10 http://127.0.0.1:9090/proxies 2>/dev/null || echo "")
echo "$SM_JSON" | grep -q "本地测试-VLESS" && echo "PASS: 智能配置启动后 /proxies 里有 VLESS 节点" && PASSED=$((PASSED+1)) || { echo "FAIL: 智能配置启动后 /proxies 里没有 VLESS 节点"; FAILED=$((FAILED+1)); }
SM_MODE=$(curl -s --max-time 10 http://127.0.0.1:9090/configs 2>/dev/null || echo "")
echo "$SM_MODE" | grep -q '"mode":"rule"' && echo "PASS: 智能配置启动后 /configs 显示 rule" && PASSED=$((PASSED+1)) || { echo "FAIL: 智能配置启动后 /configs 不是 rule"; FAILED=$((FAILED+1)); }

echo "E2E: $PASSED 通过，$FAILED 失败"
[ "$FAILED" = "0" ]
