#!/usr/bin/env bash
#
# 小豆通话归档 —— 构建脚本
#
# 依赖：
#   JDK 17
#   Android SDK: platforms/android-34 + build-tools/34.0.0
#
# 用法：
#   export ANDROID_JAR=/path/to/android-sdk/platforms/android-34/android.jar
#   export BUILD_TOOLS=/path/to/android-sdk/build-tools/34.0.0
#   ./build.sh
#
# 产物：build/xiaodou-callsaver.apk
#
set -euo pipefail

cd "$(dirname "$0")"

: "${ANDROID_JAR:?请先设置 ANDROID_JAR 指向 android.jar}"
: "${BUILD_TOOLS:?请先设置 BUILD_TOOLS 指向 build-tools 目录}"

OUT=build
SRC=app/src/main
KEYSTORE=$OUT/xiaodou.keystore
APK_NAME=xiaodou-callsaver

rm -rf "$OUT"/{classes,res,dex} "$OUT"/base.apk "$OUT"/final.apk
mkdir -p "$OUT"/{classes,res,dex}

echo "==> 1/6 编译 Java"
javac -source 8 -target 8 -encoding UTF-8 \
    -bootclasspath "$ANDROID_JAR" \
    -cp "$ANDROID_JAR:libs/xposed-api.jar" \
    -d "$OUT/classes" \
    $(find "$SRC/java" -name '*.java')

echo "==> 2/6 转换为 dex"
# 注意：xposed-api.jar 只能作为 --lib 参考，
# 绝不能作为输入打进去，否则 LSPosed 会拒绝加载：
#   "The Xposed API classes are compiled into the module's APK"
"$BUILD_TOOLS/d8" --min-api 21 \
    --lib "$ANDROID_JAR" --lib libs/xposed-api.jar \
    --output "$OUT/dex" \
    $(find "$OUT/classes" -name '*.class')

echo "==> 3/6 编译资源"
"$BUILD_TOOLS/aapt2" compile --dir "$SRC/res" -o "$OUT/res/"
"$BUILD_TOOLS/aapt2" link -I "$ANDROID_JAR" \
    --manifest "$SRC/AndroidManifest.xml" \
    -o "$OUT/base.apk" \
    -R "$OUT"/res/*.flat \
    --min-sdk-version 21 --target-sdk-version 34

echo "==> 4/6 组装（保持 resources.arsc 未压缩）"
# Android 11+ 要求 resources.arsc 必须 Stored 且 4 字节对齐，
# 用 zip 直接打包会重新压缩导致无法安装，这里用 Python 逐条写入。
python3 - "$OUT" "$SRC" <<'PYEOF'
import sys, zipfile, shutil, os
out, src = sys.argv[1], sys.argv[2]
dst = os.path.join(out, 'final.apk')
shutil.copyfile(os.path.join(out, 'base.apk'), dst)
adds = [
    ('classes.dex', os.path.join(out, 'dex', 'classes.dex')),
    ('assets/xposed_init', os.path.join(src, 'assets', 'xposed_init')),
]
for arc, path in adds:
    with zipfile.ZipFile(dst, 'a', zipfile.ZIP_DEFLATED) as z:
        zi = zipfile.ZipInfo(arc, date_time=(1980, 1, 1, 0, 0, 0))
        zi.compress_type = zipfile.ZIP_DEFLATED
        zi.external_attr = 0o644 << 16
        with open(path, 'rb') as f:
            z.writestr(zi, f.read())
PYEOF

echo "==> 5/6 对齐"
"$BUILD_TOOLS/zipalign" -f -p 4 "$OUT/final.apk" "$OUT/aligned.apk"

echo "==> 6/6 签名"
if [ ! -f "$KEYSTORE" ]; then
    echo "    生成 debug keystore"
    keytool -genkeypair -v -keystore "$KEYSTORE" -storepass android \
        -alias xiaodou -keypass android -keyalg RSA -keysize 2048 \
        -validity 10000 -dname "CN=XiaodouCallSaver, O=Operit, C=CN" >/dev/null 2>&1
fi
"$BUILD_TOOLS/apksigner" sign \
    --ks "$KEYSTORE" --ks-key-alias xiaodou \
    --ks-pass pass:android --key-pass pass:android \
    --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
    --out "$OUT/$APK_NAME.apk" "$OUT/aligned.apk"

echo
echo "完成：$OUT/$APK_NAME.apk"
"$BUILD_TOOLS/apksigner" verify --print-certs "$OUT/$APK_NAME.apk" | head -3
