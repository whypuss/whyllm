package com.whypuss.whyllm;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Termux ＋ Shizuku 雙通道終端操控器（徹底告別讓 VLM 對著黑底終端空等 43 秒！）：
 *   1) 辨識使用者對 Termux / Shizuku / Shell 指令的操控需求；
 *   2) 內建常用系統查詢零延遲指令映射（本機資訊、CPU/RAM/儲存、IP/網路、電池、已安裝 App、行程等），
 *      亦支援直接抽取使用者指定指令，或交給純文字 LLM 1 秒生成安全指令；
 *   3) 三通道執行：
 *      - 通道 A（Shizuku ADB Shell）：毫秒級直接拿回完整 stdout/stderr，並可順手同步在 Termux 畫面貼上執行；
 *      - 通道 B（Termux 官方 RUN_COMMAND Service）：若已開啟 allow-external-apps=true 可直驅 Termux；
 *      - 通道 C（零設定 Termux 剪貼簿自動貼上＋換行執行）：免改 Termux 設定，自動切進 Termux → 複製 `cmd\n`
 *        → 長按終端畫面 → 精準點擊「Paste / 貼上 / 粘貼」自動送出並執行！
 */
public class TermuxController {

    public static final String PKG_TERMUX = "com.termux";

    public static boolean isTermuxOrShizukuTask(String text) {
        if (text == null || text.trim().isEmpty()) return false;
        String low = text.toLowerCase(Locale.US);
        boolean mentionsTermux = low.contains("termux");
        boolean mentionsShizuku = low.contains("shizuku");
        boolean mentionsShell = low.contains("shell") || low.contains("adb ")
            || low.contains("終端") || low.contains("终端")
            || low.contains("指令") || low.contains("命令");
        if (mentionsTermux || mentionsShizuku) return true;
        return mentionsShell && (low.contains("執行") || low.contains("执行") || low.contains("跑")
            || low.contains("查看") || low.contains("查") || low.contains("本機") || low.contains("本机")
            || low.contains("運行") || low.contains("运行"));
    }

    public static boolean wantsTermuxUi(String text) {
        if (text == null) return false;
        String low = text.toLowerCase(Locale.US);
        return low.contains("termux") || low.contains("終端") || low.contains("终端");
    }

    public static boolean wantsShizukuOnly(String text) {
        if (text == null) return false;
        String low = text.toLowerCase(Locale.US);
        return low.contains("shizuku") && !low.contains("termux");
    }

    /**
     * 先做確定性指令解析（0 毫秒、零幻覺）：
     *   - 若使用者已明確寫出指令（反引號、`執行 xxx`、`指令: xxx`）直接抽出；
     *   - 若為常見本機查詢（本機資訊／硬體／網路／電量／套件／儲存空間／行程），直接回傳精準指令；
     *   - 否則回傳 null，呼叫端再請純文字 LLM 1 秒生成單行安全 Shell 指令。
     */
    public static String resolveDeterministicCommand(String text) {
        if (text == null) return null;
        String s = text.trim();
        String low = s.toLowerCase(Locale.US);

        // 1. 反引號內明確指令
        Matcher bt = Pattern.compile("`([^`]{2,160})`").matcher(s);
        if (bt.find()) {
            return bt.group(1).trim();
        }

        // 2. 「指令：xxx」或「執行 xxx / 跑 xxx」（僅當後面長得像英數命令）
        Matcher ex = Pattern.compile("(?:執行|执行|運行|运行|輸入|输入|指令[:：\\s]*|命令[:：\\s]*)([a-zA-Z0-9_./\\-]+(?:\\s+[a-zA-Z0-9_./\\-=|&;'\"$?*]+)*)").matcher(s);
        if (ex.find()) {
            String candidate = ex.group(1).trim();
            if (!candidate.equalsIgnoreCase("termux") && !candidate.equalsIgnoreCase("shizuku")
                && candidate.length() >= 2) {
                return candidate;
            }
        }

        // 3. 常見本機查詢確定性指令
        if (low.contains("本機信息") || low.contains("本机信息") || low.contains("本機資訊") || low.contains("本机资讯")
            || low.contains("手機資訊") || low.contains("手机信息") || low.contains("系統資訊") || low.contains("系统信息")
            || low.contains("硬體") || low.contains("硬件") || low.contains("配置")) {
            return "echo '=== Device ===' && getprop ro.product.marketname; getprop ro.product.model; "
                + "echo '=== Android & Kernel ===' && getprop ro.build.version.release; uname -a; "
                + "echo '=== CPU & RAM ===' && getprop ro.board.platform; nproc; head -n 3 /proc/meminfo; "
                + "echo '=== Storage ===' && df -h /data 2>/dev/null || df -h .";
        }
        if (low.contains("ip") || low.contains("網路") || low.contains("网络") || low.contains("wifi")) {
            return "ip addr show wlan0 2>/dev/null | grep inet || ifconfig wlan0 2>/dev/null";
        }
        if (low.contains("已安裝") || low.contains("已安装") || low.contains("列出app") || low.contains("應用列表") || low.contains("应用列表")) {
            return "pm list packages -3 | head -n 40";
        }
        if (low.contains("電池") || low.contains("电池") || low.contains("電量") || low.contains("电量")) {
            return "dumpsys battery | head -n 20";
        }
        if (low.contains("儲存") || low.contains("存储") || low.contains("硬碟") || low.contains("空間") || low.contains("空间")) {
            return "df -h /data /storage/emulated/0 2>/dev/null || df -h";
        }
        if (low.contains("行程") || low.contains("進程") || low.contains("进程") || low.contains("cpu")) {
            return "top -n 1 -b 2>/dev/null | head -n 20 || ps -A | head -n 25";
        }
        return null;
    }

    public static final String SHELL_GEN_SYSTEM_PROMPT =
        "你是 Android Termux / ADB Shell 專家。請把使用者的中文需求轉成「單行安全的 bash / sh 指令」，"
            + "嚴禁輸出任何破壞性刪除或刷機指令，嚴格只用 <cmd>單行指令</cmd> 包起來回覆，不要多餘解釋。";

    /** 嘗試使用官方 Termux RUN_COMMAND Intent 直接在 Termux 背景／前景執行（需使用者已開 allow-external-apps=true）。 */
    public static boolean tryLaunchTermuxRunCommand(Context ctx, String cmd) {
        try {
            Intent intent = new Intent("com.termux.RUN_COMMAND");
            intent.setClassName(PKG_TERMUX, "com.termux.app.RunCommandService");
            intent.putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash");
            intent.putExtra("com.termux.RUN_COMMAND_ARGUMENTS", new String[]{"-lc", cmd});
            intent.putExtra("com.termux.RUN_COMMAND_WORKDIR", "/data/data/com.termux/files/home");
            intent.putExtra("com.termux.RUN_COMMAND_BACKGROUND", false);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent);
            } else {
                ctx.startService(intent);
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 零設定 Termux 畫面自動操控（免開 allow-external-apps 也能立刻動！）：
     *   1) 打開 Termux 並等待終端畫面就緒；
     *   2) 將 `cmd + "\n"` 寫入系統剪貼簿（結尾換行會讓 Termux 貼上後直接執行！）；
     *   3) 長按 Termux 終端區域 (500, 300) 叫出選單 → 精準點擊「Paste / 貼上 / 粘貼」；
     *   4) 若沒有彈出選單且 Shizuku 已就緒，直接用 `input keyevent 279` (KEYCODE_PASTE) + `66` (ENTER) 注入！
     */
    public static String runInsideTermuxUi(
        Context ctx,
        WhyLLMAccessibilityService svc,
        String cmd,
        boolean[] userStopped
    ) {
        if (cmd == null || cmd.trim().isEmpty()) return "無可執行指令";
        String cleanCmd = cmd.trim();
        if (ShizukuBridge.isDangerousCommand(cleanCmd)) {
            return "已攔截高風險指令：" + cleanCmd;
        }

        // 1. 啟動 Termux 到前景
        try {
            Intent li = ctx.getPackageManager().getLaunchIntentForPackage(PKG_TERMUX);
            if (li == null) return "未在手機偵測到 Termux（com.termux）";
            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(li);
        } catch (Throwable t) {
            return "無法打開 Termux：" + t.getMessage();
        }

        for (int w = 0; w < 18 && (userStopped == null || !userStopped[0]); w++) {
            try { Thread.sleep(100); } catch (InterruptedException ignored) {}
            if (svc != null && PKG_TERMUX.equals(svc.getCurrentPackageName()) && w >= 8) break;
        }
        if (userStopped != null && userStopped[0]) return "已手動停止";

        // 2. 在主執行緒寫入剪貼簿（不帶尾隨 \n，避免觸發 Termux Bracketed Paste 卡住半行；貼上後統一按真實 Enter 執行！）
        try {
            final java.util.concurrent.CountDownLatch clipLatch = new java.util.concurrent.CountDownLatch(1);
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                try {
                    ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("whyllm_termux_cmd", cleanCmd));
                    }
                } catch (Throwable ignored) {
                } finally {
                    clipLatch.countDown();
                }
            });
            clipLatch.await(800, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {}

        // 3. 若 Shizuku 已授權：用 KEYCODE_PASTE (279) + ENTER (66) 0.4 秒無感注入 Termux（最穩！）
        if (ShizukuBridge.isReady()) {
            ShizukuBridge.execShell("input tap 500 350 && sleep 0.25 && input keyevent 279 && sleep 0.3 && input keyevent 66", 4500);
            for (int w = 0; w < 16 && (userStopped == null || !userStopped[0]); w++) {
                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
            }
            return "已透過 Shizuku 將指令貼入 Termux 並按下硬體 Enter 執行完成！";
        }

        // 4. 否則走無障礙「長按 Termux 終端畫面 → 精準點擊 Paste → 再點擊鍵盤真實 Enter 鍵送出！」
        if (svc == null) {
            return "已打開 Termux 並複製指令到剪貼簿（未開啟無障礙操作，請在 Termux 長按貼上並按 Enter）";
        }
        svc.updateHud("⌨️ Termux 自動輸入中", "長按貼上指令並按下鍵盤 Enter 鍵…", AgentFloatingHud.Mood.ACTING, true);

        String pasted = null;
        int[][] pts = new int[][]{{500, 300}, {420, 220}};
        for (int i = 0; i < pts.length && pasted == null && (userStopped == null || !userStopped[0]); i++) {
            svc.performLongPressXY(pts[i][0], pts[i][1]);
            for (int w = 0; w < 7 && (userStopped == null || !userStopped[0]); w++) {
                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
            }
            pasted = svc.clickButtonExactOrContainingAny("Paste", "PASTE", "貼上", "粘貼", "粘贴");
        }

        if (pasted != null) {
            // 等貼上完成（長 Base64 貼入需要 ~450ms），再精準點鍵盤真實 Enter 鍵送出（徹底破解 Bracketed Paste！）
            for (int w = 0; w < 5 && (userStopped == null || !userStopped[0]); w++) {
                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
            }
            boolean enterOk = svc.tapKeyboardEnterKey();
            for (int w = 0; w < 18 && (userStopped == null || !userStopped[0]); w++) {
                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
            }
            return "已在 Termux 點擊「" + pasted + "」並" + (enterOk ? "按下鍵盤 Enter 鍵送出執行！" : "嘗試送出！");
        }

        // 備援：嘗試官方 RUN_COMMAND Service
        if (tryLaunchTermuxRunCommand(ctx, cleanCmd)) {
            return "已透過 Termux RUN_COMMAND 介面送出指令！";
        }
        return "已打開 Termux 並將指令複製到剪貼簿，但未偵測到「Paste」彈窗（可點右上角 ⋮ 授權 Shizuku 實現 100% 穩定輸入與回傳結果）";
    }

    /** 判斷是否要求製作一個小網站／網頁（讓本地 2B/4B 模型也能穩定完成多步驟建站與預覽，不再卡在 1 步錯誤指令）。 */
    public static boolean isMiniWebsiteTask(String text) {
        if (text == null) return false;
        String low = text.toLowerCase(Locale.US);
        return low.contains("網站") || low.contains("网站")
            || low.contains("網頁") || low.contains("网页")
            || low.contains("個人主頁") || low.contains("个人主页")
            || low.contains("website") || low.contains("webpage")
            || low.contains("landing page") || low.contains("html");
    }

    /** 判斷指令是否只屬於 Termux bash 環境（不應丟給 Shizuku Android /system/bin/sh 跑，避免 exit=127）。 */
    public static boolean isTermuxOnlyCommand(String cmd) {
        if (cmd == null) return false;
        String low = cmd.toLowerCase(Locale.US).trim();
        return low.contains("termux::")
            || low.startsWith("pkg ") || low.contains(" pkg ")
            || low.startsWith("apt ") || low.contains(" apt ")
            || low.startsWith("python3") || low.contains(" python3")
            || low.startsWith("python ") || low.contains(" python ")
            || low.startsWith("pip ") || low.contains(" pip ")
            || low.startsWith("node ") || low.contains(" node ")
            || low.startsWith("npm ") || low.contains(" npm ")
            || low.contains("base64 -d") || low.contains("~/") || low.contains("$home");
    }

    /** 偵測小模型常見幻覺指令（例如 termux::install -p -a ... 或未閉合標籤），避免直接貼入終端。 */
    public static boolean isLikelyHallucinatedCommand(String cmd) {
        if (cmd == null) return true;
        String c = cmd.trim();
        if (c.isEmpty()) return true;
        String first = c.split("\\s+", 2)[0];
        if (c.contains("termux::") || first.contains("::") || c.contains("<cmd>") || c.contains("```")) {
            return true;
        }
        return false;
    }

    /** 產生乾淨響應式的單檔 HTML5 小網站模板（確保本地模型輸出不足時也能立即生成可用網頁）。 */
    public static String buildStarterWebsiteHtml(String userRequest) {
        String safeTitle = (userRequest == null ? "我的個人小網站" : userRequest)
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("使用termux", "").replace("用termux", "").replace("Termux", "")
            .replace("termux", "").replace("幫我", "").replace("帮我", "").trim();
        if (safeTitle.isEmpty() || safeTitle.length() > 28) safeTitle = "我的個人小網站";
        return "<!DOCTYPE html>\n"
            + "<html lang=\"zh-Hant\">\n<head>\n"
            + "<meta charset=\"UTF-8\">\n"
            + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0\">\n"
            + "<title>" + safeTitle + "</title>\n"
            + "<style>\n"
            + "*{box-sizing:border-box;margin:0;padding:0}\n"
            + "body{font-family:-apple-system,BlinkMacSystemFont,'Noto Sans TC',sans-serif;background:linear-gradient(135deg,#0f172a,#1e293b);color:#f8fafc;min-height:100vh;display:flex;align-items:center;justify-content:center;padding:24px}\n"
            + ".card{max-width:680px;width:100%;background:rgba(255,255,255,.06);backdrop-filter:blur(12px);border:1px solid rgba(255,255,255,.14);border-radius:20px;padding:32px;box-shadow:0 20px 50px rgba(0,0,0,.35)}\n"
            + "h1{font-size:28px;margin-bottom:10px;background:linear-gradient(90deg,#60a5fa,#a78bfa);-webkit-background-clip:text;-webkit-text-fill-color:transparent}\n"
            + "p{color:#cbd5e1;line-height:1.7;margin-bottom:18px}\n"
            + ".grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(160px,1fr));gap:12px;margin:20px 0}\n"
            + ".box{background:rgba(255,255,255,.05);border:1px solid rgba(255,255,255,.1);border-radius:14px;padding:14px}\n"
            + ".box b{display:block;color:#93c5fd;margin-bottom:4px}\n"
            + "button{border:0;border-radius:12px;padding:12px 20px;background:linear-gradient(90deg,#2563eb,#7c3aed);color:#fff;font-size:15px;font-weight:600;cursor:pointer}\n"
            + "#tip{margin-top:12px;color:#86efac;font-size:14px}\n"
            + "</style>\n</head>\n<body>\n<main class=\"card\">\n"
            + "<h1>🚀 " + safeTitle + "</h1>\n"
            + "<p>這個網頁已由 whyllm 自動建立並在手機本機運行，你可以直接在 Termux 編輯 <code>~/mysite/index.html</code> 隨時修改內容。</p>\n"
            + "<section class=\"grid\">\n"
            + "<div class=\"box\"><b>⚡ 本機預覽</b><span>已啟用 127.0.0.1 即時伺服器</span></div>\n"
            + "<div class=\"box\"><b>📱 行動排版</b><span>RWD 自適應手機與平板螢幕</span></div>\n"
            + "<div class=\"box\"><b>🛠️ 自由擴充</b><span>支援修改 HTML / CSS / JS</span></div>\n"
            + "</section>\n"
            + "<button onclick=\"document.getElementById('tip').textContent='✅ 互動腳本運作正常！時間：'+new Date().toLocaleTimeString()\">點我測試互動</button>\n"
            + "<div id=\"tip\"></div>\n"
            + "</main>\n</body>\n</html>";
    }

    /** 判斷使用者是否要求「把已下載的圖片做成網站」（避免誤觸發 Google 搜尋，直接讀取本地圖片建相簿網頁）。 */
    public static boolean wantsUseLocalImagesForSite(String text) {
        if (text == null) return false;
        String low = text.toLowerCase(Locale.US);
        boolean mentionsImg = low.contains("圖") || low.contains("图") || low.contains("相片")
            || low.contains("照片") || low.contains("相冊") || low.contains("相册") || low.contains("image") || low.contains("photo");
        return isMiniWebsiteTask(text) && mentionsImg;
    }

    /** 判斷是否單純「用現有下載圖片建站」（不需要先上網搜新圖）。 */
    public static boolean isLocalGallerySiteOnlyTask(String text) {
        if (!wantsUseLocalImagesForSite(text)) return false;
        String low = text.toLowerCase(Locale.US);
        boolean wantsSearchNew = low.contains("網上") || low.contains("网上")
            || low.contains("上網") || low.contains("上网")
            || low.contains("打開網站") || low.contains("打开网站")
            || low.contains("搜圖") || low.contains("搜图")
            || low.contains("搜尋") || low.contains("搜索")
            || low.contains("找") || low.contains("搵") || low.contains("搜");
        return !wantsSearchNew;
    }

    /** 判斷使用者是否要求修改／美化／換色／改標題／改字體既有網站（避免本地模型嘴上說改好了卻沒改檔！）。 */
    public static boolean isWebsiteEditTask(String text, boolean hasExistingSite) {
        if (text == null || text.trim().isEmpty()) return false;
        String low = text.toLowerCase(Locale.US);
        boolean mentionsSite = isMiniWebsiteTask(text)
            || low.contains("頁面") || low.contains("页面")
            || low.contains("背景") || low.contains("主題") || low.contains("主题")
            || low.contains("配色") || low.contains("排版") || low.contains("介面") || low.contains("界面")
            || low.contains("樣式") || low.contains("样式") || low.contains("css");
        boolean mentionsElement = low.contains("標題") || low.contains("标题")
            || low.contains("副標題") || low.contains("副标题")
            || low.contains("字體") || low.contains("字体") || low.contains("文字")
            || low.contains("描邊") || low.contains("描边") || low.contains("陰影") || low.contains("阴影")
            || low.contains("字號") || low.contains("字号") || low.contains("字變") || low.contains("字变")
            || low.contains("卡片") || low.contains("圖片") || low.contains("图片") || low.contains("邊框") || low.contains("边框")
            || low.contains("動畫") || low.contains("动画") || low.contains("圓角") || low.contains("圆角");
        boolean wantsEdit = low.contains("美化") || low.contains("改") || low.contains("換") || low.contains("换")
            || low.contains("優化") || low.contains("优化") || low.contains("調整") || low.contains("调整")
            || low.contains("加上") || low.contains("加個") || low.contains("加个") || low.contains("設定") || low.contains("设定")
            || low.contains("重新設計") || low.contains("重新设计") || low.contains("太簡單") || low.contains("太简单")
            || low.contains("太醜") || low.contains("太丑") || low.contains("漂亮") || low.contains("好看")
            || low.contains("白色") || low.contains("淺色") || low.contains("浅色") || low.contains("亮色")
            || low.contains("黑色") || low.contains("深色") || low.contains("暗黑") || low.contains("暖色")
            || low.contains("奶油") || low.contains("粉") || low.contains("藍") || low.contains("蓝")
            || low.contains("綠") || low.contains("绿") || low.contains("極簡") || low.contains("极简")
            || low.contains("圓角") || low.contains("圆角") || low.contains("大圖") || low.contains("大图")
            || low.contains("兩欄") || low.contains("两栏") || low.contains("三欄") || low.contains("三栏")
            || low.contains("主題") || low.contains("主题") || low.contains("風格") || low.contains("风格")
            || low.contains("描邊") || low.contains("描边") || low.contains("陰影") || low.contains("阴影");
        if (mentionsSite && wantsEdit) return true;
        if (hasExistingSite && mentionsElement && wantsEdit) return true;
        return hasExistingSite && (low.contains("改白") || low.contains("改黑") || low.contains("美化一下") || low.contains("換個風格"));
    }

    public static class HtmlPatchResult {
        public final String updatedHtml;
        public final String summary;
        public final boolean applied;

        public HtmlPatchResult(String updatedHtml, String summary, boolean applied) {
            this.updatedHtml = updatedHtml;
            this.summary = summary;
            this.applied = applied;
        }
    }

    /** 在既有 index.html 上進行累加式真實修改（改標題／改字體描邊／陰影／大小／欄數／配色），絕不洗掉先前已修改的內容或圖片！ */
    public static HtmlPatchResult patchExistingWebsiteHtml(String existingHtml, String userRequest) {
        if (existingHtml == null || existingHtml.trim().isEmpty() || userRequest == null) {
            return new HtmlPatchResult(existingHtml, "", false);
        }
        String html = existingHtml;
        String req = userRequest.trim();
        String low = req.toLowerCase(Locale.US);
        StringBuilder changes = new StringBuilder();
        StringBuilder cssToAppend = new StringBuilder();
        boolean changed = false;

        // 1. 標題修改（支援「標題改三隻小貓」、「把標題改成XXX」、「標題換成「XXX」」）
        Matcher tm = Pattern.compile("(?:副)?(?:標題|标题)(?:改成|改為|改为|換成|换成|設為|设为|改|是|：|:)\\s*[「『\"'“]?([^」』\"'”\\r\\n，,。！？!?]{1,36})[」』\"'”]?").matcher(req);
        if (tm.find()) {
            boolean isSub = req.substring(0, tm.start() + 2).contains("副");
            String newVal = tm.group(1).trim()
                .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
            if (!newVal.isEmpty()) {
                if (isSub) {
                    String next = html.replaceFirst("(?is)(<header[^>]*>.*?<p[^>]*>).*?(</p>)", "$1" + Matcher.quoteReplacement(newVal) + "$2");
                    if (!next.equals(html)) {
                        html = next;
                        changed = true;
                        changes.append("• 已修改副標題為「").append(newVal).append("」\n");
                    }
                } else {
                    String next = html.replaceFirst("(?is)(<title[^>]*>).*?(</title>)", "$1" + Matcher.quoteReplacement(newVal) + "$2");
                    next = next.replaceFirst("(?is)(<h1[^>]*>).*?(</h1>)", "$1" + Matcher.quoteReplacement(newVal) + "$2");
                    if (!next.equals(html)) {
                        html = next;
                        changed = true;
                        changes.append("• 已修改網頁 `<title>` 與主標題 `<h1>` 為「").append(newVal).append("」\n");
                    }
                }
            }
        }

        // 2. 主題配色切換（不重寫整個 HTML，直接切換 data-theme 與 setTheme）
        String newTheme = null;
        String newThemeLabel = null;
        if (low.contains("改白") || low.contains("白色") || low.contains("淺色") || low.contains("浅色") || low.contains("亮色")) {
            newTheme = "white"; newThemeLabel = "純白極簡";
        } else if (low.contains("改黑") || low.contains("黑色") || low.contains("深色") || low.contains("暗黑") || low.contains("夜間")) {
            newTheme = "dark"; newThemeLabel = "深邃夜空";
        } else if (low.contains("粉") || low.contains("櫻花") || low.contains("浪漫")) {
            newTheme = "rose"; newThemeLabel = "柔和粉櫻";
        } else if (low.contains("暖") || low.contains("奶油") || low.contains("米色")) {
            newTheme = "warm"; newThemeLabel = "暖陽奶油";
        }
        if (newTheme != null && html.contains("data-theme=")) {
            html = html.replaceFirst("data-theme=\"[^\"]+\"", "data-theme=\"" + newTheme + "\"");
            html = html.replaceFirst("setTheme\\('[^']+'\\)", "setTheme('" + newTheme + "')");
            changed = true;
            changes.append("• 已切換網站主題配色為「").append(newThemeLabel).append("」\n");
        }

        // 3. 字體描邊 / 陰影 / 粗細 / 大小 / 欄數 / 圓角等 CSS 累加樣式
        if (low.contains("描邊") || low.contains("描边") || low.contains("stroke")) {
            cssToAppend.append("h1{-webkit-text-stroke:1.6px #1E293B;color:#FFFFFF !important;paint-order:stroke fill;text-shadow:0 3px 10px rgba(15,23,42,.22),1px 1px 0 #1E293B,-1px -1px 0 #1E293B !important;}\n")
                       .append("header p,.item figcaption span{-webkit-text-stroke:.45px rgba(15,23,42,.45);text-shadow:0 1px 2px rgba(15,23,42,.15);}\n");
            changes.append("• 已為標題與頁面文字加上立體描邊效果（`-webkit-text-stroke` + `text-shadow`）\n");
        }
        if (low.contains("陰影") || low.contains("阴影") || low.contains("shadow")) {
            cssToAppend.append("h1{text-shadow:0 4px 14px rgba(15,23,42,.28) !important;}\n.item{box-shadow:0 16px 38px rgba(15,23,42,.16) !important;}\n");
            changes.append("• 已強化標題與卡片立體陰影\n");
        }
        if (low.contains("字變大") || low.contains("字变大") || low.contains("放大字") || low.contains("大字")) {
            cssToAppend.append("h1{font-size:38px !important;}\nheader p{font-size:16.5px !important;}\n.item figcaption{font-size:15.5px !important;}\n");
            changes.append("• 已放大網頁標題與內文字體\n");
        } else if (low.contains("字變小") || low.contains("字变小") || low.contains("小字")) {
            cssToAppend.append("h1{font-size:22px !important;}\nheader p{font-size:13px !important;}\n");
            changes.append("• 已縮小網頁字體\n");
        }
        if (low.contains("斜體") || low.contains("斜体")) {
            cssToAppend.append("h1,header p,.item figcaption{font-style:italic !important;}\n");
            changes.append("• 已將字體改為斜體\n");
        }
        if (low.contains("襯線") || low.contains("衬线") || low.contains("宋體") || low.contains("明體")) {
            cssToAppend.append("body,h1{font-family:Georgia,'Noto Serif TC','Songti TC',serif !important;}\n");
            changes.append("• 已切換為優雅襯線字體\n");
        }
        if (low.contains("兩欄") || low.contains("两栏") || low.contains("2欄")) {
            cssToAppend.append(".grid{grid-template-columns:repeat(2,minmax(0,1fr)) !important;}\n");
            changes.append("• 已改為兩欄卡片排版\n");
        } else if (low.contains("三欄") || low.contains("三栏") || low.contains("3欄")) {
            cssToAppend.append(".grid{grid-template-columns:repeat(3,minmax(0,1fr)) !important;}\n");
            changes.append("• 已改為三欄卡片排版\n");
        } else if (low.contains("單欄") || low.contains("单栏") || low.contains("一欄") || low.contains("1欄")) {
            cssToAppend.append(".grid{grid-template-columns:1fr !important;}\n.item img{height:360px !important;}\n");
            changes.append("• 已改為單欄大圖排版\n");
        }
        if (low.contains("圓角") || low.contains("圆角")) {
            cssToAppend.append(".item{border-radius:28px !important;}\n");
            changes.append("• 已加大卡片圓角\n");
        } else if (low.contains("直角") || low.contains("方形")) {
            cssToAppend.append(".item{border-radius:4px !important;}\n");
            changes.append("• 已改為俐落直角卡片\n");
        }

        if (cssToAppend.length() > 0) {
            html = appendCustomCssBlock(html, cssToAppend.toString());
            changed = true;
        }
        return new HtmlPatchResult(html, changes.toString().trim(), changed);
    }

    /** 將自訂 CSS 累加注入 HTML 的 <style id="whyllm-custom-css"> 區塊中。 */
    public static String appendCustomCssBlock(String html, String css) {
        if (html == null || css == null || css.trim().isEmpty()) return html;
        String cleanCss = css.replace("</style>", "").trim();
        String marker = "<style id=\"whyllm-custom-css\">";
        int idx = html.indexOf(marker);
        if (idx >= 0) {
            int endIdx = html.indexOf("</style>", idx);
            if (endIdx > idx) {
                return html.substring(0, endIdx) + "\n" + cleanCss + "\n" + html.substring(endIdx);
            }
        }
        String block = "\n" + marker + "\n" + cleanCss + "\n</style>\n";
        int headEnd = html.toLowerCase(Locale.US).indexOf("</head>");
        if (headEnd >= 0) {
            return html.substring(0, headEnd) + block + html.substring(headEnd);
        }
        return html + block;
    }

    /** 產生高質感、支援即時主題切換與放大預覽（Lightbox）的響應式相簿網站 HTML5，依自然語言自動套用配色與版型。 */
    public static String buildGalleryWebsiteHtml(String userRequest, java.util.List<String> imageRelPaths) {
        String req = userRequest == null ? "" : userRequest;
        String low = req.toLowerCase(Locale.US);

        // 依使用者要求自動挑選配色主題（預設白／極簡美化或保留精緻暗色）
        String themeKey = "white";
        String bg = "#F7F8FA", surface = "#FFFFFF", border = "#E5E7EB", textMain = "#0F172A", textSub = "#64748B",
               accent = "#2563EB", accent2 = "#7C3AED", shadow = "0 10px 30px rgba(15,23,42,0.08)",
               chipBg = "#EEF2FF", chipFg = "#1E40AF", themeLabel = "純白極簡";

        if (low.contains("黑") || low.contains("深色") || low.contains("暗黑") || low.contains("夜間") || low.contains("赛博") || low.contains("賽博")) {
            themeKey = "dark";
            bg = "#0B1120"; surface = "#111A2E"; border = "rgba(255,255,255,0.10)"; textMain = "#F8FAFC"; textSub = "#94A3B8";
            accent = "#60A5FA"; accent2 = "#C084FC"; shadow = "0 14px 36px rgba(0,0,0,0.45)";
            chipBg = "rgba(96,165,250,0.15)"; chipFg = "#BFDBFE"; themeLabel = "深邃夜空";
        } else if (low.contains("粉") || low.contains("櫻花") || low.contains("浪漫") || low.contains("可愛") || low.contains("可爱")) {
            themeKey = "rose";
            bg = "#FFF5F7"; surface = "#FFFFFF"; border = "#FCE7F3"; textMain = "#4A1D2F"; textSub = "#9D5A72";
            accent = "#EC4899"; accent2 = "#F472B6"; shadow = "0 12px 30px rgba(236,72,153,0.10)";
            chipBg = "#FCE7F3"; chipFg = "#BE185D"; themeLabel = "柔和粉櫻";
        } else if (low.contains("暖") || low.contains("奶油") || low.contains("米") || low.contains("溫馨") || low.contains("温馨") || low.contains("復古")) {
            themeKey = "warm";
            bg = "#FAF6F0"; surface = "#FFFFFF"; border = "#ECE3D5"; textMain = "#2D241C"; textSub = "#7B6B5A";
            accent = "#D97706"; accent2 = "#EA580C"; shadow = "0 12px 30px rgba(120,80,30,0.08)";
            chipBg = "#FEF3C7"; chipFg = "#92400E"; themeLabel = "暖陽奶油";
        } else if (low.contains("藍") || low.contains("蓝") || low.contains("海洋") || low.contains("清新")) {
            themeKey = "sky";
            bg = "#F0F9FF"; surface = "#FFFFFF"; border = "#E0F2FE"; textMain = "#0C4A6E"; textSub = "#477593";
            accent = "#0284C7"; accent2 = "#38BDF8"; shadow = "0 12px 30px rgba(2,132,199,0.10)";
            chipBg = "#E0F2FE"; chipFg = "#0369A1"; themeLabel = "晴空湛藍";
        } else if (low.contains("綠") || low.contains("绿") || low.contains("森林") || low.contains("自然")) {
            themeKey = "sage";
            bg = "#F2FAF5"; surface = "#FFFFFF"; border = "#DCFCE7"; textMain = "#14532D"; textSub = "#4D7C5F";
            accent = "#16A34A"; accent2 = "#34D399"; shadow = "0 12px 30px rgba(22,163,74,0.09)";
            chipBg = "#DCFCE7"; chipFg = "#166534"; themeLabel = "清新森綠";
        }

        int minCardPx = (low.contains("大圖") || low.contains("大图") || low.contains("兩欄") || low.contains("两栏")) ? 260
            : ((low.contains("三欄") || low.contains("三栏") || low.contains("緊湊")) ? 180 : 230);
        int imgHeight = (minCardPx >= 260) ? 290 : (minCardPx <= 180 ? 190 : 250);
        int radius = (low.contains("方") || low.contains("直角")) ? 8 : 20;

        boolean hasImgs = imageRelPaths != null && !imageRelPaths.isEmpty();
        String safeTitle = req.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("使用termux", "").replace("用termux", "").replace("Termux", "")
            .replace("termux", "").replace("幫我", "").replace("帮我", "")
            .replace("網站太簡單了美化一下", "").replace("美化一下", "").replace("改白色", "")
            .replace("打開網站", "").replace("寫成一個網站", "").replace("做成網站", "").trim();
        if (safeTitle.isEmpty() || safeTitle.startsWith("，") || safeTitle.startsWith(",") || safeTitle.length() > 26) {
            safeTitle = hasImgs ? "精選圖片畫廊" : "我的個人小網站";
        }

        StringBuilder contentHtml = new StringBuilder();
        if (hasImgs) {
            contentHtml.append("<section class=\"grid\">\n");
            for (int i = 0; i < imageRelPaths.size(); i++) {
                String src = imageRelPaths.get(i);
                contentHtml.append("<figure class=\"item\" onclick=\"openLb('").append(src).append("','精選圖片 #").append(i + 1).append("')\">")
                    .append("<div class=\"img-wrap\"><img src=\"").append(src).append("\" alt=\"Gallery ").append(i + 1).append("\" loading=\"lazy\"></div>")
                    .append("<figcaption><span>精選圖片 #").append(i + 1).append("</span><small>點擊放大 ↗</small></figcaption></figure>\n");
            }
            contentHtml.append("</section>\n");
        } else {
            contentHtml.append("<section class=\"empty-grid\">\n")
                .append("<div class=\"feature\"><b>⚡ 本機即時預覽</b><p>已啟動 127.0.0.1:18080 伺服器，改完立即刷新。</p></div>\n")
                .append("<div class=\"feature\"><b>🎨 一鍵切換配色</b><p>上方提供純白、暖陽、粉櫻、夜空即時切換。</p></div>\n")
                .append("<div class=\"feature\"><b>📱 響應式畫廊</b><p>支援手機與平板排版及全螢幕燈箱預覽。</p></div>\n")
                .append("</section>\n");
        }

        return "<!DOCTYPE html>\n<html lang=\"zh-Hant\" data-theme=\"" + themeKey + "\">\n<head>\n"
            + "<meta charset=\"UTF-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0\">\n"
            + "<title>" + safeTitle + "</title>\n<style>\n"
            + ":root{--bg:" + bg + ";--surface:" + surface + ";--border:" + border + ";--text:" + textMain + ";--sub:" + textSub
            + ";--accent:" + accent + ";--accent2:" + accent2 + ";--shadow:" + shadow + ";--chipBg:" + chipBg + ";--chipFg:" + chipFg
            + ";--radius:" + radius + "px;--minCard:" + minCardPx + "px;--imgH:" + imgHeight + "px}\n"
            + "[data-theme=white]{--bg:#F7F8FA;--surface:#FFFFFF;--border:#E5E7EB;--text:#0F172A;--sub:#64748B;--accent:#2563EB;--accent2:#7C3AED;--shadow:0 10px 30px rgba(15,23,42,.08);--chipBg:#EEF2FF;--chipFg:#1E40AF}\n"
            + "[data-theme=warm]{--bg:#FAF6F0;--surface:#FFFFFF;--border:#ECE3D5;--text:#2D241C;--sub:#7B6B5A;--accent:#D97706;--accent2:#EA580C;--shadow:0 12px 30px rgba(120,80,30,.08);--chipBg:#FEF3C7;--chipFg:#92400E}\n"
            + "[data-theme=rose]{--bg:#FFF5F7;--surface:#FFFFFF;--border:#FCE7F3;--text:#4A1D2F;--sub:#9D5A72;--accent:#EC4899;--accent2:#F472B6;--shadow:0 12px 30px rgba(236,72,153,.10);--chipBg:#FCE7F3;--chipFg:#BE185D}\n"
            + "[data-theme=dark]{--bg:#0B1120;--surface:#111A2E;--border:rgba(255,255,255,.10);--text:#F8FAFC;--sub:#94A3B8;--accent:#60A5FA;--accent2:#C084FC;--shadow:0 14px 36px rgba(0,0,0,.45);--chipBg:rgba(96,165,250,.15);--chipFg:#BFDBFE}\n"
            + "*{box-sizing:border-box;margin:0;padding:0}\n"
            + "body{font-family:-apple-system,BlinkMacSystemFont,'Noto Sans TC',sans-serif;background:var(--bg);color:var(--text);min-height:100vh;padding:28px 18px 48px;transition:background .25s,color .25s}\n"
            + ".wrap{max-width:1040px;margin:0 auto}\n"
            + "header{text-align:center;margin-bottom:26px}\n"
            + ".badge{display:inline-block;background:var(--chipBg);color:var(--chipFg);font-size:12px;font-weight:600;padding:5px 12px;border-radius:999px;margin-bottom:12px;letter-spacing:.3px}\n"
            + "h1{font-size:30px;font-weight:800;letter-spacing:-.5px;margin-bottom:8px}\n"
            + "header p{color:var(--sub);font-size:14.5px;line-height:1.6}\n"
            + ".toolbar{display:flex;gap:8px;justify-content:center;flex-wrap:wrap;margin-top:16px}\n"
            + ".tbtn{border:1px solid var(--border);background:var(--surface);color:var(--text);border-radius:999px;padding:7px 14px;font-size:12.5px;font-weight:600;cursor:pointer;box-shadow:0 2px 6px rgba(0,0,0,.04);transition:transform .15s,border-color .15s}\n"
            + ".tbtn:active{transform:scale(.96)}\n"
            + ".tbtn.active{border-color:var(--accent);color:var(--accent)}\n"
            + ".grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(var(--minCard),1fr));gap:18px}\n"
            + ".item{background:var(--surface);border:1px solid var(--border);border-radius:var(--radius);overflow:hidden;box-shadow:var(--shadow);cursor:pointer;transition:transform .22s ease,box-shadow .22s ease}\n"
            + ".item:hover{transform:translateY(-4px)}\n"
            + ".img-wrap{overflow:hidden;background:var(--bg)}\n"
            + ".item img{width:100%;height:var(--imgH);object-fit:cover;display:block;transition:transform .35s ease}\n"
            + ".item:hover img{transform:scale(1.04)}\n"
            + ".item figcaption{display:flex;align-items:center;justify-content:space-between;padding:12px 15px;font-size:13.5px;font-weight:600;color:var(--text)}\n"
            + ".item figcaption small{color:var(--sub);font-weight:500;font-size:12px}\n"
            + ".empty-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(220px,1fr));gap:16px}\n"
            + ".feature{background:var(--surface);border:1px solid var(--border);border-radius:var(--radius);padding:22px;box-shadow:var(--shadow)}\n"
            + ".feature b{display:block;font-size:15.5px;margin-bottom:6px;color:var(--accent)}\n"
            + ".feature p{font-size:13.5px;color:var(--sub);line-height:1.6}\n"
            + "footer{text-align:center;color:var(--sub);font-size:12px;margin-top:34px}\n"
            + "#lb{display:none;position:fixed;inset:0;background:rgba(15,23,42,.92);backdrop-filter:blur(8px);z-index:99;flex-direction:column;align-items:center;justify-content:center;padding:18px}\n"
            + "#lb img{max-width:100%;max-height:84vh;border-radius:16px;box-shadow:0 20px 60px rgba(0,0,0,.5)}\n"
            + "#lbCap{color:#E2E8F0;font-size:14px;margin-top:12px;font-weight:600}\n"
            + "</style>\n</head>\n<body>\n<main class=\"wrap\">\n<header>\n"
            + "<div class=\"badge\">✨ " + themeLabel + " · 共 " + (hasImgs ? imageRelPaths.size() : 0) + " 張作品</div>\n"
            + "<h1>" + safeTitle + "</h1>\n"
            + "<p>" + (hasImgs ? "點擊任意卡片即可開啟全螢幕燈箱預覽，或於下方一鍵切換畫廊風格" : "已在手機本機啟動預覽，可隨時告訴 whyllm 繼續美化或加入圖片") + "</p>\n"
            + "<div class=\"toolbar\">"
            + "<button class=\"tbtn\" data-t=\"white\" onclick=\"setTheme('white')\">🤍 純白</button>"
            + "<button class=\"tbtn\" data-t=\"warm\" onclick=\"setTheme('warm')\">☕ 暖陽</button>"
            + "<button class=\"tbtn\" data-t=\"rose\" onclick=\"setTheme('rose')\">🌸 粉櫻</button>"
            + "<button class=\"tbtn\" data-t=\"dark\" onclick=\"setTheme('dark')\">🌙 夜空</button>"
            + "</div>\n</header>\n"
            + contentHtml
            + "<footer>Built locally by whyllm · 127.0.0.1:18080</footer>\n"
            + "</main>\n"
            + "<div id=\"lb\" onclick=\"this.style.display='none'\"><img id=\"lbImg\" src=\"\" alt=\"preview\"><div id=\"lbCap\"></div></div>\n"
            + "<script>\n"
            + "function openLb(s,c){document.getElementById('lbImg').src=s;document.getElementById('lbCap').textContent=c||'';document.getElementById('lb').style.display='flex';}\n"
            + "function setTheme(t){document.documentElement.setAttribute('data-theme',t);document.querySelectorAll('.tbtn').forEach(b=>b.classList.toggle('active',b.dataset.t===t));}\n"
            + "setTheme('" + themeKey + "');\n"
            + "</script>\n</body>\n</html>";
    }

    /** 產生在 Termux 內以 Base64 安全寫入 ~/mysite/index.html 並嘗試啟動 HTTP 伺服器的指令。 */
    public static String buildTermuxWebsiteCommand(String html) {
        String b64 = android.util.Base64.encodeToString(
            html.getBytes(java.nio.charset.StandardCharsets.UTF_8),
            android.util.Base64.NO_WRAP
        );
        return "mkdir -p ~/mysite && echo '" + b64 + "' | base64 -d > ~/mysite/index.html "
            + "&& ls -lh ~/mysite/index.html "
            + "&& (command -v python3 >/dev/null && (nohup python3 -m http.server 8080 --directory ~/mysite > ~/mysite/server.log 2>&1 & echo 'Termux Server OK: http://127.0.0.1:8080') || echo 'HTML saved to ~/mysite/index.html (install python3 for port 8080)')";
    }

    /** 建構本機資訊快速免 Root/免 Shizuku 備援（Android 公開 API + /proc），讓即使沒連 Shizuku 也能補齊本機資訊。 */
    public static String readBasicDeviceInfoFallback(Context ctx) {
        StringBuilder sb = new StringBuilder();
        sb.append("• 機型：").append(Build.MANUFACTURER).append(" ").append(Build.MODEL)
          .append("（").append(Build.DEVICE).append(" / ").append(Build.BOARD).append("）\n");
        sb.append("• Android 版本：Android ").append(Build.VERSION.RELEASE)
          .append("（API ").append(Build.VERSION.SDK_INT).append(" · ").append(Build.DISPLAY).append("）\n");
        sb.append("• CPU 架構與核心：").append(Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "arm64-v8a")
          .append(" · ").append(Runtime.getRuntime().availableProcessors()).append(" 核心\n");
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                double totalGb = mi.totalMem / (1024.0 * 1024.0 * 1024.0);
                double availGb = mi.availMem / (1024.0 * 1024.0 * 1024.0);
                sb.append(String.format(Locale.US, "• 記憶體：可用 %.2f GB / 總計 %.2f GB\n", availGb, totalGb));
            }
        } catch (Throwable ignored) {}
        try {
            android.os.StatFs sf = new android.os.StatFs(android.os.Environment.getDataDirectory().getPath());
            double availGb = sf.getAvailableBytes() / (1024.0 * 1024.0 * 1024.0);
            double totalGb = sf.getTotalBytes() / (1024.0 * 1024.0 * 1024.0);
            sb.append(String.format(Locale.US, "• 內部儲存：可用 %.1f GB / 總計 %.1f GB\n", availGb, totalGb));
        } catch (Throwable ignored) {}
        return sb.toString().trim();
    }
}
