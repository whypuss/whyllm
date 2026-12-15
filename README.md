<p align="center">
  <img src="icon.png" width="120" alt="whyllm icon" />
</p>

<h1 align="center">whyllm</h1>

<p align="center">
  極簡 Android 本地 <code>.safetensors</code> 推論 App（零 ML 框架依賴、零 Gradle 3 秒原生編譯）
</p>

## 下載 APK

直接前往 [Releases](https://github.com/whypuss/whyllm/releases/latest) 下載 **`whyllm.apk`** 安裝即可。

## 功能特色

- **純原生解析 `.safetensors`**：內建二進位解析器與手寫 Transformer 推論引擎，不依賴 PyTorch / ONNX / llama.cpp。
- **極簡對話介面**：左側滑出抽屜（`聊天` / `模型` / 歷史對話）、右上角選單、純白對話區與圓角輸入欄。
- **本地模型管理**：支援從手機檔案系統 `+ 增加模型` 匯入 `.safetensors`、一鍵 `載入 / 卸載` 與 `刪除` 模型。
- **開箱即用**：內建 `micro_add_57k.safetensors`（57,168 參數，100% 精準 0~999 加法模型）。

## 本機編譯

```bash
bash build_apk.sh
```
