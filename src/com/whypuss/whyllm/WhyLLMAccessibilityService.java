package com.whypuss.whyllm;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Display;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 類豆包手機 Layer-2 GUI 自動化無障礙服務：
 *   - dumpScreenTree(): 即時讀取前景 App 螢幕上的可點擊／可輸入元件並編號 [0]..[N]
 *   - performTap(id): 精準點擊元件中心座標（GestureDescription，相容微信／抖音／WebView）
 *   - performInput(id, text): 聚焦輸入框並自動填入文字（ACTION_SET_TEXT + 剪貼簿備援）
 *   - performScroll(dir): 模擬手指滑動螢幕（up / down / left / right）
 *   - performBack() / performHome(): 系統返回與回桌面
 */
public class WhyLLMAccessibilityService extends AccessibilityService {

    private static volatile WhyLLMAccessibilityService instance = null;

    private final List<Rect> cachedBounds = new ArrayList<>();
    private final List<String> cachedLabels = new ArrayList<>();
    private AgentFloatingHud hud = null;
    private volatile String lastToastText = "";
    private volatile long lastToastTimeMs = 0L;
    private volatile boolean demoRecording = false;
    private final List<String> demoActions = new ArrayList<>();

    public static boolean isRunning() {
        return instance != null;
    }

    public static WhyLLMAccessibilityService getInstance() {
        return instance;
    }

    public static void openAccessibilitySettings(Context ctx) {
        Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(i);
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        hud = new AgentFloatingHud(this);
    }

    public void showHud(String status, AgentFloatingHud.HudListener listener) {
        if (hud != null) hud.show(status, listener);
    }

    public void updateHud(String status, String detail, AgentFloatingHud.Mood mood, boolean tickSeconds) {
        if (hud != null) hud.updatePhase(status, detail, mood, tickSeconds);
    }

    public void updateHud(String status, String detail, boolean tickSeconds) {
        if (hud != null) hud.updatePhase(status, detail, tickSeconds);
    }

    public void setHudBurstFinishVisible(boolean visible) {
        if (hud != null) hud.setBurstFinishVisible(visible);
    }

    public boolean requestHudApproval(String desc) {
        return hud == null || hud.requestApproval(desc);
    }

    public void dismissHud() {
        demoRecording = false;
        if (hud != null) hud.dismiss();
    }

    public synchronized void setDemoRecording(boolean enabled) {
        demoRecording = enabled;
        if (enabled) demoActions.clear();
    }

    public synchronized List<String> drainDemoActions() {
        List<String> copy = new ArrayList<>(demoActions);
        demoActions.clear();
        return copy;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        CharSequence pkg = event.getPackageName();
        if (pkg != null && getPackageName().equals(pkg.toString())) return;
        int et = event.getEventType();

        // 1. 通用捕捉任意 App 閃現的 Toast 系統提示（例如「已保存至相冊」「保存成功」「已複製」）
        if (et == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            List<CharSequence> texts = event.getText();
            if (texts != null && !texts.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (CharSequence t : texts) {
                    if (t != null && t.length() > 0) {
                        if (sb.length() > 0) sb.append(" ");
                        sb.append(t.toString().trim());
                    }
                }
                String msg = sb.toString().trim();
                if (!msg.isEmpty() && msg.length() <= 60) {
                    lastToastText = msg;
                    lastToastTimeMs = System.currentTimeMillis();
                }
            }
            return;
        }

        // 2. Skydive 真人接管示範錄製：暫停接管期間記錄主人點擊／長按／滑動的實際元件與座標，學進 SKILL.md！
        if (demoRecording && (et == AccessibilityEvent.TYPE_VIEW_CLICKED
                || et == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED
                || et == AccessibilityEvent.TYPE_VIEW_SCROLLED)) {
            String desc = "";
            AccessibilityNodeInfo src = event.getSource();
            int nx = -1, ny = -1;
            if (src != null) {
                CharSequence t = src.getText();
                CharSequence cd = src.getContentDescription();
                desc = (t != null && t.length() > 0) ? t.toString().trim()
                    : (cd != null ? cd.toString().trim() : "");
                Rect r = new Rect();
                src.getBoundsInScreen(r);
                int[] sz = getRealScreenSize();
                if (r.width() > 0 && r.height() > 0) {
                    nx = Math.max(0, Math.min(1000, Math.round(r.exactCenterX() * 1000f / sz[0])));
                    ny = Math.max(0, Math.min(1000, Math.round(r.exactCenterY() * 1000f / sz[1])));
                }
            }
            if (desc.isEmpty() && event.getText() != null && !event.getText().isEmpty()) {
                desc = String.valueOf(event.getText().get(0)).trim();
            }
            if (desc.length() > 20) desc = desc.substring(0, 20);
            String stepStr;
            if (et == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED) {
                stepStr = "長按" + (desc.isEmpty() ? "" : "「" + desc + "」") + (nx >= 0 ? ("(" + nx + "," + ny + ")") : "");
            } else if (et == AccessibilityEvent.TYPE_VIEW_CLICKED) {
                stepStr = "點擊" + (desc.isEmpty() ? "" : "「" + desc + "」") + (nx >= 0 ? ("(" + nx + "," + ny + ")") : "");
            } else {
                stepStr = "滑動頁面";
            }
            synchronized (this) {
                if (demoActions.size() < 12) {
                    // Chrome/WebView 長按圖片彈出選單不會觸發 TYPE_VIEW_LONG_CLICKED，若直接點到「下載圖片/保存圖片」自動補記前置「長按圖片」
                    String lowDesc = desc.toLowerCase();
                    if (et == AccessibilityEvent.TYPE_VIEW_CLICKED
                        && (lowDesc.contains("下載圖片") || lowDesc.contains("下载图片")
                            || lowDesc.contains("儲存圖片") || lowDesc.contains("保存图片")
                            || lowDesc.contains("download image"))) {
                        boolean hasLongPress = !demoActions.isEmpty()
                            && demoActions.get(demoActions.size() - 1).startsWith("長按");
                        if (!hasLongPress) {
                            demoActions.add("長按圖片");
                        }
                    }
                    if (demoActions.isEmpty() || !demoActions.get(demoActions.size() - 1).equals(stepStr)) {
                        demoActions.add(stepStr);
                        if (hud != null) {
                            hud.updatePhase("⏸ 接管示範中（已學 " + demoActions.size() + " 步）",
                                "小藍貓剛記下：" + stepStr + "\n做完點「▶ 繼續」就會立刻寫進 SKILL！",
                                AgentFloatingHud.Mood.PAUSED_TAKEOVER, false);
                        }
                    }
                }
            }
        }
    }

    private static final String[] RISKY_KEYWORDS = {
        "發送", "发送", "刪除", "删除", "付款", "支付", "立即購買", "立即购买",
        "下單", "下单", "轉帳", "转账", "發表", "发表", "發布", "发布",
        "確認送出", "确认提交", "登出", "註銷", "注销", "send", "delete", "pay", "purchase"
    };

    /** Skydive 高風險動作檢查：判斷目標座標 (0~1000) 是否命中發送／刪除／付款／下單等敏感按鈕。 */
    public String findRiskyLabelAt(int normX, int normY) {
        AccessibilityNodeInfo root = getTargetAppRoot();
        if (root == null) return null;
        int[] sz = getRealScreenSize();
        int px = Math.round(normX * sz[0] / 1000f);
        int py = Math.round(normY * sz[1] / 1000f);
        return scanRiskyNode(root, px, py);
    }

    private String scanRiskyNode(AccessibilityNodeInfo node, int px, int py) {
        if (node == null || !node.isVisibleToUser()) return null;
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        if (!r.contains(px, py)) return null;

        // 優先找最內層命中的子元件
        for (int i = 0; i < node.getChildCount(); i++) {
            String hit = scanRiskyNode(node.getChild(i), px, py);
            if (hit != null) return hit;
        }
        CharSequence t = node.getText();
        CharSequence cd = node.getContentDescription();
        String label = (t != null && t.length() > 0) ? t.toString().trim()
            : (cd != null ? cd.toString().trim() : "");
        if (!label.isEmpty() && label.length() <= 14) {
            String low = label.toLowerCase();
            for (String kw : RISKY_KEYWORDS) {
                if (low.contains(kw)) return label;
            }
        }
        return null;
    }

    /** 讀取並消耗最近 withinMs 毫秒內任意 App 彈出的系統提示（Toast）。 */
    public String consumeRecentToast(long withinMs) {
        long now = System.currentTimeMillis();
        String msg = lastToastText;
        long ts = lastToastTimeMs;
        if (msg != null && !msg.isEmpty() && (now - ts) <= withinMs) {
            lastToastText = "";
            return msg;
        }
        return "";
    }

    /**
     * 精準取得「目標 App」的視窗根節點：
     * 優先從所有互動視窗中挑出非 whyllm 浮窗、非 systemui 的 TYPE_APPLICATION 視窗，
     * 徹底解決懸浮監控 HUD 干擾 getRootInActiveWindow() 誤判前景 App 的問題！
     */
    private AccessibilityNodeInfo getTargetAppRoot() {
        try {
            List<AccessibilityWindowInfo> wins = getWindows();
            if (wins != null) {
                AccessibilityNodeInfo best = null;
                int bestLayer = Integer.MIN_VALUE;
                String myPkg = getPackageName();
                for (AccessibilityWindowInfo w : wins) {
                    if (w == null || w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                    AccessibilityNodeInfo r = w.getRoot();
                    if (r == null) continue;
                    String pkg = r.getPackageName() != null ? r.getPackageName().toString() : "";
                    if (pkg.isEmpty() || myPkg.equals(pkg) || pkg.toLowerCase().contains("systemui")) continue;
                    if (w.getLayer() >= bestLayer) {
                        bestLayer = w.getLayer();
                        best = r;
                    }
                }
                if (best != null) return best;
            }
        } catch (Throwable ignored) {
        }
        return getRootInActiveWindow();
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(Intent intent) {
        if (hud != null) hud.dismiss();
        instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (hud != null) hud.dismiss();
        instance = null;
        super.onDestroy();
    }

    /** 讀取目前前景視窗的精簡編號 UI 樹（最多 40 個有效互動元件）。 */
    public synchronized String dumpScreenTree() {
        cachedBounds.clear();
        cachedLabels.clear();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return "";

        StringBuilder sb = new StringBuilder();
        collectNodes(root, sb, 40);
        return sb.toString().trim();
    }

    private void collectNodes(AccessibilityNodeInfo node, StringBuilder sb, int maxNodes) {
        if (node == null || cachedBounds.size() >= maxNodes) return;
        if (!node.isVisibleToUser()) return;

        CharSequence txt = node.getText();
        CharSequence desc = node.getContentDescription();
        String label = (txt != null && txt.length() > 0)
            ? txt.toString().trim()
            : (desc != null ? desc.toString().trim() : "");
        label = label.replace("\n", " ");
        if (label.length() > 28) label = label.substring(0, 28);

        boolean editable = node.isEditable();
        boolean clickable = node.isClickable();
        boolean checkable = node.isCheckable();

        Rect r = new Rect();
        node.getBoundsInScreen(r);
        boolean validBounds = r.width() > 8 && r.height() > 8 && r.left >= 0 && r.top >= 0;

        if (validBounds && (editable || clickable || checkable || !label.isEmpty())) {
            if (!label.isEmpty() || editable) {
                int id = cachedBounds.size();
                cachedBounds.add(r);
                String showLabel = label.isEmpty() ? "輸入欄" : label;
                cachedLabels.add(showLabel);
                String role = editable ? "輸入框" : (checkable ? "開關" : (clickable ? "按鈕" : "文字"));
                sb.append("[").append(id).append("] ").append(showLabel).append(" (").append(role).append(")\n");
            }
        }

        int childCount = node.getChildCount();
        for (int i = 0; i < childCount && cachedBounds.size() < maxNodes; i++) {
            collectNodes(node.getChild(i), sb, maxNodes);
        }
    }

    public synchronized String getLabel(int id) {
        return (id >= 0 && id < cachedLabels.size()) ? cachedLabels.get(id) : ("#" + id);
    }

    public synchronized boolean performTap(int id) {
        if (id < 0 || id >= cachedBounds.size()) return false;
        Rect r = cachedBounds.get(id);
        float cx = r.exactCenterX();
        float cy = r.exactCenterY();
        Path p = new Path();
        p.moveTo(cx, cy);
        GestureDescription gd = new GestureDescription.Builder()
            .addStroke(new GestureDescription.StrokeDescription(p, 0, 50))
            .build();
        return dispatchGesture(gd, null, null);
    }

    public boolean performInput(int id, String text) {
        if (!performTap(id)) return false;
        try { Thread.sleep(250); } catch (InterruptedException ignored) {}

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (focused == null) {
            focused = findEditableNearBounds(root, id);
        }
        if (focused != null) {
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return true;
            }
            // 備援：剪貼簿貼上
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("whyllm_input", text));
                return focused.performAction(AccessibilityNodeInfo.ACTION_PASTE);
            }
        }
        return false;
    }

    private AccessibilityNodeInfo findEditableNearBounds(AccessibilityNodeInfo node, int id) {
        if (node == null) return null;
        if (node.isEditable() && node.isVisibleToUser()) {
            if (id >= 0 && id < cachedBounds.size()) {
                Rect target = cachedBounds.get(id);
                Rect nr = new Rect();
                node.getBoundsInScreen(nr);
                if (Rect.intersects(target, nr)) return node;
            }
            return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo hit = findEditableNearBounds(node.getChild(i), id);
            if (hit != null) return hit;
        }
        return null;
    }

    /** 取得與 takeScreenshot() 1:1 完全對齊的實體全螢幕寬高（含狀態列與導覽列）。 */
    private int[] getRealScreenSize() {
        try {
            WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Rect b = wm.getMaximumWindowMetrics().getBounds();
                if (b.width() > 0 && b.height() > 0) {
                    return new int[]{b.width(), b.height()};
                }
            }
        } catch (Throwable ignored) {
        }
        return new int[]{
            Math.max(1, getResources().getDisplayMetrics().widthPixels),
            Math.max(1, getResources().getDisplayMetrics().heightPixels)
        };
    }

    public boolean performScroll(String dir) {
        return performScroll(dir, false);
    }

    /** fast=true 用於極速連刷模式（240ms 俐落滑屏），fast=false 用於精細單步滑動（360ms）。 */
    public boolean performScroll(String dir, boolean fast) {
        int[] sz = getRealScreenSize();
        int w = sz[0], h = sz[1];
        float x1 = w * 0.5f, y1 = h * 0.80f, x2 = w * 0.5f, y2 = h * 0.22f;
        if ("up".equalsIgnoreCase(dir)) { y1 = h * 0.24f; y2 = h * 0.80f; }
        else if ("left".equalsIgnoreCase(dir)) { x1 = w * 0.82f; x2 = w * 0.18f; y1 = y2 = h * 0.5f; }
        else if ("right".equalsIgnoreCase(dir)) { x1 = w * 0.18f; x2 = w * 0.82f; y1 = y2 = h * 0.5f; }

        Path p = new Path();
        p.moveTo(x1, y1);
        p.lineTo(x2, y2);
        long dur = fast ? 240L : 360L;
        GestureDescription gd = new GestureDescription.Builder()
            .addStroke(new GestureDescription.StrokeDescription(p, 0, dur))
            .build();
        return dispatchGestureSync(gd, fast ? 900L : 1500L);
    }

    private boolean dispatchGestureSync(GestureDescription gd, long waitMs) {
        final boolean[] ok = {false};
        final CountDownLatch latch = new CountDownLatch(1);
        boolean dispatched = dispatchGesture(gd, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                ok[0] = true;
                latch.countDown();
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                ok[0] = false;
                latch.countDown();
            }
        }, null);
        if (!dispatched) return false;
        try { latch.await(waitMs, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
        return ok[0];
    }

    public boolean performBack() {
        return performGlobalAction(GLOBAL_ACTION_BACK);
    }

    public boolean performHome() {
        return performGlobalAction(GLOBAL_ACTION_HOME);
    }

    // ==================== VLM 視覺代理專用：純記憶體截圖（0 硬碟）＋ 座標點擊／長按 ====================

    public static class ScreenFrame {
        public final byte[] rgb;
        public final int width;
        public final int height;
        public final byte[] thumb; // 16x24 灰階縮圖指紋（384 bytes），用於通用畫面停滯偵測

        public ScreenFrame(byte[] rgb, int width, int height) {
            this.rgb = rgb;
            this.width = width;
            this.height = height;
            this.thumb = buildThumb(rgb, width, height);
        }

        private static byte[] buildThumb(byte[] rgb, int w, int h) {
            final int tw = 16, th = 24;
            byte[] out = new byte[tw * th];
            if (rgb == null || w <= 0 || h <= 0) return out;
            for (int y = 0; y < th; y++) {
                int sy = Math.min(h - 1, (y * h) / th);
                for (int x = 0; x < tw; x++) {
                    int sx = Math.min(w - 1, (x * w) / tw);
                    int idx = (sy * w + sx) * 3;
                    if (idx + 2 < rgb.length) {
                        int r = rgb[idx] & 0xFF;
                        int g = rgb[idx + 1] & 0xFF;
                        int b = rgb[idx + 2] & 0xFF;
                        out[y * tw + x] = (byte) ((r * 30 + g * 59 + b * 11) / 100);
                    }
                }
            }
            return out;
        }

        /** 計算與上一張截圖的畫面變化百分比（0.0 ~ 100.0），純記憶體、耗時 < 0.1ms。 */
        public static double diffPercent(byte[] prevThumb, byte[] curThumb) {
            if (prevThumb == null || curThumb == null || prevThumb.length != curThumb.length || prevThumb.length == 0) {
                return 100.0;
            }
            int changed = 0;
            for (int i = 0; i < prevThumb.length; i++) {
                int d = Math.abs((prevThumb[i] & 0xFF) - (curThumb[i] & 0xFF));
                if (d > 14) changed++;
            }
            return changed * 100.0 / prevThumb.length;
        }

        /**
         * 純記憶體 2×2 分批拼接圖（0 硬碟寫入！）：
         * 把 2~4 張連刷截圖拼成一張對齊 28 倍數的拼接圖（例如 392×448，僅 ~224 視覺 tokens < 512），
         * 並在每格左上角畫上醒目編號 #1~#4，讓 Qwen3-VL 一次推論就同時分析 4 頁畫面（提速 4×）！
         */
        public static ScreenFrame stitchContactSheet(List<ScreenFrame> frames) {
            if (frames == null || frames.isEmpty()) return null;
            if (frames.size() == 1) return frames.get(0);
            int n = Math.min(4, frames.size());
            int cols = 2;
            int rows = (n <= 2) ? 1 : 2;
            // 每格寬 196、高 224（都是 28 的倍數）；2x2 總尺寸 392x448 -> 14*16 = 224 visual tokens（遠低於 n_ubatch=512）
            int cellW = 196;
            int cellH = (rows == 1) ? 392 : 224;
            int totalW = cellW * cols;
            int totalH = cellH * rows;

            Bitmap sheet = Bitmap.createBitmap(totalW, totalH, Bitmap.Config.ARGB_8888);
            android.graphics.Canvas canvas = new android.graphics.Canvas(sheet);
            canvas.drawColor(android.graphics.Color.WHITE);

            android.graphics.Paint badgeBg = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            badgeBg.setColor(android.graphics.Color.parseColor("#DC2626"));
            android.graphics.Paint badgeTxt = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            badgeTxt.setColor(android.graphics.Color.WHITE);
            badgeTxt.setTextSize(22f);
            badgeTxt.setFakeBoldText(true);
            android.graphics.Paint borderP = new android.graphics.Paint();
            borderP.setStyle(android.graphics.Paint.Style.STROKE);
            borderP.setStrokeWidth(3f);
            borderP.setColor(android.graphics.Color.parseColor("#9CA3AF"));

            for (int i = 0; i < n; i++) {
                ScreenFrame f = frames.get(i);
                if (f == null || f.rgb == null || f.width <= 0 || f.height <= 0) continue;
                int[] px = new int[f.width * f.height];
                for (int k = 0; k < px.length && (k * 3 + 2) < f.rgb.length; k++) {
                    int r = f.rgb[k * 3] & 0xFF;
                    int g = f.rgb[k * 3 + 1] & 0xFF;
                    int b = f.rgb[k * 3 + 2] & 0xFF;
                    px[k] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
                Bitmap sub = Bitmap.createBitmap(px, f.width, f.height, Bitmap.Config.ARGB_8888);
                int c = i % cols;
                int r = i / cols;
                android.graphics.Rect dst = new android.graphics.Rect(
                    c * cellW, r * cellH, (c + 1) * cellW, (r + 1) * cellH);
                canvas.drawBitmap(sub, null, dst, null);
                sub.recycle();
                canvas.drawRect(dst, borderP);
                canvas.drawRect(dst.left + 2, dst.top + 2, dst.left + 40, dst.top + 30, badgeBg);
                canvas.drawText("#" + (i + 1), dst.left + 8, dst.top + 24, badgeTxt);
            }

            int[] outPx = new int[totalW * totalH];
            sheet.getPixels(outPx, 0, totalW, 0, 0, totalW, totalH);
            sheet.recycle();
            byte[] outRgb = new byte[totalW * totalH * 3];
            for (int i = 0; i < outPx.length; i++) {
                int c = outPx[i];
                outRgb[i * 3] = (byte) ((c >> 16) & 0xFF);
                outRgb[i * 3 + 1] = (byte) ((c >> 8) & 0xFF);
                outRgb[i * 3 + 2] = (byte) (c & 0xFF);
            }
            return new ScreenFrame(outRgb, totalW, totalH);
        }
    }

    /** 取得目前前景目標 App 包名（自動略過 whyllm 懸浮浮窗與系統狀態列）。 */
    public String getCurrentPackageName() {
        try {
            AccessibilityNodeInfo root = getTargetAppRoot();
            if (root != null && root.getPackageName() != null) {
                return root.getPackageName().toString();
            }
        } catch (Throwable ignored) {
        }
        return "unknown";
    }

    /**
     * 通用畫面文字讀取（零 OCR、耗時 < 2ms）：
     * 直接從前景目標 App 的無障礙樹抽出所有可見貼文／新聞／評論正文，
     * 解決低解析度截圖看不清 Threads / 小紅書 / X 貼文小字的問題，讓 4B 模型能精準總結真實話題！
     */
    public synchronized List<String> dumpVisibleFeedSnippets(int maxSnippets, int maxTotalChars) {
        List<String> out = new ArrayList<>();
        AccessibilityNodeInfo root = getTargetAppRoot();
        if (root == null) return out;
        int[] totalChars = {0};
        collectFeedText(root, out, maxSnippets, maxTotalChars, totalChars);
        return out;
    }

    private void collectFeedText(AccessibilityNodeInfo node, List<String> out,
                                 int maxSnippets, int maxTotalChars, int[] totalChars) {
        if (node == null || out.size() >= maxSnippets || totalChars[0] >= maxTotalChars) return;
        if (!node.isVisibleToUser()) return;

        CharSequence txt = node.getText();
        CharSequence desc = node.getContentDescription();
        String s = (txt != null && txt.length() > 0) ? txt.toString() : (desc != null ? desc.toString() : "");
        s = s.replace("\r", " ").replace("\n", " ").replaceAll("\\s+", " ").trim();
        // 只保留有意義的正文片段（>= 8 字且濾除純數字／時間／社群介面雜訊）
        if (s.length() >= 8
            && !s.matches("^[0-9.,kKmMwW萬万小時分钟分鐘天前秒:：\\s·•]+$")
            && !isUiNoiseSnippet(s)) {
            if (s.length() > 140) s = s.substring(0, 140) + "…";
            if (!out.contains(s)) {
                out.add(s);
                totalChars[0] += s.length();
            }
        }
        int childCount = node.getChildCount();
        for (int i = 0; i < childCount && out.size() < maxSnippets && totalChars[0] < maxTotalChars; i++) {
            collectFeedText(node.getChild(i), out, maxSnippets, maxTotalChars, totalChars);
        }
    }

    private static boolean isUiNoiseSnippet(String s) {
        String low = s.toLowerCase();
        return low.startsWith("查看全部") || low.startsWith("顯示更多") || low.startsWith("翻譯年糕")
            || low.equals("查看翻譯") || low.equals("顯示原文") || low.contains("則回覆")
            || low.contains("個讚") || low.contains("次轉發") || low.contains("個留言");
    }

    /**
     * 通用混合感知：抓取目前前景目標 App 畫面上最具價值的可互動按鈕與歸一化座標 (0~1000)。
     */
    public synchronized String dumpCompactUiHints(int maxItems) {
        AccessibilityNodeInfo root = getTargetAppRoot();
        if (root == null) return "";
        int[] sz = getRealScreenSize();
        int sw = sz[0], sh = sz[1];
        List<String> items = new ArrayList<>();
        collectCompactHints(root, sw, sh, items, maxItems);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(" | ");
            sb.append(items.get(i));
        }
        return sb.toString();
    }

    private void collectCompactHints(AccessibilityNodeInfo node, int sw, int sh, List<String> out, int maxItems) {
        if (node == null || out.size() >= maxItems) return;
        if (!node.isVisibleToUser()) return;

        CharSequence txt = node.getText();
        CharSequence desc = node.getContentDescription();
        String label = (txt != null && txt.length() > 0)
            ? txt.toString().trim()
            : (desc != null ? desc.toString().trim() : "");
        label = label.replace("\n", " ").replace("|", " ").trim();

        boolean interactive = node.isClickable() || node.isLongClickable() || node.isEditable() || node.isCheckable();
        if (interactive && !label.isEmpty() && label.length() <= 16) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (r.width() > 10 && r.height() > 10 && r.right > 0 && r.bottom > 0 && r.left < sw && r.top < sh) {
                int nx = Math.max(0, Math.min(1000, Math.round(r.exactCenterX() * 1000f / sw)));
                int ny = Math.max(0, Math.min(1000, Math.round(r.exactCenterY() * 1000f / sh)));
                String entry = label + "(" + nx + "," + ny + ")";
                if (!out.contains(entry)) {
                    out.add(entry);
                }
            }
        }
        int childCount = node.getChildCount();
        for (int i = 0; i < childCount && out.size() < maxItems; i++) {
            collectCompactHints(node.getChild(i), sw, sh, out, maxItems);
        }
    }

    public volatile int lastScreenshotError = 0;

    /** 使用 Android 11+ takeScreenshot() 直接抓取截圖到記憶體並縮放成 RGB（不寫硬碟、用完立即 recycle）。 */
    public ScreenFrame captureScreenRgb(int maxWidth) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null;
        // 截圖瞬間暫時隱藏浮窗，確保模型看到 100% 純淨目標 App 畫面
        if (hud != null) {
            hud.setTemporarilyHidden(true);
            try { Thread.sleep(70); } catch (InterruptedException ignored) {}
        }
        try {
        for (int attempt = 0; attempt < 2; attempt++) {
            final ScreenFrame[] result = new ScreenFrame[1];
            final int[] errBox = new int[]{0};
            final CountDownLatch latch = new CountDownLatch(1);
            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                    @Override
                    public void onSuccess(ScreenshotResult sr) {
                        Bitmap hw = null;
                        Bitmap soft = null;
                        Bitmap scaled = null;
                        try {
                            hw = Bitmap.wrapHardwareBuffer(sr.getHardwareBuffer(), sr.getColorSpace());
                            if (hw != null) {
                                soft = hw.copy(Bitmap.Config.ARGB_8888, false);
                                int sw = soft.getWidth();
                                int sh = soft.getHeight();
                                int tw = Math.min(sw, maxWidth);
                                int th = Math.max(1, Math.round((float) sh * tw / sw));
                                // 對齊 28 的倍數（Qwen2.5-VL / Qwen3-VL 視覺 patch 最佳倍數）
                                tw = Math.max(28, (tw / 28) * 28);
                                th = Math.max(28, (th / 28) * 28);
                                scaled = Bitmap.createScaledBitmap(soft, tw, th, true);
                                int[] pixels = new int[tw * th];
                                scaled.getPixels(pixels, 0, tw, 0, 0, tw, th);
                                byte[] rgb = new byte[tw * th * 3];
                                for (int i = 0; i < pixels.length; i++) {
                                    int c = pixels[i];
                                    rgb[i * 3] = (byte) ((c >> 16) & 0xFF);
                                    rgb[i * 3 + 1] = (byte) ((c >> 8) & 0xFF);
                                    rgb[i * 3 + 2] = (byte) (c & 0xFF);
                                }
                                result[0] = new ScreenFrame(rgb, tw, th);
                            }
                        } catch (Throwable ignored) {
                        } finally {
                            if (scaled != null && scaled != soft) scaled.recycle();
                            if (soft != null) soft.recycle();
                            if (hw != null) hw.recycle();
                            try { sr.getHardwareBuffer().close(); } catch (Throwable ignored) {}
                            latch.countDown();
                        }
                    }

                    @Override
                    public void onFailure(int errorCode) {
                        errBox[0] = errorCode;
                        latch.countDown();
                    }
                });
                latch.await(4, TimeUnit.SECONDS);
            } catch (Throwable ignored) {
            }
            lastScreenshotError = errBox[0];
            if (result[0] != null) return result[0];
            // Android 11+ 連續截圖冷卻（errorCode=3）自動等 1.1 秒重試
            if (errBox[0] == 3 && attempt == 0) {
                try { Thread.sleep(1100); } catch (InterruptedException ignored) {}
                continue;
            }
            break;
        }
        return null;
        } finally {
            if (hud != null) hud.setTemporarilyHidden(false);
        }
    }

    /** 座標範圍 0~1000 轉實體全螢幕像素並同步等待點擊完成（手勢期間自動開啟浮窗穿透，絕不被小藍貓擋住！）。 */
    public boolean performTapXY(int normX, int normY) {
        int[] sz = getRealScreenSize();
        int w = sz[0], h = sz[1];
        float cx = Math.max(1f, Math.min(w - 1f, normX * w / 1000f));
        float cy = Math.max(1f, Math.min(h - 1f, normY * h / 1000f));
        if (hud != null) {
            hud.setTouchPassthrough(true);
            hud.flashTouchMarker(cx, cy, false);
        }
        try {
            Path p = new Path();
            p.moveTo(cx, cy);
            p.lineTo(cx, Math.min(h - 1f, cy + 0.5f));
            GestureDescription gd = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 60))
                .build();
            return dispatchGestureSync(gd, 800);
        } finally {
            if (hud != null) hud.setTouchPassthrough(false);
        }
    }

    /** 座標範圍 0~1000 精準滑動手勢（手勢期間自動開啟浮窗穿透），同步等待手勢完成。 */
    public boolean performSwipeXY(int normX1, int normY1, int normX2, int normY2, long durationMs) {
        int[] sz = getRealScreenSize();
        int w = sz[0], h = sz[1];
        float x1 = Math.max(1f, Math.min(w - 1f, normX1 * w / 1000f));
        float y1 = Math.max(1f, Math.min(h - 1f, normY1 * h / 1000f));
        float x2 = Math.max(1f, Math.min(w - 1f, normX2 * w / 1000f));
        float y2 = Math.max(1f, Math.min(h - 1f, normY2 * h / 1000f));
        if (hud != null) hud.setTouchPassthrough(true);
        try {
            Path p = new Path();
            p.moveTo(x1, y1);
            p.lineTo(x2, y2);
            long dur = Math.max(80L, Math.min(1200L, durationMs));
            GestureDescription gd = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, dur))
                .build();
            return dispatchGestureSync(gd, dur + 900L);
        } finally {
            if (hud != null) hud.setTouchPassthrough(false);
        }
    }

    /** 座標範圍 0~1000 轉實體全螢幕像素並同步等待長按 1100ms 完成（手勢期間自動開啟浮窗穿透）。 */
    public boolean performLongPressXY(int normX, int normY) {
        int[] sz = getRealScreenSize();
        int w = sz[0], h = sz[1];
        float cx = Math.max(1f, Math.min(w - 1f, normX * w / 1000f));
        float cy = Math.max(1f, Math.min(h - 1f, normY * h / 1000f));
        if (hud != null) {
            hud.setTouchPassthrough(true);
            hud.flashTouchMarker(cx, cy, true);
        }
        try {
            Path p = new Path();
            p.moveTo(cx, cy);
            p.lineTo(cx, Math.min(h - 1f, cy + 0.5f));
            GestureDescription gd = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 1100))
                .build();
            return dispatchGestureSync(gd, 2200);
        } finally {
            if (hud != null) hud.setTouchPassthrough(false);
        }
    }

    /**
     * 精準按鈕點擊（專解 Chrome「要再次下載檔案嗎？ → 再次下載」這類標題與按鈕字詞重疊的彈窗！）：
     *   Pass 1：優先找文字「完全相等」的節點（例如精準命中右下角「再次下載」，絕不誤點標題「要再次下載檔案嗎？」）
     *   Pass 2：找可點擊（clickable / Button）且包含關鍵字的節點
     *   Pass 3：才退回一般子字串比對
     */
    public String clickButtonExactOrContainingAny(String... keywords) {
        if (keywords == null || keywords.length == 0) return null;
        List<AccessibilityNodeInfo> roots = collectNonSelfWindowRoots();
        if (roots.isEmpty()) return null;
        int[] sz = getRealScreenSize();

        // Pass 1: 精準文字相等
        for (AccessibilityNodeInfo root : roots) {
            AccessibilityNodeInfo hit = findNodeByKeywordsMode(root, keywords, 0, 1);
            String res = tapFoundNode(hit, keywords[0], sz);
            if (res != null) return res;
        }
        // Pass 2: 可點擊按鈕包含關鍵字
        for (AccessibilityNodeInfo root : roots) {
            AccessibilityNodeInfo hit = findNodeByKeywordsMode(root, keywords, 0, 2);
            String res = tapFoundNode(hit, keywords[0], sz);
            if (res != null) return res;
        }
        // Pass 3: 一般子字串退路
        for (AccessibilityNodeInfo root : roots) {
            AccessibilityNodeInfo hit = findNodeByKeywordsMode(root, keywords, 0, 0);
            String res = tapFoundNode(hit, keywords[0], sz);
            if (res != null) return res;
        }
        return null;
    }

    /**
     * 檢查目前前景瀏覽器（Chrome）的網址列是否仍在指定網域（例如 "google."）。
     * 若網址列被自動收起無法讀取，回傳 true（避免誤判）；僅在明確讀到外部網址（如 pinterest.com / youtube.com）時回傳 false。
     */
    public boolean isBrowserOnUrlContaining(String domainPart) {
        if (domainPart == null || domainPart.isEmpty()) return true;
        AccessibilityNodeInfo root = getTargetAppRoot();
        if (root == null) return true;
        int[] sz = getRealScreenSize();
        int topBandY = (int) (sz[1] * 0.16f);
        String urlText = findUrlBarText(root, topBandY, 0);
        if (urlText == null || urlText.isEmpty()) return true;
        return urlText.toLowerCase().contains(domainPart.toLowerCase());
    }

    private String findUrlBarText(AccessibilityNodeInfo node, int maxY, int depth) {
        if (node == null || depth > 14) return null;
        String viewId = node.getViewIdResourceName();
        CharSequence t = node.getText();
        String s = (t != null) ? t.toString().trim() : "";
        if (viewId != null && viewId.toLowerCase().contains("url_bar") && !s.isEmpty()) {
            return s;
        }
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        if (r.top >= 0 && r.bottom <= maxY && !s.isEmpty() && s.length() <= 180) {
            String low = s.toLowerCase();
            if (low.contains("http://") || low.contains("https://")
                || (low.contains(".") && !low.contains(" ") && low.length() >= 4)) {
                return s;
            }
        }
        int cnt = node.getChildCount();
        for (int i = 0; i < cnt; i++) {
            String hit = findUrlBarText(node.getChild(i), maxY, depth + 1);
            if (hit != null) return hit;
        }
        return null;
    }

    private List<AccessibilityNodeInfo> collectNonSelfWindowRoots() {
        List<AccessibilityNodeInfo> roots = new ArrayList<>();
        try {
            List<AccessibilityWindowInfo> wins = getWindows();
            if (wins != null) {
                String myPkg = getPackageName();
                for (AccessibilityWindowInfo w : wins) {
                    if (w == null) continue;
                    // 嚴格只掃目標 App 視窗（TYPE_APPLICATION），絕不掃 TYPE_SYSTEM / TYPE_ACCESSIBILITY_OVERLAY，
                    // 徹底杜絕誤點 vivo OriginOS 系統「無障礙快捷按鈕 ✕」把無障礙關掉的災難！
                    if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                    AccessibilityNodeInfo r = w.getRoot();
                    if (r == null) continue;
                    CharSequence pkg = r.getPackageName();
                    String pkgStr = (pkg != null) ? pkg.toString() : "";
                    String pkgLow = pkgStr.toLowerCase();
                    if (pkgStr.isEmpty() || myPkg.equals(pkgStr)
                        || pkgLow.contains("systemui")
                        || pkgLow.contains("accessibility")
                        || pkgLow.contains("inputmethod")
                        || pkgLow.contains("launcher")) {
                        continue;
                    }
                    roots.add(r);
                }
            }
        } catch (Throwable ignored) {}
        if (roots.isEmpty()) {
            AccessibilityNodeInfo r = getTargetAppRoot();
            if (r != null) roots.add(r);
        }
        if (roots.size() > 1) {
            java.util.Collections.reverse(roots);
        }
        return roots;
    }

    private String tapFoundNode(AccessibilityNodeInfo hit, String fallbackLabel, int[] sz) {
        if (hit == null) return null;
        String label = hit.getText() != null && hit.getText().length() > 0
            ? hit.getText().toString().trim()
            : (hit.getContentDescription() != null ? hit.getContentDescription().toString().trim() : fallbackLabel);
        Rect rect = new Rect();
        hit.getBoundsInScreen(rect);
        if (rect.width() > 4 && rect.height() > 4 && rect.centerY() > 0 && rect.centerY() < sz[1]) {
            int nx = Math.max(0, Math.min(1000, Math.round(rect.exactCenterX() * 1000f / sz[0])));
            int ny = Math.max(0, Math.min(1000, Math.round(rect.exactCenterY() * 1000f / sz[1])));
            if (performTapXY(nx, ny)) return label;
        }
        AccessibilityNodeInfo cur = hit;
        for (int up = 0; up < 4 && cur != null; up++) {
            if (cur.isClickable() && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return label;
            }
            cur = cur.getParent();
        }
        return null;
    }

    /** mode: 1=精準相等, 2=可點擊按鈕包含, 0=任意包含 */
    private AccessibilityNodeInfo findNodeByKeywordsMode(AccessibilityNodeInfo node, String[] keywords, int depth, int mode) {
        if (node == null || depth > 18) return null;
        CharSequence t = node.getText();
        CharSequence cd = node.getContentDescription();
        String ts = (t != null) ? t.toString().trim() : "";
        String cds = (cd != null) ? cd.toString().trim() : "";
        String combined = (ts + " " + cds).trim().toLowerCase();
        if (!combined.isEmpty()) {
            if (mode == 1) {
                for (String kw : keywords) {
                    if (kw != null && !kw.isEmpty()
                        && (ts.equalsIgnoreCase(kw) || cds.equalsIgnoreCase(kw))) {
                        return node;
                    }
                }
            } else if (mode == 2) {
                CharSequence cls = node.getClassName();
                boolean isBtn = node.isClickable()
                    || (cls != null && cls.toString().toLowerCase().contains("button"));
                if (isBtn) {
                    for (String kw : keywords) {
                        if (kw != null && !kw.isEmpty() && combined.contains(kw.toLowerCase())) {
                            return node;
                        }
                    }
                }
            } else {
                for (String kw : keywords) {
                    if (kw != null && !kw.isEmpty() && combined.contains(kw.toLowerCase())) {
                        return node;
                    }
                }
            }
        }
        int cnt = node.getChildCount();
        for (int i = 0; i < cnt; i++) {
            AccessibilityNodeInfo found = findNodeByKeywordsMode(node.getChild(i), keywords, depth + 1, mode);
            if (found != null) return found;
        }
        return null;
    }

    /** 掃描目標 App 視窗（含 Chrome 長按彈窗，嚴格排除 systemui 防誤點無障礙按鈕），點擊含關鍵字的真實按鈕。 */
    public String clickNodeContainingAny(String... keywords) {
        if (keywords == null || keywords.length == 0) return null;
        List<AccessibilityNodeInfo> roots = collectNonSelfWindowRoots();
        if (roots.isEmpty()) return null;
        int[] sz = getRealScreenSize();
        for (AccessibilityNodeInfo root : roots) {
            AccessibilityNodeInfo hit = findNodeByKeywords(root, keywords, 0);
            String res = tapFoundNode(hit, keywords[0], sz);
            if (res != null) return res;
        }
        return null;
    }

    private AccessibilityNodeInfo findNodeByKeywords(AccessibilityNodeInfo node, String[] keywords, int depth) {
        if (node == null || depth > 18) return null;
        CharSequence t = node.getText();
        CharSequence cd = node.getContentDescription();
        String combined = ((t != null ? t.toString() : "") + " " + (cd != null ? cd.toString() : "")).trim().toLowerCase();
        if (!combined.isEmpty()) {
            for (String kw : keywords) {
                if (kw != null && !kw.isEmpty() && combined.contains(kw.toLowerCase())) {
                    return node;
                }
            }
        }
        int cnt = node.getChildCount();
        for (int i = 0; i < cnt; i++) {
            AccessibilityNodeInfo found = findNodeByKeywords(node.getChild(i), keywords, depth + 1);
            if (found != null) return found;
        }
        return null;
    }

    /**
     * 以商品卡片為單位（同一容器內將「商品名稱 | 價格 | 銷量/店鋪」合併成單行），
     * 避免標題與價格拆散導致模型張冠李戴！
     * 嚴格過濾不可見節點並限制走訪總數（<=420），徹底解決淘寶／拼多多超大無障礙樹掃描卡頓。
     */
    public List<String> dumpPriceOrientedSnippets() {
        List<String> out = new ArrayList<>();
        AccessibilityNodeInfo root = getTargetAppRoot();
        if (root == null) return out;
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        int[] visited = {0};
        collectCardGroups(root, seen, 0, visited);
        // 若該 App 結構極度扁平沒有明顯卡片群組，退回一般文字節錄補齊
        if (seen.size() < 3) {
            for (String s : dumpVisibleFeedSnippets(24, 4)) {
                if (s != null && s.length() >= 4) seen.add(s);
            }
        }
        out.addAll(seen);
        return out;
    }

    private void collectCardGroups(AccessibilityNodeInfo node, java.util.Set<String> out, int depth, int[] visited) {
        if (node == null || depth > 16 || out.size() >= 36 || visited[0] >= 420) return;
        if (!node.isVisibleToUser()) return;
        visited[0]++;
        int cnt = node.getChildCount();
        // 偵測中小型商品卡片容器（2~10 個子節點，且內部文字總數適中並含價格線索）
        if (cnt >= 2 && cnt <= 10 && depth >= 2) {
            List<String> parts = new ArrayList<>();
            gatherLeafTexts(node, parts, 0, 8);
            if (parts.size() >= 2 && parts.size() <= 8) {
                String joined = String.join(" | ", parts);
                if (joined.length() >= 6 && joined.length() <= 140 && MultiAppComparePlanner.looksLikePriceItem(joined)) {
                    out.add(joined);
                    return; // 已將整張商品卡打包，不再重複拆細
                }
            }
        }
        for (int i = 0; i < cnt && visited[0] < 420 && out.size() < 36; i++) {
            collectCardGroups(node.getChild(i), out, depth + 1, visited);
        }
    }

    private void gatherLeafTexts(AccessibilityNodeInfo node, List<String> out, int depth, int maxParts) {
        if (node == null || depth > 5 || out.size() >= maxParts) return;
        if (!node.isVisibleToUser()) return;
        CharSequence t = node.getText();
        CharSequence cd = node.getContentDescription();
        String s = (t != null && t.length() > 0) ? t.toString().trim()
            : (cd != null && cd.length() > 0 ? cd.toString().trim() : "");
        if (!s.isEmpty() && s.length() <= 60 && !out.contains(s)) {
            out.add(s);
        }
        int cnt = node.getChildCount();
        for (int i = 0; i < cnt && out.size() < maxParts; i++) {
            gatherLeafTexts(node.getChild(i), out, depth + 1, maxParts);
        }
    }

    /**
     * 智慧關閉淘寶／拼多多／京東等 App 的開屏與大促彈窗廣告（僅掃目標 App 視窗，絕不碰 systemui 無障礙按鈕！）：
     *   1) 優先比對文字／描述（跳過、關閉、close、×、✕、以後再說、暫不、殘忍拒絕等）；
     *   2) 再掃描無文字的圓形 ✕ 關閉圖示（viewId 含 close/dismiss/cancel，或位於螢幕中下方彈窗正下方的方形小圖示）。
     */
    public boolean dismissCommonSplashOrPopup() {
        String hit = clickButtonExactOrContainingAny(
            "跳過", "跳过", "關閉", "关闭", "close", "×", "✕", "✖",
            "以後再說", "以后再说", "下次再說", "下次再说", "暫不", "暂不",
            "不用了", "我知道了", "殘忍拒絕", "残忍拒绝", "放棄", "放弃"
        );
        if (hit != null) return true;

        // 掃描無文字標籤的 ✕ 關閉按鈕（例如淘寶「年尾大放價」彈窗正下方的圓形 ✕，只掃目標 App！）
        List<AccessibilityNodeInfo> roots = collectNonSelfWindowRoots();
        if (roots.isEmpty()) return false;
        int[] sz = getRealScreenSize();
        for (AccessibilityNodeInfo root : roots) {
            AccessibilityNodeInfo[] closeIcon = new AccessibilityNodeInfo[1];
            findModalCloseIcon(root, sz[0], sz[1], 0, new int[]{0}, closeIcon);
            if (closeIcon[0] != null) {
                if (tapFoundNode(closeIcon[0], "關閉廣告", sz) != null) return true;
            }
        }
        return false;
    }

    private void findModalCloseIcon(
        AccessibilityNodeInfo node, int screenW, int screenH,
        int depth, int[] visited, AccessibilityNodeInfo[] out
    ) {
        if (node == null || depth > 20 || visited[0] >= 420 || out[0] != null) return;
        if (!node.isVisibleToUser()) return;
        visited[0]++;

        Rect r = new Rect();
        node.getBoundsInScreen(r);
        int w = r.width(), h = r.height();
        if (w >= 36 && w <= 190 && h >= 36 && h <= 190) {
            float ratio = (float) w / Math.max(1, h);
            if (ratio >= 0.65f && ratio <= 1.55f) {
                String vid = node.getViewIdResourceName() != null ? node.getViewIdResourceName().toLowerCase() : "";
                boolean idLooksClose = vid.contains("close") || vid.contains("dismiss") || vid.contains("cancel");
                boolean posIsModalBottomCenterX = (r.centerX() >= screenW * 0.40f && r.centerX() <= screenW * 0.60f
                    && r.centerY() >= screenH * 0.66f && r.centerY() <= screenH * 0.85f);
                if (idLooksClose || (node.isClickable() && posIsModalBottomCenterX)) {
                    out[0] = node;
                    return;
                }
            }
        }
        int cnt = node.getChildCount();
        for (int i = 0; i < cnt && visited[0] < 420 && out[0] == null; i++) {
            findModalCloseIcon(node.getChild(i), screenW, screenH, depth + 1, visited, out);
        }
    }

    private static final String[] MAIN_TAB_MARKERS = {
        "首頁", "首页", "主頁", "主页", "消息", "我的", "個人中心", "个人中心",
        "分類", "分类", "聊天", "多多視頻", "多多视频", "home", "profile"
    };

    private static final String[] HOME_TAB_LABELS = {
        "首頁", "首页", "主頁", "主页", "淘寶", "淘宝", "淘", "home", "推薦", "推荐"
    };

    /**
     * 確保目標 App 回到「真正的首頁頂部」（解決背景恢復時停在商品詳情頁、購物車、消息、我的、直播間或舊搜尋頁的問題）：
     *   1) 若目前不在主框架（底部沒有主分頁列，例如在商品頁／舊搜尋頁／直播間），自動連續按返回鍵退回主框架（最多 4 次，絕不退出 App）；
     *   2) 點擊左下角「首頁 / 首页 / 淘 / Home」主分頁切回主頁；
     *   3) 若主頁原本往下滑過導致頂部搜尋欄被收起，補點一次首頁鍵自動滾回最頂端，讓主搜尋欄 100% 露出！
     * 回傳 false 僅代表途中意外退出了目標 App（呼叫端可順手拉回）。
     */
    public boolean ensureOnAppHomeTab(String expectedPkg) {
        if (expectedPkg == null || expectedPkg.isEmpty()) return true;
        int[] sz = getRealScreenSize();
        int bottomStartY = (int) (sz[1] * 0.86f);

        // 1. 先從深層子頁（商品詳情／店鋪頁／舊搜尋結果／直播間）按返回鍵退回有底部主分頁列的畫面
        for (int b = 0; b < 4; b++) {
            if (!expectedPkg.equals(getCurrentPackageName())) return false;
            if (hasMainBottomTabBar(bottomStartY)) break;
            // 若在子頁剛好有彈窗擋路先關掉
            dismissCommonSplashOrPopup();
            performBack();
            try { Thread.sleep(680); } catch (InterruptedException ignored) {}
        }
        if (!expectedPkg.equals(getCurrentPackageName())) return false;

        // 2. 點擊底部左下角「首頁」分頁（若本來在購物車／消息／我的／分類，會立刻切回首頁）
        boolean tappedHome = tapBottomLeftHomeTab(sz[0], bottomStartY);
        if (tappedHome) {
            try { Thread.sleep(750); } catch (InterruptedException ignored) {}
        }

        // 3. 檢查頂部搜尋欄是否已露出；若首頁原本往下滑過而隱藏了搜尋欄，再輕點一次左下角首頁鍵自動滾回最頂部！
        AccessibilityNodeInfo root = getTargetAppRoot();
        if (root != null) {
            AccessibilityNodeInfo[] box = new AccessibilityNodeInfo[1];
            int[] score = {0};
            findBestTopSearchNode(root, sz[0], (int) (sz[1] * 0.03f), (int) (sz[1] * 0.28f), 0, new int[]{0}, box, score);
            if (box[0] == null && hasMainBottomTabBar(bottomStartY)) {
                tapBottomLeftHomeTab(sz[0], bottomStartY);
                try { Thread.sleep(650); } catch (InterruptedException ignored) {}
            }
        }
        return expectedPkg.equals(getCurrentPackageName());
    }

    private boolean hasMainBottomTabBar(int bottomStartY) {
        AccessibilityNodeInfo root = getTargetAppRoot();
        if (root == null) return false;
        int[] hits = {0};
        int[] visited = {0};
        scanBottomTabMarkers(root, bottomStartY, 0, visited, hits);
        return hits[0] >= 2;
    }

    private void scanBottomTabMarkers(AccessibilityNodeInfo node, int minY, int depth, int[] visited, int[] hits) {
        if (node == null || depth > 18 || visited[0] >= 420 || hits[0] >= 2) return;
        if (!node.isVisibleToUser()) return;
        visited[0]++;
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        if (r.top >= minY && r.height() > 10) {
            CharSequence t = node.getText();
            CharSequence cd = node.getContentDescription();
            String combined = ((t != null ? t.toString() : "") + " " + (cd != null ? cd.toString() : "")).trim().toLowerCase();
            if (!combined.isEmpty() && combined.length() <= 14) {
                for (String m : MAIN_TAB_MARKERS) {
                    if (combined.contains(m)) {
                        hits[0]++;
                        break;
                    }
                }
            }
        }
        int cnt = node.getChildCount();
        for (int i = 0; i < cnt && visited[0] < 420 && hits[0] < 2; i++) {
            scanBottomTabMarkers(node.getChild(i), minY, depth + 1, visited, hits);
        }
    }

    private boolean tapBottomLeftHomeTab(int screenW, int bottomStartY) {
        AccessibilityNodeInfo root = getTargetAppRoot();
        int[] sz = getRealScreenSize();
        if (root != null) {
            int maxLeftX = (int) (screenW * 0.36f);
            AccessibilityNodeInfo[] found = new AccessibilityNodeInfo[1];
            findHomeTabNode(root, maxLeftX, bottomStartY, 0, new int[]{0}, found);
            if (found[0] != null) {
                Rect r = new Rect();
                found[0].getBoundsInScreen(r);
                if (r.width() > 12 && r.height() > 12) {
                    int nx = Math.max(20, Math.min(350, Math.round(r.exactCenterX() * 1000f / sz[0])));
                    int ny = Math.max(880, Math.min(985, Math.round(r.exactCenterY() * 1000f / sz[1])));
                    return performTapXY(nx, ny);
                }
            }
        }
        // 淘寶等首頁圖示為純橘色「淘」圖案無文字標籤時，直接點底部主分頁最左格 (100, 950)
        if (hasMainBottomTabBar(bottomStartY)) {
            return performTapXY(100, 950);
        }
        return false;
    }

    private void findHomeTabNode(AccessibilityNodeInfo node, int maxX, int minY, int depth, int[] visited, AccessibilityNodeInfo[] out) {
        if (node == null || depth > 18 || visited[0] >= 420 || out[0] != null) return;
        if (!node.isVisibleToUser()) return;
        visited[0]++;
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        if (r.top >= minY && r.centerX() <= maxX && r.width() > 12 && r.height() > 12) {
            CharSequence t = node.getText();
            CharSequence cd = node.getContentDescription();
            String ts = (t != null) ? t.toString().trim().toLowerCase() : "";
            String cds = (cd != null) ? cd.toString().trim().toLowerCase() : "";
            for (String kw : HOME_TAB_LABELS) {
                if (ts.equals(kw) || cds.equals(kw) || cds.contains(kw)) {
                    out[0] = node;
                    return;
                }
            }
        }
        int cnt = node.getChildCount();
        for (int i = 0; i < cnt && visited[0] < 420 && out[0] == null; i++) {
            findHomeTabNode(node.getChild(i), maxX, minY, depth + 1, visited, out);
        }
    }

    /**
     * 通用電商／全 App 無障礙快搜（支援淘寶、拼多多、京東、小紅書、蝦皮、美團等）：
     *   1) 先關掉可能擋路的開屏／紅包彈窗；
     *   2) 三層定位頂部搜尋框（viewId 含 search → 文字/描述含搜索 → 幾何寬橫條搜尋欄）；
     *   3) 點開搜尋頁後深度掃描（depth<=24）找 EditText 填入關鍵字；
     *   4) 精準點擊「搜索 / 搜尋 / Search」按鈕（絕不誤點「歷史搜索 / 搜索發現」），並備援 IME Enter。
     */
    public boolean tryAutoSearchInCurrentApp(String keyword) {
        if (keyword == null || keyword.trim().isEmpty()) return false;
        int[] sz = getRealScreenSize();
        int minTopY = (int) (sz[1] * 0.03f);
        int topLimitY = (int) (sz[1] * 0.28f);

        String startPkg = getCurrentPackageName();
        for (int attempt = 0; attempt < 3; attempt++) {
            AccessibilityNodeInfo root = getTargetAppRoot();
            if (root == null) return false;

            // 先檢查畫面上是否已經在搜尋輸入頁（直接有可見 EditText）
            AccessibilityNodeInfo edit = findFirstEditable(root, 0, new int[]{0});
            if (edit == null) {
                // 沒看到 EditText：先找頂部搜尋入口並點擊展開搜尋頁
                AccessibilityNodeInfo[] bestBox = new AccessibilityNodeInfo[1];
                int[] bestScore = {0};
                findBestTopSearchNode(root, sz[0], minTopY, topLimitY, 0, new int[]{0}, bestBox, bestScore);

                int tapX = -1, tapY = -1;
                if (bestBox[0] != null) {
                    Rect r = new Rect();
                    bestBox[0].getBoundsInScreen(r);
                    if (r.width() >= 24 && r.height() >= 18) {
                        tapX = Math.max(20, Math.min(980, Math.round(r.exactCenterX() * 1000f / sz[0])));
                        tapY = Math.max(20, Math.min(980, Math.round(r.exactCenterY() * 1000f / sz[1])));
                    }
                }
                if (tapX < 0) {
                    // 找不到搜尋欄（可能被全螢幕大促彈窗蓋住）：先關廣告，再試 Back 關閉彈窗！
                    if (attempt < 2) {
                        if (!dismissCommonSplashOrPopup()) {
                            performBack();
                        }
                        try { Thread.sleep(650); } catch (InterruptedException ignored) {}
                        if (startPkg != null && !startPkg.equals(getCurrentPackageName())) return false;
                        continue;
                    }
                    return false;
                }

                if (!performTapXY(tapX, tapY)) return false;
                try { Thread.sleep(1050); } catch (InterruptedException ignored) {}

                AccessibilityNodeInfo root2 = getTargetAppRoot();
                if (root2 == null) return false;
                edit = root2.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                if (edit == null || !edit.isEditable()) {
                    edit = findFirstEditable(root2, 0, new int[]{0});
                }
                if (edit == null) {
                    // 點了搜尋欄卻沒彈出輸入框 ＝ 被「年尾大放價 / 紅包」半透明遮罩廣告攔截了！
                    // 優先點廣告 ✕，若沒抓到就直接按一次 Back 關閉遮罩彈窗再立刻重試！
                    if (attempt < 2) {
                        boolean closedAd = dismissCommonSplashOrPopup();
                        if (!closedAd) {
                            performBack();
                        }
                        try { Thread.sleep(650); } catch (InterruptedException ignored) {}
                        if (startPkg != null && !startPkg.equals(getCurrentPackageName())) return false;
                        continue;
                    }
                    return false;
                }
            }

            // 聚焦並寫入商品關鍵字
            Rect er = new Rect();
            edit.getBoundsInScreen(er);
            if (er.width() > 20 && er.height() > 16) {
                int enx = Math.max(20, Math.min(980, Math.round(er.exactCenterX() * 1000f / sz[0])));
                int eny = Math.max(20, Math.min(980, Math.round(er.exactCenterY() * 1000f / sz[1])));
                performTapXY(enx, eny);
                try { Thread.sleep(220); } catch (InterruptedException ignored) {}
            }

            boolean typed = false;
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, keyword);
            if (edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                typed = true;
            }
            if (!typed) {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("whyllm_cmp_q", keyword));
                    typed = edit.performAction(AccessibilityNodeInfo.ACTION_PASTE);
                }
            }
            if (!typed) return false;
            try { Thread.sleep(500); } catch (InterruptedException ignored) {}

            // 精準點擊「搜索 / 搜尋 / Search」按鈕（用 Exact 優先，避免點到「歷史搜索 / 搜索發現」！）
            String clickedSearch = clickButtonExactOrContainingAny("搜索", "搜尋", "Search", "找寶貝", "找商品");
            if (clickedSearch == null && Build.VERSION.SDK_INT >= 30) {
                edit.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
            }
            return true;
        }
        return false;
    }

    private void findBestTopSearchNode(
        AccessibilityNodeInfo node, int screenW, int minY, int maxY,
        int depth, int[] visited, AccessibilityNodeInfo[] bestOut, int[] bestScoreOut
    ) {
        if (node == null || depth > 22 || visited[0] >= 500) return;
        if (!node.isVisibleToUser()) return;
        visited[0]++;

        Rect r = new Rect();
        node.getBoundsInScreen(r);
        if (r.top >= minY && r.bottom <= maxY && r.width() > 40 && r.height() > 22) {
            String vid = node.getViewIdResourceName() != null ? node.getViewIdResourceName().toLowerCase() : "";
            CharSequence t = node.getText();
            CharSequence cd = node.getContentDescription();
            String combined = ((t != null ? t.toString() : "") + " " + (cd != null ? cd.toString() : "")).toLowerCase();

            int score = 0;
            if (node.isEditable()) {
                score = 100;
            } else if (vid.contains("search") && !vid.contains("camera") && !vid.contains("scan") && !vid.contains("voice")) {
                score = (r.width() >= screenW * 0.35f) ? 92 : 76;
            } else if ((combined.contains("搜索") || combined.contains("搜尋") || combined.contains("search")
                || combined.contains("搜商品") || combined.contains("找寶貝") || combined.contains("大家都在搜")
                || combined.contains("搜一搜") || combined.contains("拍立淘"))
                && !combined.contains("歷史") && !combined.contains("历史")
                && !combined.contains("店內") && !combined.contains("店内") && !combined.contains("本店")
                && !combined.contains("掃一掃") && !combined.contains("扫一扫")) {
                score = (r.width() >= screenW * 0.35f) ? 85 : 68;
            } else if (node.isClickable()
                && r.width() >= screenW * 0.42f && r.width() <= screenW * 0.92f
                && r.height() >= 48 && r.height() <= 190
                && r.centerY() <= maxY * 0.82f) {
                // 淘寶／拼多多首頁搜尋條常只顯示隨機推薦詞（無「搜索」字樣），依頂部寬膠囊幾何特徵精準命中！
                score = 62;
            }

            if (score > bestScoreOut[0]) {
                bestScoreOut[0] = score;
                bestOut[0] = node;
            }
        }

        int cnt = node.getChildCount();
        for (int i = 0; i < cnt && visited[0] < 500; i++) {
            findBestTopSearchNode(node.getChild(i), screenW, minY, maxY, depth + 1, visited, bestOut, bestScoreOut);
        }
    }

    private AccessibilityNodeInfo findFirstEditable(AccessibilityNodeInfo node, int depth, int[] visited) {
        if (node == null || depth > 24 || visited[0] >= 500) return null;
        if (!node.isVisibleToUser()) return null;
        visited[0]++;
        if (node.isEditable()) return node;
        int cnt = node.getChildCount();
        for (int i = 0; i < cnt && visited[0] < 500; i++) {
            AccessibilityNodeInfo hit = findFirstEditable(node.getChild(i), depth + 1, visited);
            if (hit != null) return hit;
        }
        return null;
    }

    /**
     * 精準點擊目前彈出鍵盤（TYPE_INPUT_METHOD 視窗）右下角的真實 Enter / 換行 / 送出鍵！
     * 徹底解決 Termux Bracketed Paste 貼上文字後不會自動執行、以及模型猜錯鍵盤 Enter 座標的問題。
     */
    public boolean tapKeyboardEnterKey() {
        // 若 Shizuku 已授權，直接發送系統原生硬體 KEYCODE_ENTER (66)，0 延遲 100% 生效！
        if (ShizukuBridge.isReady()) {
            ShizukuBridge.ExecResult r = ShizukuBridge.execShell("input keyevent 66", 3000);
            if (r.ok) return true;
        }

        int[] sz = getRealScreenSize();
        try {
            List<AccessibilityWindowInfo> wins = getWindows();
            if (wins != null) {
                for (AccessibilityWindowInfo w : wins) {
                    if (w == null || w.getType() != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue;
                    AccessibilityNodeInfo imeRoot = w.getRoot();
                    if (imeRoot == null) continue;

                    // 1. 優先按鍵盤按鍵標籤找 Enter / 換行 / 回車 / 送出 / 搜索
                    AccessibilityNodeInfo[] exactKey = new AccessibilityNodeInfo[1];
                    Rect[] bottomRightFallback = new Rect[1];
                    int[] bestCornerScore = {-1};
                    scanImeEnterKey(imeRoot, sz[0], sz[1], 0, new int[]{0}, exactKey, bottomRightFallback, bestCornerScore);

                    Rect targetRect = null;
                    if (exactKey[0] != null) {
                        targetRect = new Rect();
                        exactKey[0].getBoundsInScreen(targetRect);
                    } else if (bottomRightFallback[0] != null) {
                        targetRect = bottomRightFallback[0];
                    }
                    if (targetRect != null && targetRect.width() > 20 && targetRect.height() > 20) {
                        int nx = Math.max(40, Math.min(970, Math.round(targetRect.exactCenterX() * 1000f / sz[0])));
                        int ny = Math.max(500, Math.min(970, Math.round(targetRect.exactCenterY() * 1000f / sz[1])));
                        return performTapXY(nx, ny);
                    }
                    // 2. 若該輸入法不公開內部子節點，使用 IME 視窗本身矩形右下角（避開最底層 🌐 / ⌄ 收鍵盤列，對準藍色「搜索 / ↵」鍵！）
                    Rect imeBounds = new Rect();
                    w.getBoundsInScreen(imeBounds);
                    if (imeBounds.width() > 200 && imeBounds.height() > 150) {
                        float cx = imeBounds.right - imeBounds.width() * 0.10f;
                        float cy = imeBounds.bottom - imeBounds.height() * 0.22f;
                        int nx = Math.max(50, Math.min(960, Math.round(cx * 1000f / sz[0])));
                        int ny = Math.max(500, Math.min(935, Math.round(cy * 1000f / sz[1])));
                        return performTapXY(nx, ny);
                    }
                }
            }
        } catch (Throwable ignored) {}

        // 3. 最後備援：點標準中文鍵盤「搜索 / ↵」鍵位置（避開 y=950 底部收鍵盤列）
        return performTapXY(895, 905);
    }

    private void scanImeEnterKey(
        AccessibilityNodeInfo node, int screenW, int screenH,
        int depth, int[] visited,
        AccessibilityNodeInfo[] exactOut, Rect[] cornerRectOut, int[] bestCornerScore
    ) {
        if (node == null || depth > 14 || visited[0] >= 260) return;
        visited[0]++;
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        if (r.width() > 24 && r.height() > 24 && r.width() < screenW * 0.45f && r.top >= screenH * 0.55f) {
            CharSequence t = node.getText();
            CharSequence cd = node.getContentDescription();
            String combined = ((t != null ? t.toString() : "") + " " + (cd != null ? cd.toString() : "")).trim().toLowerCase();
            if (exactOut[0] == null && (combined.contains("enter") || combined.contains("return")
                || combined.contains("搜索") || combined.contains("搜尋") || combined.contains("search")
                || combined.contains("換行") || combined.contains("换行")
                || combined.contains("回車") || combined.contains("回车")
                || combined.contains("確定") || combined.contains("确定") || combined.contains("完成") || combined.contains("done")
                || combined.contains("前往") || combined.contains("送出") || combined.contains("发送"))) {
                exactOut[0] = node;
            }
            // 同時記錄最靠右下角的按鍵（排除 y>93.5% 的底部 🌐 / ⌄ 收鍵盤條！）
            if (r.centerX() >= screenW * 0.78f && r.centerY() >= screenH * 0.75f && r.bottom <= screenH * 0.935f) {
                int sc = r.centerX() + r.centerY();
                if (sc > bestCornerScore[0]) {
                    bestCornerScore[0] = sc;
                    cornerRectOut[0] = new Rect(r);
                }
            }
        }
        int cnt = node.getChildCount();
        for (int i = 0; i < cnt && visited[0] < 260; i++) {
            scanImeEnterKey(node.getChild(i), screenW, screenH, depth + 1, visited, exactOut, cornerRectOut, bestCornerScore);
        }
    }

    /**
     * 四段通殺文字輸入（完美支援原生 EditText、系統設定搜尋框、以及 閑魚 / Flutter / WebView 自繪輸入框！）：
     *   1) 點擊座標聚焦並叫出鍵盤；
     *   2) 若已連 Shizuku：主執行緒寫剪貼簿 ＋ 硬體 KEYCODE_PASTE (279)，通殺全機 100% App；
     *   3) 原生無障礙定位 EditText → ACTION_SET_TEXT（並驗證文字真的寫進去，防 Flutter 假回傳 true）→ ACTION_PASTE；
     *   4) 【通殺絕招】寫入剪貼簿後，自動點擊鍵盤頂部工具列彈出的藍色「剪貼簿建議氣泡」（例如 `[📋] iPhone 17 Air`），
     *      直接透過輸入法本身把完整中英文寫進 Flutter / 閑魚 / 系統設定！
     *   5) 最後備援：長按輸入框點系統「貼上 / Paste」。
     */
    public boolean performInputXY(int normX, int normY, String text) {
        if (text == null || text.isEmpty()) return false;
        if (!performTapXY(normX, normY)) return false;
        try { Thread.sleep(420); } catch (InterruptedException ignored) {}

        // Tier 1: Shizuku 原生硬體貼上（支援中英文與全部 Flutter/自繪輸入框）
        if (ShizukuBridge.isReady() && copyTextOnMainThread(text)) {
            ShizukuBridge.ExecResult r = ShizukuBridge.execShell("input keyevent 279", 3000);
            if (r.ok) return true;
        }

        int[] sz = getRealScreenSize();
        int px = Math.round(normX * sz[0] / 1000f);
        int py = Math.round(normY * sz[1] / 1000f);

        // Tier 2: 原生 EditText ACTION_SET_TEXT + 寫入驗證 + ACTION_PASTE
        AccessibilityNodeInfo targetEdit = findTargetEditableAcrossWindows(px, py);
        if (targetEdit != null) {
            try { targetEdit.performAction(AccessibilityNodeInfo.ACTION_FOCUS); } catch (Throwable ignored) {}
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            if (targetEdit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                try { Thread.sleep(150); } catch (InterruptedException ignored) {}
                // 驗證文字真的出現在輸入框內（Flutter / 自訂框常靜默吞掉 SET_TEXT 卻回傳 true！）
                try { targetEdit.refresh(); } catch (Throwable ignored) {}
                CharSequence curTxt = targetEdit.getText();
                if (curTxt != null && curTxt.toString().contains(text.substring(0, Math.min(3, text.length())))) {
                    return true;
                }
            }
            if (copyTextOnMainThread(text) && targetEdit.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                try { Thread.sleep(150); } catch (InterruptedException ignored) {}
                try { targetEdit.refresh(); } catch (Throwable ignored) {}
                CharSequence curTxt = targetEdit.getText();
                if (curTxt != null && curTxt.toString().contains(text.substring(0, Math.min(3, text.length())))) {
                    return true;
                }
            }
        }

        // Tier 3: 通殺 Flutter / 閑魚 / 系統設定！寫入剪貼簿 → 點擊輸入法頂部工具列出現的藍色剪貼簿貼上晶片！
        if (copyTextOnMainThread(text)) {
            try { Thread.sleep(480); } catch (InterruptedException ignored) {}
            if (tapImeClipboardSuggestion(text)) {
                return true;
            }
            // Tier 4: 長按輸入框本身彈出「貼上 / Paste」
            performLongPressXY(normX, normY);
            try { Thread.sleep(550); } catch (InterruptedException ignored) {}
            String pasted = clickButtonExactOrContainingAny("貼上", "粘贴", "粘貼", "Paste", "PASTE");
            if (pasted != null) return true;
        }
        return false;
    }

    /**
     * 點擊輸入法（vivo/搜狗/百度/Gboard）頂部工具列彈出的「剪貼簿一鍵貼上晶片」（例如 `[📋] iPhone 17 Air`）。
     * 因為是輸入法本身直接 Commit 文字，100% 通殺 Flutter（閑魚）、系統設定與任何自繪輸入框！
     */
    public boolean tapImeClipboardSuggestion(String copiedText) {
        if (copiedText == null || copiedText.trim().isEmpty()) return false;
        String needle = copiedText.trim().toLowerCase();
        String shortNeedle = needle.length() > 6 ? needle.substring(0, 6) : needle;
        int[] sz = getRealScreenSize();

        try {
            List<AccessibilityWindowInfo> wins = getWindows();
            if (wins != null) {
                for (AccessibilityWindowInfo w : wins) {
                    if (w == null || w.getType() != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue;
                    Rect imeBounds = new Rect();
                    w.getBoundsInScreen(imeBounds);
                    if (imeBounds.width() < 200 || imeBounds.height() < 150) continue;

                    AccessibilityNodeInfo imeRoot = w.getRoot();
                    if (imeRoot != null) {
                        AccessibilityNodeInfo[] hit = new AccessibilityNodeInfo[1];
                        int topBandMaxY = imeBounds.top + Math.round(imeBounds.height() * 0.24f);
                        findImeClipChip(imeRoot, needle, shortNeedle, topBandMaxY, 0, new int[]{0}, hit);
                        if (hit[0] != null) {
                            Rect r = new Rect();
                            hit[0].getBoundsInScreen(r);
                            if (r.width() > 20 && r.height() > 16) {
                                int nx = Math.max(40, Math.min(820, Math.round(r.exactCenterX() * 1000f / sz[0])));
                                int ny = Math.max(400, Math.min(850, Math.round(r.exactCenterY() * 1000f / sz[1])));
                                return performTapXY(nx, ny);
                            }
                        }
                    }

                    // 備援幾何定位：vivo / 搜狗 / 百度 / Gboard 剪貼簿晶片一律位在鍵盤頂欄中左處（top + 7.5% 高度, x=36% 寬度）
                    float cx = imeBounds.left + imeBounds.width() * 0.36f;
                    float cy = imeBounds.top + imeBounds.height() * 0.085f;
                    int nx = Math.max(120, Math.min(720, Math.round(cx * 1000f / sz[0])));
                    int ny = Math.max(450, Math.min(800, Math.round(cy * 1000f / sz[1])));
                    return performTapXY(nx, ny);
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private void findImeClipChip(
        AccessibilityNodeInfo node, String needle, String shortNeedle, int maxY,
        int depth, int[] visited, AccessibilityNodeInfo[] out
    ) {
        if (node == null || depth > 14 || visited[0] >= 240 || out[0] != null) return;
        visited[0]++;
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        if (r.bottom <= maxY + 30 && r.width() > 24 && r.height() > 16) {
            CharSequence t = node.getText();
            CharSequence cd = node.getContentDescription();
            String combined = ((t != null ? t.toString() : "") + " " + (cd != null ? cd.toString() : "")).trim().toLowerCase();
            if (!combined.isEmpty() && (combined.contains(needle) || combined.contains(shortNeedle))) {
                out[0] = node;
                return;
            }
        }
        int cnt = node.getChildCount();
        for (int i = 0; i < cnt && visited[0] < 240 && out[0] == null; i++) {
            findImeClipChip(node.getChild(i), needle, shortNeedle, maxY, depth + 1, visited, out);
        }
    }

    /** 觸發目前聚焦輸入框的原生 IME Enter（不誤點搜尋框旁的 ✕ 清除鍵），無效時才點擊已展開的鍵盤 Enter 鍵。 */
    public boolean submitFocusedInputOrKeyboardEnter() {
        List<AccessibilityNodeInfo> roots = collectNonSelfWindowRoots();
        if (Build.VERSION.SDK_INT >= 30) {
            for (AccessibilityNodeInfo root : roots) {
                AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                if (f == null || !f.isEditable()) {
                    f = findFirstEditable(root, 0, new int[]{0});
                }
                if (f != null && f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId())) {
                    return true;
                }
            }
        }
        // 僅在真的有鍵盤視窗展開時才點鍵盤右下角 Enter（避免鍵盤未開時誤點到底部 ✕ 清除按鈕！）
        if (isImeKeyboardVisible()) {
            return tapKeyboardEnterKey();
        }
        return false;
    }

    public boolean isImeKeyboardVisible() {
        try {
            List<AccessibilityWindowInfo> wins = getWindows();
            if (wins != null) {
                for (AccessibilityWindowInfo w : wins) {
                    if (w != null && w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                        Rect r = new Rect();
                        w.getBoundsInScreen(r);
                        if (r.height() > 120) return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private AccessibilityNodeInfo findTargetEditableAcrossWindows(int px, int py) {
        List<AccessibilityNodeInfo> roots = collectNonSelfWindowRoots();
        // Pass 1: 已取得輸入焦點的可編輯節點
        for (AccessibilityNodeInfo root : roots) {
            AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (f != null && f.isEditable() && f.isVisibleToUser()) return f;
        }
        // Pass 2: 座標命中的可見 EditText（或距離點擊點最近者）
        AccessibilityNodeInfo[] best = new AccessibilityNodeInfo[1];
        long[] bestDist = {Long.MAX_VALUE};
        for (AccessibilityNodeInfo root : roots) {
            findNearestEditable(root, px, py, 0, new int[]{0}, best, bestDist);
        }
        if (best[0] != null) return best[0];
        // Pass 3: 任一可見 EditText
        for (AccessibilityNodeInfo root : roots) {
            AccessibilityNodeInfo first = findFirstEditable(root, 0, new int[]{0});
            if (first != null) return first;
        }
        return null;
    }

    private void findNearestEditable(
        AccessibilityNodeInfo node, int px, int py, int depth, int[] visited,
        AccessibilityNodeInfo[] bestOut, long[] bestDistOut
    ) {
        if (node == null || depth > 22 || visited[0] >= 420) return;
        if (!node.isVisibleToUser()) return;
        visited[0]++;
        if (node.isEditable()) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (r.contains(px, py)) {
                bestOut[0] = node;
                bestDistOut[0] = 0;
                return;
            }
            long dx = r.centerX() - px;
            long dy = r.centerY() - py;
            long d2 = dx * dx + dy * dy;
            if (d2 < bestDistOut[0]) {
                bestDistOut[0] = d2;
                bestOut[0] = node;
            }
        }
        int cnt = node.getChildCount();
        for (int i = 0; i < cnt && visited[0] < 420 && bestDistOut[0] > 0; i++) {
            findNearestEditable(node.getChild(i), px, py, depth + 1, visited, bestOut, bestDistOut);
        }
    }

    private boolean copyTextOnMainThread(String text) {
        final boolean[] ok = {false};
        final CountDownLatch latch = new CountDownLatch(1);
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("whyllm_vlm_in", text));
                    ok[0] = true;
                }
            } catch (Throwable ignored) {
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(800, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
        return ok[0];
    }
}
