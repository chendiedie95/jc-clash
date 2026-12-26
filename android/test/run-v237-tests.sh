#!/bin/bash
# JCGo v2.3.7 Tailscale + MITM 单测（只跑本任务的新文件，不碰 run-tests.sh）。
# 编译：MitmModule / MitmRewrite / MitmCa / TailscaleMesh + 4 个测试。
# 不依赖 Android API；MitmCaTest 需要 BouncyCastle（libs/bcprov-*.jar）。
set -euo pipefail
cd "$(dirname "$0")/.."

JAVA_HOME="$PWD/tools/jdk-17.0.21.1+2"
export JAVA_HOME PATH="$JAVA_HOME/bin:$PATH"
KOTLIN_STDLIB="libs/kotlin-stdlib-2.2.0.jar"
BCPROV="libs/bcprov-jdk18on-1.78.1.jar"
BCPKIX="libs/bcpkix-jdk18on-1.78.1.jar"
BCUTIL="libs/bcutil-jdk18on-1.78.1.jar"
KOTLINC="$PWD/tools/kotlinc/bin/kotlinc"

for f in "$KOTLIN_STDLIB" "$BCPROV" "$BCPKIX" "$BCUTIL"; do
  [ -f "$f" ] || { echo "!! 缺少 $f" >&2; exit 1; }
done

rm -rf test/out-v237 && mkdir -p test/out-v237
echo "== kotlinc =="
"$KOTLINC" -jvm-target 1.8 -nowarn \
  -cp "$KOTLIN_STDLIB:$BCPROV:$BCPKIX:$BCUTIL" \
  -d test/out-v237 \
  app/src/com/jcclash/MitmModule.kt \
  app/src/com/jcclash/MitmRewrite.kt \
  app/src/com/jcclash/MitmCa.kt \
  app/src/com/jcclash/TailscaleMesh.kt \
  test/MitmModuleTest.kt \
  test/MitmRewriteTest.kt \
  test/MitmCaTest.kt \
  test/TailscaleMeshTest.kt

CP="test/out-v237:$KOTLIN_STDLIB:$BCPROV:$BCPKIX:$BCUTIL"
echo "== run MitmModuleTest =="
java -Djava.net.preferIPv4Stack=true -cp "$CP" com.jcclash.MitmModuleTest
echo "== run MitmRewriteTest =="
java -Djava.net.preferIPv4Stack=true -cp "$CP" com.jcclash.MitmRewriteTest
echo "== run MitmCaTest =="
java -Djava.net.preferIPv4Stack=true -cp "$CP" com.jcclash.MitmCaTest
echo "== run TailscaleMeshTest =="
java -Djava.net.preferIPv4Stack=true -cp "$CP" com.jcclash.TailscaleMeshTest
echo "全部通过"
