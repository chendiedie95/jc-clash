#!/bin/bash
# JCGo v2.3.7 Linux 端到端测试（不用用户任何真实订阅）
# 覆盖：订阅导入（YAML/URI 列表/base64）、节点切换、开关代理、流量统计、
# 模式切换、延迟测试、自动选择、自动更新设置、TUN 配置切换、退出
set -u
export HOME=/tmp/mctest-home
# v2.3.7：完整版地理库后台下载默认启动 60 秒后跑——整轮 e2e 要 3 分多钟，
# 不压住的话 33f 的 lite 断言会在下载完成后翻车（variant 变成 full）。
# 压到 3600 秒，本轮不触发；完整版下载改由下面 33f2 手动触发验证。
export JCCLASH_GEO_FULL_SECONDS=3600
ROOT="$(cd "$(dirname "$0")" && pwd)"
rm -rf /tmp/mctest-home /tmp/mctest-server /tmp/mctest-www /tmp/mctest-sub
mkdir -p /tmp/mctest-home /tmp/mctest-server /tmp/mctest-www /tmp/mctest-sub
cd /tmp/mctest-server

PASS=0; FAIL=0
ok()  { if [ "$1" = 0 ]; then echo "PASS: $2"; PASS=$((PASS+1)); else echo "FAIL: $2"; FAIL=$((FAIL+1)); fi }
chk() { echo "$1" | grep -q "$2"; ok $? "$3"; }

APP_BIN=/tmp/jcclash-linux
# 等核心/界面端口释放（旧应用退出后核心可能还要一点时间才放端口，不等就漂端口）
wait_ports_free() {
  for i in $(seq 1 20); do
    if ! ss -tln 2>/dev/null | grep -qE ":(7890|9090|18080) "; then return 0; fi
    sleep 0.5
  done
  return 1
}
# 等界面能响应（重启后核心启动要时间，固定 sleep 容易抢跑）
wait_ui() {
  for i in $(seq 1 30); do
    curl -s --max-time 2 $UI/api/status >/dev/null 2>&1 && return 0
    sleep 0.5
  done
  return 1
}
[ -x $APP_BIN ] || { echo "测试程序不存在，请先跑 build.sh"; exit 1; }
CONF=/tmp/mctest-home/.config/jcclash/core/config.yaml
APPLOG=/tmp/mctest-home/.config/jcclash/app.log
CORELOG=/tmp/mctest-home/.config/jcclash/core/core.log

# 0. 清理上次残留的测试进程（避免端口被占、mixed-port 漂走）
pkill -f "/tmp/jcclash-linux" 2>/dev/null
pkill -f "mihomo -d /tmp/mctest-home" 2>/dev/null
pkill -f "mihomo-linux -d /tmp/mctest-server" 2>/dev/null
pkill -f "http.server 1808" 2>/dev/null
sleep 1

# 1. 目标 HTTP 服务（被代理访问的终点）
echo "hello-from-target" > /tmp/mctest-www/test.txt
# iperf3 e2e：把 Linux 版 iperf3（二进制与 app/iperf3.go 里钉的 Linux 哈希一致）
# 放到本机 www 目录，供应用按需下载验证；iperf3 服务端跑在 5201。
cp /home/hatch/workspace/iperf3-build/linuxbuild/src/iperf3 /tmp/mctest-www/iperf3
chmod +x /tmp/mctest-www/iperf3
python3 -m http.server 18082 --bind 127.0.0.1 --directory /tmp/mctest-www >/tmp/mctest-www.log 2>&1 &
WWW_PID=$!
/home/hatch/workspace/iperf3-build/linuxbuild/src/iperf3 -s -p 5201 -D --logfile /tmp/mctest-iperf3.log
sleep 1

# 2. 测试出口：mihomo 当 SOCKS5/HTTP 入口服务器（mixed-port 18081，直连出站）
cat > /tmp/mctest-server/config.yaml <<'EOF'
mixed-port: 18081
allow-lan: true
mode: global
log-level: warning
proxy-groups:
  - name: GLOBAL
    type: select
    proxies: [DIRECT]
EOF
/home/hatch/workspace/mini-clash-windows/app/core/mihomo-linux -d /tmp/mctest-server >/tmp/mctest-server.log 2>&1 &
SRV_PID=$!
sleep 2

# 3. 测试订阅 YAML：5 个有效节点（socks5 ×2 + TT + VMess + AnyTLS）+ 1 个未知协议 + 1 个没名字的节点（后两个应被跳过）
cat > /tmp/mctest-sub/sub.yaml <<'EOF'
proxies:
  - name: 测试节点-A
    type: socks5
    server: 127.0.0.1
    port: 18081
  - name: 测试节点-B
    type: socks5
    server: 127.0.0.1
    port: 19999
  - name: 测试节点-TT
    type: trusttunnel
    server: 127.0.0.1
    port: 18081
    username: testuser
    password: testpass
    sni: sni.test.local
    udp: true
  - name: 测试节点-VMess
    type: vmess
    server: 127.0.0.1
    port: 18081
    uuid: 11111111-2222-3333-4444-555555555555
    alterId: 0
    cipher: auto
    network: tcp
  - name: 测试节点-AnyTLS
    type: anytls
    server: 127.0.0.1
    port: 18081
    password: testpass
    sni: sni.test.local
  - name: 测试节点-未知协议
    type: unknown-proto
    server: 127.0.0.1
    port: 18081
  - type: socks5
    server: 127.0.0.1
    port: 18081
EOF
# 4. URI 链接列表订阅：1 个有效 + 3 行坏的（应被跳过）
cat > /tmp/mctest-sub/sub-uri.txt <<'EOF'
socks5://127.0.0.1:18081#测试节点-URI
not-a-valid-line
ss://!!!invalid-base64!!!#坏节点
vmess://aGVsbG8=#坏节点2
EOF
# 5. base64 编码的 URI 列表
python3 -c "import base64; print(base64.b64encode(open('/tmp/mctest-sub/sub-uri.txt','rb').read()).decode())" > /tmp/mctest-sub/sub-uri-b64.txt
python3 -m http.server 18083 --bind 127.0.0.1 --directory /tmp/mctest-sub >/tmp/mctest-sub.log 2>&1 &
SUB_PID=$!
sleep 1

# 6. 启动 JCGo（Linux 测试版，延迟测试走本地目标站；iperf3 从本机 www 下）
JCCLASH_DELAY_URL=http://127.0.0.1:18082/test.txt JCCLASH_IPERF3_URL=http://127.0.0.1:18082 $APP_BIN >/tmp/mctest-app.log 2>&1 &
APP_PID=$!
UI=http://127.0.0.1:18080
wait_ui || echo "WARN: 界面 15 秒还没就绪"

# 7. 初始状态：无订阅、未开启
S=$(curl -s --max-time 5 $UI/api/status)
echo "$S" | grep -q '"running":false'; ok $? "初始状态 running=false"
echo "$S" | grep -q '"hasSub":false'; ok $? "初始状态 hasSub=false"
# 7a. 地理库默认是包里内置的精简版（v2.3.7）：这里断言才准——后面 30k
# 会手动从 GitHub 更新完整版，variant 翻成 full；后台下载已被
# JCCLASH_GEO_FULL_SECONDS=3600 压住，本轮不触发
R=$(curl -s --max-time 5 $UI/api/geodata)
chk "$R" '"variant":"lite"' "地理数据库默认是内置精简版"
chk "$R" '"geosite_bytes":207592' "精简版 geosite 大小 207592 字节"

# 8. 导入 YAML 订阅：5 个有效节点，坏节点被跳过
R=$(curl -s --max-time 10 -X POST $UI/api/subscription -H 'Content-Type: application/json' -d '{"url":"http://127.0.0.1:18083/sub.yaml"}')
chk "$R" '"ok":true' "导入 YAML 订阅 ok"
chk "$R" '"count":5' "导入 YAML 订阅 5 个节点（坏节点已跳过）"
sleep 1
grep -q "跳过 2 个无法识别的节点" $APPLOG; ok $? "日志记了跳过 2 个坏节点"

# 8a. 读真实 mixed-port（7890 被占时程序会自动漂到别的端口，测试不能写死）
MIXPORT=$(grep "^mixed-port:" $CONF | awk '{print $2}')
[ -n "$MIXPORT" ]; ok $? "读到 mixed-port=$MIXPORT"
PROXY="http://127.0.0.1:$MIXPORT"

# 9. 导入后应自动开启
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"running":true' "导入后自动开启"
chk "$S" '"nodeCount":5' "节点数 5"

# 10. 节点列表含自动选择组
P=$(curl -s --max-time 5 $UI/api/proxies)
chk "$P" '测试节点-A' "节点列表含 A"
chk "$P" '测试节点-B' "节点列表含 B"
chk "$P" '测试节点-TT' "节点列表含 TT 节点"
chk "$P" '测试节点-VMess' "节点列表含 VMess 节点"
chk "$P" '测试节点-AnyTLS' "节点列表含 AnyTLS 节点"
chk "$P" '"测试节点-TT":"TT"' "节点类型含 TT 徽章"
chk "$P" '"测试节点-VMess":"VMess"' "节点类型含 VMess 徽章"
chk "$P" '"测试节点-AnyTLS":"AnyTLS"' "节点类型含 AnyTLS 徽章"
chk "$P" '自动选择' "节点列表含自动选择组"

# 11. 流量走通：经 $MIXPORT 混合端口访问本地目标站
OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -x $PROXY http://127.0.0.1:18082/test.txt)
[ "$OUT" = "hello-from-target" ]; ok $? "经代理访问目标站通（$OUT）"

# 12. 流量统计有数字
sleep 2
S=$(curl -s --max-time 5 $UI/api/status)
echo "$S" | grep -q '"down":"0 B"'; [ $? -ne 0 ]; ok $? "下行流量 > 0"

# 13. 导入 URI 链接列表订阅：1 个有效节点
R=$(curl -s --max-time 10 -X POST $UI/api/subscription -H 'Content-Type: application/json' -d '{"url":"http://127.0.0.1:18083/sub-uri.txt"}')
chk "$R" '"ok":true' "导入 URI 列表订阅 ok"
chk "$R" '"count":1' "URI 列表解析出 1 个节点（3 行坏的已跳过）"
OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -x $PROXY http://127.0.0.1:18082/test.txt)
[ "$OUT" = "hello-from-target" ]; ok $? "URI 节点流量走通"

# 14. 导入 base64 编码的 URI 列表
R=$(curl -s --max-time 10 -X POST $UI/api/subscription -H 'Content-Type: application/json' -d '{"url":"http://127.0.0.1:18083/sub-uri-b64.txt"}')
chk "$R" '"ok":true' "导入 base64 URI 列表 ok"
chk "$R" '"count":1' "base64 URI 列表解析出 1 个节点"

# 15. 重新导入 YAML 订阅，恢复 5 个节点
R=$(curl -s --max-time 10 -X POST $UI/api/subscription -H 'Content-Type: application/json' -d '{"url":"http://127.0.0.1:18083/sub.yaml"}')
chk "$R" '"count":5' "重新导入 YAML 恢复 5 个节点"

# 16. 切换节点到 B
R=$(curl -s --max-time 5 -X POST $UI/api/select -H 'Content-Type: application/json' -d '{"name":"测试节点-B"}')
chk "$R" '"ok":true' "切换节点到 B ok"
P=$(curl -s --max-time 5 $UI/api/proxies)
chk "$P" '"current":"测试节点-B"' "当前节点变为 B"

# 17. 切回 A，流量仍通
curl -s --max-time 5 -X POST $UI/api/select -H 'Content-Type: application/json' -d '{"name":"测试节点-A"}' >/dev/null
OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -x $PROXY http://127.0.0.1:18082/test.txt)
[ "$OUT" = "hello-from-target" ]; ok $? "切回 A 后流量仍通"

# 18. 模式切换：全局 -> 直连 -> 规则（切换会重写配置并重启核心，约 1-2 秒）
R=$(curl -s --max-time 15 -X POST $UI/api/mode -H 'Content-Type: application/json' -d '{"mode":"global"}')
chk "$R" '"ok":true' "切全局模式 ok"
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"mode":"global"' "状态显示全局模式"
grep -q "GEOSITE" $CONF; [ $? -ne 0 ]; ok $? "全局模式下配置里没有 GEOSITE 规则（地理库不加载）"
[ ! -f "$HOME/.config/jcclash/core/geosite.dat" ]; ok $? "全局模式下地理库文件已删掉"
OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -x $PROXY http://127.0.0.1:18082/test.txt)
[ "$OUT" = "hello-from-target" ]; ok $? "全局模式下流量仍通"
R=$(curl -s --max-time 15 -X POST $UI/api/mode -H 'Content-Type: application/json' -d '{"mode":"direct"}')
chk "$R" '"ok":true' "切直连模式 ok"
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"mode":"direct"' "状态显示直连模式"
R=$(curl -s --max-time 5 -X POST $UI/api/mode -H 'Content-Type: application/json' -d '{"mode":"badmode"}')
chk "$R" '"ok":false' "非法模式被拒绝"
R=$(curl -s --max-time 15 -X POST $UI/api/mode -H 'Content-Type: application/json' -d '{"mode":"rule"}')
chk "$R" '"ok":true' "切回规则模式 ok"
python3 -c "
t = open('$CONF').read().splitlines()
pos = {}
for i, l in enumerate(t):
    if 'GEOSITE,PRIVATE' in l: pos['private'] = i
    if 'GEOSITE,category-ads-all' in l: pos['ads'] = i
    if 'GEOSITE,CN' in l: pos['cn'] = i
    if 'GEOIP,CN' in l: pos['geoip'] = i
    if 'MATCH,' in l: pos['match'] = i
import sys
sys.exit(0 if pos.get('private', 999) < pos.get('ads', 999) < pos.get('cn', 999) < pos.get('geoip', 999) < pos.get('match', 999) else 1)
"; ok $? "切回规则模式后配置里五条规则按顺序回来（地理库重写）"

# 19. 测延迟：A 通（小毫秒数），B 断（-1）
D=$(curl -s --max-time 15 $UI/api/delay)
echo "$D" | python3 -c "import json,sys; d=json.load(sys.stdin); ok=d['delays'].get('测试节点-A',-1)>=0 and d['delays'].get('测试节点-B',0)==-1 and d.get('methods',{}).get('测试节点-A')=='TCP' and d.get('reasons',{}).get('测试节点-B','')!='' and 'TCP' in d.get('reasons',{}).get('测试节点-B','') and 'CONNECT' in d.get('reasons',{}).get('测试节点-B',''); sys.exit(0 if ok else 1)"; ok $? "延迟测试：A 有延迟（TCP，自动 TCP 优先）、B 超时且原因写清 TCP+CONNECT（$D）"

# 20. 自动选择：切到自动选择组，流量仍通（url-test 应选通的 A）
R=$(curl -s --max-time 5 -X POST $UI/api/select -H 'Content-Type: application/json' -d '{"name":"自动选择"}')
chk "$R" '"ok":true' "切到自动选择 ok"
sleep 2
P=$(curl -s --max-time 5 $UI/api/proxies)
chk "$P" '"current":"自动选择"' "当前节点变为自动选择"
OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -x $PROXY http://127.0.0.1:18082/test.txt)
[ "$OUT" = "hello-from-target" ]; ok $? "自动选择模式下流量仍通"
curl -s --max-time 5 -X POST $UI/api/select -H 'Content-Type: application/json' -d '{"name":"测试节点-A"}' >/dev/null

# 21. 自动更新设置：保存、读取、非法值拒绝
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"auto_update_hours":6,"update_on_start":true}')
chk "$R" '"ok":true' "保存自动更新设置 ok"
S=$(curl -s --max-time 5 $UI/api/settings)
chk "$S" '"auto_update_hours":6' "设置读回：6 小时"
chk "$S" '"update_on_start":true' "设置读回：启动时更新开"
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"auto_update_hours":5,"update_on_start":false}')
chk "$R" '"ok":false' "非法间隔 5 小时被拒绝"

# 22. TUN 配置切换（核心先停，只验 config.yaml 里的 tun 段）
curl -s --max-time 5 -X POST $UI/api/power -H 'Content-Type: application/json' -d '{"on":false}' >/dev/null
sleep 1
R=$(curl -s --max-time 5 -X POST $UI/api/tun -H 'Content-Type: application/json' -d '{"on":true}')
chk "$R" '"ok":true' "TUN 开关打开 ok"
grep -A8 "^tun:" $CONF | grep -q "enable: true"; ok $? "config.yaml 里 tun.enable=true"
grep -A8 "^tun:" $CONF | grep -q "stack: system"; ok $? "config.yaml 里 tun.stack=system"
grep -A8 "^tun:" $CONF | grep -q "auto-route: true"; ok $? "config.yaml 里 tun.auto-route=true"
grep -A8 "^tun:" $CONF | grep -q "auto-detect-interface: true"; ok $? "config.yaml 里 tun.auto-detect-interface=true"
R=$(curl -s --max-time 5 -X POST $UI/api/tun -H 'Content-Type: application/json' -d '{"on":false}')
chk "$R" '"ok":true' "TUN 开关关闭 ok"
grep -A8 "^tun:" $CONF | grep -q "enable: false"; ok $? "config.yaml 里 tun.enable=false"

# 23. TUN 实际启动：开 TUN 再启动核心，看沙箱里能不能起来
# （沙箱没有 CAP_NET_ADMIN，mihomo 建不出虚拟网卡——预期走自动回退分支：
#  开机返回 ok:true + warning，TUN 自动关掉、代理切回系统代理模式继续跑）
PROXY_SET_BEFORE=$(grep -c "已设置系统代理" $APPLOG)
curl -s --max-time 5 -X POST $UI/api/tun -H 'Content-Type: application/json' -d '{"on":true}' >/dev/null
R=$(curl -s --max-time 15 -X POST $UI/api/power -H 'Content-Type: application/json' -d '{"on":true}')
if echo "$R" | grep -q '"warning"'; then
  echo "TUN 在沙箱里启动失败，已自动回退（$R）"
  chk "$R" 'TUN' "回退提示提到了 TUN"
  chk "$R" '"ok":true' "回退后开机仍返回 ok"
  grep -q "Start TUN listening error" $CORELOG; ok $? "核心日志记了 TUN 创建失败"
  grep -q "TUN 模式启动失败，自动切回系统代理模式" $APPLOG; ok $? "应用日志记了自动回退"
  S=$(curl -s --max-time 5 $UI/api/status)
  chk "$S" '"tun":false' "回退后状态显示 TUN 已关闭"
  chk "$S" '"running":true' "回退后代理仍在运行"
  OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -x $PROXY http://127.0.0.1:18082/test.txt)
  [ "$OUT" = "hello-from-target" ]; ok $? "回退到系统代理模式后流量仍通"
  grep -q "已设置系统代理" $APPLOG; ok $? "回退后设置了系统代理"
  curl -s --max-time 5 -X POST $UI/api/power -H 'Content-Type: application/json' -d '{"on":false}' >/dev/null
  sleep 1
  echo "TUN 沙箱实测：启动失败（沙箱无权建网卡），自动回退已验证"
elif echo "$R" | grep -q '"ok":true'; then
  echo "TUN 在沙箱里启动成功，继续验证"
  sleep 1
  grep -q "TUN 模式已开启，跳过系统代理设置" $APPLOG; ok $? "TUN 开启时日志记了跳过系统代理"
  PROXY_SET_AFTER=$(grep -c "已设置系统代理" $APPLOG)
  [ "$PROXY_SET_AFTER" = "$PROXY_SET_BEFORE" ]; ok $? "TUN 开启时没有再设置系统代理"
  OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -x $PROXY http://127.0.0.1:18082/test.txt)
  [ "$OUT" = "hello-from-target" ]; ok $? "TUN 模式下经 $MIXPORT 流量仍通"
  ip -d link show type tun >/dev/null 2>&1 && [ -n "$(ip -d link show type tun)" ]; ok $? "TUN 虚拟网卡已创建"
  S=$(curl -s --max-time 5 $UI/api/status)
  chk "$S" '"tun":true' "状态显示 TUN 已开启"
  curl -s --max-time 5 -X POST $UI/api/power -H 'Content-Type: application/json' -d '{"on":false}' >/dev/null
  sleep 1
  # 清理 TUN 可能留下的路由/网卡，避免影响沙箱网络
  ip link del Meta 2>/dev/null
  ip route del 0.0.0.0/1 2>/dev/null
  ip route del 128.0.0.0/1 2>/dev/null
  echo "TUN 沙箱实测：成功"
else
  echo "TUN 在沙箱里启动既没成功也没回退（$R）"
  ok 1 "TUN 启动失败应自动回退"
  curl -s --max-time 5 -X POST $UI/api/tun -H 'Content-Type: application/json' -d '{"on":false}' >/dev/null
  curl -s --max-time 5 -X POST $UI/api/power -H 'Content-Type: application/json' -d '{"on":false}' >/dev/null
  sleep 1
fi

# 24. wintun.dll 是合法的 PE 文件，且已嵌进 Windows exe（单文件，不再单独发布）
python3 -c "
import struct,sys,os
src='/home/hatch/workspace/mini-clash-windows/app/wintun/wintun.dll'
w=open(src,'rb').read()
assert len(w)>100000, '太小'
assert w[:2]==b'MZ', '不是 MZ'
pe=struct.unpack('<I',w[0x3c:0x40])[0]
assert w[pe:pe+4]==b'PE\0\0', '不是 PE'
assert struct.unpack('<H',w[pe+4:pe+6])[0]==0x8664, '不是 x86-64'
exe_path='/home/hatch/workspace/mini-clash-windows/JCClash-noupx.exe'
if not os.path.exists(exe_path):
    exe_path='/home/hatch/workspace/mini-clash-windows/JCGO.exe'
exe=open(exe_path,'rb').read()
assert exe.find(w[:4096])>=0, 'exe 里找不到内嵌的 wintun.dll'
print('wintun.dll PE 检查通过，%d 字节，已嵌进 Windows exe' % len(w))
"; ok $? "wintun.dll 是合法 x86-64 PE 文件且已嵌进 Windows exe"
! grep -q "cp wintun/wintun.dll" "$ROOT/build.sh"; ok $? "build.sh 不再单独发布 wintun.dll"
python3 -c "
d=open('/home/hatch/workspace/mini-clash-windows/JCClash-noupx.exe','rb').read() if __import__('os').path.exists('/home/hatch/workspace/mini-clash-windows/JCClash-noupx.exe') else open('/home/hatch/workspace/mini-clash-windows/JCGO.exe','rb').read()
assert d.count(b'asInvoker')>0, 'manifest 不是 asInvoker'
assert d.count(b'requireAdministrator')==0, 'manifest 被改成每次启动都提权了'
print('manifest 仍是 asInvoker，没有 requireAdministrator')
"; ok $? "Windows exe manifest 仍是 asInvoker（平时不提权）"

# 25. 关闭代理：$MIXPORT 不再接受连接
curl -s --max-time 5 -X POST $UI/api/power -H 'Content-Type: application/json' -d '{"on":false}' >/dev/null
sleep 1
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"running":false' "关闭后 running=false"
echo "关后 $MIXPORT 监听: $(ss -tlnp 2>/dev/null | grep $MIXPORT || echo 无)；残留 mihomo: $(ps aux | grep -v grep | grep -c mihomo)"
env NO_PROXY= no_proxy= curl -s --max-time 5 -x $PROXY http://127.0.0.1:18082/test.txt >/dev/null 2>&1
[ $? -ne 0 ]; ok $? "关闭后 $MIXPORT 拒绝连接"

# 26. 重新开启
R=$(curl -s --max-time 10 -X POST $UI/api/power -H 'Content-Type: application/json' -d '{"on":true}')
chk "$R" '"ok":true' "重新开启 ok"
OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -x $PROXY http://127.0.0.1:18082/test.txt)
[ "$OUT" = "hello-from-target" ]; ok $? "重开后流量恢复"

# 27. 更新订阅
R=$(curl -s --max-time 10 -X POST $UI/api/refresh)
chk "$R" '"ok":true' "更新订阅 ok"


# 27a. 分流规则：config.yaml 里五条规则按顺序
RULE_ORDER=$(python3 -c "
import re
t = open('$CONF').read()
lines = [l.strip() for l in t.splitlines() if l.strip().startswith('- ')]
want = ['GEOSITE,PRIVATE,DIRECT', 'GEOSITE,category-ads-all,REJECT', 'GEOSITE,CN,DIRECT', 'GEOIP,CN,DIRECT,no-resolve', 'MATCH,节点选择']
idx = [next((i for i,l in enumerate(lines) if w in l), -1) for w in want]
print('顺序下标:', idx)
import sys
sys.exit(0 if idx == sorted(idx) and all(i >= 0 for i in idx) else 1)
")
RC=$?
echo "$RULE_ORDER"; ok $RC "规则模式五条规则按顺序（PRIVATE→广告→CN→GEOIP→MATCH→节点选择）"

# 27b. mihomo -t 校验生成的配置能通过
/home/hatch/workspace/mini-clash-windows/app/core/mihomo-linux -t -d /tmp/mctest-home/.config/jcclash/core -f config.yaml >/dev/null 2>&1; ok $? "mihomo -t 校验当前配置通过"

# 27c. GEOIP 分流实测：选 A（活节点），国内 IP 直连、国外 IP 走代理
curl -s --max-time 5 -X POST $UI/api/select -H 'Content-Type: application/json' -d '{"name":"测试节点-A"}' >/dev/null
# 沙箱直连 223.5.5.5:80 偶发超时（裸 socket 复测 20 次丢 2 次，与 App 无关），重试一次
OUT="000"
for _try in 1 2; do OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -o /dev/null -w "%{http_code}" -x $PROXY http://223.5.5.5/ 2>/dev/null); [ "$OUT" = "404" ] && break; sleep 1; done
[ "$OUT" = "404" ]; ok $? "选 A 时阿里 DNS IP 223.5.5.5 直连回 404（GEOIP,CN,DIRECT）"
OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -o /dev/null -w "%{http_code}" -x $PROXY http://142.250.80.4/ 2>/dev/null)
[ "$OUT" = "301" ]; ok $? "选 A 时谷歌 IP 142.250.80.4 走代理回 301（MATCH→PROXY）"
# 选 B（死节点）时国内 IP 仍直连通、国外 IP 失败——证明直连不依赖节点
curl -s --max-time 5 -X POST $UI/api/select -H 'Content-Type: application/json' -d '{"name":"测试节点-B"}' >/dev/null
OUT="000"
for _try in 1 2; do OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -o /dev/null -w "%{http_code}" -x $PROXY http://223.5.5.5/ 2>/dev/null); [ "$OUT" = "404" ] && break; sleep 1; done
[ "$OUT" = "404" ]; ok $? "选死节点 B 时国内 IP 仍直连回 404"
CODE=$(env NO_PROXY= no_proxy= curl -s --max-time 8 -o /dev/null -w "%{http_code}" -x $PROXY http://142.250.80.4/ 2>/dev/null)
[ "$CODE" != "301" ]; ok $? "选死节点 B 时国外 IP 走代理失败（状态码 $CODE，不是 301）"
curl -s --max-time 5 -X POST $UI/api/select -H 'Content-Type: application/json' -d '{"name":"测试节点-A"}' >/dev/null

# 27d. 节点真活检测：A 通、B 不通
H=$(curl -s --max-time 90 $UI/api/health)
echo "$H" | python3 -c "
import json,sys
h = json.load(sys.stdin).get('health', {})
a = h.get('测试节点-A', {})
b = h.get('测试节点-B', {})
ok = a.get('alive') is True and a.get('delay', -1) >= 0 and a.get('fetch_ms', -1) >= 0 and 'jitter' in a and 'loss' in a
ok = ok and b.get('alive') is False and b.get('delay') == -1 and b.get('loss') == 3
sys.exit(0 if ok else 1)
"; ok $? "真活检测：A alive=true 且有延迟/真拉耗时/抖动/丢包字段，B alive=false、delay=-1、loss=3"

# 27e. 流量统计文件：traffic.json 里有代理转发和软件自身两组（落盘最多节流 30 秒，轮询等）
TRAFFIC_OK=0
for i in $(seq 1 18); do
  python3 -c "
import json,sys,datetime
d = json.load(open('/tmp/mctest-home/.config/jcclash/traffic.json'))
today = datetime.date.today().isoformat()
p = d.get('proxy', {}).get(today, {})
a = d.get('app', {}).get(today, {})
print('proxy 今天:', p, 'app 今天:', a)
sys.exit(0 if (p.get('down', 0) > 0) and (a.get('down', 0) > 0) else 1)
" && { TRAFFIC_OK=1; break; }
  sleep 2
done
[ "$TRAFFIC_OK" = 1 ]; ok $? "traffic.json 有今天条目：代理转发和软件自身下行都 > 0"
S=$(curl -s --max-time 5 $UI/api/status)
echo "$S" | python3 -c "import json,sys; s=json.load(sys.stdin); sys.exit(0 if s.get('today_down') not in (None, '0 B') and s.get('today_app_down') not in (None, '0 B') else 1)"; ok $? "状态里今日代理流量和今日自身流量都有数"

# 27f. 出口信息只断言结构（沙箱 DNS 被禁，查不到是预期的）
E=$(curl -s --max-time 30 $UI/api/egress)
echo "$E" | python3 -c "import json,sys; d=json.load(sys.stdin); e=d.get('egress', {}); sys.exit(0 if 'node' in e and 'ip' in e and 'country' in e and 'org' in e else 1)"; ok $? "出口信息返回结构完整（node/ip/country/org）"

# 27g. 一键诊断只断言结构（沙箱里域名检查都会因 DNS 被禁而失败，只看结构）
DG=$(curl -s --max-time 90 -X POST $UI/api/diag -H 'Content-Type: application/json' -d '{}')
echo "$DG" | python3 -c "
import json,sys
d = json.load(sys.stdin)
items = d.get('items', [])
ok = d.get('ok') is True and len(items) == 9 and all('name' in i and 'ok' in i and 'detail' in i for i in items)
sys.exit(0 if ok else 1)
"; ok $? "一键诊断返回 9 项，每项都有 name/ok/detail"

# 27h. 多订阅：导入第二条订阅，切换、聚合
cat > /tmp/mctest-sub/sub2.yaml <<'EOF'
proxies:
  - name: 测试节点-C
    type: socks5
    server: 127.0.0.1
    port: 18081
EOF
R=$(curl -s --max-time 10 -X POST $UI/api/subscription -H 'Content-Type: application/json' -d '{"url":"http://127.0.0.1:18083/sub2.yaml"}')
chk "$R" '"count":1' "导入第二条订阅：1 个节点 C"
SL=$(curl -s --max-time 5 $UI/api/subscriptions)
echo "$SL" | python3 -c "import json,sys; d=json.load(sys.stdin); sys.exit(0 if len(d.get('list', [])) == 4 else 1)"; ok $? "订阅列表里有 4 条订阅（前面 3 条 + sub2）"
R=$(curl -s --max-time 10 -X POST $UI/api/subscriptions -H 'Content-Type: application/json' -d '{"action":"switch","url":"http://127.0.0.1:18083/sub.yaml"}')
chk "$R" '"count":5' "切回第一条订阅：5 个节点"
R=$(curl -s --max-time 15 -X POST $UI/api/subscriptions -H 'Content-Type: application/json' -d '{"action":"aggregate"}')
chk "$R" '"count":7' "聚合：7 个节点（A、B、TT、VMess、AnyTLS、URI、C）"
echo "$R" | grep -q '"duplicates":1'; ok $? "聚合去重 1 个（URI 节点在两条订阅里重复）"
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"aggregated":true' "状态显示聚合模式"
chk "$S" '"nodeCount":7' "聚合后节点数 7"
R=$(curl -s --max-time 10 -X POST $UI/api/subscriptions -H 'Content-Type: application/json' -d '{"action":"switch","url":"http://127.0.0.1:18083/sub.yaml"}')
chk "$R" '"count":5' "聚合后切回单条订阅恢复 5 个节点"

# 27i. 自定义分流：加网站和程序规则，规则在 GEOSITE 前面，-t 通过
R=$(curl -s --max-time 10 -X POST $UI/api/custom-rules -H 'Content-Type: application/json' -d '{"action":"add","rule":{"kind":"site","value":"example.com","action":"DIRECT"}}')
chk "$R" '"ok":true' "加网站规则 example.com→DIRECT ok"
R=$(curl -s --max-time 10 -X POST $UI/api/custom-rules -H 'Content-Type: application/json' -d '{"action":"add","rule":{"kind":"app","value":"notepad.exe","action":"DIRECT"}}')
chk "$R" '"ok":true' "加程序规则 notepad.exe→DIRECT ok"
sleep 1
python3 -c "
t = open('$CONF').read().splitlines()
pos = {}
for i, l in enumerate(t):
    if 'DOMAIN-SUFFIX,example.com' in l: pos['site'] = i
    if 'PROCESS-NAME,notepad.exe' in l: pos['app'] = i
    if 'GEOSITE,PRIVATE' in l: pos['geo'] = i
import sys
sys.exit(0 if pos.get('site', 999) < pos.get('geo', 0) and pos.get('app', 999) < pos.get('geo', 0) else 1)
"; ok $? "自定义规则在 config.yaml 里排在 GEOSITE 前面"
/home/hatch/workspace/mini-clash-windows/app/core/mihomo-linux -t -d /tmp/mctest-home/.config/jcclash/core -f config.yaml >/dev/null 2>&1; ok $? "加了自定义规则后 mihomo -t 仍通过"
R=$(curl -s --max-time 10 -X POST $UI/api/custom-rules -H 'Content-Type: application/json' -d '{"action":"delete","index":0}')
chk "$R" '"ok":true' "删除第一条自定义规则 ok"
sleep 1
R=$(curl -s --max-time 10 -X POST $UI/api/custom-rules -H 'Content-Type: application/json' -d '{"action":"delete","index":0}')
chk "$R" '"ok":true' "删除第二条自定义规则 ok"
grep -q "example.com" $CONF; [ $? -ne 0 ]; ok $? "删完后配置里没有 example.com 了"

# 27j. 断网保护 + 看门狗：开保护、杀核心、等自动重启回来
R=$(curl -s --max-time 5 -X POST $UI/api/killswitch -H 'Content-Type: application/json' -d '{"on":true}')
chk "$R" '"ok":true' "断网保护开关打开 ok"
CORE_PID=$(pgrep -f "mihomo -d /tmp/mctest-home/.config/jcclash/core" | head -1)
[ -n "$CORE_PID" ]; ok $? "找到核心进程 PID=$CORE_PID"
if [ -z "$CORE_PID" ]; then
  echo "找不到核心进程，跳过看门狗杀进程测试"
  ok 1 "看门狗测试：找不到核心进程，无法杀进程验证"
else
  kill -9 $CORE_PID
  echo "已杀核心 $CORE_PID，等看门狗自动重启（最多 30 秒，以真流量为准）"
  RECOVERED=0
  for i in $(seq 1 30); do
    sleep 1
    OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 5 -x $PROXY http://127.0.0.1:18082/test.txt 2>/dev/null)
    [ "$OUT" = "hello-from-target" ] && { RECOVERED=1; break; }
  done
  [ "$RECOVERED" = 1 ]; ok $? "看门狗在 30 秒内自动重启了核心（流量恢复）"
  grep -q "断网保护已生效" $APPLOG; ok $? "日志记了断网保护已生效（代理指向死端口）"
  OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -x $PROXY http://127.0.0.1:18082/test.txt)
  [ "$OUT" = "hello-from-target" ]; ok $? "核心自动重启后流量恢复"
fi
R=$(curl -s --max-time 5 -X POST $UI/api/killswitch -H 'Content-Type: application/json' -d '{"on":false}')
chk "$R" '"ok":true' "断网保护开关关闭 ok"

# 27k. 核心验真：改核心一字节，启动应被拒；删文件后重解恢复
curl -s --max-time 5 -X POST $UI/api/power -H 'Content-Type: application/json' -d '{"on":false}' >/dev/null
sleep 1
CORE_BIN=/tmp/mctest-home/.config/jcclash/core/mihomo
[ -f "$CORE_BIN" ]; ok $? "核心二进制在位"
python3 -c "
d = bytearray(open('$CORE_BIN','rb').read())
d[len(d)//2] ^= 0xFF
open('$CORE_BIN','wb').write(bytes(d))
print('已改核心中间一个字节，大小不变', len(d))
"
R=$(curl -s --max-time 10 -X POST $UI/api/power -H 'Content-Type: application/json' -d '{"on":true}')
echo "$R" | grep -q '"ok":false'; ok $? "核心被改过后启动被拒绝（ok=false）"
echo "$R" | grep -q '校验失败'; ok $? "拒绝原因提到了校验失败"
rm -f "$CORE_BIN"
R=$(curl -s --max-time 10 -X POST $UI/api/power -H 'Content-Type: application/json' -d '{"on":true}')
chk "$R" '"ok":true' "删掉被改的核心后重解，启动恢复 ok"
OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -x $PROXY http://127.0.0.1:18082/test.txt)
[ "$OUT" = "hello-from-target" ]; ok $? "核心恢复后流量仍通"

# 27l. 订阅只走 HTTPS：非回环 http 被拒
R=$(curl -s --max-time 10 -X POST $UI/api/subscription -H 'Content-Type: application/json' -d '{"url":"http://example.com/sub.yaml"}')
echo "$R" | grep -q '"ok":false'; ok $? "非回环 http 订阅被拒绝"
echo "$R" | grep -q 'https'; ok $? "拒绝提示提到了 https"

# 27m. 本软件联网记录：有订阅更新的记录
NL=$(curl -s --max-time 5 $UI/api/netlog)
echo "$NL" | python3 -c "
import json,sys
d = json.load(sys.stdin)
log = d.get('log', [])
ok = any(e.get('purpose') == '订阅更新' and e.get('host') == '127.0.0.1' for e in log)
sys.exit(0 if ok else 1)
"; ok $? "联网记录里有订阅更新（127.0.0.1）的条目"
echo "$NL" | python3 -c "
import json,sys
d = json.load(sys.stdin)
blocked = [e for e in d.get('log', []) if e.get('blocked')]
# 被拦的只能是按设计拦下的：泄漏检测的 dns.google / chatgpt.com，
# 以及出口查询备用源（主源 ip-api 失败时才轮到，拦下是正确行为、
# 没外联）。白名单外的其他域名出现在这里才算问题。
expected = {'dns.google', 'chatgpt.com', 'api.country.is', 'api.ip.sb', 'api.ipapi.is', 'api.ipquery.io', 'get.geojs.io'}
bad = [e for e in blocked if e.get('host') not in expected]
sys.exit(0 if not bad else 1)
"; ok $? "联网记录里被拦的都在预期内（白名单按设计拦下，未外联）"

# 27n. 本机连接记录：慢速下载造一个长连接，查得到；关代理后清空
dd if=/dev/zero of=/tmp/mctest-www/big.bin bs=1M count=5 2>/dev/null
env NO_PROXY= no_proxy= curl -s --max-time 120 --limit-rate 50k -x $PROXY http://127.0.0.1:18082/big.bin -o /dev/null >/dev/null 2>&1 &
DL_PID=$!
sleep 3
CN=$(curl -s --max-time 5 $UI/api/connections)
echo "$CN" | python3 -c "
import json,sys
d = json.load(sys.stdin)
conns = d.get('connections', [])
ok = d.get('running') is True and len(conns) >= 1
hit = [c for c in conns if '127.0.0.1' in c.get('host', '')]
ok = ok and len(hit) >= 1 and all(('rule' in c and 'chains' in c and 'upload' in c and 'download' in c and 'duration' in c) for c in hit)
print('连接数:', len(conns), '命中:', len(hit))
sys.exit(0 if ok else 1)
"; ok $? "连接记录里有这条慢速下载（带规则/节点/速度/流量/持续时间）"
kill $DL_PID 2>/dev/null
curl -s --max-time 5 -X POST $UI/api/power -H 'Content-Type: application/json' -d '{"on":false}' >/dev/null
sleep 1
CN=$(curl -s --max-time 5 $UI/api/connections)
echo "$CN" | python3 -c "import json,sys; d=json.load(sys.stdin); sys.exit(0 if d.get('running') is False and d.get('connections') == [] else 1)"; ok $? "关代理后连接记录清空"
curl -s --max-time 10 -X POST $UI/api/power -H 'Content-Type: application/json' -d '{"on":true}' >/dev/null
sleep 1

# 27o. 界面冒烟：页面含新分区和模式说明，猫娘图标已嵌进
PAGE=$(curl -s --max-time 5 $UI/)
for needle in "更多功能" "连接记录" "一键诊断" "断网保护" "本软件联网记录" "自定义分流" "订阅管理" "流量提醒" "出口信息" "懒人规则：国内网站直连" "data:image/png;base64,"; do
  echo "$PAGE" | grep -q "$needle"; ok $? "界面含“$needle”"
done

# 28. 启动时自动更新：重启程序（设置里 update_on_start=true），看日志
curl -s --max-time 5 -X POST $UI/api/quit >/dev/null
QUIT_OK=0
for i in $(seq 1 5); do sleep 1; kill -0 $APP_PID 2>/dev/null || { QUIT_OK=1; break; }; done
[ "$QUIT_OK" = 1 ]; ok $? "退出后进程结束"
JCCLASH_DELAY_URL=http://127.0.0.1:18082/test.txt JCCLASH_IPERF3_URL=http://127.0.0.1:18082 $APP_BIN >/tmp/mctest-app2.log 2>&1 &
APP_PID=$!
wait_ui
grep -q "启动时自动更新订阅" $APPLOG; ok $? "重启后走了启动时自动更新"
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"running":true' "重启后自动恢复运行"
chk "$S" '"nodeCount":5' "重启后节点数 5"


# 28a. Geo 数据库缺失回退：用 JCCLASH_DISABLE_GEO=1 重启，应退回只有 MATCH,PROXY 的保底配置
curl -s --max-time 5 -X POST $UI/api/quit >/dev/null
for i in $(seq 1 5); do sleep 1; kill -0 $APP_PID 2>/dev/null || break; done
wait_ports_free
JCCLASH_DELAY_URL=http://127.0.0.1:18082/test.txt JCCLASH_IPERF3_URL=http://127.0.0.1:18082 JCCLASH_DISABLE_GEO=1 $APP_BIN >/tmp/mctest-app3.log 2>&1 &
APP_PID=$!
wait_ui
grep -q "GEOSITE" $CONF; [ $? -ne 0 ]; ok $? "geo 禁用后配置里没有 GEOSITE 规则"
grep -q "MATCH,节点选择" $CONF; ok $? "geo 禁用后配置里有 MATCH,节点选择 保底"
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"geo_ok":false' "geo 禁用后状态 geo_ok=false"
OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -x $PROXY http://127.0.0.1:18082/test.txt)
[ "$OUT" = "hello-from-target" ]; ok $? "geo 禁用后代理仍能跑（保底配置）"
# 去掉禁用重启，完整规则回来
curl -s --max-time 5 -X POST $UI/api/quit >/dev/null
for i in $(seq 1 5); do sleep 1; kill -0 $APP_PID 2>/dev/null || break; done
wait_ports_free
JCCLASH_DELAY_URL=http://127.0.0.1:18082/test.txt JCCLASH_IPERF3_URL=http://127.0.0.1:18082 $APP_BIN >/tmp/mctest-app4.log 2>&1 &
APP_PID=$!
wait_ui
grep -q "GEOSITE,CN,DIRECT" $CONF; ok $? "恢复后配置里又有 GEOSITE,CN,DIRECT"
grep -q "GEOSITE,category-ads-all,REJECT" $CONF; ok $? "恢复后配置里又有广告拦截规则"
GEO_OK=0
for i in $(seq 1 10); do
  S=$(curl -s --max-time 5 $UI/api/status 2>/dev/null)
  echo "$S" | grep -q '"geo_ok":true' && { GEO_OK=1; break; }
  sleep 1
done
[ "$GEO_OK" = 1 ]; ok $? "恢复后状态 geo_ok=true"


# 29a. 流量提醒：设配额 1GB/阈值 80%，注入本月 900MB 流量后重启，应提醒
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"auto_update_hours":0,"update_on_start":false,"traffic_quota_gb":1,"traffic_alert_pct":80,"traffic_alert_off":false}')
chk "$R" '"ok":true' "流量提醒设置保存 ok"
S=$(curl -s --max-time 5 $UI/api/settings)
chk "$S" '"traffic_quota_gb":1' "配额 1GB 回读 ok"
chk "$S" '"traffic_alert_pct":80' "阈值 80% 回读 ok"
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"auto_update_hours":0,"traffic_alert_pct":101}')
chk "$R" '"ok":false' "提醒阈值 101% 被拒绝"
TODAY=$(date +%F)
curl -s --max-time 5 -X POST $UI/api/quit >/dev/null
for i in $(seq 1 5); do sleep 1; kill -0 $APP_PID 2>/dev/null || break; done
wait_ports_free
python3 -c "import json; json.dump({'proxy':{'$TODAY':{'up':450000000,'down':450000000}},'app':{}}, open('/tmp/mctest-home/.config/jcclash/traffic.json','w'))"
JCCLASH_DELAY_URL=http://127.0.0.1:18082/test.txt JCCLASH_IPERF3_URL=http://127.0.0.1:18082 $APP_BIN >/tmp/mctest-app5.log 2>&1 &
APP_PID=$!
wait_ui
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"traffic_alert":true' "本月 900MB/1GB 超 80% 提醒线，traffic_alert=true"
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"auto_update_hours":0,"traffic_alert_off":true}')
chk "$R" '"ok":true' "关掉提醒开关 ok"
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"traffic_alert":false' "提醒关掉后 traffic_alert=false"
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"auto_update_hours":0,"traffic_quota_gb":100,"traffic_alert_off":false}')
chk "$R" '"ok":true' "配额改回 100GB ok"
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"traffic_alert":false' "配额 100GB 时本月 900MB 不提醒"

# 29b. 定时开关：先关代理，设覆盖现在的时间段应自动开；再设不覆盖的时间段应自动关
curl -s --max-time 5 -X POST $UI/api/power -H 'Content-Type: application/json' -d '{"on":false}' >/dev/null
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"running":false' "定时测试前先关代理"
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"auto_update_hours":0,"sched_enabled":true,"sched_on":"00:00","sched_off":"23:59"}')
chk "$R" '"ok":true' "定时 00:00-23:59 保存 ok"
SCHED_ON=0
for i in $(seq 1 25); do
  S=$(curl -s --max-time 5 $UI/api/status 2>/dev/null)
  echo "$S" | grep -q '"running":true' && { SCHED_ON=1; break; }
  sleep 1
done
[ "$SCHED_ON" = 1 ]; ok $? "定时到点自动开启代理"
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"auto_update_hours":0,"sched_enabled":true,"sched_on":"00:00","sched_off":"00:01"}')
chk "$R" '"ok":true' "定时改成 00:00-00:01 保存 ok"
SCHED_OFF=0
for i in $(seq 1 25); do
  S=$(curl -s --max-time 5 $UI/api/status 2>/dev/null)
  echo "$S" | grep -q '"running":false' && { SCHED_OFF=1; break; }
  sleep 1
done
[ "$SCHED_OFF" = 1 ]; ok $? "定时到点自动关闭代理"
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"auto_update_hours":0,"sched_enabled":true,"sched_on":"25:00","sched_off":"23:00"}')
chk "$R" '"ok":false' "定时开启时间 25:00 被拒绝"
curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"auto_update_hours":0,"sched_enabled":false}' >/dev/null
R=$(curl -s --max-time 5 -X POST $UI/api/power -H 'Content-Type: application/json' -d '{"on":true}')
chk "$R" '"ok":true' "关定时后手动开启代理"

# 29c. 深色模式：主题设置往返 + 页面含两套配色变量
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"auto_update_hours":0,"theme":"dark"}')
chk "$R" '"ok":true' "主题 dark 保存 ok"
S=$(curl -s --max-time 5 $UI/api/settings)
chk "$S" '"theme":"dark"' "主题 dark 回读 ok"
curl -s --max-time 5 $UI/ > /tmp/mctest-ui.html
grep -q 'data-theme="dark"' /tmp/mctest-ui.html; ok $? "页面含深色配色变量"
grep -q -- '--bg: #0D1420' /tmp/mctest-ui.html; ok $? "深色下背景变量是深色"
grep -q 'id="themeSel"' /tmp/mctest-ui.html; ok $? "页面有深色模式切换下拉"
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"auto_update_hours":0,"theme":"nope"}')
chk "$R" '"ok":false' "非法主题被拒绝"
curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"auto_update_hours":0,"theme":"auto"}' >/dev/null

# 29d. 托盘快捷开关：Windows 专属，沙箱跑不了真托盘，只验代码
grep -q "切换节点" "$ROOT/app/tray_windows.go"; ok $? "托盘代码有“切换节点”子菜单"
grep -q "AddSubMenuItem" "$ROOT/app/tray_windows.go"; ok $? "托盘用 AddSubMenuItem 建节点子菜单"
grep -q "trayNodeClick" "$ROOT/app/tray_windows.go"; ok $? "托盘节点点击走 selectNode"
grep -q "mAlert" "$ROOT/app/tray_windows.go"; ok $? "托盘有流量提醒菜单项"

# 29e. 剪贴板识别订阅：浏览器剪贴板 API，沙箱无真浏览器测不了实际读取，只验代码
grep -q "navigator.clipboard.readText" /tmp/mctest-ui.html; ok $? "页面含剪贴板读取（启动/获得焦点时检查）"
grep -q "clipPrompt" /tmp/mctest-ui.html; ok $? "页面有剪贴板订阅提示卡"
grep -q "clipImportBtn" /tmp/mctest-ui.html; ok $? "剪贴板提示有导入按钮"
grep -q "clipDismissBtn" /tmp/mctest-ui.html; ok $? "剪贴板提示有不用按钮"
grep -q "addEventListener('focus', checkClipboard)" /tmp/mctest-ui.html; ok $? "获得焦点时触发剪贴板检查"

# 29f. 扫码导入订阅：二维码夹具导入应得 2 个节点；坏二维码/非图片应被拒
R=$(curl -s --max-time 15 -F "image=@$ROOT/testdata/qr-sub.png" $UI/api/qr-import)
chk "$R" '"ok":true' "二维码导入 ok"
chk "$R" '"count":5' "二维码导入 5 个节点"
R=$(curl -s --max-time 15 -F "image=@$ROOT/testdata/qr-bad.png" $UI/api/qr-import)
chk "$R" '"ok":false' "内容不是链接的二维码被拒"
echo "hello" > /tmp/mctest-notimg.txt
R=$(curl -s --max-time 15 -F "image=@/tmp/mctest-notimg.txt" $UI/api/qr-import)
chk "$R" '"ok":false' "非图片文件被拒"

# 29f2. 扫码导入单节点（v2.3.2）：socks5 节点码进“扫码节点”订阅，选中后流量走通；
# SSR 码明确被拒；最后切回 YAML 订阅，恢复 29g 要用的 5 个节点
R=$(curl -s --max-time 15 -F "image=@$ROOT/testdata/qr-node.png" $UI/api/qr-import)
chk "$R" '"ok":true' "扫码节点导入 ok"
chk "$R" '"count":1' "扫码节点导入 1 个节点"
chk "$R" '"sub":"扫码节点"' "扫码节点进了“扫码节点”订阅"
chk "$R" '"selected":"测试节点-扫码"' "扫码后选中刚扫的节点"
P=$(curl -s --max-time 5 $UI/api/proxies)
chk "$P" '测试节点-扫码' "节点列表含扫码节点"
S=$(curl -s --max-time 5 $UI/api/subscriptions)
chk "$S" '扫码节点' "订阅列表里有扫码节点"
OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -x $PROXY http://127.0.0.1:18082/test.txt)
[ "$OUT" = "hello-from-target" ]; ok $? "扫码节点流量走通（$OUT）"
R=$(curl -s --max-time 15 -F "image=@$ROOT/testdata/qr-ssr.png" $UI/api/qr-import)
chk "$R" '"ok":false' "SSR 二维码被拒"
chk "$R" 'SSR 协议核心不支持' "SSR 被拒提示说清协议不支持"
# 切回 YAML 订阅（恢复 5 个节点，后面 29g 用）
R=$(curl -s --max-time 10 -X POST $UI/api/subscriptions -H 'Content-Type: application/json' -d '{"action":"switch","url":"http://127.0.0.1:18083/sub.yaml"}')
chk "$R" '"ok":true' "切回 YAML 订阅 ok"
chk "$R" '"count":5' "切回后 5 个节点"

# 29f3. 扫码导入 sub://（v2.3.3）：小火箭分享订阅的二维码
# sub:// 包单节点：进“扫码节点”订阅，选中后流量走通
R=$(curl -s --max-time 15 -F "image=@$ROOT/testdata/qr-subnode.png" $UI/api/qr-import)
chk "$R" '"ok":true' "sub:// 单节点二维码导入 ok"
chk "$R" '"count":1' "sub:// 单节点导入 1 个节点"
chk "$R" '"sub":"扫码节点"' "sub:// 单节点进了“扫码节点”订阅"
chk "$R" '"selected":"测试节点-扫码"' "sub:// 扫码后选中刚扫的节点"
OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -x $PROXY http://127.0.0.1:18082/test.txt)
[ "$OUT" = "hello-from-target" ]; ok $? "sub:// 单节点流量走通（$OUT）"
# sub:// 包订阅链接：导进 5 个节点；最后切回 YAML 订阅恢复
R=$(curl -s --max-time 15 -F "image=@$ROOT/testdata/qr-subproto.png" $UI/api/qr-import)
chk "$R" '"ok":true' "sub:// 订阅二维码导入 ok"
chk "$R" '"count":5' "sub:// 订阅导入 5 个节点"
R=$(curl -s --max-time 10 -X POST $UI/api/subscriptions -H 'Content-Type: application/json' -d '{"action":"switch","url":"http://127.0.0.1:18083/sub.yaml"}')
chk "$R" '"ok":true' "sub:// 订阅后切回 YAML 订阅 ok"
chk "$R" '"count":5' "切回后 5 个节点"

# 29g. 收藏节点：收藏置顶、取消回落；自动选择组与不存在的节点不能收藏
R=$(curl -s --max-time 5 -X POST $UI/api/favorites -H 'Content-Type: application/json' -d '{"name":"测试节点-A"}')
chk "$R" '"ok":true' "收藏 A ok"
chk "$R" '"favored":true' "收藏 A 返回 favored=true"
R=$(curl -s --max-time 5 $UI/api/favorites)
chk "$R" '测试节点-A' "收藏列表里有 A"
curl -s --max-time 5 -X POST $UI/api/favorites -H 'Content-Type: application/json' -d '{"name":"测试节点-B"}' >/dev/null
R=$(curl -s --max-time 5 $UI/api/proxies)
echo "$R" | python3 -c "import json,sys; print(json.load(sys.stdin)['proxies'])" | grep -q "测试节点-A.*测试节点-B"; ok $? "收藏 A、B 后顺序 A 在前"
R=$(curl -s --max-time 5 -X POST $UI/api/favorites -H 'Content-Type: application/json' -d '{"name":"测试节点-A"}')
chk "$R" '"favored":false' "再点 A 取消收藏"
R=$(curl -s --max-time 5 $UI/api/proxies)
echo "$R" | python3 -c "import json,sys; print(json.load(sys.stdin)['proxies'])" | grep -q "测试节点-B.*测试节点-A"; ok $? "取消 A 后 B 置顶、A 回落"
R=$(curl -s --max-time 5 -X POST $UI/api/favorites -H 'Content-Type: application/json' -d '{"name":"自动选择"}')
chk "$R" '"ok":false' "自动选择组不能收藏"
R=$(curl -s --max-time 5 -X POST $UI/api/favorites -H 'Content-Type: application/json' -d '{"name":"不存在的节点"}')
chk "$R" '"ok":false' "收藏不存在的节点被拒"
curl -s --max-time 5 -X POST $UI/api/favorites -H 'Content-Type: application/json' -d '{"name":"测试节点-B"}' >/dev/null

# 29h. 开机自启：Linux 构建只给明确提示（注册表只在 Windows）；Windows 代码验启动项
R=$(curl -s --max-time 5 $UI/api/autostart)
chk "$R" '"ok":false' "Linux 下开机自启接口明确返回不支持"
chk "$R" 'Windows' "不支持提示里说明只在 Windows"
grep -q "CurrentVersion" "$ROOT/app/autostart_windows.go"; ok $? "Windows 开机自启走注册表 Run 启动项"
grep -q "JCClash" "$ROOT/app/autostart_windows.go"; ok $? "注册表启动项名是 JCClash"

# 29i. 提权重启参数（Linux 上只验参数解析与不等死进程：等旧进程退出的真逻辑在 elevate_windows.go，沙箱无 Windows 验不了）
DEADPID=999999
kill -0 $DEADPID 2>/dev/null && DEADPID=999998
kill -0 $DEADPID 2>/dev/null && DEADPID=999997
HOME2=/tmp/mctest-home2
rm -rf $HOME2; mkdir -p $HOME2
HOME=$HOME2 $APP_BIN --parent-pid=$DEADPID --elevated-tun >/tmp/mctest-home2.log 2>&1 &
TEST2_PID=$!
sleep 3
kill -0 $TEST2_PID 2>/dev/null; ok $? "带 --parent-pid（已死进程）与 --elevated-tun 启动不卡住"
grep -q "等待旧进程 $DEADPID 退出" $HOME2/.config/jcclash/app.log; ok $? "日志记了等待旧进程"
grep -q "提权重启方式启动" $HOME2/.config/jcclash/app.log; ok $? "日志记了提权重启方式启动"
UIPORT2=""
UI2_OK=0
for i in $(seq 1 30); do
  UIPORT2=$(grep -o "界面地址 http://127.0.0.1:[0-9]*" $HOME2/.config/jcclash/app.log 2>/dev/null | grep -o "[0-9]*$" | head -1)
  if [ -n "$UIPORT2" ]; then
    curl -s --max-time 2 http://127.0.0.1:$UIPORT2/api/status >/dev/null 2>&1 && { UI2_OK=1; break; }
  fi
  sleep 0.5
done
[ "$UI2_OK" = 1 ]; ok $? "提权重启参数启动后界面能响应"
grep -q "runas" "$ROOT/app/elevate_windows.go"; ok $? "提权走 runas（UAC 由用户确认）"
! grep -q "requireAdministrator" "$ROOT/app/elevate_windows.go"; ok $? "提权代码里没有 requireAdministrator（不改 manifest）"
kill $TEST2_PID 2>/dev/null
pkill -f "mihomo -d /tmp/mctest-home2" 2>/dev/null
sleep 1

# 28c. 应用内更新（v2.3.1）+ 开关放最上面
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"app_version":"v2.9.0"' "状态里应用版本是 v2.9.0"
curl -s --max-time 5 $UI/ -o /tmp/mctest-page.html
PB=$(grep -b -o 'id="powerBtn"' /tmp/mctest-page.html | head -1 | cut -d: -f1)
CN=$(grep -b -o 'id="curNode"' /tmp/mctest-page.html | head -1 | cut -d: -f1)
MD=$(grep -b -o 'id="modeDesc"' /tmp/mctest-page.html | head -1 | cut -d: -f1)
SU=$(grep -b -o 'id="subUrl"' /tmp/mctest-page.html | head -1 | cut -d: -f1)
[ -n "$PB" ] && [ -n "$CN" ] && [ "$PB" -lt "$CN" ]; ok $? "开启按钮在状态卡前面（标题下面第一个）"
[ -n "$PB" ] && [ -n "$MD" ] && [ "$PB" -lt "$MD" ]; ok $? "开启按钮在模式卡前面"
[ -n "$PB" ] && [ -n "$SU" ] && [ "$PB" -lt "$SU" ]; ok $? "开启按钮在订阅卡前面"
grep -q 'id="appUpdateBtn"' /tmp/mctest-page.html; ok $? "界面有应用更新按钮"
grep -q 'id="appUpdateBanner"' /tmp/mctest-page.html; ok $? "界面有新版提醒横幅"
grep -q '"/api/app-update"' "$ROOT/app/main.go"; ok $? "路由注册了 /api/app-update"
grep -q 'appVersion      = "2.9.0"' "$ROOT/app/main.go"; ok $? "版本号是 2.9.0"
grep -q 'id="subMenuBtn"' /tmp/mctest-page.html; ok $? "界面有订阅下拉菜单按钮"
grep -q 'id="subMenu"' /tmp/mctest-page.html; ok $? "界面有订阅下拉菜单"
! grep -q 'id="protoFilter"' /tmp/mctest-page.html; ok $? "协议筛选胶囊已撤（界面上没有 protoFilter）"
grep -q 'nodeTypes' /tmp/mctest-page.html; ok $? "节点协议类型数据仍在（徽章用）"
grep -q 'class="rule-btn"' /tmp/mctest-page.html; ok $? "界面有分流规则三档按钮"
grep -q 'id="adsChk"' /tmp/mctest-page.html; ok $? "界面有广告拦截开关"
grep -q 'id="soundChk"' /tmp/mctest-page.html; ok $? "界面有开关音效开关"
! grep -q 'id="friendAlertChk"' /tmp/mctest-page.html; ok $? "界面上没有明面的节点提醒开关"
grep -q 'id="friendAlertHiddenChk"' /tmp/mctest-page.html; ok $? "节点提醒开关藏在隐藏入口里"
grep -q 'id="friendAlertHidden" style="display:none' /tmp/mctest-page.html; ok $? "隐藏开关默认不显示"
grep -q 'verTapCount' /tmp/mctest-page.html; ok $? "连点 5 下版本号揭示隐藏开关"
grep -q 'class="halo' /tmp/mctest-page.html; ok $? "界面有开关光晕动画"
grep -q 'chendiedie95.github.io/jcgo-downloads/JCGO.exe' "$ROOT/app/appupdate.go"; ok $? "更新器优先走 GitHub Pages"
grep -q 'jcgo-downloads.vercel.app/JCGO.exe' "$ROOT/app/appupdate.go"; ok $? "更新器最后走 Vercel"
! sed -n '/^func appUpdateDownloadSources/,/^}/p' "$ROOT/app/appupdate.go" | grep -q 'jian.loc.cc'; ok $? "自己域名已从 exe 更新源移除"
! sed -n '/^func appUpdateDownloadSources/,/^}/p' "$ROOT/app/appupdate.go" | grep -q 'jsdelivr'; ok $? "jsDelivr 已从 exe 更新源移除"
grep -q '"/api/app-update/progress"' "$ROOT/app/main.go"; ok $? "路由注册了 /api/app-update/progress"
grep -q 'F4F8FF' /tmp/mctest-page.html; ok $? "清新蓝底色 #F4F8FF"

# 28d. 核心信息隐藏 + 测速方式/地址设置 + TCP 测速
! grep -qi 'mihomo' /tmp/mctest-page.html; ok $? "界面上没有核心名 mihomo"
! grep -q 'v1\.19' /tmp/mctest-page.html; ok $? "界面上没有核心版本号"
grep -q 'id="delayMethodSel"' /tmp/mctest-page.html; ok $? "界面有测速方式选择"
grep -q 'value="icmp"' /tmp/mctest-page.html; ok $? "测速方式有 ICMP 档"
grep -q 'value="connect"' /tmp/mctest-page.html; ok $? "测速方式有 CONNECT 档（原 HTTP）"
grep -q 'id="delayURLSel"' /tmp/mctest-page.html; ok $? "界面有测速地址选择"
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"delay_method":"tcp"}')
chk "$R" '"ok":true' "测速方式改 TCP ok"
S=$(curl -s --max-time 5 $UI/api/settings)
chk "$S" '"delay_method":"tcp"' "测速方式 TCP 回读 ok"
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"delay_method":"bogus"}')
chk "$R" '"ok":false' "非法测速方式被拒绝"
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"delay_url":"ftp://example.com/x"}')
chk "$R" '"ok":false' "非法测速地址被拒绝"
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"delay_url":"http://127.0.0.1:18082/test.txt"}')
chk "$R" '"ok":true' "测速地址改本地目标站 ok"
S=$(curl -s --max-time 5 $UI/api/settings)
chk "$S" '"delay_url":"http://127.0.0.1:18082/test.txt"' "测速地址回读 ok"
D=$(curl -s --max-time 20 $UI/api/delay)
echo "$D" | python3 -c "import json,sys; d=json.load(sys.stdin); ok=d['delays'].get('测试节点-A',-1)>=0 and d.get('methods',{}).get('测试节点-A')=='TCP' and d['delays'].get('测试节点-B',0)==-1 and 'TCP' in d.get('reasons',{}).get('测试节点-B',''); sys.exit(0 if ok else 1)"; ok $? "TCP 测速：A 通（TCP）、B 拒连且原因写清（$D）"
# CONNECT 档（原 HTTP，走核心 /delay，全程经代理）：A 应通并标 CONNECT
curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"delay_method":"connect"}' >/dev/null
D=$(curl -s --max-time 20 $UI/api/delay)
echo "$D" | python3 -c "import json,sys; d=json.load(sys.stdin); ok=d['delays'].get('测试节点-A',-1)>=0 and d.get('methods',{}).get('测试节点-A')=='CONNECT'; sys.exit(0 if ok else 1)"; ok $? "CONNECT 测速：A 通并标 CONNECT"
# 旧值 http 照认（并到 connect）：设置回读应是 connect
curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"delay_method":"http"}' >/dev/null
S=$(curl -s --max-time 5 $UI/api/settings)
chk "$S" '"delay_method":"connect"' "旧值 http 回读成 connect"
# ICMP 档：沙箱禁 raw socket，ping 发不出去，应明确标 ICMP 且原因写清不可用、
# 绝不能悄悄回落成 TCP；真机上 ping 通了应有延迟（两种都接受，只验方法诚实）
curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"delay_method":"icmp"}' >/dev/null
D=$(curl -s --max-time 30 $UI/api/delay)
echo "$D" | python3 -c "import json,sys; d=json.load(sys.stdin); ok=d.get('methods',{}).get('测试节点-A')=='ICMP' and (d['delays'].get('测试节点-A',-1)>=0 or 'ICMP' in d.get('reasons',{}).get('测试节点-A','')); sys.exit(0 if ok else 1)"; ok $? "ICMP 测速：方法标 ICMP、不回落 TCP（沙箱 ping 受限时原因写清不可用）"
curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"delay_method":"auto","delay_url":""}' >/dev/null
D=$(curl -s --max-time 20 $UI/api/delay)
echo "$D" | python3 -c "import json,sys; d=json.load(sys.stdin); ok=d['delays'].get('测试节点-A',-1)>=0 and d.get('methods',{}).get('测试节点-A')=='TCP'; sys.exit(0 if ok else 1)"; ok $? "恢复自动后 TCP 测速仍通（v2.3.3 自动 TCP 优先）"
H=$(curl -s --max-time 90 $UI/api/health)
echo "$H" | python3 -c "import json,sys; h=json.load(sys.stdin).get('health',{}); a=h.get('测试节点-A',{}); b=h.get('测试节点-B',{}); ok=a.get('method')=='TCP' and b.get('reason','')!=''; sys.exit(0 if ok else 1)"; ok $? "真活检测带方法/原因字段（A 方法 TCP、B 原因非空）"

# 28e. v2.3.1 新功能：稳定性/按节点流量/流量日历/应用分流/备份/游戏加速 + 设置页分组
# 稳定性：28d 真活检测测过速，应有记录（值是 0-1 的可用率数字）
S=$(curl -s --max-time 10 $UI/api/stability)
chk "$S" '"ok":true' "稳定性接口 ok"
echo "$S" | python3 -c "import json,sys; d=json.load(sys.stdin)['stability']; v=d.get('测试节点-A'); sys.exit(0 if isinstance(v,(int,float)) and 0<=v<=1 else 1)"; ok $? "稳定性里有测过的节点（可用率是 0-1 的数字）"
# 按节点流量：先造一点持续流量（让 connLoop 轮询到正在进行的连接）
for i in $(seq 1 20); do env NO_PROXY= no_proxy= curl -s --max-time 5 -x $PROXY http://127.0.0.1:18082/test.txt >/dev/null; sleep 0.2; done
NT=$(curl -s --max-time 5 $UI/api/node-traffic)
chk "$NT" '"ok":true' "按节点流量接口 ok"
chk "$NT" '测试节点-A' "按节点流量里有走过流量的节点"
# 流量日历
TD=$(curl -s --max-time 5 $UI/api/traffic/days)
chk "$TD" '"ok":true' "流量日历接口 ok"
# 应用分流：加一条、查到、拒绝不存在的节点、删掉
R=$(curl -s --max-time 10 -X POST $UI/api/app-routes -H 'Content-Type: application/json' -d '{"action":"add","route":{"app":"chrome.exe","node":"测试节点-A"}}')
chk "$R" '"ok":true' "应用分流添加 ok"
R=$(curl -s --max-time 5 $UI/api/app-routes)
chk "$R" 'chrome.exe' "应用分流回读 ok"
R=$(curl -s --max-time 5 -X POST $UI/api/app-routes -H 'Content-Type: application/json' -d '{"action":"add","route":{"app":"chrome.exe","node":"没有的节点"}}')
chk "$R" '"ok":false' "应用分流拒绝不存在的节点"
R=$(curl -s --max-time 10 -X POST $UI/api/app-routes -H 'Content-Type: application/json' -d '{"action":"delete","index":0}')
chk "$R" '"ok":true' "应用分流删除 ok"
# 备份：导出是 .jcgo 格式、原样导回能恢复、坏文件被拒绝
curl -s --max-time 5 $UI/api/backup/export -o /tmp/mctest-backup.jcgo
python3 -c "
import json, sys
d = json.load(open('/tmp/mctest-backup.jcgo'))
assert d.get('format') == 'jcgo-backup' and d.get('version') == 1 and 'data' in d and 'sha256' in d, d.keys()
sys.exit(0)
"; ok $? "备份文件字段完整（format/version/data/sha256）"
UI=$UI python3 - <<'PYEOF'
import json, os, urllib.request
ui = os.environ['UI']
data = open('/tmp/mctest-backup.jcgo').read()
req = urllib.request.Request(ui + '/api/backup/import', data=json.dumps({'file': data}).encode(), headers={'Content-Type': 'application/json'})
r = json.load(urllib.request.urlopen(req, timeout=15))
assert r.get('ok'), r
print('backup import ok')
PYEOF
ok $? "备份恢复 ok（原样导回）"
R=$(curl -s --max-time 5 -X POST $UI/api/backup/import -H 'Content-Type: application/json' -d '{"file":"{不是 json"}')
chk "$R" '"ok":false' "坏备份文件恢复被拒绝"
# 游戏加速：开/关（当前最快的是 A）
R=$(curl -s --max-time 60 -X POST $UI/api/game-mode -H 'Content-Type: application/json' -d '{"on":true}')
chk "$R" '"ok":true' "游戏加速开启 ok"
chk "$R" '"game_mode":true' "游戏加速状态 true"
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"game_mode":true' "状态里游戏加速 true"
R=$(curl -s --max-time 60 -X POST $UI/api/game-mode -H 'Content-Type: application/json' -d '{"on":false}')
chk "$R" '"ok":true' "游戏加速关闭 ok"
chk "$R" '"game_mode":false' "游戏加速状态 false"
# 设置页分组顺序（v2.7.1 新版，Clash Verge 侧边栏重构后）：健康与泄漏 → 测速方式 → 核心选择 → 订阅管理 → 分流规则 → 深色模式 → 音效 → MCP 接口
python3 -c "
import sys
h = open('/tmp/mctest-page.html').read()
titles = ['set-title\">🛡️ 健康与泄漏', 'set-title\">📶 测速方式', 'set-title\">⚙️ 核心选择', 'set-title\">📋 订阅管理', 'set-title\">🚦 分流规则', 'set-title\">🌙 深色模式', 'set-title\">🔊 音效', 'set-title\">🤖 MCP 接口']
pos = [h.find(t) for t in titles]
print(pos)
sys.exit(0 if all(p >= 0 for p in pos) and pos == sorted(pos) else 1)
"; ok $? "设置页分组顺序正确（v2.7.1 新版）"
grep -q 'id="trafficDetailBtn"' /tmp/mctest-page.html; ok $? "界面有流量展开按钮"
grep -q 'id="calGrid"' /tmp/mctest-page.html; ok $? "界面有流量日历"
grep -q 'id="arAddBtn"' /tmp/mctest-page.html; ok $? "界面有应用分流添加"
grep -q 'id="gameModeBtn"' /tmp/mctest-page.html; ok $? "界面有游戏加速入口"
grep -q 'id="backupExportBtn"' /tmp/mctest-page.html; ok $? "界面有备份导出按钮"
grep -q 'id="backupImportBtn"' /tmp/mctest-page.html; ok $? "界面有备份恢复按钮"
grep -q 'id="openSubMenuBtn"' /tmp/mctest-page.html; ok $? "设置页有订阅管理入口"
grep -q 'id="failoverHint"' /tmp/mctest-page.html; ok $? "界面有切备提示位"

# 30. v2.3.4 新功能（与安卓端对齐）
# 30a. 状态与性能接口：版本、启动耗时、内存、上次异常退出
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '\"startup_ms\":' "状态里有启动耗时 startup_ms"
chk "$S" '\"mem_mb\":' "状态里有内存 mem_mb"
chk "$S" '\"crashed_last\":false' "状态里上次异常退出 false（正常启动）"
P=$(curl -s --max-time 5 $UI/api/perf)
chk "$P" '\"ok\":true' "性能接口 ok"
chk "$P" '\"version\":\"2.9.0\"' "性能接口版本 2.9.0"
chk "$P" '\"delay_workers\":' "性能接口有测速并发数"
# 30b. 新设置回读：换肤/字号/开关动画/液态玻璃/延迟提醒/自动测速
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"skin":"pink","font_size":"large","switch_anim":"ripple","liquid_glass":true,"dark_auto_sun":true,"latitude":30.59,"longitude":114.3,"latency_alert_enabled":true,"latency_alert_ms":500,"auto_speed_enabled":true,"auto_speed_minutes":30,"auto_speed_switch":false}')
chk "$R" '"ok":true' "v2.3.4 新设置保存 ok"
S=$(curl -s --max-time 5 $UI/api/settings)
chk "$S" '"skin":"pink"' "换肤 pink 回读 ok"
chk "$S" '"font_size":"large"' "字号 large 回读 ok"
chk "$S" '"switch_anim":"ripple"' "开关动画 ripple 回读 ok"
chk "$S" '"liquid_glass":true' "液态玻璃 true 回读 ok"
chk "$S" '"dark_auto_sun":true' "日出日落深色 true 回读 ok"
chk "$S" '"latency_alert_ms":500' "延迟提醒 500ms 回读 ok"
chk "$S" '"auto_speed_minutes":30' "自动测速 30 分钟回读 ok"
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"skin":"rainbow"}')
chk "$R" '"ok":false' "非法换肤被拒绝"
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"latency_alert_ms":10}')
chk "$R" '"ok":false' "延迟提醒阈值 10ms 被拒绝"
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"skin":"blue","font_size":"medium","switch_anim":"halo","liquid_glass":false,"dark_auto_sun":false,"latency_alert_enabled":false,"auto_speed_enabled":false}')
chk "$R" '"ok":true' "新设置改回默认 ok"
# 30c. 策略组：建 url-test 组、配置里有、非法组被拒、删掉
R=$(curl -s --max-time 15 -X POST $UI/api/proxy-groups -H 'Content-Type: application/json' -d '{"action":"add","group":{"name":"测试组","type":"url-test","proxies":["测试节点-A","测试节点-B"],"url":"http://127.0.0.1:18082/test.txt","interval":300}}')
chk "$R" '"ok":true' "策略组新建 ok"
grep -q "测试组" $CONF; ok $? "配置里有新建的策略组"
grep -q "url-test" $CONF; ok $? "配置里策略组类型是 url-test"
R=$(curl -s --max-time 5 $UI/api/proxy-groups)
chk "$R" '测试组' "策略组列表回读 ok"
R=$(curl -s --max-time 5 -X POST $UI/api/proxy-groups -H 'Content-Type: application/json' -d '{"action":"add","group":{"name":"节点选择","type":"select","proxies":["测试节点-A"]}}')
chk "$R" '"ok":false' "撞内置组名的策略组被拒绝"
R=$(curl -s --max-time 5 -X POST $UI/api/proxy-groups -H 'Content-Type: application/json' -d '{"action":"add","group":{"name":"坏组","type":"select","proxies":["没有的节点"]}}')
chk "$R" '"ok":false' "成员不存在的策略组被拒绝"
R=$(curl -s --max-time 15 -X POST $UI/api/proxy-groups -H 'Content-Type: application/json' -d '{"action":"delete","name":"测试组"}')
chk "$R" '"ok":true' "策略组删除 ok"
grep -q "测试组" $CONF; [ $? -ne 0 ]; ok $? "删除后配置里没有该策略组"
# 30d. 延迟走势：先测一次速，再拉 7 天走势
curl -s --max-time 60 "$UI/api/delay?force=1" >/dev/null
T=$(curl -s --max-time 5 "$UI/api/latency-trend?node=%E6%B5%8B%E8%AF%95%E8%8A%82%E7%82%B9-A&days=7")
chk "$T" '"ok":true' "延迟走势接口 ok"
chk "$T" '"points":' "延迟走势有 7 天数据点"
# 30e. 按时间换节点：加规则、非法节点被拒、删掉
R=$(curl -s --max-time 5 -X POST $UI/api/time-nodes -H 'Content-Type: application/json' -d '{"rules":[{"start":"22:00","end":"07:00","node":"测试节点-A"}]}')
chk "$R" '"ok":true' "按时间换节点规则添加 ok"
R=$(curl -s --max-time 5 $UI/api/time-nodes)
chk "$R" '22:00' "时间规则回读 ok"
R=$(curl -s --max-time 5 -X POST $UI/api/time-nodes -H 'Content-Type: application/json' -d '{"rules":[{"start":"08:00","end":"09:00","node":"没有的节点"}]}')
chk "$R" '"ok":false' "时间规则节点不存在被拒绝"
R=$(curl -s --max-time 5 -X POST $UI/api/time-nodes -H 'Content-Type: application/json' -d '{"rules":[]}')
chk "$R" '"ok":true' "时间规则清空 ok"
# 30f. 自定义 DNS：非法地址被拒，合法 DoH 保存 ok（保存会重启核心，之后恢复默认）
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"dns_enabled":true,"dns_servers":["not-an-ip"]}')
chk "$R" '"ok":false' "非法 DNS 服务器被拒绝"
R=$(curl -s --max-time 30 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"dns_enabled":true,"dns_mode":"doh","dns_servers":["https://dns.alidns.com/dns-query"]}')
chk "$R" '"ok":true' "DoH 保存 ok"
grep -q "dns.alidns.com" $CONF; ok $? "配置里 DNS 已换成 DoH"
wait_ui
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"running":true' "换 DNS 重启后代理仍在跑"
R=$(curl -s --max-time 30 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"dns_enabled":false,"dns_servers":[]}')
chk "$R" '"ok":true' "DNS 改回默认 ok"
# 30g. 诊断包：zip 格式
curl -s --max-time 10 $UI/api/diagpack -o /tmp/mctest-diag.zip
python3 -c "d=open('/tmp/mctest-diag.zip','rb').read(); assert d[:2]==b'PK' and len(d)>1000, len(d)"; ok $? "诊断包是 zip 且非空"
python3 -c "import zipfile; z=zipfile.ZipFile('/tmp/mctest-diag.zip'); n=z.namelist(); assert 'app.log' in n and 'config.yaml' in n and 'status.json' in n, n"; ok $? "诊断包里有日志、配置、状态"
rm -f /tmp/mctest-diag.zip
# 30h. 每周体检 + 月报：手动生成
R=$(curl -s --max-time 10 -X POST $UI/api/weekly-report -H 'Content-Type: application/json' -d '{}')
chk "$R" '"ok":true' "每周体检生成 ok"
chk "$R" '"nodes":' "体检报告里有节点评分"
R=$(curl -s --max-time 5 $UI/api/weekly-report)
chk "$R" '"report":' "体检报告回读 ok"
R=$(curl -s --max-time 10 -X POST $UI/api/monthly-report -H 'Content-Type: application/json' -d '{}')
chk "$R" '"ok":true' "流量月报生成 ok"
chk "$R" '"month":' "月报里有月份"
R=$(curl -s --max-time 5 $UI/api/monthly-report)
chk "$R" '"report":' "月报回读 ok"
# 30i. 域名流量排行 + 桌面快捷方式（Linux 明确不支持）
R=$(curl -s --max-time 5 $UI/api/domain-traffic)
chk "$R" '"ok":true' "域名流量排行接口 ok"
chk "$R" '按连接目标域名排行' "域名排行说明写清是近似版"
R=$(curl -s --max-time 5 -X POST $UI/api/shortcut -H 'Content-Type: application/json' -d '{}')
chk "$R" '"ok":false' "Linux 下桌面快捷方式明确返回不支持"
chk "$R" 'Windows' "不支持提示里说明只在 Windows"
grep -q "WScript.Shell" "$ROOT/app/shortcut_windows.go"; ok $? "Windows 快捷方式走 WScript.Shell 建 .lnk"
# 30j. 扫码分享单个节点：socks5 节点出 PNG，AnyTLS 明确不支持，未知节点被拒
curl -s --max-time 10 "$UI/api/qr-node?name=%E6%B5%8B%E8%AF%95%E8%8A%82%E7%82%B9-A" -o /tmp/mctest-qr.png
python3 -c "d=open('/tmp/mctest-qr.png','rb').read(); assert d[:8]==b'\x89PNG\r\n\x1a\n' and len(d)>200, len(d)"; ok $? "节点二维码是 PNG 且非空"
R=$(curl -s --max-time 10 "$UI/api/qr-node?name=%E6%B5%8B%E8%AF%95%E8%8A%82%E7%82%B9-AnyTLS")
chk "$R" '"ok":false' "AnyTLS 节点二维码明确不支持"
chk "$R" '暂不支持二维码分享' "不支持提示说清原因"
R=$(curl -s --max-time 10 "$UI/api/qr-node?name=%E4%B8%8D%E5%AD%98%E5%9C%A8%E7%9A%84%E8%8A%82%E7%82%B9")
chk "$R" '"ok":false' "不存在的节点二维码被拒"
# 30k. 规则订阅更新：GET 状态 ok；POST 真从 GitHub 下最新库（沙箱能连 GitHub）
R=$(curl -s --max-time 5 $UI/api/geodata)
chk "$R" '"ok":true' "规则订阅状态接口 ok"
R=$(curl -s --max-time 120 -X POST $UI/api/geodata -H 'Content-Type: application/json' -d '{}')
chk "$R" '"ok":true' "规则订阅从 GitHub 更新 ok"
S=$(curl -s --max-time 5 $UI/api/settings)
chk "$S" '"geo_updated_at":' "规则订阅更新时间已记录"
wait_ui
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"running":true' "规则库更新重启后代理仍在跑"
# 30l. 云同步：校验（没地址/公网 http/没密码都被拒）；本地假 WebDAV 真推真拉
R=$(curl -s --max-time 5 -X POST $UI/api/cloudsync -H 'Content-Type: application/json' -d '{"action":"push","url":"","password":"x"}')
chk "$R" '"ok":false' "云同步没地址被拒"
R=$(curl -s --max-time 5 -X POST $UI/api/cloudsync -H 'Content-Type: application/json' -d '{"action":"push","url":"http://dav.example.com/","password":"x"}')
chk "$R" '"ok":false' "云同步公网 http 被拒"
R=$(curl -s --max-time 5 -X POST $UI/api/cloudsync -H 'Content-Type: application/json' -d '{"action":"push","url":"http://127.0.0.1:18084/","password":""}')
chk "$R" '"ok":false' "云同步没密码被拒"
cat > /tmp/mctest-webdav.py <<'PYEOF'
import http.server, os
STORE = '/tmp/mctest-webdav-store'
os.makedirs(STORE, exist_ok=True)
class H(http.server.BaseHTTPRequestHandler):
    def do_PUT(self):
        n = int(self.headers.get('Content-Length', 0))
        data = self.rfile.read(n)
        open(os.path.join(STORE, os.path.basename(self.path)), 'wb').write(data)
        self.send_response(201); self.end_headers()
    def do_GET(self):
        p = os.path.join(STORE, os.path.basename(self.path))
        if not os.path.exists(p):
            self.send_response(404); self.end_headers(); return
        d = open(p, 'rb').read()
        self.send_response(200); self.send_header('Content-Length', str(len(d))); self.end_headers()
        self.wfile.write(d)
    def log_message(self, *a): pass
http.server.HTTPServer(('127.0.0.1', 18084), H).serve_forever()
PYEOF
python3 /tmp/mctest-webdav.py >/tmp/mctest-webdav.log 2>&1 &
DAV_PID=$!
sleep 1
R=$(curl -s --max-time 15 -X POST $UI/api/cloudsync -H 'Content-Type: application/json' -d '{"action":"push","url":"http://127.0.0.1:18084/","user":"u","password":"sync-pass-123","save":true}')
chk "$R" '"ok":true' "云同步上传到本地 WebDAV ok"
ls /tmp/mctest-webdav-store/jcgo-cloud-sync.json >/dev/null 2>&1; ok $? "云端文件已落到 WebDAV"
python3 -c "import json; d=json.load(open('/tmp/mctest-webdav-store/jcgo-cloud-sync.json')); assert d.get('format')=='jcgo-cloud-sync' and 'data' in d; assert '127.0.0.1:18083' not in open('/tmp/mctest-webdav-store/jcgo-cloud-sync.json').read().replace('jcgo-cloud-sync',''), '订阅明文不应出现在云端文件里'"; ok $? "云端文件是加密的（无订阅明文）"
R=$(curl -s --max-time 60 -X POST $UI/api/cloudsync -H 'Content-Type: application/json' -d '{"action":"pull","url":"http://127.0.0.1:18084/","user":"u","password":"sync-pass-123"}')
chk "$R" '"ok":true' "云同步从本地 WebDAV 恢复 ok"
wait_ui
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"running":true' "云同步恢复后代理仍在跑"
R=$(curl -s --max-time 60 -X POST $UI/api/cloudsync -H 'Content-Type: application/json' -d '{"action":"pull","url":"http://127.0.0.1:18084/","user":"u","password":"wrong-pass"}')
chk "$R" '"ok":false' "云同步错密码恢复被拒"
kill $DAV_PID 2>/dev/null
# 30m. 界面含 v2.3.4 新卡片与新开关
curl -s --max-time 5 $UI/ -o /tmp/mctest-page.html
for needle in 'id="proxyGroupList"' 'id="trendCanvas"' 'id="davPushBtn"' 'id="tnAddBtn"' 'id="diagPackBtn"' 'id="weeklyBtn"' 'id="monthlyBtn"' 'id="shortcutBtn"' 'id="domainBtn"' 'id="qrGenBtn"' 'id="dnsSaveBtn"' 'id="laSaveBtn"' 'id="skinSel"' 'id="liquidChk"' 'id="onboardBox"' 'id="perfStartup"'; do
  grep -q "$needle" /tmp/mctest-page.html; ok $? "界面含 $needle"
done
grep -q '液态玻璃' /tmp/mctest-page.html; ok $? "界面有液态玻璃开关说明"
grep -q 'data-skin="pink"' /tmp/mctest-page.html; ok $? "界面 CSS 里有樱花粉换肤"

# 31. SIGTERM 回归（v2.3.2 起的老问题）：App 被 SIGTERM 杀掉时核心进程残留，
# 下次启动端口漂到 7891。修完应：核心跟着停、端口释放、重启后端口还是 7890。
MIXPORT2=$(grep "^mixed-port:" $CONF | awk '{print $2}')
[ "$MIXPORT2" = "7890" ]; ok $? "回归前 mixed-port 是 7890（MIXPORT2=$MIXPORT2）"
[ -f /tmp/mctest-home/.config/jcclash/core/core.pid ]; ok $? "核心 pid 文件存在"
kill -TERM $APP_PID
TERM_OK=0
for i in $(seq 1 10); do sleep 1; kill -0 $APP_PID 2>/dev/null || { TERM_OK=1; break; }; done
[ "$TERM_OK" = 1 ]; ok $? "SIGTERM 后 App 进程 10 秒内退出"
grep -q "收到退出信号" /tmp/mctest-app5.log; ok $? "日志记了收到退出信号"
CORE_GONE=1
pgrep -f "mihomo -d /tmp/mctest-home" >/dev/null 2>&1 && CORE_GONE=0
[ "$CORE_GONE" = 1 ]; ok $? "SIGTERM 后残留核心进程已停"
wait_ports_free; ok $? "SIGTERM 后 7890/9090/18080 端口已释放"
[ ! -f /tmp/mctest-home/.config/jcclash/running.flag ]; ok $? "SIGTERM 后崩溃标记已删（干净退出）"
JCCLASH_DELAY_URL=http://127.0.0.1:18082/test.txt JCCLASH_IPERF3_URL=http://127.0.0.1:18082 $APP_BIN >/tmp/mctest-app6.log 2>&1 &
APP_PID=$!
wait_ui
MIXPORT3=$(grep "^mixed-port:" $CONF | awk '{print $2}')
[ "$MIXPORT3" = "7890" ]; ok $? "SIGTERM 后重启，mixed-port 还是 7890 没漂（MIXPORT3=$MIXPORT3）"
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"running":true' "SIGTERM 后重启，代理自动恢复运行"
chk "$S" '"crashed_last":false' "干净退出后重启，crashed_last=false"
PROXY="http://127.0.0.1:$MIXPORT3"
OUT=$(env NO_PROXY= no_proxy= curl -s --max-time 10 -x $PROXY http://127.0.0.1:18082/test.txt)
[ "$OUT" = "hello-from-target" ]; ok $? "SIGTERM 后重启，代理流量仍走通"

# 32. v2.3.5 追加 32 项（与原 37 项一起共 69 项）
# 说明：带宽实测 POST 与泄漏检查 POST 要走外网（speed.cloudflare.com / ipinfo），
# 沙箱外网不稳定，e2e 只验接口结构（GET 未测过），实测走单测的“未开启报错”分支与真机待验。
UI=$UI

# A① MCP：默认关闭；开了只认本机
R=$(curl -s --max-time 5 $UI/api/mcp/status)
chk "$R" 'MCP 接口未开启' "MCP 默认关闭，拒绝访问"
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"mcp_enabled":true}')
chk "$R" '"ok":true' "开 MCP 设置保存 ok"
R=$(curl -s --max-time 5 $UI/api/mcp/status)
chk "$R" '"ok":true' "MCP 开了，本机能查状态"
chk "$R" '"version":"v2.9.0"' "MCP 状态里版本是 v2.9.0"
R=$(curl -s --max-time 5 $UI/api/mcp/proxies)
chk "$R" '测试节点-A' "MCP 查节点列表含 A"
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"mcp_enabled":false}')
chk "$R" '"ok":true' "关 MCP 设置保存 ok"

# A② 按网站选节点：写进配置最前面
R=$(curl -s --max-time 5 -X POST $UI/api/site-nodes -H 'Content-Type: application/json' -d '{"action":"add","rule":{"domain":"example.com","node":"测试节点-A"}}')
chk "$R" '"ok":true' "按网站选节点添加 ok"
grep -q 'DOMAIN-SUFFIX,example.com,测试节点-A' $CONF; ok $? "配置里有按网站选节点规则"
R=$(curl -s --max-time 5 -X POST $UI/api/site-nodes -H 'Content-Type: application/json' -d '{"action":"delete","index":0}')
chk "$R" '"ok":true' "按网站选节点删除 ok"

# A④ 从连接记录建规则：主域名识别
R=$(curl -s --max-time 5 -X POST $UI/api/conn-rule -H 'Content-Type: application/json' -d '{"host":"www.google.com.hk","action":"DIRECT"}')
chk "$R" '"domain":"google.com.hk"' "连接建规则：主域名识别出 google.com.hk"
grep -q 'DOMAIN-SUFFIX,google.com.hk,DIRECT' $CONF; ok $? "配置里有连接生成的直连规则"
R=$(curl -s --max-time 5 -X POST $UI/api/custom-rules -H 'Content-Type: application/json' -d '{"action":"delete","index":0}')
chk "$R" '"ok":true' "连接生成的规则可删（恢复干净状态）"

# A⑤ 订阅二维码：返回 PNG
curl -s --max-time 5 -o /tmp/mctest-qrsub.png -w '%{content_type}' $UI/api/qr-subscription > /tmp/mctest-qrsub.ct
grep -q 'image/png' /tmp/mctest-qrsub.ct; ok $? "订阅二维码返回 image/png"
head -c 4 /tmp/mctest-qrsub.png | od -An -tx1 | grep -q '89 50 4e 47'; ok $? "订阅二维码是 PNG 文件头"

# A⑥ 带宽测试接口：没测过时 tested=false（实测要外网，真机待验）
R=$(curl -s --max-time 5 $UI/api/bandwidth)
chk "$R" '"tested":false' "带宽测试接口：没测过时 tested=false"

# A⑦ 流量阈值设置
R=$(curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"traffic_switch_enabled":true,"traffic_switch_mb":500}')
chk "$R" '"ok":true' "流量阈值设置保存 ok"
R=$(curl -s --max-time 5 $UI/api/settings)
chk "$R" '"traffic_switch_mb":500' "流量阈值设置回显 500MB"

# A⑧ 每节点 DNS
R=$(curl -s --max-time 5 -X POST $UI/api/node-dns -H 'Content-Type: application/json' -d '{"node":"测试节点-A","servers":["8.8.8.8"]}')
chk "$R" '"ok":true' "每节点 DNS 保存 ok"
R=$(curl -s --max-time 5 $UI/api/node-dns)
chk "$R" '8.8.8.8' "每节点 DNS 回显"

# B① 泄漏检查接口：没查过时 checked=false（实测要外网，真机待验）
R=$(curl -s --max-time 5 $UI/api/leak-check)
chk "$R" '"checked":false' "泄漏检查接口：没查过时 checked=false"

# B④ 场景预设：列表 + 切均衡（会重启核心，等一下）
R=$(curl -s --max-time 5 $UI/api/presets)
chk "$R" '游戏低延迟' "场景预设列表含游戏低延迟"
R=$(curl -s --max-time 5 -X POST $UI/api/presets -H 'Content-Type: application/json' -d '{"name":"均衡"}')
chk "$R" '"ok":true' "切均衡预设 ok"
sleep 2; wait_ui
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"running":true' "切预设后代理仍在运行"

# B⑤ 链式代理：2 节点链，配置里有 dialer-proxy
R=$(curl -s --max-time 5 -X POST $UI/api/chains -H 'Content-Type: application/json' -d '{"action":"add","chain":{"name":"测试链","nodes":["测试节点-A","测试节点-B"]}}')
chk "$R" '"ok":true' "链式代理新建 ok"
R=$(curl -s --max-time 5 -X POST $UI/api/chains -H 'Content-Type: application/json' -d '{"action":"activate","name":"测试链"}')
chk "$R" '"ok":true' "链式代理启用 ok"
sleep 2
grep -q 'dialer-proxy: 测试节点-A' $CONF; ok $? "配置里链上节点写了 dialer-proxy"
R=$(curl -s --max-time 5 -X POST $UI/api/chains -H 'Content-Type: application/json' -d '{"action":"delete","name":"测试链"}')
chk "$R" '"ok":true' "链式代理删除 ok"
sleep 2
R=$(curl -s --max-time 5 -X POST $UI/api/chains -H 'Content-Type: application/json' -d '{"action":"add","chain":{"name":"坏链","nodes":["测试节点-A"]}}')
chk "$R" '2–8 个节点' "1 个节点不成链，拒绝"

# B⑦ 规则路径
R=$(curl -s --max-time 5 "$UI/api/rule-path?host=192.168.1.5")
chk "$R" '"final":"DIRECT"' "规则路径：局域网 IP 走直连"
R=$(curl -s --max-time 5 "$UI/api/rule-path?host=www.example.cn")
chk "$R" '"final":"DIRECT"' "规则路径：.cn 域名走直连"

# B⑧ 切换节点不断流：切节点前后核心 PID 不变
CORE_PID_BEFORE=$(cat /tmp/mctest-home/.config/jcclash/core/core.pid 2>/dev/null)
R=$(curl -s --max-time 5 -X POST $UI/api/select -H 'Content-Type: application/json' -d '{"name":"测试节点-B"}')
chk "$R" '"ok":true' "切节点到 B ok"
sleep 1
CORE_PID_AFTER=$(cat /tmp/mctest-home/.config/jcclash/core/core.pid 2>/dev/null)
[ "$CORE_PID_BEFORE" = "$CORE_PID_AFTER" ] && [ -n "$CORE_PID_BEFORE" ]; ok $? "切节点不断流：核心 PID 不变（$CORE_PID_BEFORE → $CORE_PID_AFTER）"
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"current":"测试节点-B"' "切节点后当前节点是 B"
R=$(curl -s --max-time 5 -X POST $UI/api/select -H 'Content-Type: application/json' -d '{"name":"测试节点-A"}')
chk "$R" '"ok":true' "切回节点 A ok"

# B⑨ 测速历史：之前测过延迟，应有留档
R=$(curl -s --max-time 5 "$UI/api/delay-history?node=测试节点-A")
chk "$R" '"ok":true' "测速历史接口 ok"
R=$(curl -s --max-time 5 $UI/api/delay-history)
chk "$R" '测试节点-A' "测速历史里有节点 A 的记录"

# B⑩ 网络变化检测 + C⑤ 本地网络卡
R=$(curl -s --max-time 5 $UI/api/local-net)
chk "$R" '"ok":true' "本地网络卡接口 ok"
chk "$R" 'interfaces' "本地网络卡返回网卡列表"
R=$(curl -s --max-time 5 $UI/api/netwatch)
chk "$R" '"ok":true' "网络变化检测接口 ok"
R=$(curl -s --max-time 5 -X POST $UI/api/netwatch -H 'Content-Type: application/json' -d '{"enabled":true}')
chk "$R" '"ok":true' "网络变化检测开启 ok"
R=$(curl -s --max-time 5 -X POST $UI/api/netwatch -H 'Content-Type: application/json' -d '{"enabled":false}')
chk "$R" '"ok":true' "网络变化检测关闭 ok"

# B⑪ 订阅差异：之前导入过订阅，应有差异记录
R=$(curl -s --max-time 5 $UI/api/sub-diff)
chk "$R" '"has_diff":true' "订阅差异：导入过就有差异记录"

# B⑫ 节点备注 + 故障转移优先级
R=$(curl -s --max-time 5 -X POST $UI/api/node-notes -H 'Content-Type: application/json' -d '{"node":"测试节点-A","note":"主力"}')
chk "$R" '"ok":true' "节点备注保存 ok"
R=$(curl -s --max-time 5 $UI/api/node-notes)
chk "$R" '主力' "节点备注回显"
R=$(curl -s --max-time 5 -X POST $UI/api/failover-order -H 'Content-Type: application/json' -d '{"order":["测试节点-B","测试节点-A"]}')
chk "$R" '"ok":true' "故障转移优先级保存 ok"
R=$(curl -s --max-time 5 $UI/api/failover-order)
chk "$R" '测试节点-B' "故障转移优先级回显"

# B⑬ 地球选节点
R=$(curl -s --max-time 5 $UI/api/globe)
chk "$R" '"ok":true' "地球接口 ok"
chk "$R" '测试节点-A' "地球接口含节点 A"

# B⑭ 游戏提示
R=$(curl -s --max-time 5 $UI/api/game-watch)
chk "$R" 'GenshinImpact.exe' "游戏列表含默认游戏"

# C① 订阅合并：用本地测试订阅合并
R=$(curl -s --max-time 10 -X POST $UI/api/sub-merge -H 'Content-Type: application/json' -d '{"urls":["http://127.0.0.1:18083/sub.yaml"],"filter":{"protocols":["socks5"]}}')
chk "$R" '"merged_count":5' "订阅合并：5 个节点"
chk "$R" '"filtered_count":2' "订阅合并：只留 socks5 剩 2 个"

# C② 协议级故障转移：A 是 socks5，备选应是不同协议
R=$(curl -s --max-time 5 "$UI/api/proto-failover?node=测试节点-A")
chk "$R" '"different_proto":true' "协议级故障转移：备选是不同协议"
chk "$R" '"current_proto":"socks5"' "协议级故障转移：当前协议 socks5"

# C③ 内存数字公开
R=$(curl -s --max-time 5 $UI/api/perf2)
chk "$R" '"ok":true' "内存数字接口 ok"
chk "$R" '100MB' "内存数字接口写明 100MB 目标"

# C④ 双模式
R=$(curl -s --max-time 5 $UI/api/proxy-mode)
chk "$R" '"mode":"sysproxy"' "双模式：当前是系统代理"
R=$(curl -s --max-time 5 -X POST $UI/api/proxy-mode -H 'Content-Type: application/json' -d '{"mode":"bogus"}')
chk "$R" 'sysproxy' "双模式：非法值拒绝并提示可选值"
R=$(curl -s --max-time 5 -X POST $UI/api/proxy-mode -H 'Content-Type: application/json' -d '{"mode":"sysproxy"}')
chk "$R" '"ok":true' "双模式：切系统代理 ok"

# C⑥ 日志面板
R=$(curl -s --max-time 5 "$UI/api/logs?q=启动")
chk "$R" '"ok":true' "日志面板接口 ok"
echo 'test-log-marker-235' >> $APPLOG
R=$(curl -s --max-time 5 "$UI/api/logs?q=test-log-marker-235")
chk "$R" 'test-log-marker-235' "日志面板关键词筛选命中"

# C⑦ Bento 布局
R=$(curl -s --max-time 5 $UI/api/bento)
chk "$R" '"ok":true' "Bento 接口 ok"
echo "$R" | grep -o '"id":"switch"' | head -1 | grep -q switch; ok $? "Bento 布局含开关卡"
R=$(curl -s --max-time 5 -X POST $UI/api/bento -H 'Content-Type: application/json' -d '{"layout":[{"id":"speed","visible":true,"wide":true,"order":0},{"id":"switch","visible":true,"wide":false,"order":1}]}')
chk "$R" '"ok":true' "Bento 布局保存 ok（缺的卡自动补齐）"
R=$(curl -s --max-time 5 $UI/api/bento)
chk "$R" '"id":"speed"' "Bento 布局回显 speed 排第一"

# C⑧ 节点地图 + 规则拖拽排序
R=$(curl -s --max-time 5 $UI/api/nodemap)
chk "$R" '节点选择' "节点地图含内置组"
chk "$R" '测试节点-A' "节点地图含节点 A"
R=$(curl -s --max-time 5 -X POST $UI/api/proxy-groups -H 'Content-Type: application/json' -d '{"action":"add","group":{"name":"测试组","type":"select","proxies":["测试节点-A"]}}')
chk "$R" '"ok":true' "建测试策略组 ok"
R=$(curl -s --max-time 5 -X POST $UI/api/nodemap -H 'Content-Type: application/json' -d '{"node":"测试节点-B","group":"测试组"}')
chk "$R" '"ok":true' "节点地图拖节点进组 ok"
R=$(curl -s --max-time 5 $UI/api/proxy-groups)
chk "$R" '测试节点-B' "拖进组后组里有 B"
R=$(curl -s --max-time 5 -X POST $UI/api/custom-rules -H 'Content-Type: application/json' -d '{"action":"add","rule":{"kind":"site","value":"a.com","action":"DIRECT"}}')
chk "$R" '"ok":true' "加自定义规则 ok（供拖拽排序用）"
R=$(curl -s --max-time 5 -X POST $UI/api/custom-rules -H 'Content-Type: application/json' -d '{"action":"add","rule":{"kind":"site","value":"b.com","action":"PROXY"}}')
chk "$R" '"ok":true' "再加一条自定义规则 ok"
R=$(curl -s --max-time 5 -X POST $UI/api/rules-order -H 'Content-Type: application/json' -d '{"order":[1,0]}')
chk "$R" '"ok":true' "规则拖拽排序 ok"
R=$(curl -s --max-time 5 $UI/api/custom-rules)
echo "$R" | grep -o '"value":"[^"]*"' | head -1 | grep -q 'b.com'; ok $? "重排后第一条是 b.com"
R=$(curl -s --max-time 5 -X POST $UI/api/rules-order -H 'Content-Type: application/json' -d '{"order":[0,0]}')
chk "$R" '无效下标' "规则排序重复下标拒绝"

# D① 规则数据源 + lite
R=$(curl -s --max-time 5 $UI/api/geodata2)
chk "$R" 'loyalsoldier' "规则数据源列表含 loyalsoldier"
R=$(curl -s --max-time 5 -X POST $UI/api/geodata2 -H 'Content-Type: application/json' -d '{"source":"meta","lite":true}')
chk "$R" '"ok":true' "lite 版设置保存 ok"
R=$(curl -s --max-time 5 -X POST $UI/api/geodata2 -H 'Content-Type: application/json' -d '{"source":"bogus"}')
chk "$R" 'meta' "非法数据源拒绝并提示可选值"
R=$(curl -s --max-time 5 -X POST $UI/api/geodata2 -H 'Content-Type: application/json' -d '{"lite":false}')
chk "$R" '"ok":true' "lite 关回 ok"

# D② 局域网同步 + iCloud 状态
R=$(curl -s --max-time 5 -X POST $UI/api/cloudsync2 -H 'Content-Type: application/json' -d '{"action":"lan-status"}')
chk "$R" '"port":18084' "局域网同步状态：端口 18084"
R=$(curl -s --max-time 5 -X POST $UI/api/cloudsync2 -H 'Content-Type: application/json' -d '{"action":"icloud-status"}')
chk "$R" '"installed":false' "iCloud 状态：沙箱没装，明确报未安装"
R=$(curl -s --max-time 5 -X POST $UI/api/cloudsync2 -H 'Content-Type: application/json' -d '{"action":"lan-serve","code":"test1234"}')
chk "$R" '"ok":true' "局域网同步开启 ok"
R=$(curl -s --max-time 5 -X POST $UI/api/cloudsync2 -H 'Content-Type: application/json' -d '{"action":"lan-push","target":"127.0.0.1","code":"test1234"}')
chk "$R" '"ok":true' "局域网同步推给本机 ok（配对码加密往返）"

# A⑩ Jump List 接口（COM 实现已在 jumplist_windows.go；Linux 下如实标仅 Windows）
R=$(curl -s --max-time 5 $UI/api/jumplist)
chk "$R" '切换到最快节点' "Jump List 接口：托盘快捷项含切最快节点"
chk "$R" '仅 Windows' "Jump List 接口：Linux 下如实标仅 Windows"
echo "$R" | grep -q '"jumplist_ready":false'; ok $? "Jump List 接口：Linux 下 jumplist_ready=false"
echo "$R" | python3 -c "import json,sys; d=json.load(sys.stdin); sys.exit(0 if len(d.get('tasks', [])) == 3 else 1)"; ok $? "Jump List 接口：任务表 3 项（打开界面/开关代理/切最快节点）"

# B⑥ 时区对齐 + WebRTC 防泄漏（开 WebRTC 会重启核心，等一下）
R=$(curl -s --max-time 5 $UI/api/tzalign)
chk "$R" '"ok":true' "时区对齐接口 ok"
R=$(curl -s --max-time 5 -X POST $UI/api/tzalign -H 'Content-Type: application/json' -d '{"webrtc_block":true}')
chk "$R" '"ok":true' "WebRTC 防泄漏开启 ok"
sleep 2
grep -q 'DOMAIN-KEYWORD,stun,REJECT' $CONF; ok $? "配置里有 WebRTC 拦截规则"
R=$(curl -s --max-time 5 -X POST $UI/api/tzalign -H 'Content-Type: application/json' -d '{"webrtc_block":false}')
chk "$R" '"ok":true' "WebRTC 防泄漏关闭 ok"
sleep 2; wait_ui
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"running":true' "关 WebRTC 后代理仍在运行"

# 32m. 界面含 v2.3.5 新卡片与视图
curl -s --max-time 5 $UI/ -o /tmp/mctest-page2.html
for needle in 'id="leakBtn"' 'id="bentoView"' 'id="nodeMapView"' 'id="globeView"' 'id="logBtn"' 'id="mergeBtn"' 'id="chainAddBtn"' 'id="presetCur"' 'id="mcpChk"' 'id="qrSubBtn"' 'id="bwBtn"' 'id="rpBtn"' 'id="pmodeCur"' 'id="gwChk"' 'id="nodeSearch"' 'id="geoSrcSel"' 'id="lanServeBtn"' 'id="openBentoBtn"' 'id="gamePromptBanner"' 'id="perfUi"' 'id="localNetBox"' 'id="dhBtn"' 'id="snAddBtn"' 'id="tsSaveBtn"'; do
  grep -q "$needle" /tmp/mctest-page2.html; ok $? "界面含 $needle"
done
grep -q '自由拼卡片' /tmp/mctest-page2.html; ok $? "界面有自由拼卡片入口"
grep -q '地球选节点' /tmp/mctest-page2.html; ok $? "界面有地球选节点入口"
if grep -q 'mihomo' /tmp/mctest-page2.html; then echo "FAIL: 界面含 mihomo 字样"; FAIL=$((FAIL+1)); else echo "PASS: 界面不含 mihomo 字样"; PASS=$((PASS+1)); fi
grep -q '真 iperf3，TCP 与 UDP 都支持' /tmp/mctest-page2.html; ok $? "界面说明是真 iperf3（TCP+UDP）"
# Jump List 的诚实说明在 /api/jumplist 接口返回里（页面上没有这串字，查接口）
R=$(curl -s --max-time 5 $UI/api/jumplist)
echo "$R" | grep -q 'COM'; ok $? "接口说明 Jump List 走 COM（真机待验）"

# 收尾：把本节改过的开关恢复默认，免得影响后面的退出
curl -s --max-time 5 -X POST $UI/api/settings -H 'Content-Type: application/json' -d '{"traffic_switch_enabled":false,"traffic_switch_mb":500}' >/dev/null
curl -s --max-time 5 -X POST $UI/api/node-dns -H 'Content-Type: application/json' -d '{"node":"测试节点-A","servers":[]}' >/dev/null
curl -s --max-time 5 -X POST $UI/api/node-notes -H 'Content-Type: application/json' -d '{"node":"测试节点-A","note":""}' >/dev/null
curl -s --max-time 5 -X POST $UI/api/proxy-groups -H 'Content-Type: application/json' -d '{"action":"delete","name":"测试组"}' >/dev/null
curl -s --max-time 5 -X POST $UI/api/custom-rules -H 'Content-Type: application/json' -d '{"action":"delete","index":0}' >/dev/null
curl -s --max-time 5 -X POST $UI/api/custom-rules -H 'Content-Type: application/json' -d '{"action":"delete","index":0}' >/dev/null
sleep 2

# 28. iperf3 真测速（v2.3.5）：经节点 A 的 SOCKS5 中继测本地 iperf3 服务端
# 先选 A（活节点），再测；TCP 必须通，UDP 沙箱可能拦（见下）。
curl -s --max-time 5 -X POST $UI/api/select -H 'Content-Type: application/json' -d '{"name":"测试节点-A"}' >/dev/null
R=$(curl -s --max-time 5 $UI/api/iperf3)
chk "$R" '"binary_ready":false' "iperf3：首次 GET 时二进制还没下好"
chk "$R" 'iperf.he.net' "iperf3：公开服务器列表含 he.net（scottlinux 已下线，换 moji.fr）"
chk "$R" 'iperf3.moji.fr' "iperf3：公开服务器列表含 moji.fr"
R=$(curl -s --max-time 120 -X POST $UI/api/iperf3 -H 'Content-Type: application/json' -d '{"server":"127.0.0.1","port":5201,"seconds":3}')
echo "$R" | python3 -c "import json,sys; d=json.load(sys.stdin); r=d.get('result',{}); sys.exit(0 if d.get('ok') and r.get('method')=='iperf3-tcp' and r.get('through_proxy') and r.get('down_mbps',0)>0 and r.get('up_mbps',0)>0 else 1)"; ok $? "iperf3 TCP：经节点 A 测本地服务端，下行/上行都有数（$R）"
R=$(curl -s --max-time 5 $UI/api/iperf3)
chk "$R" '"binary_ready":true' "iperf3：下载后二进制已就绪（验过哈希）"
chk "$R" '"tested":true' "iperf3：GET 回显上次结果"
# UDP：沙箱拦未连接 UDP 套接字 sendto，中继与 mihomo 的 UDP 路径可能被拦；
# 通了就断言方法与丢包字段，不通则如实记待验、不计失败。
R=$(curl -s --max-time 120 -X POST $UI/api/iperf3 -H 'Content-Type: application/json' -d '{"server":"127.0.0.1","port":5201,"seconds":3,"udp":true}')
echo "$R" | python3 -c "import json,sys; d=json.load(sys.stdin); r=d.get('result',{}); sys.exit(0 if d.get('ok') and r.get('method')=='iperf3-udp' and 'lost_percent' in r else 1)" && { echo "PASS: iperf3 UDP：经节点 A 测通，含丢包率"; PASS=$((PASS+1)); } || echo "NOTE: iperf3 UDP 沙箱未通（$R），标待验，不计失败"

# 33. v2.3.7 新功能（FlClash 借鉴 + 四语）
# 33a. RPC 方法表与 core.hello
R=$(curl -s --max-time 5 $UI/api/rpc/methods)
chk "$R" 'convert.encodeLinks' "RPC 方法表含 convert.encodeLinks"
chk "$R" 'delay.test' "RPC 方法表含 delay.test"
R=$(curl -s --max-time 5 -X POST $UI/api/rpc -H 'Content-Type: application/json' -d '{"method":"core.hello","params":{}}')
chk "$R" '"version":"v2.9.0"' "RPC core.hello 返回 v2.9.0"
R=$(curl -s --max-time 5 -X POST $UI/api/rpc -H 'Content-Type: application/json' -d '{"method":"mesh.status","params":{}}')
chk "$R" '"ok":false' "RPC 未注册方法 mesh.status 报未知（不编造）"
# 33b. 配置检查：未知键点名
R=$(curl -s --max-time 5 -X POST $UI/api/config-check -H 'Content-Type: application/json' -d '{"yaml":"mixed-port: 7890\nsome-unknown-key: 1\n"}')
chk "$R" 'some-unknown-key' "配置检查点名未知键"
# 33c. 转换：分享链接解码
R=$(curl -s --max-time 5 -X POST $UI/api/convert -H 'Content-Type: application/json' -d '{"action":"decode","content":"socks5://127.0.0.1:18081#测试节点-A"}')
chk "$R" '测试节点-A' "convert.decodeLinks 解出节点"
# 33d. 测速队列：入队 + 全部取消
R=$(curl -s --max-time 5 -X POST $UI/api/delay-queue -H 'Content-Type: application/json' -d '{"action":"enqueue","nodes":["测试节点-A"]}')
chk "$R" '"ok":true' "测速队列入队 ok"
R=$(curl -s --max-time 5 $UI/api/delay-queue)
chk "$R" '测试节点-A' "测速队列状态含入队节点"
R=$(curl -s --max-time 5 -X POST $UI/api/delay-queue -H 'Content-Type: application/json' -d '{"action":"cancel_all"}')
chk "$R" '"ok":true' "测速队列全部取消 ok"
# 33e. 内存看门狗状态
R=$(curl -s --max-time 5 $UI/api/mem-watchdog)
chk "$R" '"level"' "内存看门狗状态含级别"
chk "$R" '"warn_mb":300' "内存看门狗 warn 阈值 300MB"
# 33f. 地理数据库回显：内置精简版（33f 的 lite 断言已挪到 7a；这里
# 30k 早已从 GitHub 更新过完整版，variant 应是 full）
R=$(curl -s --max-time 5 $UI/api/geodata)
chk "$R" 'meta-rules-dat' "地理数据库回显含 meta-rules-dat 来源"
chk "$R" '"variant":"full"' "规则订阅更新后地理库已是完整版"
chk "$R" '"geosite_bytes":207592' "精简版 geosite 大小 207592 字节（内嵌常量，更新后不变）"
# 33f2. 完整版地理库手动更新（v2.3.7）：后台下载被上面压到 3600 秒，
# 这里手动触发一次真下载（meta-rules-dat，约 13MB），验完整版能下
# 下来并切过去；规则模式下更新会重启核心，等界面回来再断言
R=$(curl -s --max-time 180 -X POST $UI/api/geodata2 -H 'Content-Type: application/json' -d '{"update":true}')
chk "$R" '"ok":true' "手动更新完整版地理库 ok"
wait_ui
R=$(curl -s --max-time 5 $UI/api/geodata2)
chk "$R" '"variant":"full"' "手动更新后地理库切到完整版"
S=$(curl -s --max-time 5 $UI/api/status)
chk "$S" '"running":true' "地理库更新重启后代理仍在运行"
# 33g. 语言：默认跟随系统 + 手动四语
R=$(curl -s --max-time 5 $UI/api/language)
chk "$R" '"language":"system"' "语言默认跟随系统"
R=$(curl -s --max-time 5 $UI/api/i18n)
chk "$R" '"lang":"zh"' "默认语言环境下 i18n 返回中文包"
R=$(curl -s --max-time 5 -X POST $UI/api/language -H 'Content-Type: application/json' -d '{"language":"ja"}')
chk "$R" '"effective":"ja"' "语言手动选日语生效"
R=$(curl -s --max-time 5 $UI/api/i18n)
chk "$R" 'プロキシ' "切日语后 i18n 返回日语包"
R=$(curl -s --max-time 5 -X POST $UI/api/language -H 'Content-Type: application/json' -d '{"language":"es"}')
chk "$R" '"effective":"es"' "语言手动选西语生效"
R=$(curl -s --max-time 5 $UI/api/i18n)
chk "$R" 'El proxy' "切西语后 i18n 返回西语包"
R=$(curl -s --max-time 5 -X POST $UI/api/language -H 'Content-Type: application/json' -d '{"language":"system"}')
chk "$R" '"effective":"zh"' "语言设回跟随系统后恢复中文"
# 33h. 更新兜底文案：下载接口返回 release 链接（用当前 tag，不写死版本）
R=$(curl -s --max-time 5 $UI/api/app-update/progress)
chk "$R" '"ok":true' "更新进度接口 ok"
# 33i. MITM（v2.3.7 第 9 项）：CA 生成 → 确认安装 → 开关 → 模块 → 经 MITM 的流量
R=$(curl -s --max-time 5 $UI/api/mitm)
chk "$R" '"running":false' "MITM 初始未运行"
chk "$R" '"ca_exists":false' "MITM 初始无 CA"
R=$(curl -s --max-time 5 -X POST $UI/api/mitm -H 'Content-Type: application/json' -d '{"action":"generate-ca"}')
chk "$R" '"ok":true' "MITM 生成 CA ok"
chk "$R" 'fingerprint' "MITM 生成 CA 返回指纹"
R=$(curl -s --max-time 5 -X POST $UI/api/mitm -H 'Content-Type: application/json' -d '{"action":"set-enabled","enabled":true}')
chk "$R" '"running":false' "没确认安装 CA 时开 MITM 不运行"
R=$(curl -s --max-time 5 -X POST $UI/api/mitm -H 'Content-Type: application/json' -d '{"action":"mark-ca-installed","installed":true}')
chk "$R" '"running":true' "确认安装 CA 后 MITM 运行"
chk "$R" '127.0.0.1:18089' "MITM 监听 127.0.0.1:18089"
R=$(curl -s --max-time 5 -X POST $UI/api/mitm -H 'Content-Type: application/json' -d '{"action":"add-module","name":"e2e-去广告","content":"[MITM]\nhostname = api.example.com\n\n[URL Rewrite]\n^https?://api\\.example\\.com/v1/ads - reject-200\n"}')
chk "$R" '"status":"ok"' "MITM 导入模块状态 ok"
R=$(curl -s --max-time 5 $UI/api/mitm)
chk "$R" 'e2e-去广告' "MITM 模块列表含新模块"
# 经 MITM 代理访问本地目标站（无规则时原样转发，上行走核心 SOCKS5）
OUT=$(curl -s --max-time 15 -x http://127.0.0.1:18089 http://127.0.0.1:18082/test.txt)
[ "$OUT" = "hello-from-target" ]; ok $? "经 MITM 代理访问目标站通（上行走核心）"
R=$(curl -s --max-time 5 -X POST $UI/api/mitm -H 'Content-Type: application/json' -d '{"action":"remove-module","name":"e2e-去广告"}')
chk "$R" '"ok":true' "MITM 删除模块 ok"
R=$(curl -s --max-time 5 -X POST $UI/api/mitm -H 'Content-Type: application/json' -d '{"action":"set-enabled","enabled":false}')
chk "$R" '"running":false' "关 MITM 后代理停掉"
R=$(curl -s --max-time 5 $UI/api/mitm)
chk "$R" '"running":false' "MITM 关后状态未运行"
# 界面含 MITM 入口
for needle in 'id="mitmStatus"' 'id="mitmGenBtn"' 'id="mitmChk"' 'id="mitmAddBtn"'; do
  grep -q "$needle" /tmp/mctest-page2.html; ok $? "界面含 $needle"
done
# 33j. 组网（v2.3.7 第 8 项）：helper 缺失时如实报，不假装连上
R=$(curl -s --max-time 5 $UI/api/mesh)
chk "$R" '"helper":"missing"' "组网 helper 缺失时如实报 missing"
chk "$R" '"connected":false' "组网 helper 缺失时不显示已连接"
chk "$R" '未启动' "组网 helper 缺失时状态未启动"
# 界面含组网入口
for needle in 'id="meshStatus"' 'id="meshDlBtn"' 'id="meshLoginBtn"' 'id="meshAuthKey"'; do
  grep -q "$needle" /tmp/mctest-page2.html; ok $? "界面含 $needle"
done

# 29. 退出程序
curl -s --max-time 5 -X POST $UI/api/quit >/dev/null
QUIT_OK=0
for i in $(seq 1 5); do sleep 1; kill -0 $APP_PID 2>/dev/null || { QUIT_OK=1; break; }; done
[ "$QUIT_OK" = 1 ]; ok $? "退出后进程结束"

# 清理 TUN 残留（以防万一）
ip link del Meta 2>/dev/null
ip route del 0.0.0.0/1 2>/dev/null
ip route del 128.0.0.0/1 2>/dev/null

kill $WWW_PID $SRV_PID $SUB_PID 2>/dev/null
pkill -f "iperf3 -s -p 5201" 2>/dev/null
echo "=============================="
echo "PASS=$PASS FAIL=$FAIL"
[ $FAIL -eq 0 ] && echo "全部通过" || echo "有失败项，见上"
exit $FAIL
