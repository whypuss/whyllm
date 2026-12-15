package com.whypuss.whyllm;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 1:1 仿 PocketPal AI 的極簡 SafeTensors Android App：
 *   - 主畫面「聊天」：頂部 ≡ / 聊天+模型名 / 新對話 / ⋮；中間純白對話區；底部圓角輸入欄 + 紙飛機發送鍵
 *   - 左側滑出抽屜（≡）：聊天、模型、分隔線、今天（歷史對話列表）
 *   - 右上角選單（⋮）：模型 >、清空對話
 *   - 「模型」管理頁：列出所有已匯入的 .safetensors，每張卡片提供「載入/卸載」與「刪除」按鈕，右下角「+」增加本地模型
 */
public class MainActivity extends Activity {

    private static final int REQ_OPEN_SAFETENSORS = 1001;
    private static final String PREFS_NAME = "microadd_prefs";
    private static final String KEY_INIT_BUNDLED = "init_bundled_v2";
    private static final String KEY_LAST_MODEL = "last_model_name";

    private enum Screen { CHAT, MODELS }

    private static class ChatMsg {
        final boolean isUser;
        final String text;
        final String meta;
        ChatMsg(boolean isUser, String text, String meta) {
            this.isUser = isUser;
            this.text = text;
            this.meta = meta;
        }
    }

    private static class ChatSession {
        String title;
        final List<ChatMsg> messages = new ArrayList<>();
        ChatSession(String title) { this.title = title; }
    }

    private Screen currentScreen = Screen.CHAT;

    // Pages
    private LinearLayout chatPage;
    private FrameLayout modelsPage;

    // Chat UI
    private TextView chatTitleView;
    private TextView chatModelSubView;
    private LinearLayout chatContainer;
    private ScrollView chatScroll;
    private EditText inputEdit;
    private View moreMenuBtn;

    // Models UI
    private LinearLayout modelsListContainer;

    // Left Drawer
    private FrameLayout drawerOverlay;
    private View drawerScrim;
    private LinearLayout drawerPanel;
    private LinearLayout drawerHistoryContainer;

    // State
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Tokenizer2048 tokenizer2048;
    private MicroAddEngine microAddEngine;
    private WhyLLMMath5MEngine math5mEngine;
    private String currentModelName = null;
    private long currentModelParams = 0;

    private final List<ChatSession> sessions = new ArrayList<>();
    private ChatSession activeSession = new ChatSession("聊天");

    private boolean hasActiveEngine() {
        return microAddEngine != null || math5mEngine != null;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            buildUI();
            setupLightSystemBars();
            loadBundledTokenizer();
            ensureBundledModelInstalled();
            loadInitialModel();
            refreshModelsList();
            refreshDrawerHistory();
        } catch (Throwable t) {
            TextView err = new TextView(this);
            err.setPadding(32, 96, 32, 32);
            err.setTextColor(Color.RED);
            err.setText("啟動錯誤：\n" + android.util.Log.getStackTraceString(t));
            setContentView(err);
        }
    }

    private void loadBundledTokenizer() {
        try (InputStream is = getAssets().open("tokenizer_2048.json")) {
            String json = new String(readAllBytes(is), StandardCharsets.UTF_8);
            tokenizer2048 = new Tokenizer2048(json);
        } catch (Exception ignored) {
            tokenizer2048 = null;
        }
    }

    @SuppressWarnings("deprecation")
    private void setupLightSystemBars() {
        try {
            Window w = getWindow();
            w.setStatusBarColor(Color.WHITE);
            w.setNavigationBarColor(Color.parseColor("#F7F8FA"));
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowInsetsController ctrl = w.getInsetsController();
                if (ctrl != null) {
                    ctrl.setSystemBarsAppearance(
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    );
                }
            } else {
                w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
            }
        } catch (Throwable ignored) {
        }
    }

    private void buildUI() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.WHITE);
        root.setFitsSystemWindows(true);

        chatPage = buildChatPage();
        modelsPage = buildModelsPage();
        modelsPage.setVisibility(View.GONE);

        root.addView(chatPage, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));
        root.addView(modelsPage, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));

        drawerOverlay = buildDrawerOverlay();
        drawerOverlay.setVisibility(View.GONE);
        root.addView(drawerOverlay, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));

        setContentView(root);
    }

    // ==================== 1. 聊天頁面（1:1 PocketPal 佈局） ====================

    private LinearLayout buildChatPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(Color.WHITE);

        // 頂部欄：≡ | 聊天 + 模型名 | 新對話 | ⋮
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(8), dp(6), dp(6), dp(6));
        topBar.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(58)
        ));
        topBar.setBackgroundColor(Color.WHITE);

        View menuBtn = makeIconButton(new HamburgerIconDrawable(dpF(1.8f), Color.parseColor("#1F2937")), dp(44));
        menuBtn.setOnClickListener(v -> openDrawer());
        topBar.addView(menuBtn);

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        titleBox.setPadding(dp(8), 0, dp(8), 0);
        titleBox.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        titleBox.setOnClickListener(v -> switchScreen(Screen.MODELS));

        chatTitleView = new TextView(this);
        chatTitleView.setText("聊天");
        chatTitleView.setTextColor(Color.parseColor("#111827"));
        chatTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        chatTitleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        chatTitleView.setSingleLine(true);
        chatTitleView.setEllipsize(TextUtils.TruncateAt.END);

        chatModelSubView = new TextView(this);
        chatModelSubView.setText("尚未載入模型");
        chatModelSubView.setTextColor(Color.parseColor("#4B5563"));
        chatModelSubView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        chatModelSubView.setSingleLine(true);
        chatModelSubView.setEllipsize(TextUtils.TruncateAt.END);

        titleBox.addView(chatTitleView);
        titleBox.addView(chatModelSubView);
        topBar.addView(titleBox);

        View newChatBtn = makeIconButton(new NewChatIconDrawable(dpF(1.7f), Color.parseColor("#1F2937")), dp(42));
        newChatBtn.setOnClickListener(v -> startNewChat());
        topBar.addView(newChatBtn);

        moreMenuBtn = makeIconButton(new MoreVertIconDrawable(Color.parseColor("#1F2937")), dp(38));
        moreMenuBtn.setOnClickListener(v -> showTopRightMenu(v));
        topBar.addView(moreMenuBtn);

        page.addView(topBar);

        // 中間純白對話區（完全空白，無多餘裝飾）
        chatScroll = new ScrollView(this);
        chatScroll.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ));
        chatScroll.setBackgroundColor(Color.WHITE);
        chatScroll.setVerticalScrollBarEnabled(false);

        chatContainer = new LinearLayout(this);
        chatContainer.setOrientation(LinearLayout.VERTICAL);
        chatContainer.setPadding(dp(20), dp(10), dp(20), dp(18));
        chatScroll.addView(chatContainer);
        page.addView(chatScroll);

        // 底部 PocketPal 圓角輸入卡片
        LinearLayout dock = new LinearLayout(this);
        dock.setOrientation(LinearLayout.VERTICAL);
        dock.setPadding(dp(20), dp(14), dp(16), dp(12));
        GradientDrawable dockBg = new GradientDrawable();
        dockBg.setColor(Color.parseColor("#F7F8FA"));
        dockBg.setCornerRadii(new float[]{dp(22), dp(22), dp(22), dp(22), 0, 0, 0, 0});
        dockBg.setStroke(1, Color.parseColor("#EFEFEF"));
        dock.setBackground(dockBg);
        dock.setElevation(dpF(4));

        inputEdit = new EditText(this);
        inputEdit.setHint("在此輸入您的訊息");
        inputEdit.setHintTextColor(Color.parseColor("#9CA3AF"));
        inputEdit.setTextColor(Color.parseColor("#111827"));
        inputEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        inputEdit.setBackground(null);
        inputEdit.setSingleLine(true);
        inputEdit.setImeOptions(EditorInfo.IME_ACTION_SEND);
        inputEdit.setPadding(0, dp(4), 0, dp(10));
        inputEdit.setOnEditorActionListener((v, actionId, event) -> {
            handleSend(inputEdit.getText().toString());
            return true;
        });
        dock.addView(inputEdit, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.CENTER_VERTICAL);

        View spacer = new View(this);
        actionRow.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        View sendBtn = makeIconButton(new PaperPlaneIconDrawable(dpF(1.7f), Color.parseColor("#6B7280")), dp(40));
        sendBtn.setOnClickListener(v -> handleSend(inputEdit.getText().toString()));
        actionRow.addView(sendBtn);

        dock.addView(actionRow);
        page.addView(dock);

        return page;
    }

    // ==================== 2. 模型管理頁面（增加 / 載入 / 刪除） ====================

    private FrameLayout buildModelsPage() {
        FrameLayout wrapper = new FrameLayout(this);
        wrapper.setBackgroundColor(Color.parseColor("#F8F9FA"));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        // 頂部欄：≡ | 模型 | + 增加模型
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(8), dp(6), dp(14), dp(6));
        topBar.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(58)
        ));
        topBar.setBackgroundColor(Color.WHITE);

        View menuBtn = makeIconButton(new HamburgerIconDrawable(dpF(1.8f), Color.parseColor("#1F2937")), dp(44));
        menuBtn.setOnClickListener(v -> openDrawer());
        topBar.addView(menuBtn);

        TextView title = new TextView(this);
        title.setText("模型");
        title.setTextColor(Color.parseColor("#111827"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setPadding(dp(8), 0, 0, 0);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        topBar.addView(title);

        TextView addTopBtn = new TextView(this);
        addTopBtn.setText("+ 增加模型");
        addTopBtn.setTextColor(Color.WHITE);
        addTopBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        addTopBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        addTopBtn.setPadding(dp(14), dp(8), dp(14), dp(8));
        GradientDrawable addTopBg = new GradientDrawable();
        addTopBg.setColor(Color.parseColor("#111827"));
        addTopBg.setCornerRadius(dp(18));
        addTopBtn.setBackground(addTopBg);
        addTopBtn.setOnClickListener(v -> openSafeTensorsPicker());
        topBar.addView(addTopBtn);

        col.addView(topBar);

        View div = new View(this);
        div.setBackgroundColor(Color.parseColor("#EAECEF"));
        col.addView(div, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));

        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ));

        modelsListContainer = new LinearLayout(this);
        modelsListContainer.setOrientation(LinearLayout.VERTICAL);
        modelsListContainer.setPadding(dp(16), dp(14), dp(16), dp(96));
        scroll.addView(modelsListContainer);
        col.addView(scroll);

        wrapper.addView(col, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));

        // 右下角浮動「+」按鈕（PocketPal 風格）
        FrameLayout fab = new FrameLayout(this);
        int fabSz = dp(56);
        FrameLayout.LayoutParams fabLp = new FrameLayout.LayoutParams(fabSz, fabSz, Gravity.BOTTOM | Gravity.END);
        fabLp.setMargins(0, 0, dp(20), dp(24));
        fab.setLayoutParams(fabLp);
        GradientDrawable fabBg = new GradientDrawable();
        fabBg.setColor(Color.parseColor("#111827"));
        fabBg.setCornerRadius(dp(16));
        fab.setBackground(fabBg);
        fab.setElevation(dpF(6));
        fab.setOnClickListener(v -> openSafeTensorsPicker());

        View plus = new View(this);
        plus.setLayoutParams(new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER));
        plus.setBackground(new PlusIconDrawable(dpF(2.2f), Color.WHITE));
        fab.addView(plus);

        wrapper.addView(fab);
        return wrapper;
    }

    private void refreshModelsList() {
        modelsListContainer.removeAllViews();
        File[] files = listModelFiles();
        if (files.length == 0) {
            TextView empty = new TextView(this);
            empty.setText("尚未匯入任何模型\n點擊右上角「+ 增加模型」選擇 .safetensors 檔案");
            empty.setTextColor(Color.parseColor("#6B7280"));
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
            empty.setGravity(Gravity.CENTER);
            empty.setLineSpacing(dpF(4), 1f);
            empty.setPadding(dp(20), dp(64), dp(20), dp(20));
            modelsListContainer.addView(empty);
            return;
        }

        for (File f : files) {
            modelsListContainer.addView(buildModelCard(f));
        }
    }

    private View buildModelCard(File file) {
        String name = file.getName();
        boolean isActive = name.equals(currentModelName) && hasActiveEngine();

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.WHITE);
        cardBg.setCornerRadius(dp(14));
        cardBg.setStroke(dp(1), isActive ? Color.parseColor("#111827") : Color.parseColor("#E5E7EB"));
        card.setBackground(cardBg);

        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        cardLp.bottomMargin = dp(12);
        card.setLayoutParams(cardLp);

        // 第一列：檔名 + 狀態標籤
        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView nameTv = new TextView(this);
        nameTv.setText(name);
        nameTv.setTextColor(Color.parseColor("#111827"));
        nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        nameTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        nameTv.setSingleLine(true);
        nameTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        nameTv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        topRow.addView(nameTv);

        if (isActive) {
            TextView badge = new TextView(this);
            badge.setText("使用中");
            badge.setTextColor(Color.parseColor("#047857"));
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            badge.setPadding(dp(8), dp(3), dp(8), dp(3));
            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setColor(Color.parseColor("#ECFDF5"));
            badgeBg.setCornerRadius(dp(10));
            badge.setBackground(badgeBg);
            topRow.addView(badge);
        }
        card.addView(topRow);

        // 第二列：檔案大小
        TextView sizeTv = new TextView(this);
        String sizeStr = formatFileSize(file.length());
        sizeTv.setText(isActive && currentModelParams > 0
            ? String.format("%s · %,d 參數", sizeStr, currentModelParams)
            : sizeStr + " · SafeTensors");
        sizeTv.setTextColor(Color.parseColor("#6B7280"));
        sizeTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        sizeTv.setPadding(0, dp(4), 0, dp(12));
        card.addView(sizeTv);

        // 第三列：明確操作按鈕「載入 / 卸載」與「刪除」
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView loadBtn = new TextView(this);
        loadBtn.setText(isActive ? "卸載" : "載入");
        loadBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        loadBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        loadBtn.setPadding(dp(18), dp(8), dp(18), dp(8));
        GradientDrawable loadBg = new GradientDrawable();
        loadBg.setCornerRadius(dp(18));
        if (isActive) {
            loadBtn.setTextColor(Color.parseColor("#111827"));
            loadBg.setColor(Color.parseColor("#F3F4F6"));
        } else {
            loadBtn.setTextColor(Color.WHITE);
            loadBg.setColor(Color.parseColor("#111827"));
        }
        loadBtn.setBackground(loadBg);
        loadBtn.setOnClickListener(v -> {
            if (isActive) {
                unloadCurrentModel();
                Toast.makeText(this, "已卸載：" + name, Toast.LENGTH_SHORT).show();
            } else {
                loadModelFile(file, true);
                switchScreen(Screen.CHAT);
            }
        });
        btnRow.addView(loadBtn);

        View gap = new View(this);
        btnRow.addView(gap, new LinearLayout.LayoutParams(dp(10), 1));

        TextView deleteBtn = new TextView(this);
        deleteBtn.setText("刪除");
        deleteBtn.setTextColor(Color.parseColor("#DC2626"));
        deleteBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        deleteBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        deleteBtn.setPadding(dp(16), dp(8), dp(16), dp(8));
        GradientDrawable delBg = new GradientDrawable();
        delBg.setColor(Color.parseColor("#FEF2F2"));
        delBg.setCornerRadius(dp(18));
        deleteBtn.setBackground(delBg);
        deleteBtn.setOnClickListener(v -> deleteModelFile(file));
        btnRow.addView(deleteBtn);

        card.addView(btnRow);
        return card;
    }

    // ==================== 3. 左側滑出抽屜（1:1 PocketPal） ====================

    private FrameLayout buildDrawerOverlay() {
        FrameLayout overlay = new FrameLayout(this);

        drawerScrim = new View(this);
        drawerScrim.setBackgroundColor(Color.parseColor("#66000000"));
        drawerScrim.setOnClickListener(v -> closeDrawer());
        overlay.addView(drawerScrim, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));

        int drawerWidth = Math.round(getResources().getDisplayMetrics().widthPixels * 0.78f);
        drawerPanel = new LinearLayout(this);
        drawerPanel.setOrientation(LinearLayout.VERTICAL);
        drawerPanel.setBackgroundColor(Color.WHITE);
        drawerPanel.setPadding(dp(16), dp(18), dp(16), dp(16));
        drawerPanel.setClickable(true);

        drawerPanel.addView(makeDrawerNavItem(
            new ChatNavIconDrawable(dpF(1.7f), Color.parseColor("#1F2937")),
            "聊天",
            () -> {
                switchScreen(Screen.CHAT);
                closeDrawer();
            }
        ));
        drawerPanel.addView(makeDrawerNavItem(
            new GridIconDrawable(dpF(1.7f), Color.parseColor("#1F2937")),
            "模型",
            () -> {
                switchScreen(Screen.MODELS);
                closeDrawer();
            }
        ));

        View div = new View(this);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 1
        );
        divLp.topMargin = dp(10);
        divLp.bottomMargin = dp(14);
        div.setBackgroundColor(Color.parseColor("#ECEEEF"));
        drawerPanel.addView(div, divLp);

        TextView histHeader = new TextView(this);
        histHeader.setText("今天");
        histHeader.setTextColor(Color.parseColor("#6B7280"));
        histHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        histHeader.setPadding(dp(6), 0, 0, dp(8));
        drawerPanel.addView(histHeader);

        ScrollView histScroll = new ScrollView(this);
        histScroll.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ));
        drawerHistoryContainer = new LinearLayout(this);
        drawerHistoryContainer.setOrientation(LinearLayout.VERTICAL);
        histScroll.addView(drawerHistoryContainer);
        drawerPanel.addView(histScroll);

        overlay.addView(drawerPanel, new FrameLayout.LayoutParams(
            drawerWidth, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START
        ));
        return overlay;
    }

    private View makeDrawerNavItem(Drawable icon, String label, Runnable onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8), dp(14), dp(8), dp(14));
        row.setOnClickListener(v -> onClick.run());

        View iv = new View(this);
        iv.setBackground(icon);
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(22), dp(22));
        ivLp.rightMargin = dp(16);
        row.addView(iv, ivLp);

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(Color.parseColor("#1F2937"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        row.addView(tv);
        return row;
    }

    private void openDrawer() {
        refreshDrawerHistory();
        drawerOverlay.setVisibility(View.VISIBLE);
        int w = drawerPanel.getLayoutParams().width;
        drawerPanel.setTranslationX(-w);
        drawerScrim.setAlpha(0f);
        drawerPanel.animate().translationX(0f).setDuration(200).start();
        drawerScrim.animate().alpha(1f).setDuration(200).start();
    }

    private void closeDrawer() {
        int w = drawerPanel.getLayoutParams().width;
        drawerPanel.animate().translationX(-w).setDuration(180).start();
        drawerScrim.animate().alpha(0f).setDuration(180).withEndAction(() ->
            drawerOverlay.setVisibility(View.GONE)
        ).start();
    }

    private void switchScreen(Screen target) {
        currentScreen = target;
        chatPage.setVisibility(target == Screen.CHAT ? View.VISIBLE : View.GONE);
        modelsPage.setVisibility(target == Screen.MODELS ? View.VISIBLE : View.GONE);
        if (target == Screen.MODELS) {
            refreshModelsList();
        }
    }

    // ==================== 4. 右上角 ⋮ 選單（1:1 PocketPal） ====================

    private void showTopRightMenu(View anchor) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(8), dp(8), dp(8), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(14));
        bg.setStroke(1, Color.parseColor("#ECEEEF"));
        card.setBackground(bg);
        card.setElevation(dpF(10));

        PopupWindow popup = new PopupWindow(
            card, dp(210), ViewGroup.LayoutParams.WRAP_CONTENT, true
        );
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setElevation(dpF(10));

        card.addView(makePopupRow(
            new GridIconDrawable(dpF(1.7f), Color.parseColor("#1F2937")),
            "模型",
            true,
            () -> {
                popup.dismiss();
                switchScreen(Screen.MODELS);
            }
        ));
        card.addView(makePopupRow(
            new PlusIconDrawable(dpF(1.8f), Color.parseColor("#1F2937")),
            "匯入 .safetensors",
            false,
            () -> {
                popup.dismiss();
                openSafeTensorsPicker();
            }
        ));

        popup.showAsDropDown(anchor, -dp(168), dp(4));
    }

    private View makePopupRow(Drawable icon, String label, boolean chevron, Runnable action) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(13), dp(12), dp(13));
        row.setOnClickListener(v -> action.run());

        View iv = new View(this);
        iv.setBackground(icon);
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(20), dp(20));
        ivLp.rightMargin = dp(14);
        row.addView(iv, ivLp);

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(Color.parseColor("#1F2937"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(tv);

        if (chevron) {
            TextView ch = new TextView(this);
            ch.setText("›");
            ch.setTextColor(Color.parseColor("#6B7280"));
            ch.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
            row.addView(ch);
        }
        return row;
    }

    // ==================== 5. 本地模型存取（增加 / 刪除 / 載入） ====================

    private File getModelsDir() {
        File dir = new File(getFilesDir(), "models");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private File[] listModelFiles() {
        File[] files = getModelsDir().listFiles(f -> f.isFile() && f.length() > 0);
        if (files == null) return new File[0];
        Arrays.sort(files, Comparator.comparing(File::getName));
        return files;
    }

    private void ensureBundledModelInstalled() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        if (prefs.getBoolean(KEY_INIT_BUNDLED, false)) return;
        File dst = new File(getModelsDir(), "micro_add_57k.safetensors");
        if (!dst.exists()) {
            try (InputStream is = getAssets().open("micro_add_57k.safetensors");
                 FileOutputStream fos = new FileOutputStream(dst)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) != -1) fos.write(buf, 0, n);
            } catch (Exception ignored) {
            }
        }
        prefs.edit().putBoolean(KEY_INIT_BUNDLED, true).apply();
    }

    private void loadInitialModel() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String last = prefs.getString(KEY_LAST_MODEL, null);
        if (last != null) {
            File f = new File(getModelsDir(), last);
            if (f.exists()) {
                loadModelFile(f, false);
                return;
            }
        }
        File[] all = listModelFiles();
        if (all.length > 0) {
            loadModelFile(all[0], false);
        } else {
            unloadCurrentModel();
        }
    }

    private void openSafeTensorsPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, REQ_OPEN_SAFETENSORS);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_OPEN_SAFETENSORS && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            String name = queryDisplayName(uri);
            String lower = name.toLowerCase();
            if (lower.endsWith(".mht") || lower.endsWith(".html") || lower.endsWith(".htm")) {
                Toast.makeText(this, "這是網頁檔而非 .safetensors，請從 GitHub 點 Raw 或 Releases 下載", Toast.LENGTH_LONG).show();
                return;
            }
            Toast.makeText(this, "正在匯入：" + name + "…", Toast.LENGTH_SHORT).show();
            worker.execute(() -> {
                try (InputStream is = getContentResolver().openInputStream(uri)) {
                    byte[] bytes = readAllBytes(is);
                    SafeTensorsLoader.load(bytes); // 先驗證合法性再寫入
                    File dst = new File(getModelsDir(), name);
                    try (FileOutputStream fos = new FileOutputStream(dst)) {
                        fos.write(bytes);
                    }
                    runOnUiThread(() -> loadModelFile(dst, true));
                } catch (Exception e) {
                    runOnUiThread(() ->
                        Toast.makeText(this, "無法匯入：這不是有效的 .safetensors 檔案", Toast.LENGTH_LONG).show()
                    );
                }
            });
        }
    }

    private void loadModelFile(File file, boolean notifyUser) {
        if (notifyUser) {
            chatModelSubView.setText("正在載入 " + file.getName() + "…");
        }
        worker.execute(() -> {
            try (FileInputStream fis = new FileInputStream(file)) {
                byte[] bytes = readAllBytes(fis);
                Map<String, SafeTensorsLoader.Tensor> tensors = SafeTensorsLoader.load(bytes);
                String name = file.getName();

                MicroAddEngine nextMicro = null;
                WhyLLMMath5MEngine next5M = null;
                long params = 0;
                String toastMsg = null;

                if (WhyLLMMath5MEngine.isMath5MModel(tensors) && tokenizer2048 != null) {
                    next5M = new WhyLLMMath5MEngine(tensors, tokenizer2048);
                    params = next5M.getTotalParams();
                    toastMsg = "已載入 5M 數學模型：" + name;
                } else if (MicroAddEngine.isMicroAddModel(tensors)) {
                    nextMicro = new MicroAddEngine(tensors);
                    params = nextMicro.getTotalParams();
                    toastMsg = "已載入 57K 加法模型：" + name;
                } else {
                    for (SafeTensorsLoader.Tensor t : tensors.values()) params += t.numElements();
                    toastMsg = "已匯入但架構不支援推論（僅支援 57K / 5M 模型）";
                }

                final MicroAddEngine fMicro = nextMicro;
                final WhyLLMMath5MEngine f5M = next5M;
                final long fParams = params;
                final String fToast = toastMsg;

                runOnUiThread(() -> {
                    microAddEngine = fMicro;
                    math5mEngine = f5M;
                    currentModelName = name;
                    currentModelParams = fParams;
                    chatModelSubView.setText(currentModelName);
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                        .edit().putString(KEY_LAST_MODEL, currentModelName).apply();
                    if (notifyUser && fToast != null) {
                        Toast.makeText(this, fToast, Toast.LENGTH_SHORT).show();
                    }
                    refreshModelsList();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    chatModelSubView.setText("載入失敗");
                    Toast.makeText(this, "載入失敗：" + file.getName(), Toast.LENGTH_SHORT).show();
                });
            }
        });
    }

    private void unloadCurrentModel() {
        microAddEngine = null;
        math5mEngine = null;
        currentModelName = null;
        currentModelParams = 0;
        chatModelSubView.setText("尚未載入模型（點擊選擇）");
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().remove(KEY_LAST_MODEL).apply();
        refreshModelsList();
    }

    private void deleteModelFile(File file) {
        String name = file.getName();
        boolean wasActive = name.equals(currentModelName);
        if (file.delete()) {
            Toast.makeText(this, "已刪除：" + name, Toast.LENGTH_SHORT).show();
        }
        if (wasActive) {
            unloadCurrentModel();
            File[] remaining = listModelFiles();
            if (remaining.length > 0) {
                loadModelFile(remaining[0], false);
            }
        } else {
            refreshModelsList();
        }
    }

    // ==================== 6. 對話與歷史紀錄 ====================

    private void startNewChat() {
        if (!activeSession.messages.isEmpty() && !sessions.contains(activeSession)) {
            sessions.add(0, activeSession);
        }
        activeSession = new ChatSession("聊天");
        chatTitleView.setText("聊天");
        chatContainer.removeAllViews();
        refreshDrawerHistory();
    }

    private void openSession(ChatSession s) {
        if (!activeSession.messages.isEmpty() && !sessions.contains(activeSession)) {
            sessions.add(0, activeSession);
        }
        activeSession = s;
        chatTitleView.setText(s.title);
        chatContainer.removeAllViews();
        for (ChatMsg m : s.messages) {
            if (m.isUser) renderUserBubble(m.text);
            else renderAssistantBubble(m.text, m.meta);
        }
        switchScreen(Screen.CHAT);
        closeDrawer();
    }

    private void refreshDrawerHistory() {
        drawerHistoryContainer.removeAllViews();
        List<ChatSession> list = new ArrayList<>();
        if (!activeSession.messages.isEmpty()) list.add(activeSession);
        for (ChatSession s : sessions) {
            if (s != activeSession) list.add(s);
        }
        for (ChatSession s : list) {
            TextView tv = new TextView(this);
            tv.setText(s.title);
            tv.setTextColor(Color.parseColor("#374151"));
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setPadding(dp(14), dp(12), dp(8), dp(12));
            tv.setOnClickListener(v -> openSession(s));
            drawerHistoryContainer.addView(tv);
        }
    }

    private void handleSend(String rawText) {
        String text = rawText.trim();
        if (text.isEmpty()) return;
        inputEdit.setText("");

        if (activeSession.messages.isEmpty()) {
            activeSession.title = text;
            chatTitleView.setText(text);
        }
        activeSession.messages.add(new ChatMsg(true, text, null));
        renderUserBubble(text);

        if (!hasActiveEngine()) {
            String msg = "尚未載入模型，請點左上角 ≡ → 模型，載入或匯入 .safetensors。";
            activeSession.messages.add(new ChatMsg(false, msg, null));
            renderAssistantBubble(msg, null);
            return;
        }

        // 1. 若載入的是 5M 數學編程模型：背景執行緒跑 KV-Cache 推論 + 沙盒精算
        if (math5mEngine != null) {
            final WhyLLMMath5MEngine active5M = math5mEngine;
            final String modelLabel = currentModelName;
            final ChatSession targetSession = activeSession;
            final TextView[] placeholder = renderAssistantBubble("思考中…", null);

            worker.execute(() -> {
                long t0 = System.nanoTime();
                WhyLLMMath5MEngine.SolveResult res = active5M.solve(text);
                double ms = (System.nanoTime() - t0) / 1e6;

                String finalAns = (res.sandboxAnswer != null && !res.sandboxAnswer.isEmpty())
                    ? res.sandboxAnswer
                    : (res.directAnswer != null && !res.directAnswer.isEmpty() ? res.directAnswer : "無法解析算式");
                String meta = (res.calcExpr != null && !res.calcExpr.isEmpty())
                    ? String.format("算式：%s · %.0f 毫秒 · %s", res.calcExpr, ms, modelLabel)
                    : String.format("%.0f 毫秒 · %s", ms, modelLabel);

                runOnUiThread(() -> {
                    targetSession.messages.add(new ChatMsg(false, finalAns, meta));
                    if (targetSession == activeSession) {
                        placeholder[0].setText(finalAns);
                        placeholder[1].setText(meta);
                        placeholder[1].setVisibility(View.VISIBLE);
                        scrollToBottom();
                    }
                });
            });
            return;
        }

        // 2. 若載入的是 57K 極速加法模型
        String clean = text.replace(" ", "").replace("=", "");
        String[] parts = clean.split("\\+");
        if (parts.length != 2) {
            String msg = "目前載入的是 57K 加法模型，請輸入加法算式（或切換 5M 模型解方程）";
            activeSession.messages.add(new ChatMsg(false, msg, null));
            renderAssistantBubble(msg, null);
            return;
        }
        try {
            int a = Integer.parseInt(parts[0]);
            int b = Integer.parseInt(parts[1]);
            long t0 = System.nanoTime();
            String ans = microAddEngine.predictAddition(a, b);
            double ms = (System.nanoTime() - t0) / 1e6;
            String meta = String.format("%.2f 毫秒 · %s", ms, currentModelName);
            activeSession.messages.add(new ChatMsg(false, ans, meta));
            renderAssistantBubble(ans, meta);
        } catch (NumberFormatException e) {
            String msg = "57K 模型僅支援 0~999 整數加法";
            activeSession.messages.add(new ChatMsg(false, msg, null));
            renderAssistantBubble(msg, null);
        }
    }

    private void renderUserBubble(String text) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.END);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        rowLp.topMargin = dp(14);
        row.setLayoutParams(rowLp);

        TextView bubble = new TextView(this);
        bubble.setText(text);
        bubble.setTextColor(Color.parseColor("#111827"));
        bubble.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        bubble.setPadding(dp(16), dp(10), dp(16), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#F3F4F6"));
        bg.setCornerRadius(dp(18));
        bubble.setBackground(bg);

        row.addView(bubble);
        chatContainer.addView(row);
        scrollToBottom();
    }

    private TextView[] renderAssistantBubble(String text, String meta) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.topMargin = dp(12);
        lp.bottomMargin = dp(4);
        box.setLayoutParams(lp);

        TextView body = new TextView(this);
        body.setText(text);
        body.setTextColor(Color.parseColor("#111827"));
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        body.setOnLongClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("whyllm", body.getText()));
                Toast.makeText(this, "已複製", Toast.LENGTH_SHORT).show();
            }
            return true;
        });
        box.addView(body);

        TextView metaTv = new TextView(this);
        metaTv.setTextColor(Color.parseColor("#9CA3AF"));
        metaTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        metaTv.setPadding(0, dp(4), 0, 0);
        if (meta != null && !meta.isEmpty()) {
            metaTv.setText(meta);
            metaTv.setVisibility(View.VISIBLE);
        } else {
            metaTv.setVisibility(View.GONE);
        }
        box.addView(metaTv);

        chatContainer.addView(box);
        scrollToBottom();
        return new TextView[]{body, metaTv};
    }

    private void scrollToBottom() {
        chatScroll.post(() -> chatScroll.fullScroll(View.FOCUS_DOWN));
    }

    @Override
    public void onBackPressed() {
        if (drawerOverlay.getVisibility() == View.VISIBLE) {
            closeDrawer();
            return;
        }
        if (currentScreen == Screen.MODELS) {
            switchScreen(Screen.CHAT);
            return;
        }
        super.onBackPressed();
    }

    // ==================== 7. 工具與向量圖示 ====================

    private View makeIconButton(Drawable icon, int sizePx) {
        FrameLayout btn = new FrameLayout(this);
        btn.setLayoutParams(new LinearLayout.LayoutParams(sizePx, sizePx));
        View v = new View(this);
        int pad = dp(10);
        v.setLayoutParams(new FrameLayout.LayoutParams(sizePx - pad * 2, sizePx - pad * 2, Gravity.CENTER));
        v.setBackground(icon);
        btn.addView(v);
        return btn;
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return c.getString(idx);
            }
        } catch (Exception ignored) {
        }
        return "custom.safetensors";
    }

    private static byte[] readAllBytes(InputStream is) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    private static String formatFileSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        return String.format("%.2f MB", bytes / (1024.0 * 1024.0));
    }

    private int dp(int v) { return Math.round(dpF(v)); }

    private float dpF(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private abstract static class StrokeIconDrawable extends Drawable {
        protected final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        StrokeIconDrawable(float strokePx, int color) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(strokePx);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(color);
        }
        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(android.graphics.ColorFilter cf) { paint.setColorFilter(cf); }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    private static class HamburgerIconDrawable extends StrokeIconDrawable {
        HamburgerIconDrawable(float strokePx, int color) { super(strokePx, color); }
        @Override public void draw(Canvas c) {
            float w = getBounds().width(), h = getBounds().height();
            c.drawLine(w * 0.14f, h * 0.25f, w * 0.86f, h * 0.25f, paint);
            c.drawLine(w * 0.14f, h * 0.50f, w * 0.86f, h * 0.50f, paint);
            c.drawLine(w * 0.14f, h * 0.75f, w * 0.86f, h * 0.75f, paint);
        }
    }

    private static class NewChatIconDrawable extends StrokeIconDrawable {
        NewChatIconDrawable(float strokePx, int color) { super(strokePx, color); }
        @Override public void draw(Canvas c) {
            float w = getBounds().width(), h = getBounds().height();
            RectF r = new RectF(w * 0.16f, h * 0.20f, w * 0.80f, h * 0.84f);
            c.drawRoundRect(r, w * 0.12f, w * 0.12f, paint);
            c.drawLine(w * 0.48f, h * 0.52f, w * 0.86f, h * 0.14f, paint);
        }
    }

    private static class MoreVertIconDrawable extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        MoreVertIconDrawable(int color) { paint.setColor(color); paint.setStyle(Paint.Style.FILL); }
        @Override public void draw(Canvas c) {
            float w = getBounds().width(), h = getBounds().height();
            float r = Math.max(2f, w * 0.08f);
            c.drawCircle(w * 0.5f, h * 0.22f, r, paint);
            c.drawCircle(w * 0.5f, h * 0.50f, r, paint);
            c.drawCircle(w * 0.5f, h * 0.78f, r, paint);
        }
        @Override public void setAlpha(int a) { paint.setAlpha(a); }
        @Override public void setColorFilter(android.graphics.ColorFilter cf) { paint.setColorFilter(cf); }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    private static class PaperPlaneIconDrawable extends StrokeIconDrawable {
        PaperPlaneIconDrawable(float strokePx, int color) { super(strokePx, color); }
        @Override public void draw(Canvas c) {
            float w = getBounds().width(), h = getBounds().height();
            Path p = new Path();
            p.moveTo(w * 0.14f, h * 0.20f);
            p.lineTo(w * 0.88f, h * 0.50f);
            p.lineTo(w * 0.14f, h * 0.80f);
            p.lineTo(w * 0.28f, h * 0.50f);
            p.close();
            c.drawPath(p, paint);
            c.drawLine(w * 0.28f, h * 0.50f, w * 0.56f, h * 0.50f, paint);
        }
    }

    private static class ChatNavIconDrawable extends StrokeIconDrawable {
        ChatNavIconDrawable(float strokePx, int color) { super(strokePx, color); }
        @Override public void draw(Canvas c) {
            float w = getBounds().width(), h = getBounds().height();
            RectF r = new RectF(w * 0.12f, h * 0.16f, w * 0.88f, h * 0.74f);
            c.drawRoundRect(r, w * 0.14f, w * 0.14f, paint);
            c.drawLine(w * 0.30f, h * 0.40f, w * 0.70f, h * 0.40f, paint);
            c.drawLine(w * 0.30f, h * 0.54f, w * 0.56f, h * 0.54f, paint);
        }
    }

    private static class GridIconDrawable extends StrokeIconDrawable {
        GridIconDrawable(float strokePx, int color) { super(strokePx, color); }
        @Override public void draw(Canvas c) {
            float w = getBounds().width(), h = getBounds().height();
            float r = w * 0.08f;
            c.drawRoundRect(new RectF(w * 0.14f, h * 0.14f, w * 0.44f, h * 0.44f), r, r, paint);
            c.drawRoundRect(new RectF(w * 0.56f, h * 0.14f, w * 0.86f, h * 0.44f), r, r, paint);
            c.drawRoundRect(new RectF(w * 0.14f, h * 0.56f, w * 0.44f, h * 0.86f), r, r, paint);
            c.drawRoundRect(new RectF(w * 0.56f, h * 0.56f, w * 0.86f, h * 0.86f), r, r, paint);
        }
    }

    private static class PlusIconDrawable extends StrokeIconDrawable {
        PlusIconDrawable(float strokePx, int color) { super(strokePx, color); }
        @Override public void draw(Canvas c) {
            float w = getBounds().width(), h = getBounds().height();
            c.drawLine(w * 0.5f, h * 0.18f, w * 0.5f, h * 0.82f, paint);
            c.drawLine(w * 0.18f, h * 0.5f, w * 0.82f, h * 0.5f, paint);
        }
    }
}
