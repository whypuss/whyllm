#!/usr/bin/env bash
# 零 Gradle、原生編譯並簽章 whyllm.apk（含 Gemma-3 + Qwen3 + llama.cpp/libmtmd Qwen3-VL-4B 視覺引擎）
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BUILD_TOOLS="$SDK/build-tools/35.0.0"
ANDROID_JAR="$SDK/platforms/android-35/android.jar"
NDK="${ANDROID_NDK_HOME:-$SDK/ndk/29.0.14206865}"
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin"
NDK_CLANG="$TOOLCHAIN/aarch64-linux-android30-clang++"
NDK_STRIP="$TOOLCHAIN/llvm-strip"
LLAMA_SRC="/Users/whypuss/.gemini/antigravity/scratch/llama-cpp-android"
if [[ -f "$LLAMA_SRC/build-android-arm64-vk/bin/libggml-vulkan.so" ]]; then
  LLAMA_BLD="$LLAMA_SRC/build-android-arm64-vk"
else
  LLAMA_BLD="$LLAMA_SRC/build-android-arm64"
fi
JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
export PATH="$JAVA_HOME/bin:$BUILD_TOOLS:$PATH"

BUILD_DIR="$APP_DIR/build"
rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$BUILD_DIR/res_compiled" "$BUILD_DIR/lib/arm64-v8a"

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
cp "$NDK/toolchains/llvm/prebuilt/darwin-x86_64/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so" \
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

# 瘦身所有 .so（移除除錯符號，從 86MB 壓縮至 ~10MB）
"$NDK_STRIP" --strip-unneeded "$BUILD_DIR/lib/arm64-v8a/"*.so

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
javac --release 11 -cp "$ANDROID_JAR" -d "$BUILD_DIR/classes" \
  "$APP_DIR/src/com/whypuss/whyllm/SafeTensorsLoader.java" \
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
  "$APP_DIR/src/com/whypuss/whyllm/MainActivity.java"

# 4. 轉為 Dalvik DEX
d8 --min-api 26 --lib "$ANDROID_JAR" --output "$BUILD_DIR/dex" \
  "$BUILD_DIR/classes/com/whypuss/whyllm/"*.class

# 5. 將 classes.dex 與所有 arm64-v8a .so 塞入 APK 並 zipalign
(cd "$BUILD_DIR/dex" && zip -q "$BUILD_DIR/unsigned.apk" classes.dex)
(cd "$BUILD_DIR" && zip -q -0 "$BUILD_DIR/unsigned.apk" lib/arm64-v8a/*.so)
zipalign -f -p 4 "$BUILD_DIR/unsigned.apk" "$BUILD_DIR/aligned.apk"

# 6. 使用固定本機 debug keystore 簽章
KEYSTORE="$HOME/.android/whyllm_debug.keystore"
mkdir -p "$HOME/.android"
if [[ ! -f "$KEYSTORE" ]]; then
  keytool -genkeypair -v -keystore "$KEYSTORE" -storepass android -alias androiddebugkey \
    -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=whyllm,O=whypuss,C=TW" >/dev/null 2>&1
fi

OUT_APK="${1:-/Volumes/Lexar/MacOffload/outputs/whyllm/whyllm.apk}"
mkdir -p "$(dirname "$OUT_APK")"
apksigner sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
  --out "$OUT_APK" "$BUILD_DIR/aligned.apk"
apksigner verify "$OUT_APK"

echo "[OK] APK 編譯與簽章完成：$OUT_APK ($(ls -lh "$OUT_APK" | awk '{print $5}'))"
