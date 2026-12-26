#!/bin/sh
# 假 ping（失败版）：只给 DelayMethodsTest 的 ICMP 单测用。
# 模拟没 root 发不了 ping：报权限错误，退出 1。
echo "ping: socket: Operation not permitted"
exit 1
