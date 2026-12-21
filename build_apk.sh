#!/usr/bin/env bash
# 零 Gradle、原生編譯並簽章 whyllm.apk（含 Gemma-3 + Qwen3 + llama.cpp Vulkan/CPU + Google LiteRT-LM & MediaTek NPU）
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
DEPS_DIR="${WHYLLM_DEPS_DIR:-$APP_DIR/.deps}"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
BUILD_TOOLS="$SDK/build-tools/37.0.0"
if [[ ! -d "$BUILD_TOOLS" ]]; then
  BUILD_TOOLS="$SDK/build-tools/35.0.0"
fi
if [[ ! -d "$BUILD_TOOLS" ]]; then
  BUILD_TOOLS="$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1 || true)"
fi
ANDROID_JAR="$SDK/platforms/android-35/android.jar"
if [[ ! -f "$ANDROID_JAR" ]]; then
  ANDROID_JAR="$(ls "$SDK"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -1 || true)"
fi
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "$NDK" || ! -d "$NDK" ]]; then
  if [[ -d "$SDK/ndk/29.0.14206865" ]]; then
    NDK="$SDK/ndk/29.0.14206865"
  else
    NDK="$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -1 || true)"
  fi
fi
HOST_TAG=""
for tag in linux-x86_64 darwin-x86_64 darwin-arm64; do
  if [[ -x "$NDK/toolchains/llvm/prebuilt/$tag/bin/clang++" ]]; then
    HOST_TAG="$tag"
    break
  fi
done
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
NDK_CLANG="$TOOLCHAIN/aarch64-linux-android30-clang++"
NDK_STRIP="$TOOLCHAIN/llvm-strip"
LLAMA_SRC="${LLAMA_SRC:-}"
if [[ -z "$LLAMA_SRC" ]]; then
  if [[ -f "/Users/whypuss/.gemini/antigravity/scratch/llama-cpp-android/tools/mtmd/mtmd.h" ]]; then
    LLAMA_SRC="/Users/whypuss/.gemini/antigravity/scratch/llama-cpp-android"
  else
    LLAMA_SRC="$DEPS_DIR/llama-src"
  fi
fi
LLAMA_BLD="${LLAMA_BLD:-}"
if [[ -z "$LLAMA_BLD" ]]; then
  if [[ -f "$LLAMA_SRC/build-android-arm64-vk/bin/libggml-vulkan.so" ]]; then
    LLAMA_BLD="$LLAMA_SRC/build-android-arm64-vk"
  elif [[ -f "$LLAMA_SRC/build-android-arm64/bin/libllama.so" ]]; then
    LLAMA_BLD="$LLAMA_SRC/build-android-arm64"
  else
    LLAMA_BLD="$DEPS_DIR/llama-bin"
  fi
fi
if [[ -z "${LITERT_DEPS:-}" ]]; then
  if [[ -f "/Volumes/Lexar/MacOffload/cache/litert-deps/extracted/litertlm/classes.jar" ]]; then
    LITERT_DEPS="/Volumes/Lexar/MacOffload/cache/litert-deps"
  else
    LITERT_DEPS="$DEPS_DIR/litert-deps"
  fi
fi
if [[ -z "${SHIZUKU_DEPS:-}" ]]; then
  if [[ -f "/Volumes/Lexar/MacOffload/cache/shizuku-deps/extracted/api/classes.jar" ]]; then
    SHIZUKU_DEPS="/Volumes/Lexar/MacOffload/cache/shizuku-deps"
  else
    SHIZUKU_DEPS="$DEPS_DIR/shizuku-deps"
  fi
fi
if [[ -z "${JAVA_HOME:-}" && -d "/Applications/Android Studio.app/Contents/jbr/Contents/Home" ]]; then
  JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
fi
if [[ -n "${JAVA_HOME:-}" ]]; then
  export PATH="$JAVA_HOME/bin:$PATH"
fi
export PATH="$BUILD_TOOLS:$PATH"

if [[ ! -x "$NDK_CLANG" || ! -f "$ANDROID_JAR" || -z "$BUILD_TOOLS" ]]; then
  echo "[ERR] Android SDK/NDK 不完整：SDK=$SDK NDK=$NDK BUILD_TOOLS=$BUILD_TOOLS ANDROID_JAR=$ANDROID_JAR" >&2
  exit 1
fi

if [[ ! -f "$LITERT_DEPS/extracted/litertlm/classes.jar" \
   || ! -f "$SHIZUKU_DEPS/extracted/api/classes.jar" \
   || ! -f "$LLAMA_BLD/bin/libllama.so" \
   || ! -f "$LLAMA_SRC/include/llama.h" \
   || ! -f "$LLAMA_SRC/tools/mtmd/mtmd.h" ]]; then
  WHYLLM_DEPS_DIR="$DEPS_DIR" bash "$APP_DIR/scripts/prepare_build_deps.sh"
fi

BUILD_DIR="$APP_DIR/build"
rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$BUILD_DIR/res_compiled" "$BUILD_DIR/lib/arm64-v8a" "$BUILD_DIR/java_res"

# 0a. 交叉編譯 Gemma-3 + Qwen3 .safetensors 原生引擎
"$NDK_CLANG" -std=c++17 -O3 -shared -fPIC \
  -march=armv8.2-a+dotprod+fp16 \
  "$APP_DIR/jni/gemma3_engine.cpp" \
  "$APP_DIR/jni/gemma3_jni.cpp" \
  "$APP_DIR/jni/qwen3_engine.cpp" \
  "$APP_DIR/jni/qwen3_jni.cpp" \
  -llog -lm -pthread -static-libstdc++ \
  -o "$BUILD_DIR/lib/arm64-v8a/libwhyllm_gemma3.so"

# 0b. 複製 llama.cpp + libmtmd (+ Vulkan GPU) 共享庫並編譯 libwhyllm_vlm.so JNI 橋接
for lib in libggml-base.so libggml-cpu.so libggml.so libllama.so libmtmd.so; do
  cp "$LLAMA_BLD/bin/$lib" "$BUILD_DIR/lib/arm64-v8a/$lib"
done
if [[ -f "$LLAMA_BLD/bin/libggml-vulkan.so" ]]; then
  cp "$LLAMA_BLD/bin/libggml-vulkan.so" "$BUILD_DIR/lib/arm64-v8a/libggml-vulkan.so"
fi
# 複製 NDK libc++_shared.so（供 llama.cpp 共享庫使用）
cp "$NDK/toolchains/llvm/prebuilt/$HOST_TAG/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so" \
  "$BUILD_DIR/lib/arm64-v8a/libc++_shared.so"

"$NDK_CLANG" -std=c++17 -O3 -shared -fPIC \
  -march=armv8.2-a+dotprod+i8mm+fp16 \
  -I"$LLAMA_SRC/include" \
  -I"$LLAMA_SRC/ggml/include" \
  -I"$LLAMA_SRC/tools/mtmd" \
  "$APP_DIR/jni/vlm_jni.cpp" \
  -L"$BUILD_DIR/lib/arm64-v8a" \
  -lllama -lmtmd -lggml -lggml-base -lggml-cpu -llog -lm -pthread \
  -Wl,-rpath,'$ORIGIN' \
  -o "$BUILD_DIR/lib/arm64-v8a/libwhyllm_vlm.so"

# 瘦身自編譯 .so（移除除錯符號）
"$NDK_STRIP" --strip-unneeded "$BUILD_DIR/lib/arm64-v8a/"*.so

# 0c. 複製 Google LiteRT-LM 0.20.1 + LiteRT 2.4.1 (GPU + MediaTek NPU 890) 原廠預編譯 .so（保持原封不動）
cp "$LITERT_DEPS/extracted/litertlm/jni/arm64-v8a/liblitertlm_jni.so" "$BUILD_DIR/lib/arm64-v8a/"
cp "$LITERT_DEPS/extracted/litert/jni/arm64-v8a/libLiteRt.so" "$BUILD_DIR/lib/arm64-v8a/"
cp "$LITERT_DEPS/extracted/litert-gpu/jni/arm64-v8a/libLiteRtClGlAccelerator.so" "$BUILD_DIR/lib/arm64-v8a/"
cp "$LITERT_DEPS/extracted/litert-npu/jni/arm64-v8a/libLiteRtCompilerPlugin_MediaTek.so" "$BUILD_DIR/lib/arm64-v8a/"
cp "$LITERT_DEPS/extracted/litert-npu/jni/arm64-v8a/libLiteRtDispatch_MediaTek.so" "$BUILD_DIR/lib/arm64-v8a/"

LITERT_JARS=(
  "$LITERT_DEPS/extracted/litertlm/classes.jar"
  "$LITERT_DEPS/extracted/litert/classes.jar"
  "$LITERT_DEPS/jars/gson-2.14.0.jar"
  "$LITERT_DEPS/jars/kotlin-stdlib-2.4.0.jar"
  "$LITERT_DEPS/jars/kotlin-reflect-2.4.0.jar"
  "$LITERT_DEPS/jars/kotlinx-coroutines-core-jvm-1.11.0.jar"
  "$LITERT_DEPS/jars/kotlinx-coroutines-android-1.11.0.jar"
  "$SHIZUKU_DEPS/extracted/api/classes.jar"
  "$SHIZUKU_DEPS/extracted/provider/classes.jar"
  "$SHIZUKU_DEPS/extracted/aidl/classes.jar"
  "$SHIZUKU_DEPS/extracted/shared/classes.jar"
)

# litertlm-android 0.20.1 以 JDK 25 (major 69) 封裝；僅供 JDK 21 javac 讀取簽章用（d8 仍使用原版未修改 classes.jar）
LITERTLM_COMPILE_JAR="$BUILD_DIR/litertlm_javac_cp.jar"
python3 - "$LITERT_DEPS/extracted/litertlm/classes.jar" "$LITERTLM_COMPILE_JAR" <<'PY'
import sys, zipfile, struct
src, dst = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(src, "r") as zin, zipfile.ZipFile(dst, "w", zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        data = zin.read(item.filename)
        if item.filename.endswith(".class") and len(data) >= 8 and data[:4] == b"\xca\xfe\xba\xbe":
            major = struct.unpack(">H", data[6:8])[0]
            if major > 65:
                data = data[:6] + struct.pack(">H", 65) + data[8:]
        zout.writestr(item, data)
PY

LITERT_JAVAC_JARS=(
  "$LITERTLM_COMPILE_JAR"
  "$LITERT_DEPS/extracted/litert/classes.jar"
  "$LITERT_DEPS/jars/gson-2.14.0.jar"
  "$LITERT_DEPS/jars/kotlin-stdlib-2.4.0.jar"
  "$LITERT_DEPS/jars/kotlin-reflect-2.4.0.jar"
  "$LITERT_DEPS/jars/kotlinx-coroutines-core-jvm-1.11.0.jar"
  "$LITERT_DEPS/jars/kotlinx-coroutines-android-1.11.0.jar"
  "$SHIZUKU_DEPS/extracted/api/classes.jar"
  "$SHIZUKU_DEPS/extracted/provider/classes.jar"
  "$SHIZUKU_DEPS/extracted/aidl/classes.jar"
  "$SHIZUKU_DEPS/extracted/shared/classes.jar"
)
LITERT_CP="$(IFS=:; echo "${LITERT_JAVAC_JARS[*]}")"

# 1. 編譯資源（App 圖示 mipmap + 無障礙設定 xml）
aapt2 compile --dir "$APP_DIR/res" -o "$BUILD_DIR/res_compiled/resources.zip"

# 2. 用 aapt2 打包 Manifest + 資源 + assets
aapt2 link \
  -o "$BUILD_DIR/unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$APP_DIR/AndroidManifest.xml" \
  -A "$APP_DIR/assets" \
  "$BUILD_DIR/res_compiled/resources.zip"

# 3. 編譯 Java 原始碼
javac --release 11 -cp "$ANDROID_JAR:$LITERT_CP" -d "$BUILD_DIR/classes" \
  "$APP_DIR/src/com/whypuss/whyllm/SafeTensorsLoader.java" \
  "$APP_DIR/src/com/whypuss/whyllm/PurgePromptLayer.java" \
  "$APP_DIR/src/com/whypuss/whyllm/GenerationConfig.java" \
  "$APP_DIR/src/com/whypuss/whyllm/Tokenizer2048.java" \
  "$APP_DIR/src/com/whypuss/whyllm/MathSandbox.java" \
  "$APP_DIR/src/com/whypuss/whyllm/WhyLLMAccessibilityService.java" \
  "$APP_DIR/src/com/whypuss/whyllm/AgentFloatingHud.java" \
  "$APP_DIR/src/com/whypuss/whyllm/AgentKeepAliveService.java" \
  "$APP_DIR/src/com/whypuss/whyllm/AgentMemoryManager.java" \
  "$APP_DIR/src/com/whypuss/whyllm/FeedPreCompressor.java" \
  "$APP_DIR/src/com/whypuss/whyllm/PhoneTools.java" \
  "$APP_DIR/src/com/whypuss/whyllm/MicroAddEngine.java" \
  "$APP_DIR/src/com/whypuss/whyllm/WhyLLMMath5MEngine.java" \
  "$APP_DIR/src/com/whypuss/whyllm/Gemma3NativeEngine.java" \
  "$APP_DIR/src/com/whypuss/whyllm/Qwen3NativeEngine.java" \
  "$APP_DIR/src/com/whypuss/whyllm/VlmNativeEngine.java" \
  "$APP_DIR/src/com/whypuss/whyllm/LiteRtLocalTools.java" \
  "$APP_DIR/src/com/whypuss/whyllm/LiteRtEngine.java" \
  "$APP_DIR/src/com/whypuss/whyllm/ModelCatalog.java" \
  "$APP_DIR/src/com/whypuss/whyllm/WebSearchEngine.java" \
  "$APP_DIR/src/com/whypuss/whyllm/KnowledgeTools.java" \
  "$APP_DIR/src/com/whypuss/whyllm/McpClient.java" \
  "$APP_DIR/src/com/whypuss/whyllm/GuiProtocolAdapter.java" \
  "$APP_DIR/src/com/whypuss/whyllm/RlDatasetRecorder.java" \
  "$APP_DIR/src/com/whypuss/whyllm/MultiAppComparePlanner.java" \
  "$APP_DIR/src/com/whypuss/whyllm/ShizukuBridge.java" \
  "$APP_DIR/src/com/whypuss/whyllm/TermuxController.java" \
  "$APP_DIR/src/com/whypuss/whyllm/CloudApiEngine.java" \
  "$APP_DIR/src/com/whypuss/whyllm/TaskCompactionManager.java" \
  "$APP_DIR/src/com/whypuss/whyllm/UniversalReActAgent.java" \
  "$APP_DIR/src/com/whypuss/whyllm/MainActivity.java"

# 4. 轉為 Dalvik DEX（min-api 26 原生支援 multi-dex）
d8 --min-api 26 --lib "$ANDROID_JAR" --output "$BUILD_DIR/dex" \
  "$BUILD_DIR/classes/com/whypuss/whyllm/"*.class \
  "${LITERT_JARS[@]}"

# 4b. 提取 Kotlin / Coroutines 必要的 Java ServiceLoader 與 builtins 資源
(cd "$BUILD_DIR/java_res" && \
  unzip -qo "$LITERT_DEPS/jars/kotlinx-coroutines-android-1.11.0.jar" "META-INF/services/*" 2>/dev/null || true; \
  unzip -qo "$LITERT_DEPS/jars/kotlin-reflect-2.4.0.jar" "META-INF/services/*" 2>/dev/null || true; \
  unzip -qo "$LITERT_DEPS/jars/kotlin-stdlib-2.4.0.jar" "kotlin/*" 2>/dev/null || true)

# 5. 將全部 classes*.dex、Java 資源與所有 arm64-v8a .so 塞入 APK 並 zipalign
(cd "$BUILD_DIR/dex" && zip -q "$BUILD_DIR/unsigned.apk" classes*.dex)
(cd "$BUILD_DIR/java_res" && zip -qr "$BUILD_DIR/unsigned.apk" META-INF kotlin 2>/dev/null || true)
(cd "$BUILD_DIR" && zip -q -0 "$BUILD_DIR/unsigned.apk" lib/arm64-v8a/*.so)
zipalign -f -p 4 "$BUILD_DIR/unsigned.apk" "$BUILD_DIR/aligned.apk"

# 6. 使用固定本機 debug keystore 簽章
KEYSTORE="${WHYLLM_KEYSTORE:-$HOME/.android/whyllm_debug.keystore}"
KEYSTORE_PASS="${WHYLLM_KEYSTORE_PASS:-android}"
KEY_ALIAS="${WHYLLM_KEY_ALIAS:-androiddebugkey}"
KEY_PASS="${WHYLLM_KEY_PASS:-$KEYSTORE_PASS}"
mkdir -p "$(dirname "$KEYSTORE")"
if [[ ! -f "$KEYSTORE" ]]; then
  keytool -genkeypair -v -keystore "$KEYSTORE" -storepass "$KEYSTORE_PASS" -alias "$KEY_ALIAS" \
    -keypass "$KEY_PASS" -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=whyllm,O=whypuss,C=TW" >/dev/null 2>&1
fi

OUT_APK="${1:-$APP_DIR/dist/whyllm.apk}"
mkdir -p "$(dirname "$OUT_APK")"
apksigner sign --ks "$KEYSTORE" --ks-pass "pass:$KEYSTORE_PASS" --ks-key-alias "$KEY_ALIAS" \
  --key-pass "pass:$KEY_PASS" \
  --out "$OUT_APK" "$BUILD_DIR/aligned.apk"
apksigner verify "$OUT_APK"

echo "[OK] APK 編譯與簽章完成：$OUT_APK ($(ls -lh "$OUT_APK" | awk '{print $5}'))"
