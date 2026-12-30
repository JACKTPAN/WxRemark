#!/bin/bash
# WxRemark Zygisk 版构建: 需要 JDK 17+, Android SDK (platform 36, build-tools 36), NDK r27
# 环境变量: JAVA_HOME, ANDROID_SDK, ANDROID_NDK, PINE_AAR (top.canyie.pine:core AAR 路径)
set -e
cd "$(dirname "$0")/.."
: "${JAVA_HOME:?set JAVA_HOME}" "${ANDROID_SDK:?set ANDROID_SDK}" "${ANDROID_NDK:?set ANDROID_NDK}" "${PINE_AAR:?set PINE_AAR}"
export PATH="$JAVA_HOME/bin:$PATH"
rm -rf zygisk/build && mkdir -p zygisk/build/classes zygisk/zygisk
unzip -qo "$PINE_AAR" -d zygisk/build/pine
javac -source 8 -target 8 \
  -cp "$ANDROID_SDK/platforms/android-36/android.jar:zygisk/build/pine/classes.jar" \
  -d zygisk/build/classes \
  src/com/pan/wxremark/MainHook.java zygisk/java/com/pan/wxremark/*.java
unzip -qo zygisk/build/pine/classes.jar -d zygisk/build/classes
"$ANDROID_SDK/build-tools/36.0.0/d8" \
  --lib "$ANDROID_SDK/platforms/android-36/android.jar" \
  --output zygisk/build $(find zygisk/build/classes -name '*.class')
cp zygisk/build/classes.dex zygisk/
"$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang++" \
  -std=c++17 -O2 -fPIC -shared -o zygisk/zygisk/arm64-v8a.so \
  zygisk/jni/main.cpp -Izygisk/jni -static-libstdc++ -llog
cd zygisk && zip -r ../WxRemark-Zygisk.zip module.prop config.txt classes.dex zygisk webroot service.sh
echo "built WxRemark-Zygisk.zip"
