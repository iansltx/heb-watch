#!/bin/sh
# Builds the HEB List Bridge companion APK with the Android SDK command-line
# tools only (no Gradle, no AndroidX). Requires: Android SDK with a platform
# (android-33) and build-tools (aapt2, d8, zipalign, apksigner), plus a JDK.
# Set ANDROID_HOME / BUILD_TOOLS if your SDK lives elsewhere.
set -e

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT="${BUILD_TOOLS:-$SDK/build-tools/33.0.2}"
AJ="${ANDROID_JAR:-$SDK/platforms/android-33/android.jar}"
OUT="$ROOT/build/companion"

rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes"

"$BT/aapt2" compile --dir "$HERE/res" -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/base.apk" -I "$AJ" \
  --manifest "$HERE/AndroidManifest.xml" \
  --min-sdk-version 24 --target-sdk-version 33 \
  --java "$OUT/gen" "$OUT/res.zip"

javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 -classpath "$AJ" -d "$OUT/classes" \
  $(find "$HERE/src" "$OUT/gen" -name '*.java')

(cd "$OUT/classes" && jar cf "$OUT/classes.jar" .)
"$BT/d8" --lib "$AJ" --min-api 24 --output "$OUT" $(find "$OUT/classes" -name '*.class')

(cd "$OUT" && cp base.apk app.apk && zip -q -j app.apk classes.dex)
"$BT/zipalign" -f 4 "$OUT/app.apk" "$OUT/app-aligned.apk"

KS="$HERE/heblist.keystore"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -alias heblist \
    -storepass heblist -keypass heblist \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=HEB List Bridge, O=heb-watch"
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:heblist --key-pass pass:heblist \
  --out "$OUT/heb-list-bridge.apk" "$OUT/app-aligned.apk"
"$BT/apksigner" verify "$OUT/heb-list-bridge.apk"
echo "Built: $OUT/heb-list-bridge.apk"