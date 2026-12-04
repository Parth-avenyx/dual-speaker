#!/bin/bash
# Builds dual-speaker.apk with Ubuntu's Android tools (no Gradle, no Android Studio).
#   apt-get install aapt apksigner zipalign dalvik-exchange android-sdk-platform-23 openjdk-17-jdk-headless
# Signing key: set KEYSTORE / KEY_ALIAS / KEY_PASS, or a local debug key is created in ~/.dualspeaker/.
set -e
cd "$(dirname "$0")"
SDK=/usr/lib/android-sdk/platforms/android-23/android.jar
JDK=/usr/lib/jvm/java-17-openjdk-amd64/bin
KEYSTORE=${KEYSTORE:-$HOME/.dualspeaker/release.keystore}
KEY_ALIAS=${KEY_ALIAS:-dualspeaker}
KEY_PASS=${KEY_PASS:-dualspeaker}
OUT=${OUT:-build/dual-speaker.apk}

rm -rf build && mkdir -p build/classes build/dex
$JDK/javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$SDK" -Xlint:-options \
  -d build/classes $(find src -name '*.java')
dalvik-exchange --dex --output=build/dex/classes.dex build/classes
cp ../room.js ../player.js ../opus-decoder.min.js assets/   # shared with the join page
aapt package -f -M AndroidManifest.xml -S res -A assets -I "$SDK" -F build/unsigned.apk
python3 tools/patch_manifest.py build/unsigned.apk
(cd build/dex && aapt add ../unsigned.apk classes.dex >/dev/null)
zipalign -f 4 build/unsigned.apk build/aligned.apk
if [ ! -f "$KEYSTORE" ]; then
  mkdir -p "$(dirname "$KEYSTORE")"
  $JDK/keytool -genkeypair -keystore "$KEYSTORE" -storepass "$KEY_PASS" -keypass "$KEY_PASS" \
    -alias "$KEY_ALIAS" -keyalg RSA -keysize 3072 -validity 10000 \
    -dname "CN=Dual Speaker, O=Dual Speaker" >/dev/null 2>&1
fi
apksigner sign --ks "$KEYSTORE" --ks-pass "pass:$KEY_PASS" --key-pass "pass:$KEY_PASS" \
  --ks-key-alias "$KEY_ALIAS" --out "$OUT" build/aligned.apk
apksigner verify "$OUT"
echo "Built $OUT"
