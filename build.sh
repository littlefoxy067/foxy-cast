#!/usr/bin/env bash
# FoxyCast manual build: two APKs, Phone sender + TV receiver. No Gradle.
set -euo pipefail
cd "$(dirname "$0")"
SDK="${ANDROID_HOME:-$HOME/workspace/android-sdk}"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
if [ -z "${JAVA_HOME:-}" ]; then
  if [ -d "$HOME/workspace/tools/jdk-17.0.21.1+2" ]; then export JAVA_HOME="$HOME/workspace/tools/jdk-17.0.21.1+2";
  elif [ -d /usr/lib/jvm/java-17-openjdk-amd64 ]; then export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64; fi
fi
export PATH="${JAVA_HOME:+$JAVA_HOME/bin:}$PATH"
if [ ! -f debug.keystore ]; then
  keytool -genkeypair -keystore debug.keystore -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Foxy Tech,C=KE" >/dev/null 2>&1
fi

build_flavor() { # name manifest is_tv version_json output
  local name="$1" manifest="$2" is_tv="$3" vjson="$4" out="$5"
  rm -rf "build-$name" && mkdir -p "build-$name/classes" "build-$name/dex" "build-$name/res" "build-$name/gen/com/litfoxy/cast"
  cat > "build-$name/gen/com/litfoxy/cast/Flavor.java" <<EOF
package com.litfoxy.cast;
final class Flavor {
    static final boolean IS_TV = $is_tv;
    static final String UPDATE_JSON_URL =
        "https://raw.githubusercontent.com/littlefoxy067/foxy-cast/main/$vjson";
    private Flavor() {}
}
EOF
  "$BT/aapt2" compile --dir res -o "build-$name/res/res.zip"
  "$BT/aapt2" link -o "build-$name/base.apk" -I "$ANDROID_JAR" \
    --manifest "$manifest" --min-sdk-version 23 --target-sdk-version 34 \
    "build-$name/res/res.zip"
  javac -encoding UTF-8 -source 17 -target 17 -cp "$ANDROID_JAR" \
    -d "build-$name/classes" \
    "build-$name/gen/com/litfoxy/cast/Flavor.java" \
    src/com/litfoxy/cast/MainActivity.java \
    src/com/litfoxy/cast/CastService.java \
    src/com/litfoxy/cast/UpdateProvider.java \
    src/com/litfoxy/cast/RemoteService.java
  "$BT/d8" --lib "$ANDROID_JAR" --min-api 23 --output "build-$name/dex" \
    $(find "build-$name/classes" -name '*.class')
  cp "build-$name/base.apk" "build-$name/unsigned.apk"
  (cd "build-$name/dex" && zip -q ../unsigned.apk classes.dex)
  "$BT/zipalign" -f 4 "build-$name/unsigned.apk" "build-$name/aligned.apk"
  "$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android \
    --key-pass pass:android --out "$out" "build-$name/aligned.apk"
  "$BT/apksigner" verify "$out"
  "$BT/aapt2" dump badging "$out" > "build-$name/badging.txt"
  grep -E "^(package|application-label:|sdkVersion|targetSdkVersion|launchable-activity|leanback-launchable-activity)" "build-$name/badging.txt" || true
  ls -lh "$out"; sha256sum "$out"
}

build_flavor phone AndroidManifest-phone.xml false version-phone.json foxy-cast-phone.apk
build_flavor tv    AndroidManifest-tv.xml    true  version-tv.json    foxy-cast-tv.apk
echo "Done: foxy-cast-phone.apk + foxy-cast-tv.apk"
