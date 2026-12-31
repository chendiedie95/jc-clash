#!/bin/bash
# JCGo v2.3.4 构建脚本（Linux 下交叉编译 Windows exe + Linux 测试版）
# wintun.dll 已用 go:embed 嵌进 exe，启动时释放到核心目录，不再单独发布
set -e
cd "$(dirname "$0")/app"
export PATH=/home/hatch/workspace/go/bin:/home/hatch/go/bin:$PATH # 2026-12-31：/home/hatch/go/bin/go 是 trimmed 旧版（无 GOROOT、版本不够 go 1.27），优先用 ~/workspace/go/bin/go 1.27.5；其余工具（wails/gobind 等）仍走 /home/hatch/go/bin
# UPX 不在系统 PATH 里（/usr/bin 下的会在 VM 重启后丢），用持久目录里的；
# 找不到就明确报错，不静默跳过压缩
if [ -x /home/hatch/workspace/upx-bin/upx ]; then
  export PATH=/home/hatch/workspace/upx-bin:$PATH
else
  echo "警告：~/workspace/upx-bin/upx 不存在，UPX 压缩将被跳过" >&2
fi
export GOPATH=/home/hatch/go
export CGO_ENABLED=0
# 2b 步骤 ①：app/go.mod 用 replace 指到本地 ~/workspace/jc-core（自研核
# 抽象层 coreapi 包）；构建机上该目录必须存在，否则 go build 在解析依赖时
# 就失败。发版前再定走 replace 还是独立版本号（见 DESIGN.md §5.1）。
if [ ! -d ../../jc-core/coreapi ]; then
  echo "构建失败：找不到 jc-core（app/go.mod 用 replace 指到 ../../jc-core）" >&2
  exit 1
fi

# v2.3.5：核心与分流数据库以压缩后内嵌。构建前重算 .xz（xz -9 -e，
# 保证可复现），原始文件留在仓里；.xz 漂移会被 xzembed_test.go 拦住。
# v2.3.7：地理库只嵌精简版（geosite-jcgo-lite.dat + geoip-lite.metadb，
# xz 合计约 141KB；完整版 gzip 合计 5.6MB，嵌进去 UPX 后仍有 29.8 MiB，
# 放不回 Cloudflare Pages 25 MiB 上限）。完整版首次启动时后台下载。
# 压缩算法说明（2026-12-22 沙箱实测，见 app/xzembed.go）：
#   gzip -9 压 Windows 核心得 21,452,625 字节；zopfli --i15（5 分 37 秒）
#   只多省 3,684 字节——gzip 在这份二进制上已接近最优，zopfli 不值得；
#   xz -9 -e（50 秒）得 15,633,368 字节，省 5,819,257 字节。
#   没有 xz 这个切换，UPX 后的 exe 是 26,325,504 字节，超 25 MiB 上限
#   111,104 字节，MITM 再嵌进来还要再超约 0.8 MiB，怎么都压不下去。
# 保护：xz 找不到时构建直接失败，绝不静默回落到 gzip（回落了 exe 一定
# 超 25 MiB 上限，末尾的体积门也会失败，不如早点报错）；xzembed_test.go 的
# TestXzPayloadProtection 还会在单测里拦住 gzip 冒充 xz 的载荷。
# xz 优先用持久目录里的（/usr/bin 下的 apt 安装会在 VM 重启后丢，见 AGENTS.md），
# 再找系统 PATH 里的。
if [ -x /home/hatch/workspace/xz-bin/xz ]; then
  XZ=/home/hatch/workspace/xz-bin/xz
elif command -v xz >/dev/null; then
  XZ=xz
else
  echo "构建失败：找不到 xz（载荷必须用 xz -9 -e 压，gzip 压完超 25 MiB 上限）；请先装 xz：apt-get install xz-utils，并拷一份到 ~/workspace/xz-bin/xz" >&2
  exit 1
fi
echo "== 生成内嵌 .xz 载荷（xz -9 -e，用 $XZ） =="
"$XZ" -9 -e -k -f core/mihomo-linux core/win/mihomo-windows-amd64.exe geodata/geosite-jcgo-lite.dat geodata/geoip-lite.metadb
ls -la core/mihomo-linux.xz core/win/mihomo-windows-amd64.exe.xz geodata/*.xz

echo "== Linux 测试版（-s -w 裁剪） =="
GOOS=linux go build -trimpath -ldflags "-s -w" -o /tmp/jcclash-linux .
ls -la /tmp/jcclash-linux

echo "== Windows 版（-s -w + windowsgui，单文件，wintun.dll 已内嵌） =="
# v2.7.1：exe 嵌版本信息（公司名/产品名/版本号/描述）+ 图标，走 goversioninfo。
# 免签名路线的主力：没签名的 exe 若连版本信息都没有，最容易被杀软启发式拦截。
# versioninfo.json 是源头（发版时改里面的版本号），.syso 每次构建重生成；
# 工具缺失时构建直接失败，不静默出一个没元数据的 exe。
GOVI=/home/hatch/workspace/goversioninfo/bin/goversioninfo
if [ ! -x "$GOVI" ]; then
  echo "构建失败：找不到 goversioninfo（$GOVI）；exe 需要嵌版本信息" >&2
  exit 1
fi
echo "== 生成版本信息 .syso（goversioninfo） =="
"$GOVI" -icon=jc-icon.ico -o jcclash_windows_amd64.syso versioninfo.json
ls -la jcclash_windows_amd64.syso
GOOS=windows go build -trimpath -ldflags "-s -w -H=windowsgui" -o ../JCGO.exe .
ls -la ../JCGO.exe

if command -v upx >/dev/null; then
  echo "== UPX 压缩 Windows exe =="
  cp ../JCGO.exe ../JCGO-noupx.exe
  upx --best --lzma ../JCGO.exe
  upx -t ../JCGO.exe
  ls -la ../JCGO.exe
fi
# v2.3.7：体积上限——UPX 后的 exe 必须 < 25 MiB（26,214,400 字节），
# 才能重新放回 Cloudflare Pages（单文件 25 MiB 上限），不再依赖 R2 托管。
# 超了就构建失败，不静默放过。UPX 没装时不卡（没压过的本来就超），
# 只报大小、让调用方知道。
SZ=$(stat -c%s ../JCGO.exe)
echo "UPX 后大小：$SZ 字节（上限 26214400）"
if command -v upx >/dev/null && [ "$SZ" -ge 26214400 ]; then
  echo "构建失败：UPX 后 exe $SZ 字节，超过 25 MiB 上限 26214400（超了 $((SZ-26214400)) 字节）" >&2
  exit 1
fi
echo "构建完成"
