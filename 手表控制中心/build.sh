#!/bin/sh
# WatchToggles 手表控制中心构建（复用 DeepSeek 手表项目的构建链依赖）
set -e
cd "$(dirname "$0")"

AJAR=/OpencodeTMP/手表DeepSeek/dl/android.jar
R8=/OpencodeTMP/手表DeepSeek/dl/r8.jar
KS=/OpencodeTMP/手表DeepSeek/debug.keystore
OUT=/OpencodeTMP/手表WatchToggles/build

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/gen"

echo "[1/6] aapt 生成资源 + R.java..."
aapt package -f -M app/AndroidManifest.xml -S app/res \
     -I "$AJAR" -J "$OUT/gen" -F "$OUT/res.apk"

echo "[2/6] javac 编译..."
javac -encoding UTF-8 -source 8 -target 8 \
      -bootclasspath "$AJAR" -classpath "$AJAR" \
      -d "$OUT/classes" \
      app/src/com/watch/toggles/PanelActivity.java \
      app/src/com/watch/toggles/NotifyListener.java \
      $(find "$OUT/gen" -name '*.java') > "$OUT/javac.log" 2>&1 \
  || { cat "$OUT/javac.log"; exit 1; }
grep -v -E "obsolete|deprecat" "$OUT/javac.log" || true

echo "[3/6] d8 生成 classes.dex..."
CLASSES=$(find "$OUT/classes" -name '*.class')
java -cp "$R8" com.android.tools.r8.D8 --release \
     --lib "$AJAR" --min-api 24 --output "$OUT" $CLASSES

echo "[4/6] aapt 打包资源..."
aapt package -f -M app/AndroidManifest.xml -S app/res \
     -I "$AJAR" -F "$OUT/base.apk"

echo "[5/6] 加入 classes.dex + 对齐..."
(cd "$OUT" && zip -q -j base.apk classes.dex)
zipalign -f 4 "$OUT/base.apk" "$OUT/aligned.apk"

echo "[6/6] apksigner 签名..."
apksigner sign --ks "$KS" \
    --ks-pass pass:android --key-pass pass:android \
    --out WatchToggles.apk "$OUT/aligned.apk"

echo "构建完成：$(pwd)/WatchToggles.apk ($(wc -c < WatchToggles.apk) bytes)"
