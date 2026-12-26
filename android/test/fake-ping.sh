#!/bin/sh
# 假 ping：只给 DelayMethodsTest 的 ICMP 单测用。
# 不管参数是什么，都输出一段固定的 ping 结果（平均 12.3ms），退出 0。
# 真机上不用它，真机调的是 /system/bin/ping。
echo "PING 203.0.113.10 (203.0.113.10) 56(84) bytes of data."
echo "64 bytes from 203.0.113.10: icmp_seq=1 ttl=50 time=11.1 ms"
echo "64 bytes from 203.0.113.10: icmp_seq=2 ttl=50 time=12.3 ms"
echo "64 bytes from 203.0.113.10: icmp_seq=3 ttl=50 time=13.5 ms"
echo ""
echo "--- 203.0.113.10 ping statistics ---"
echo "3 packets transmitted, 3 received, 0% packet loss, time 2002ms"
echo "rtt min/avg/max/mdev = 11.100/12.300/13.500/0.980 ms"
exit 0
