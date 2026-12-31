# JC Clash v2 release 构建（R8 代码瘦身 + .so 压缩）
#
# 流程：aapt2 -> javac -> R8（瘦身，不混淆）-> zip（.so 用 deflate 压缩）
#       -> zipalign -> apksigner（release 签名）
#
# 体积优化说明：
# - R8：只瘦身、不混淆（proguard-rules.pro 里 -dontobfuscate），把没用到的
#   kotlin-stdlib 方法裁掉；dex 从 v1 的 2.6MB 往下降。
# - .so 压缩：libclash.so 是 41MB 的 Go 二进制，gzip -9 能压到约 14.6MB。
#   v1 用 zip -0 原样存放；v2 改 deflate 压缩存放。APK 里 .so 压缩存放是
#   允许的：Manifest 里 extractNativeLibs=true，安装时系统会解压出来。
# - 资源：本来就只有一个布局 + 两个圆形 drawable，没什么可裁的。
#
# v2.5.0 再压两轮（目标 < 25MiB）：
# - 手段 1：gomobile bind 加 -ldflags "-s -w"，给 libgojni.so 脱 DWARF
#   调试信息，实测 .so 原始大小从约 20.5MB 降到约 14.6MB。
# - 手段 2：zip 之后、zipalign 之前，advzip -z -4 -i 5 用 zopfli 把
#   全部 deflate 条目重压一次，实测整包再省约 1.1MB。
#
# 签名：首次运行自动生成专用的 release keystore
# （keystore/jc-clash-release.keystore，密码在 keystore/keystore-passwords.txt，
# 权限 600）。这个 keystore 只属于 JC Clash，不要丢——丢了以后就没法
# 用同一个包名更新 App，只能卸载重装；也不要拿游戏的 release keystore 来签。
set -euo pipefail
cd "$(dirname "$0")"
ANDROID_DIR="$PWD" # 2026-12-31：gomobile bind 的 -o 要写回本目录的 libs/，之前硬编码旧目录 mini-clash-android，编完 APK 仍用旧 AAR

SDK=~/workspace/android-sdk
BT="$SDK/build-tools/36.0.0"
PLATFORM="$SDK/platforms/android-36/android.jar"
JAVA_HOME="$PWD/tools/jdk-17.0.21.1+2"
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"

AAR="libs/libmihomo-android-v0.3.23-ts.aar"
# v2.4.2：-ts 是咱们自己重编的 v0.3.23（mihomo v1.19.36 不变），
# 只改了一处：GO_TAGS 去掉 no_tailscale，Tailscale 出站编进去了。
# 官方原版 AAR 编译时带 no_tailscale，Tailscale 出站是关掉的。
# 重编源码在 ~/workspace/ts-aar-build/libmihomo-android（v0.3.23），
# 只重编了 arm64（App 只发 arm64）；另外两个 ABI 还是官方原版的 .so。
# 升级上游 AAR 时记得用同样办法重编，不然 Tailscale 又没了。
AAR_CLASSES="out/aar/classes.jar"
# 2b 步骤①：自研核 AAR（gomobile 从 ~/workspace/jc-core/mobile 打包，
# 与 libmihomo AAR 并行、另起变量，不复用同一套）。
JC_CORE_AAR="libs/jc-core.aar"
JC_CORE_AAR_SHA="libs/jc-core.aar.sha256"
JC_CORE_NDK="$SDK/ndk/27.2.12479018"
JC_CORE_SRC="$HOME/workspace/jc-core/mobile/mobile.go"
KOTLIN_STDLIB="libs/kotlin-stdlib-2.2.0.jar"
SNAKEYAML="libs/snakeyaml-2.3.jar"
ZXING="libs/zxing-core-3.5.3.jar"
# v2.3.7：MITM 用的 BouncyCastle（另一位实施员下的 jar，MitmCa.kt 要用；
# 只接编译 classpath + R8 输入，MITM 文件本身不动）。
BCPROV="libs/bcprov-jdk18on-1.78.1.jar"
BCPKIX="libs/bcpkix-jdk18on-1.78.1.jar"
BCUTIL="libs/bcutil-jdk18on-1.78.1.jar"
KOTLINC="tools/kotlinc/bin/kotlinc"
R8_JAR="tools/r8.jar"
OUT=out
APK="$OUT/JCGO.apk"
rm -rf "$OUT"
mkdir -p "$OUT/compiled" "$OUT/classes" "$OUT/dexdir" "$OUT/gen" "$OUT/aar" "$OUT/apk-lib/lib/arm64-v8a"

# ---- release keystore（没有就生成一个）----
KEYSTORE="keystore/jc-clash-release.keystore"
PASSFILE="keystore/keystore-passwords.txt"
if [ ! -f "$KEYSTORE" ]; then
  echo "== generate release keystore =="
  PASS="$(openssl rand -base64 24 | tr -d '\n')"
  printf '%s' "$PASS" > "$PASSFILE"
  chmod 600 "$PASSFILE"
  keytool -genkeypair -keystore "$KEYSTORE" -alias jcclash \
    -keyalg RSA -keysize 2048 -validity 9125 \
    -storepass "$PASS" -keypass "$PASS" \
    -dname "CN=JC Clash, OU=JC Clash, O=JC Clash, C=CN"
  chmod 600 "$KEYSTORE"
  echo "keystore 已生成：$KEYSTORE（密码在 $PASSFILE，权限 600）"
fi
PASS="$(cat "$PASSFILE")"

echo "== core verify: AAR 哈希校验 + 生成 core-sha256.txt =="
# 核心验真分两步：先校验 AAR 文件本身的 SHA256（与咱们自己重编的
# -ts 包公布的哈希比对，对不上直接拒绝构建）；再从这个
# 已验真的 AAR 里取出 arm64 的 libclash.so 算哈希，写进随 App 打包的
# core-sha256.txt；App 启动核心前拿它验 nativeLibraryDir 里的 .so。
(cd libs && sha256sum -c libmihomo-android-v0.3.23-ts.aar.sha256) \
  || { echo "!! AAR 哈希不对，拒绝构建" >&2; exit 1; }
rm -rf "$OUT/aar-verify" && mkdir -p "$OUT/aar-verify"
unzip -o -q "$AAR" -d "$OUT/aar-verify" "jni/arm64-v8a/libclash.so"
SO_HASH="$(sha256sum "$OUT/aar-verify/jni/arm64-v8a/libclash.so" | awk '{print $1}')"
printf '%s  libclash.so (arm64-v8a, libmihomo-android v0.3.23-ts custom, mihomo v1.19.36)\n' \
  "$SO_HASH" > app/assets/core-sha256.txt
echo "libclash.so SHA256: $SO_HASH"

echo "== jc-core AAR（gomobile 打包，2b 步骤①）=="
# jc-core 任一 .go 源码比 AAR 新才重编（只看 mobile.go 会漏掉 engine /
# config / 新协议包的改动，2026-12-26 Hy2/TT 接线时就差点漏重编）；
# 无工具链但有旧 AAR + sha256 就校验旧的；两者都没有就跳过、不阻塞构建
#（自研核第 4 步才接线）。
JC_CORE_OK=0
if [ -f "$JC_CORE_SRC" ]; then
  JC_CORE_NEWER=""
  if [ ! -f "$JC_CORE_AAR" ]; then
    JC_CORE_NEWER="missing"
  else
    JC_CORE_NEWER="$(find "$HOME/workspace/jc-core" -name '*.go' -newer "$JC_CORE_AAR" 2>/dev/null | head -1)"
  fi
  if [ -n "$JC_CORE_NEWER" ]; then
    if [ -d "$JC_CORE_NDK" ] && [ -x "$HOME/go/bin/gomobile" ]; then
      echo "gomobile 重新打 jc-core.aar…"
      mkdir -p "$HOME/workspace/jc-core/.tmp-test"
      (cd "$HOME/workspace/jc-core" && \
        PATH="/home/hatch/workspace/go/bin:$HOME/go/bin:$PATH" ANDROID_HOME="$SDK" \
        ANDROID_NDK_HOME="$JC_CORE_NDK" \
        TMPDIR="$HOME/workspace/jc-core/.tmp-test" \
        gomobile init && \
        PATH="/home/hatch/workspace/go/bin:$HOME/go/bin:$PATH" ANDROID_HOME="$SDK" \
        ANDROID_NDK_HOME="$JC_CORE_NDK" \
        TMPDIR="$HOME/workspace/jc-core/.tmp-test" \
        gomobile bind -target=android/arm64 -androidapi 26 \
          -ldflags "-s -w" \
          -o "$ANDROID_DIR/$JC_CORE_AAR" ./mobile)
      (cd libs && sha256sum jc-core.aar > jc-core.aar.sha256)
      JC_CORE_OK=1
    else
      echo "!! NDK 或 gomobile 不可用，跳过 jc-core.aar 重编" >&2
    fi
  fi
fi
if [ "$JC_CORE_OK" = 0 ] && [ -f "$JC_CORE_AAR" ] && [ -f "$JC_CORE_AAR_SHA" ]; then
  (cd libs && sha256sum -c jc-core.aar.sha256) \
    || { echo "!! jc-core.aar 哈希不对，拒绝构建" >&2; exit 1; }
  echo "jc-core.aar 已校验（旧包）"
elif [ "$JC_CORE_OK" = 0 ]; then
  echo "jc-core.aar 不存在且无法重编：跳过（自研核第 4 步才接线）"
fi

echo "== geo data check =="
# 分流规则要用的数据库（MetaCubeX meta-rules-dat，随 APK 打包在 assets 里）。
# v2.3.8 起内置精简版（与 Windows v2.3.7 同款：geoip-lite.metadb +
# geosite-jcgo-lite.dat，含 CN、PRIVATE、CATEGORY-ADS-ALL；完整版由
# App 每天的规则更新自动拉回）。缺了构建直接失败，别等装到手机上
# 才发现规则模式没数据库可用。
for f in app/assets/geosite.dat app/assets/geoip.metadb; do
  [ -f "$f" ] || { echo "!! 缺少 $f" >&2; exit 1; }
  [ "$(stat -c %s "$f")" -ge 102400 ] || { echo "!! $f 太小，疑似截断/损坏" >&2; exit 1; }
done
ls -lh app/assets/

echo "== extract AAR =="
unzip -o -q "$AAR" -d "$OUT/aar" "classes.jar" "jni/arm64-v8a/*"
cp "$OUT/aar/jni/arm64-v8a/libclash.so" "$OUT/aar/jni/arm64-v8a/libmihomo-jni.so" \
   "$OUT/apk-lib/lib/arm64-v8a/"
# 2b 第 4 步：jc-core AAR（gomobile）同样拆包进 APK——classes.jar 进编译
# 与 R8，libgojni.so 与 libclash.so 一样进 lib/arm64-v8a（deflate 压缩存放）。
# JcCore.kt 尚未被任何调用点引用，R8 只瘦身不混淆，mobile.* 与 JcCore
# 类靠 JcCore.kt 的引用留住；dex 冒烟清单见下。
JC_CORE_CLASSES="$OUT/jc-core-classes.jar"
unzip -o -q "$JC_CORE_AAR" -d "$OUT/aar-jccore" "classes.jar" "jni/arm64-v8a/libgojni.so"
cp "$OUT/aar-jccore/classes.jar" "$JC_CORE_CLASSES"
cp "$OUT/aar-jccore/jni/arm64-v8a/libgojni.so" "$OUT/apk-lib/lib/arm64-v8a/"
ls -lh "$OUT/apk-lib/lib/arm64-v8a/"

echo "== aapt2 compile =="
"$BT/aapt2" compile --dir app/res -o "$OUT/compiled.zip"

echo "== aapt2 link =="
"$BT/aapt2" link -o "$OUT/unsigned.apk" \
  -I "$PLATFORM" \
  --manifest app/AndroidManifest.xml \
  --java "$OUT/gen" \
  "$OUT/compiled.zip" \
  -A app/assets \
  --auto-add-overlay

echo "== kotlinc + javac =="
# 混合编译，三步：
# 1) javac 先编 R.java（kotlinc 要引用它）；
# 2) kotlinc 编 .kt（.java 文件只当引用源，不出 class）；
# 3) javac 再编剩余 .java（kotlinc 产物在 classpath 上）。
# 全 Kotlin 后第 3 步没有 .java 可编。
shopt -s nullglob
KT_SOURCES=(app/src/com/jcclash/*.kt app/src/com/jcclash/core/*.kt)
JAVA_SOURCES=(app/src/com/jcclash/*.java)
javac -encoding UTF-8 -source 8 -target 8 -nowarn \
  -bootclasspath "$PLATFORM" \
  -cp "$AAR_CLASSES:$KOTLIN_STDLIB:$SNAKEYAML" \
  -d "$OUT/classes" \
  "$OUT"/gen/com/jcclash/R.java
if [ "${#KT_SOURCES[@]}" -gt 0 ]; then
  "$KOTLINC" -jvm-target 1.8 -nowarn \
    -cp "$PLATFORM:$AAR_CLASSES:$JC_CORE_CLASSES:$KOTLIN_STDLIB:$SNAKEYAML:$ZXING:$BCPROV:$BCPKIX:$BCUTIL:$OUT/classes" \
    -d "$OUT/classes" \
    "${KT_SOURCES[@]}" "${JAVA_SOURCES[@]}"
fi
if [ "${#JAVA_SOURCES[@]}" -gt 0 ]; then
  javac -encoding UTF-8 -source 8 -target 8 -nowarn \
    -bootclasspath "$PLATFORM" \
    -cp "$AAR_CLASSES:$KOTLIN_STDLIB:$SNAKEYAML:$OUT/classes" \
    -d "$OUT/classes" \
    "${JAVA_SOURCES[@]}"
fi

echo "== jar + R8 (minify, no obfuscation) =="
jar --create --file "$OUT/app-classes.jar" -C "$OUT/classes" .
java -cp "$R8_JAR" com.android.tools.r8.R8 --release \
  --output "$OUT/r8.zip" \
  --lib "$PLATFORM" \
  --pg-conf proguard-rules.pro \
  --min-api 26 \
  "$OUT/app-classes.jar" "$AAR_CLASSES" "$JC_CORE_CLASSES" "$KOTLIN_STDLIB" "$SNAKEYAML" "$ZXING" "$BCPROV" "$BCPKIX" "$BCUTIL"
unzip -o -q "$OUT/r8.zip" -d "$OUT/dexdir"
ls -lh "$OUT/dexdir"/classes*.dex
echo "== dexdump smoke check (关键类必须在) =="
# 注意：不能直接把 dexdump 管道给 grep -q——脚本开了 pipefail，
# grep 提前退出会让 dexdump 收到 SIGPIPE，整个管道判失败。
# 先落盘再 grep。
"$BT/dexdump" "$OUT/dexdir/classes.dex" > "$OUT/dexdump.txt" 2>/dev/null
grep -c "Class descriptor" "$OUT/dexdump.txt"
for cls in com/jcclash/MainActivity com/jcclash/MoreActivity com/jcclash/ConnectionsActivity com/jcclash/ScanActivity com/jcclash/MiniVpnService com/jcclash/SubUpdateService com/jcclash/GeoData com/jcclash/TrafficStats com/jcclash/RegionUtil com/jcclash/ExitInfo com/jcclash/DiagnosisRunner com/jcclash/SubStore com/jcclash/SubMerge com/jcclash/Json com/jcclash/CoreVerify com/jcclash/CoreUpdate com/jcclash/CoreUpdateRunner com/jcclash/AppUpdate com/jcclash/AppUpdateRunner com/jcclash/AppUpdateInstallReceiver com/jcclash/QrScan com/jcclash/NetGuard com/jcclash/ConnectionsClient com/jcclash/FriendEvents com/jcclash/FriendEventPoller com/jcclash/HiddenFriendAlert com/jcclash/FriendEventNotifier com/jcclash/FriendEventScheduler com/jcclash/FriendEventReceiver com/jcclash/FriendEventService com/jcclash/ProtocolFilter com/jcclash/SubDisplay com/jcclash/RoutingRules com/jcclash/ProxyLifecycle com/jcclash/ProxyGroups com/jcclash/CustomDns com/jcclash/AutoOps com/jcclash/HistoryReports com/jcclash/SyncShare com/jcclash/PerfKit com/jcclash/BeautyKit com/jcclash/AdaptiveKit com/jcclash/LockscreenWidgetProvider com/jcclash/McpServer com/jcclash/SmartGroups com/jcclash/ConnRuleBuilder com/jcclash/SubQr com/jcclash/BandwidthTest com/jcclash/TrafficThreshold com/jcclash/SpeedMeter com/jcclash/AppShortcuts com/jcclash/LeakCheck com/jcclash/StableFailover com/jcclash/ScenePresets com/jcclash/ProxyChain com/jcclash/ExitAlign com/jcclash/RuleTrace com/jcclash/SeamlessSwitch com/jcclash/DelayArchive com/jcclash/SsidAuto com/jcclash/SubDiff com/jcclash/NodeNotes com/jcclash/GlobeMath com/jcclash/GameRulePrompt com/jcclash/SubRewrite com/jcclash/ProtocolFailover com/jcclash/MemStats com/jcclash/ProxyMode com/jcclash/SpeedTestAlarm com/jcclash/SlotAlarm com/jcclash/RuleUpdate com/jcclash/WebdavSync com/jcclash/PerAppTraffic com/jcclash/SpeedTestScheduler com/jcclash/SpeedTestReceiver com/jcclash/SpeedTestService com/jcclash/SlotScheduler com/jcclash/SlotSwitchReceiver com/jcclash/NodeSwitcher com/jcclash/RuleUpdateScheduler com/jcclash/RuleUpdateReceiver com/jcclash/RuleUpdateService com/jcclash/WebdavSyncRunner com/jcclash/PerAppTrafficReader com/jcclash/NetInfo com/jcclash/LogPanel com/jcclash/BentoHome com/jcclash/NodeMap com/jcclash/RuleSources com/jcclash/LanSync com/jcclash/GlassKit com/jcclash/GlassBackgroundView com/jcclash/SkinApplier com/jcclash/BentoActivity com/jcclash/NodeMapActivity com/jcclash/GlobeActivity com/jcclash/GlobeView com/jcclash/LanguageKit com/jcclash/LocaleApplier com/jcclash/CoreRpc com/jcclash/ConfigCompat com/jcclash/GeoUpdate com/jcclash/LinkConvert com/jcclash/DelayQueue com/jcclash/MemoryWatchdog com/jcclash/core/MihomoCore com/jcclash/core/CoreApiKt com/jcclash/core/JcCore com/jcclash/core/JcCoreCombo com/jcclash/core/CoreFactory mobile/Core mobile/Mobile com/jcclash/CoreChoice io/github/oviron/libmihomo/Clash; do
  if grep -F -q "L${cls};" "$OUT/dexdump.txt"; then
    echo "  dex 含 $cls"
  else
    echo "  !! dex 缺少 $cls" >&2; exit 1
  fi
done

echo "== add dex + native libs (.so 用 deflate 压缩存放) =="
cp "$OUT/unsigned.apk" "$OUT/unaligned.apk"
cd "$OUT/dexdir" && zip -q ../unaligned.apk classes*.dex && cd ../..
# 注意：这里不用 -0；libclash.so 压过之后 APK 能小约 27MB。
# extractNativeLibs=true，安装时系统会解压 .so，压缩存放不影响运行。
cd "$OUT/apk-lib" && zip -9 -q ../unaligned.apk lib/arm64-v8a/libclash.so lib/arm64-v8a/libmihomo-jni.so lib/arm64-v8a/libgojni.so && cd ../..

echo "== zopfli recompress (.so 用 zopfli 重压) =="
# v2.5.0：zip -9 只是 zlib 级别 9，两个大 .so（libclash.so、libgojni.so）
# 再用 zopfli（advzip -z -4）重压一次，实测整包再省约 1.1MB。
# advzip 在 zip 里原地重压全部 deflate 条目（.so 是大头，dex/资源
# 顺带也压一点），解出的 .so 字节与原来一模一样，unzip -t 全过才算过；
# -i 5 轮，旧包实测整包 6 分 36 秒、省 1,108,390 字节。
# advzip 是 apt 装的 advancecomp（/usr/bin/advzip），VM 重启可能丢，
# 缺了先尝试重装，重装不上直接失败，别静默出大包。
if ! command -v advzip >/dev/null 2>&1; then
  echo "advzip 不在，尝试 apt 重装 advancecomp…"
  apt-get install -y -qq advancecomp || true
fi
command -v advzip >/dev/null 2>&1 || { echo "!! 缺少 advzip（advancecomp），zopfli 重压做不了，拒绝构建" >&2; exit 1; }
ZOPFLI_START="$(date +%s)"
advzip -z -4 -i 5 -q "$OUT/unaligned.apk"
echo "zopfli 重压耗时 $(( $(date +%s) - ZOPFLI_START )) 秒"
unzip -t -q "$OUT/unaligned.apk" || { echo "!! zopfli 重压后 unzip -t 不通过" >&2; exit 1; }
ls -lh "$OUT/unaligned.apk"

echo "== zipalign =="
# .so 是压缩存放的，不能做页对齐（-p 只对未压缩条目有效），只做 4 字节对齐。
"$BT/zipalign" -f 4 "$OUT/unaligned.apk" "$OUT/aligned.apk"

echo "== apksigner (release) =="
"$BT/apksigner" sign --ks "$KEYSTORE" \
  --ks-pass "pass:$PASS" --key-pass "pass:$PASS" \
  --out "$APK" "$OUT/aligned.apk"

echo "== verify =="
"$BT/apksigner" verify --verbose "$APK"
"$BT/aapt2" dump badging "$APK" | head -8 || true
unzip -l "$APK" | grep -E "classes.dex|libclash|libmihomo|libgojni|resources.arsc|AndroidManifest|geosite.dat|geoip.metadb|core-sha256.txt"
# v2.3.5：iperf3 改按需下载，不再随 APK 打包，APK 里出现它就是回归
if unzip -l "$APK" | grep -q "iperf3-arm64"; then
  echo "!! APK 里还有内置的 iperf3-arm64（v2.3.5 起应按需下载）" >&2; exit 1
fi
# 复核：APK 里解压出来的 libclash.so 哈希必须和 core-sha256.txt 一致，
# 否则真机上启动核心时会被自己的校验拦下来。
rm -rf "$OUT/apk-so-check" && mkdir -p "$OUT/apk-so-check"
unzip -o -q "$APK" -d "$OUT/apk-so-check" "lib/arm64-v8a/libclash.so"
APK_SO_HASH="$(sha256sum "$OUT/apk-so-check/lib/arm64-v8a/libclash.so" | awk '{print $1}')"
[ "$APK_SO_HASH" = "$SO_HASH" ] || { echo "!! APK 里的 libclash.so 哈希与 core-sha256.txt 不一致：$APK_SO_HASH" >&2; exit 1; }
echo "APK 内 libclash.so 哈希一致：$APK_SO_HASH"
ls -lh "$APK"
md5sum "$APK"
sha256sum "$APK"
echo "BUILD OK: $APK"
