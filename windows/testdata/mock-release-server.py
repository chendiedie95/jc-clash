#!/usr/bin/env python3
"""模拟 mihomo 官方 GitHub release + 核心下载镜像站，供核心自动更新测试用。

场景文件 /tmp/mock-release-scenario.txt：
  第 1 行：<tag> <good|bad|badsha|404|flaky>   全源默认值（旧格式 "v9.9.9 good" 仍可用）
  之后每行：<源> <同上>                       单源覆盖，源名 pages|jian|github|vercel
例如：
  v9.9.10 badsha        -> 全源都是错哈希
  v9.9.10 badsha
  pages badsha
  jian good             -> Pages 哈希对不上、jian 好包（回落成功）
  v9.9.12 404
  pages 404
  jian 404
  github flaky
  vercel good           -> 前三源失败、Vercel 好包（回落成功）

每源行为（kind）：
  good        包是当前核心二进制的 gzip，.sha256 是正确哈希
  bad         包是文本文件的 gzip（哈希对得上，但启动失败，应回滚）
  badsha      包是好包，哈希文件里是错的哈希（应换下一个源）
  404         包与哈希文件都 404（应换下一个源）
  flaky       只对 GitHub 官方源有意义：每次下包轮流返回两份不同的内容，
              两次下载比对不上（应换下一个源）；镜像源上当 good 处理

注意：mihomo v1.19.35 的 release 里没有 checksums 文件（127 个资产全筛过，
含 checksum/sha/sum 字样的只有 version.txt），所以 GitHub 官方源不走
checksums.txt——/releases/download/<tag>/checksums.txt 在这里恒返回 404，
GitHub 源走“下载两次比对哈希”验真。

GET /releases/latest
  -> 302，Location: http://127.0.0.1:18090/releases/tag/<tag>（和 GitHub 真站一样走跳转）
GET /pages/mihomo-linux-amd64-<tag>.gz[.sha256]
GET /jian/mihomo-linux-amd64-<tag>.gz[.sha256]
GET /vercel/mihomo-linux-amd64-<tag>.gz[.sha256]
GET /releases/download/<tag>/mihomo-linux-amd64-<tag>.gz
GET /releases/download/<tag>/checksums.txt  -> 恒 404（真 release 里没有这个文件）
"""
import gzip
import hashlib
import http.server
import os

PORT = 18090
SCENARIO_FILE = "/tmp/mock-release-scenario.txt"
CORE_BIN = "/home/hatch/workspace/mini-clash-windows/app/core/mihomo-linux"
SOURCES = ("pages", "jian", "github", "vercel")


def scenario():
    """返回 (tag, {源: kind})；没写场景文件时默认 v9.9.9 全源 good。"""
    tag, default_kind, overrides = "v9.9.9", "good", {}
    try:
        with open(SCENARIO_FILE) as f:
            lines = [ln.split() for ln in f.read().strip().splitlines() if ln.strip()]
    except FileNotFoundError:
        lines = []
    if lines:
        tag = lines[0][0]
        if len(lines[0]) >= 2:
            default_kind = lines[0][1]
        for parts in lines[1:]:
            if len(parts) >= 2 and parts[0] in SOURCES:
                overrides[parts[0]] = parts[1]
    return tag, {s: overrides.get(s, default_kind) for s in SOURCES}


def asset_bytes(kind):
    if kind == "bad":
        return gzip.compress(b"this is not a mihomo binary, just text\n")
    # 好包只压一次并缓存：之前每次请求现压 62MB 核心要 35-46 秒
    #（2026-12-21 实测）。
    global _GOOD_GZ
    if _GOOD_GZ is None:
        with open(CORE_BIN, "rb") as f:
            _GOOD_GZ = gzip.compress(f.read())
    return _GOOD_GZ


_GOOD_GZ = None
_FLAKY_COUNT = 0


def sha256_hex(data):
    return hashlib.sha256(data).hexdigest()


class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def send_bytes(self, body, ctype="application/octet-stream"):
        self.send_response(200)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        tag, kinds = scenario()
        asset_name = "mihomo-linux-amd64-%s.gz" % tag
        if self.path == "/releases/latest":
            self.send_response(302)
            self.send_header("Location", "http://127.0.0.1:%d/releases/tag/%s" % (PORT, tag))
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        # 镜像源：/pages|/jian|/vercel/<包名>[.sha256]
        for src in ("pages", "jian", "vercel"):
            prefix = "/%s/%s" % (src, asset_name)
            if self.path == prefix:
                self.serve_asset(kinds[src], flaky=False)
                return
            if self.path == prefix + ".sha256":
                self.serve_sha(kinds[src], asset_name)
                return
        # GitHub 官方源：/releases/download/<tag>/<包名>（走下载两次比对哈希）
        if self.path == "/releases/download/%s/%s" % (tag, asset_name):
            self.serve_asset(kinds["github"], flaky=True)
            return
        # 真 release 里没有 checksums.txt，恒 404
        self.send_response(404)
        self.end_headers()

    def serve_asset(self, kind, flaky):
        if kind == "404":
            self.send_response(404)
            self.end_headers()
            return
        if kind == "flaky" and flaky:
            # 每次请求轮流返回两份不同的内容，两次下载一定对不上
            global _FLAKY_COUNT
            _FLAKY_COUNT += 1
            if _FLAKY_COUNT % 2 == 0:
                self.send_bytes(gzip.compress(b"flaky alternate payload, not the core\n"), "application/gzip")
                return
        self.send_bytes(asset_bytes(kind), "application/gzip")

    def serve_sha(self, kind, asset_name):
        if kind == "404":
            self.send_response(404)
            self.end_headers()
            return
        body = asset_bytes(kind)
        if kind == "badsha":
            digest = sha256_hex(b"something else entirely")
        else:
            digest = sha256_hex(body)
        self.send_bytes(("%s  %s\n" % (digest, asset_name)).encode(), "text/plain")


if __name__ == "__main__":
    http.server.HTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
