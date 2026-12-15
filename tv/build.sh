#!/bin/bash
# Build Flux TV APK (minSdk 14, armeabi-v7a + arm64-v8a).
# Manual pipeline: javac -> d8 -> aapt -> zipalign -> apksigner. No Gradle.
set -e
cd "$(dirname "$0")"

TOOLS="$HOME/workspace/tools/android-build"
export JAVA_HOME="$TOOLS/jdk"
export PATH="$JAVA_HOME/bin:$PATH"
ANDROID_JAR="$TOOLS/sdk/platforms/android-9/android.jar"
BUILD_TOOLS="$TOOLS/sdk/build-tools/34.0.0"
IJK_JAR="libs/ijk-java/classes.jar"
CONSCRYPT_JAR="libs/conscrypt/classes.jar"

rm -rf build
mkdir -p build/classes build/dex build/apk/lib/armeabi-v7a build/apk/lib/arm64-v8a

echo "== javac"
find src -name '*.java' > build/sources.txt
javac -encoding UTF-8 -source 7 -target 7 \
    -bootclasspath "$ANDROID_JAR" \
    -cp "$IJK_JAR:$CONSCRYPT_JAR" \
    -d build/classes @build/sources.txt

echo "== d8"
"$BUILD_TOOLS/d8" --min-api 14 --lib "$ANDROID_JAR" \
    --output build/dex \
    $(find build/classes -name '*.class') "$IJK_JAR" "$CONSCRYPT_JAR"

echo "== aapt package"
"$BUILD_TOOLS/aapt" package -f \
    -M AndroidManifest.xml \
    -S res \
    -I "$ANDROID_JAR" \
    -F build/unsigned.apk

echo "== add dex + native libs"
cp build/dex/classes.dex build/apk/
cp libs/ijk-armv7a/jni/armeabi-v7a/*.so build/apk/lib/armeabi-v7a/
cp libs/conscrypt/jni/armeabi-v7a/*.so build/apk/lib/armeabi-v7a/
cp libs/ijk-arm64/jni/arm64-v8a/*.so build/apk/lib/arm64-v8a/
cp libs/conscrypt/jni/arm64-v8a/*.so build/apk/lib/arm64-v8a/
(cd build/apk && zip -q -r ../unsigned.apk classes.dex lib)

echo "== zipalign"
"$BUILD_TOOLS/zipalign" -f 4 build/unsigned.apk build/aligned.apk

if [ ! -f tvlive.keystore ]; then
    echo "== generate keystore"
    keytool -genkeypair -keystore tvlive.keystore -alias tvlive \
        -keyalg RSA -keysize 2048 -validity 10950 \
        -storepass tvlive123 -keypass tvlive123 \
        -dname "CN=TVLive, OU=Home, O=Home, L=Shanghai, ST=Shanghai, C=CN"
fi

echo "== sign (v1 for old Android + v2)"
"$BUILD_TOOLS/apksigner" sign \
    --ks tvlive.keystore --ks-pass pass:tvlive123 --key-pass pass:tvlive123 \
    --v1-signing-enabled true --v2-signing-enabled true \
    --out Flux-v1.1.apk build/aligned.apk

echo "== verify"
"$BUILD_TOOLS/apksigner" verify --verbose Flux-v1.1.apk | head -8
"$BUILD_TOOLS/aapt" dump badging Flux-v1.1.apk | grep -E "package:|sdkVersion|targetSdkVersion|native-code|launchable-activity|application-label:"
ls -la Flux-v1.1.apk
echo "BUILD OK"
