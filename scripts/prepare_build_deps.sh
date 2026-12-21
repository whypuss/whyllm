#!/usr/bin/env bash
# 下載並解開 whyllm APK 編譯所需的第三方依賴（CI 與乾淨機器用；已存在的檔案會跳過）。
# 依賴：curl、unzip、tar；輸出到 $WHYLLM_DEPS_DIR（預設 <repo>/.deps）。
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
DEPS="${WHYLLM_DEPS_DIR:-$APP_DIR/.deps}"
LITERT_VER="2.4.1"
LITERTLM_VER="0.20.1"
SHIZUKU_VER="13.1.5"
LLAMA_COMMIT="4530d1c836d84d77a9956e2f2d7d575cf0ccb0b2"
LLAMA_PREBUILT_URL="${LLAMA_PREBUILT_URL:-https://github.com/whypuss/whyllm/releases/download/v8.5.1-litert-fix/whyllm.apk}"

mkdir -p "$DEPS"

fetch() {
  local url="$1" dest="$2"
  if [[ -s "$dest" ]]; then return 0; fi
  mkdir -p "$(dirname "$dest")"
  echo "[deps] download $(basename "$dest")"
  curl -fsSL --retry 4 --retry-delay 2 --connect-timeout 20 -o "$dest.part" "$url"
  mv "$dest.part" "$dest"
}

extract_aar() {
  local aar="$1" out="$2"
  if [[ -f "$out/classes.jar" ]]; then return 0; fi
  mkdir -p "$out"
  if unzip -l "$aar" | grep -q 'jni/arm64-v8a/'; then
    unzip -oq "$aar" 'classes.jar' 'jni/arm64-v8a/*' -d "$out"
  else
    unzip -oq "$aar" 'classes.jar' -d "$out"
  fi
}

# ── LiteRT-LM 0.20.1 + LiteRT 2.4.1（Google Maven） ──
LITERT_DIR="$DEPS/litert-deps"
LITERT_DL="$LITERT_DIR/downloaded"
GOOGLE_MAVEN="https://dl.google.com/dl/android/maven2"
MAVEN_CENTRAL="https://repo1.maven.org/maven2"

fetch "$GOOGLE_MAVEN/com/google/ai/edge/litert/litert/$LITERT_VER/litert-$LITERT_VER.aar" \
  "$LITERT_DL/litert-$LITERT_VER.aar"
fetch "$GOOGLE_MAVEN/com/google/ai/edge/litert/litert-gpu/$LITERT_VER/litert-gpu-$LITERT_VER.aar" \
  "$LITERT_DL/litert-gpu-$LITERT_VER.aar"
fetch "$GOOGLE_MAVEN/com/google/ai/edge/litert/litert-npu-runtime-mediatek/$LITERT_VER/litert-npu-runtime-mediatek-$LITERT_VER.aar" \
  "$LITERT_DL/litert-npu-runtime-mediatek-$LITERT_VER.aar"
fetch "$GOOGLE_MAVEN/com/google/ai/edge/litertlm/litertlm-android/$LITERTLM_VER/litertlm-android-$LITERTLM_VER.aar" \
  "$LITERT_DL/litertlm-android-$LITERTLM_VER.aar"

extract_aar "$LITERT_DL/litert-$LITERT_VER.aar" "$LITERT_DIR/extracted/litert"
extract_aar "$LITERT_DL/litert-gpu-$LITERT_VER.aar" "$LITERT_DIR/extracted/litert-gpu"
extract_aar "$LITERT_DL/litert-npu-runtime-mediatek-$LITERT_VER.aar" "$LITERT_DIR/extracted/litert-npu"
extract_aar "$LITERT_DL/litertlm-android-$LITERTLM_VER.aar" "$LITERT_DIR/extracted/litertlm"

fetch "$MAVEN_CENTRAL/com/google/code/gson/gson/2.14.0/gson-2.14.0.jar" "$LITERT_DIR/jars/gson-2.14.0.jar"
fetch "$MAVEN_CENTRAL/org/jetbrains/kotlin/kotlin-stdlib/2.4.0/kotlin-stdlib-2.4.0.jar" "$LITERT_DIR/jars/kotlin-stdlib-2.4.0.jar"
fetch "$MAVEN_CENTRAL/org/jetbrains/kotlin/kotlin-reflect/2.4.0/kotlin-reflect-2.4.0.jar" "$LITERT_DIR/jars/kotlin-reflect-2.4.0.jar"
fetch "$MAVEN_CENTRAL/org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.11.0/kotlinx-coroutines-core-jvm-1.11.0.jar" \
  "$LITERT_DIR/jars/kotlinx-coroutines-core-jvm-1.11.0.jar"
fetch "$MAVEN_CENTRAL/org/jetbrains/kotlinx/kotlinx-coroutines-android/1.11.0/kotlinx-coroutines-android-1.11.0.jar" \
  "$LITERT_DIR/jars/kotlinx-coroutines-android-1.11.0.jar"

# ── Shizuku 13.1.5（Maven Central） ──
SHIZUKU_DIR="$DEPS/shizuku-deps"
for artifact in api provider aidl shared; do
  fetch "$MAVEN_CENTRAL/dev/rikka/shizuku/$artifact/$SHIZUKU_VER/$artifact-$SHIZUKU_VER.aar" \
    "$SHIZUKU_DIR/$artifact.aar"
  extract_aar "$SHIZUKU_DIR/$artifact.aar" "$SHIZUKU_DIR/extracted/$artifact"
done

# ── llama.cpp 標頭（釘死版本） + 預編譯 arm64 .so（取自上一版已簽章 APK） ──
LLAMA_DIR="$DEPS/llama-src"
if [[ ! -f "$LLAMA_DIR/include/llama.h" || ! -f "$LLAMA_DIR/tools/mtmd/mtmd.h" ]]; then
  LLAMA_TAR="$DEPS/llama-$LLAMA_COMMIT.tar.gz"
  fetch "https://github.com/ggml-org/llama.cpp/archive/$LLAMA_COMMIT.tar.gz" "$LLAMA_TAR"
  mkdir -p "$LLAMA_DIR"
  tar -xzf "$LLAMA_TAR" -C "$LLAMA_DIR" --strip-components=1
fi

LLAMA_BIN="$DEPS/llama-bin"
if [[ ! -f "$LLAMA_BIN/bin/libllama.so" || ! -f "$LLAMA_BIN/bin/libggml-vulkan.so" ]]; then
  PREBUILT_APK="$DEPS/llama-prebuilt.apk"
  fetch "$LLAMA_PREBUILT_URL" "$PREBUILT_APK"
  mkdir -p "$LLAMA_BIN/bin"
  unzip -j -oq "$PREBUILT_APK" \
    'lib/arm64-v8a/libggml-base.so' \
    'lib/arm64-v8a/libggml-cpu.so' \
    'lib/arm64-v8a/libggml-vulkan.so' \
    'lib/arm64-v8a/libggml.so' \
    'lib/arm64-v8a/libllama.so' \
    'lib/arm64-v8a/libmtmd.so' \
    -d "$LLAMA_BIN/bin"
fi

echo "[deps] ready: $DEPS"
