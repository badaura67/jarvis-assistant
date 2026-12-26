#!/usr/bin/env bash
set -euo pipefail

# Builds a signed installable Android APK using pure Android SDK tools (zero Maven downloads!).
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
ANDROID_HOME="${ANDROID_HOME:-/opt/android-sdk}"
BUILD_TOOLS="${ANDROID_BUILD_TOOLS:-35.0.0}"
PLATFORM="${ANDROID_PLATFORM:-android-35}"

BT="$ANDROID_HOME/build-tools/$BUILD_TOOLS"
ANDROID_JAR="$ANDROID_HOME/platforms/$PLATFORM/android.jar"

if [[ ! -f "$ANDROID_JAR" ]]; then
  echo "ERROR: $ANDROID_JAR not found." >&2
  exit 1
fi

BUILD="$SCRIPT_DIR/build"
rm -rf "$BUILD"
mkdir -p "$BUILD/compiled_res" "$BUILD/gen" "$BUILD/classes" "$BUILD/dex" "$BUILD/assets"

# Copy self-contained phone web assets (never copy .env or backend data!)
cp "$SCRIPT_DIR/assets/"* "$BUILD/assets/" 2>/dev/null || true
if [[ ! -f "$BUILD/assets/index.html" ]]; then
  cp "$ROOT_DIR/index.html" "$ROOT_DIR/styles.css" "$ROOT_DIR/icon.svg" "$ROOT_DIR/manifest.json" "$BUILD/assets/"
fi

echo "[1/6] Compiling resources with aapt2..."
"$BT/aapt2" compile --dir "$SCRIPT_DIR/res" -o "$BUILD/compiled_res.zip"

echo "[2/6] Linking resources & generating R.java..."
"$BT/aapt2" link \
  -I "$ANDROID_JAR" \
  --manifest "$SCRIPT_DIR/AndroidManifest.xml" \
  -A "$BUILD/assets" \
  --java "$BUILD/gen" \
  -o "$BUILD/app-unaligned.apk" \
  "$BUILD/compiled_res.zip"

echo "[3/6] Compiling Java sources..."
javac -source 17 -target 17 -classpath "$ANDROID_JAR" \
  -d "$BUILD/classes" \
  "$BUILD/gen/com/jarvis/assistant/R.java" \
  "$SCRIPT_DIR/src/com/jarvis/assistant/MainActivity.java"

echo "[4/6] Dexing bytecode with d8..."
find "$BUILD/classes" -name '*.class' -print0 | xargs -0 "$BT/d8" --lib "$ANDROID_JAR" --output "$BUILD/dex"

echo "[5/6] Packaging classes.dex & aligning APK..."
(cd "$BUILD/dex" && zip -q "$BUILD/app-unaligned.apk" classes.dex)
"$BT/zipalign" -f 4 "$BUILD/app-unaligned.apk" "$BUILD/app-aligned.apk"

KEYSTORE="$BUILD/debug.keystore"
keytool -genkeypair -v -keystore "$KEYSTORE" \
  -storepass android -alias jarvisdebug -keypass android \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -dname "CN=JARVIS Assistant,O=JARVIS,C=IN" >/dev/null 2>&1

OUT_APK="$ROOT_DIR/JARVIS-v2.0.apk"
echo "[6/6] Signing APK..."
"$BT/apksigner" sign \
  --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
  --out "$OUT_APK" "$BUILD/app-aligned.apk"

"$BT/apksigner" verify "$OUT_APK"
rm -f "$KEYSTORE"
ls -lh "$OUT_APK"
echo "SUCCESS: Built signed APK at $OUT_APK"
