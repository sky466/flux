#!/bin/bash
# Build Flux IPA (TrollStore) on Linux with an iPhoneOS SDK + ldid.
# Set SDK and LDID env vars, or place them at ./sdks/iPhoneOS16.5.sdk and ./ldid.
set -e
cd "$(dirname "$0")"
SDK="${SDK:-$PWD/sdks/iPhoneOS16.5.sdk}"
LDID="${LDID:-$PWD/ldid}"
CLANG="${CLANG:-/usr/lib/llvm-23/bin/clang}"
LLD="${LLD:-/usr/lib/llvm-23/bin/ld64.lld}"
APP="build/Payload/m3u8player.app"
rm -rf build
mkdir -p "$APP"
"$CLANG" -fuse-ld="$LLD" -target arm64-apple-ios14.0 -isysroot "$SDK" \
    -fobjc-arc -O2 -Wl,-platform_version,ios,14.0,16.5 -Wall \
    -Wno-deprecated-declarations \
    -framework UIKit -framework AVFoundation -framework AVKit \
    -framework UniformTypeIdentifiers -framework CoreGraphics -framework MediaPlayer -framework CoreMedia \
    -framework Foundation \
    -o "$APP/m3u8player" main.m
APPEX="$APP/PlugIns/Share.appex"
mkdir -p "$APPEX"
"$CLANG" -fuse-ld="$LLD" -target arm64-apple-ios14.0 -isysroot "$SDK" \
    -fobjc-arc -O2 -Wl,-platform_version,ios,14.0,16.5 -Wall \
    -Wno-deprecated-declarations -fapplication-extension -Wl,-e,_NSExtensionMain \
    -framework UIKit -framework UniformTypeIdentifiers -framework Foundation \
    -o "$APPEX/Share" share.m
cp share-Info.plist "$APPEX/Info.plist"
chmod 644 "$APPEX/Info.plist"
chmod 755 "$APPEX/Share"
cp "$APPEX/Share" /tmp/flux-share-sign && chmod 755 /tmp/flux-share-sign
"$LDID" -S"$PWD/share-entitlements.plist" /tmp/flux-share-sign
cp /tmp/flux-share-sign "$APPEX/Share" && chmod 755 "$APPEX/Share"
chmod 755 "$APP/PlugIns" "$APPEX"
cp Info.plist AppIcon*.png "$APP/"
chmod 644 "$APP"/*.plist "$APP"/*.png
chmod 755 "$APP/m3u8player"
cp "$APP/m3u8player" /tmp/flux-sign && chmod 755 /tmp/flux-sign
"$LDID" -S"$PWD/entitlements.plist" /tmp/flux-sign
cp /tmp/flux-sign "$APP/m3u8player" && chmod 755 "$APP/m3u8player"
chmod 755 build/Payload "$APP"
(cd build && zip -qr ../Flux-v1.1.ipa Payload)
echo "BUILD OK: Flux-v1.1.ipa"
