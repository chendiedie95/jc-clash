#!/bin/bash
# 应用内自动更新 e2e 测试（独立脚本：模拟的 JCGo GitHub release 服务器）。
# 用法：./test-app-update.sh
# 依赖：/tmp/jcclash-linux（先跑 ./build.sh 或直接 go build 出 Linux 版），
#       testdata/mock-app-release-server.py。
# 注意：替换流程（PowerShell 助手）只在 Windows 上跑，Linux 上只验检查、下载、验哈希
# 与“仅支持 Windows”的明确报错；真机替换流程未验证。
set -u
export PATH=/home/hatch/workspace/go/bin:/home/hatch/go/bin:$PATH # 与 build.sh 一致：优先用 ~/workspace/go/bin/go 1.27.5，系统 PATH 里的 go 是 trimmed 旧版（无 GOROOT）
cd "$(dirname "$0")"
PASS=0; FAIL=0
ok() { if [ "$1" = 0 ]; then echo "PASS: $2"; PASS=$((PASS+1)); else echo "FAIL: $2"; FAIL=$((FAIL+1)); fi; }
chk() { echo "$1" | grep -q "$2"; ok $? "$3"; }

export HOME=/tmp/mctest-home3
rm -rf /tmp/mctest-home3
mkdir -p /tmp/mctest-home3
pkill -f "/tmp/jcclash-linux" 2>/dev/null
# 注意：不要 pkill -f "test-app-update"，它会匹配到脚本自身进程把自己杀掉。
pkill -f "mock-app-release-server" 2>/dev/null
sleep 1

APP_BIN=/tmp/jcclash-linux
[ -x "$APP_BIN" ] || { echo "先构建 Linux 版：cd app && go build -o /tmp/jcclash-linux ."; exit 1; }
UI=http://127.0.0.1:18080

# 模拟发布服务器（18091）：最新版 v9.9.9，好包
echo "v9.9.9 good" > /tmp/mock-app-release-scenario.txt
python3 testdata/mock-app-release-server.py >/tmp/mock-app-release.log 2>&1 &
MOCK_PID=$!
sleep 1

# 启动应用（发布接口指向模拟服务器）
JCCLASH_APP_REPO=http://127.0.0.1:18091 $APP_BIN >/tmp/mctest-app-au.log 2>&1 &
APP_PID=$!
for i in $(seq 1 30); do curl -s --max-time 2 $UI/api/status >/dev/null 2>&1 && break; sleep 0.5; done

# 0. 静态检查：走 302 跳转拿 tag，不走 GitHub API；验 .sha256
grep -q "releases/latest" app/appupdate.go; ok $? "检查走 /releases/latest 跳转"
grep -q "JCGO.exe.sha256" app/appupdate.go; ok $? "下载后对照 JCGO.exe.sha256 验哈希"
grep -q "ErrUseLastResponse" app/appupdate.go; ok $? "拿 302 的 Location，不跟随跳转"
! grep -q "api.github.com" app/appupdate.go; ok $? "应用更新不走 GitHub API（不限流）"
grep -q "release-assets.githubusercontent.com" app/features.go; ok $? "白名单里有 release-assets.githubusercontent.com（发布文件下载跳转用）"
grep -q "Wait-Process" app/appupdate.go; ok $? "更新助手等旧进程退出"
grep -q "HasExited" app/appupdate.go; ok $? "更新助手验证新版还活着"
grep -q "回滚" app/appupdate.go; ok $? "更新助手失败能回滚旧版"

# 0b. --version：只打印版本号就退出（v2.3.7 更新器靠它验下载的安装包）
V=$("$APP_BIN" --version 2>/dev/null); [ "$V" = "v2.9.0" ]; ok $? "--version 输出 v2.9.0"

# 1. 启动时自动检查：等 8 秒，状态里应已有最新版 v9.9.9（只提醒，不自动下载）
sleep 8
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"app_version":"v2.9.0"' "当前应用版本是 v2.9.0"
chk "$S" '"app_update_latest":"v9.9.9"' "启动时自动检查到最新版 v9.9.9"
chk "$S" '"app_update_available":true' "启动时检查出有更新"

# 2. 手动检查新版
R=$(curl -s --max-time 10 $UI/api/app-update)
chk "$R" '"ok":true' "手动检查新版 ok"
chk "$R" '"latest":"v9.9.9"' "最新版是 v9.9.9"
chk "$R" '"current":"v2.9.0"' "当前版是 v2.9.0"
chk "$R" '"update_available":true' "v9.9.9 比 v2.9.0 新，有更新"

# 3. 下载更新（好包）：应成功，待安装文件存在且哈希对得上
R=$(curl -s --max-time 60 -X POST $UI/api/app-update -H 'Content-Type: application/json' -d '{"action":"download"}')
chk "$R" '"ok":true' "下载更新 v9.9.9 ok"
chk "$R" '"version":"v9.9.9"' "下载后版本是 v9.9.9"
chk "$R" '点一下安装' "下载成功后提示“点一下安装”（v2.3.7 兜底文案）"
chk "$R" 'releases/tag/v9.9.9' "下载成功后返回 GitHub release 页链接（用当前 tag，不写死版本）"
R=$(curl -s --max-time 5 $UI/api/app-update/progress)
chk "$R" '点一下安装' "下载进度里也有“点一下安装”提示"
PEND=/tmp/mctest-home3/.config/jcclash/update/JCGO.exe.new
[ -f "$PEND" ]; ok $? "待安装文件 JCGO.exe.new 已保存"
WANT=$(curl -s --max-time 10 http://127.0.0.1:18091/releases/download/v9.9.9/JCGO.exe.sha256 | awk '{print $1}')
GOT=$(sha256sum "$PEND" | awk '{print $1}')
[ -n "$WANT" ] && [ "$WANT" = "$GOT" ]; ok $? "待安装文件哈希与 .sha256 一致"
grep -q '"version":"v9.9.9"' /tmp/mctest-home3/.config/jcclash/update/pending.json; ok $? "待安装记录 pending.json 里是 v9.9.9"

# 4. Linux 上点应用替换：应明确报错“仅支持 Windows”，不静默失败
R=$(curl -s --max-time 10 -X POST $UI/api/app-update -H 'Content-Type: application/json' -d '{"action":"apply"}')
chk "$R" '"ok":false' "Linux 上应用替换应失败"
echo "$R" | grep -q "Windows"; ok $? "失败提示说明仅支持 Windows"
kill -0 $APP_PID 2>/dev/null; ok $? "Linux 上拒绝替换后程序还在跑（没退出）"

# 5. 已经是最新版：模拟服务器改报 v2.9.0，不应再有更新
echo "v2.9.0 same" > /tmp/mock-app-release-scenario.txt
R=$(curl -s --max-time 10 $UI/api/app-update)
chk "$R" '"update_available":false' "报 v2.9.0 后再检查无更新"

# 6. 坏包：模拟服务器改报 v9.9.10（.sha256 是错的），下载应失败，不留待安装文件
rm -rf /tmp/mctest-home3/.config/jcclash/update
echo "v9.9.10 bad" > /tmp/mock-app-release-scenario.txt
R=$(curl -s --max-time 10 $UI/api/app-update)
chk "$R" '"update_available":true' "v9.9.10 比 v2.9.0 新，有更新"
R=$(curl -s --max-time 60 -X POST $UI/api/app-update -H 'Content-Type: application/json' -d '{"action":"download"}')
chk "$R" '"ok":false' "坏包下载应失败"
echo "$R" | grep -q "哈希"; ok $? "坏包失败提示里提到哈希"
[ ! -f "$PEND" ]; ok $? "坏包失败后不留待安装文件"

# 6b. 版本号对不上的包（v2.3.7 新逻辑）：哈希对得上，但 exe 里嵌的是旧版
# v9.9.8，下载应失败、提示版本号，不留待安装文件
rm -rf /tmp/mctest-home3/.config/jcclash/update
echo "v9.9.11 wrongversion" > /tmp/mock-app-release-scenario.txt
R=$(curl -s --max-time 10 $UI/api/app-update)
chk "$R" '"update_available":true' "v9.9.11 比 v2.9.0 新，有更新"
R=$(curl -s --max-time 60 -X POST $UI/api/app-update -H 'Content-Type: application/json' -d '{"action":"download"}')
chk "$R" '"ok":false' "版本号对不上的包下载应失败"
echo "$R" | grep -q "版本号"; ok $? "版本号对不上的失败提示里提到版本号"
echo "$R" | grep -q "v9.9.8"; ok $? "失败提示里写明安装包里的旧版本号 v9.9.8"
[ ! -f "$PEND" ]; ok $? "版本号对不上的包失败后不留待安装文件"

# 6c. .sha256 解析失败（v2.3.7 新逻辑）：单个源解析失败不再直接取消，
# 而是记原因试下一个源；单源模拟器只有一个源，全部试过才取消，报错里应写
# “已试过全部下载源”，而不是旧的直接取消
rm -rf /tmp/mctest-home3/.config/jcclash/update
echo "v9.9.12 badsha" > /tmp/mock-app-release-scenario.txt
R=$(curl -s --max-time 10 $UI/api/app-update)
chk "$R" '"update_available":true' "v9.9.12 比 v2.9.0 新，有更新"
R=$(curl -s --max-time 60 -X POST $UI/api/app-update -H 'Content-Type: application/json' -d '{"action":"download"}')
chk "$R" '"ok":false' ".sha256 解析失败时下载应失败"
echo "$R" | grep -q "已试过全部下载源"; ok $? ".sha256 解析失败不再直接取消，而是试过全部源才取消"
echo "$R" | grep -q "解析失败"; ok $? "失败提示里写明 .sha256 解析失败的原因"
[ ! -f "$PEND" ]; ok $? ".sha256 解析失败后不留待安装文件"

# 7. Go 单测：版本号比较、tag 解析、.sha256 解析、助手脚本内容
# 注意：/tmp 只有 512M，Go 编译临时目录与构建缓存都改到 home 分区，
# 免得写满报错（GOCACHE 默认在 $HOME/.cache 下，而本脚本把 HOME 改到 /tmp）。
cd app
export PATH=/home/hatch/workspace/go/bin:/home/hatch/go/bin:$PATH GOPATH=/home/hatch/go CGO_ENABLED=0 # 优先用 ~/workspace/go/bin/go 1.27.5（/home/hatch/go/bin/go 是 trimmed 旧版，无 GOROOT）
mkdir -p /home/hatch/tmp/gotest /home/hatch/tmp/gocache
GOTMPDIR=/home/hatch/tmp/gotest GOCACHE=/home/hatch/tmp/gocache go test . > /tmp/gotest.log 2>&1; ok $? "Go 单测全过"
tail -3 /tmp/gotest.log
cd ..

# 清理
curl -s --max-time 5 -X POST $UI/api/quit >/dev/null
for i in $(seq 1 5); do sleep 1; kill -0 $APP_PID 2>/dev/null || break; done
kill $MOCK_PID 2>/dev/null
echo "=============================="
echo "PASS=$PASS FAIL=$FAIL"
[ $FAIL -eq 0 ] && echo "全部通过" || echo "有失败项，见上"
exit $FAIL
