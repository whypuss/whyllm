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

    /** 產生帶真實本地圖片的響應式相簿網站 HTML5（含點擊放大 Lightbox 預覽）。 */
    public static String buildGalleryWebsiteHtml(String userRequest, java.util.List<String> imageRelPaths) {
        if (imageRelPaths == null || imageRelPaths.isEmpty()) {
            return buildStarterWebsiteHtml(userRequest);
        }
        String safeTitle = (userRequest == null ? "我的圖片相簿網站" : userRequest)
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("使用termux", "").replace("用termux", "").replace("Termux", "")
            .replace("termux", "").replace("幫我", "").replace("帮我", "")
            .replace("打開網站", "").replace("寫成一個網站", "").replace("做成網站", "").trim();
        if (safeTitle.isEmpty() || safeTitle.length() > 30) safeTitle = "我的圖片相簿網站";

        StringBuilder cards = new StringBuilder();
        for (int i = 0; i < imageRelPaths.size(); i++) {
            String src = imageRelPaths.get(i);
            cards.append("<figure class=\"item\" onclick=\"openLb('").append(src).append("')\">")
                 .append("<img src=\"").append(src).append("\" alt=\"Image ").append(i + 1).append("\" loading=\"lazy\">")
                 .append("<figcaption>圖片 #").append(i + 1).append("</figcaption></figure>\n");
        }
        return "<!DOCTYPE html>\n<html lang=\"zh-Hant\">\n<head>\n"
            + "<meta charset=\"UTF-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0\">\n"
            + "<title>" + safeTitle + "</title>\n<style>\n"
            + "*{box-sizing:border-box;margin:0;padding:0}\n"
            + "body{font-family:-apple-system,BlinkMacSystemFont,'Noto Sans TC',sans-serif;background:#0f172a;color:#f8fafc;min-height:100vh;padding:24px 16px}\n"
            + ".wrap{max-width:960px;margin:0 auto}\n"
            + "header{text-align:center;margin-bottom:24px}\n"
            + "h1{font-size:26px;margin-bottom:6px;background:linear-gradient(90deg,#60a5fa,#c084fc);-webkit-background-clip:text;-webkit-text-fill-color:transparent}\n"
            + "header p{color:#94a3b8;font-size:14px}\n"
            + ".grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(220px,1fr));gap:14px}\n"
            + ".item{background:rgba(255,255,255,.06);border:1px solid rgba(255,255,255,.12);border-radius:16px;overflow:hidden;cursor:pointer;transition:transform .2s}\n"
            + ".item:hover{transform:translateY(-3px)}\n"
            + ".item img{width:100%;height:240px;object-fit:cover;display:block}\n"
            + ".item figcaption{padding:10px 12px;font-size:13px;color:#cbd5e1;text-align:center}\n"
            + "#lb{display:none;position:fixed;inset:0;background:rgba(0,0,0,.9);z-index:99;align-items:center;justify-content:center;padding:16px}\n"
            + "#lb img{max-width:100%;max-height:92vh;border-radius:12px}\n"
            + "</style>\n</head>\n<body>\n<div class=\"wrap\">\n<header>\n"
            + "<h1>🖼️ " + safeTitle + "</h1>\n"
            + "<p>共載入 " + imageRelPaths.size() + " 張手機本地下載圖片（點擊圖片可全螢幕放大）</p>\n"
            + "</header>\n<section class=\"grid\">\n" + cards + "</section>\n</div>\n"
            + "<div id=\"lb\" onclick=\"this.style.display='none'\"><img id=\"lbImg\" src=\"\" alt=\"preview\"></div>\n"
            + "<script>function openLb(s){document.getElementById('lbImg').src=s;document.getElementById('lb').style.display='flex';}</script>\n"
            + "</body>\n</html>";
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
