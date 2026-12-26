#!/bin/bash
# 核心自动更新 e2e 测试（独立脚本：要单独的应用实例 + 模拟发布服务器）。
# 用法：./test-core-update.sh
# 依赖：/tmp/jcclash-linux（先跑 ./build.sh 或直接 go build 出 Linux 版），
#       testdata/mock-release-server.py，测试夹具（内层 mihomo + 目标站 + 订阅站）。
# 覆盖：302 跳转查最新版、多源回落（GitHub Pages → jian.loc.cc → GitHub 官方
# → Vercel；镜像源先下哈希文件、再下包并对照哈希，GitHub 官方源下载两次比对哈希）、
# 坏包回滚、全部源失败报错。
set -u
cd "$(dirname "$0")"
PASS=0; FAIL=0
ok() { if [ "$1" = 0 ]; then echo "PASS: $2"; PASS=$((PASS+1)); else echo "FAIL: $2"; FAIL=$((FAIL+1)); fi; }
chk() { echo "$1" | grep -q "$2"; ok $? "$3"; }

export HOME=/tmp/mctest-home2
rm -rf /tmp/mctest-home2 /tmp/mctest-server2 /tmp/mctest-www2 /tmp/mctest-sub2
mkdir -p /tmp/mctest-home2 /tmp/mctest-server2 /tmp/mctest-www2 /tmp/mctest-sub2
pkill -f "/tmp/jcclash-linux" 2>/dev/null
# 注意：不要 pkill -f "test-core-update"，它会匹配到脚本自身进程把自己杀掉（2026-12-21 实测两次自杀）。
pkill -f "mihomo -d /tmp/mctest-home2" 2>/dev/null
pkill -f "mihomo-linux -d /tmp/mctest-server2" 2>/dev/null
pkill -f "http.server 1808" 2>/dev/null
pkill -f "mock-release-server" 2>/dev/null
sleep 1

APP_BIN=/tmp/jcclash-linux
[ -x "$APP_BIN" ] || { echo "先构建 Linux 版：cd app && go build -o /tmp/jcclash-linux ."; exit 1; }
UI=http://127.0.0.1:18080

# 0. 静态检查：版本检查走 302 跳转、不走 GitHub API；下载走多源回落；没有双下载兜底
grep -q "releases/latest" app/features2.go; ok $? "版本检查走 /releases/latest 跳转"
grep -q "ErrUseLastResponse" app/features2.go; ok $? "拿 302 的 Location，不跟随跳转"
! grep -q "api.github.com" app/features2.go; ok $? "核心更新不走 GitHub API（不限流）"
grep -q "coreDownloadSources" app/features2.go; ok $? "核心下载走多源回落 coreDownloadSources"
grep -q "GitHub Pages" app/features2.go; ok $? "源列表里有 GitHub Pages"
grep -q "jian.loc.cc" app/features2.go; ok $? "源列表里有 jian.loc.cc"
! grep -q "checksums.txt" app/features2.go; ok $? "GitHub 源不用 checksums.txt（v1.19.36 的 release 里没有）"
grep -q "两次下载" app/features2.go; ok $? "GitHub 官方源走下载两次比对哈希"
! grep -q "fetchLatestRelease" app/features2.go; ok $? "旧的 API 版 fetchLatestRelease 已删掉"

# 夹具：内层 mihomo socks5（18081）+ 目标站（18082）+ 订阅站（18083）
# 注意：不要在 proxies 里声明一个叫 DIRECT 的节点，mihomo 会报 duplicate name 直接 fatal 退出
# （2026-12-21 实测：内层核心起不来导致两条“流量仍通”失败）。直接引用内置 DIRECT。
cat > /tmp/mctest-server2/config.yaml <<'EOF'
mixed-port: 18081
allow-lan: true
mode: global
log-level: warning
proxy-groups:
  - name: GLOBAL
    type: select
    proxies: [DIRECT]
EOF
cp app/core/mihomo-linux /tmp/mctest-server2/mihomo-linux 2>/dev/null || true
/home/hatch/workspace/mini-clash-windows/app/core/mihomo-linux -d /tmp/mctest-server2 >/tmp/mctest-server2.log 2>&1 &
SRV_PID=$!
echo "hello-from-target" > /tmp/mctest-www2/test.txt
python3 -m http.server 18082 --bind 127.0.0.1 --directory /tmp/mctest-www2 >/tmp/mctest-www2.log 2>&1 &
WWW_PID=$!
cat > /tmp/mctest-sub2/sub.yaml <<'EOF'
proxies:
  - {name: 测试节点-A, type: socks5, server: 127.0.0.1, port: 18081}
  - {name: 测试节点-B, type: socks5, server: 127.0.0.1, port: 19999}
EOF
python3 -m http.server 18083 --bind 127.0.0.1 --directory /tmp/mctest-sub2 >/tmp/mctest-sub2.log 2>&1 &
SUB_PID=$!
sleep 1

# 模拟发布服务器（18090）：/releases/latest 返回 302 跳转；四个下载源各走各的路径
echo "v9.9.9 good" > /tmp/mock-release-scenario.txt
python3 testdata/mock-release-server.py >/tmp/mock-release.log 2>&1 &
MOCK_PID=$!
sleep 1

# 启动应用（发布接口与四个下载源都指向模拟服务器）
JCCLASH_DELAY_URL=http://127.0.0.1:18082/test.txt JCCLASH_MIHOMO_API=http://127.0.0.1:18090/releases/latest JCCLASH_CORE_PAGES=http://127.0.0.1:18090/pages JCCLASH_CORE_JIAN=http://127.0.0.1:18090/jian JCCLASH_CORE_GITHUB=http://127.0.0.1:18090 JCCLASH_CORE_VERCEL=http://127.0.0.1:18090/vercel $APP_BIN >/tmp/mctest-app-cu.log 2>&1 &
APP_PID=$!
for i in $(seq 1 30); do curl -s --max-time 2 $UI/api/status >/dev/null 2>&1 && break; sleep 0.5; done

# 导入订阅并开启
R=$(curl -s --max-time 10 -X POST $UI/api/subscription -H 'Content-Type: application/json' -d '{"url":"http://127.0.0.1:18083/sub.yaml"}')
chk "$R" '"ok":true' "导入订阅 ok"
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"running":true' "导入后自动开启"
chk "$S" '"core_version":"v1.19.36"' "更新前核心版本是 v1.19.36"

# 检查新版：模拟服务器报 v9.9.9（302 跳转拿到的 tag）
R=$(curl -s --max-time 10 $UI/api/core-update)
chk "$R" '"ok":true' "检查新版 ok"
chk "$R" '"latest":"v9.9.9"' "最新版是 v9.9.9"
chk "$R" '"update_available":true' "v9.9.9 比 v1.19.36 新，有更新"

# 下载更新（好包）：应成功，版本变 v9.9.9，核心仍能跑
R=$(curl -s --max-time 180 -X POST $UI/api/core-update -H 'Content-Type: application/json' -d '{"action":"download"}')
chk "$R" '"ok":true' "下载更新 v9.9.9 ok"
chk "$R" '"version":"v9.9.9"' "更新后版本是 v9.9.9"
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"core_version":"v9.9.9"' "状态里核心版本已是 v9.9.9"
chk "$S" '"running":true' "更新后代理仍在运行"
OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -x http://127.0.0.1:7890 http://127.0.0.1:18082/test.txt)
[ "$OUT" = "hello-from-target" ]; ok $? "更新后流量仍通"
[ -f /tmp/mctest-home2/.config/jcclash/core/version.json ]; ok $? "版本存档 version.json 已写入"
grep -q '"version":"v9.9.9"' /tmp/mctest-home2/.config/jcclash/core/version.json; ok $? "版本存档里是 v9.9.9"
# 再检查一次：已经是最新，不应再有更新
R=$(curl -s --max-time 10 $UI/api/core-update)
chk "$R" '"update_available":false' "更新到 v9.9.9 后再检查无更新"

# 回落场景 1：首源（GitHub Pages）哈希对不上，进下一源（jian.loc.cc）成功
printf '%s\n' "v9.9.10 badsha" "jian good" > /tmp/mock-release-scenario.txt
R=$(curl -s --max-time 10 $UI/api/core-update)
chk "$R" '"update_available":true' "v9.9.10 比 v9.9.9 新，有更新"
R=$(curl -s --max-time 180 -X POST $UI/api/core-update -H 'Content-Type: application/json' -d '{"action":"download"}')
chk "$R" '"ok":true' "首源哈希对不上时回落到 jian.loc.cc 成功"
chk "$R" '"version":"v9.9.10"' "回落后版本是 v9.9.10"
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"core_version":"v9.9.10"' "回落后状态里核心版本已是 v9.9.10"
chk "$S" '"running":true' "回落后代理仍在运行"
OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -x http://127.0.0.1:7890 http://127.0.0.1:18082/test.txt)
[ "$OUT" = "hello-from-target" ]; ok $? "回落后流量仍通"

# 回落场景 2：Pages 与 jian.loc.cc 都 404，GitHub 官方源下载两次比对一致、成功
#（release 里没有 checksums 文件，官方源只能这么验真）
printf '%s\n' "v9.9.11 404" "github good" "vercel 404" > /tmp/mock-release-scenario.txt
R=$(curl -s --max-time 10 $UI/api/core-update)
chk "$R" '"update_available":true' "v9.9.11 比 v9.9.10 新，有更新"
R=$(curl -s --max-time 180 -X POST $UI/api/core-update -H 'Content-Type: application/json' -d '{"action":"download"}')
chk "$R" '"ok":true' "GitHub 官方源下载两次比对一致、成功"
chk "$R" '"version":"v9.9.11"' "回落后版本是 v9.9.11"
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"core_version":"v9.9.11"' "回落后状态里核心版本已是 v9.9.11"
chk "$S" '"running":true' "回落后代理仍在运行"
OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -x http://127.0.0.1:7890 http://127.0.0.1:18082/test.txt)
[ "$OUT" = "hello-from-target" ]; ok $? "回落后流量仍通"

# 回落场景 3：Pages 与 jian.loc.cc 都 404、GitHub 官方源两次下载对不上，
# 进最后一源（Vercel）成功（官方源失败时回落到镜像成功）
printf '%s\n' "v9.9.12 404" "github flaky" "vercel good" > /tmp/mock-release-scenario.txt
R=$(curl -s --max-time 10 $UI/api/core-update)
chk "$R" '"update_available":true' "v9.9.12 比 v9.9.11 新，有更新"
R=$(curl -s --max-time 180 -X POST $UI/api/core-update -H 'Content-Type: application/json' -d '{"action":"download"}')
chk "$R" '"ok":true' "GitHub 官方源两次下载对不上时回落到 Vercel 成功"
chk "$R" '"version":"v9.9.12"' "回落后版本是 v9.9.12"
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"core_version":"v9.9.12"' "回落后状态里核心版本已是 v9.9.12"
chk "$S" '"running":true' "回落后代理仍在运行"
OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -x http://127.0.0.1:7890 http://127.0.0.1:18082/test.txt)
[ "$OUT" = "hello-from-target" ]; ok $? "回落后流量仍通"

# 坏包回滚：模拟服务器改报 v9.9.13（坏包），下载应失败并回滚旧版
echo "v9.9.13 bad" > /tmp/mock-release-scenario.txt
R=$(curl -s --max-time 10 $UI/api/core-update)
chk "$R" '"update_available":true' "v9.9.13 比 v9.9.12 新，有更新"
R=$(curl -s --max-time 180 -X POST $UI/api/core-update -H 'Content-Type: application/json' -d '{"action":"download"}')
chk "$R" '"ok":false' "坏包更新应失败"
echo "$R" | grep -q "回滚"; ok $? "坏包失败提示里提到回滚"
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"core_version":"v9.9.12"' "回滚后版本仍是 v9.9.12"
chk "$S" '"running":true' "回滚后代理仍在运行"
OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -x http://127.0.0.1:7890 http://127.0.0.1:18082/test.txt)
[ "$OUT" = "hello-from-target" ]; ok $? "回滚后流量仍通"

# 全部源失败：模拟服务器改报 v9.9.14（全源 404），下载应明确报错、列出各源原因
echo "v9.9.14 404" > /tmp/mock-release-scenario.txt
R=$(curl -s --max-time 10 $UI/api/core-update)
chk "$R" '"update_available":true' "v9.9.14 比 v9.9.12 新，有更新"
R=$(curl -s --max-time 180 -X POST $UI/api/core-update -H 'Content-Type: application/json' -d '{"action":"download"}')
chk "$R" '"ok":false' "全部源失败时下载应失败"
echo "$R" | grep -q "已试过全部下载源"; ok $? "全部失败提示里写明已试过全部下载源"
echo "$R" | grep -q "GitHub Pages"; ok $? "全部失败提示里有 GitHub Pages 的原因"
echo "$R" | grep -q "jian.loc.cc"; ok $? "全部失败提示里有 jian.loc.cc 的原因"
echo "$R" | grep -q "Vercel"; ok $? "全部失败提示里有 Vercel 的原因"
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"core_version":"v9.9.12"' "全部失败后版本仍是 v9.9.12"
chk "$S" '"running":true' "全部失败后代理仍在运行"
OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -x http://127.0.0.1:7890 http://127.0.0.1:18082/test.txt)
[ "$OUT" = "hello-from-target" ]; ok $? "全部失败后流量仍通"

# 清理
curl -s --max-time 5 -X POST $UI/api/quit >/dev/null
for i in $(seq 1 5); do sleep 1; kill -0 $APP_PID 2>/dev/null || break; done
kill $WWW_PID $SRV_PID $SUB_PID $MOCK_PID 2>/dev/null
echo "=============================="
echo "PASS=$PASS FAIL=$FAIL"
[ $FAIL -eq 0 ] && echo "全部通过" || echo "有失败项，见上"
exit $FAIL
