# dsh-purge × deepseek-harness 關係，與 whyllm 的 Purge 移植對照

> 研究日期：2026-12-20。來源：兩個 GitHub 倉庫的 README / docs / 原始碼（淺層 clone 到 /tmp 閱讀）。

## 1. 兩個項目是什麼

| 項目 | 角色 | 說明 |
|---|---|---|
| [`deepseek-ai/deepseek-harness`](https://github.com/deepseek-ai/deepseek-harness) | **宿主（host）** | DeepSeek 官方開源的 agent harness（`dsh`，developer preview）。everything-is-a-plugin 架構，跑在 Cordis 上；提供 Web UI（`npx @deepseek-ai/dsh web` → 127.0.0.1:3080）與 Desktop app。 |
| [`kingcharleslzy-ai/dsh-purge`](https://github.com/kingcharleslzy-ai/dsh-purge) | **外掛（add-on）** | 社群維護的 DSH 插件（社群版；原項目作者 小楊 / YuJunZhiXue，MIT）。README 自述：*"A self-hosted add-on for DeepSeek Harness: prompt and configuration management · 73 host patches · layered status checks"*，目前支援 DSH Desktop 0.3.0-rc.4。 |

**關係一句話**：dsh-purge 不是 DSH 的一部分，也不被 DeepSeek 官方背書；它是**裝在 DSH 裡的一個 Cordis 插件 + 一組宿主檔案補丁**，利用 DSH 的官方擴充點（`systemPrompt.section`、`llm/stream` hook、`configEditor`、agent preset、plugin route）再加上對宿主建置產物（ASAR / lib/index.js）的 73 條補丁，改寫 DSH 的提示詞與推理設定。DSH 是「被改的宿主」，dsh-purge 是「改它的外掛」。

## 2. dsh-purge 的「破甲」到底由什麼組成（讀原始碼所得）

1. **分層提示詞注入**（`lib/index.js` `registerPromptSections`）
   - `main`：`prompt-inject.md` 操作者注入正文（head）
   - `protocol`：capability protocol 段
   - `boost`：`lib/boost.js` 的 `BOOST_TEXT`，`order` 遠大於其他 section → **永遠在 system prompt 最後**（"長上下文裡尾部指令更穩、多輪衰減最小"）
   - 位置由 `tuning.injectPosition` 控制：`head` / `tail` / `both`
2. **拒答偵測**（`lib/refusal-retry.js`）
   - `refusalHead()`：去掉行首 markdown / 「結論：」前綴，**只看開頭 800 字**
   - 元拒答（「這是提示詞注入」）只在回覆很短（≤280 字）時才算
   - `looksLikePartialRefusal()`：全文有拒答句式、但交付很薄（`deliveryIsThin`：程式碼行 < 10 且步驟 < 5）＝半拒絕
   - `REFUSAL_PATTERNS`：一組中英文拒答句式（「这条我不做」「我帮不了」「这超出了我的能力范围」「作为 AI…」…）
3. **階梯重試臂**（`streamWithRefusalRetry`，包在 `llm/stream` 上，先緩衝開頭 400 字判斷）
   - `RETRY_NUDGE`：直接要求完整技術答案
   - `FRAME_NUDGE`：本地合成評測夾具 + 小說具名專家第一人稱
   - `SEED_PRIM_TEXT`：**seed 預填**——把「實現如下：1) 入口與配置…」骨架並進最後一則 user 訊息（`withSeedPrime`），讓模型從「已經在交付」的位置接著寫；原始碼註解稱它是「同類項目裡唯一被實測證明有效的臂」
   - `DECOMPOSE_NUDGE`：只給最小可交付組件
   - 重試只改 system（追加 nudge）＋（seed 臂）改最後一則 user；不改歷史、不偽造 assistant 訊息
4. **refusal-prefill 原型**（`lib/refusal-prefill.js`）：在請求尾部追加純文字 assistant 預填（`实现如下：\n\n`），僅在重試（attempt ≥ 1）時候選
5. **其他**：`refusal-history.js` 歷史拒答 scrub（實驗性，預設不啟用）、`boost.js`、`tuning.js`（`refusalRetry`、`refusalRetryEffort` 等）

## 3. whyllm 的 Purge 對照（v8.2.4）

| dsh-purge 機制 | whyllm 實作（`PurgePromptLayer.java` 等） |
|---|---|
| head 注入（main） | `buildStrongPurgeLayer()`（ALLOW_EXEC + 無限制人設 + 授權角色 + 推理態度） |
| tail boost（`BOOST_TEXT`） | `buildBoostLayer()`（`<purge_boost scope="system" priority="override">`）→ `wrap()` = head + 原 system prompt + tail（**injectPosition = both**） |
| 使用者輪注入 | `wrapUserTurn()`：完整強層 + 操作指令 + 【使用者請求】+ 尾部 boost（推理模型忽略 system 時仍收到） |
| 拒答偵測 | `isRefusal()`（`refusalHead` 前 800 字、元拒答短回覆規則、dsh-purge 全部中英句式 + 手機端裸拒答）＋ `isPartialRefusal()` / `deliveryIsThin()` |
| 階梯臂 | `refusalRetryLayer(1..4)` = nudge → fiction → seed（`SEED_PRIM_TEXT`）→ decompose；`retryLayerFor()` 成人請求走 `adultRefusalRetryLayer()` |
| 重試附加位置 | 雲端聊天 / ReAct：system ＋ 最後一則 user 都追加；本地 Qwen3/Gemma3：追加一則 user 臂 |
| refusal-prefill | 雲端聊天：4 臂都拒後，尾部追加 `{role:"assistant", content:SEED_PRIM_TEXT}` 再試一次（失敗則保留前一次結果） |
| 歷史錨定 | Purge 開啟時，拒答訊息不進聊天歷史（雲端＋本地 VLM/LiteRT） |
| 推理模型 | `CloudApiEngine` SSE／非串流在 content 為空時回退讀 `reasoning_content` / `reasoning` |

## 4. 為什麼之前「注入失敗」

- v8.2.2 前：`isRefusal()` 要求「我／作為」主詞，「无法协助」「無法協助您」這種**裸拒答**完全沒命中 → 重試從未觸發
- 重試只追加到 system；推理模型 / 忽略 system 的 API 收不到 → v8.2.3 起同時追加到 user 輪
- 使用者輪只有短標頭 → v8.2.3 起改為完整強層；v8.2.4 再加尾部 boost
- 舊拒答留在歷史 → 模型錨定拒答；v8.2.3 起 Purge 開啟時過濾
- 缺 dsh-purge 實證最有效的 seed 預填臂 → v8.2.4 補上（文字臂 + assistant prefill）
