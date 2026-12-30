#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="$HOME/workspace/tools/jdk-21.0.13.1+2"
export PATH="$JAVA_HOME/bin:$PATH"
SDK="$HOME/workspace/tools/android-sdk"
BT="$SDK/build-tools/36.0.0"
ANDROID_JAR="$SDK/platforms/android-36/android.jar"

rm -rf build/classes build/stub-classes build/dex build/gen
mkdir -p build/classes build/stub-classes build/dex build/gen

echo "== compile xposed stub (compileOnly, NOT packaged) =="
find stub -name '*.java' > build/stub-sources.txt
javac -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
  -d build/stub-classes @build/stub-sources.txt

echo "== compile module =="
find src -name '*.java' > build/sources.txt
javac -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
  -classpath build/stub-classes:libs/libxposed-api-102.jar \
  -d build/classes @build/sources.txt

echo "== d8 (module classes only, stub excluded) =="
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output build/dex \
  $(find build/classes -name '*.class')

echo "== aapt package =="
"$BT/aapt" package -f -M AndroidManifest.xml -S res -A assets \
  -I "$ANDROID_JAR" -F build/unsigned.apk
# add classes.dex at apk root
(cd build/dex && zip -q ../unsigned.apk classes.dex)
# libxposed API 102 入口声明 (META-INF/xposed/*)
zip -q build/unsigned.apk META-INF/xposed/java_init.list META-INF/xposed/module.prop META-INF/xposed/scope.list

echo "== zipalign + sign =="
"$BT/zipalign" -f 4 build/unsigned.apk build/aligned.apk
if [ ! -f signing.keystore ]; then
  keytool -genkeypair -keystore signing.keystore -alias wxremark \
    -keyalg RSA -keysize 2048 -validity 10950 \
    -storepass wxremark-local -keypass wxremark-local \
    -dname "CN=Pan WxRemark, O=Local, C=CN"
fi
"$BT/apksigner" sign --ks signing.keystore --ks-key-alias wxremark \
  --ks-pass "pass:${WXREMARK_KS_PASS:?set WXREMARK_KS_PASS}" --key-pass "pass:${WXREMARK_KS_PASS}" \
  --out WxRemark-2.12.apk build/aligned.apk

echo "== verify =="
"$BT/apksigner" verify --verbose WxRemark-2.12.apk
"$BT/aapt" dump badging WxRemark-2.12.apk | head -5
unzip -l WxRemark-2.12.apk
ls -lh WxRemark-2.12.apk
sha256sum WxRemark-2.12.apk
