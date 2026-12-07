#!/bin/sh
# ============================================================
# 手表小智 —— armeabi-v7a 原生手工构建脚本
# 依赖：aapt / zipalign / apksigner (Debian) + openjdk-21
#       r8.jar (d8) + android.jar (API 25) 复用 /OpencodeTMP/手表DeepSeek/dl
# 产物：./WatchXiaoZhi.apk
# ============================================================
set -e
cd "$(dirname "$0")"

TMP=/OpencodeTMP/手表小智
DL=/OpencodeTMP/手表DeepSeek/dl
AJAR=$DL/android.jar
R8=$DL/r8.jar
KS=keystore/debug.keystore
OUT=$TMP/build
mkdir -p "$TMP" "$OUT" keystore

[ -f "$AJAR" ] || { echo "缺少 $AJAR"; exit 1; }
[ -f "$R8" ]   || { echo "缺少 $R8"; exit 1; }

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/gen"

echo "[1/7] aapt 生成 R.java..."
aapt package -f -M app/AndroidManifest.xml -S app/res -A app/assets \
     -I "$AJAR" -J "$OUT/gen"

echo "[2/7] javac 编译..."
TFLITE_JAR=app/tflite/tensorflow-lite-2.9.0-classes.jar
TFLITE_API_JAR=app/tflite/tensorflow-lite-api-2.9.0-classes.jar
find app/src -name '*.java' > "$OUT/sources.txt"
find "$OUT/gen" -name '*.java' >> "$OUT/sources.txt"
if ! javac -encoding UTF-8 -source 8 -target 8 \
        -bootclasspath "$AJAR" -classpath "$AJAR:$TFLITE_JAR:$TFLITE_API_JAR" \
        -d "$OUT/classes" @"$OUT/sources.txt" > "$OUT/javac.log" 2>&1; then
    cat "$OUT/javac.log"
    exit 1
fi
grep -v -E "bootstrap class path|source value 8 is obsolete|target value 8 is obsolete" \
    "$OUT/javac.log" || true

echo "[3/7] d8 生成 classes.dex..."
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
java -cp "$R8" com.android.tools.r8.D8 --release \
     --lib "$AJAR" --min-api 24 \
     --output "$OUT" @"$OUT/classes.txt" "$TFLITE_JAR" "$TFLITE_API_JAR"

echo "[4/7] aapt 打包资源（含 assets 叫醒指令音频）..."
aapt package -f -M app/AndroidManifest.xml -S app/res -A app/assets \
     -I "$AJAR" -F "$OUT/base.apk"

echo "[5/7] 加入 classes.dex + native lib..."
(cd "$OUT" && zip -q -j base.apk classes.dex)
# native lib：lib/armeabi-v7a/ 路径必须保留在 APK 内
mkdir -p "$OUT/apklib/lib/armeabi-v7a"
cp app/libs/armeabi-v7a/*.so "$OUT/apklib/lib/armeabi-v7a/"
(cd "$OUT/apklib" && zip -q -r "$OUT/base.apk" lib)

echo "[6/7] zipalign 对齐..."
zipalign -f 4 "$OUT/base.apk" "$OUT/aligned.apk"

echo "[7/7] apksigner 签名..."
# 密钥保存在项目目录内（可迁移、不再丢），丢失则重新生成（需卸载重装）
if [ ! -f "$KS" ]; then
    keytool -genkeypair -keystore "$KS" -alias watchxz \
        -storepass android -keypass android -keyalg RSA -keysize 2048 \
        -validity 10950 -dname "CN=WatchXZ,O=Watch,C=CN" 2>/dev/null
fi
apksigner sign --ks "$KS" \
    --ks-pass pass:android --key-pass pass:android \
    --out "$OUT/WatchXiaoZhi.apk" "$OUT/aligned.apk"

cp "$OUT/WatchXiaoZhi.apk" ./WatchXiaoZhi.apk
echo "构建完成：$(pwd)/WatchXiaoZhi.apk"
