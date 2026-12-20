#!/bin/bash
# 手动编译脚本：不用 Gradle，直接调 Android SDK 命令行工具编出 debug APK。
#
# 为什么要这个脚本：
# 本沙箱拦掉了 Java 进程发起的 TCP 连接（Gradle 客户端和守护进程之间
# 必须走本地 TCP 通信，所以 Gradle 在这里跑不起来，报错
# "Could not receive a message from the daemon / Unexpected type tag 109"）。
# 这条路绕开 Gradle，一步步调 aapt2 / kotlinc / d8 / zipalign / apksigner，
# 编出的 APK 和 Gradle 编出的 debug APK 功能一样。
#
# 用法：在本机（已装好 JDK 17 + Android SDK + Kotlin 编译器的虚拟机）里跑：
#   bash manual-build/build.sh
# 成品：manual-build/out/app-debug.apk
#
# 单一源码（2026-12-20 合并）：源码/资源/manifest 全部取自 ../app/src/main，
# manual-build 下不再放副本；版本号只在 ../app/build.gradle.kts 一处定义，
# 本脚本读它生成带 package/version 的 manifest 副本到 out/。
#
# 路径说明（都是本虚拟机里的绝对路径，换机器要改这几行）：
#   JAVA_HOME    Temurin JDK 17
#   ANDROID_HOME Android SDK（platforms/android-34 + build-tools/34.0.0）
#   KOTLIN_HOME  Kotlin 独立编译器 1.9.22
set -e
cd "$(dirname "$0")"

export JAVA_HOME="$HOME/workspace/android-build/jdk-17"
export PATH="$JAVA_HOME/bin:$PATH"
ANDROID_HOME="$HOME/workspace/android-sdk"
KOTLIN_HOME="$HOME/workspace/android-build/kotlin-1.9.22"
BUILD_TOOLS="$ANDROID_HOME/build-tools/34.0.0"
ANDROID_JAR="$ANDROID_HOME/platforms/android-34/android.jar"
OUT=out

for f in "$ANDROID_JAR" "$BUILD_TOOLS/aapt2" "$BUILD_TOOLS/d8" "$BUILD_TOOLS/zipalign" \
         "$BUILD_TOOLS/apksigner" "$KOTLIN_HOME/bin/kotlinc"; do
  [ -e "$f" ] || { echo "缺工具：$f"; exit 1; }
done

rm -rf "$OUT"
mkdir -p "$OUT/generated" "$OUT/classes" "$OUT/dex"

SRC=../app/src/main
# 本脚本只打包 .kt 源码与 res：出现 assets 或 .java 先停，逼人补脚本，不许静默漏件（冷读补）
[ -d "$SRC/assets" ] && { echo "发现 assets，本脚本未打包，先补 build.sh"; exit 1; }
[ -n "$(find "$SRC/java" -name '*.java' -print -quit)" ] && { echo "发现 .java 源码，本脚本未编译，先补 build.sh"; exit 1; }
# 从 app/build.gradle.kts 读唯一版本号，生成 aapt2 需要的 manifest
VERSION_CODE=$(grep -oE 'versionCode[[:space:]]*=[[:space:]]*[0-9]+' ../app/build.gradle.kts | grep -oE '[0-9]+' | head -1)
VERSION_NAME=$(grep -oE 'versionName[[:space:]]*=[[:space:]]*"[^"]*"' ../app/build.gradle.kts | cut -d'"' -f2 | head -1)
MIN_SDK=$(grep -oE 'minSdk[[:space:]]*=[[:space:]]*[0-9]+' ../app/build.gradle.kts | grep -oE '[0-9]+' | head -1)
TARGET_SDK=$(grep -oE 'targetSdk[[:space:]]*=[[:space:]]*[0-9]+' ../app/build.gradle.kts | grep -oE '[0-9]+' | head -1)
# 读不到就停，不许用默认值编出版本号错的包
[ -n "$VERSION_CODE" ] && [ -n "$VERSION_NAME" ] && [ -n "$MIN_SDK" ] && [ -n "$TARGET_SDK" ] \
  || { echo "版本号读取失败，检查 app/build.gradle.kts"; exit 1; }
sed -e "s|<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\">|<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\" package=\"com.ian.musefloat\" android:versionCode=\"$VERSION_CODE\" android:versionName=\"$VERSION_NAME\">\\n    <uses-sdk android:minSdkVersion=\"$MIN_SDK\" android:targetSdkVersion=\"$TARGET_SDK\" />|" \
  "$SRC/AndroidManifest.xml" > "$OUT/AndroidManifest.xml"
grep -q "versionCode=\"$VERSION_CODE\"" "$OUT/AndroidManifest.xml" || { echo "manifest 生成失败"; exit 1; }

echo "== 1/7 编译资源（aapt2 compile） =="
"$BUILD_TOOLS/aapt2" compile --dir "$SRC/res" -o "$OUT/compiled-res.zip"

echo "== 2/7 链接资源 + 生成 R.java + APK 骨架（aapt2 link） =="
"$BUILD_TOOLS/aapt2" link -o "$OUT/app-unaligned.apk" \
  --manifest "$OUT/AndroidManifest.xml" -I "$ANDROID_JAR" \
  --java "$OUT/generated" "$OUT/compiled-res.zip"

echo "== 3/7 编译 Kotlin 源码 + R.java（kotlinc） =="
# 递归收全部 .kt，模块拆子包后不漏文件（吉米审查补）
find "$SRC/java" -name "*.kt" > "$OUT/sources.list"
[ -s "$OUT/sources.list" ] || { echo "没找到 Kotlin 源码"; exit 1; }
"$KOTLIN_HOME/bin/kotlinc" -cp "$ANDROID_JAR" -d "$OUT/classes" \
  "$OUT/generated/com/ian/musefloat/R.java" @"$OUT/sources.list"

echo "== 4/7 转 dex（d8） =="
# 先把 class 打成 jar：d8 读目录时会把 kotlinc 生成的 META-INF/*.kotlin_module
# 当成不支持的文件类型报错；读 jar 时则自动忽略非 class 条目。
(cd "$OUT/classes" && jar cf ../app-classes.jar .)
"$BUILD_TOOLS/d8" --output "$OUT/dex" --lib "$ANDROID_JAR" \
  "$OUT/app-classes.jar" "$KOTLIN_HOME/lib/kotlin-stdlib.jar"

echo "== 5/7 把 classes.dex 塞进 APK =="
(cd "$OUT/dex" && zip -q ../app-unaligned.apk classes.dex)

echo "== 6/7 对齐（zipalign） =="
"$BUILD_TOOLS/zipalign" -f 4 "$OUT/app-unaligned.apk" "$OUT/app-debug.apk"

echo "== 7/7 调试签名（apksigner） =="
if [ ! -f debug.keystore ]; then
  keytool -genkeypair -keystore debug.keystore \
    -storepass android -keypass android -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" -noprompt
fi
"$BUILD_TOOLS/apksigner" sign --ks debug.keystore \
  --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias androiddebugkey "$OUT/app-debug.apk"

echo "== 校验 =="
"$BUILD_TOOLS/apksigner" verify "$OUT/app-debug.apk" && echo "签名校验通过"
"$BUILD_TOOLS/aapt2" dump badging "$OUT/app-debug.apk" | head -4
ls -la "$OUT/app-debug.apk"
echo "BUILD_DONE"
