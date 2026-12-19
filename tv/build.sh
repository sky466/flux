#!/bin/bash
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

ANDROID34_JAR="$HOME/workspace/android-sdk/platforms/android-34/android.jar"
AIRPLAY_DEPS="libs/airplay/eddsa-0.3.0.jar:libs/airplay/curve25519-java-0.5.0.jar"

rm -rf build
mkdir -p build/classes build/dex build/apk/lib/armeabi-v7a build/gen build/gen2

echo "== aapt package (resources + R.java for app.flux.live and AirPlay)"
"$BUILD_TOOLS/aapt" package -f \
    -M AndroidManifest.xml \
    -S res \
    -I "$ANDROID_JAR" \
    -J build/gen \
    -F build/unsigned.apk
"$BUILD_TOOLS/aapt" package -f \
    -M AndroidManifest.xml \
    -S res \
    -I "$ANDROID_JAR" \
    -J build/gen2 --custom-package io.github.airplayreceiver \
    -F build/unsigned.apk

echo "== javac AirPlay receiver (Java 8 / API 34 stubs, audited to API 18)"
find src/io build/gen2 -name '*.java' > build/airplay-sources.txt
javac -encoding UTF-8 -source 8 -target 8 \
    -cp "$ANDROID34_JAR:$AIRPLAY_DEPS:build/classes" \
    -d build/classes @build/airplay-sources.txt

echo "== javac Flux (Java 7 / API 9 stubs, as before)"
find src/app/flux/live -maxdepth 1 -name '*.java' ! -name 'FluxApp.java' > build/sources.txt
javac -encoding UTF-8 -source 7 -target 7 \
    -bootclasspath "$ANDROID_JAR" \
    -cp "$IJK_JAR:$CONSCRYPT_JAR:build/classes" \
    -d build/classes @build/sources.txt

echo "== javac 影音库 Lumo (Java 8 / API 34 stubs, audited to API 18)"
(find src/app/flux/live/lumo build/gen -name '*.java'; echo src/app/flux/live/FluxApp.java) > build/lumo-sources.txt
javac -encoding UTF-8 -source 8 -target 8 \
    -cp "$ANDROID34_JAR:$IJK_JAR:libs/jcifs-1.3.17.jar:build/classes" \
    -d build/classes @build/lumo-sources.txt

echo "== d8"
"$BUILD_TOOLS/d8" --min-api 14 --lib "$ANDROID34_JAR" \
    --output build/dex \
    $(find build/classes -name '*.class') "$IJK_JAR" "$CONSCRYPT_JAR" \
    libs/jcifs-1.3.17.jar \
    libs/airplay/eddsa-0.3.0.jar libs/airplay/curve25519-java-0.5.0.jar

echo "== add dex + native libs + fairplay tables"
cp build/dex/classes*.dex build/apk/
cp libs/ijk-armv7a/jni/armeabi-v7a/*.so build/apk/lib/armeabi-v7a/
cp libs/conscrypt/jni/armeabi-v7a/*.so build/apk/lib/armeabi-v7a/
cp libs/lumo/*.so build/apk/lib/armeabi-v7a/
cp -r resources/fairplay build/apk/
(cd build/apk && zip -q -r ../unsigned.apk classes*.dex lib fairplay)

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
    --out Flux-v1.3-hisense.apk build/aligned.apk

echo "== verify"
"$BUILD_TOOLS/apksigner" verify --verbose Flux-v1.3-hisense.apk | head -8
"$BUILD_TOOLS/aapt" dump badging Flux-v1.3-hisense.apk | grep -E "package:|sdkVersion|targetSdkVersion|native-code|launchable-activity|application-label:"
ls -la Flux-v1.3-hisense.apk
echo "BUILD OK"
