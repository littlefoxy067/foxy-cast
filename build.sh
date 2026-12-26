#!/usr/bin/env bash
# FoxyCast manual APK build: aapt2 + javac + d8 + zipalign + apksigner (no Gradle)
set -euo pipefail
cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-$HOME/workspace/android-sdk}"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
if [ -z "${JAVA_HOME:-}" ]; then
  if [ -d "$HOME/workspace/tools/jdk-17.0.21.1+2" ]; then
    export JAVA_HOME="$HOME/workspace/tools/jdk-17.0.21.1+2"
  elif [ -d /usr/lib/jvm/java-17-openjdk-amd64 ]; then
    export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
  fi
fi
export PATH="${JAVA_HOME:+$JAVA_HOME/bin:}$PATH"

rm -rf build && mkdir -p build/classes build/dex build/res

"$BT/aapt2" compile --dir res -o build/res/res.zip
"$BT/aapt2" link -o build/base.apk \
  -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml \
  --min-sdk-version 23 --target-sdk-version 34 \
  build/res/res.zip

javac -encoding UTF-8 -source 17 -target 17 -cp "$ANDROID_JAR" \
  -d build/classes \
  src/com/litfoxy/cast/MainActivity.java \
  src/com/litfoxy/cast/CastService.java \
  src/com/litfoxy/cast/UpdateProvider.java \
  src/com/litfoxy/cast/RemoteService.java

"$BT/d8" --lib "$ANDROID_JAR" --min-api 23 \
  --output build/dex \
  $(find build/classes -name '*.class')

cp build/base.apk build/unsigned.apk
(cd build/dex && zip -q ../unsigned.apk classes.dex)

"$BT/zipalign" -f 4 build/unsigned.apk build/aligned.apk
if [ ! -f debug.keystore ]; then
  keytool -genkeypair -keystore debug.keystore -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Foxy Tech,C=KE" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android \
  --key-pass pass:android --out foxy-cast.apk build/aligned.apk

"$BT/apksigner" verify --verbose foxy-cast.apk
"$BT/aapt2" dump badging foxy-cast.apk > build/badging.txt; head -8 build/badging.txt
ls -lh foxy-cast.apk
sha256sum foxy-cast.apk
