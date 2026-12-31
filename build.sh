#!/bin/bash
# Usage: ./build.sh [out.apk] (default: build/iJoyCompanion-v0.38.apk)
set -euo pipefail
SRC="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
: "${SDK:?Set ANDROID_SDK_ROOT or ANDROID_HOME}"
: "${ECJ_JAR:?Set ECJ_JAR to the path to ecj.jar}"
if [ -n "${JAVA_HOME:-}" ]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
AJ="$SDK/platforms/android-28/android.jar"
BT="$SDK/build-tools/34.0.0"
KS="${COMPANION_KEYSTORE:-$SRC/debug.keystore}"
for file in "$AJ" "$ECJ_JAR" "$KS"; do
  [ -r "$file" ] || { printf 'Missing required build input: %s\n' "$file" >&2; exit 1; }
done
OUT="${1:-$SRC/build/iJoyCompanion-v0.38.apk}"
mkdir -p "$SRC/build" "$(dirname "$OUT")"
B=$(mktemp -d "$SRC/build/tmp.XXXXXX")
trap 'rm -rf "$B"' EXIT
mkdir -p "$B/pkg" "$B/gen" "$B/classes" "$B/dex"
"$BT/aapt2" compile --dir "$SRC/src/main/res" -o "$B/res.zip"
"$BT/aapt2" link -o "$B/pkg/base.apk" -I "$AJ" \
  --manifest "$SRC/src/main/AndroidManifest.xml" --java "$B/gen" \
  --min-sdk-version 26 --target-sdk-version 28 "$B/res.zip"
find "$SRC/src/main/java" "$B/gen" -name '*.java' > "$B/srcs.txt"
java -jar "$ECJ_JAR" -1.8 -nowarn -bootclasspath "$AJ:$BT/core-lambda-stubs.jar" \
  -classpath "$AJ" -d "$B/classes" @"$B/srcs.txt"
(cd "$B/classes" && zip -q -r ../classes.jar .)
"$BT/d8" --lib "$AJ" --min-api 26 --output "$B/dex" "$B/classes.jar"
cp "$B/pkg/base.apk" "$B/pkg/app.apk"
(cd "$B/dex" && zip -q ../pkg/app.apk classes.dex)
"$BT/zipalign" -f 4 "$B/pkg/app.apk" "$B/pkg/aligned.apk"
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android --ks-key-alias androiddebugkey --out "$OUT" "$B/pkg/aligned.apk"
"$BT/zipalign" -c 4 "$OUT"
"$BT/apksigner" verify "$OUT"
printf 'OK: %s\n' "$OUT"
