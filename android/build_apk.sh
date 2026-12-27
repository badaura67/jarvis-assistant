#!/usr/bin/env bash
set -euo pipefail

# Builds a signed installable Android APK with real CameraX + MediaPipe Tasks Vision
# (on-device EfficientDet-Lite0 TFLite model) using Gradle + Android SDK.
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-/opt/android-sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
BUILD_TOOLS="${ANDROID_BUILD_TOOLS:-35.0.0}"
BT="$ANDROID_HOME/build-tools/$BUILD_TOOLS"

MODEL_PATH="$SCRIPT_DIR/assets/efficientdet_lite0.tflite"
if [[ ! -f "$MODEL_PATH" ]]; then
  echo "[0/2] Downloading MediaPipe EfficientDet-Lite0 INT8 model..."
  curl -fsSL -o "$MODEL_PATH" \
    "https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/int8/1/efficientdet_lite0.tflite"
fi

echo "[1/2] Building APK with Gradle (CameraX + MediaPipe Vision)..."
gradle --no-daemon -p "$SCRIPT_DIR" assembleDebug

BUILT_APK="$SCRIPT_DIR/build/outputs/apk/debug/JARVIS-debug.apk"
if [[ ! -f "$BUILT_APK" ]]; then
  BUILT_APK="$(find "$SCRIPT_DIR/build/outputs/apk/debug" -name '*.apk' | head -n 1)"
fi

if [[ -z "${BUILT_APK:-}" || ! -f "$BUILT_APK" ]]; then
  echo "ERROR: Built APK not found under $SCRIPT_DIR/build/outputs/apk/debug" >&2
  exit 1
fi

mkdir -p "$ROOT_DIR/releases"
OUT_APK="$ROOT_DIR/releases/JARVIS-phase0-premium-ui.apk"
cp -f "$BUILT_APK" "$OUT_APK"

echo "[2/2] Verifying APK signature..."
"$BT/apksigner" verify "$OUT_APK"
ls -lh "$OUT_APK"
echo "SUCCESS: Built signed APK at $OUT_APK"
