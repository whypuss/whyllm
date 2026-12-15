#!/usr/bin/env bash
# 零 Gradle、3 秒原生編譯並簽章 whyllm.apk（使用 Android SDK build-tools + JDK）
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BUILD_TOOLS="$SDK/build-tools/35.0.0"
ANDROID_JAR="$SDK/platforms/android-35/android.jar"
JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
export PATH="$JAVA_HOME/bin:$BUILD_TOOLS:$PATH"

BUILD_DIR="$APP_DIR/build"
rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$BUILD_DIR/res_compiled"

# 1. 編譯資源（App 圖示 mipmap）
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
  "$APP_DIR/src/com/whypuss/whyllm/MicroAddEngine.java" \
  "$APP_DIR/src/com/whypuss/whyllm/WhyLLMMath5MEngine.java" \
  "$APP_DIR/src/com/whypuss/whyllm/MainActivity.java"

# 4. 轉為 Dalvik DEX
d8 --min-api 26 --lib "$ANDROID_JAR" --output "$BUILD_DIR/dex" \
  "$BUILD_DIR/classes/com/whypuss/whyllm/"*.class

# 5. 將 classes.dex 塞入 APK 並 zipalign
(cd "$BUILD_DIR/dex" && zip -q "$BUILD_DIR/unsigned.apk" classes.dex)
zipalign -f -p 4 "$BUILD_DIR/unsigned.apk" "$BUILD_DIR/aligned.apk"

# 6. 使用固定本機 debug keystore（之後重編可直接覆蓋安裝）並以 apksigner 簽章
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
