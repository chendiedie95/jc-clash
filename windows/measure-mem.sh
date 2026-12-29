#!/bin/bash
# measure-mem.sh：沙箱内存基线测量（v2.3.5）。
# 用 e2e 同款假环境（本地目标站 + mihomo 出口 + 假订阅）启动 Linux 测试版，
# 开代理、等稳态后采样界面进程 + 核心进程的常驻内存（VmRSS），
# 再调 /api/perf2 交叉核对。只测量，不改代码。
# 用法：bash measure-mem.sh [采样间隔秒，默认 20] [采样次数，默认 3]
set -u
export HOME=/tmp/mcmem-home
INTERVAL=${1:-20}
ROUNDS=${2:-3}
rm -rf /tmp/mcmem-home /tmp/mcmem-server /tmp/mcmem-www /tmp/mcmem-sub
mkdir -p /tmp/mcmem-home /tmp/mcmem-server /tmp/mcmem-www /tmp/mcmem-sub
APP_BIN=/tmp/jcclash-linux
UI=http://127.0.0.1:18080
CONF=/tmp/mcmem-home/.config/jcclash/core/config.yaml

cleanup() {
  kill $APP_PID $WWW_PID $SRV_PID $SUB_PID 2>/dev/null
  pkill -f "mihomo -d /tmp/mcmem-home" 2>/dev/null
  pkill -f "mihomo-linux -d /tmp/mcmem-server" 2>/dev/null
}
trap cleanup EXIT

echo "hello-from-target" > /tmp/mcmem-www/test.txt
python3 -m http.server 18082 --bind 127.0.0.1 --directory /tmp/mcmem-www >/tmp/mcmem-www.log 2>&1 &
WWW_PID=$!
cat > /tmp/mcmem-server/config.yaml <<'EOF'
mixed-port: 18081
allow-lan: true
mode: global
log-level: warning
proxy-groups:
  - name: GLOBAL
    type: select
    proxies: [DIRECT]
EOF
/home/hatch/workspace/mini-clash-windows/app/core/mihomo-linux -d /tmp/mcmem-server >/tmp/mcmem-server.log 2>&1 &
SRV_PID=$!
sleep 2
cat > /tmp/mcmem-sub/sub.yaml <<'EOF'
proxies:
  - name: 测试节点-A
    type: socks5
    server: 127.0.0.1
    port: 18081
  - name: 测试节点-B
    type: socks5
    server: 127.0.0.1
    port: 18081
EOF
python3 -m http.server 18083 --bind 127.0.0.1 --directory /tmp/mcmem-sub >/tmp/mcmem-sub.log 2>&1 &
SUB_PID=$!
sleep 1

JCCLASH_NO_WATCHDOG=1 JCCLASH_DELAY_URL=http://127.0.0.1:18082/test.txt $APP_BIN >/tmp/mcmem-app.log 2>&1 &
APP_PID=$!
for i in $(seq 1 30); do curl -s --max-time 2 $UI/api/status >/dev/null 2>&1 && break; sleep 0.5; done
curl -s --max-time 10 -X POST $UI/api/subscription -H 'Content-Type: application/json' -d '{"url":"http://127.0.0.1:18083/sub.yaml"}' >/dev/null
sleep 1
curl -s --max-time 10 -X POST $UI/api/power -H 'Content-Type: application/json' -d '{"on":true}' >/dev/null
echo "代理已开，等稳态 ${INTERVAL}s…"
sleep $INTERVAL

rss_kb() { # $1=pid → VmRSS KB，读不到返回 0
  awk '/VmRSS:/ {print $2}' /proc/$1/status 2>/dev/null || echo 0
}
core_pid() { cat /tmp/mcmem-home/.config/jcclash/core/core.pid 2>/dev/null; }

echo "采样（界面进程 RSS / 核心进程 RSS / 合计，单位 MB）："
for i in $(seq 1 $ROUNDS); do
  UI_KB=$(rss_kb $APP_PID)
  CORE_PID=$(core_pid)
  CORE_KB=$(rss_kb $CORE_PID)
  UI_MB=$((UI_KB/1024)); CORE_MB=$((CORE_KB/1024)); TOT_MB=$((UI_MB+CORE_MB))
  echo "  第${i}次：界面 ${UI_MB}MB（pid $APP_PID） 核心 ${CORE_MB}MB（pid $CORE_PID） 合计 ${TOT_MB}MB"
  [ $i -lt $ROUNDS ] && sleep $INTERVAL
done
echo "--- /api/perf2 ---"
curl -s --max-time 5 $UI/api/perf2
echo
echo "--- /api/perf ---"
curl -s --max-time 5 $UI/api/perf
echo
curl -s --max-time 5 -X POST $UI/api/quit >/dev/null
sleep 2
echo "测量结束"
