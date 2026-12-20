package com.whypuss.whyllm;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.provider.AlarmClock;
import android.provider.Settings;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 確定性生活工具（單位換算／進制轉換／日期）＋ Android 原生手機控制工具（無需 Root）：
 *   - 手電筒開關、設鬧鐘、倒數計時器、查詢電量、音量調整
 *   - 打開系統設定（Wi-Fi / 藍牙 / 電量 / 顯示 / 聲音）、打開任意已安裝 App、網頁搜尋、撥號盤
 *   - 同時支援「直接自然語句 0 延遲觸發」與「LLM 輸出 <tool>name(args)</tool> 呼叫」
 */
public class PhoneTools {

    public static class ToolResult {
        public final String reply;
        public final String tag;
        public final String launchedPackage;

        public ToolResult(String reply, String tag) {
            this(reply, tag, null);
        }

        public ToolResult(String reply, String tag, String launchedPackage) {
            this.reply = reply;
            this.tag = tag;
            this.launchedPackage = launchedPackage;
        }
    }

    /** 直接解析確定性工具與手機控制指令（0 延遲，不需載入模型也能直接執行）。 */
    public static ToolResult tryHandleDirect(Context ctx, String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        String lower = s.toLowerCase(Locale.US);

        // 1. 進制轉換（255 to hex / 0xFF to dec / 255 to bin / 0b1010 to dec）
        ToolResult baseRes = tryBaseConvert(lower);
        if (baseRes != null) return baseRes;

        // 2. 單位換算（長度 / 重量 / 溫度）
        ToolResult unitRes = tryUnitConvert(s);
        if (unitRes != null) return unitRes;

        // 3. 日期與時間計算
        ToolResult dateRes = tryDateTime(s);
        if (dateRes != null) return dateRes;

        // 4. 手電筒開關
        if (s.contains("打開手電筒") || s.contains("開啟手電筒") || s.contains("開手電筒") || lower.equals("flashlight on")) {
            return setFlashlight(ctx, true);
        }
        if (s.contains("關閉手電筒") || s.contains("關手電筒") || s.contains("關掉手電筒") || lower.equals("flashlight off")) {
            return setFlashlight(ctx, false);
        }

        // 5. 電量查詢
        if (s.contains("查電量") || s.contains("電量多少") || s.contains("剩餘電量") || lower.equals("battery")) {
            return getBatteryStatus(ctx);
        }

        // 6. 音量控制
        if (s.contains("調大音量") || s.contains("音量加大") || s.contains("大聲一點") || lower.equals("volume up")) {
            return adjustVolume(ctx, "up");
        }
        if (s.contains("調小音量") || s.contains("音量減小") || s.contains("小聲一點") || lower.equals("volume down")) {
            return adjustVolume(ctx, "down");
        }
        if (s.equals("靜音") || s.contains("媒體靜音") || lower.equals("mute")) {
            return adjustVolume(ctx, "mute");
        }

        // 7. 設鬧鐘（例如：設 7:30 鬧鐘、設定早上 8:15 鬧鐘）
        if (s.contains("鬧鐘") || lower.startsWith("set alarm")) {
            Matcher m = Pattern.compile("(\\d{1,2})[:：點时](\\d{1,2})?").matcher(s);
            if (m.find()) {
                int h = Integer.parseInt(m.group(1));
                int min = (m.group(2) != null && !m.group(2).isEmpty()) ? Integer.parseInt(m.group(2)) : 0;
                if ((s.contains("下午") || s.contains("晚上") || lower.contains("pm")) && h < 12) h += 12;
                return setAlarm(ctx, h, min, "whyllm 鬧鐘");
            }
        }

        // 8. 倒數計時器（例如：倒數 5 分鐘、計時 30 秒）
        if (s.contains("倒數") || s.contains("計時") || lower.startsWith("timer ")) {
            Matcher m = Pattern.compile("(\\d+)\\s*(小時|小时|分鐘|分钟|分|秒|min|sec|h|m|s)").matcher(lower);
            if (m.find()) {
                int val = Integer.parseInt(m.group(1));
                String u = m.group(2);
                int sec = val;
                if (u.startsWith("小") || u.equals("h")) sec = val * 3600;
                else if (u.startsWith("分") || u.equals("m") || u.equals("min")) sec = val * 60;
                return setTimer(ctx, sec, "whyllm 計時器");
            }
        }

        // 9. 系統設定捷徑
        if (s.contains("打開wifi") || s.contains("打開 wi-fi") || s.contains("wifi設定") || lower.equals("open wifi")) {
            return openSettings(ctx, "wifi");
        }
        if (s.contains("打開藍牙") || s.contains("打開藍芽") || s.contains("藍牙設定") || lower.equals("open bluetooth")) {
            return openSettings(ctx, "bluetooth");
        }
        if (s.equals("打開設定") || s.equals("系統設定") || lower.equals("open settings")) {
            return openSettings(ctx, "main");
        }

        // 10. 網頁搜尋或開網址
        if (s.startsWith("搜尋 ") || s.startsWith("搜索 ") || lower.startsWith("search ")) {
            String q = s.replaceFirst("^(搜尋|搜索|[Ss]earch)\\s+", "").trim();
            if (!q.isEmpty()) return webSearch(ctx, q);
        }
        // 僅當整句「純粹只是一條網址」（沒有任何中文說明、空白或後續任務）時才直接開啟瀏覽器；
        // 若網址後方帶有提問、解釋、研究、下載等指令，必須交給雲端/本地模型完整處理！
        if ((lower.startsWith("http://") || lower.startsWith("https://"))
            && s.matches("^https?://[\\x21-\\x7E]+$")) {
            return openUrl(ctx, s);
        }

        // 11. 撥號盤（僅跳轉撥號介面，安全不偷撥）
        if (s.startsWith("撥打") || s.startsWith("打電話給") || lower.startsWith("dial ")) {
            String num = s.replaceAll("[^0-9+#*]", "");
            if (!num.isEmpty()) return openDialer(ctx, num);
        }

        // 12. 僅在「單純打開 App」時才走 0 延遲捷徑；若帶有後續多步動作（下載/保存/刷/搜尋/點擊等）交給視覺 Agent 執行
        if ((s.startsWith("打開") || s.startsWith("打开") || s.startsWith("開啟") || lower.startsWith("open ")) && s.length() <= 14) {
            boolean hasFollowUpTask = s.contains("下載") || s.contains("下载") || s.contains("保存")
                || s.contains("刷") || s.contains("蒐集") || s.contains("收集") || s.contains("點") || s.contains("点")
                || s.contains("搜") || s.contains("找") || s.contains("看") || s.contains("去") || s.contains("然後") || s.contains("然后")
                || s.contains("並") || s.contains("并") || s.contains("，") || s.contains(",");
            if (!hasFollowUpTask) {
                String appName = s.replaceFirst("^(打開|打开|開啟|[Oo]pen\\s+)", "").trim();
                if (!appName.isEmpty() && appName.length() <= 8) {
                    ToolResult appRes = openAppByName(ctx, appName, false);
                    if (appRes != null) return appRes;
                }
            }
        }

        return null;
    }

    /** 執行 LLM 吐出的 <tool>name(arg1, arg2)</tool> 指令。 */
    public static ToolResult executeToolCall(Context ctx, String call) {
        if (call == null) return null;
        Matcher m = Pattern.compile("^\\s*([a-zA-Z0-9_]+)\\s*\\((.*)\\)\\s*$").matcher(call.trim());
        if (!m.matches()) return null;
        String fn = m.group(1).toLowerCase(Locale.US);
        String rawArgs = m.group(2).trim();
        String[] args = rawArgs.isEmpty() ? new String[0] : rawArgs.split("\\s*,\\s*");
        for (int i = 0; i < args.length; i++) {
            args[i] = args[i].replaceAll("^[\"']|[\"']$", "").trim();
        }

        switch (fn) {
            case "flashlight":
                return setFlashlight(ctx, args.length == 0 || "on".equalsIgnoreCase(args[0]) || "true".equalsIgnoreCase(args[0]));
            case "get_battery":
                return getBatteryStatus(ctx);
            case "set_volume":
                return adjustVolume(ctx, args.length > 0 ? args[0] : "up");
            case "set_alarm":
                if (args.length >= 2) {
                    return setAlarm(ctx, Integer.parseInt(args[0]), Integer.parseInt(args[1]),
                        args.length >= 3 ? args[2] : "whyllm 鬧鐘");
                }
                return null;
            case "set_timer":
                if (args.length >= 1) {
                    return setTimer(ctx, Integer.parseInt(args[0]), args.length >= 2 ? args[1] : "whyllm 計時器");
                }
                return null;
            case "open_settings":
                return openSettings(ctx, args.length > 0 ? args[0] : "main");
            case "open_app":
                return args.length > 0 ? openAppByName(ctx, args[0], true) : null;
            case "web_search":
                return args.length > 0 ? webSearch(ctx, args[0]) : null;
            case "open_url":
                return args.length > 0 ? openUrl(ctx, args[0]) : null;
            case "dial":
                return args.length > 0 ? openDialer(ctx, args[0]) : null;
            case "tap": {
                WhyLLMAccessibilityService svc = WhyLLMAccessibilityService.getInstance();
                if (svc == null) return new ToolResult("請先在右上角 ⋮ → 開啟「無障礙控制」才能自動點擊螢幕", "GUI 代理");
                if (args.length < 1) return null;
                int id = Integer.parseInt(args[0]);
                String lbl = svc.getLabel(id);
                boolean ok = svc.performTap(id);
                return new ToolResult(ok ? ("已點擊 [" + id + "] " + lbl) : ("點擊失敗：找不到元件 [" + id + "]"), "GUI · 點擊");
            }
            case "input_text": {
                WhyLLMAccessibilityService svc = WhyLLMAccessibilityService.getInstance();
                if (svc == null) return new ToolResult("請先開啟「無障礙控制」才能自動輸入文字", "GUI 代理");
                if (args.length < 2) return null;
                int id = Integer.parseInt(args[0]);
                boolean ok = svc.performInput(id, args[1]);
                return new ToolResult(ok ? ("已在 [" + id + "] 輸入：「" + args[1] + "」") : ("輸入失敗：元件 [" + id + "]"), "GUI · 輸入");
            }
            case "scroll": {
                WhyLLMAccessibilityService svc = WhyLLMAccessibilityService.getInstance();
                if (svc == null) return new ToolResult("請先開啟「無障礙控制」才能滑動螢幕", "GUI 代理");
                String dir = args.length > 0 ? args[0] : "down";
                boolean ok = svc.performScroll(dir);
                return new ToolResult(ok ? ("已向 " + dir + " 滑動螢幕") : "滑動失敗", "GUI · 滑動");
            }
            case "back": {
                WhyLLMAccessibilityService svc = WhyLLMAccessibilityService.getInstance();
                if (svc == null) return new ToolResult("請先開啟「無障礙控制」", "GUI 代理");
                svc.performBack();
                return new ToolResult("已按下返回鍵", "GUI · 返回");
            }
            case "home": {
                WhyLLMAccessibilityService svc = WhyLLMAccessibilityService.getInstance();
                if (svc == null) return new ToolResult("請先開啟「無障礙控制」", "GUI 代理");
                svc.performHome();
                return new ToolResult("已回到主畫面", "GUI · 桌面");
            }
            case "done": {
                String msg = args.length > 0 ? args[0] : "任務已完成";
                return new ToolResult(msg, "GUI · 完成");
            }
            default:
                return null;
        }
    }

    // ==================== 確定性工具：進制 / 單位 / 日期 ====================

    private static ToolResult tryBaseConvert(String lower) {
        Matcher m = Pattern.compile("^\\s*(0x[0-9a-f]+|0b[01]+|\\d+)\\s*(?:to|轉|->)\\s*(hex|bin|dec|oct)\\s*$").matcher(lower);
        if (!m.matches()) return null;
        String numStr = m.group(1);
        String target = m.group(2);
        try {
            long val;
            if (numStr.startsWith("0x")) val = Long.parseLong(numStr.substring(2), 16);
            else if (numStr.startsWith("0b")) val = Long.parseLong(numStr.substring(2), 2);
            else val = Long.parseLong(numStr, 10);

            String out;
            switch (target) {
                case "hex": out = "0x" + Long.toHexString(val).toUpperCase(Locale.US); break;
                case "bin": out = "0b" + Long.toBinaryString(val); break;
                case "oct": out = "0o" + Long.toOctalString(val); break;
                default: out = Long.toString(val); break;
            }
            return new ToolResult(out, "進制轉換");
        } catch (Exception e) {
            return null;
        }
    }

    private static ToolResult tryUnitConvert(String s) {
        Matcher m = Pattern.compile(
            "^\\s*(-?\\d+(?:\\.\\d+)?)\\s*°?\\s*(km|m|cm|mm|mile|miles|ft|inch|in|kg|g|lb|lbs|oz|c|f|k|公里|公尺|公分|英里|公斤|克|磅)\\s*(?:to|轉|->|=)\\s*°?\\s*(km|m|cm|mm|mile|miles|ft|inch|in|kg|g|lb|lbs|oz|c|f|k|公里|公尺|公分|英里|公斤|克|磅)\\s*$",
            Pattern.CASE_INSENSITIVE
        ).matcher(s);
        if (!m.matches()) return null;

        double val = Double.parseDouble(m.group(1));
        String from = normUnit(m.group(2));
        String to = normUnit(m.group(3));

        // 溫度
        if (isTemp(from) && isTemp(to)) {
            double c;
            if ("c".equals(from)) c = val;
            else if ("f".equals(from)) c = (val - 32.0) * 5.0 / 9.0;
            else c = val - 273.15;

            double res;
            if ("c".equals(to)) res = c;
            else if ("f".equals(to)) res = c * 9.0 / 5.0 + 32.0;
            else res = c + 273.15;
            return new ToolResult(MathSandbox.fmtNum(res) + " °" + to.toUpperCase(Locale.US), "溫度換算");
        }

        // 長度（統一轉公尺）
        double mFrom = lenToMeters(from), mTo = lenToMeters(to);
        if (mFrom > 0 && mTo > 0) {
            double res = val * mFrom / mTo;
            return new ToolResult(MathSandbox.fmtNum(res) + " " + to, "長度換算");
        }

        // 重量（統一轉公克）
        double gFrom = massToGrams(from), gTo = massToGrams(to);
        if (gFrom > 0 && gTo > 0) {
            double res = val * gFrom / gTo;
            return new ToolResult(MathSandbox.fmtNum(res) + " " + to, "重量換算");
        }
        return null;
    }

    private static String normUnit(String u) {
        switch (u.toLowerCase(Locale.US)) {
            case "公里": return "km";
            case "公尺": return "m";
            case "公分": return "cm";
            case "英里": case "miles": return "mile";
            case "in": return "inch";
            case "公斤": return "kg";
            case "克": return "g";
            case "磅": case "lbs": return "lb";
            default: return u.toLowerCase(Locale.US);
        }
    }

    private static boolean isTemp(String u) { return "c".equals(u) || "f".equals(u) || "k".equals(u); }

    private static double lenToMeters(String u) {
        switch (u) {
            case "km": return 1000.0;
            case "m": return 1.0;
            case "cm": return 0.01;
            case "mm": return 0.001;
            case "mile": return 1609.344;
            case "ft": return 0.3048;
            case "inch": return 0.0254;
            default: return -1;
        }
    }

    private static double massToGrams(String u) {
        switch (u) {
            case "kg": return 1000.0;
            case "g": return 1.0;
            case "lb": return 453.59237;
            case "oz": return 28.349523125;
            default: return -1;
        }
    }

    private static ToolResult tryDateTime(String s) {
        if (s.equals("現在幾點") || s.equals("現在時間") || s.equalsIgnoreCase("time")) {
            String t = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss (EEE)", Locale.TRADITIONAL_CHINESE).format(new Date());
            return new ToolResult(t, "系統時間");
        }
        if (s.equals("今天幾號") || s.equals("今天日期") || s.equalsIgnoreCase("date")) {
            String d = new SimpleDateFormat("yyyy 年 M 月 d 日 EEEE", Locale.TRADITIONAL_CHINESE).format(new Date());
            return new ToolResult(d, "系統日期");
        }
        Matcher m = Pattern.compile("^\\s*(\\d{4}-\\d{1,2}-\\d{1,2})\\s*-\\s*(\\d{4}-\\d{1,2}-\\d{1,2})\\s*$").matcher(s);
        if (m.matches()) {
            try {
                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
                Date d1 = sdf.parse(m.group(1));
                Date d2 = sdf.parse(m.group(2));
                if (d1 != null && d2 != null) {
                    long days = Math.round((d1.getTime() - d2.getTime()) / (86400.0 * 1000.0));
                    return new ToolResult(days + " 天", "日期天數差");
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    // ==================== 手機原生控制工具 ====================

    private static ToolResult setFlashlight(Context ctx, boolean on) {
        try {
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            if (cm != null) {
                for (String id : cm.getCameraIdList()) {
                    Boolean hasFlash = cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                    if (Boolean.TRUE.equals(hasFlash)) {
                        cm.setTorchMode(id, on);
                        return new ToolResult(on ? "已打開手電筒" : "已關閉手電筒", "手機工具 · 手電筒");
                    }
                }
            }
            return new ToolResult("找不到可用的閃光燈", "手機工具");
        } catch (Exception e) {
            return new ToolResult("手電筒操作失敗：" + e.getMessage(), "手機工具");
        }
    }

    private static ToolResult getBatteryStatus(Context ctx) {
        Intent bat = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (bat == null) return new ToolResult("無法讀取電量資訊", "手機工具");
        int level = bat.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        int status = bat.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        int pct = Math.round(level * 100f / Math.max(1, scale));
        boolean charging = (status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL);
        return new ToolResult("目前電量 " + pct + "%（" + (charging ? "充電中" : "未充電") + "）", "手機工具 · 電量");
    }

    private static ToolResult adjustVolume(Context ctx, String mode) {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return new ToolResult("無法存取音量控制", "手機工具");
        if ("mute".equalsIgnoreCase(mode)) {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI);
            return new ToolResult("已將媒體音量設為靜音", "手機工具 · 音量");
        }
        int dir = "down".equalsIgnoreCase(mode) ? AudioManager.ADJUST_LOWER : AudioManager.ADJUST_RAISE;
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI);
        return new ToolResult(dir == AudioManager.ADJUST_RAISE ? "已調大媒體音量" : "已調小媒體音量", "手機工具 · 音量");
    }

    private static ToolResult setAlarm(Context ctx, int hour, int minute, String label) {
        try {
            Intent i = new Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, Math.max(0, Math.min(23, hour)))
                .putExtra(AlarmClock.EXTRA_MINUTES, Math.max(0, Math.min(59, minute)))
                .putExtra(AlarmClock.EXTRA_MESSAGE, label)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return new ToolResult(String.format(Locale.US, "已設定 %02d:%02d 鬧鐘（%s）", hour, minute, label), "手機工具 · 鬧鐘");
        } catch (Exception e) {
            return new ToolResult("無法啟動鬧鐘 App：" + e.getMessage(), "手機工具");
        }
    }

    private static ToolResult setTimer(Context ctx, int seconds, String label) {
        try {
            Intent i = new Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, Math.max(1, seconds))
                .putExtra(AlarmClock.EXTRA_MESSAGE, label)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return new ToolResult("已啟動 " + seconds + " 秒倒數計時（" + label + "）", "手機工具 · 計時器");
        } catch (Exception e) {
            return new ToolResult("無法啟動計時器：" + e.getMessage(), "手機工具");
        }
    }

    private static ToolResult openSettings(Context ctx, String section) {
        String action = Settings.ACTION_SETTINGS;
        String name = "系統設定";
        if ("wifi".equalsIgnoreCase(section)) { action = Settings.ACTION_WIFI_SETTINGS; name = "Wi-Fi 設定"; }
        else if ("bluetooth".equalsIgnoreCase(section)) { action = Settings.ACTION_BLUETOOTH_SETTINGS; name = "藍牙設定"; }
        else if ("display".equalsIgnoreCase(section)) { action = Settings.ACTION_DISPLAY_SETTINGS; name = "顯示設定"; }
        else if ("sound".equalsIgnoreCase(section)) { action = Settings.ACTION_SOUND_SETTINGS; name = "聲音設定"; }
        else if ("battery".equalsIgnoreCase(section)) { action = Intent.ACTION_POWER_USAGE_SUMMARY; name = "電池設定"; }
        try {
            ctx.startActivity(new Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return new ToolResult("已打開" + name, "手機工具 · 設定");
        } catch (Exception e) {
            return new ToolResult("無法打開設定：" + e.getMessage(), "手機工具");
        }
    }

    private static final String[][] APP_ALIASES = {
        {"小紅書", "com.xingin.xhs", "小红书"},
        {"小红书", "com.xingin.xhs", "小紅書"},
        {"xhs", "com.xingin.xhs", "小红书"},
        {"threads", "com.instagram.barcelona", "threads"},
        {"instagram", "com.instagram.android", "ig"},
        {"微信", "com.tencent.mm", "wechat"},
        {"wechat", "com.tencent.mm", "微信"},
        {"抖音", "com.ss.android.ugc.aweme", "tiktok"},
        {"tiktok", "com.zhiliaoapp.musically", "抖音"},
        {"淘寶", "com.taobao.taobao", "淘宝"},
        {"淘宝", "com.taobao.taobao", "淘寶"},
        {"支付寶", "com.eg.android.AlipayGphone", "支付宝"},
        {"支付宝", "com.eg.android.AlipayGphone", "支付寶"},
        {"美團", "com.sankuai.meituan", "美团"},
        {"高德", "com.autonavi.minimap", "高德地图"},
        {"b站", "tv.danmaku.bili", "bilibili"},
        {"bilibili", "tv.danmaku.bili", "哔哩哔哩"},
        {"youtube", "com.google.android.youtube", "yt"},
        {"相機", "com.android.camera", "相机"},
        {"相冊", "com.google.android.apps.photos", "相册"},
        {"相册", "com.google.android.apps.photos", "相簿"},
        {"相簿", "com.google.android.apps.photos", "相册"},
        {"設定", "com.android.settings", "设置"},
        {"设置", "com.android.settings", "設定"}
    };

    /**
     * 動態掃描手機上所有已安裝 App（不寫死清單！），若使用者句子提到某個已安裝 App（或中英文別名）就自動啟動並回傳結果。
     */
    public static ToolResult tryLaunchMentionedApp(Context ctx, String userText) {
        if (userText == null || userText.trim().isEmpty()) return null;
        String lowerText = userText.toLowerCase(Locale.US);
        PackageManager pm = ctx.getPackageManager();

        // 1. 先查簡繁／中英文別名表
        for (String[] alias : APP_ALIASES) {
            if (lowerText.contains(alias[0])) {
                Intent direct = pm.getLaunchIntentForPackage(alias[1]);
                if (direct != null) {
                    direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(direct);
                    return new ToolResult("已打開 " + alias[0], "啟動 App", alias[1]);
                }
            }
        }

        // 2. 動態比對手機上所有已安裝的桌面 App 名稱（挑名稱最長且長度 >= 2 的匹配，避免誤中單字）
        Intent query = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps = pm.queryIntentActivities(query, 0);
        ResolveInfo best = null;
        int bestLen = 1;
        String myPkg = ctx.getPackageName();
        for (ResolveInfo ri : apps) {
            String pkg = ri.activityInfo.packageName;
            if (myPkg.equals(pkg)) continue;
            String label = ri.loadLabel(pm).toString().trim();
            if (label.length() <= bestLen) continue;
            if (lowerText.contains(label.toLowerCase(Locale.US))) {
                best = ri;
                bestLen = label.length();
            }
        }
        if (best != null) {
            Intent launch = pm.getLaunchIntentForPackage(best.activityInfo.packageName);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(launch);
                return new ToolResult("已打開 " + best.loadLabel(pm), "啟動 App", best.activityInfo.packageName);
            }
        }

        // 3. 若未指名具體 App，但要求「網上搵 / 上網找 / 搜尋 / 下載圖片」，直接用瀏覽器打開圖片或網頁搜尋（省下 2~3 步！）
        // 注意：若只是「用下載的圖片寫成一個網站」（未要求先上網搜尋新圖），切勿誤觸發 Google 搜圖！
        boolean wantsSearchNew = lowerText.contains("網上") || lowerText.contains("网上")
            || lowerText.contains("上網") || lowerText.contains("上网")
            || lowerText.contains("打開網站") || lowerText.contains("打开网站")
            || lowerText.contains("搜圖") || lowerText.contains("搜图")
            || lowerText.contains("搜尋") || lowerText.contains("搜索")
            || lowerText.contains("找") || lowerText.contains("搵") || lowerText.contains("搜");
        boolean isSiteBuildOnly = TermuxController.isMiniWebsiteTask(userText) && !wantsSearchNew;
        boolean wantsImage = lowerText.contains("圖") || lowerText.contains("图")
            || lowerText.contains("照片") || lowerText.contains("相片") || lowerText.contains("壁紙") || lowerText.contains("壁纸")
            || lowerText.contains("頭像") || lowerText.contains("头像");
        boolean wantsWeb = !isSiteBuildOnly && (lowerText.contains("網上") || lowerText.contains("网上")
            || lowerText.contains("上網") || lowerText.contains("上网")
            || lowerText.contains("網頁") || lowerText.contains("网页")
            || lowerText.contains("瀏覽器") || lowerText.contains("浏览器")
            || lowerText.contains("搵") || lowerText.contains("找一張") || lowerText.contains("找一张")
            || lowerText.contains("搜圖") || lowerText.contains("搜图")
            || lowerText.contains("搜尋") || lowerText.contains("搜索")
            || (wantsImage && (lowerText.contains("找") || lowerText.contains("下載") || lowerText.contains("下载")
                || lowerText.contains("保存") || lowerText.contains("搜"))));
        if (wantsWeb) {
            // 只取第一句（避開後面「，我教過你了，但你還是不會」等吐槽污染搜尋關鍵字）
            String firstClause = userText.split("[，,。！？!?\\n]")[0];
            String kw = cleanImageSearchKeyword(firstClause);
            if (kw.isEmpty()) kw = wantsImage ? "高清圖片" : firstClause.trim();
            try {
                String encoded = Uri.encode(kw);
                String url = wantsImage
                    ? ("https://www.google.com/search?tbm=isch&q=" + encoded)
                    : ("https://www.google.com/search?q=" + encoded);
                String browserPkg = launchInChromeOrBrowser(ctx, url);
                int reqN = wantsImage ? parseRequestedImageCount(userText) : 1;
                String countHint = (wantsImage && reqN > 1) ? (" · 目標 " + reqN + " 張") : "";
                return new ToolResult(
                    "已用 Chrome 打開 Google 搜尋「" + kw + "」" + (wantsImage ? ("（圖片" + countHint + "）") : ""),
                    "開啟網頁搜尋",
                    browserPkg
                );
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    /**
     * 清理搜圖關鍵字：先移除「頭10張 / 前5張 / 十張 / 幾張 / 5 pics」等數量詞（保留「貓頭鷹 / 街頭」中的頭字），
     * 再移除動作贅字，確保「幫我網上找小貓圖片下載頭10張」乾淨搜出「小貓」。
     */
    public static String cleanImageSearchKeyword(String rawClause) {
        if (rawClause == null) return "";
        return rawClause
            .replaceAll("(?:頭|头|前|首|最新|隨機|随机|一共|總共|总共|最多|大約|大概|約|约)?\\s*(?:\\d{1,4}|[零一二兩两三四五六七八九十百]{1,6}|幾|几|多)\\s*(?:張圖|张图|張|张|幅|枚|個|个|pics?|photos?|images?)", " ")
            .replaceAll("(幫我|帮我|請|请|去|在|從|从|網上|网上|上網|上网|打開|打开|瀏覽器|浏览器|搵|找|搜尋|搜索|一下|下載|下载|保存|存|到|去相冊|去相册|相冊|相册|圖片|图片|照片|相片|壁紙|壁纸|個|个)", " ")
            .replaceAll("\\s+", " ")
            .trim();
    }

    /**
     * 解析使用者要求下載的圖片張數（支援阿拉伯數字「頭10張 / 下載50張 / 200張」與中文數字「兩張 / 十張 / 一百張 / 兩百張 / 幾張」）。
     * 預設回傳 1，上限 200 張（搭配浮窗與底部停止鍵可隨時中斷）。
     */
    public static int parseRequestedImageCount(String userText) {
        if (userText == null || userText.trim().isEmpty()) return 1;
        String s = userText.trim();

        // 1. 優先抓「數字 + 張/幅/枚/pics」
        Matcher mNum = Pattern.compile(
            "(?:頭|头|前|首|最新|隨機|随机|一共|總共|总共|下載|下载|保存|存|找|搵)?\\s*(\\d{1,4})\\s*(?:張圖|张图|張|张|幅|枚|個|个|pics?|photos?|images?)",
            Pattern.CASE_INSENSITIVE
        ).matcher(s);
        if (mNum.find()) {
            try {
                int v = Integer.parseInt(mNum.group(1));
                if (v >= 1) return Math.min(200, v);
            } catch (Exception ignored) {}
        }

        // 2. 次抓中文數字 + 張/幅/枚（例如「兩張」「十張」「一百零五張」「兩百張」）
        Matcher mCn = Pattern.compile(
            "(?:頭|头|前|首|最新|隨機|随机|一共|總共|总共|下載|下载|保存|存|找|搵)?\\s*([零一二兩两三四五六七八九十百]{1,6})\\s*(?:張圖|张图|張|张|幅|枚)"
        ).matcher(s);
        if (mCn.find()) {
            int v = parseChineseNumber(mCn.group(1));
            if (v >= 1) return Math.min(200, v);
        }

        // 3. 模糊數量（「幾張 / 多張 / 一批」）→ 預設抓 5 張
        if (s.contains("幾張") || s.contains("几张") || s.contains("多張") || s.contains("多张") || s.contains("一批")) {
            return 5;
        }
        return 1;
    }

    private static int parseChineseNumber(String cn) {
        if (cn == null || cn.isEmpty()) return 0;
        int total = 0;
        int cur = 0;
        for (int i = 0; i < cn.length(); i++) {
            char c = cn.charAt(i);
            int d = -1;
            switch (c) {
                case '零': continue;
                case '一': d = 1; break;
                case '二': case '兩': case '两': d = 2; break;
                case '三': d = 3; break;
                case '四': d = 4; break;
                case '五': d = 5; break;
                case '六': d = 6; break;
                case '七': d = 7; break;
                case '八': d = 8; break;
                case '九': d = 9; break;
                case '十':
                    total += (cur == 0 ? 1 : cur) * 10;
                    cur = 0;
                    continue;
                case '百':
                    total += (cur == 0 ? 1 : cur) * 100;
                    cur = 0;
                    continue;
                default:
                    break;
            }
            if (d > 0) cur = d;
        }
        return total + cur;
    }

    private static ToolResult openAppByName(Context ctx, String target, boolean reportNotFound) {
        if (target == null) return null;
        PackageManager pm = ctx.getPackageManager();
        String needle = target.trim().toLowerCase(Locale.US);
        String altNeedle = needle;

        // 1. 先查常見中英文別名與直接包名啟動（解決簡繁體不一致，如「小紅書」vs「小红书」）
        for (String[] alias : APP_ALIASES) {
            if (needle.contains(alias[0])) {
                Intent direct = pm.getLaunchIntentForPackage(alias[1]);
                if (direct != null) {
                    direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(direct);
                    return new ToolResult("已打開 " + target, "手機工具 · 啟動 App");
                }
                altNeedle = alias[2].toLowerCase(Locale.US);
                break;
            }
        }

        // 2. 掃描所有桌面圖示（同時比對原名與簡繁別名）
        Intent query = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps = pm.queryIntentActivities(query, 0);
        for (ResolveInfo ri : apps) {
            String label = ri.loadLabel(pm).toString();
            String labelLow = label.toLowerCase(Locale.US);
            String pkgLow = ri.activityInfo.packageName.toLowerCase(Locale.US);
            if (labelLow.contains(needle) || pkgLow.contains(needle)
                || labelLow.contains(altNeedle) || pkgLow.contains(altNeedle)) {
                Intent launch = pm.getLaunchIntentForPackage(ri.activityInfo.packageName);
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(launch);
                    return new ToolResult("已打開 " + label, "手機工具 · 啟動 App");
                }
            }
        }
        return reportNotFound ? new ToolResult("找不到已安裝的 App：「" + target + "」", "手機工具 · 啟動失敗") : null;
    }

    private static String launchInChromeOrBrowser(Context ctx, String url) {
        PackageManager pm = ctx.getPackageManager();
        Intent chromeIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        chromeIntent.setPackage("com.android.chrome");
        chromeIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (chromeIntent.resolveActivity(pm) != null) {
            ctx.startActivity(chromeIntent);
            return "com.android.chrome";
        }
        Intent fallback = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ResolveInfo resolved = pm.resolveActivity(fallback, PackageManager.MATCH_DEFAULT_ONLY);
        String pkg = (resolved != null && resolved.activityInfo != null)
            ? resolved.activityInfo.packageName : "";
        ctx.startActivity(fallback);
        return pkg;
    }

    private static ToolResult webSearch(Context ctx, String query) {
        try {
            String url = "https://www.google.com/search?q=" + Uri.encode(query);
            String pkg = launchInChromeOrBrowser(ctx, url);
            return new ToolResult("已用 Chrome 打開 Google 搜尋：「" + query + "」", "手機工具 · 搜尋", pkg);
        } catch (Exception e) {
            return new ToolResult("無法開啟瀏覽器：" + e.getMessage(), "手機工具");
        }
    }

    private static ToolResult openUrl(Context ctx, String url) {
        try {
            ctx.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return new ToolResult("已開啟網址：" + url, "手機工具 · 瀏覽器");
        } catch (Exception e) {
            return new ToolResult("無法開啟網址：" + e.getMessage(), "手機工具");
        }
    }

    private static ToolResult openDialer(Context ctx, String number) {
        try {
            ctx.startActivity(new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + number)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return new ToolResult("已帶入號碼 " + number + " 到撥號介面", "手機工具 · 撥號");
        } catch (Exception e) {
            return new ToolResult("無法開啟撥號介面：" + e.getMessage(), "手機工具");
        }
    }
}
