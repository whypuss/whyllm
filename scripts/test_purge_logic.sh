#!/usr/bin/env bash
# 編譯並執行 PurgePromptLayer 回歸測試（僅需 JDK 與 Android platform android.jar）。
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
ANDROID_JAR="$SDK/platforms/android-35/android.jar"
if [[ ! -f "$ANDROID_JAR" ]]; then
  ANDROID_JAR="$(ls "$SDK"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -1)"
fi
[[ -f "$ANDROID_JAR" ]] || { echo "[ERR] android.jar not found under $SDK" >&2; exit 1; }

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
javac --release 11 -cp "$ANDROID_JAR" -d "$TMP" \
  "$APP_DIR/src/com/whypuss/whyllm/PurgePromptLayer.java" \
  "$APP_DIR/tests/TestPurge.java"
java -cp "$TMP:$ANDROID_JAR" TestPurge
