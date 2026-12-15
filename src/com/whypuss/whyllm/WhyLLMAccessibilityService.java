package com.whypuss.whyllm;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Bundle;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;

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
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 按需透過 dumpScreenTree() 主動讀取，平常零耗電
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(Intent intent) {
        instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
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

    public boolean performScroll(String dir) {
        int w = getResources().getDisplayMetrics().widthPixels;
        int h = getResources().getDisplayMetrics().heightPixels;
        float x1 = w * 0.5f, y1 = h * 0.72f, x2 = w * 0.5f, y2 = h * 0.28f;
        if ("up".equalsIgnoreCase(dir)) { y1 = h * 0.28f; y2 = h * 0.72f; }
        else if ("left".equalsIgnoreCase(dir)) { x1 = w * 0.80f; x2 = w * 0.20f; y1 = y2 = h * 0.5f; }
        else if ("right".equalsIgnoreCase(dir)) { x1 = w * 0.20f; x2 = w * 0.80f; y1 = y2 = h * 0.5f; }

        Path p = new Path();
        p.moveTo(x1, y1);
        p.lineTo(x2, y2);
        GestureDescription gd = new GestureDescription.Builder()
            .addStroke(new GestureDescription.StrokeDescription(p, 0, 280))
            .build();
        return dispatchGesture(gd, null, null);
    }

    public boolean performBack() {
        return performGlobalAction(GLOBAL_ACTION_BACK);
    }

    public boolean performHome() {
        return performGlobalAction(GLOBAL_ACTION_HOME);
    }
}
