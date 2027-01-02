#!/usr/bin/env python3
"""模拟 JC Clash 自己的 GitHub release，供应用内自动更新测试用。

场景文件 /tmp/mock-app-release-scenario.txt，每行一个场景，格式：
  <tag> <good|bad|same|wrongversion|badsha>
例如：v9.9.9 good  -> 最新版 v9.9.9，JCClash.exe 是假文件，.sha256 是正确哈希
      v9.9.10 bad -> 最新版 v9.9.10，.sha256 里是错的哈希（应拒绝安装）
      v2.2 same   -> 最新版就是当前版，无更新
      v9.9.11 wrongversion -> 最新版 v9.9.11，哈希对得上，但 exe 里嵌的
        版本号是旧的（v9.9.8，应拒绝安装并换下一个源）
      v9.9.12 badsha -> 最新版 v9.9.12，.sha256 文件是垃圾、解析失败
        （v2.3.6 起应记原因换下一个源，不直接取消）

good/wrongversion/badsha 的 exe 是 shell 脚本：跑 --version 就报版本号
（v2.3.6 起更新器下载后跑 --version 验版本号；Linux 测试版就是这么验的）。

GET /releases/latest
  -> 302，Location: http://127.0.0.1:18091/releases/tag/<tag>（和 GitHub 真站一样走跳转）
GET /releases/download/<tag>/JCClash.exe
  -> 假 exe 文件内容
GET /releases/download/<tag>/JCClash.exe.sha256
  -> "<sha256>  JCClash.exe\n"（good/wrongversion 时是真哈希，bad 时是错哈希，
     badsha 时是垃圾内容）
"""
import hashlib
import http.server

PORT = 18091
SCENARIO_FILE = "/tmp/mock-app-release-scenario.txt"


def scenario():
    try:
        with open(SCENARIO_FILE) as f:
            parts = f.read().strip().split()
        if len(parts) >= 2:
            return parts[0], parts[1]
    except FileNotFoundError:
        pass
    return "v9.9.9", "good"


def fake_exe(tag, kind="good"):
    if kind in ("good", "badsha"):
        # 可执行的假 exe：跑 --version 报本版号（v2.3.6 起更新器靠它验版本号）
        return ('#!/bin/sh\nif [ "$1" = "--version" ]; then echo "%s"; fi\n' % tag).encode()
    if kind == "wrongversion":
        # 哈希自洽、但里面嵌的是旧版本号（模拟缓存里的旧包）
        return b'#!/bin/sh\nif [ "$1" = "--version" ]; then echo "v9.9.8"; fi\n'
    return ("JCClash fake exe %s\n" % tag).encode() * 100


class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        tag, kind = scenario()
        if self.path == "/releases/latest":
            self.send_response(302)
            self.send_header("Location", "http://127.0.0.1:%d/releases/tag/%s" % (PORT, tag))
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        if self.path in ("/releases/download/%s/JCGO.exe" % tag,
                         "/releases/download/%s/JCClash.exe" % tag):
            body = fake_exe(tag, kind)
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path in ("/releases/download/%s/JCGO.exe.sha256" % tag,
                         "/releases/download/%s/JCClash.exe.sha256" % tag):
            if kind == "bad":
                digest = hashlib.sha256(b"something else entirely").hexdigest()
                body = ("%s  JCClash.exe\n" % digest).encode()
            elif kind == "badsha":
                body = b"not a hash file\n"
            else:
                digest = hashlib.sha256(fake_exe(tag, kind)).hexdigest()
                body = ("%s  JCClash.exe\n" % digest).encode()
            self.send_response(200)
            self.send_header("Content-Type", "text/plain")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        self.send_response(404)
        self.end_headers()


if __name__ == "__main__":
    http.server.HTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
