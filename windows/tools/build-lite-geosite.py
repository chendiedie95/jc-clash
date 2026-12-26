#!/usr/bin/env python3
"""生成 JCGo 精简版 geosite.dat（v2.3.7）。

输入（都从 MetaCubeX/meta-rules-dat 的 releases/download/latest/ 下）：
  - geosite-lite.dat：官方 lite 版，24 类（含 CN、PRIVATE，不含广告类）
  - geosite.dat：完整版，只取其中的 CATEGORY-ADS-ALL 一类（广告拦截要用）
输出：app/geodata/geosite-jcgo-lite.dat（25 类），附 SHA256。

只做字节级拼接：按 protobuf 顶层字段切出每条 GeoSite 记录的原始字节，
lite 的 24 条原样保留，再把完整版的 CATEGORY-ADS-ALL 那条原样追加，
不重编任何字段，所以不会改坏域名数据。跑完用 mihomo -t 验：
  ./core/mihomo-linux -t -d <放 geosite.dat + geoip.metadb 的目录> -f <config>
"""
import hashlib
import os
import sys
import urllib.request

BASE = "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/"
OUT = os.path.join(os.path.dirname(__file__), "..", "app", "geodata",
                   "geosite-jcgo-lite.dat")
EXPECTED_LITE_SHA256 = "b8c5706889a8ad4a48662e84b14a4d35abf0b10de47c85c94febfad841150af5"
EXPECTED_OUT_SHA256 = "98bba6c04966a9c8335ada62c68ca62e090175b839dbcac165a4615df85ce607"


def varint(n):
    out = b""
    while True:
        x = n & 0x7F
        n >>= 7
        if n:
            out += bytes([x | 0x80])
        else:
            out += bytes([x])
            return out


def read_varint(b, i):
    r = 0
    s = 0
    while True:
        x = b[i]
        i += 1
        r |= (x & 0x7F) << s
        if not (x & 0x80):
            return r, i
        s += 7


def top_fields(b):
    """切 protobuf 顶层字段，返回 [(field_no, wire_type, value)]。"""
    i = 0
    out = []
    while i < len(b):
        tag, i = read_varint(b, i)
        fn, wt = tag >> 3, tag & 7
        if wt == 0:
            v, i = read_varint(b, i)
            out.append((fn, wt, v))
        elif wt == 2:
            ln, i = read_varint(b, i)
            out.append((fn, wt, b[i:i + ln]))
            i += ln
        else:
            raise ValueError(f"unexpected wire type {wt}")
    return out


def get_code(entry):
    for fn, wt, v in top_fields(entry):
        if fn == 1:
            return v.decode()
    return "?"


def fetch(name):
    url = BASE + name
    print(f"下载 {url} ...")
    with urllib.request.urlopen(url, timeout=120) as r:
        return r.read()


def sha256(b):
    return hashlib.sha256(b).hexdigest()


def main():
    lite = fetch("geosite-lite.dat")
    if sha256(lite) != EXPECTED_LITE_SHA256:
        print(f"geosite-lite.dat 哈希不对：{sha256(lite)}，"
              f"预期 {EXPECTED_LITE_SHA256}（上游可能更新了版本）",
              file=sys.stderr)
        sys.exit(1)
    full = fetch("geosite.dat")
    lite_entries = [(get_code(v), v)
                    for fn, wt, v in top_fields(lite) if fn == 1]
    full_entries = {get_code(v): v
                    for fn, wt, v in top_fields(full) if fn == 1}
    if "CATEGORY-ADS-ALL" not in full_entries:
        print("完整版里找不到 CATEGORY-ADS-ALL", file=sys.stderr)
        sys.exit(1)
    out = b""
    for code, raw in lite_entries:
        out += varint((1 << 3) | 2) + varint(len(raw)) + raw
    ads = full_entries["CATEGORY-ADS-ALL"]
    out += varint((1 << 3) | 2) + varint(len(ads)) + ads
    print(f"lite {len(lite_entries)} 类 + CATEGORY-ADS-ALL "
          f"({len(ads)} 字节) = {len(out)} 字节")
    if sha256(out) != EXPECTED_OUT_SHA256:
        print(f"输出哈希 {sha256(out)} 与 LITE.md 里的 "
              f"{EXPECTED_OUT_SHA256} 不一致：上游数据变了，"
              "核对后再更新 LITE.md 与本脚本的预期值",
              file=sys.stderr)
        sys.exit(1)
    with open(OUT, "wb") as f:
        f.write(out)
    print(f"已写 {OUT} ({len(out)} 字节)，SHA256 {sha256(out)}")


if __name__ == "__main__":
    main()
