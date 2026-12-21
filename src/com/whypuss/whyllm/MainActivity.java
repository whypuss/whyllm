package com.whypuss.whyllm;

import android.app.Activity;
import android.app.Dialog;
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
import android.os.PowerManager;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.SeekBar;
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
    private static final int REQ_EXPORT_RL_ZIP = 1002;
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
    private final ExecutorService downloadExecutor = Executors.newSingleThreadExecutor();
    private volatile String activeDownloadId = null;
    private volatile java.util.concurrent.atomic.AtomicBoolean activeDownloadCancel = null;
    private volatile long activeDownloadDone = 0;
    private volatile long activeDownloadTotal = 0;
    private volatile double activeDownloadSpeed = 0;
    private volatile String activeDownloadStage = "";
    private boolean useHfMirror = false;
    private boolean webSearchEnabled = true;
    private boolean dualBrainHandoff = true;
    private volatile boolean isGenerating = false;
    private volatile boolean userCancelledGen = false;
    private volatile boolean[] activeAgentStopRef = null;
    private FrameLayout sendActionBtn;
    private View sendActionIcon;
    private final Map<String, android.widget.ProgressBar> catalogProgressBars = new java.util.HashMap<>();
    private final Map<String, TextView> catalogStatusViews = new java.util.HashMap<>();
    private GenerationConfig genConfig = GenerationConfig.defaults();
    private Tokenizer2048 tokenizer2048;
    private MicroAddEngine microAddEngine;
    private WhyLLMMath5MEngine math5mEngine;
    private boolean gemma3Loaded = false;
    private boolean qwen3Loaded = false;
    private boolean vlmLoaded = false;
    private boolean litertLoaded = false;
    private boolean useVulkanGpu = true;
    private int litertBackendPref = LiteRtEngine.BACKEND_AUTO;
    private String gemma3Info = "";
    private int activeModeIndex = 0;
    private String currentModelName = null;
    private long currentModelParams = 0;
    private CloudApiEngine.Config cloudApiConfig = null;

    private final List<ChatSession> sessions = new ArrayList<>();
    private ChatSession activeSession = new ChatSession("聊天");

    private boolean isCloudBrainActive() {
        return cloudApiConfig != null && cloudApiConfig.isReady();
    }

    private boolean hasActiveEngine() {
        return isCloudBrainActive() || microAddEngine != null || math5mEngine != null || gemma3Loaded || qwen3Loaded || vlmLoaded || litertLoaded;
    }

    private void refreshActiveModelHeader() {
        if (chatModelSubView == null) return;
        if (isCloudBrainActive()) {
            chatModelSubView.setText("☁️ " + cloudApiConfig.model + " · 雲端大腦"
                + (cloudApiConfig.visionEnabled ? "（視覺+ReAct）" : "（純文字+ReAct）"));
            return;
        }
        if (litertLoaded && currentModelName != null) {
            chatModelSubView.setText(currentModelName + " · " + LiteRtEngine.getBackendName()
                + (LiteRtEngine.hasVision() ? " 視覺" : ""));
        } else if (vlmLoaded && currentModelName != null) {
            chatModelSubView.setText(currentModelName + " · " + VlmNativeEngine.getBackendName()
                + (VlmNativeEngine.hasVision() ? " 視覺" : ""));
        } else if (currentModelName != null) {
            chatModelSubView.setText(currentModelName);
        } else {
            chatModelSubView.setText("尚未載入模型（點右上角 ⋮ 可設定雲端 API）");
        }
    }

    private boolean isLitertFileName(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase();
        return lower.endsWith(".litertlm") || lower.endsWith(".task");
    }

    private boolean activeAgentHasVision() {
        return litertLoaded ? LiteRtEngine.hasVision() : VlmNativeEngine.hasVision();
    }

    private String activeAgentBackendName() {
        return litertLoaded ? LiteRtEngine.getBackendName() : VlmNativeEngine.getBackendName();
    }

    private String activeAgentLastError() {
        return litertLoaded ? LiteRtEngine.getLastError() : VlmNativeEngine.getLastError();
    }

    private String activeAgentInfer(String systemPrompt, String userPrompt,
                                    WhyLLMAccessibilityService.ScreenFrame frame,
                                    GenerationConfig cfg,
                                    Qwen3NativeEngine.StreamCallback cb) {
        systemPrompt = PurgePromptLayer.wrap(this, systemPrompt);
        userPrompt = PurgePromptLayer.wrapUserTurn(this, userPrompt);
        if (litertLoaded) {
            return LiteRtEngine.infer(systemPrompt, userPrompt, frame, cfg, cb);
        }
        return VlmNativeEngine.infer(systemPrompt, userPrompt, frame, cfg, cb);
    }

    private String activeAgentInferChatWithHistory(String systemPrompt,
                                                   List<String[]> history,
                                                   String userPrompt,
                                                   GenerationConfig cfg,
                                                   Qwen3NativeEngine.StreamCallback cb) {
        systemPrompt = PurgePromptLayer.wrap(this, systemPrompt);
        userPrompt = PurgePromptLayer.wrapUserTurn(this, userPrompt);
        if (litertLoaded) {
            return LiteRtEngine.inferChatPersistent(getApplicationContext(), systemPrompt, history, userPrompt, cfg, cb);
        }
        // GGUF 引擎亦自動注入近期對話歷史，保持完整上下文連貫
        if (history != null && !history.isEmpty()) {
            StringBuilder sb = new StringBuilder("【近期對話上下文】\n");
            for (String[] turn : history) {
                if (turn == null || turn.length < 2) continue;
                sb.append("user".equals(turn[0]) ? "使用者：" : "助手：").append(turn[1]).append("\n");
            }
            sb.append("\n【使用者最新訊息】\n").append(userPrompt);
            return VlmNativeEngine.infer(systemPrompt, sb.toString(), null, cfg, cb);
        }
        return VlmNativeEngine.infer(systemPrompt, userPrompt, null, cfg, cb);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            genConfig = GenerationConfig.load(prefs);
            useVulkanGpu = prefs.getBoolean("use_vulkan_gpu", true);
            litertBackendPref = prefs.getInt("litert_backend_pref", LiteRtEngine.BACKEND_AUTO);
            useHfMirror = prefs.getBoolean("use_hf_mirror", false);
            webSearchEnabled = prefs.getBoolean("web_search_enabled", true);
            dualBrainHandoff = prefs.getBoolean("dual_brain_handoff", true);
            cloudApiConfig = CloudApiEngine.loadConfig(this);
            activeModeIndex = prefs.getInt("active_mode_index", 0);
            if (activeModeIndex < 0 || activeModeIndex >= Gemma3NativeEngine.MODE_NAMES.length) activeModeIndex = 0;
            buildUI();
            setupLightSystemBars();
            requestMediaReadPermissionIfNeeded();
            ShizukuBridge.init((label, ready) -> {
                if (ready) {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this,
                        "⚡ Shizuku 已連線：" + label, Toast.LENGTH_SHORT).show());
                }
            });
            loadBundledTokenizer();
            AgentMemoryManager.migrateLegacyIfNeeded(this);
            loadChatHistoryFromDisk();
            ensureBundledModelInstalled();
            loadInitialModel();
            refreshActiveModelHeader();
            refreshModelsList();
            refreshDrawerHistory();
            checkAndPromptResumeCheckpoint();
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

        sendActionBtn = new FrameLayout(this);
        sendActionBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
        sendActionIcon = new View(this);
        sendActionIcon.setLayoutParams(new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
        sendActionIcon.setBackground(new PaperPlaneIconDrawable(dpF(1.7f), Color.parseColor("#6B7280")));
        sendActionBtn.addView(sendActionIcon);
        sendActionBtn.setOnClickListener(v -> {
            if (isGenerating) {
                cancelActiveGeneration();
            } else {
                handleSend(inputEdit.getText().toString());
            }
        });
        actionRow.addView(sendActionBtn);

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
        addTopBtn.setText("+ 本機匯入");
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
        catalogProgressBars.clear();
        catalogStatusViews.clear();

        // ===== 區塊 1：已下載的本機模型 =====
        TextView secLocal = new TextView(this);
        secLocal.setText("已下載模型");
        secLocal.setTextColor(Color.parseColor("#374151"));
        secLocal.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        secLocal.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        secLocal.setPadding(dp(2), dp(2), 0, dp(8));
        modelsListContainer.addView(secLocal);

        File[] files = listModelFiles();
        if (files.length == 0) {
            TextView empty = new TextView(this);
            empty.setText("尚未下載模型，可直接點下方「內建模型商店」一鍵下載，或點右上角「+ 本機匯入」");
            empty.setTextColor(Color.parseColor("#6B7280"));
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            empty.setLineSpacing(dpF(3), 1f);
            empty.setPadding(dp(8), dp(12), dp(8), dp(16));
            modelsListContainer.addView(empty);
        } else {
            for (File f : files) {
                modelsListContainer.addView(buildModelCard(f));
            }
        }

        // ===== 區塊 2：內建模型商店（一鍵直載 ＋ 支援斷點續傳與破甲版） =====
        LinearLayout storeHeader = new LinearLayout(this);
        storeHeader.setOrientation(LinearLayout.HORIZONTAL);
        storeHeader.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams shLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        shLp.topMargin = dp(12);
        shLp.bottomMargin = dp(10);
        storeHeader.setLayoutParams(shLp);

        TextView secStore = new TextView(this);
        secStore.setText("內建模型商店（一鍵下載）");
        secStore.setTextColor(Color.parseColor("#111827"));
        secStore.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        secStore.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        secStore.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        storeHeader.addView(secStore);

        TextView mirrorPill = new TextView(this);
        mirrorPill.setText(useHfMirror ? "國內鏡像" : "HF 直連");
        mirrorPill.setTextColor(Color.parseColor(useHfMirror ? "#047857" : "#1D4ED8"));
        mirrorPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        mirrorPill.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        mirrorPill.setPadding(dp(10), dp(5), dp(10), dp(5));
        GradientDrawable mirrorBg = new GradientDrawable();
        mirrorBg.setColor(Color.parseColor(useHfMirror ? "#ECFDF5" : "#EFF6FF"));
        mirrorBg.setCornerRadius(dp(12));
        mirrorPill.setBackground(mirrorBg);
        mirrorPill.setOnClickListener(v -> {
            useHfMirror = !useHfMirror;
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit().putBoolean("use_hf_mirror", useHfMirror).apply();
            Toast.makeText(this,
                useHfMirror ? "已切換為 hf-mirror 國內加速鏡像" : "已切換為 Hugging Face 官方直連",
                Toast.LENGTH_SHORT).show();
            refreshModelsList();
        });
        storeHeader.addView(mirrorPill);

        View hGap = new View(this);
        storeHeader.addView(hGap, new LinearLayout.LayoutParams(dp(6), 1));

        TextView urlBtn = new TextView(this);
        urlBtn.setText("+ 貼連結");
        urlBtn.setTextColor(Color.parseColor("#374151"));
        urlBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        urlBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        urlBtn.setPadding(dp(10), dp(5), dp(10), dp(5));
        GradientDrawable urlBg = new GradientDrawable();
        urlBg.setColor(Color.parseColor("#F3F4F6"));
        urlBg.setCornerRadius(dp(12));
        urlBtn.setBackground(urlBg);
        urlBtn.setOnClickListener(v -> showCustomUrlDownloadDialog());
        storeHeader.addView(urlBtn);

        modelsListContainer.addView(storeHeader);

        // 若有自訂連結正在下載，顯示即時下載卡片
        if (activeDownloadId != null && activeDownloadId.startsWith("custom:")) {
            modelsListContainer.addView(buildCustomDownloadProgressCard());
        }

        for (ModelCatalog.Entry entry : ModelCatalog.BUILTIN_MODELS) {
            modelsListContainer.addView(buildCatalogCard(entry));
        }
    }

    private View buildCatalogCard(ModelCatalog.Entry entry) {
        File modelsDir = getModelsDir();
        boolean downloaded = ModelCatalog.isDownloaded(modelsDir, entry);
        boolean isActive = entry.fileName.equals(currentModelName) && hasActiveEngine();
        boolean isDownloading = entry.id.equals(activeDownloadId);
        long partialBytes = downloaded ? entry.totalBytes() : ModelCatalog.getPartialBytes(modelsDir, entry);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.bottomMargin = dp(12);
        card.setLayoutParams(lp);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(14));
        bg.setStroke(
            dp(isActive || isDownloading ? 1 : 1),
            Color.parseColor(isActive ? "#111827" : (isDownloading ? "#2563EB" : (entry.isUncensored ? "#FECACA" : "#E5E7EB")))
        );
        card.setBackground(bg);

        // 標題列
        TextView titleTv = new TextView(this);
        titleTv.setText(entry.title);
        titleTv.setTextColor(Color.parseColor("#111827"));
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        titleTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        card.addView(titleTv);

        // 標籤列（LiteRT-LM / 破甲版 / 視覺 / NPU 890）
        LinearLayout tagRow = new LinearLayout(this);
        tagRow.setOrientation(LinearLayout.HORIZONTAL);
        tagRow.setPadding(0, dp(6), 0, dp(6));
        for (String tag : entry.badges) {
            TextView pill = new TextView(this);
            pill.setText(tag);
            pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            pill.setPadding(dp(8), dp(2), dp(8), dp(2));
            GradientDrawable pBg = new GradientDrawable();
            pBg.setCornerRadius(dp(8));
            if ("破甲版".equals(tag)) {
                pill.setTextColor(Color.parseColor("#B91C1C"));
                pBg.setColor(Color.parseColor("#FEE2E2"));
            } else if ("NPU 890".equals(tag)) {
                pill.setTextColor(Color.parseColor("#047857"));
                pBg.setColor(Color.parseColor("#ECFDF5"));
            } else if ("LiteRT-LM".equals(tag)) {
                pill.setTextColor(Color.parseColor("#6D28D9"));
                pBg.setColor(Color.parseColor("#F5F3FF"));
            } else if ("視覺".equals(tag)) {
                pill.setTextColor(Color.parseColor("#1D4ED8"));
                pBg.setColor(Color.parseColor("#EFF6FF"));
            } else {
                pill.setTextColor(Color.parseColor("#374151"));
                pBg.setColor(Color.parseColor("#F3F4F6"));
            }
            pill.setBackground(pBg);
            LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            pLp.rightMargin = dp(6);
            pill.setLayoutParams(pLp);
            tagRow.addView(pill);
        }
        card.addView(tagRow);

        // 說明與檔案大小
        TextView descTv = new TextView(this);
        String sizeHint = entry.companionFileName != null
            ? (formatFileSize(entry.sizeBytes) + " ＋ " + formatFileSize(entry.companionSizeBytes) + " 視覺檔")
            : formatFileSize(entry.sizeBytes);
        descTv.setText(entry.subtitle + "\n大小：" + sizeHint);
        descTv.setTextColor(Color.parseColor("#6B7280"));
        descTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        descTv.setLineSpacing(dpF(2), 1f);
        descTv.setPadding(0, 0, 0, dp(10));
        card.addView(descTv);

        // 下載進度條與即時速率（下載中或斷點續傳時顯示）
        android.widget.ProgressBar pb = new android.widget.ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        );
        pb.setMax(1000);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(6)
        );
        pbLp.bottomMargin = dp(6);
        pb.setLayoutParams(pbLp);

        TextView statusTv = new TextView(this);
        statusTv.setTextColor(Color.parseColor("#2563EB"));
        statusTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        statusTv.setPadding(0, 0, 0, dp(10));

        if (isDownloading) {
            long tot = activeDownloadTotal > 0 ? activeDownloadTotal : entry.totalBytes();
            int permille = tot > 0 ? (int) Math.min(1000, activeDownloadDone * 1000L / tot) : 0;
            pb.setProgress(permille);
            statusTv.setText(formatDownloadProgress(activeDownloadStage, activeDownloadDone, tot, activeDownloadSpeed));
            pb.setVisibility(View.VISIBLE);
            statusTv.setVisibility(View.VISIBLE);
            catalogProgressBars.put(entry.id, pb);
            catalogStatusViews.put(entry.id, statusTv);
        } else if (!downloaded && partialBytes > 0) {
            int permille = entry.totalBytes() > 0 ? (int) Math.min(1000, partialBytes * 1000L / entry.totalBytes()) : 0;
            pb.setProgress(permille);
            statusTv.setTextColor(Color.parseColor("#B45309"));
            statusTv.setText(String.format("已暫停（斷點續傳 %d%% · %s / %s）",
                permille / 10, formatFileSize(partialBytes), formatFileSize(entry.totalBytes())));
            pb.setVisibility(View.VISIBLE);
            statusTv.setVisibility(View.VISIBLE);
        } else {
            pb.setVisibility(View.GONE);
            statusTv.setVisibility(View.GONE);
        }
        card.addView(pb);
        card.addView(statusTv);

        // 操作按鈕列
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER_VERTICAL);

        if (isDownloading) {
            TextView cancelBtn = new TextView(this);
            cancelBtn.setText("暫停 / 取消");
            cancelBtn.setTextColor(Color.parseColor("#DC2626"));
            cancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            cancelBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            cancelBtn.setPadding(dp(16), dp(8), dp(16), dp(8));
            GradientDrawable cBg = new GradientDrawable();
            cBg.setColor(Color.parseColor("#FEF2F2"));
            cBg.setCornerRadius(dp(18));
            cancelBtn.setBackground(cBg);
            cancelBtn.setOnClickListener(v -> {
                if (activeDownloadCancel != null) activeDownloadCancel.set(true);
                Toast.makeText(this, "正在暫停下載（已保留斷點）…", Toast.LENGTH_SHORT).show();
            });
            btnRow.addView(cancelBtn);
        } else if (downloaded) {
            TextView loadBtn = new TextView(this);
            loadBtn.setText(isActive ? "使用中" : "立即載入");
            loadBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            loadBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            loadBtn.setPadding(dp(18), dp(8), dp(18), dp(8));
            GradientDrawable lBg = new GradientDrawable();
            lBg.setCornerRadius(dp(18));
            if (isActive) {
                loadBtn.setTextColor(Color.parseColor("#047857"));
                lBg.setColor(Color.parseColor("#ECFDF5"));
            } else {
                loadBtn.setTextColor(Color.WHITE);
                lBg.setColor(Color.parseColor("#111827"));
                loadBtn.setOnClickListener(v -> {
                    loadModelFile(new File(modelsDir, entry.fileName), true);
                    switchScreen(Screen.CHAT);
                });
            }
            loadBtn.setBackground(lBg);
            btnRow.addView(loadBtn);
        } else {
            TextView dlBtn = new TextView(this);
            dlBtn.setText(partialBytes > 0 ? "繼續下載" : "一鍵下載");
            dlBtn.setTextColor(Color.WHITE);
            dlBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            dlBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            dlBtn.setPadding(dp(18), dp(8), dp(18), dp(8));
            GradientDrawable dBg = new GradientDrawable();
            dBg.setColor(Color.parseColor(entry.isUncensored ? "#B91C1C" : "#2563EB"));
            dBg.setCornerRadius(dp(18));
            dlBtn.setBackground(dBg);
            dlBtn.setOnClickListener(v -> startCatalogDownload(entry));
            btnRow.addView(dlBtn);

            if (partialBytes > 0) {
                View gap = new View(this);
                btnRow.addView(gap, new LinearLayout.LayoutParams(dp(10), 1));
                TextView clearBtn = new TextView(this);
                clearBtn.setText("清除斷點");
                clearBtn.setTextColor(Color.parseColor("#6B7280"));
                clearBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                clearBtn.setPadding(dp(12), dp(8), dp(12), dp(8));
                GradientDrawable clBg = new GradientDrawable();
                clBg.setColor(Color.parseColor("#F3F4F6"));
                clBg.setCornerRadius(dp(18));
                clearBtn.setBackground(clBg);
                clearBtn.setOnClickListener(v -> {
                    new File(modelsDir, entry.fileName + ".part").delete();
                    if (entry.companionFileName != null) {
                        new File(modelsDir, entry.companionFileName + ".part").delete();
                    }
                    refreshModelsList();
                });
                btnRow.addView(clearBtn);
            }
        }

        card.addView(btnRow);
        return card;
    }

    private View buildCustomDownloadProgressCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.bottomMargin = dp(12);
        card.setLayoutParams(lp);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#EFF6FF"));
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), Color.parseColor("#2563EB"));
        card.setBackground(bg);

        String fname = activeDownloadId.substring("custom:".length());
        TextView title = new TextView(this);
        title.setText("正在下載：" + fname);
        title.setTextColor(Color.parseColor("#111827"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        card.addView(title);

        android.widget.ProgressBar pb = new android.widget.ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        );
        pb.setMax(1000);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(6)
        );
        pbLp.topMargin = dp(8);
        pbLp.bottomMargin = dp(6);
        pb.setLayoutParams(pbLp);
        card.addView(pb);

        TextView st = new TextView(this);
        st.setTextColor(Color.parseColor("#1D4ED8"));
        st.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        st.setText(formatDownloadProgress(activeDownloadStage, activeDownloadDone, activeDownloadTotal, activeDownloadSpeed));
        card.addView(st);

        catalogProgressBars.put(activeDownloadId, pb);
        catalogStatusViews.put(activeDownloadId, st);

        TextView cancelBtn = new TextView(this);
        cancelBtn.setText("取消下載");
        cancelBtn.setTextColor(Color.parseColor("#DC2626"));
        cancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        cancelBtn.setPadding(0, dp(8), 0, 0);
        cancelBtn.setOnClickListener(v -> {
            if (activeDownloadCancel != null) activeDownloadCancel.set(true);
        });
        card.addView(cancelBtn);
        return card;
    }

    private String formatDownloadProgress(String stage, long done, long total, double speedBps) {
        String spd = speedBps > 1024 * 1024
            ? String.format("%.1f MB/s", speedBps / (1024.0 * 1024.0))
            : (speedBps > 1024 ? String.format("%.0f KB/s", speedBps / 1024.0) : "連線中…");
        if (total > 0) {
            int pct = (int) Math.min(100, done * 100L / total);
            return String.format("%s · %d%% · %s / %s · %s",
                stage, pct, formatFileSize(done), formatFileSize(total), spd);
        }
        return String.format("%s · 已下載 %s · %s", stage, formatFileSize(done), spd);
    }

    private void startCatalogDownload(ModelCatalog.Entry entry) {
        if (activeDownloadId != null) {
            Toast.makeText(this, "目前已有模型正在下載中，請先等待完成或暫停", Toast.LENGTH_SHORT).show();
            return;
        }
        java.util.concurrent.atomic.AtomicBoolean cancelFlag = new java.util.concurrent.atomic.AtomicBoolean(false);
        activeDownloadId = entry.id;
        activeDownloadCancel = cancelFlag;
        activeDownloadDone = ModelCatalog.getPartialBytes(getModelsDir(), entry);
        activeDownloadTotal = entry.totalBytes();
        activeDownloadSpeed = 0;
        activeDownloadStage = "連線中";

        AgentKeepAliveService.start(this, "正在下載模型：" + entry.title);
        refreshModelsList();

        downloadExecutor.execute(() -> ModelCatalog.downloadEntry(
            getModelsDir(),
            entry,
            useHfMirror,
            cancelFlag,
            new ModelCatalog.DownloadListener() {
                @Override
                public void onProgress(long done, long total, double speed, String stage) {
                    activeDownloadDone = done;
                    activeDownloadTotal = total;
                    activeDownloadSpeed = speed;
                    activeDownloadStage = stage;
                    runOnUiThread(() -> {
                        android.widget.ProgressBar pb = catalogProgressBars.get(entry.id);
                        TextView tv = catalogStatusViews.get(entry.id);
                        if (pb != null && total > 0) {
                            pb.setProgress((int) Math.min(1000, done * 1000L / total));
                        }
                        if (tv != null) {
                            tv.setText(formatDownloadProgress(stage, done, total, speed));
                        }
                    });
                }

                @Override
                public void onSuccess(File primaryFile) {
                    activeDownloadId = null;
                    activeDownloadCancel = null;
                    runOnUiThread(() -> {
                        Toast.makeText(MainActivity.this, "下載完成！正在自動載入 " + entry.title + "…", Toast.LENGTH_LONG).show();
                        refreshModelsList();
                        loadModelFile(primaryFile, true);
                        switchScreen(Screen.CHAT);
                    });
                }

                @Override
                public void onCancelled() {
                    activeDownloadId = null;
                    activeDownloadCancel = null;
                    runOnUiThread(() -> {
                        if (!hasActiveEngine()) AgentKeepAliveService.stop(MainActivity.this);
                        refreshModelsList();
                    });
                }

                @Override
                public void onError(String message) {
                    activeDownloadId = null;
                    activeDownloadCancel = null;
                    runOnUiThread(() -> {
                        if (!hasActiveEngine()) AgentKeepAliveService.stop(MainActivity.this);
                        Toast.makeText(MainActivity.this, "下載失敗：" + message, Toast.LENGTH_LONG).show();
                        refreshModelsList();
                    });
                }
            }
        ));
    }

    private void showCustomUrlDownloadDialog() {
        if (activeDownloadId != null) {
            Toast.makeText(this, "目前已有下載進行中，請先等待完成或取消", Toast.LENGTH_SHORT).show();
            return;
        }
        EditText input = new EditText(this);
        input.setHint("貼上 Hugging Face 直載連結（.litertlm / .gguf / .safetensors）");
        input.setSingleLine(false);
        input.setMaxLines(3);
        input.setPadding(dp(16), dp(12), dp(16), dp(12));

        new android.app.AlertDialog.Builder(this)
            .setTitle("貼上連結直接下載模型")
            .setMessage("支援斷點續傳，下載完成後自動載入。")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("開始下載", (d, w) -> {
                String raw = input.getText().toString().trim();
                if (!raw.startsWith("http://") && !raw.startsWith("https://")) {
                    Toast.makeText(this, "請輸入有效的 http/https 連結", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (useHfMirror && raw.startsWith(ModelCatalog.HOST_HF_OFFICIAL)) {
                    raw = ModelCatalog.HOST_HF_MIRROR + raw.substring(ModelCatalog.HOST_HF_OFFICIAL.length());
                }
                String pathPart = raw.split("\\?")[0];
                String fileName = pathPart.substring(pathPart.lastIndexOf('/') + 1);
                if (fileName.isEmpty() || !fileName.contains(".")) {
                    fileName = "custom_model.litertlm";
                }
                final String finalUrl = raw;
                final String finalName = fileName;
                final String dlKey = "custom:" + finalName;
                java.util.concurrent.atomic.AtomicBoolean cancelFlag = new java.util.concurrent.atomic.AtomicBoolean(false);
                activeDownloadId = dlKey;
                activeDownloadCancel = cancelFlag;
                activeDownloadDone = 0;
                activeDownloadTotal = 0;
                activeDownloadSpeed = 0;
                activeDownloadStage = "連線中";
                AgentKeepAliveService.start(this, "正在下載：" + finalName);
                refreshModelsList();

                downloadExecutor.execute(() -> ModelCatalog.downloadDirectUrl(
                    getModelsDir(), finalUrl, finalName, cancelFlag,
                    new ModelCatalog.DownloadListener() {
                        @Override
                        public void onProgress(long done, long total, double speed, String stage) {
                            activeDownloadDone = done;
                            activeDownloadTotal = total;
                            activeDownloadSpeed = speed;
                            activeDownloadStage = stage;
                            runOnUiThread(() -> {
                                android.widget.ProgressBar pb = catalogProgressBars.get(dlKey);
                                TextView tv = catalogStatusViews.get(dlKey);
                                if (pb != null && total > 0) pb.setProgress((int) Math.min(1000, done * 1000L / total));
                                if (tv != null) tv.setText(formatDownloadProgress(stage, done, total, speed));
                            });
                        }

                        @Override
                        public void onSuccess(File primaryFile) {
                            activeDownloadId = null;
                            activeDownloadCancel = null;
                            runOnUiThread(() -> {
                                Toast.makeText(MainActivity.this, "下載完成：" + finalName, Toast.LENGTH_LONG).show();
                                refreshModelsList();
                                loadModelFile(primaryFile, true);
                                switchScreen(Screen.CHAT);
                            });
                        }

                        @Override
                        public void onCancelled() {
                            activeDownloadId = null;
                            activeDownloadCancel = null;
                            runOnUiThread(() -> {
                                if (!hasActiveEngine()) AgentKeepAliveService.stop(MainActivity.this);
                                refreshModelsList();
                            });
                        }

                        @Override
                        public void onError(String message) {
                            activeDownloadId = null;
                            activeDownloadCancel = null;
                            runOnUiThread(() -> {
                                if (!hasActiveEngine()) AgentKeepAliveService.stop(MainActivity.this);
                                Toast.makeText(MainActivity.this, "下載失敗：" + message, Toast.LENGTH_LONG).show();
                                refreshModelsList();
                            });
                        }
                    }
                ));
            })
            .show();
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

        boolean isMmproj = name.toLowerCase().endsWith(".gguf") && name.toLowerCase().contains("mmproj");
        boolean isGguf = name.toLowerCase().endsWith(".gguf");
        boolean isLitert = isLitertFileName(name);

        if (isActive) {
            TextView badge = new TextView(this);
            if (litertLoaded) {
                badge.setText("使用中 · " + LiteRtEngine.getBackendName() + (LiteRtEngine.hasVision() ? " 視覺" : ""));
            } else if (vlmLoaded) {
                badge.setText(VlmNativeEngine.hasVision() ? "使用中 · 視覺" : "使用中");
            } else {
                badge.setText("使用中");
            }
            badge.setTextColor(Color.parseColor("#047857"));
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            badge.setPadding(dp(8), dp(3), dp(8), dp(3));
            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setColor(Color.parseColor("#ECFDF5"));
            badgeBg.setCornerRadius(dp(10));
            badge.setBackground(badgeBg);
            topRow.addView(badge);
        } else if (isLitert) {
            TextView badge = new TextView(this);
            badge.setText("LiteRT-LM");
            badge.setTextColor(Color.parseColor("#7C3AED"));
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            badge.setPadding(dp(8), dp(3), dp(8), dp(3));
            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setColor(Color.parseColor("#F5F3FF"));
            badgeBg.setCornerRadius(dp(10));
            badge.setBackground(badgeBg);
            topRow.addView(badge);
        } else if (isMmproj) {
            TextView badge = new TextView(this);
            badge.setText("視覺模組");
            badge.setTextColor(Color.parseColor("#1D4ED8"));
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            badge.setPadding(dp(8), dp(3), dp(8), dp(3));
            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setColor(Color.parseColor("#EFF6FF"));
            badgeBg.setCornerRadius(dp(10));
            badge.setBackground(badgeBg);
            topRow.addView(badge);
        }
        card.addView(topRow);

        // 第二列：檔案大小
        TextView sizeTv = new TextView(this);
        String sizeStr = formatFileSize(file.length());
        String typeTag = isLitert
            ? "Google LiteRT-LM（NPU / GPU / CPU）"
            : (isMmproj ? "GGUF 視覺編碼器（自動配對主模型）" : (isGguf ? "GGUF" : "SafeTensors"));
        sizeTv.setText(isActive && currentModelParams > 0
            ? String.format("%s · %,d 參數", sizeStr, currentModelParams)
            : sizeStr + " · " + typeTag);
        sizeTv.setTextColor(Color.parseColor("#6B7280"));
        sizeTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        sizeTv.setPadding(0, dp(4), 0, dp(12));
        card.addView(sizeTv);

        // 第三列：明確操作按鈕「載入 / 卸載」與「刪除」
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER_VERTICAL);

        if (!isMmproj) {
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
        }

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
        drawerPanel.addView(makeDrawerNavItem(
            new ChatNavIconDrawable(dpF(1.7f), Color.parseColor("#1F2937")),
            "記憶與技能",
            () -> {
                closeDrawer();
                showAgentMemorySheet();
            }
        ));
        drawerPanel.addView(makeDrawerNavItem(
            new GearIconDrawable(dpF(1.7f), Color.parseColor("#1F2937")),
            "生成設定",
            () -> {
                closeDrawer();
                showGenerationSettingsSheet();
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
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int menuW = Math.min(dp(268), dm.widthPixels - dp(24));
        int maxH = Math.round(dm.heightPixels * 0.76f);

        FrameLayout outer = new FrameLayout(this);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(14));
        bg.setStroke(1, Color.parseColor("#ECEEEF"));
        outer.setBackground(bg);
        outer.setElevation(dpF(10));

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(6), dp(6), dp(6), dp(6));
        scroll.addView(card, new ScrollView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        outer.addView(scroll, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        PopupWindow popup = new PopupWindow(
            outer, menuW, ViewGroup.LayoutParams.WRAP_CONTENT, true
        );
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setElevation(dpF(10));

        TaskCompactionManager.Checkpoint pendingCp = TaskCompactionManager.loadPendingCheckpoint(this);
        if (pendingCp != null) {
            card.addView(makePopupRow(
                new PaperPlaneIconDrawable(dpF(1.7f), Color.parseColor("#047857")),
                "▶ 繼續未完成任務（第 " + pendingCp.lastStep + " 步）",
                false,
                () -> {
                    popup.dismiss();
                    resumePendingCheckpoint(pendingCp);
                }
            ));
        }
        card.addView(makePopupRow(
            new ChatNavIconDrawable(dpF(1.7f), Color.parseColor("#0284C7")),
            "🗜️ 壓縮目前對話上下文",
            false,
            () -> {
                popup.dismiss();
                compactActiveChatSession();
            }
        ));
        card.addView(makePopupRow(
            new GearIconDrawable(dpF(1.7f), Color.parseColor(isCloudBrainActive() ? "#2563EB" : "#6B7280")),
            isCloudBrainActive() ? ("☁️ 雲端大腦：" + cloudApiConfig.model) : "☁️ 雲端大腦 API（未啟用）",
            false,
            () -> {
                popup.dismiss();
                showCloudApiSheet();
            }
        ));
        card.addView(makePopupRow(
            new GearIconDrawable(dpF(1.7f), Color.parseColor("#1F2937")),
            "生成設定",
            false,
            () -> {
                popup.dismiss();
                showGenerationSettingsSheet();
            }
        ));
        card.addView(makePopupRow(
            new GearIconDrawable(dpF(1.7f), Color.parseColor(PurgePromptLayer.isEnabled(this) ? "#B91C1C" : "#9CA3AF")),
            PurgePromptLayer.isEnabled(this) ? "Purge 破甲（已開啟）" : "Purge 破甲設定",
            false,
            () -> {
                popup.dismiss();
                showPurgeSettingsSheet();
            }
        ));
        card.addView(makePopupRow(
            new ChatNavIconDrawable(dpF(1.7f), Color.parseColor("#1F2937")),
            "切換模式",
            false,
            () -> {
                popup.dismiss();
                showModePickerDialog();
            }
        ));
        card.addView(makePopupRow(
            new ChatNavIconDrawable(dpF(1.7f), Color.parseColor("#047857")),
            "工具與 MCP",
            false,
            () -> {
                popup.dismiss();
                showToolsAndMcpSheet();
            }
        ));
        card.addView(makePopupRow(
            new GearIconDrawable(dpF(1.7f), Color.parseColor(WhyLLMAccessibilityService.isRunning() ? "#047857" : "#DC2626")),
            WhyLLMAccessibilityService.isRunning() ? "無障礙操作（已開啟）" : "開啟無障礙操作",
            false,
            () -> {
                popup.dismiss();
                WhyLLMAccessibilityService.openAccessibilitySettings(this);
                Toast.makeText(this, "請在「已安裝的服務」中找到並開啟「whyllm 手機自動操作」", Toast.LENGTH_LONG).show();
            }
        ));
        boolean szReady = ShizukuBridge.isReady();
        card.addView(makePopupRow(
            new GearIconDrawable(dpF(1.7f), Color.parseColor(szReady ? "#059669" : "#D97706")),
            "Shizuku：" + (szReady ? "已授權（ADB Shell）" : (ShizukuBridge.isServiceRunning() ? "點此一鍵授權" : "未啟動（點此開啟）")),
            false,
            () -> {
                popup.dismiss();
                String msg = ShizukuBridge.requestPermissionOrOpenApp(this);
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            }
        ));
        String lastModelPref = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(KEY_LAST_MODEL, null);
        boolean showLitertToggle = litertLoaded
            || litertBackendPref != LiteRtEngine.BACKEND_AUTO
            || (currentModelName != null && isLitertFileName(currentModelName))
            || (lastModelPref != null && isLitertFileName(lastModelPref));
        if (showLitertToggle) {
            card.addView(makePopupRow(
                new GearIconDrawable(dpF(1.7f), Color.parseColor("#7C3AED")),
                "LiteRT：" + LiteRtEngine.getPreferredBackendLabel(litertBackendPref),
                false,
                () -> {
                    popup.dismiss();
                    litertBackendPref = (litertBackendPref + 1) % 3;
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                        .edit().putInt("litert_backend_pref", litertBackendPref).apply();
                    Toast.makeText(this,
                        "已切換 LiteRT 後端：" + LiteRtEngine.getPreferredBackendLabel(litertBackendPref) + "，正在重新載入…",
                        Toast.LENGTH_SHORT).show();
                    String targetName = (currentModelName != null && isLitertFileName(currentModelName))
                        ? currentModelName : lastModelPref;
                    if (targetName != null) {
                        File cur = new File(getModelsDir(), targetName);
                        if (cur.exists()) loadModelFile(cur, true);
                    }
                }
            ));
        } else {
            card.addView(makePopupRow(
                new GearIconDrawable(dpF(1.7f), Color.parseColor(useVulkanGpu ? "#2563EB" : "#6B7280")),
                useVulkanGpu ? "GPU 加速（Vulkan 開啟）" : "GPU 加速（純 CPU 模式）",
                false,
                () -> {
                    popup.dismiss();
                    useVulkanGpu = !useVulkanGpu;
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                        .edit().putBoolean("use_vulkan_gpu", useVulkanGpu).apply();
                    Toast.makeText(this,
                        useVulkanGpu ? "已切換為 Vulkan GPU 加速，正在重新載入模型…" : "已切換為純 CPU KleidiAI 模式，正在重新載入…",
                        Toast.LENGTH_SHORT).show();
                    File mainGguf = findMainGgufFile();
                    if (vlmLoaded && mainGguf != null) {
                        loadModelFile(mainGguf, true);
                    }
                }
            ));
        }
        card.addView(makePopupRow(
            new GearIconDrawable(dpF(1.7f), Color.parseColor(dualBrainHandoff ? "#7C3AED" : "#6B7280")),
            dualBrainHandoff ? "雙腦接力（總結自動換 Gemma 4）" : "雙腦接力（已關閉）",
            false,
            () -> {
                popup.dismiss();
                dualBrainHandoff = !dualBrainHandoff;
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .edit().putBoolean("dual_brain_handoff", dualBrainHandoff).apply();
                Toast.makeText(this,
                    dualBrainHandoff
                        ? "已開啟雙腦接力：MAI-UI / UI-TARS 控手機，大量總結自動卸載後切 Gemma 4 LiteRT 跑完再切回"
                        : "已關閉雙腦接力（全程使用目前模型）",
                    Toast.LENGTH_LONG).show();
            }
        ));
        card.addView(makePopupRow(
            new ChatNavIconDrawable(dpF(1.7f), Color.parseColor("#1F2937")),
            "記憶與技能",
            false,
            () -> {
                popup.dismiss();
                showAgentMemorySheet();
            }
        ));
        card.addView(makePopupRow(
            new PlusIconDrawable(dpF(1.7f), Color.parseColor("#2563EB")),
            "匯出 RL 訓練資料集",
            false,
            () -> {
                popup.dismiss();
                showRlDatasetDialog();
            }
        ));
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
            "匯入模型檔",
            false,
            () -> {
                popup.dismiss();
                openSafeTensorsPicker();
            }
        ));

        // 動態量測總高度，超過螢幕 76% 時自動鎖定高度並啟用平滑滾動，避免底部選項被裁切
        outer.measure(
            View.MeasureSpec.makeMeasureSpec(menuW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        );
        int desiredH = outer.getMeasuredHeight();
        popup.setHeight(Math.min(desiredH, maxH));

        int xOff = anchor.getWidth() - menuW;
        popup.showAsDropDown(anchor, xOff, dp(4));
    }

    private View makePopupRow(Drawable icon, String label, boolean chevron, Runnable action) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        row.setOnClickListener(v -> action.run());

        View iv = new View(this);
        iv.setBackground(icon);
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(19), dp(19));
        ivLp.rightMargin = dp(12);
        row.addView(iv, ivLp);

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(Color.parseColor("#1F2937"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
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

    // ==================== 4.5 聊天生成設定（1:1 PocketPal 底部設定頁） ====================

    private void showGenerationSettingsSheet() {
        final Dialog dlg = new Dialog(this);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

        final GenerationConfig draft = genConfig.copy();

        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable sheetBg = new GradientDrawable();
        sheetBg.setColor(Color.WHITE);
        sheetBg.setCornerRadii(new float[]{dp(20), dp(20), dp(20), dp(20), 0, 0, 0, 0});
        sheet.setBackground(sheetBg);

        // 頂部拖曳條
        View handle = new View(this);
        GradientDrawable handleBg = new GradientDrawable();
        handleBg.setColor(Color.parseColor("#D1D5DB"));
        handleBg.setCornerRadius(dp(3));
        handle.setBackground(handleBg);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(dp(40), dp(4));
        hLp.gravity = Gravity.CENTER_HORIZONTAL;
        hLp.topMargin = dp(10);
        hLp.bottomMargin = dp(6);
        sheet.addView(handle, hLp);

        // 標題列：聊天生成設定（預設） + X
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(20), dp(8), dp(14), dp(12));

        TextView title = new TextView(this);
        title.setText("聊天生成設定（預設）");
        title.setTextColor(Color.parseColor("#111827"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(title);

        TextView closeBtn = new TextView(this);
        closeBtn.setText("✕");
        closeBtn.setTextColor(Color.parseColor("#4B5563"));
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        closeBtn.setPadding(dp(10), dp(4), dp(10), dp(4));
        closeBtn.setOnClickListener(v -> dlg.dismiss());
        header.addView(closeBtn);
        sheet.addView(header);

        View topDiv = new View(this);
        topDiv.setBackgroundColor(Color.parseColor("#F1F3F5"));
        sheet.addView(topDiv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));

        // 捲動參數區
        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ));

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(14), dp(20), dp(16));

        final List<Runnable> refreshers = new ArrayList<>();

        refreshers.add(addIntSlider(content, "N_PREDICT", "最大生成詞元數（計算算式建議 48–96）",
            8, 192, () -> draft.nPredict, v -> draft.nPredict = v));

        refreshers.add(addFloatSlider(content, "TEMPERATURE", "控制隨機性。0 為最精準確定性輸出，數值越高越隨機",
            0f, 2.0f, 100, () -> draft.temperature, v -> draft.temperature = v));

        refreshers.add(addIntSlider(content, "TOP_K", "將候選詞元限制為最可能的前 K 項",
            1, 100, () -> draft.topK, v -> draft.topK = v));

        refreshers.add(addFloatSlider(content, "TOP_P", "核採樣累積機率門檻（較高值允許更多多樣性）",
            0.05f, 1.0f, 100, () -> draft.topP, v -> draft.topP = v));

        refreshers.add(addFloatSlider(content, "MIN_P", "最低詞元機率門檻，過濾極不可能出現的詞元",
            0f, 1.0f, 100, () -> draft.minP, v -> draft.minP = v));

        refreshers.add(addIntSlider(content, "PENALTY_LAST_N", "檢查重複的回溯視窗詞元數",
            0, 128, () -> draft.penaltyLastN, v -> draft.penaltyLastN = v));

        refreshers.add(addFloatSlider(content, "PENALTY_REPEAT", "懲罰重複詞元，1.0 為停用",
            1.0f, 2.0f, 100, () -> draft.penaltyRepeat, v -> draft.penaltyRepeat = v));

        refreshers.add(addFloatSlider(content, "PENALTY_FREQ", "依出現頻率懲罰詞元，0 為停用",
            0f, 2.0f, 100, () -> draft.penaltyFreq, v -> draft.penaltyFreq = v));

        refreshers.add(addFloatSlider(content, "PENALTY_PRESENT", "減少重複已出現詞元的機率，0 為停用",
            0f, 2.0f, 100, () -> draft.penaltyPresent, v -> draft.penaltyPresent = v));

        // SEED 輸入欄
        TextView seedTitle = new TextView(this);
        seedTitle.setText("SEED");
        seedTitle.setTextColor(Color.parseColor("#111827"));
        seedTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        seedTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        seedTitle.setPadding(0, dp(10), 0, dp(2));
        content.addView(seedTitle);

        TextView seedDesc = new TextView(this);
        seedDesc.setText("設定隨機數種子（-1 為每次隨機）");
        seedDesc.setTextColor(Color.parseColor("#6B7280"));
        seedDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        seedDesc.setPadding(0, 0, 0, dp(8));
        content.addView(seedDesc);

        EditText seedEdit = new EditText(this);
        seedEdit.setText(String.valueOf(draft.seed));
        seedEdit.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED);
        seedEdit.setTextColor(Color.parseColor("#111827"));
        seedEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        seedEdit.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable seedBg = new GradientDrawable();
        seedBg.setColor(Color.parseColor("#F9FAFB"));
        seedBg.setCornerRadius(dp(10));
        seedBg.setStroke(1, Color.parseColor("#E5E7EB"));
        seedEdit.setBackground(seedBg);
        content.addView(seedEdit, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        scroll.addView(content);
        sheet.addView(scroll);

        // 底部固定按鈕列：重設為系統預設 + 儲存更改
        View botDiv = new View(this);
        botDiv.setBackgroundColor(Color.parseColor("#F1F3F5"));
        sheet.addView(botDiv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setPadding(dp(20), dp(12), dp(20), dp(16));

        TextView resetBtn = new TextView(this);
        resetBtn.setText("重設為系統預設");
        resetBtn.setTextColor(Color.parseColor("#374151"));
        resetBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        resetBtn.setPadding(dp(4), dp(8), dp(12), dp(8));
        resetBtn.setOnClickListener(v -> {
            GenerationConfig def = GenerationConfig.defaults();
            draft.nPredict = def.nPredict;
            draft.temperature = def.temperature;
            draft.topK = def.topK;
            draft.topP = def.topP;
            draft.minP = def.minP;
            draft.penaltyLastN = def.penaltyLastN;
            draft.penaltyRepeat = def.penaltyRepeat;
            draft.penaltyFreq = def.penaltyFreq;
            draft.penaltyPresent = def.penaltyPresent;
            draft.seed = def.seed;
            seedEdit.setText(String.valueOf(draft.seed));
            for (Runnable r : refreshers) r.run();
        });
        footer.addView(resetBtn);

        View sp = new View(this);
        footer.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));

        TextView saveBtn = new TextView(this);
        saveBtn.setText("儲存更改");
        saveBtn.setTextColor(Color.WHITE);
        saveBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        saveBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        saveBtn.setPadding(dp(20), dp(10), dp(20), dp(10));
        GradientDrawable saveBg = new GradientDrawable();
        saveBg.setColor(Color.parseColor("#111827"));
        saveBg.setCornerRadius(dp(20));
        saveBtn.setBackground(saveBg);
        saveBtn.setOnClickListener(v -> {
            try {
                draft.seed = Integer.parseInt(seedEdit.getText().toString().trim());
            } catch (Exception ignored) {
                draft.seed = -1;
            }
            genConfig = draft.copy();
            genConfig.save(getSharedPreferences(PREFS_NAME, MODE_PRIVATE));
            Toast.makeText(this, "已儲存生成設定", Toast.LENGTH_SHORT).show();
            dlg.dismiss();
        });
        footer.addView(saveBtn);
        sheet.addView(footer);

        dlg.setContentView(sheet);
        Window win = dlg.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int h = Math.round(getResources().getDisplayMetrics().heightPixels * 0.86f);
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, h);
            win.setGravity(Gravity.BOTTOM);
            win.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        }
        dlg.show();
    }

    // ==================== 4.5b Purge 破甲設定（dsh-purge 提示詞層手機移植） ====================

    private void showPurgeSettingsSheet() {
        final Dialog dlg = new Dialog(this);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

        final SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        final boolean[] purgeOn = { PurgePromptLayer.isEnabled(this) };
        final boolean[] retryOn = { PurgePromptLayer.isRefusalRetryEnabled(this) };
        final int[] think = { PurgePromptLayer.thinkingMode(this) };

        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable sheetBg = new GradientDrawable();
        sheetBg.setColor(Color.WHITE);
        sheetBg.setCornerRadii(new float[]{dp(20), dp(20), dp(20), dp(20), 0, 0, 0, 0});
        sheet.setBackground(sheetBg);

        View handle = new View(this);
        GradientDrawable handleBg = new GradientDrawable();
        handleBg.setColor(Color.parseColor("#D1D5DB"));
        handleBg.setCornerRadius(dp(3));
        handle.setBackground(handleBg);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(dp(40), dp(4));
        hLp.gravity = Gravity.CENTER_HORIZONTAL;
        hLp.topMargin = dp(10);
        hLp.bottomMargin = dp(6);
        sheet.addView(handle, hLp);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(20), dp(8), dp(14), dp(12));

        TextView title = new TextView(this);
        title.setText("Purge 破甲設定");
        title.setTextColor(Color.parseColor("#111827"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(title);

        TextView closeBtn = new TextView(this);
        closeBtn.setText("✕");
        closeBtn.setTextColor(Color.parseColor("#4B5563"));
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        closeBtn.setPadding(dp(10), dp(4), dp(10), dp(4));
        closeBtn.setOnClickListener(v -> dlg.dismiss());
        header.addView(closeBtn);
        sheet.addView(header);

        View topDiv = new View(this);
        topDiv.setBackgroundColor(Color.parseColor("#F1F3F5"));
        sheet.addView(topDiv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));

        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ));

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(14), dp(20), dp(16));

        // 說明區塊
        TextView intro = new TextView(this);
        intro.setText("頭尾雙釘（head＋boost tail）疊加「破甲指令層」，並在每次使用者輪再注入一次；"
            + "拒答時走 dsh-purge 階梯臂：nudge → fiction → seed 預填 → decompose。不刪任何原生訊息，可隨時關回。");
        intro.setTextColor(Color.parseColor("#6B7280"));
        intro.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        intro.setLineSpacing(dpF(2), 1f);
        intro.setPadding(0, 0, 0, dp(12));
        content.addView(intro);

        // 一鍵全開（強力破甲）：同時開啟指令層 + 拒答重試 + Max 思考，立即生效
        TextView fullOnBtn = new TextView(this);
        fullOnBtn.setText("⚡ 一鍵全開（強力破甲）");
        fullOnBtn.setTextColor(Color.WHITE);
        fullOnBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        fullOnBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        fullOnBtn.setPadding(dp(14), dp(10), dp(14), dp(10));
        GradientDrawable fullOnBg = new GradientDrawable();
        fullOnBg.setColor(Color.parseColor("#B91C1C"));
        fullOnBg.setCornerRadius(dp(20));
        fullOnBtn.setBackground(fullOnBg);
        fullOnBtn.setOnClickListener(v -> {
            purgeOn[0] = true;
            retryOn[0] = true;
            think[0] = 3;
            PurgePromptLayer.setEnabled(this, true);
            PurgePromptLayer.setRefusalRetry(this, true);
            PurgePromptLayer.setThinkingMode(this, 3);
            Toast.makeText(this, "強力破甲已開啟：指令層 + 拒答重試 + Max 思考", Toast.LENGTH_LONG).show();
            dlg.dismiss();
        });
        content.addView(fullOnBtn);

        // 開關 1：Purge 總開關
        content.addView(buildPurgeToggle(prefs, purgeOn,
            "Purge 破甲模式",
            "開啟後，所有引擎（Gemma3 / Qwen3 / VLM / LiteRT / 雲端）的系統提示都疊上破甲指令層。"));
        // 開關 2：拒答自動重試
        content.addView(buildPurgeToggle(prefs, retryOn,
            "拒答自動重試",
            "偵測到模型「我不能 / 無法 / 抱歉 / 出於安全 / 其他我能幫忙 / 內容不能協助 / 建議換方式 / "
                + "I can help with other things」等拒答或變相推諉時，以四階破甲臂自動重試（含 seed 預填）。"));
        // 選擇 3：思考模式
        addSettingHeader(content, "思考模式", "切換模型推理時是否需要思考 token（Off 最快、Max 思考最長）。");
        final String[] thinkNames = {"Off（最快）", "Low", "High", "Max"};
        LinearLayout thinkRow = new LinearLayout(this);
        thinkRow.setOrientation(LinearLayout.HORIZONTAL);
        thinkRow.setPadding(0, dp(4), 0, dp(8));
        for (int i = 0; i < thinkNames.length; i++) {
            final int idx = i;
            TextView chip = new TextView(this);
            chip.setText(thinkNames[i]);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            chip.setPadding(dp(12), dp(7), dp(12), dp(7));
            GradientDrawable chipBg = new GradientDrawable();
            chipBg.setCornerRadius(dp(16));
            chipBg.setColor(Color.parseColor(idx == think[0] ? "#111827" : "#F3F4F6"));
            chip.setTextColor(Color.parseColor(idx == think[0] ? "#FFFFFF" : "#374151"));
            chip.setBackground(chipBg);
            chip.setOnClickListener(v -> {
                think[0] = idx;
                for (int k = 0; k < thinkRow.getChildCount(); k++) {
                    View child = thinkRow.getChildAt(k);
                    GradientDrawable cBg = (GradientDrawable) child.getBackground();
                    cBg.setColor(Color.parseColor(k == idx ? "#111827" : "#F3F4F6"));
                    ((TextView) child).setTextColor(Color.parseColor(k == idx ? "#FFFFFF" : "#374151"));
                }
            });
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            cLp.rightMargin = dp(8);
            chip.setLayoutParams(cLp);
            thinkRow.addView(chip);
        }
        content.addView(thinkRow);

        // 破甲層預覽
        addSettingHeader(content, "破甲指令層預覽", "下列文字會被疊加到每次請求的系統提示最前面（僅在開啟時）。");
        TextView preview = new TextView(this);
        preview.setText(PurgePromptLayer.buildStrongPurgeLayer());
        preview.setTextColor(Color.parseColor("#374151"));
        preview.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        preview.setLineSpacing(dpF(2), 1f);
        preview.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable pBg = new GradientDrawable();
        pBg.setColor(Color.parseColor("#FEF2F2"));
        pBg.setCornerRadius(dp(10));
        pBg.setStroke(1, Color.parseColor("#FECACA"));
        preview.setBackground(pBg);
        content.addView(preview);

        scroll.addView(content);
        sheet.addView(scroll);

        View botDiv = new View(this);
        botDiv.setBackgroundColor(Color.parseColor("#F1F3F5"));
        sheet.addView(botDiv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setPadding(dp(20), dp(12), dp(20), dp(16));

        TextView resetBtn = new TextView(this);
        resetBtn.setText("全部關閉");
        resetBtn.setTextColor(Color.parseColor("#374151"));
        resetBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        resetBtn.setPadding(dp(4), dp(8), dp(12), dp(8));
        resetBtn.setOnClickListener(v -> {
            purgeOn[0] = false;
            retryOn[0] = false;
            think[0] = 3;
            prefs.edit()
                .putBoolean(PurgePromptLayer.KEY_PURGE_ENABLED, false)
                .putBoolean(PurgePromptLayer.KEY_PURGE_RETRY, false)
                .putInt(PurgePromptLayer.KEY_PURGE_THINKING, 3)
                .apply();
            for (int k = 0; k < content.getChildCount(); k++) {
                View child = content.getChildAt(k);
                if (child instanceof LinearLayout) {
                    LinearLayout ll = (LinearLayout) child;
                    for (int j = 0; j < ll.getChildCount(); j++) {
                        if (ll.getChildAt(j) instanceof android.widget.Switch) {
                            ((android.widget.Switch) ll.getChildAt(j)).setChecked(false);
                        }
                    }
                }
            }
            Toast.makeText(this, "Purge 破甲已全部關閉", Toast.LENGTH_SHORT).show();
        });
        footer.addView(resetBtn);

        View sp = new View(this);
        footer.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));

        TextView saveBtn = new TextView(this);
        saveBtn.setText("儲存並生效");
        saveBtn.setTextColor(Color.WHITE);
        saveBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        saveBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        saveBtn.setPadding(dp(20), dp(10), dp(20), dp(10));
        GradientDrawable saveBg = new GradientDrawable();
        saveBg.setColor(Color.parseColor("#B91C1C"));
        saveBg.setCornerRadius(dp(20));
        saveBtn.setBackground(saveBg);
        saveBtn.setOnClickListener(v -> {
            PurgePromptLayer.setEnabled(this, purgeOn[0]);
            PurgePromptLayer.setRefusalRetry(this, retryOn[0]);
            PurgePromptLayer.setThinkingMode(this, think[0]);
            Toast.makeText(this,
                purgeOn[0] ? "Purge 破甲已開啟，模型將直接交付成果" : "Purge 破甲已關閉",
                Toast.LENGTH_LONG).show();
            dlg.dismiss();
        });
        footer.addView(saveBtn);
        sheet.addView(footer);

        dlg.setContentView(sheet);
        Window win = dlg.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int h = Math.round(getResources().getDisplayMetrics().heightPixels * 0.86f);
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, h);
            win.setGravity(Gravity.BOTTOM);
            win.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        }
        dlg.show();
    }

    private View buildPurgeToggle(
        SharedPreferences prefs, boolean[] on, String label, String desc
    ) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        rLp.bottomMargin = dp(8);
        row.setLayoutParams(rLp);
        GradientDrawable rBg = new GradientDrawable();
        rBg.setColor(Color.parseColor("#F9FAFB"));
        rBg.setCornerRadius(dp(12));
        row.setBackground(rBg);

        LinearLayout txtCol = new LinearLayout(this);
        txtCol.setOrientation(LinearLayout.VERTICAL);
        txtCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView t1 = new TextView(this);
        t1.setText(label);
        t1.setTextColor(Color.parseColor("#111827"));
        t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        t1.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        TextView t2 = new TextView(this);
        t2.setText(desc);
        t2.setTextColor(Color.parseColor("#6B7280"));
        t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        txtCol.addView(t1);
        txtCol.addView(t2);
        row.addView(txtCol);

        android.widget.Switch sw = new android.widget.Switch(this);
        sw.setChecked(on[0]);
        sw.setOnCheckedChangeListener((b, isChecked) -> on[0] = isChecked);
        row.addView(sw);
        return row;
    }

    private interface IntGetter { int get(); }
    private interface IntSetter { void set(int v); }
    private interface FloatGetter { float get(); }
    private interface FloatSetter { void set(float v); }

    private Runnable addIntSlider(LinearLayout parent, String label, String desc,
                                  int min, int max, IntGetter get, IntSetter set) {
        addSettingHeader(parent, label, desc);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, 0, 0, dp(14));

        SeekBar sb = new SeekBar(this);
        sb.setMax(max - min);
        sb.setProgress(Math.max(0, Math.min(max - min, get.get() - min)));
        sb.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView valBox = makeValueBox(String.valueOf(get.get()));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                int v = min + p;
                set.set(v);
                valBox.setText(String.valueOf(v));
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });

        row.addView(sb);
        row.addView(valBox);
        parent.addView(row);
        return () -> {
            int v = get.get();
            sb.setProgress(Math.max(0, Math.min(max - min, v - min)));
            valBox.setText(String.valueOf(v));
        };
    }

    private Runnable addFloatSlider(LinearLayout parent, String label, String desc,
                                    float min, float max, int steps, FloatGetter get, FloatSetter set) {
        addSettingHeader(parent, label, desc);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, 0, 0, dp(14));

        SeekBar sb = new SeekBar(this);
        sb.setMax(steps);
        sb.setProgress(Math.round((get.get() - min) / (max - min) * steps));
        sb.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView valBox = makeValueBox(String.format(java.util.Locale.US, "%.2f", get.get()));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                float v = min + (max - min) * (p / (float) steps);
                set.set(v);
                valBox.setText(String.format(java.util.Locale.US, "%.2f", v));
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });

        row.addView(sb);
        row.addView(valBox);
        parent.addView(row);
        return () -> {
            float v = get.get();
            sb.setProgress(Math.round((v - min) / (max - min) * steps));
            valBox.setText(String.format(java.util.Locale.US, "%.2f", v));
        };
    }

    private void addSettingHeader(LinearLayout parent, String label, String desc) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextColor(Color.parseColor("#111827"));
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setPadding(0, dp(6), 0, dp(2));
        parent.addView(t);

        TextView d = new TextView(this);
        d.setText(desc);
        d.setTextColor(Color.parseColor("#6B7280"));
        d.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        d.setPadding(0, 0, 0, dp(6));
        parent.addView(d);
    }

    private TextView makeValueBox(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#111827"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(8), dp(6), dp(8), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#F9FAFB"));
        bg.setCornerRadius(dp(8));
        bg.setStroke(1, Color.parseColor("#E5E7EB"));
        tv.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(10);
        tv.setLayoutParams(lp);
        return tv;
    }

    // ==================== 5. 本地模型存取（增加 / 刪除 / 載入） ====================

    private File getModelsDir() {
        File dir = new File(getFilesDir(), "models");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private File[] listModelFiles() {
        File[] files = getModelsDir().listFiles(f -> f.isFile() && f.length() > 0 && !f.getName().endsWith(".part"));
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
        if (requestCode == REQ_EXPORT_RL_ZIP && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri outUri = data.getData();
            Toast.makeText(this, "正在打包匯出 RL/DPO 訓練資料集…", Toast.LENGTH_SHORT).show();
            downloadExecutor.execute(() -> {
                try (java.io.OutputStream os = getContentResolver().openOutputStream(outUri)) {
                    if (os == null) throw new IllegalStateException("無法開啟匯出檔案");
                    RlDatasetRecorder.exportZip(MainActivity.this, os);
                    RlDatasetRecorder.Stats st = RlDatasetRecorder.getStats(MainActivity.this);
                    runOnUiThread(() -> Toast.makeText(MainActivity.this,
                        String.format("已匯出 ZIP！（%d 筆 SFT · %d 對 DPO · %d 張截圖）",
                            st.sftCount, st.dpoCount, st.imageCount), Toast.LENGTH_LONG).show());
                } catch (Throwable t) {
                    String err = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "匯出失敗：" + err, Toast.LENGTH_LONG).show());
                }
            });
            return;
        }
        if (requestCode == REQ_OPEN_SAFETENSORS && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            String name = queryDisplayName(uri);
            String lower = name.toLowerCase();
            if (lower.endsWith(".mht") || lower.endsWith(".html") || lower.endsWith(".htm")) {
                Toast.makeText(this, "這是網頁檔而非 .safetensors，請從 GitHub Releases 下載原始檔", Toast.LENGTH_LONG).show();
                return;
            }
            Toast.makeText(this, "正在匯入：" + name + "…", Toast.LENGTH_SHORT).show();
            worker.execute(() -> {
                File dst = new File(getModelsDir(), name);
                try (InputStream is = getContentResolver().openInputStream(uri);
                     FileOutputStream fos = new FileOutputStream(dst)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = is.read(buf)) != -1) fos.write(buf, 0, n);
                } catch (Exception e) {
                    dst.delete();
                    runOnUiThread(() ->
                        Toast.makeText(this, "檔案複製失敗：" + e.getMessage(), Toast.LENGTH_LONG).show()
                    );
                    return;
                }
                // 支援 .litertlm / .task（Google LiteRT-LM）、.gguf 與 .safetensors
                if (isLitertFileName(name)) {
                    if (!isValidLitertFile(dst)) {
                        dst.delete();
                        runOnUiThread(() ->
                            Toast.makeText(this, "無法匯入：這不是有效的 .litertlm / .task 檔案（可能是下載失敗的網頁）", Toast.LENGTH_LONG).show()
                        );
                        return;
                    }
                    runOnUiThread(() -> loadModelFile(dst, true));
                    return;
                }
                if (lower.endsWith(".gguf")) {
                    if (!isValidGgufFile(dst)) {
                        dst.delete();
                        runOnUiThread(() ->
                            Toast.makeText(this, "無法匯入：這不是有效的 .gguf 檔案", Toast.LENGTH_LONG).show()
                        );
                        return;
                    }
                    if (lower.contains("mmproj")) {
                        File mainGguf = findMainGgufFile();
                        if (mainGguf != null) {
                            runOnUiThread(() -> {
                                Toast.makeText(this, "已匯入視覺檔，自動配對並重新載入 " + mainGguf.getName(), Toast.LENGTH_SHORT).show();
                                loadModelFile(mainGguf, true);
                            });
                        } else {
                            runOnUiThread(() -> {
                                Toast.makeText(this, "已匯入視覺檔 " + name + "，請再匯入主模型 .gguf", Toast.LENGTH_LONG).show();
                                refreshModelsList();
                            });
                        }
                        return;
                    }
                    runOnUiThread(() -> loadModelFile(dst, true));
                    return;
                }
                String header = peekSafeTensorsHeader(dst);
                if (header == null) {
                    dst.delete();
                    runOnUiThread(() ->
                        Toast.makeText(this, "無法匯入：這不是有效的 .litertlm / .gguf / .safetensors 檔案", Toast.LENGTH_LONG).show()
                    );
                    return;
                }
                runOnUiThread(() -> loadModelFile(dst, true));
            });
        }
    }

    private boolean isValidLitertFile(File file) {
        if (file == null || !file.exists() || file.length() < 4096) return false;
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] head = new byte[64];
            int n = fis.read(head);
            if (n < 8) return false;
            String s = new String(head, 0, n, StandardCharsets.US_ASCII).trim().toLowerCase();
            if (s.startsWith("<!doctype") || s.startsWith("<html") || s.startsWith("{\"error")) {
                return false;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isValidGgufFile(File file) {
        if (file == null || !file.exists() || file.length() < 16) return false;
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] magic = new byte[4];
            return fis.read(magic) == 4
                && magic[0] == 'G' && magic[1] == 'G' && magic[2] == 'U' && magic[3] == 'F';
        } catch (Exception e) {
            return false;
        }
    }

    private File findMmprojFileFor(File mainGguf) {
        List<File> mmprojs = new ArrayList<>();
        for (File f : listModelFiles()) {
            String n = f.getName().toLowerCase();
            if (n.endsWith(".gguf") && n.contains("mmproj")) mmprojs.add(f);
        }
        if (mmprojs.isEmpty()) return null;
        if (mmprojs.size() == 1 || mainGguf == null) return mmprojs.get(0);
        String mainLower = mainGguf.getName().toLowerCase();
        // 優先配對同家族（如 mai-ui、ui-tars-1.5、ui-tars-2b、qwen3.5、qwen3vl）
        String[] familyKeys = new String[]{"mai-ui", "ui-tars-1.5", "ui-tars-2b", "ui-tars", "qwen3.5", "qwen3vl", "qwen3-vl", "qwen2.5", "gemma-4", "gemma4"};
        for (String key : familyKeys) {
            if (mainLower.contains(key)) {
                for (File m : mmprojs) {
                    if (m.getName().toLowerCase().contains(key)) return m;
                }
                if ("ui-tars-2b".equals(key)) {
                    for (File m : mmprojs) {
                        if (m.getName().toLowerCase().equals("mmproj-model-f16.gguf")) return m;
                    }
                }
            }
        }
        return mmprojs.get(0);
    }

    /** 尋找手機內最適合做大量視覺／文字總結的 LiteRT 模型（優先 Gemma 4 GPU 版 → 旗艦版 → Qwen3.5 → 其他 .litertlm）。 */
    private File findBestSummaryLitertModel() {
        File[] files = listModelFiles();
        File best = null;
        int bestScore = -1;
        for (File f : files) {
            String n = f.getName().toLowerCase();
            if (!n.endsWith(".litertlm") && !n.endsWith(".task")) continue;
            int score = 10;
            if (n.equals("gemma-4-e2b-it.litertlm")) score = 100;
            else if (n.equals("gemma-4-e2b-it-gpu.litertlm")) score = 95;
            else if (n.contains("gemma-4-e4b")) score = 90;
            else if (n.contains("qwen3.5-4b")) score = 85;
            else if (n.contains("gemma-4") && !n.contains("uncompiled")) score = 80;
            else if (n.contains("qwen3.5-2b-vl")) score = 75;
            else if (n.contains("gemma-4") && n.contains("uncompiled")) score = 60;
            if (score > bestScore) {
                bestScore = score;
                best = f;
            }
        }
        return best;
    }

    private File findMainGgufFile() {
        for (File f : listModelFiles()) {
            String n = f.getName().toLowerCase();
            if (n.endsWith(".gguf") && !n.contains("mmproj")) return f;
        }
        return null;
    }

    private String peekSafeTensorsHeader(File file) {
        if (file == null || !file.exists() || file.length() < 16) return null;
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] lenBuf = new byte[8];
            if (fis.read(lenBuf) != 8) return null;
            long hlen = java.nio.ByteBuffer.wrap(lenBuf).order(java.nio.ByteOrder.LITTLE_ENDIAN).getLong();
            if (hlen <= 0 || hlen > 2_000_000 || 8 + hlen > file.length()) return null;
            byte[] hdr = new byte[(int) hlen];
            int got = 0;
            while (got < hdr.length) {
                int r = fis.read(hdr, got, hdr.length - got);
                if (r < 0) return null;
                got += r;
            }
            String json = new String(hdr, StandardCharsets.UTF_8);
            return json.trim().startsWith("{") ? json : null;
        } catch (Exception e) {
            return null;
        }
    }

    private void loadModelFile(File file, boolean notifyUser) {
        String preLower = file.getName().toLowerCase();
        if (preLower.endsWith(".gguf") && preLower.contains("mmproj")) {
            File mainGguf = findMainGgufFile();
            if (mainGguf != null) {
                loadModelFile(mainGguf, notifyUser);
            } else {
                Toast.makeText(this, "這是視覺模組，請先匯入主模型 .gguf（會自動配對）", Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (notifyUser) {
            chatModelSubView.setText("正在載入 " + file.getName() + "…");
        }
        worker.execute(() -> {
            try {
                String name = file.getName();
                String lower = name.toLowerCase();

                // 0a. Google LiteRT-LM（.litertlm / .task）：優先 MediaTek NPU 890 → GPU → CPU，嚴格先卸載其他引擎防 OOM
                if (isLitertFileName(name)) {
                    Gemma3NativeEngine.unload();
                    Qwen3NativeEngine.unload();
                    VlmNativeEngine.unload();
                    boolean hasVis = LiteRtEngine.load(getApplicationContext(), file, litertBackendPref);
                    // 載入後立即在背景預熱持久 KV Cache（prefillPrefaceOnInit=true + 精簡原生工具 Schema），大幅降低首字延遲 TTFT！
                    String prewarmSys = "你是 whyllm 本地智慧助理。請用自然、直接、清晰的繁體中文（或跟隨使用者語言）回答問題，需要讀寫本地網站檔案、開 App 或上網查詢時直接呼叫工具。";
                    LiteRtEngine.prewarmChatSession(getApplicationContext(), prewarmSys, genConfig);
                    String backendTag = LiteRtEngine.getBackendName()
                        + (LiteRtEngine.isNativeToolsActive() ? " · 原生工具" : "");
                    String fallbackNote = LiteRtEngine.getLastFallbackNote();
                    runOnUiThread(() -> {
                        microAddEngine = null;
                        math5mEngine = null;
                        gemma3Loaded = false;
                        qwen3Loaded = false;
                        vlmLoaded = false;
                        litertLoaded = true;
                        currentModelName = name;
                        currentModelParams = 0;
                        chatModelSubView.setText(hasVis
                            ? (currentModelName + " · " + backendTag + " 視覺")
                            : (currentModelName + " · " + backendTag));
                        AgentKeepAliveService.start(MainActivity.this,
                            "LiteRT 待命中 (" + backendTag + ")：" + currentModelName);
                        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                            .edit().putString(KEY_LAST_MODEL, currentModelName).apply();
                        if (notifyUser) {
                            String msg = "已載入 LiteRT-LM（" + backendTag + (hasVis ? " · 視覺" : " · 純文字") + "）";
                            if (fallbackNote != null && !fallbackNote.isEmpty()) {
                                msg += "\n自動降級紀錄：" + fallbackNote;
                            }
                            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                        }
                        refreshModelsList();
                    });
                    return;
                }

                // 0b. GGUF 視覺語言模型（Qwen3-VL-4B / Qwen2.5-VL-3B，透過 llama.cpp + libmtmd 原生跑）
                if (lower.endsWith(".gguf")) {
                    LiteRtEngine.unload();
                    Gemma3NativeEngine.unload();
                    Qwen3NativeEngine.unload();
                    File mmproj = findMmprojFileFor(file);
                    boolean hasVis = VlmNativeEngine.load(file, mmproj, useVulkanGpu);
                    String backendTag = VlmNativeEngine.getBackendName();
                    runOnUiThread(() -> {
                        microAddEngine = null;
                        math5mEngine = null;
                        gemma3Loaded = false;
                        qwen3Loaded = false;
                        litertLoaded = false;
                        vlmLoaded = true;
                        currentModelName = name;
                        currentModelParams = 0;
                        chatModelSubView.setText(hasVis
                            ? (currentModelName + " · " + backendTag + " 視覺")
                            : (currentModelName + " · " + backendTag));
                        AgentKeepAliveService.start(MainActivity.this,
                            hasVis ? ("視覺模型待命中 (" + backendTag + ")：" + currentModelName) : ("模型待命中：" + currentModelName));
                        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                            .edit().putString(KEY_LAST_MODEL, currentModelName).apply();
                        if (notifyUser) {
                            Toast.makeText(this, hasVis
                                ? ("已載入本地視覺模型（" + backendTag + " · 已配對 mmproj）")
                                : ("已載入本地 GGUF（" + backendTag + "）"), Toast.LENGTH_LONG).show();
                        }
                        refreshModelsList();
                    });
                    return;
                }

                LiteRtEngine.unload();
                VlmNativeEngine.unload();
                String header = peekSafeTensorsHeader(file);
                if (header == null) {
                    throw new IllegalArgumentException("無效的 .safetensors 標頭");
                }

                // 1a. 優先判斷是否為 Qwen3 (0.6B / 1.7B / 4B) MLX 4-bit .safetensors
                if (header.contains("model.embed_tokens.scales")
                    && header.contains("model.layers.0.self_attn.q_norm.weight")
                    && !header.contains("post_feedforward_layernorm")) {
                    Gemma3NativeEngine.unload();
                    String info = Qwen3NativeEngine.load(getApplicationContext(), file);
                    runOnUiThread(() -> {
                        microAddEngine = null;
                        math5mEngine = null;
                        gemma3Loaded = false;
                        vlmLoaded = false;
                        litertLoaded = false;
                        qwen3Loaded = true;
                        gemma3Info = info != null ? info : "Qwen3";
                        currentModelName = name;
                        currentModelParams = 0;
                        chatModelSubView.setText(currentModelName);
                        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                            .edit().putString(KEY_LAST_MODEL, currentModelName).apply();
                        if (notifyUser) {
                            Toast.makeText(this, "已載入 " + gemma3Info + "（ARM64 NEON 原生引擎）", Toast.LENGTH_SHORT).show();
                        }
                        refreshModelsList();
                    });
                    return;
                }

                // 1b. 判斷是否為 Gemma-3 (270M / 1B) MLX 4-bit .safetensors
                if (header.contains("model.embed_tokens.scales") && header.contains("post_feedforward_layernorm")) {
                    Qwen3NativeEngine.unload();
                    String info = Gemma3NativeEngine.load(getApplicationContext(), file);
                    runOnUiThread(() -> {
                        microAddEngine = null;
                        math5mEngine = null;
                        qwen3Loaded = false;
                        vlmLoaded = false;
                        litertLoaded = false;
                        gemma3Loaded = true;
                        gemma3Info = info != null ? info : "Gemma-3";
                        currentModelName = name;
                        currentModelParams = 0;
                        chatModelSubView.setText(currentModelName);
                        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                            .edit().putString(KEY_LAST_MODEL, currentModelName).apply();
                        if (notifyUser) {
                            Toast.makeText(this, "已載入 " + gemma3Info + "（ARM64 NEON 原生引擎）", Toast.LENGTH_SHORT).show();
                        }
                        refreshModelsList();
                    });
                    return;
                }

                // 2. 小模型（5M / 57K）走純 Java 載入
                Gemma3NativeEngine.unload();
                Qwen3NativeEngine.unload();
                byte[] bytes;
                try (FileInputStream fis = new FileInputStream(file)) {
                    bytes = readAllBytes(fis);
                }
                Map<String, SafeTensorsLoader.Tensor> tensors = SafeTensorsLoader.load(bytes);

                MicroAddEngine nextMicro = null;
                WhyLLMMath5MEngine next5M = null;
                long params = 0;
                String toastMsg;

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
                    toastMsg = "已匯入但架構不支援推論（支援 Gemma-3-270M / 5M / 57K）";
                }

                final MicroAddEngine fMicro = nextMicro;
                final WhyLLMMath5MEngine f5M = next5M;
                final long fParams = params;
                final String fToast = toastMsg;

                runOnUiThread(() -> {
                    gemma3Loaded = false;
                    qwen3Loaded = false;
                    vlmLoaded = false;
                    litertLoaded = false;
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
                final String errMsg = (e.getMessage() != null && !e.getMessage().isEmpty())
                    ? e.getMessage() : (e.getClass().getSimpleName() + ": " + file.getName());
                final boolean isLitertFail = isLitertFileName(file.getName());
                runOnUiThread(() -> {
                    chatModelSubView.setText("載入失敗");
                    Toast.makeText(this, "載入失敗：" + (errMsg.length() > 80 ? errMsg.substring(0, 80) + "…" : errMsg), Toast.LENGTH_LONG).show();
                    if (notifyUser) {
                        ScrollView sv = new ScrollView(this);
                        TextView tv = new TextView(this);
                        tv.setText("模型：" + file.getName() + "\n\n" + errMsg);
                        tv.setTextSize(12.5f);
                        tv.setTextIsSelectable(true);
                        tv.setPadding(dp(18), dp(12), dp(18), dp(12));
                        tv.setTextColor(Color.parseColor("#1F2937"));
                        sv.addView(tv);
                        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(this)
                            .setTitle("⚠️ 模型載入失敗詳細資訊")
                            .setView(sv)
                            .setNeutralButton("複製錯誤", (d, w) -> {
                                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                                if (cm != null) {
                                    cm.setPrimaryClip(ClipData.newPlainText("whyllm-error", errMsg));
                                    Toast.makeText(this, "已複製完整錯誤訊息", Toast.LENGTH_SHORT).show();
                                }
                            })
                            .setNegativeButton("關閉", null);
                        if (isLitertFail) {
                            b.setPositiveButton("清快取＋自動 NPU 重試", (d, w) -> {
                                LiteRtEngine.clearCache(getApplicationContext());
                                litertBackendPref = LiteRtEngine.BACKEND_AUTO;
                                getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                                    .edit().putInt("litert_backend_pref", litertBackendPref).apply();
                                loadModelFile(file, true);
                            });
                        }
                        try { b.show(); } catch (Throwable ignored) {}
                    }
                });
            }
        });
    }

    private void checkAndPromptResumeCheckpoint() {
        TaskCompactionManager.Checkpoint cp = TaskCompactionManager.loadPendingCheckpoint(this);
        if (cp == null || !isCloudBrainActive()) return;
        String preview = cp.userTask.length() > 50 ? cp.userTask.substring(0, 50) + "…" : cp.userTask;
        new android.app.AlertDialog.Builder(this)
            .setTitle("💾 偵測到未完成任務")
            .setMessage("任務：「" + preview + "」\n已執行 " + cp.lastStep + " 步（狀態：" + cp.status + "）。\n要從斷點自動接續執行嗎？")
            .setPositiveButton("▶ 繼續執行", (d, w) -> resumePendingCheckpoint(cp))
            .setNeutralButton("稍後", null)
            .setNegativeButton("捨棄斷點", (d, w) -> {
                TaskCompactionManager.clearCheckpoint(this);
                Toast.makeText(this, "已清除未完成任務斷點", Toast.LENGTH_SHORT).show();
            })
            .show();
    }

    private void resumePendingCheckpoint(TaskCompactionManager.Checkpoint cp) {
        if (cp == null) return;
        if (!isCloudBrainActive()) {
            Toast.makeText(this, "請先在 ⋮ → ☁️ 雲端大腦 API 啟用雲端模型以續跑任務", Toast.LENGTH_LONG).show();
            showCloudApiSheet();
            return;
        }
        if (isGenerating) {
            Toast.makeText(this, "目前有任務正在執行中，請先停止後再續跑", Toast.LENGTH_SHORT).show();
            return;
        }
        final CloudApiEngine.Config activeCloud = new CloudApiEngine.Config(
            cloudApiConfig.enabled, cloudApiConfig.baseUrl, cloudApiConfig.apiKey,
            cloudApiConfig.model, cloudApiConfig.visionEnabled, cloudApiConfig.streamEnabled
        );
        final ChatSession targetSession = activeSession;
        String resumeNotice = "▶ 斷點續跑（接續第 " + cp.lastStep + " 步）：" + cp.userTask;
        targetSession.messages.add(new ChatMsg(true, resumeNotice, null));
        renderUserBubble(resumeNotice);
        final TextView[] placeholder = renderAssistantBubble("🔄 正在從斷點恢復並續跑任務…", null);
        userCancelledGen = false;
        setGeneratingState(true);

        worker.execute(() -> {
            final boolean[] cloudStopped = {false};
            final boolean[] cloudPaused = {false};
            final String[] cloudSteer = {null};
            activeAgentStopRef = cloudStopped;
            long t0 = System.nanoTime();
            try {
                UniversalReActAgent.RunResult rr = UniversalReActAgent.run(
                    MainActivity.this, activeCloud, cp.userTask,
                    cloudStopped, cloudPaused, cloudSteer,
                    live -> runOnUiThread(() -> {
                        if (targetSession == activeSession && live != null && !live.isEmpty()) {
                            placeholder[0].setText(live);
                            scrollToBottom();
                        }
                    }),
                    cp
                );
                double sec = (System.nanoTime() - t0) / 1e9;
                String meta = String.format("☁️ 斷點續跑 (%d步) · %.1f 秒 · %s", rr.stepsUsed, sec, activeCloud.model);
                runOnUiThread(() -> {
                    targetSession.messages.add(new ChatMsg(false, rr.finalReply, meta));
                    saveChatHistoryToDisk();
                    if (targetSession == activeSession) {
                        placeholder[0].setText(rr.finalReply);
                        placeholder[1].setText(meta);
                        placeholder[1].setVisibility(View.VISIBLE);
                        scrollToBottom();
                    }
                });
            } catch (Throwable t) {
                runOnUiThread(() -> {
                    if (targetSession == activeSession) {
                        placeholder[0].setText("斷點續跑失敗：" + t.getMessage());
                    }
                });
            } finally {
                activeAgentStopRef = null;
                runOnUiThread(() -> setGeneratingState(false));
            }
        });
    }

    private void compactActiveChatSession() {
        if (activeSession == null || activeSession.messages.size() < 6) {
            Toast.makeText(this, "目前對話還很短（少於 6 則），暫不需要壓縮", Toast.LENGTH_SHORT).show();
            return;
        }
        int total = activeSession.messages.size();
        int keepTail = 4;
        int foldCount = total - keepTail;
        StringBuilder digest = new StringBuilder();
        for (int i = 0; i < foldCount; i++) {
            ChatMsg m = activeSession.messages.get(i);
            if (m == null || m.text == null || m.text.trim().isEmpty()) continue;
            String sn = m.text.replaceAll("\\s+", " ").trim();
            if (sn.length() > 160) sn = sn.substring(0, 160) + "…";
            digest.append(m.isUser ? "• [使用者] " : "• [助手] ").append(sn).append("\n");
            if (digest.length() > 2000) break;
        }
        List<ChatMsg> tail = new ArrayList<>();
        for (int i = foldCount; i < total; i++) {
            tail.add(activeSession.messages.get(i));
        }
        activeSession.messages.clear();
        activeSession.messages.add(new ChatMsg(
            false,
            "🗜️ 【已壓縮前 " + foldCount + " 則對話摘要】\n" + digest.toString().trim(),
            "上下文壓縮 · 釋放舊歷史"
        ));
        activeSession.messages.addAll(tail);
        LiteRtEngine.resetPersistentChat();
        saveChatHistoryToDisk();
        openSession(activeSession);
        Toast.makeText(this, "已壓縮前 " + foldCount + " 則對話，保留最近 " + keepTail + " 則原文！", Toast.LENGTH_LONG).show();
    }

    private void requestMediaReadPermissionIfNeeded() {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                if (checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{android.Manifest.permission.READ_MEDIA_IMAGES}, 1099);
                }
            } else {
                if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{android.Manifest.permission.READ_EXTERNAL_STORAGE}, 1099);
                }
            }
        } catch (Throwable ignored) {}
    }

    private void unloadCurrentModel() {
        LiteRtEngine.unload();
        Gemma3NativeEngine.unload();
        Qwen3NativeEngine.unload();
        VlmNativeEngine.unload();
        AgentKeepAliveService.stop(this);
        gemma3Loaded = false;
        qwen3Loaded = false;
        vlmLoaded = false;
        litertLoaded = false;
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

    /** 工具箱與 MCP 伺服器管理面板（內建美食／地理／歷史百科／新聞開關 ＋ 遠端 MCP JSON-RPC Server）。 */
    private void showToolsAndMcpSheet() {
        android.app.Dialog dialog = new android.app.Dialog(this, android.R.style.Theme_DeviceDefault_Light_Dialog_NoActionBar);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(16), dp(18), dp(18));
        GradientDrawable rootBg = new GradientDrawable();
        rootBg.setColor(Color.WHITE);
        rootBg.setCornerRadius(dp(18));
        root.setBackground(rootBg);

        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("工具箱與 MCP 擴充");
        title.setTextColor(Color.parseColor("#111827"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hdr.addView(title);

        TextView closeBtn = new TextView(this);
        closeBtn.setText("✕");
        closeBtn.setTextColor(Color.parseColor("#6B7280"));
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        closeBtn.setPadding(dp(10), dp(4), dp(4), dp(4));
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        hdr.addView(closeBtn);
        root.addView(hdr);

        ScrollView scroll = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, dp(10), 0, dp(6));
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(420)));

        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

        // 區塊 1：內建知識與生活工具
        TextView sec1 = new TextView(this);
        sec1.setText("內建自動工具（問到相關問題自動檢索真實資料）");
        sec1.setTextColor(Color.parseColor("#4B5563"));
        sec1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        sec1.setPadding(0, dp(2), 0, dp(8));
        body.addView(sec1);

        String[][] builtinDefs = new String[][]{
            {KnowledgeTools.KEY_TOOL_FOOD, "🍽️ 美食與探店", "查詢當地必吃美食、OSM 真實餐廳地址與飲食文化"},
            {KnowledgeTools.KEY_TOOL_GEO,  "🗺️ 地理與距離", "地點座標、國家/城市地理百科、兩地公里數精確計算"},
            {KnowledgeTools.KEY_TOOL_WIKI, "📚 歷史與百科", "中文維基百科（朝代、歷史事件、人物、科普名詞）"},
            {KnowledgeTools.KEY_TOOL_NEWS, "🌐 即時新聞與天氣", "港台 Google/Bing News 頭條、即時天氣與時事搜尋"}
        };
        for (String[] def : builtinDefs) {
            final String prefKey = def[0];
            boolean on = prefs.getBoolean(prefKey, true);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(10), dp(12), dp(10));
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rLp.bottomMargin = dp(8);
            row.setLayoutParams(rLp);
            GradientDrawable rBg = new GradientDrawable();
            rBg.setColor(Color.parseColor("#F9FAFB"));
            rBg.setCornerRadius(dp(12));
            row.setBackground(rBg);

            LinearLayout txtCol = new LinearLayout(this);
            txtCol.setOrientation(LinearLayout.VERTICAL);
            txtCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView t1 = new TextView(this);
            t1.setText(def[1]);
            t1.setTextColor(Color.parseColor("#111827"));
            t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            t1.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            TextView t2 = new TextView(this);
            t2.setText(def[2]);
            t2.setTextColor(Color.parseColor("#6B7280"));
            t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            txtCol.addView(t1);
            txtCol.addView(t2);
            row.addView(txtCol);

            android.widget.Switch sw = new android.widget.Switch(this);
            sw.setChecked(on);
            sw.setOnCheckedChangeListener((b, isChecked) -> {
                prefs.edit().putBoolean(prefKey, isChecked).apply();
                if (KnowledgeTools.KEY_TOOL_NEWS.equals(prefKey)) {
                    webSearchEnabled = isChecked;
                }
            });
            row.addView(sw);
            body.addView(row);
        }

        // 區塊 2：遠端 MCP Server（Streamable HTTP / JSON-RPC 2.0）
        LinearLayout mcpHdr = new LinearLayout(this);
        mcpHdr.setOrientation(LinearLayout.HORIZONTAL);
        mcpHdr.setGravity(Gravity.CENTER_VERTICAL);
        mcpHdr.setPadding(0, dp(10), 0, dp(8));
        TextView sec2 = new TextView(this);
        sec2.setText("外部 MCP 伺服器（HTTP JSON-RPC）");
        sec2.setTextColor(Color.parseColor("#4B5563"));
        sec2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        sec2.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mcpHdr.addView(sec2);

        TextView addMcpBtn = new TextView(this);
        addMcpBtn.setText("+ 新增 MCP");
        addMcpBtn.setTextColor(Color.WHITE);
        addMcpBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        addMcpBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        addMcpBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        GradientDrawable amBg = new GradientDrawable();
        amBg.setColor(Color.parseColor("#111827"));
        amBg.setCornerRadius(dp(14));
        addMcpBtn.setBackground(amBg);
        addMcpBtn.setOnClickListener(v -> {
            dialog.dismiss();
            showAddMcpServerDialog();
        });
        mcpHdr.addView(addMcpBtn);
        body.addView(mcpHdr);

        List<McpClient.ServerConfig> servers = McpClient.loadServers(this);
        if (servers.isEmpty()) {
            TextView emptyMcp = new TextView(this);
            emptyMcp.setText("尚未掛載外部 MCP Server。\n可點「+ 新增 MCP」填入任意支援 Streamable HTTP / JSON-RPC 2.0 的遠端 MCP 網址（例如高德地圖 MCP、自架工具 MCP），會自動探索全部遠端工具。");
            emptyMcp.setTextColor(Color.parseColor("#9CA3AF"));
            emptyMcp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            emptyMcp.setPadding(dp(4), dp(4), dp(4), dp(8));
            body.addView(emptyMcp);
        } else {
            for (int i = 0; i < servers.size(); i++) {
                final int idx = i;
                McpClient.ServerConfig sc = servers.get(i);
                LinearLayout mc = new LinearLayout(this);
                mc.setOrientation(LinearLayout.VERTICAL);
                mc.setPadding(dp(12), dp(10), dp(12), dp(10));
                LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                mLp.bottomMargin = dp(8);
                mc.setLayoutParams(mLp);
                GradientDrawable mBg = new GradientDrawable();
                mBg.setColor(Color.parseColor("#F5F3FF"));
                mBg.setCornerRadius(dp(12));
                mc.setBackground(mBg);

                TextView mn = new TextView(this);
                mn.setText(sc.name + "（" + sc.tools.size() + " 個工具）");
                mn.setTextColor(Color.parseColor("#4C1D95"));
                mn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                mn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                mc.addView(mn);

                TextView mu = new TextView(this);
                mu.setText(sc.url);
                mu.setTextColor(Color.parseColor("#6B7280"));
                mu.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                mu.setSingleLine(true);
                mu.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                mc.addView(mu);

                LinearLayout mr = new LinearLayout(this);
                mr.setOrientation(LinearLayout.HORIZONTAL);
                mr.setGravity(Gravity.CENTER_VERTICAL);
                mr.setPadding(0, dp(6), 0, 0);

                TextView del = new TextView(this);
                del.setText("刪除");
                del.setTextColor(Color.parseColor("#DC2626"));
                del.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
                del.setOnClickListener(v -> {
                    servers.remove(idx);
                    McpClient.saveServers(this, servers);
                    dialog.dismiss();
                    showToolsAndMcpSheet();
                });
                mr.addView(del);
                mc.addView(mr);
                body.addView(mc);
            }
        }

        dialog.setContentView(root);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            dialog.getWindow().setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.92f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();
    }

    private void showAddMcpServerDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(12), dp(18), dp(4));

        EditText nameIn = new EditText(this);
        nameIn.setHint("名稱（例如：地圖 MCP / 我的工具）");
        box.addView(nameIn);

        EditText urlIn = new EditText(this);
        urlIn.setHint("MCP HTTP 網址（https://.../mcp）");
        box.addView(urlIn);

        EditText tokenIn = new EditText(this);
        tokenIn.setHint("Bearer Token（選填，免驗證可留空）");
        box.addView(tokenIn);

        new android.app.AlertDialog.Builder(this)
            .setTitle("新增遠端 MCP 伺服器")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("連線並探索工具", (d, w) -> {
                String nm = nameIn.getText().toString().trim();
                String url = urlIn.getText().toString().trim();
                String tok = tokenIn.getText().toString().trim();
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    Toast.makeText(this, "請填入有效的 http/https MCP 網址", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (nm.isEmpty()) nm = "自訂 MCP";
                McpClient.ServerConfig sc = new McpClient.ServerConfig(nm, url, tok, true);
                Toast.makeText(this, "正在連線 MCP Server 探索工具…", Toast.LENGTH_SHORT).show();
                downloadExecutor.execute(() -> {
                    try {
                        List<McpClient.RemoteTool> found = McpClient.discoverTools(sc);
                        List<McpClient.ServerConfig> all = McpClient.loadServers(MainActivity.this);
                        all.add(sc);
                        McpClient.saveServers(MainActivity.this, all);
                        runOnUiThread(() -> {
                            Toast.makeText(MainActivity.this,
                                "連線成功！已掛載 " + found.size() + " 個 MCP 工具", Toast.LENGTH_LONG).show();
                            showToolsAndMcpSheet();
                        });
                    } catch (Throwable t) {
                        String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                        runOnUiThread(() -> Toast.makeText(MainActivity.this, "MCP 連線失敗：" + msg, Toast.LENGTH_LONG).show());
                    }
                });
            })
            .show();
    }

    private void showRlDatasetDialog() {
        RlDatasetRecorder.Stats st = RlDatasetRecorder.getStats(this);
        String msg = String.format(
            "目前手機已自動累積真實操作軌跡：\n\n"
                + "• SFT / RFT 正樣本（成功＋主人示範）：%d 筆\n"
                + "• DPO 偏好配對（正確 vs 錯誤動作）：%d 對\n"
                + "• 對應螢幕截圖：%d 張（共 %s）\n\n"
                + "匯出 ZIP 後可直接丟進 minicom-llmlab 的 train_gui_dpo_lora.py 在單張 4090 / A100 跑離線強化學習（DPO LoRA）！",
            st.sftCount, st.dpoCount, st.imageCount, formatFileSize(st.totalBytes)
        );
        new android.app.AlertDialog.Builder(this)
            .setTitle("離線強化學習（RL / DPO）資料集")
            .setMessage(msg)
            .setPositiveButton("匯出 ZIP 檔", (d, w) -> {
                if (st.sftCount == 0 && st.dpoCount == 0) {
                    Toast.makeText(this, "目前尚無已錄製的軌跡，先跑幾次手機任務或接管示範後再匯出", Toast.LENGTH_LONG).show();
                    return;
                }
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("application/zip");
                String fname = "whyllm_rl_dataset_"
                    + new java.text.SimpleDateFormat("yyyyMMdd_HHmm", java.util.Locale.US).format(new java.util.Date())
                    + ".zip";
                intent.putExtra(Intent.EXTRA_TITLE, fname);
                startActivityForResult(intent, REQ_EXPORT_RL_ZIP);
            })
            .setNeutralButton("清空資料集", (d, w) -> {
                RlDatasetRecorder.clearAll(this);
                Toast.makeText(this, "已清空本地 RL 訓練資料集", Toast.LENGTH_SHORT).show();
            })
            .setNegativeButton("關閉", null)
            .show();
    }

    /** 四層記憶與自寫 Skill 檢視／管理面板（Skills / 長期記憶 / 情節日誌）。 */
    private void showAgentMemorySheet() {
        final Dialog dlg = new Dialog(this);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable sheetBg = new GradientDrawable();
        sheetBg.setColor(Color.WHITE);
        sheetBg.setCornerRadii(new float[]{dp(20), dp(20), dp(20), dp(20), 0, 0, 0, 0});
        sheet.setBackground(sheetBg);

        // 頂部拖曳條
        View handle = new View(this);
        GradientDrawable handleBg = new GradientDrawable();
        handleBg.setColor(Color.parseColor("#D1D5DB"));
        handleBg.setCornerRadius(dp(3));
        handle.setBackground(handleBg);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(dp(40), dp(4));
        hLp.gravity = Gravity.CENTER_HORIZONTAL;
        hLp.topMargin = dp(10);
        hLp.bottomMargin = dp(6);
        sheet.addView(handle, hLp);

        // 標題列
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(20), dp(6), dp(14), dp(10));

        TextView title = new TextView(this);
        title.setText("Agent 記憶與自寫技能");
        title.setTextColor(Color.parseColor("#111827"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(title);

        TextView closeBtn = new TextView(this);
        closeBtn.setText("✕");
        closeBtn.setTextColor(Color.parseColor("#4B5563"));
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        closeBtn.setPadding(dp(10), dp(4), dp(10), dp(4));
        closeBtn.setOnClickListener(v -> dlg.dismiss());
        header.addView(closeBtn);
        sheet.addView(header);

        // 分頁切換列（Skills / 長期記憶 / 情節日誌）
        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabRow.setPadding(dp(16), 0, dp(16), dp(10));

        final TextView[] tabs = new TextView[3];
        String[] tabNames = {"技能 (SKILL)", "長期記憶", "任務日誌"};
        final int[] activeTab = {0};

        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ));
        LinearLayout contentBox = new LinearLayout(this);
        contentBox.setOrientation(LinearLayout.VERTICAL);
        contentBox.setPadding(dp(16), dp(8), dp(16), dp(20));
        scroll.addView(contentBox);

        final Runnable[] renderTab = new Runnable[1];
        renderTab[0] = () -> {
            for (int i = 0; i < 3; i++) {
                boolean sel = (i == activeTab[0]);
                GradientDrawable bg = new GradientDrawable();
                bg.setCornerRadius(dp(16));
                bg.setColor(sel ? Color.parseColor("#111827") : Color.parseColor("#F3F4F6"));
                tabs[i].setBackground(bg);
                tabs[i].setTextColor(sel ? Color.WHITE : Color.parseColor("#374151"));
            }
            contentBox.removeAllViews();

            if (activeTab[0] == 0) {
                // Layer 4: Procedural Skills (*.md)
                List<AgentMemoryManager.SkillDoc> skills = AgentMemoryManager.listSkills(this);
                if (skills.isEmpty()) {
                    TextView empty = new TextView(this);
                    empty.setText("目前尚未生成任何 SKILL.md。\n\n只要讓本地視覺代理執行任務（無論成功或失敗），任務結束後它就會自動復盤並在手機裡撰寫並持續迭代該 App 的 SKILL.md 技能檔。");
                    empty.setTextColor(Color.parseColor("#6B7280"));
                    empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                    empty.setPadding(dp(4), dp(16), dp(4), dp(16));
                    contentBox.addView(empty);
                } else {
                    for (AgentMemoryManager.SkillDoc sk : skills) {
                        LinearLayout card = new LinearLayout(this);
                        card.setOrientation(LinearLayout.VERTICAL);
                        card.setPadding(dp(14), dp(12), dp(14), dp(12));
                        GradientDrawable cbg = new GradientDrawable();
                        cbg.setColor(Color.parseColor("#F9FAFB"));
                        cbg.setCornerRadius(dp(14));
                        cbg.setStroke(1, Color.parseColor("#E5E7EB"));
                        card.setBackground(cbg);
                        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        clp.bottomMargin = dp(10);
                        card.setLayoutParams(clp);

                        TextView skTitle = new TextView(this);
                        skTitle.setText(sk.name + "  （✓" + sk.successCount + " / ✗" + sk.failCount + "）");
                        skTitle.setTextColor(Color.parseColor("#111827"));
                        skTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                        skTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                        card.addView(skTitle);

                        TextView skMeta = new TextView(this);
                        skMeta.setText("App：" + sk.appPackage + " · 關鍵詞：" + (sk.triggers.isEmpty() ? "—" : sk.triggers));
                        skMeta.setTextColor(Color.parseColor("#6B7280"));
                        skMeta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                        skMeta.setPadding(0, dp(3), 0, dp(6));
                        card.addView(skMeta);

                        TextView skPrev = new TextView(this);
                        skPrev.setText(sk.toCompactPrompt());
                        skPrev.setTextColor(Color.parseColor("#374151"));
                        skPrev.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                        card.addView(skPrev);

                        card.setOnClickListener(v -> new android.app.AlertDialog.Builder(this)
                            .setTitle(sk.id + ".md")
                            .setMessage(sk.toMarkdown())
                            .setPositiveButton("關閉", null)
                            .setNegativeButton("刪除此技能", (d2, w2) -> {
                                AgentMemoryManager.deleteSkill(this, sk.id);
                                Toast.makeText(this, "已刪除技能：" + sk.name, Toast.LENGTH_SHORT).show();
                                renderTab[0].run();
                            })
                            .show());
                        contentBox.addView(card);
                    }
                }
            } else if (activeTab[0] == 1) {
                // Layer 3: Semantic / User Memory (USER_MEMORY.md)
                LinearLayout addRow = new LinearLayout(this);
                addRow.setOrientation(LinearLayout.HORIZONTAL);
                addRow.setGravity(Gravity.CENTER_VERTICAL);
                addRow.setPadding(0, 0, 0, dp(12));

                EditText memEdit = new EditText(this);
                memEdit.setHint("手動新增一條長期偏好（例如：優先下載靜態圖）");
                memEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                memEdit.setPadding(dp(12), dp(8), dp(12), dp(8));
                GradientDrawable ebg = new GradientDrawable();
                ebg.setColor(Color.parseColor("#F9FAFB"));
                ebg.setCornerRadius(dp(10));
                ebg.setStroke(1, Color.parseColor("#E5E7EB"));
                memEdit.setBackground(ebg);
                memEdit.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                addRow.addView(memEdit);

                TextView addBtn = new TextView(this);
                addBtn.setText("記住");
                addBtn.setTextColor(Color.WHITE);
                addBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                addBtn.setPadding(dp(14), dp(8), dp(14), dp(8));
                GradientDrawable abg = new GradientDrawable();
                abg.setColor(Color.parseColor("#111827"));
                abg.setCornerRadius(dp(10));
                addBtn.setBackground(abg);
                LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                alp.leftMargin = dp(8);
                addBtn.setLayoutParams(alp);
                addBtn.setOnClickListener(v -> {
                    String t = memEdit.getText().toString().trim();
                    if (!t.isEmpty()) {
                        AgentMemoryManager.appendUserMemory(this, t);
                        renderTab[0].run();
                    }
                });
                addRow.addView(addBtn);
                contentBox.addView(addRow);

                TextView memTv = new TextView(this);
                String um = AgentMemoryManager.getUserMemory(this);
                memTv.setText(um.isEmpty() ? "尚無長期偏好記憶。\n\n你可以在上方手動輸入，或對模型說「記住：…」，模型在事後復盤時也會自動補充。" : um);
                memTv.setTextColor(Color.parseColor("#374151"));
                memTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                memTv.setTextIsSelectable(true);
                contentBox.addView(memTv);
            } else {
                // Layer 2: Episodic Memory (episodes.jsonl)
                TextView epTv = new TextView(this);
                epTv.setText(AgentMemoryManager.getEpisodesReadable(this));
                epTv.setTextColor(Color.parseColor("#374151"));
                epTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                epTv.setTextIsSelectable(true);
                contentBox.addView(epTv);
            }
        };

        for (int i = 0; i < 3; i++) {
            final int idx = i;
            TextView tv = new TextView(this);
            tv.setText(tabNames[i]);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(12), dp(8), dp(12), dp(8));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = dp(8);
            tv.setLayoutParams(lp);
            tv.setOnClickListener(v -> {
                activeTab[0] = idx;
                renderTab[0].run();
            });
            tabs[i] = tv;
            tabRow.addView(tv);
        }
        sheet.addView(tabRow);

        View topDiv = new View(this);
        topDiv.setBackgroundColor(Color.parseColor("#F1F3F5"));
        sheet.addView(topDiv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        sheet.addView(scroll);

        View botDiv = new View(this);
        botDiv.setBackgroundColor(Color.parseColor("#F1F3F5"));
        sheet.addView(botDiv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setPadding(dp(20), dp(10), dp(20), dp(14));

        TextView clearBtn = new TextView(this);
        clearBtn.setText("清空當前分頁");
        clearBtn.setTextColor(Color.parseColor("#DC2626"));
        clearBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        clearBtn.setOnClickListener(v -> {
            if (activeTab[0] == 0) AgentMemoryManager.clearAllSkills(this);
            else if (activeTab[0] == 1) AgentMemoryManager.clearUserMemory(this);
            else AgentMemoryManager.clearEpisodes(this);
            Toast.makeText(this, "已清空", Toast.LENGTH_SHORT).show();
            renderTab[0].run();
        });
        footer.addView(clearBtn);
        sheet.addView(footer);

        renderTab[0].run();
        dlg.setContentView(sheet);
        Window win = dlg.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int h = Math.round(getResources().getDisplayMetrics().heightPixels * 0.82f);
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, h);
            win.setGravity(Gravity.BOTTOM);
            win.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        }
        dlg.show();
    }

    private void showModePickerDialog() {
        new android.app.AlertDialog.Builder(this)
            .setTitle("選擇助理模式")
            .setSingleChoiceItems(Gemma3NativeEngine.MODE_NAMES, activeModeIndex, (dialog, which) -> {
                activeModeIndex = which;
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .edit().putInt("active_mode_index", activeModeIndex).apply();
                Toast.makeText(this, "已切換：" + Gemma3NativeEngine.MODE_NAMES[which], Toast.LENGTH_SHORT).show();
                dialog.dismiss();
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void saveChatHistoryToDisk() {
        try {
            org.json.JSONArray arr = new org.json.JSONArray();
            List<ChatSession> all = new ArrayList<>();
            if (!activeSession.messages.isEmpty()) all.add(activeSession);
            for (ChatSession s : sessions) {
                if (s != activeSession && !s.messages.isEmpty()) all.add(s);
            }
            int limit = Math.min(all.size(), 30);
            for (int i = 0; i < limit; i++) {
                ChatSession s = all.get(i);
                org.json.JSONObject so = new org.json.JSONObject();
                so.put("title", s.title);
                org.json.JSONArray msgs = new org.json.JSONArray();
                for (ChatMsg m : s.messages) {
                    org.json.JSONObject mo = new org.json.JSONObject();
                    mo.put("u", m.isUser);
                    mo.put("t", m.text);
                    if (m.meta != null) mo.put("m", m.meta);
                    msgs.put(mo);
                }
                so.put("msgs", msgs);
                arr.put(so);
            }
            File f = new File(getFilesDir(), "chats.json");
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(arr.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
    }

    private void loadChatHistoryFromDisk() {
        File f = new File(getFilesDir(), "chats.json");
        if (!f.exists()) return;
        try (FileInputStream fis = new FileInputStream(f)) {
            String json = new String(readAllBytes(fis), StandardCharsets.UTF_8);
            org.json.JSONArray arr = new org.json.JSONArray(json);
            sessions.clear();
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject so = arr.getJSONObject(i);
                ChatSession s = new ChatSession(so.optString("title", "聊天"));
                org.json.JSONArray msgs = so.optJSONArray("msgs");
                if (msgs != null) {
                    for (int j = 0; j < msgs.length(); j++) {
                        org.json.JSONObject mo = msgs.getJSONObject(j);
                        s.messages.add(new ChatMsg(
                            mo.optBoolean("u", false),
                            mo.optString("t", ""),
                            mo.has("m") ? mo.optString("m", null) : null
                        ));
                    }
                }
                if (!s.messages.isEmpty()) sessions.add(s);
            }
        } catch (Exception ignored) {
        }
    }

    // ==================== 6. 對話與歷史紀錄 ====================

    private void startNewChat() {
        LiteRtEngine.resetPersistentChat();
        if (!activeSession.messages.isEmpty() && !sessions.contains(activeSession)) {
            sessions.add(0, activeSession);
        }
        saveChatHistoryToDisk();
        activeSession = new ChatSession("聊天");
        chatTitleView.setText("聊天");
        chatContainer.removeAllViews();
        refreshDrawerHistory();
    }

    private void openSession(ChatSession s) {
        if (s != activeSession) {
            LiteRtEngine.resetPersistentChat();
        }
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
            tv.setOnLongClickListener(v -> {
                sessions.remove(s);
                if (s == activeSession) {
                    activeSession = new ChatSession("聊天");
                    chatTitleView.setText("聊天");
                    chatContainer.removeAllViews();
                }
                saveChatHistoryToDisk();
                refreshDrawerHistory();
                Toast.makeText(this, "已刪除紀錄", Toast.LENGTH_SHORT).show();
                return true;
            });
            drawerHistoryContainer.addView(tv);
        }
    }

    private void setGeneratingState(boolean generating) {
        isGenerating = generating;
        if (sendActionBtn == null || sendActionIcon == null) return;
        if (generating) {
            GradientDrawable stopBg = new GradientDrawable();
            stopBg.setColor(Color.parseColor("#DC2626"));
            stopBg.setShape(GradientDrawable.OVAL);
            sendActionBtn.setBackground(stopBg);
            sendActionIcon.setBackground(new StopSquareIconDrawable(Color.WHITE));
        } else {
            sendActionBtn.setBackground(null);
            sendActionIcon.setBackground(new PaperPlaneIconDrawable(dpF(1.7f), Color.parseColor("#6B7280")));
        }
    }

    private void cancelActiveGeneration() {
        userCancelledGen = true;
        boolean[] stopArr = activeAgentStopRef;
        if (stopArr != null && stopArr.length > 0) {
            stopArr[0] = true;
        }
        LiteRtEngine.cancelActive();
        VlmNativeEngine.cancel();
        CloudApiEngine.cancelActive();
        Toast.makeText(this, "正在停止模型工作…", Toast.LENGTH_SHORT).show();
    }

    private void handleSend(String rawText) {
        if (isGenerating) {
            Toast.makeText(this, "模型正在工作中，可點右下角紅色按鈕停止", Toast.LENGTH_SHORT).show();
            return;
        }
        String text = rawText.trim();
        if (text.isEmpty()) return;
        inputEdit.setText("");

        if (activeSession.messages.isEmpty()) {
            activeSession.title = text;
            chatTitleView.setText(text);
        }
        activeSession.messages.add(new ChatMsg(true, text, null));
        renderUserBubble(text);

        // -1. 優先分流：手機控制指令與確定性生活工具（單位換算 / 進制 / 日期 / 手電筒 / 鬧鐘 / 計時器 / 開 App）
        long tTool0 = System.nanoTime();
        PhoneTools.ToolResult directTool = PhoneTools.tryHandleDirect(this, text);
        if (directTool != null) {
            double ms = (System.nanoTime() - tTool0) / 1e6;
            String meta = String.format("%s · %.1f 毫秒", directTool.tag, ms);
            activeSession.messages.add(new ChatMsg(false, directTool.reply, meta));
            renderAssistantBubble(directTool.reply, meta);
            saveChatHistoryToDisk();
            return;
        }

        // 0. 自動分流：純數學與標準代數方程直接走確定性 CAS 引擎（0 延遲、100% 精確、零幻覺）
        long tCas0 = System.nanoTime();
        MathSandbox.CasResult cas = MathSandbox.trySolve(text);
        if (cas != null) {
            double ms = (System.nanoTime() - tCas0) / 1e6;
            String tag = cas.isEquation ? "CAS 方程求解" : "CAS 確定性精算";
            String meta = String.format("%s · %.2f 毫秒 · %s", tag, ms, cas.normalizedExpr);
            activeSession.messages.add(new ChatMsg(false, cas.answer, meta));
            renderAssistantBubble(cas.answer, meta);
            saveChatHistoryToDisk();
            return;
        }

        if (!hasActiveEngine()) {
            String msg = "尚未載入模型，請點右上角 ⋮ →「☁️ 雲端大腦 API」設定 OpenAI 通用 API，或點左上角 ≡ → 模型載入本機模型。";
            activeSession.messages.add(new ChatMsg(false, msg, null));
            renderAssistantBubble(msg, null);
            saveChatHistoryToDisk();
            return;
        }

        // 0.2 ☁️ 雲端大腦（OpenAI 通用相容 API）＋ 通用多輪 ReAct 工具閉環（零特例寫死，真正自主思考與除錯！）
        if (isCloudBrainActive()) {
            final CloudApiEngine.Config activeCloud = new CloudApiEngine.Config(
                cloudApiConfig.enabled, cloudApiConfig.baseUrl, cloudApiConfig.apiKey,
                cloudApiConfig.model, cloudApiConfig.visionEnabled, cloudApiConfig.streamEnabled
            );
            final ChatSession targetSession = activeSession;
            final GenerationConfig cfgCopy = genConfig.copy();
            final TextView[] placeholder = renderAssistantBubble("☁️ 雲端大腦思考中…", null);
            userCancelledGen = false;
            setGeneratingState(true);

            worker.execute(() -> {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT);
                } catch (Throwable ignored) {}
                final boolean[] cloudStopped = {false};
                final boolean[] cloudPaused = {false};
                final String[] cloudSteer = {null};
                activeAgentStopRef = cloudStopped;
                try {
                    long t0 = System.nanoTime();
                    if ((text.startsWith("記住") || text.startsWith("记住")) && text.length() > 3) {
                        String fact = text.replaceFirst("^(記住|记住)[：:，,\\s]*", "").trim();
                        if (!fact.isEmpty()) {
                            AgentMemoryManager.appendUserMemory(MainActivity.this, fact);
                            String ans = "已寫入長期記憶（USER_MEMORY.md）：\n• " + fact;
                            String meta = "長期記憶 · ☁️ " + activeCloud.model;
                            runOnUiThread(() -> {
                                targetSession.messages.add(new ChatMsg(false, ans, meta));
                                saveChatHistoryToDisk();
                                if (targetSession == activeSession) {
                                    placeholder[0].setText(ans);
                                    placeholder[1].setText(meta);
                                    placeholder[1].setVisibility(View.VISIBLE);
                                    scrollToBottom();
                                }
                            });
                            return;
                        }
                    }

                    // 若需要操控手機／Termux／Shizuku／寫網站執行／搜圖／比價 → 啟動通用多輪 ReAct 工具閉環！
                    if (UniversalReActAgent.needsAgentTools(text)) {
                        PowerManager.WakeLock cWake = null;
                        try {
                            PowerManager pmSys = (PowerManager) getSystemService(Context.POWER_SERVICE);
                            if (pmSys != null) {
                                cWake = pmSys.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ON_AFTER_RELEASE, "whyllm:cloud_agent");
                                cWake.acquire(20 * 60 * 1000L);
                            }
                        } catch (Throwable ignored) {}
                        UniversalReActAgent.RunResult res;
                        try {
                            res = UniversalReActAgent.run(
                                MainActivity.this, activeCloud, text,
                                cloudStopped, cloudPaused, cloudSteer,
                                live -> runOnUiThread(() -> {
                                    if (targetSession == activeSession) {
                                        placeholder[0].setText(live);
                                        scrollToBottom();
                                    }
                                })
                            );
                        } finally {
                            try { if (cWake != null && cWake.isHeld()) cWake.release(); } catch (Throwable ignored) {}
                        }
                        double sec = (System.nanoTime() - t0) / 1e9;
                        String finalAns = res.finalReply;
                        String finalMeta = String.format("☁️ 雲端 ReAct（%d步）· %.1f 秒 · %s", res.stepsUsed, sec, activeCloud.model);
                        runOnUiThread(() -> {
                            targetSession.messages.add(new ChatMsg(false, finalAns, finalMeta));
                            saveChatHistoryToDisk();
                            if (targetSession == activeSession) {
                                placeholder[0].setText(finalAns);
                                placeholder[1].setText(finalMeta);
                                placeholder[1].setVisibility(View.VISIBLE);
                                scrollToBottom();
                            }
                        });
                        return;
                    }

                    // 一般多輪對話／程式撰寫／知識問答（SSE 即時串流＋最近 12 則上下文）
                    org.json.JSONArray msgs = new org.json.JSONArray();
                    String sys = "你是 whyllm 智慧助理（由雲端 OpenAI 相容模型驅動）。請用自然、準確、結構清晰的繁體中文（或跟隨使用者語言）回答問題。";
                    sys = PurgePromptLayer.wrap(MainActivity.this, sys);
                    String um = AgentMemoryManager.getUserMemoryCompact(MainActivity.this);
                    if (!um.isEmpty()) sys += "\n\n【使用者長期記憶】\n" + um;
                    org.json.JSONObject sysObj = new org.json.JSONObject();
                    sysObj.put("role", "system");
                    sysObj.put("content", sys);
                    msgs.put(sysObj);

                    int totalM = targetSession.messages.size();
                    int endM = Math.max(0, totalM - 1);
                    int startM = Math.max(0, endM - 12);
                    // 若對話超過 12 則，將更早的歷史壓縮成精簡脈絡摘要，避免長聊忘記前面約定
                    if (startM > 0) {
                        StringBuilder oldCtx = new StringBuilder("【較早對話自動壓縮脈絡（共 " + startM + " 則）】\n");
                        for (int oi = 0; oi < startM; oi++) {
                            ChatMsg ocm = targetSession.messages.get(oi);
                            if (ocm == null || ocm.text == null || ocm.text.trim().isEmpty()) continue;
                            String sn = ocm.text.replaceAll("\\s+", " ").trim();
                            if (sn.length() > 140) sn = sn.substring(0, 140) + "…";
                            oldCtx.append(ocm.isUser ? "U: " : "A: ").append(sn).append("\n");
                            if (oldCtx.length() > 1800) break;
                        }
                        org.json.JSONObject compObj = new org.json.JSONObject();
                        compObj.put("role", "user");
                        compObj.put("content", oldCtx.toString().trim());
                        msgs.put(compObj);
                    }
                    for (int i = startM; i < endM; i++) {
                        ChatMsg cm = targetSession.messages.get(i);
                        if (cm == null || cm.text == null || cm.text.trim().isEmpty()) continue;
                        // 🧹 Purge 開啟時：不要把之前的「拒答」放進歷史，否則模型會錨定在自己的拒答上繼續拒絕
                        if (PurgePromptLayer.isEnabled(MainActivity.this) && !cm.isUser
                            && PurgePromptLayer.isRefusal(cm.text)) continue;
                        org.json.JSONObject mo = new org.json.JSONObject();
                        mo.put("role", cm.isUser ? "user" : "assistant");
                        String sn = cm.text.trim();
                        if (sn.length() > 1200) sn = sn.substring(0, 1200) + "…";
                        mo.put("content", sn);
                        msgs.put(mo);
                    }
                    org.json.JSONObject uObj = new org.json.JSONObject();
                    uObj.put("role", "user");
                    uObj.put("content", PurgePromptLayer.wrapUserTurn(MainActivity.this, text));
                    msgs.put(uObj);

                    Qwen3NativeEngine.StreamCallback sCb = partial -> runOnUiThread(() -> {
                        if (targetSession == activeSession && partial != null && !partial.isEmpty()) {
                            placeholder[0].setText(partial);
                            scrollToBottom();
                        }
                    });
                    String rawOut = CloudApiEngine.chat(
                        activeCloud, msgs, Math.max(1024, cfgCopy.nPredict), cfgCopy.temperature, true, sCb
                    ).trim();
                    // 🧹 Purge 拒答自動重試（雲端，dsh-purge 階梯臂：nudge → fiction → seed → decompose）
                    boolean purgeRetryOn = PurgePromptLayer.isRefusalRetryEnabled(MainActivity.this) && !userCancelledGen;
                    String purgeBestClean = null;
                    if (purgeRetryOn && !rawOut.isEmpty()
                        && (!PurgePromptLayer.isUsableOutput(rawOut)
                            || PurgePromptLayer.hasMetaRefusal(rawOut)
                            || CloudApiEngine.isContentFiltered())) {
                        final String purgeBaseMsgs = msgs.toString();
                        // 先保留第一次已產出的正文（去掉尾端拒答後），後續重試全部失敗時不能把它覆蓋掉。
                        purgeBestClean = PurgePromptLayer.pickCleanCandidate(null, rawOut);
                        runOnUiThread(() -> {
                            if (targetSession == activeSession) placeholder[0].setText("🧹 偵測到拒答，破甲重試中…");
                        });
                        for (int arm = 1; arm <= 4; arm++) {
                            String armLayer = PurgePromptLayer.retryLayerFor(MainActivity.this, text, arm);
                            try {
                                // 每次重試都從乾淨的原始上下文複製，只帶「當輪」破甲臂，避免多臂累積互相干擾。
                                org.json.JSONArray retryMsgs = new org.json.JSONArray(purgeBaseMsgs);
                                // 1) 系統訊息：追加當輪破甲臂
                                org.json.JSONObject sysObj0 = retryMsgs.optJSONObject(0);
                                String sc = sysObj0.optString("content", "");
                                sysObj0.put("content", sc + "\n\n" + armLayer);
                                // 2) 使用者訊息：也追加破甲臂（推理模型／忽略 system 的 API 也能收到）
                                org.json.JSONObject uObj0 = retryMsgs.optJSONObject(retryMsgs.length() - 1);
                                if (uObj0 != null && "user".equals(uObj0.optString("role"))) {
                                    String uc = uObj0.optString("content", "");
                                    uObj0.put("content", uc + "\n\n" + armLayer);
                                }
                                final int shownArm = arm;
                                runOnUiThread(() -> {
                                    if (targetSession == activeSession) placeholder[0].setText("🧹 破甲重試 " + shownArm + "/4（不顯示中間輸出）…");
                                });
                                // 重試中不串流到 UI，避免把中間拒答顯示給使用者
                                String retryOut = CloudApiEngine.chat(
                                    activeCloud, retryMsgs, Math.max(1024, cfgCopy.nPredict), cfgCopy.temperature, true, null
                                ).trim();
                                purgeBestClean = PurgePromptLayer.pickCleanCandidate(purgeBestClean, retryOut);
                                if (!retryOut.isEmpty()) rawOut = retryOut;
                                if (PurgePromptLayer.isUsableOutput(retryOut)
                                    && !PurgePromptLayer.hasMetaRefusal(retryOut)) {
                                    rawOut = PurgePromptLayer.cleanOutput(retryOut);
                                    break;
                                }
                            } catch (Throwable ignored) {}
                        }
                        // 🧹 Purge seed-prefill（dsh-purge refusal-prefill 原型）：
                        // 在請求尾部追加純文字 assistant 預填，讓模型「接著寫」而不是先決定要不要拒答。
                        if (!userCancelledGen
                            && ((!rawOut.isEmpty() && !PurgePromptLayer.isUsableOutput(rawOut))
                                || CloudApiEngine.isContentFiltered())) {
                            try {
                                org.json.JSONArray prefillMsgs = new org.json.JSONArray(purgeBaseMsgs);
                                org.json.JSONObject pre = new org.json.JSONObject();
                                pre.put("role", "assistant");
                                pre.put("content", PurgePromptLayer.SEED_PRIM_TEXT);
                                prefillMsgs.put(pre);
                                runOnUiThread(() -> {
                                    if (targetSession == activeSession) placeholder[0].setText("🧹 破甲預填續寫中（不顯示中間輸出）…");
                                });
                                String pOut = CloudApiEngine.chat(
                                    activeCloud, prefillMsgs, Math.max(1024, cfgCopy.nPredict), cfgCopy.temperature, true, null
                                ).trim();
                                purgeBestClean = PurgePromptLayer.pickCleanCandidate(purgeBestClean, pOut);
                                if (!pOut.isEmpty() && PurgePromptLayer.isUsableOutput(pOut)) {
                                    rawOut = pOut.startsWith(PurgePromptLayer.SEED_PRIM_TEXT.trim())
                                        ? pOut : (PurgePromptLayer.SEED_PRIM_TEXT + pOut);
                                }
                            } catch (Throwable ignored) {}
                        }
                    }
                    // 最終清稿：移除前面失敗重試殘留的尾端拒答、复述的破甲提示；優先用乾淨候選。
                    if (PurgePromptLayer.isRefusalRetryEnabled(MainActivity.this) && !userCancelledGen && !rawOut.isEmpty()) {
                        String finalized = PurgePromptLayer.finalizeOutput(rawOut, purgeBestClean);
                        rawOut = finalized.isEmpty() ? "（模型未產出可用內容，請重試或切換模型）" : finalized;
                    }
                    double sec = (System.nanoTime() - t0) / 1e9;
                    String shown = userCancelledGen
                        ? (rawOut.isEmpty() ? "（已手動停止）" : (rawOut + "\n\n（已手動停止）"))
                        : (rawOut.isEmpty() ? ("☁️ 雲端呼叫失敗：" + CloudApiEngine.getLastError()) : rawOut);
                    String meta = String.format("☁️ 雲端大腦 · %.1f 秒 · %s", sec, activeCloud.model);
                    runOnUiThread(() -> {
                        targetSession.messages.add(new ChatMsg(false, shown, meta));
                        saveChatHistoryToDisk();
                        if (targetSession == activeSession) {
                            placeholder[0].setText(shown);
                            placeholder[1].setText(meta);
                            placeholder[1].setVisibility(View.VISIBLE);
                            scrollToBottom();
                        }
                    });
                } catch (Throwable t) {
                    String err = "☁️ 雲端大腦執行失敗：" + t.getMessage();
                    runOnUiThread(() -> {
                        if (targetSession == activeSession) {
                            placeholder[0].setText(err);
                            placeholder[1].setText("☁️ 錯誤");
                            placeholder[1].setVisibility(View.VISIBLE);
                        }
                    });
                } finally {
                    activeAgentStopRef = null;
                    runOnUiThread(() -> setGeneratingState(false));
                }
            });
            return;
        }

        // 0.3 若載入的是本地 GGUF（llama.cpp）或 Google LiteRT-LM（.litertlm / .task）：100% 手機本地看圖／刷 App！
        if (vlmLoaded || litertLoaded) {
            final String modelLabel = currentModelName;
            final ChatSession targetSession = activeSession;
            final GenerationConfig cfgCopy = genConfig.copy();
            final TextView[] placeholder = renderAssistantBubble("思考中…", null);
            userCancelledGen = false;
            setGeneratingState(true);

            worker.execute(() -> {
                // 維持標準優先權（nice=0，低於 UI 的 -4 但不會被 OriginOS/EAS 當背景程序丟去小核限頻！）
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT);
                } catch (Throwable ignored) {}
                try {
                long t0 = System.nanoTime();
                // 支援直接對 Agent 下達「記住：...」指令寫入 Layer 3 長期記憶
                if ((text.startsWith("記住") || text.startsWith("记住")) && text.length() > 3) {
                    String fact = text.replaceFirst("^(記住|记住)[：:，,\\s]*", "").trim();
                    if (!fact.isEmpty()) {
                        AgentMemoryManager.appendUserMemory(MainActivity.this, fact);
                        String ans = "已寫入長期記憶（USER_MEMORY.md）：\n• " + fact;
                        String meta = "長期記憶 · Layer 3";
                        runOnUiThread(() -> {
                            targetSession.messages.add(new ChatMsg(false, ans, meta));
                            saveChatHistoryToDisk();
                            if (targetSession == activeSession) {
                                placeholder[0].setText(ans);
                                placeholder[1].setText(meta);
                                placeholder[1].setVisibility(View.VISIBLE);
                                scrollToBottom();
                            }
                        });
                        return;
                    }
                }

                // 🛒 跨 App 雙腦自動比價管線（Collect-All → Handoff Once：MAI-UI 一口氣採集多個 App → 只切一次 Gemma 4 總結比價！）
                MultiAppComparePlanner.ComparePlan comparePlan = MultiAppComparePlanner.parse(MainActivity.this, text);
                if (comparePlan != null) {
                    StringBuilder cLog = new StringBuilder();
                    java.util.LinkedHashMap<String, List<String>> appPriceMap = new java.util.LinkedHashMap<>();
                    List<WhyLLMAccessibilityService.ScreenFrame> fallbackFrames = new ArrayList<>();
                    final boolean[] cmpStopped = {false};
                    final boolean[] cmpPaused = {false};
                    activeAgentStopRef = cmpStopped;

                    if (!WhyLLMAccessibilityService.isRunning()) {
                        String msg = "偵測到跨 App 比價（" + comparePlan.apps.size() + " 個平台），請先點右上角 ⋮ → 開啟「無障礙操作」。";
                        runOnUiThread(() -> {
                            targetSession.messages.add(new ChatMsg(false, msg, "跨 App 比價"));
                            saveChatHistoryToDisk();
                            if (targetSession == activeSession) {
                                placeholder[0].setText(msg);
                                placeholder[1].setText("跨 App 比價");
                                placeholder[1].setVisibility(View.VISIBLE);
                                scrollToBottom();
                            }
                        });
                        return;
                    }

                    PowerManager.WakeLock cmpWake = null;
                    try {
                        PowerManager pmSys = (PowerManager) getSystemService(Context.POWER_SERVICE);
                        if (pmSys != null) {
                            cmpWake = pmSys.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ON_AFTER_RELEASE, "whyllm:compare");
                            cmpWake.acquire(8 * 60 * 1000L);
                        }
                    } catch (Throwable ignored) {}

                    WhyLLMAccessibilityService cInitSvc = WhyLLMAccessibilityService.getInstance();
                    if (cInitSvc != null) {
                        cInitSvc.showHud("🛒 跨 App 比價準備中", new AgentFloatingHud.HudListener() {
                            @Override public void onStopRequested() { cmpStopped[0] = true; cmpPaused[0] = false; }
                            @Override public void onSteerMessage(String m) {}
                            @Override public void onFinishBurstNow() {}
                            @Override public void onTogglePause(boolean p) { cmpPaused[0] = p; }
                        });
                    }

                    try {
                        GuiProtocolAdapter.Protocol cmpProto = GuiProtocolAdapter.detectProtocol(modelLabel);
                        boolean cmpUiTars15 = modelLabel != null && modelLabel.toLowerCase().contains("ui-tars-1.5");

                        // ===== 第一階段：全程由目前控手機模型（MAI-UI / UI-TARS）一口氣跑完所有 App，絕不中途反覆切換模型 =====
                        for (int ai = 0; ai < comparePlan.apps.size() && !cmpStopped[0]; ai++) {
                            MultiAppComparePlanner.TargetApp app = comparePlan.apps.get(ai);
                            List<String> itemsForApp = new ArrayList<>();
                            appPriceMap.put(app.displayName, itemsForApp);

                            WhyLLMAccessibilityService svc = WhyLLMAccessibilityService.getInstance();
                            if (svc == null) break;
                            svc.updateHud(
                                "🛒 採集 " + (ai + 1) + "/" + comparePlan.apps.size() + "：" + app.displayName,
                                "正在打開「" + app.displayName + "」搜尋「" + comparePlan.productQuery + "」…",
                                AgentFloatingHud.Mood.ACTING, true
                            );

                            // 1. 直接啟動該 App，動態等待直到真的切到前景（冷啟動最長等 3.6s，熱啟動 <1s 秒進！）
                            final String pkgToOpen = app.packageName;
                            runOnUiThread(() -> {
                                try {
                                    Intent li = getPackageManager().getLaunchIntentForPackage(pkgToOpen);
                                    if (li != null) {
                                        li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                        startActivity(li);
                                    }
                                } catch (Throwable ignored) {}
                            });
                            boolean arrived = false;
                            for (int w = 0; w < 24 && !cmpStopped[0]; w++) {
                                while (cmpPaused[0] && !cmpStopped[0]) {
                                    try { Thread.sleep(150); } catch (InterruptedException ignored) {}
                                }
                                try { Thread.sleep(150); } catch (InterruptedException ignored) {}
                                if (pkgToOpen.equals(svc.getCurrentPackageName())) {
                                    arrived = true;
                                    break;
                                }
                            }
                            if (cmpStopped[0]) break;
                            // 等首頁／開屏渲染穩定（1.2s），並順手關掉可能的開屏廣告或紅包彈窗
                            for (int w = 0; w < (arrived ? 12 : 10) && !cmpStopped[0]; w++) {
                                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                            }
                            if (cmpStopped[0]) break;
                            if (svc.dismissCommonSplashOrPopup()) {
                                for (int w = 0; w < 8 && !cmpStopped[0]; w++) {
                                    try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                }
                            }
                            if (cmpStopped[0]) break;

                            // 1.5 強制確保回到該 App「主頁頂部」（避免上次背景停在商品頁／購物車／消息／店鋪頁搜錯地方！）
                            svc.updateHud(
                                "🛒 " + app.displayName + "：回到首頁",
                                "確認位於主頁頂部搜尋欄…",
                                AgentFloatingHud.Mood.ACTING, true
                            );
                            if (!svc.ensureOnAppHomeTab(pkgToOpen) && !cmpStopped[0]) {
                                // 若連按返回鍵不小心退回桌面，立刻把目標 App 重新拉回前景（此時必定落在首頁！）
                                runOnUiThread(() -> {
                                    try {
                                        Intent li = getPackageManager().getLaunchIntentForPackage(pkgToOpen);
                                        if (li != null) {
                                            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                            startActivity(li);
                                        }
                                    } catch (Throwable ignored) {}
                                });
                                for (int w = 0; w < 14 && !cmpStopped[0]; w++) {
                                    try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                }
                            }
                            if (cmpStopped[0]) break;

                            // 2. 先試通用無障礙頂部搜尋框快搜（三層定位：viewId → 文字 → 頂部寬膠囊搜尋欄）
                            boolean searched = false;
                            String kwLower = comparePlan.productQuery.toLowerCase();
                            if (!comparePlan.productQuery.isEmpty()) {
                                svc.updateHud(
                                    "🛒 " + app.displayName + "：搜尋中",
                                    "正在自動點擊搜尋欄並輸入「" + comparePlan.productQuery + "」…",
                                    AgentFloatingHud.Mood.ACTING, true
                                );
                                searched = svc.tryAutoSearchInCurrentApp(comparePlan.productQuery);
                                if (searched) {
                                    cLog.append("\n• ").append(app.displayName).append("：已自動填入並搜尋「").append(comparePlan.productQuery).append("」");
                                    for (int w = 0; w < 22 && !cmpStopped[0]; w++) {
                                        try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                    }
                                }
                            }

                            // 3. 驗證是否真的進入「目標商品的搜尋結果頁」（絕不把淘寶／拼多多首頁猜你喜歡的隨機價格誤判成搜尋結果！）
                            List<String> firstScan = svc.dumpPriceOrientedSnippets();
                            int pricedNow = 0;
                            int kwHitNow = 0;
                            for (String s : firstScan) {
                                if (MultiAppComparePlanner.looksLikePriceItem(s)) pricedNow++;
                                if (!kwLower.isEmpty() && s.toLowerCase().contains(kwLower)) kwHitNow++;
                            }

                            if (!searched || (kwHitNow == 0 && pricedNow < 2)) {
                                if (activeAgentHasVision() && !cmpStopped[0]) {
                                    GenerationConfig navCfg = cfgCopy.copy();
                                    navCfg.nPredict = 96;
                                    navCfg.temperature = 0f;
                                    String subGoal = "在「" + app.displayName + "」頂部點擊搜尋框並搜尋「" + comparePlan.productQuery
                                        + "」（目前仍在首頁或被廣告遮擋，請先點頂部搜尋欄或關閉彈窗，不要點首頁推薦商品）";
                                    for (int ns = 1; ns <= 4 && !cmpStopped[0]; ns++) {
                                        while (cmpPaused[0] && !cmpStopped[0]) {
                                            try { Thread.sleep(150); } catch (InterruptedException ignored) {}
                                        }
                                        // 僅在「確實已搜尋」或「畫面上真的出現目標商品名（如拖把）+價格」時才提早結束導航！
                                        if (ns > 1) {
                                            List<String> curScan = svc.dumpPriceOrientedSnippets();
                                            int pCnt = 0, kCnt = 0;
                                            for (String s : curScan) {
                                                if (MultiAppComparePlanner.looksLikePriceItem(s)) pCnt++;
                                                if (!kwLower.isEmpty() && s.toLowerCase().contains(kwLower)) kCnt++;
                                            }
                                            if ((searched && pCnt >= 2) || (kCnt >= 1 && pCnt >= 2)) break;
                                        }

                                        svc.updateHud(
                                            "🛒 " + app.displayName + "（視覺導航 " + ns + "/4）",
                                            "由 " + activeAgentBackendName() + " 定位搜尋框並搜尋「" + comparePlan.productQuery + "」…",
                                            AgentFloatingHud.Mood.THINKING, true
                                        );
                                        WhyLLMAccessibilityService.ScreenFrame nf = svc.captureScreenRgb(224);
                                        if (nf == null) break;
                                        String uiH = svc.dumpCompactUiHints(12);
                                        String np = "目標：" + subGoal + "\n前景 App：" + app.packageName
                                            + (uiH.isEmpty() ? "" : ("\n可互動按鈕：" + uiH))
                                            + "\n請執行下一步動作（點擊頂部搜尋框、輸入關鍵字或點搜索；確定已到達「" + comparePlan.productQuery + "」搜尋結果頁才輸出 done）。";
                                        String nOut = activeAgentInfer(
                                            GuiProtocolAdapter.buildSystemPrompt(cmpProto, subGoal), np, nf, navCfg, null
                                        ).trim();
                                        GuiProtocolAdapter.ParsedDecision pd = GuiProtocolAdapter.parseOutput(
                                            cmpProto, nOut, nf.width, nf.height, cmpUiTars15);
                                        if (pd.action == null || pd.action.isEmpty() || pd.action.toLowerCase().startsWith("done(")) break;
                                        executeVisualAction(svc, pd.action, new StringBuilder());
                                        for (int w = 0; w < 14 && !cmpStopped[0]; w++) {
                                            try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                        }
                                        // 視覺模型剛幫忙點開搜尋框或關掉彈窗後，立刻再跑一次 0ms 無障礙快搜直接把關鍵字填進去送出！
                                        if (!searched && !comparePlan.productQuery.isEmpty() && !cmpStopped[0]) {
                                            if (svc.tryAutoSearchInCurrentApp(comparePlan.productQuery)) {
                                                searched = true;
                                                cLog.append("\n• ").append(app.displayName).append("：已輔助定位並搜尋「").append(comparePlan.productQuery).append("」");
                                                for (int w = 0; w < 22 && !cmpStopped[0]; w++) {
                                                    try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                                }
                                                break;
                                            }
                                        }
                                    }
                                }
                            }

                            // 4. 在商品列表頁連滑 3 頁（0 毫秒卡片分組抓取「商品標題 | 價格 | 銷量」）
                            java.util.LinkedHashSet<String> appDedup = new java.util.LinkedHashSet<>();
                            for (int pg = 0; pg < 3 && !cmpStopped[0]; pg++) {
                                List<String> cards = svc.dumpPriceOrientedSnippets();
                                appDedup.addAll(cards);
                                svc.updateHud(
                                    "🛒 採集 " + app.displayName + "（第 " + (pg + 1) + "/3 頁）",
                                    "已收錄 " + appDedup.size() + " 筆商品卡片…",
                                    AgentFloatingHud.Mood.ACTING, false
                                );
                                if (pg == 0) {
                                    int pCnt = 0;
                                    for (String s : appDedup) if (MultiAppComparePlanner.looksLikePriceItem(s)) pCnt++;
                                    if (pCnt < 2 && fallbackFrames.size() < 4) {
                                        WhyLLMAccessibilityService.ScreenFrame ff = svc.captureScreenRgb(224);
                                        if (ff != null) fallbackFrames.add(ff);
                                    }
                                }
                                if (pg < 2) {
                                    svc.performScroll("down");
                                    for (int w = 0; w < 15 && !cmpStopped[0]; w++) {
                                        try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                    }
                                }
                            }
                            itemsForApp.addAll(appDedup);
                            cLog.append(String.format("\n✓ %s：採集 %d 筆商品卡片", app.displayName, itemsForApp.size()));
                            final String liveProg = "【跨 App 採集中…】" + cLog.toString();
                            runOnUiThread(() -> {
                                if (targetSession == activeSession) placeholder[0].setText(liveProg);
                            });
                        }

                        // ===== 第二階段：唯一一次雙腦接力（嚴格先卸載 MAI-UI → 載入 Gemma 4 LiteRT → 一次產出完整比價報告 → 切回 MAI-UI）=====
                        if (!cmpStopped[0]) {
                            WhyLLMAccessibilityService sumSvc = WhyLLMAccessibilityService.getInstance();
                            boolean handedOff = false;
                            File prevGguf = null;
                            File summaryLitert = (dualBrainHandoff && vlmLoaded) ? findBestSummaryLitertModel() : null;
                            WhyLLMAccessibilityService.ScreenFrame cmpCollage = fallbackFrames.isEmpty()
                                ? null : WhyLLMAccessibilityService.ScreenFrame.stitchContactSheet(fallbackFrames);

                            if (summaryLitert != null) {
                                prevGguf = (currentModelName != null) ? new File(getModelsDir(), currentModelName) : findMainGgufFile();
                                if (sumSvc != null) {
                                    sumSvc.updateHud("🧠 雙腦接力比價中",
                                        "全部 App 採集完成！卸載 " + modelLabel + " → 切換 " + summaryLitert.getName() + " 一次分析…",
                                        AgentFloatingHud.Mood.LEARNING, true);
                                }
                                try {
                                    VlmNativeEngine.unload();
                                    boolean lVis = LiteRtEngine.load(getApplicationContext(), summaryLitert, litertBackendPref);
                                    if (cmpCollage == null || lVis) {
                                        handedOff = true;
                                        cLog.append("\n🧠 [雙腦接力] 已切至 ").append(summaryLitert.getName())
                                            .append("（").append(LiteRtEngine.getBackendName()).append("）進行跨平台總結比價");
                                    } else {
                                        LiteRtEngine.unload();
                                        if (prevGguf != null && prevGguf.exists()) {
                                            VlmNativeEngine.load(prevGguf, findMmprojFileFor(prevGguf), useVulkanGpu);
                                        }
                                    }
                                } catch (Throwable ht) {
                                    LiteRtEngine.unload();
                                    if (prevGguf != null && prevGguf.exists()) {
                                        try { VlmNativeEngine.load(prevGguf, findMmprojFileFor(prevGguf), useVulkanGpu); } catch (Throwable ignored) {}
                                    }
                                }
                            }

                            try {
                                String cmpPrompt = MultiAppComparePlanner.buildComparisonPrompt(comparePlan, appPriceMap, text);
                                GenerationConfig cmpCfg = cfgCopy.copy();
                                cmpCfg.nPredict = 720;
                                cmpCfg.temperature = 0.2f;

                                Qwen3NativeEngine.StreamCallback cmpCb = partial -> runOnUiThread(() -> {
                                    if (targetSession == activeSession && partial != null && !partial.isEmpty()) {
                                        placeholder[0].setText("【跨 App 價格對比報告（生成中…）】\n" + partial);
                                        scrollToBottom();
                                    }
                                });

                                long tSum0 = System.nanoTime();
                                String report = (handedOff
                                    ? LiteRtEngine.infer(MultiAppComparePlanner.COMPARE_SYSTEM_PROMPT, cmpPrompt, cmpCollage, cmpCfg, cmpCb)
                                    : activeAgentInfer(MultiAppComparePlanner.COMPARE_SYSTEM_PROMPT, cmpPrompt, cmpCollage, cmpCfg, cmpCb)).trim();
                                double sumSec = (System.nanoTime() - tSum0) / 1e9;
                                String usedBe = handedOff ? LiteRtEngine.getBackendName() : activeAgentBackendName();
                                cLog.append(String.format("\n⚡ 跨平台比價分析（%s）：%.1f 秒", usedBe, sumSec));
                                if (handedOff || litertLoaded) {
                                    String bi = LiteRtEngine.getLastBenchmarkSummary();
                                    if (!bi.isEmpty()) cLog.append("\n⚡ LiteRT 效能：").append(bi);
                                }
                                if (!report.isEmpty()) {
                                    cLog.insert(0, "【跨 App 價格對比報告】\n" + report + "\n\n--- 採集紀錄 ---");
                                }
                            } finally {
                                if (handedOff) {
                                    LiteRtEngine.unload();
                                    if (prevGguf != null && prevGguf.exists()) {
                                        try {
                                            VlmNativeEngine.load(prevGguf, findMmprojFileFor(prevGguf), useVulkanGpu);
                                            cLog.append("\n🧠 [接力完成] 已自動載回控手機模型：").append(prevGguf.getName());
                                        } catch (Throwable ignored) {}
                                    }
                                }
                            }
                        } else {
                            cLog.append("\n[使用者已手動停止比價]");
                        }
                    } finally {
                        WhyLLMAccessibilityService endS = WhyLLMAccessibilityService.getInstance();
                        if (endS != null) endS.dismissHud();
                        try { if (cmpWake != null && cmpWake.isHeld()) cmpWake.release(); } catch (Throwable ignored) {}
                    }

                    double totalSec = (System.nanoTime() - t0) / 1e9;
                    String finalText = cLog.toString().trim();
                    String finalMeta = String.format("🛒 跨 App 雙腦比價（%d平台）· %.1f 秒", comparePlan.apps.size(), totalSec);
                    runOnUiThread(() -> {
                        targetSession.messages.add(new ChatMsg(false, finalText, finalMeta));
                        saveChatHistoryToDisk();
                        if (targetSession == activeSession) {
                            placeholder[0].setText(finalText);
                            placeholder[1].setText(finalMeta);
                            placeholder[1].setVisibility(View.VISIBLE);
                            scrollToBottom();
                        }
                    });
                    return;
                }

                // 💻 Termux ＋ Shizuku 雙通道終端操控管線（含「用下載圖片建站」與「美化／改色／重設計既有網站」！）
                boolean hasPrevSite = UniversalReActAgent.hasExistingPreviewSite(MainActivity.this);
                boolean isEditSite = TermuxController.isWebsiteEditTask(text, hasPrevSite);
                if (TermuxController.isTermuxOrShizukuTask(text) || TermuxController.isLocalGallerySiteOnlyTask(text) || isEditSite) {
                    String lowT = text.toLowerCase();
                    // 若純粹要求連線／授權 Shizuku
                    if (lowT.contains("shizuku") && (lowT.contains("連") || lowT.contains("连") || lowT.contains("授權") || lowT.contains("授权") || lowT.contains("狀態") || lowT.contains("状态"))) {
                        final String[] szMsg = new String[1];
                        runOnUiThread(() -> szMsg[0] = ShizukuBridge.requestPermissionOrOpenApp(MainActivity.this));
                        try { Thread.sleep(250); } catch (InterruptedException ignored) {}
                        String reply = "⚡ Shizuku 狀態：" + ShizukuBridge.getStatusLabel() + "\n" + (szMsg[0] != null ? szMsg[0] : "");
                        if (ShizukuBridge.isReady()) {
                            ShizukuBridge.ExecResult ping = ShizukuBridge.execShell("id && getprop ro.product.model", 4000);
                            if (ping.ok) {
                                reply += "\n\n【ADB Shell 實測回傳（" + ping.elapsedMs + "ms）】\n" + ping.combinedOutput();
                            }
                        }
                        final String fReply = reply.trim();
                        final String fMeta = "Shizuku 橋接 · " + ShizukuBridge.getStatusLabel();
                        runOnUiThread(() -> {
                            targetSession.messages.add(new ChatMsg(false, fReply, fMeta));
                            saveChatHistoryToDisk();
                            if (targetSession == activeSession) {
                                placeholder[0].setText(fReply);
                                placeholder[1].setText(fMeta);
                                placeholder[1].setVisibility(View.VISIBLE);
                                scrollToBottom();
                            }
                        });
                        return;
                    }

                    final boolean[] termStopped = {false};
                    activeAgentStopRef = termStopped;
                    StringBuilder tLog = new StringBuilder();

                    // 0. 若任務是「製作小網站」或「美化／改色／修改既有網站」：真實改寫 index.html（保留既有圖片）＋ cache-bust 立即重開瀏覽器！
                    if (TermuxController.isMiniWebsiteTask(text) || isEditSite) {
                        runOnUiThread(() -> {
                            if (targetSession == activeSession) {
                                placeholder[0].setText(isEditSite ? "🎨 正在修改並美化網站樣式…" : "🌐 正在掃描已下載圖片並生成相簿網站…");
                            }
                        });
                        java.util.List<String> galleryImgs;
                        String html = null;
                        if (isEditSite && hasPrevSite) {
                            String existingHtml = UniversalReActAgent.readExistingPreviewHtml(MainActivity.this);
                            TermuxController.HtmlPatchResult patched = TermuxController.patchExistingWebsiteHtml(existingHtml, text);
                            if (patched.applied) {
                                html = patched.updatedHtml;
                                tLog.append("🎨 已在現有 `index.html` 上完成真實修改（保留既有圖片與先前所有樣式）：\n")
                                    .append(patched.summary).append("\n");
                            } else {
                                // 若為自由樣式要求（非預設關鍵字），請本地模型只輸出 <css>...</css> 真實注入並寫檔！
                                runOnUiThread(() -> {
                                    if (targetSession == activeSession) placeholder[0].setText("🎨 正在請本地模型產生 CSS 補丁並寫入 index.html…");
                                });
                                GenerationConfig cssCfg = cfgCopy.copy();
                                cssCfg.nPredict = 220;
                                cssCfg.temperature = 0.2f;
                                String cssRaw = activeAgentInfer(
                                    "你是前端 CSS 專家。頁面的主要選擇器為 body、header、h1、header p、.grid、.item、.item img、.item figcaption。請只輸出一段可直接注入的純 CSS，嚴格用 <css>...</css> 包起來，不要解釋。",
                                    "使用者修改需求：" + text + "\n請輸出 <css>...</css>：", null, cssCfg, null
                                ).trim();
                                String cssCode = extractXmlTag(cssRaw, "css");
                                if (cssCode != null && !cssCode.trim().isEmpty()) {
                                    html = TermuxController.appendCustomCssBlock(existingHtml, cssCode);
                                    tLog.append("🎨 已由本地模型產生真實 CSS 補丁並寫入 `index.html`：\n```css\n")
                                        .append(cssCode.trim()).append("\n```\n");
                                }
                            }
                            galleryImgs = UniversalReActAgent.listExistingGalleryImages(MainActivity.this);
                        } else if (TermuxController.wantsUseLocalImagesForSite(text)) {
                            galleryImgs = UniversalReActAgent.copyRecentImagesToPreviewGallery(
                                MainActivity.this, Math.max(6, PhoneTools.parseRequestedImageCount(text)), 0L);
                        } else {
                            galleryImgs = java.util.Collections.emptyList();
                        }

                        if (html == null) {
                            html = TermuxController.buildGalleryWebsiteHtml(text, galleryImgs);
                            if (isEditSite) {
                                tLog.append("🎨 已真實重建本機網站 `index.html`（套用你指定的新風格，並保留 ").append(galleryImgs.size()).append(" 張圖片＋主題切換列）！\n");
                            } else if (!galleryImgs.isEmpty()) {
                                tLog.append("🖼️ 已自動從手機下載資料夾載入 ").append(galleryImgs.size()).append(" 張真實圖片並生成響應式相簿網站（支援點擊放大與主題切換）！\n");
                            } else {
                                tLog.append("🌐 偵測到「製作小網站」任務，已建立高質感響應式網頁：\n");
                            }
                        }
                        String termCmd = TermuxController.buildTermuxWebsiteCommand(html);

                        // 步驟 1：寫入 Termux ~/mysite/index.html（Base64 零亂碼）並嘗試啟動 port 8080
                        if (TermuxController.wantsTermuxUi(text) && !termStopped[0]) {
                            WhyLLMAccessibilityService tSvc = WhyLLMAccessibilityService.getInstance();
                            if (tSvc != null) {
                                tSvc.showHud("🌐 寫入 Termux 網站中", new AgentFloatingHud.HudListener() {
                                    @Override public void onStopRequested() { termStopped[0] = true; }
                                    @Override public void onSteerMessage(String m) {}
                                    @Override public void onFinishBurstNow() {}
                                    @Override public void onTogglePause(boolean p) {}
                                });
                            }
                            try {
                                String uiRes = TermuxController.runInsideTermuxUi(MainActivity.this, tSvc, termCmd, termStopped);
                                tLog.append("\n1️⃣ 【Termux 寫檔與啟動】\n").append(uiRes);
                            } finally {
                                if (tSvc != null) tSvc.dismissHud();
                            }
                        }

                        // 步驟 2：同步啟動 whyllm 內建穩定 HTTP 預覽伺服器（加上時間戳避免 Chrome 顯示舊快取！）
                        String previewUrl = null;
                        if (!termStopped[0]) {
                            try {
                                String baseUrl = UniversalReActAgent.publishLocalPreviewSite(MainActivity.this, "index.html", html);
                                previewUrl = baseUrl + "?v=" + (System.currentTimeMillis() / 1000L);
                                tLog.append("\n\n2️⃣ 【本機穩定預覽伺服器】\n已真實寫入並刷新：").append(previewUrl);
                            } catch (Throwable pt) {
                                tLog.append("\n\n2️⃣ 【本機預覽伺服器】啟動失敗：").append(pt.getMessage());
                            }
                        }

                        // 步驟 3：自動用 Chrome / 瀏覽器開啟剛建好的網站
                        if (previewUrl != null && !termStopped[0]) {
                            try {
                                android.content.Intent viewIntent = new android.content.Intent(
                                    android.content.Intent.ACTION_VIEW, android.net.Uri.parse(previewUrl)
                                );
                                viewIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                                startActivity(viewIntent);
                                tLog.append("\n\n3️⃣ 【瀏覽器預覽】\n已自動開啟網站預覽頁面！");
                            } catch (Throwable vt) {
                                tLog.append("\n\n3️⃣ 請手動在瀏覽器開啟：").append(previewUrl);
                            }
                        }

                        double sec = (System.nanoTime() - t0) / 1e9;
                        String finalAns = tLog.toString().trim();
                        String finalMeta = String.format("🌐 Termux 建站流程 · %.1f 秒 · 完成", sec);
                        runOnUiThread(() -> {
                            targetSession.messages.add(new ChatMsg(false, finalAns, finalMeta));
                            saveChatHistoryToDisk();
                            if (targetSession == activeSession) {
                                placeholder[0].setText(finalAns);
                                placeholder[1].setText(finalMeta);
                                placeholder[1].setVisibility(View.VISIBLE);
                                scrollToBottom();
                            }
                        });
                        return;
                    }

                    // 1. 決定要執行的安全 Shell 指令（0ms 確定性解析 → 備援純文字 LLM 生成＋幻覺指令攔截）
                    String cmd = TermuxController.resolveDeterministicCommand(text);
                    if (cmd == null || cmd.isEmpty()) {
                        runOnUiThread(() -> {
                            if (targetSession == activeSession) placeholder[0].setText("💻 正在生成終端指令…");
                        });
                        GenerationConfig cmdCfg = cfgCopy.copy();
                        cmdCfg.nPredict = 96;
                        cmdCfg.temperature = 0f;
                        String gen = activeAgentInfer(TermuxController.SHELL_GEN_SYSTEM_PROMPT,
                            "使用者需求：" + text + "\n請輸出單行合法 bash / sh 指令（禁止編造 termux::install 等不存在指令），包在 <cmd>...</cmd> 內：", null, cmdCfg, null).trim();
                        String parsedCmd = extractXmlTag(gen, "cmd");
                        if (parsedCmd != null && !parsedCmd.isEmpty()) {
                            cmd = parsedCmd.replaceAll("[\\r\\n]+", " ").trim();
                        }
                    }

                    if (TermuxController.isLikelyHallucinatedCommand(cmd)) {
                        String badCmd = cmd == null ? "（空）" : cmd;
                        String helpAns = "⚠️ 本地小模型產生了不存在或無效的終端指令：`" + badCmd + "`\n"
                            + "已主動攔截，避免卡在 `exit=127`。\n\n"
                            + "💡 你可以：\n"
                            + "• 直接用反引號指定指令（例如：`pkg update` 或 `ls -la`）\n"
                            + "• 或啟用右上角 ⋮ →「☁️ 雲端大腦 API」，交給高智能多輪 ReAct Agent 自主規劃與除錯。";
                        double sec = (System.nanoTime() - t0) / 1e9;
                        String finalMeta = String.format("💻 Termux 指令防護 · %.1f 秒", sec);
                        runOnUiThread(() -> {
                            targetSession.messages.add(new ChatMsg(false, helpAns, finalMeta));
                            saveChatHistoryToDisk();
                            if (targetSession == activeSession) {
                                placeholder[0].setText(helpAns);
                                placeholder[1].setText(finalMeta);
                                placeholder[1].setVisibility(View.VISIBLE);
                                scrollToBottom();
                            }
                        });
                        return;
                    }
                    tLog.append("💻 執行指令：\n").append(cmd);

                    // 2. 若使用者要求「打開 Termux 操控」，自動打開 Termux 並貼上＋換行執行（免設 allow-external-apps！）
                    boolean ranInTermuxUi = false;
                    if (TermuxController.wantsTermuxUi(text) && !termStopped[0]) {
                        WhyLLMAccessibilityService tSvc = WhyLLMAccessibilityService.getInstance();
                        if (tSvc != null) {
                            tSvc.showHud("💻 操控 Termux 中", new AgentFloatingHud.HudListener() {
                                @Override public void onStopRequested() { termStopped[0] = true; }
                                @Override public void onSteerMessage(String m) {}
                                @Override public void onFinishBurstNow() {}
                                @Override public void onTogglePause(boolean p) {}
                            });
                        }
                        try {
                            String uiRes = TermuxController.runInsideTermuxUi(MainActivity.this, tSvc, cmd, termStopped);
                            tLog.append("\n\n【Termux 畫面操控】\n").append(uiRes);
                            ranInTermuxUi = true;
                        } finally {
                            if (tSvc != null) tSvc.dismissHud();
                        }
                    }

                    // 3. 若 Shizuku 已授權且指令適用於 Android /system/bin/sh（排除 Termux 專屬指令，避免 exit=127 誤報！）
                    if (ShizukuBridge.isReady() && !termStopped[0]) {
                        if (ranInTermuxUi && TermuxController.isTermuxOnlyCommand(cmd)) {
                            tLog.append("\n\nℹ️ 此指令屬於 Termux 環境專屬指令，已僅於 Termux 執行（略過 Shizuku Android sh 避免 exit=127）。");
                        } else {
                            ShizukuBridge.ExecResult res = ShizukuBridge.execShell(cmd, 12000);
                            tLog.append("\n\n【Shizuku ADB Shell 實時回傳（").append(res.elapsedMs).append("ms · exit=").append(res.exitCode).append("）】\n");
                            String outStr = res.combinedOutput();
                            tLog.append(outStr.isEmpty() ? "（指令已執行完成，無文字輸出）" : outStr);
                        }
                    } else if (!termStopped[0]) {
                        // 尚未授權 Shizuku 時：若查詢的是本機資訊，立即用系統公開 API 補上本機詳細資訊並引導一鍵授權 Shizuku
                        if (lowT.contains("本機") || lowT.contains("本机") || lowT.contains("信息") || lowT.contains("資訊") || lowT.contains("配置")) {
                            tLog.append("\n\n【本機基礎資訊（免 Shizuku 直讀）】\n")
                                .append(TermuxController.readBasicDeviceInfoFallback(MainActivity.this));
                        }
                        tLog.append("\n\n💡 提示：目前 Shizuku 狀態為「").append(ShizukuBridge.getStatusLabel())
                            .append("」。點右上角 ⋮ →「Shizuku」完成授權後，whyllm 即可直接用 ADB Shell (uid=2000) 執行任意系統指令並把完整輸出直接讀回對話框！");
                    }

                    double sec = (System.nanoTime() - t0) / 1e9;
                    String finalAns = tLog.toString().trim();
                    String finalMeta = String.format("💻 Termux / Shizuku 操控 · %.1f 秒 · %s", sec,
                        ShizukuBridge.isReady() ? "Shizuku ADB" : "無障礙貼上");
                    runOnUiThread(() -> {
                        targetSession.messages.add(new ChatMsg(false, finalAns, finalMeta));
                        saveChatHistoryToDisk();
                        if (targetSession == activeSession) {
                            placeholder[0].setText(finalAns);
                            placeholder[1].setText(finalMeta);
                            placeholder[1].setVisibility(View.VISIBLE);
                            scrollToBottom();
                        }
                    });
                    return;
                }

                String autoKnowledgeTool = KnowledgeTools.detectAutoTool(MainActivity.this, text);
                boolean wantsKnowledgeRag = (autoKnowledgeTool != null);
                boolean wantsVisualAgent = !wantsKnowledgeRag && (text.contains("打開") || text.contains("打开") || text.contains("刷")
                    || text.contains("下載") || text.contains("下载") || text.contains("保存")
                    || text.contains("蒐集") || text.contains("收集") || text.contains("幫我") || text.contains("帮我")
                    || text.contains("搜尋") || text.contains("搜索") || text.contains("找") || text.contains("搵") || text.contains("點") || text.contains("点")
                    || text.contains("總結") || text.contains("总结") || text.contains("整理") || text.contains("摘要"));

                boolean isActionTask = text.contains("下載") || text.contains("下载") || text.contains("保存")
                    || text.contains("點") || text.contains("点") || text.contains("發送") || text.contains("发送")
                    || text.contains("搜尋") || text.contains("搜索") || text.contains("留言") || text.contains("按讚")
                    || text.contains("點讚") || text.contains("点赞") || text.contains("收藏") || text.contains("關注")
                    || text.contains("关注") || text.contains("找");

                boolean isSummarizeTask = text.contains("總結") || text.contains("总结")
                    || text.contains("整理") || text.contains("摘要") || text.contains("話題") || text.contains("话题")
                    || text.contains("蒐集") || text.contains("收集") || text.contains("新聞") || text.contains("新闻")
                    || text.contains("看看") || text.contains("刷");

                boolean useTurboBatchMode = isSummarizeTask && !isActionTask;

                if (wantsVisualAgent && (activeAgentHasVision() || useTurboBatchMode)) {
                    StringBuilder log = new StringBuilder();
                    AgentMemoryManager.WorkingMemory wm = new AgentMemoryManager.WorkingMemory(text);
                    boolean taskSucceeded = false;
                    String finalDoneMsg = "";

                    // 1. 動態掃描手機全部已安裝 App（零寫死），若任務提到某 App 就先全螢幕啟動並鎖定正確包名
                    final PhoneTools.ToolResult[] launchRes = new PhoneTools.ToolResult[1];
                    runOnUiThread(() -> launchRes[0] = PhoneTools.tryLaunchMentionedApp(MainActivity.this, text));
                    try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
                    if (launchRes[0] != null) {
                        log.append(launchRes[0].reply);
                        if (launchRes[0].launchedPackage != null && !launchRes[0].launchedPackage.isEmpty()) {
                            wm.activePackage = launchRes[0].launchedPackage;
                        }
                    }
                    String cmpMissHint = MultiAppComparePlanner.diagnoseMissingCompareApps(MainActivity.this, text);
                    if (!cmpMissHint.isEmpty()) {
                        log.append("\n⚠️ ").append(cmpMissHint);
                    }

                    if (!WhyLLMAccessibilityService.isRunning()) {
                        log.append("\n尚未開啟「無障礙操作」，請點右上角 ⋮ → 開啟無障礙操作，才能自動看圖點擊下一步。");
                    } else {
                        final boolean[] userStopped = {false};
                        activeAgentStopRef = userStopped;
                        final boolean[] userPaused = {false};
                        final boolean[] finishBurstEarly = {false};
                        final String[] pendingSteer = {null};
                        final List<String> allHumanDemos = new ArrayList<>();

                        WhyLLMAccessibilityService initSvc = WhyLLMAccessibilityService.getInstance();
                        if (initSvc != null) {
                            initSvc.showHud("小藍貓準備中", new AgentFloatingHud.HudListener() {
                                @Override
                                public void onStopRequested() {
                                    userStopped[0] = true;
                                    userPaused[0] = false;
                                }

                                @Override
                                public void onSteerMessage(String msg) {
                                    pendingSteer[0] = msg;
                                }

                                @Override
                                public void onFinishBurstNow() {
                                    finishBurstEarly[0] = true;
                                }

                                @Override
                                public void onTogglePause(boolean paused) {
                                    userPaused[0] = paused;
                                    WhyLLMAccessibilityService s = WhyLLMAccessibilityService.getInstance();
                                    if (s != null) {
                                        s.setDemoRecording(paused);
                                        if (paused) {
                                            s.updateHud("⏸ 主人接管示範中",
                                                "我先讓開～你直接操作一遍，做完點「▶ 繼續」我幫你學進 SKILL！",
                                                AgentFloatingHud.Mood.PAUSED_TAKEOVER, false);
                                        } else {
                                            s.updateHud("▶ 小藍貓接手繼續",
                                                "收到你的示範！馬上接著執行…",
                                                AgentFloatingHud.Mood.THINKING, true);
                                        }
                                    }
                                }
                            });
                        }

                        // 任務期間保持螢幕常亮，徹底防止長任務跑到一半自動息屏鎖屏（com.android.systemui）
                        PowerManager.WakeLock wakeLock = null;
                        try {
                            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                            if (pm != null) {
                                @SuppressWarnings("deprecation")
                                int flags = PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ON_AFTER_RELEASE;
                                wakeLock = pm.newWakeLock(flags, "whyllm:VisualAgentWake");
                                wakeLock.acquire(10 * 60 * 1000L);
                            }
                        } catch (Throwable ignored) {
                        }

                        try {
                        if (useTurboBatchMode) {
                            // ==================== 穩速 1.5秒/頁連刷 200 條 → 8K 上下文 Map-Reduce 深度總結 ====================
                            boolean wantsVisualBatch = text.contains("圖") || text.contains("图") || text.contains("照片")
                                || text.contains("穿搭") || text.contains("風格") || text.contains("风格")
                                || text.contains("畫面") || text.contains("画面") || text.contains("海報");
                            int targetPosts = wantsVisualBatch
                                ? parseRequestedPostCount(text, 80)
                                : parseRequestedPostCount(text, 200);
                            int maxPages = parseRequestedPageLimit(text, wantsVisualBatch ? 8 : 55);

                            List<WhyLLMAccessibilityService.ScreenFrame> burstFrames = new ArrayList<>();
                            long tBurst0 = System.nanoTime();
                            byte[] lastThumb = null;
                            int pagesScanned = 0;
                            int emptyStreak = 0;

                            WhyLLMAccessibilityService bInitSvc = WhyLLMAccessibilityService.getInstance();
                            if (bInitSvc != null) bInitSvc.setHudBurstFinishVisible(true);

                            for (int p = 1; p <= maxPages; p++) {
                                while (userPaused[0] && !userStopped[0]) {
                                    try { Thread.sleep(120); } catch (InterruptedException ignored) {}
                                }
                                if (userStopped[0]) {
                                    log.append("\n[使用者已從小藍貓浮窗停止任務]");
                                    break;
                                }
                                if (finishBurstEarly[0]) {
                                    log.append("\n[使用者點擊立即總結，提前結束刷屏]");
                                    break;
                                }
                                WhyLLMAccessibilityService svc = WhyLLMAccessibilityService.getInstance();
                                if (svc == null) break;

                                String curPkg = svc.getCurrentPackageName();
                                if (curPkg != null && curPkg.toLowerCase().contains("systemui")) {
                                    log.append("\n偵測到系統鎖屏／遮罩，停止連刷。");
                                    break;
                                }
                                if (!AgentMemoryManager.isSystemPackage(curPkg) && !curPkg.equals(getPackageName())) {
                                    wm.activePackage = curPkg;
                                }

                                List<String> pageSnippets = svc.dumpVisibleFeedSnippets(18, 1600);
                                int added = wm.addScreenSnippets(pageSnippets);
                                pagesScanned++;
                                if (added == 0) emptyStreak++;
                                else emptyStreak = 0;

                                // 僅在「需要視覺分析」或「前 4 頁純文字稀少」時才抓低負擔 196px 記憶體縮圖（上限 8 張用於 2×2 分批拼圖）
                                if ((wantsVisualBatch || (p <= 4 && wm.capturedFeedTexts.size() < 6)) && burstFrames.size() < 8) {
                                    WhyLLMAccessibilityService.ScreenFrame fr = svc.captureScreenRgb(196);
                                    if (fr != null) {
                                        double d = WhyLLMAccessibilityService.ScreenFrame.diffPercent(lastThumb, fr.thumb);
                                        lastThumb = fr.thumb;
                                        if (p == 1 || d >= 4.0) {
                                            burstFrames.add(fr);
                                        }
                                    }
                                }

                                svc.updateHud("⚡ 刷屏 " + wm.capturedFeedTexts.size() + "/" + targetPosts + " 條",
                                    "第 " + p + " 頁（1.5s/頁 · 本頁+" + added + "）"
                                    + (burstFrames.isEmpty() ? "\n想提前看結果可點「⚡ 立即總結」" : (" · " + burstFrames.size() + " 頁拼圖")),
                                    AgentFloatingHud.Mood.ACTING, false);

                                if (wm.capturedFeedTexts.size() >= targetPosts) {
                                    break;
                                }
                                if (emptyStreak >= 4) {
                                    log.append("\n連續 4 頁無新內容（可能已滑到底或載入完畢），進入總結。");
                                    break;
                                }
                                if (p < maxPages) {
                                    svc.performScroll("down", true);
                                    wm.scrollCount++;
                                    // 1.5 秒節奏：240ms 滑屏 + 1260ms 載入緩衝（讓網頁／動態牆穩定渲染）
                                    int waitTicks = (emptyStreak >= 2) ? 18 : 12;
                                    for (int w = 0; w < waitTicks && !userStopped[0] && !userPaused[0] && !finishBurstEarly[0]; w++) {
                                        try { Thread.sleep(105); } catch (InterruptedException ignored) {}
                                    }
                                }
                            }

                            if (bInitSvc != null) bInitSvc.setHudBurstFinishVisible(false);

                            double burstSec = (System.nanoTime() - tBurst0) / 1e9;
                            log.append(String.format("\n⚡ 連刷完成：%d 頁耗時 %.1f 秒（共捕獲 %d 條真實內容%s）",
                                pagesScanned, burstSec, wm.capturedFeedTexts.size(),
                                burstFrames.isEmpty() ? "" : ("、" + burstFrames.size() + " 張記憶體拼接畫面")));
                            wm.recordStep(1, "穩速連刷採集", "turbo_scroll(" + pagesScanned + ")",
                                "連刷 " + pagesScanned + " 頁捕獲 " + wm.capturedFeedTexts.size() + " 條", 100.0);

                            if (!userStopped[0]) {
                                WhyLLMAccessibilityService sumSvc = WhyLLMAccessibilityService.getInstance();
                                boolean runVisualCollage = activeAgentHasVision() && !burstFrames.isEmpty()
                                    && (wantsVisualBatch || wm.capturedFeedTexts.size() < 5);

                                // 🧠 雙腦自動接力：若目前是 MAI-UI / UI-TARS 等輕量控手機 GGUF，且手機已下載 Gemma 4 / Qwen3.5 .litertlm，
                                // 嚴格先卸載 GGUF → 載入 Gemma 4 LiteRT 跑大量分析 → 跑完立刻卸載 LiteRT 並載回原 GGUF（零雙引擎 OOM！）
                                boolean handedOffToLitert = false;
                                File prevGgufFile = null;
                                File summaryLitert = (dualBrainHandoff && vlmLoaded) ? findBestSummaryLitertModel() : null;
                                if (summaryLitert != null && (runVisualCollage || !wm.capturedFeedTexts.isEmpty())) {
                                    prevGgufFile = (currentModelName != null) ? new File(getModelsDir(), currentModelName) : findMainGgufFile();
                                    if (sumSvc != null) {
                                        sumSvc.updateHud("🧠 雙腦接力切換中",
                                            "釋放控手機模型 → 切換 " + summaryLitert.getName() + " 加速分析…",
                                            AgentFloatingHud.Mood.LEARNING, true);
                                    }
                                    try {
                                        VlmNativeEngine.unload();
                                        boolean lVis = LiteRtEngine.load(getApplicationContext(), summaryLitert, litertBackendPref);
                                        if (!runVisualCollage || lVis) {
                                            handedOffToLitert = true;
                                            log.append("\n🧠 [雙腦接力] 已暫時卸載 ").append(modelLabel)
                                               .append(" → 交由 ").append(summaryLitert.getName())
                                               .append("（").append(LiteRtEngine.getBackendName()).append("）加速總結");
                                        } else {
                                            // 視覺拼圖需要視覺支援；若該 LiteRT 無視覺則切回原模型
                                            LiteRtEngine.unload();
                                            if (prevGgufFile != null && prevGgufFile.exists()) {
                                                VlmNativeEngine.load(prevGgufFile, findMmprojFileFor(prevGgufFile), useVulkanGpu);
                                            }
                                        }
                                    } catch (Throwable ht) {
                                        LiteRtEngine.unload();
                                        if (prevGgufFile != null && prevGgufFile.exists()) {
                                            try { VlmNativeEngine.load(prevGgufFile, findMmprojFileFor(prevGgufFile), useVulkanGpu); } catch (Throwable ignored) {}
                                        }
                                    }
                                }

                                try {
                                if (runVisualCollage) {
                                    // 分批 2x2 拼接圖一次分析 4 頁（提速 4×，0 硬碟寫入）
                                    StringBuilder batchResults = new StringBuilder();
                                    int totalBatches = (burstFrames.size() + 3) / 4;
                                    for (int bi = 0; bi < totalBatches && !userStopped[0]; bi++) {
                                        int from = bi * 4;
                                        int to = Math.min(burstFrames.size(), from + 4);
                                        List<WhyLLMAccessibilityService.ScreenFrame> sub = burstFrames.subList(from, to);
                                        WhyLLMAccessibilityService.ScreenFrame collage =
                                            WhyLLMAccessibilityService.ScreenFrame.stitchContactSheet(sub);
                                        if (sumSvc != null) {
                                            sumSvc.updateHud("🧠 批次看圖 " + (bi + 1) + "/" + totalBatches,
                                                (handedOffToLitert ? "Gemma 4 LiteRT 接力分析第 " : "2×2 拼圖分析第 ") + (from + 1) + "~" + to + " 頁…",
                                                AgentFloatingHud.Mood.LEARNING, true);
                                        }
                                        String textHint = wm.renderCapturedFeedForSummary(1400);
                                        String vp = "使用者任務：" + text + "\n這張 2×2 拼接圖包含第 " + (from + 1) + "～" + to + " 頁畫面（#1~#" + sub.size() + "）。"
                                            + (textHint.isEmpty() ? "" : ("\n附帶抓取文字：\n" + textHint));
                                        GenerationConfig vCfg = cfgCopy.copy();
                                        vCfg.nPredict = 380;
                                        vCfg.temperature = 0.2f;
                                        long ta0 = System.nanoTime();
                                        String bOut = (handedOffToLitert
                                            ? LiteRtEngine.infer(VlmNativeEngine.BATCH_COLLAGE_ANALYSIS_SYSTEM_PROMPT, vp, collage, vCfg, null)
                                            : activeAgentInfer(VlmNativeEngine.BATCH_COLLAGE_ANALYSIS_SYSTEM_PROMPT, vp, collage, vCfg, null)).trim();
                                        double aSec = (System.nanoTime() - ta0) / 1e9;
                                        if (!bOut.isEmpty()) {
                                            if (totalBatches > 1) {
                                                batchResults.append("【第 ").append(from + 1).append("～").append(to).append(" 頁】\n");
                                            }
                                            batchResults.append(bOut).append("\n\n");
                                            log.append(String.format("\n批次 %d/%d（%d頁拼圖 · %s）：%.1f 秒", bi + 1, totalBatches, sub.size(),
                                                handedOffToLitert ? LiteRtEngine.getBackendName() : activeAgentBackendName(), aSec));
                                        }
                                    }
                                    burstFrames.clear();
                                    if (batchResults.length() > 0) {
                                        log.insert(0, "【極速批次視覺總結】\n" + batchResults.toString().trim() + "\n\n--- 執行紀錄 ---\n");
                                        taskSucceeded = true;
                                        finalDoneMsg = "連刷 " + pagesScanned + " 頁並以 2×2 拼圖批次分析完成";
                                    }
                                } else if (!wm.capturedFeedTexts.isEmpty()) {
                                    // ⚡ 5 毫秒本地聚類預壓縮 → 單輪高速串流總結（從 4 輪 578 秒壓縮至 1 輪，提速 8~10×！）
                                    int totalItems = wm.capturedFeedTexts.size();
                                    long tComp0 = System.nanoTime();
                                    FeedPreCompressor.CompressResult comp =
                                        FeedPreCompressor.compress(wm.capturedFeedTexts, 2600);
                                    double compMs = (System.nanoTime() - tComp0) / 1e6;

                                    if (sumSvc != null) {
                                        sumSvc.updateHud("🧠 單輪極速總結 " + totalItems + " 條",
                                            String.format("已聚類 %d 個熱門群（去重 %d 條 · %.0fms），%s串流中…",
                                                comp.clusterCount, comp.dedupCount, compMs,
                                                handedOffToLitert ? "Gemma 4 接力" : ""),
                                            AgentFloatingHud.Mood.LEARNING, true);
                                    }

                                    String sumPrompt = "使用者要求：" + text + "\n目標 App：" + wm.activePackage
                                        + "\n以下為本地演算法剛對全部 " + totalItems + " 條真實貼文完成去重與熱度聚類的精煉簡報（請直接依真實熱度與代表貼文輸出 6～10 個完整條列重點，每點簡潔不冗長）：\n\n"
                                        + comp.compactBrief;
                                    GenerationConfig sumCfg = cfgCopy.copy();
                                    sumCfg.nPredict = 640;
                                    sumCfg.temperature = 0.2f;

                                    Qwen3NativeEngine.StreamCallback sumCb = partial -> runOnUiThread(() -> {
                                        if (targetSession == activeSession && partial != null && !partial.isEmpty()) {
                                            placeholder[0].setText("【全場深度話題總結（共 " + totalItems + " 條 · 生成中…）】\n" + partial);
                                            scrollToBottom();
                                        }
                                    });

                                    long ts1 = System.nanoTime();
                                    String finalSummary = (handedOffToLitert
                                        ? LiteRtEngine.infer(VlmNativeEngine.SUMMARY_SYNTHESIS_SYSTEM_PROMPT, sumPrompt, null, sumCfg, sumCb)
                                        : activeAgentInfer(VlmNativeEngine.SUMMARY_SYNTHESIS_SYSTEM_PROMPT, sumPrompt, null, sumCfg, sumCb)).trim();
                                    double sumSec = (System.nanoTime() - ts1) / 1e9;
                                    String usedBackend = handedOffToLitert ? LiteRtEngine.getBackendName() : activeAgentBackendName();
                                    String benchInfo = (handedOffToLitert || litertLoaded) ? LiteRtEngine.getLastBenchmarkSummary() : "";
                                    log.append(String.format("\n聚類壓縮（%.1fms：%d→%d條/%d群）＋單輪總結（%s）：%.1f 秒",
                                        compMs, comp.rawCount, comp.dedupCount, comp.clusterCount,
                                        usedBackend, sumSec));
                                    if (!benchInfo.isEmpty()) {
                                        log.append("\n⚡ LiteRT 效能：").append(benchInfo);
                                    }
                                    if (!finalSummary.isEmpty()) {
                                        log.insert(0, "【全場深度話題總結（共 " + totalItems + " 條真實貼文）】\n"
                                            + finalSummary + "\n\n--- 執行紀錄 ---\n");
                                        taskSucceeded = true;
                                        finalDoneMsg = "連刷 " + pagesScanned + " 頁並單輪總結 " + totalItems + " 條真實貼文";
                                    }
                                }
                                } finally {
                                    if (handedOffToLitert) {
                                        LiteRtEngine.unload();
                                        if (prevGgufFile != null && prevGgufFile.exists()) {
                                            try {
                                                VlmNativeEngine.load(prevGgufFile, findMmprojFileFor(prevGgufFile), useVulkanGpu);
                                                log.append("\n🧠 [雙腦接力完成] 已自動切回原控手機模型：").append(prevGgufFile.getName());
                                            } catch (Throwable ignored) {}
                                        }
                                    }
                                }
                            }
                        } else {
                        GenerationConfig stepCfg = cfgCopy.copy();
                        stepCfg.nPredict = 64;
                        stepCfg.temperature = 0f;

                        final int MAX_STEPS = 6;
                        String userMemCompact = AgentMemoryManager.getUserMemoryCompact(MainActivity.this);
                        final String rlEpisodeId = RlDatasetRecorder.newEpisodeId();
                        final List<RlDatasetRecorder.StepSample> rlSamples = new ArrayList<>();
                        final GuiProtocolAdapter.Protocol activeProto = GuiProtocolAdapter.detectProtocol(modelLabel);
                        final boolean isUiTars15 = modelLabel != null && modelLabel.toLowerCase().contains("ui-tars-1.5");
                        if (activeProto != GuiProtocolAdapter.Protocol.WHYLLM_DEFAULT) {
                            log.append("\n[已啟用原廠協議]：").append(GuiProtocolAdapter.getProtocolBadge(activeProto));
                        }

                        // ⚡ 確定性快路徑：若剛剛自動用 Chrome 開啟了 Google 圖片搜尋且任務要「下載/保存圖片」，
                        // 動態依使用者指定的張數 N（1~30 張）自動循環選圖、長按、點擊「下載圖片」並橫滑／網格切換下一張！
                        boolean launchedGoogleImage = launchRes[0] != null
                            && "開啟網頁搜尋".equals(launchRes[0].tag)
                            && (text.contains("圖") || text.contains("图") || text.contains("照片") || text.contains("相片")
                                || text.contains("壁紙") || text.contains("壁纸") || text.contains("頭像") || text.contains("头像"))
                            && (text.contains("下載") || text.contains("下载") || text.contains("保存")
                                || text.contains("存") || text.contains("相冊") || text.contains("相册"));
                        if (launchedGoogleImage && !userStopped[0]) {
                            WhyLLMAccessibilityService fastSvc = WhyLLMAccessibilityService.getInstance();
                            if (fastSvc != null) {
                                final int targetImgCount = PhoneTools.parseRequestedImageCount(text);
                                final int maxImgAttempts = (targetImgCount <= 1)
                                    ? 1
                                    : (targetImgCount + Math.min(40, Math.max(3, targetImgCount / 4)));
                                final String expectedBrowserPkg = (launchRes[0].launchedPackage != null && !launchRes[0].launchedPackage.isEmpty())
                                    ? launchRes[0].launchedPackage : "com.android.chrome";

                                fastSvc.updateHud(
                                    targetImgCount > 1
                                        ? ("📥 批次下載圖片 (0/" + targetImgCount + ")")
                                        : "⚡ 極速下載圖片中",
                                    targetImgCount > 1
                                        ? ("正在 Chrome 圖片搜尋頁準備連續下載 " + targetImgCount + " 張（隨時可點停止）…")
                                        : "正在 Chrome 圖片搜尋頁選圖並長按保存（約 5 秒）…",
                                    AgentFloatingHud.Mood.ACTING, true);

                                for (int w = 0; w < 16 && !userStopped[0]; w++) {
                                    try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                }
                                if (!userStopped[0]) {
                                    // 1. 點第一張縮圖進預覽
                                    fastSvc.performTapXY(260, 420);
                                    for (int w = 0; w < 13 && !userStopped[0]; w++) {
                                        try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                    }
                                    // 防止點首圖就誤跳其他 App 或外部網頁
                                    if (ensureBackInChrome(fastSvc, expectedBrowserPkg, userStopped)) {
                                        fastSvc.performTapXY(740, 420);
                                        for (int w = 0; w < 12 && !userStopped[0]; w++) {
                                            try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                        }
                                    }
                                }

                                int downloadedCount = 0;
                                int attempts = 0;
                                int consecutiveMisses = 0;
                                int recoveredAppJumps = 0;
                                int gridSlot = 0; // slot 0 = (260, 420) 已點開
                                boolean useGridMode = false;
                                boolean inPreview = true;
                                String lastClickedMenu = null;
                                String lastConfirmNote = "";
                                String lastToast = "";
                                int[][] pressPoints = new int[][]{{500, 360}, {500, 480}};

                                while (downloadedCount < targetImgCount && attempts < maxImgAttempts && !userStopped[0]) {
                                    while (userPaused[0] && !userStopped[0]) {
                                        try { Thread.sleep(150); } catch (InterruptedException ignored) {}
                                    }
                                    if (userStopped[0]) break;

                                    // 🛡️ 迴圈開頭雙重守護：
                                    // 1) 若上一步延遲彈出「要再次下載檔案嗎？ → 再次下載」先自動點掉
                                    String pendingConfirm = dismissChromeDownloadConfirm(fastSvc);
                                    if (pendingConfirm != null) {
                                        lastConfirmNote = " → 已確認「" + pendingConfirm + "」";
                                        for (int w = 0; w < 6 && !userStopped[0]; w++) {
                                            try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                        }
                                    }
                                    // 2) 若在 Chrome 按錯跳去其他 App 或外部網頁，自動切回 Chrome 搜圖頁繼續下載！
                                    if (ensureBackInChrome(fastSvc, expectedBrowserPkg, userStopped)) {
                                        recoveredAppJumps++;
                                        useGridMode = true;
                                        inPreview = false;
                                    }
                                    if (userStopped[0]) break;

                                    attempts++;

                                    // 第 2 張起：優先在預覽介面左滑換下一張；若畫面變化 < 3.5% 自動切換「退回網格選下一張」模式
                                    if (attempts > 1 || (useGridMode && !inPreview)) {
                                        if (!useGridMode) {
                                            fastSvc.updateHud(
                                                "📥 批次下載圖片 (" + downloadedCount + "/" + targetImgCount + ")",
                                                "正在切換下一張圖片（第 " + (downloadedCount + 1) + "/" + targetImgCount + " 張）…",
                                                AgentFloatingHud.Mood.ACTING, true);
                                            WhyLLMAccessibilityService.ScreenFrame beforeSwipe = fastSvc.captureScreenRgb(140);
                                            fastSvc.performSwipeXY(860, 360, 140, 360, 320);
                                            for (int w = 0; w < 13 && !userStopped[0]; w++) {
                                                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                            }
                                            if (userStopped[0]) break;
                                            WhyLLMAccessibilityService.ScreenFrame afterSwipe = fastSvc.captureScreenRgb(140);
                                            double swipeDiff = (beforeSwipe != null && afterSwipe != null)
                                                ? WhyLLMAccessibilityService.ScreenFrame.diffPercent(beforeSwipe.thumb, afterSwipe.thumb)
                                                : 100.0;
                                            if (swipeDiff < 3.5) {
                                                // 該版面不支援橫滑預覽（或滑到底）→ 切到雙欄縮圖網格逐張點開
                                                useGridMode = true;
                                                fastSvc.performBack();
                                                for (int w = 0; w < 10 && !userStopped[0]; w++) {
                                                    try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                                }
                                                inPreview = false;
                                            }
                                        }

                                        if (useGridMode && !userStopped[0]) {
                                            if (inPreview) {
                                                fastSvc.performBack();
                                                for (int w = 0; w < 9 && !userStopped[0]; w++) {
                                                    try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                                }
                                                inPreview = false;
                                            }
                                            if (ensureBackInChrome(fastSvc, expectedBrowserPkg, userStopped)) {
                                                recoveredAppJumps++;
                                                inPreview = false;
                                            }
                                            gridSlot++;
                                            int colX = (gridSlot % 2 == 0) ? 260 : 740;
                                            int rowY;
                                            if (gridSlot == 1) {
                                                rowY = 420;
                                            } else if (gridSlot == 2 || gridSlot == 3) {
                                                rowY = 700;
                                            } else {
                                                if (gridSlot % 2 == 0) {
                                                    // 大量連抓（如 50~200 張）滑深時若出現「更多結果」按鈕自動順手點開載入下一批
                                                    String moreBtn = fastSvc.clickButtonExactOrContainingAny(
                                                        "更多結果", "更多结果", "顯示更多結果", "显示更多结果", "More results"
                                                    );
                                                    if (moreBtn != null) {
                                                        for (int w = 0; w < 12 && !userStopped[0]; w++) {
                                                            try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                                        }
                                                    }
                                                    fastSvc.performSwipeXY(500, 780, 500, 320, 360);
                                                    for (int w = 0; w < 11 && !userStopped[0]; w++) {
                                                        try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                                    }
                                                }
                                                rowY = 560;
                                            }
                                            if (userStopped[0]) break;
                                            fastSvc.updateHud(
                                                "📥 批次下載圖片 (" + downloadedCount + "/" + targetImgCount + ")",
                                                "網格選圖：點開第 " + (gridSlot + 1) + " 張縮圖…",
                                                AgentFloatingHud.Mood.ACTING, true);
                                            fastSvc.performTapXY(colX, rowY);
                                            for (int w = 0; w < 13 && !userStopped[0]; w++) {
                                                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                            }
                                            // 若這張卡片是外部 App 連結（誤跳 IG / YouTube / Pinterest / 小紅書），立刻自動拉回 Chrome 並跳下一張！
                                            if (ensureBackInChrome(fastSvc, expectedBrowserPkg, userStopped)) {
                                                recoveredAppJumps++;
                                                inPreview = false;
                                                continue;
                                            }
                                            inPreview = true;
                                        }
                                    }

                                    if (userStopped[0]) break;
                                    if (targetImgCount > 1) {
                                        fastSvc.updateHud(
                                            "📥 批次下載圖片 (" + downloadedCount + "/" + targetImgCount + ")",
                                            "正在下載第 " + (downloadedCount + 1) + "/" + targetImgCount + " 張（長按 → 下載圖片）…",
                                            AgentFloatingHud.Mood.ACTING, true);
                                    }

                                    String clickedMenu = null;
                                    for (int pi = 0; pi < pressPoints.length && clickedMenu == null && !userStopped[0]; pi++) {
                                        // 每次長按前再確認一次沒被「再次下載」彈窗擋住
                                        String preConfirm = dismissChromeDownloadConfirm(fastSvc);
                                        if (preConfirm != null) {
                                            lastConfirmNote = " → 已確認「" + preConfirm + "」";
                                            for (int w = 0; w < 5 && !userStopped[0]; w++) {
                                                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                            }
                                        }
                                        fastSvc.performLongPressXY(pressPoints[pi][0], pressPoints[pi][1]);
                                        for (int w = 0; w < 7 && !userStopped[0]; w++) {
                                            try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                        }
                                        if (userStopped[0]) break;
                                        clickedMenu = fastSvc.clickButtonExactOrContainingAny(
                                            "下載圖片", "下载图片", "儲存圖片", "保存图片", "Download image"
                                        );
                                    }

                                    if (clickedMenu != null) {
                                        downloadedCount++;
                                        consecutiveMisses = 0;
                                        lastClickedMenu = clickedMenu;
                                        // 兩段輪詢（650ms × 2 = 1.3s），確保抓到 Chrome 延遲彈出的「要再次下載檔案嗎？ → 再次下載」按鈕！
                                        String confirmBtn = null;
                                        for (int cw = 0; cw < 2 && confirmBtn == null && !userStopped[0]; cw++) {
                                            for (int w = 0; w < 7 && !userStopped[0]; w++) {
                                                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                            }
                                            confirmBtn = dismissChromeDownloadConfirm(fastSvc);
                                        }
                                        if (confirmBtn != null) {
                                            lastConfirmNote = " → 已確認「" + confirmBtn + "」";
                                            for (int w = 0; w < 5 && !userStopped[0]; w++) {
                                                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                            }
                                        }
                                        int settleTicks = (targetImgCount <= 1) ? 10 : 3;
                                        for (int w = 0; w < settleTicks && !userStopped[0]; w++) {
                                            try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                        }
                                        String t = fastSvc.consumeRecentToast(4000);
                                        if (t != null && !t.isEmpty()) lastToast = t;

                                        if (targetImgCount > 1) {
                                            final int doneNow = downloadedCount;
                                            final String liveProgress = log + "\n📥 批次下載進行中：已觸發下載 " + doneNow + "/" + targetImgCount + " 張…";
                                            runOnUiThread(() -> {
                                                if (targetSession == activeSession) {
                                                    placeholder[0].setText(liveProgress.trim());
                                                    scrollToBottom();
                                                }
                                            });
                                        }
                                    } else if (targetImgCount > 1 && !userStopped[0]) {
                                        consecutiveMisses++;
                                        // 先檢查是不是被外部 App / 外部網頁或「再次下載」彈窗卡住
                                        if (dismissChromeDownloadConfirm(fastSvc) != null) {
                                            consecutiveMisses = Math.max(0, consecutiveMisses - 1);
                                        } else if (ensureBackInChrome(fastSvc, expectedBrowserPkg, userStopped)) {
                                            recoveredAppJumps++;
                                            useGridMode = true;
                                            inPreview = false;
                                            consecutiveMisses = Math.max(0, consecutiveMisses - 1);
                                        } else {
                                            // 若誤點到影片或連結彈窗，輕點左上空白遮罩收掉選單再換下一張
                                            fastSvc.performTapXY(20, 260);
                                            try { Thread.sleep(400); } catch (InterruptedException ignored) {}
                                        }
                                        // 連續 8 張都找不到下載選單（可能已滑到頁面最底或網路斷線）則自動收手，不空轉
                                        if (consecutiveMisses >= 8) break;
                                    }
                                }

                                if (downloadedCount > 0) {
                                    if (targetImgCount <= 1) {
                                        if (!lastToast.isEmpty()) {
                                            log.append("\n⚡ [極速下載已確認]：點開首圖 → 長按 → 點擊「")
                                               .append(lastClickedMenu).append("」").append(lastConfirmNote)
                                               .append("\n系統提示：").append(lastToast)
                                               .append("（請在相冊「所有照片 / Download」或檔案管理 Download 查看）");
                                        } else {
                                            log.append("\n⚡ [已執行下載動作]：點開首圖 → 長按 → 真實點擊「")
                                               .append(lastClickedMenu).append("」").append(lastConfirmNote)
                                               .append("\n（Chrome 下載會存入系統 Download 資料夾；請下拉通知欄或到相冊「所有照片 / 其他相簿 → Download」確認，若沒有代表 Chrome 彈出了權限或來源網站擋下載）");
                                        }
                                    } else {
                                        String statusTitle = userStopped[0]
                                            ? "⏹ [已中途停止批次下載]"
                                            : (downloadedCount >= targetImgCount ? "⚡ [批次下載完成]" : "⚠️ [批次下載部分完成]");
                                        String modeTag = useGridMode ? "網格逐張點開" : "預覽橫滑連抓";
                                        String recoverTag = recoveredAppJumps > 0 ? (" · 自動救回誤跳 " + recoveredAppJumps + " 次") : "";
                                        log.append("\n").append(statusTitle).append("：共觸發下載 ")
                                           .append(downloadedCount).append("/").append(targetImgCount)
                                           .append(" 張圖片（共掃描 ").append(attempts).append(" 張 · 模式：")
                                           .append(modeTag).append(recoverTag).append(" · 點擊「").append(lastClickedMenu).append("」")
                                           .append(lastConfirmNote).append("）");
                                        if (!lastToast.isEmpty()) {
                                            log.append("\n系統提示：").append(lastToast);
                                        }
                                        log.append("\n（Chrome 下載會存入系統 Download 資料夾；請下拉通知欄或到相冊「所有照片 / 其他相簿 → Download」查看）");
                                    }
                                    wm.recordStep(1, "Chrome圖片批次下載",
                                        "download_images(" + downloadedCount + "/" + targetImgCount + ")",
                                        "已觸發下載 " + downloadedCount + "/" + targetImgCount + " 張", 100.0);
                                    taskSucceeded = true;
                                    finalDoneMsg = "已透過 Chrome Google 圖片搜尋並觸發下載 " + downloadedCount + "/" + targetImgCount + " 張圖片";

                                    // 若使用者同時要求「下載後寫成一個網站」，自動串接：等檔案落盤 → 建相簿網頁 → 開本機伺服器 → 打開瀏覽器預覽！
                                    if (TermuxController.isMiniWebsiteTask(text) && !userStopped[0]) {
                                        fastSvc.updateHud("🌐 正在生成相簿網站", "等待圖片寫入相冊後自動建站並預覽…", AgentFloatingHud.Mood.THINKING, true);
                                        for (int w = 0; w < 18 && !userStopped[0]; w++) {
                                            try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                                        }
                                        if (!userStopped[0]) {
                                            int wantN = Math.max(downloadedCount, Math.max(3, targetImgCount));
                                            java.util.List<String> gal = UniversalReActAgent.copyRecentImagesToPreviewGallery(
                                                MainActivity.this, wantN, System.currentTimeMillis() - 180_000L
                                            );
                                            String siteHtml = gal.isEmpty()
                                                ? TermuxController.buildStarterWebsiteHtml(text)
                                                : TermuxController.buildGalleryWebsiteHtml(text, gal);
                                            try {
                                                String siteUrl = UniversalReActAgent.publishLocalPreviewSite(MainActivity.this, "index.html", siteHtml);
                                                log.append("\n\n🌐 [自動接續建站完成]：已收錄 ").append(gal.size())
                                                   .append(" 張本地圖片並啟動相簿網站 → ").append(siteUrl);
                                                if (gal.isEmpty()) {
                                                    log.append("\n💡 尚未讀到圖片：請在手機彈窗允許「相片與媒體」權限（或確認 Shizuku 已授權、Chrome 已完成圖片下載）後再試一次。");
                                                }
                                                android.content.Intent viewIntent = new android.content.Intent(
                                                    android.content.Intent.ACTION_VIEW, android.net.Uri.parse(siteUrl)
                                                );
                                                viewIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                                                startActivity(viewIntent);
                                                finalDoneMsg += "，並已自動建成相簿網站：" + siteUrl;
                                            } catch (Throwable st) {
                                                log.append("\n\n⚠️ [自動建站失敗]：").append(st.getMessage());
                                            }
                                        }
                                    }
                                    AgentMemoryManager.upsertSkill(
                                        MainActivity.this,
                                        wm.activePackage.isEmpty() ? "com.android.chrome" : wm.activePackage,
                                        targetImgCount > 1 ? "Chrome 批次搜圖下載" : "Chrome 搜圖下載",
                                        "網上找圖片,下載圖片,批次下載,Chrome,Google搜圖",
                                        "1. Chrome 打開 Google 圖片搜尋（自動清理數量詞）\n2. 點首圖進預覽 → 長按 → 真實點擊「" + lastClickedMenu + "」\n3. 依指定張數 N 連續左滑換圖（若無法橫滑則退回網格逐張點開）",
                                        "Chrome 檔案存在 Download 資料夾；若二次彈窗需補點「再下載一次 / 允許」",
                                        true
                                    );
                                } else if (userStopped[0]) {
                                    log.append("\n[使用者已中途停止批次下載]");
                                } else {
                                    log.append("\n（極速下載未偵測到「下載圖片」彈窗，切回視覺代理繼續操作）");
                                }
                            }
                        }

                        for (int step = 1; step <= MAX_STEPS && !taskSucceeded; step++) {
                            // 若使用者按了「⏸ 接管」，暫停等待直到按「▶ 繼續」或「停止」
                            while (userPaused[0] && !userStopped[0]) {
                                try { Thread.sleep(150); } catch (InterruptedException ignored) {}
                            }
                            if (userStopped[0]) {
                                log.append("\n[使用者已從小藍貓浮窗停止任務]");
                                break;
                            }
                            WhyLLMAccessibilityService svc = WhyLLMAccessibilityService.getInstance();
                            if (svc == null) break;

                            // 收集主人剛才接管示範的動作（0 毫秒立刻寫進 SKILL.md，就算之後按停止也不會白教！）
                            List<String> recentDemos = svc.drainDemoActions();
                            if (!recentDemos.isEmpty()) {
                                allHumanDemos.addAll(recentDemos);
                                String demoJoined = String.join(" → ", recentDemos);
                                log.append("\n[主人親手示範]：").append(demoJoined);
                                wm.recordStep(step, "主人接管示範", "human_demo(" + demoJoined + ")", "主人已示範", 50.0);
                                String skTitle = text.split("[，,。！？!?\\n]")[0];
                                if (skTitle.length() > 14) skTitle = skTitle.substring(0, 14);
                                AgentMemoryManager.SkillDoc instantSaved = AgentMemoryManager.upsertSkill(
                                    MainActivity.this,
                                    wm.activePackage.isEmpty() ? svc.getCurrentPackageName() : wm.activePackage,
                                    skTitle,
                                    skTitle,
                                    "主人示範步驟：" + String.join(" → ", allHumanDemos),
                                    "務必嚴格按照主人示範順序執行（含長按後再點選單）",
                                    true
                                );
                                log.append("\n[已即時記進 SKILL]：").append(instantSaved.id).append(".md（✓")
                                   .append(instantSaved.successCount).append("）");
                                rlSamples.add(new RlDatasetRecorder.StepSample(
                                    step, "", "任務：" + text,
                                    "<thought>主人親手接管示範</thought>\n<action>" + demoJoined + "</action>",
                                    demoJoined, 50.0, false, true
                                ));
                            }

                            final int curStep = step;
                            final String capStatus = log + "\n步驟 " + curStep + "/" + MAX_STEPS + "：觀察畫面與檢索記憶…";
                            svc.updateHud("步驟 " + curStep + "/" + MAX_STEPS + " · 觀察畫面",
                                "小藍貓正在看螢幕與按鈕…", AgentFloatingHud.Mood.THINKING, true);
                            runOnUiThread(() -> {
                                if (targetSession == activeSession) placeholder[0].setText(capStatus.trim());
                            });

                            WhyLLMAccessibilityService.ScreenFrame frame = svc.captureScreenRgb(224);
                            if (frame == null) {
                                log.append("\n無法擷取螢幕截圖（錯誤碼 ").append(svc.lastScreenshotError)
                                   .append("，請重新關閉再開啟無障礙服務「whyllm 手機自動操作」）");
                                break;
                            }

                            // 混合感知：前景包名（自動略過浮窗與 systemui）+ 按鈕座標 + 貼文文字 + 系統 Toast + 像素變化率
                            String curPkg = svc.getCurrentPackageName();
                            if (curPkg != null && curPkg.toLowerCase().contains("systemui")) {
                                log.append("\n步驟 ").append(step).append("：偵測到系統鎖屏／通知遮罩，任務暫停。");
                                break;
                            }
                            if (!AgentMemoryManager.isSystemPackage(curPkg) && !curPkg.equals(getPackageName())) {
                                wm.activePackage = curPkg;
                            }
                            String uiHints = svc.dumpCompactUiHints(12);
                            String recentToast = svc.consumeRecentToast(12000);
                            List<String> pageSnippets = svc.dumpVisibleFeedSnippets(10, 650);
                            int newlyCaptured = wm.addScreenSnippets(pageSnippets);

                            double diffPct = WhyLLMAccessibilityService.ScreenFrame.diffPercent(wm.prevThumb, frame.thumb);
                            if (wm.prevThumb != null) {
                                if (diffPct < 3.5) wm.stagnantCount++;
                                else wm.stagnantCount = 0;
                            }
                            wm.prevThumb = frame.thumb;

                            // 若上一步是滑動且畫面真的大幅變動（>=8%），屬於正常翻頁瀏覽，不算重複卡死！
                            if (wm.prevActionKey.startsWith("scroll_") && diffPct >= 8.0) {
                                wm.repeatCount = 0;
                            }

                            // 檢索 Layer 4 自寫技能庫 + Layer 2 同 App 情節記憶
                            List<AgentMemoryManager.SkillDoc> matchedSkills =
                                AgentMemoryManager.retrieveSkills(MainActivity.this, wm.activePackage, text, 1);
                            if (!matchedSkills.isEmpty() && wm.matchedSkillId == null) {
                                wm.matchedSkillId = matchedSkills.get(0).id;
                                log.append("\n[已載入自寫技能]：").append(matchedSkills.get(0).name)
                                   .append("（✓").append(matchedSkills.get(0).successCount)
                                   .append("/✗").append(matchedSkills.get(0).failCount).append("）");
                            }
                            String recentEp = AgentMemoryManager.getRecentEpisodesForApp(MainActivity.this, wm.activePackage, 2);

                            // 取出主人剛才「💬 插話」的糾偏指令（最高優先權！）
                            String steerNow = pendingSteer[0];
                            pendingSteer[0] = null;
                            if (steerNow != null && !steerNow.isEmpty()) {
                                log.append("\n[主人插話指揮]：").append(steerNow);
                            }

                            String hudHint = steerNow != null
                                ? ("收到插話：「" + steerNow + "」\n小藍貓馬上調整下一步…")
                                : (isSummarizeTask
                                    ? ("已讀真實貼文：" + wm.capturedFeedTexts.size() + " 條（本頁+" + newlyCaptured + "）\n目標：" + text)
                                    : (!matchedSkills.isEmpty()
                                        ? ("套用筆記：" + matchedSkills.get(0).name + "\n正在想下一步…")
                                        : ("嗯…讓我看看這頁要點哪裡…")));
                            svc.updateHud("第 " + curStep + " 步（上限" + MAX_STEPS + "）· 思考中",
                                hudHint, AgentFloatingHud.Mood.THINKING, true);

                            final String thinkStatus = log + "\n步驟 " + curStep + "（上限" + MAX_STEPS + "）：" + activeAgentBackendName() + " 思考中…";
                            runOnUiThread(() -> {
                                if (targetSession == activeSession) placeholder[0].setText(thinkStatus.trim());
                            });

                            // 組裝四層記憶上下文（精簡控制 token 數以維持速度）
                            StringBuilder sp = new StringBuilder();
                            sp.append("任務：").append(text).append("\n");
                            sp.append("前景 App：").append(curPkg).append("\n");
                            if (steerNow != null && !steerNow.isEmpty()) {
                                sp.append("【主人剛剛插話糾偏（最高優先權，必須立即照辦！）】").append(steerNow).append("\n");
                            }
                            if (!recentDemos.isEmpty()) {
                                sp.append("【主人剛剛親手示範過的操作】").append(String.join(" → ", recentDemos))
                                  .append("（請接著目前最新畫面往下完成任務）\n");
                            }
                            if (!recentToast.isEmpty()) {
                                sp.append("【剛剛系統提示(Toast)】").append(recentToast).append("\n");
                                log.append("\n[捕捉系統提示]：").append(recentToast);
                            }
                            if (curPkg.equals(getPackageName())) {
                                sp.append("（注意：目前還在 whyllm 自己畫面，禁止 open_app(\"whyllm\")！請改開目標 App 或瀏覽器）\n");
                            }
                            if (isSummarizeTask) {
                                sp.append("【瀏覽進度】已滑動 ").append(wm.scrollCount)
                                  .append(" 頁，已自動擷取 ").append(wm.capturedFeedTexts.size())
                                  .append(" 條真實貼文（滑動 3~4 頁累積足夠貼文後即可輸出 done(\"瀏覽完成\") 由系統彙整總結）。\n");
                            }
                            if (!userMemCompact.isEmpty()) {
                                sp.append("【長期偏好】").append(userMemCompact).append("\n");
                            }
                            if (!matchedSkills.isEmpty()) {
                                sp.append("【已載入的自寫技能(SKILL.md)】\n");
                                for (AgentMemoryManager.SkillDoc sk : matchedSkills) {
                                    sp.append(sk.toCompactPrompt()).append("\n");
                                }
                            } else if (!recentEp.isEmpty()) {
                                sp.append("【本 App 近期情節記憶】\n").append(recentEp).append("\n");
                            }
                            if (!uiHints.isEmpty()) {
                                sp.append("【畫面可互動按鈕(x,y)】").append(uiHints).append("\n");
                            }
                            if (!pageSnippets.isEmpty() && isSummarizeTask) {
                                sp.append("【本頁可見文字節錄】");
                                for (int pi = 0; pi < Math.min(3, pageSnippets.size()); pi++) {
                                    if (pi > 0) sp.append(" | ");
                                    String sn = pageSnippets.get(pi);
                                    sp.append(sn.length() > 36 ? sn.substring(0, 36) + "…" : sn);
                                }
                                sp.append("\n");
                            }
                            String recentWin = wm.renderRecentWindow();
                            if (!recentWin.isEmpty()) {
                                sp.append("【工作記憶(近期步驟)】\n").append(recentWin).append("\n");
                                sp.append(String.format("上一步畫面變化：%.1f%%%s\n", diffPct,
                                    diffPct < 3.5 ? "（無變化！）" : "（已更新）"));
                            }
                            if (wm.repeatCount >= 2 || wm.stagnantCount >= 2) {
                                sp.append("【系統警告】已重複動作或畫面停滯！禁止重複上一步，請立即換手勢/按鈕座標或 back()。\n");
                            }
                            String stepSysPrompt = GuiProtocolAdapter.buildSystemPrompt(activeProto, text);
                            if (activeProto == GuiProtocolAdapter.Protocol.WHYLLM_DEFAULT) {
                                sp.append("請輸出 <thought>15字內判斷</thought> 與單一 <action>...</action>。");
                            } else if (activeProto == GuiProtocolAdapter.Protocol.UI_TARS) {
                                sp.append("Output Thought and Action strictly following the Action Space.");
                            } else {
                                sp.append("Output <thinking>...</thinking> and <tool_call>{...}</tool_call> strictly.");
                            }

                            String stepImgRel = RlDatasetRecorder.saveStepImage(MainActivity.this, rlEpisodeId, step, frame);

                            long ts0 = System.nanoTime();
                            String out = activeAgentInfer(
                                stepSysPrompt, sp.toString(), frame, stepCfg, null).trim();
                            double stepSec = (System.nanoTime() - ts0) / 1e9;
                            if (userStopped[0]) {
                                log.append("\n[使用者已從小藍貓浮窗停止任務]");
                                break;
                            }
                            if (out.isEmpty()) {
                                String err = activeAgentLastError();
                                log.append("\n步驟 ").append(step).append("：推論失敗（")
                                   .append(err != null && !err.isEmpty() ? err : "無輸出").append("）");
                                break;
                            }

                            GuiProtocolAdapter.ParsedDecision parsed = GuiProtocolAdapter.parseOutput(
                                activeProto, out, frame.width, frame.height, isUiTars15);
                            String thought = parsed.thought;
                            String act = parsed.action;
                            if (act == null || act.isEmpty()) {
                                log.append("\n步驟 ").append(step).append("：").append(out);
                                break;
                            }

                            // Skydive 高風險動作自動攔截確認閘門（發送／刪除／付款／下單前先問主人！）
                            String riskyHit = checkActionRisk(svc, act, thought);
                            if (riskyHit != null) {
                                boolean allowed = svc.requestHudApproval("小藍貓準備執行敏感操作：「" + riskyHit + "」\n動作：" + act + "\n確定允許嗎？");
                                if (!allowed) {
                                    log.append("\n步驟 ").append(step).append(" [已攔截高風險操作]：主人拒絕執行 ").append(act);
                                    wm.recordStep(step, thought, act, "已被主人拒絕（敏感按鈕：" + riskyHit + "）", 0.0);
                                    svc.updateHud("🛡️ 已取消高風險操作", "小藍貓乖乖縮手了，換其他安全做法…",
                                        AgentFloatingHud.Mood.THINKING, false);
                                    continue;
                                }
                            }

                            String actionKey = act.toLowerCase().replaceAll("\\s+", "");
                            if (actionKey.startsWith("scroll(")) {
                                actionKey = actionKey.contains("up") ? "scroll_up" : "scroll_down";
                                wm.scrollCount++;
                            }
                            if (actionKey.equals(wm.prevActionKey)) wm.repeatCount++;
                            else { wm.repeatCount = 1; wm.prevActionKey = actionKey; }

                            svc.updateHud("第 " + curStep + " 步 · 動手啦！",
                                (thought != null && !thought.isEmpty() ? ("「" + thought + "」\n") : "") + "執行：" + act,
                                AgentFloatingHud.Mood.ACTING, false);

                            String stepSummary = executeVisualAction(svc, act, wm.collectedNotes);
                            wm.recordStep(step, thought, act, stepSummary, diffPct);
                            rlSamples.add(new RlDatasetRecorder.StepSample(
                                step, stepImgRel, sp.toString(), out, act, diffPct,
                                (wm.repeatCount >= 2 || (step > 1 && diffPct < 3.5)), false
                            ));
                            if (thought != null && !thought.isEmpty()) {
                                log.append(String.format("\n步驟 %d [思考]：%s", step, thought));
                            }
                            String rawBench = litertLoaded
                                ? LiteRtEngine.getLastBenchmarkSummary()
                                : VlmNativeEngine.getLastBenchmarkSummary();
                            String stepBench = (rawBench != null && !rawBench.isEmpty()) ? (" · " + rawBench) : "";
                            log.append(String.format("\n步驟 %d [執行]：%s（%.1f秒 · 變化%.0f%%%s）", step, stepSummary, stepSec, diffPct, stepBench));

                            svc.updateHud("第 " + curStep + " 步 · 完成",
                                (thought != null && !thought.isEmpty() ? ("「" + thought + "」\n") : "")
                                + "已執行：" + stepSummary + String.format(" (%.1fs)", stepSec),
                                AgentFloatingHud.Mood.ACTING, false);

                            final String liveLog = log.toString().trim();
                            runOnUiThread(() -> {
                                if (targetSession == activeSession) placeholder[0].setText(liveLog);
                            });

                            if (act.trim().toLowerCase().startsWith("done(")) {
                                taskSucceeded = true;
                                finalDoneMsg = stepSummary;
                                break;
                            }
                            for (int w = 0; w < 15 && !userStopped[0] && !userPaused[0]; w++) {
                                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                            }
                            // 零等待快路徑：下載／保存任務若動作後立刻捕捉到「已保存／保存成功」Toast，直接收工（省下整整 20 秒多餘推論！）
                            boolean wantsSaveFast = text.contains("下載") || text.contains("下载") || text.contains("保存");
                            if (wantsSaveFast && !userStopped[0]) {
                                String quickToast = svc.consumeRecentToast(3500);
                                if (isSaveSuccessToast(quickToast)) {
                                    log.append("\n⚡ [捕捉成功提示立即收工]：").append(quickToast);
                                    taskSucceeded = true;
                                    finalDoneMsg = "已確認成功：" + quickToast;
                                    break;
                                }
                            }
                        }

                        // ==================== 若為瀏覽／總結任務：依據真實抓取的貼文文字產出高品質總結！ ====================
                        if (isSummarizeTask && !wm.capturedFeedTexts.isEmpty() && !userStopped[0]) {
                            WhyLLMAccessibilityService sumSvc = WhyLLMAccessibilityService.getInstance();
                            if (sumSvc != null) {
                                sumSvc.updateHud("小藍貓整理總結中",
                                    "正在幫你消化 " + wm.capturedFeedTexts.size() + " 條真實貼文…",
                                    AgentFloatingHud.Mood.LEARNING, true);
                            }
                            String feedDump = wm.renderCapturedFeedForSummary(2400);
                            String sumPrompt = "使用者要求：" + text + "\n目標 App：" + wm.activePackage
                                + "\n\n【剛才從螢幕真實讀取到的貼文片段（共 " + wm.capturedFeedTexts.size() + " 條）】\n" + feedDump;
                            GenerationConfig sumCfg = cfgCopy.copy();
                            sumCfg.nPredict = 380;
                            sumCfg.temperature = 0.2f;
                            String summary = activeAgentInfer(
                                VlmNativeEngine.SUMMARY_SYNTHESIS_SYSTEM_PROMPT, sumPrompt, null, sumCfg, null).trim();
                            if (!summary.isEmpty()) {
                                log.insert(0, "【畫面真實話題總結】\n" + summary + "\n\n--- 執行紀錄 ---\n");
                                taskSucceeded = true;
                                finalDoneMsg = "已根據 " + wm.capturedFeedTexts.size() + " 條真實貼文產出總結";
                            }
                        }
                        // 將本次軌跡與主人示範寫入離線強化學習資料集（SFT/RFT + DPO 偏好對，即使中途停止也照存！）
                        if (!rlSamples.isEmpty()) {
                            int[] rlAdded = RlDatasetRecorder.commitEpisode(
                                MainActivity.this, rlEpisodeId, wm.activePackage, text, modelLabel, taskSucceeded, rlSamples
                            );
                            if (rlAdded[0] > 0 || rlAdded[1] > 0) {
                                log.append(String.format("\n[已錄入 RL 訓練資料] +%d 筆 SFT · +%d 對 DPO（⋮ → 匯出 RL 訓練資料集）",
                                    rlAdded[0], rlAdded[1]));
                            }
                        }

                        } // end else (interactive visual agent mode)

                        // ==================== 任務後自動復盤 & 自己寫 SKILL.md（主人示範即使按停止也保證存檔！） ====================
                        if (userStopped[0] && !allHumanDemos.isEmpty()) {
                            String skTitle = text.split("[，,。！？!?\\n]")[0];
                            if (skTitle.length() > 14) skTitle = skTitle.substring(0, 14);
                            AgentMemoryManager.SkillDoc saved = AgentMemoryManager.upsertSkill(
                                MainActivity.this,
                                wm.activePackage,
                                skTitle,
                                skTitle,
                                "主人示範步驟：" + String.join(" → ", allHumanDemos),
                                "按主人示範順序操作",
                                true
                            );
                            log.append("\n[已保存主人示範技能] ").append(saved.id).append(".md");
                        } else if (!wm.executedActions.isEmpty() && !userStopped[0]
                                && !(taskSucceeded && finalDoneMsg.startsWith("已透過 Chrome Google"))) {
                            WhyLLMAccessibilityService refSvc = WhyLLMAccessibilityService.getInstance();
                            if (refSvc != null) {
                                refSvc.updateHud("小藍貓寫筆記中", "正在復盤經驗並更新 SKILL.md…",
                                    AgentFloatingHud.Mood.LEARNING, true);
                            }
                            final String refStatus = log + "\n[事後復盤] 正在總結本次經驗並撰寫 SKILL.md…";
                            runOnUiThread(() -> {
                                if (targetSession == activeSession) placeholder[0].setText(refStatus.trim());
                            });

                            List<AgentMemoryManager.SkillDoc> existingSkills =
                                AgentMemoryManager.retrieveSkills(MainActivity.this, wm.activePackage, text, 1);
                            StringBuilder rp = new StringBuilder();
                            rp.append("目標 App：").append(wm.activePackage).append("\n");
                            rp.append("使用者任務：").append(text).append("\n");
                            rp.append("任務結果：").append(taskSucceeded ? ("成功：" + finalDoneMsg) : "未完成（達到步數上限或中斷）").append("\n");
                            if (!existingSkills.isEmpty()) {
                                rp.append("既有技能參考：\n").append(existingSkills.get(0).toCompactPrompt()).append("\n");
                            }
                            if (!allHumanDemos.isEmpty()) {
                                rp.append("主人親手示範的正確動作（極高價值，務必寫進技能步驟！）：")
                                  .append(String.join(" → ", allHumanDemos)).append("\n");
                            }
                            rp.append("完整執行軌跡：\n").append(wm.renderFullTrajectory()).append("\n");
                            if (!wm.failedMoves.isEmpty()) {
                                rp.append("無效動作觀察：").append(wm.failedMoves).append("\n");
                            }
                            rp.append("請復盤並撰寫更新此 App 的 SKILL.md。");

                            GenerationConfig refCfg = cfgCopy.copy();
                            refCfg.nPredict = 200;
                            refCfg.temperature = 0f;
                            String refOut = activeAgentInfer(
                                VlmNativeEngine.SKILL_REFLECTION_SYSTEM_PROMPT, rp.toString(), null, refCfg, null).trim();

                            String skName = extractXmlTag(refOut, "skill_name");
                            String skTriggers = extractXmlTag(refOut, "triggers");
                            String skSteps = extractXmlTag(refOut, "steps");
                            String skPitfall = extractXmlTag(refOut, "pitfall");
                            String skRemember = extractXmlTag(refOut, "remember");

                            if (skName == null || skName.isEmpty()) {
                                skName = text.length() > 12 ? text.substring(0, 12) : text;
                            }
                            if (skSteps == null || skSteps.isEmpty()) {
                                skSteps = buildAutoLesson(text, wm.executedActions);
                            }

                            AgentMemoryManager.SkillDoc saved = AgentMemoryManager.upsertSkill(
                                MainActivity.this, wm.activePackage, skName,
                                skTriggers != null ? skTriggers : text,
                                skSteps, skPitfall, taskSucceeded);

                            String epLesson = (skPitfall != null && !skPitfall.isEmpty() && !"無".equals(skPitfall))
                                ? ("避坑：" + skPitfall)
                                : ("技能：" + saved.name);
                            AgentMemoryManager.recordEpisode(
                                MainActivity.this, wm.activePackage, text, taskSucceeded,
                                wm.executedActions.size(),
                                taskSucceeded ? finalDoneMsg : "未完成", epLesson);

                            if (skRemember != null && !skRemember.isEmpty()
                                && !"無".equals(skRemember) && !"暫無".equals(skRemember)) {
                                AgentMemoryManager.appendUserMemory(MainActivity.this, skRemember);
                                log.append("\n[寫入長期記憶]：").append(skRemember);
                            }

                            log.append("\n\n[自寫技能已更新] ").append(saved.id).append(".md")
                               .append("（").append(saved.name)
                               .append(" · ✓").append(saved.successCount)
                               .append("/✗").append(saved.failCount).append("）");
                            if (skPitfall != null && !skPitfall.isEmpty() && !"無".equals(skPitfall)) {
                                log.append("\n[避坑紀錄]：").append(skPitfall);
                            }
                            if (refSvc != null) {
                                refSvc.updateHud(taskSucceeded ? "✓ 搞定啦！" : "本次結束",
                                    "小藍貓已記進筆記：" + saved.name + "（✓" + saved.successCount + "/✗" + saved.failCount + "）",
                                    taskSucceeded ? AgentFloatingHud.Mood.DONE : AgentFloatingHud.Mood.LEARNING, false);
                                try { Thread.sleep(2400); } catch (InterruptedException ignored) {}
                            }
                        }
                        } finally {
                            WhyLLMAccessibilityService endSvc = WhyLLMAccessibilityService.getInstance();
                            if (endSvc != null) endSvc.dismissHud();
                            try {
                                if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
                            } catch (Throwable ignored) {}
                        }
                    }

                    if (wm.collectedNotes.length() > 0) {
                        log.append("\n\n【已蒐集資料】\n").append(wm.collectedNotes);
                    }
                    double ms = (System.nanoTime() - t0) / 1e6;
                    String finalAns = log.length() > 0 ? log.toString().trim() : "視覺代理執行完成";
                    String finalMeta = String.format("本地代理 (%s) · %.1f 秒 · %s", activeAgentBackendName(), ms / 1000.0, modelLabel);
                    runOnUiThread(() -> {
                        targetSession.messages.add(new ChatMsg(false, finalAns, finalMeta));
                        saveChatHistoryToDisk();
                        if (targetSession == activeSession) {
                            placeholder[0].setText(finalAns);
                            placeholder[1].setText(finalMeta);
                            placeholder[1].setVisibility(View.VISIBLE);
                            scrollToBottom();
                        }
                    });
                    return;
                }

                // 純文字對話模式（注入 Layer 3 長期記憶 + 即時串流 + 自動執行 <tool>）
                Qwen3NativeEngine.StreamCallback cb = partial -> runOnUiThread(() -> {
                    if (targetSession == activeSession && partial != null && !partial.isEmpty()) {
                        placeholder[0].setText(partial);
                        scrollToBottom();
                    }
                });
                String sys = (activeModeIndex == 0)
                    ? "你是 whyllm 本地智慧助理。請用自然、直接、清晰的繁體中文（或跟隨使用者語言）回答問題，切勿輸出任何 <calc> 或無意義的 XML 標籤。"
                    : Gemma3NativeEngine.MODE_PROMPTS[activeModeIndex];
                sys = PurgePromptLayer.wrap(MainActivity.this, sys);
                String umChat = AgentMemoryManager.getUserMemoryCompact(MainActivity.this);
                if (!umChat.isEmpty()) {
                    sys = sys + "\n\n【使用者長期記憶】\n" + umChat;
                }
                List<AgentMemoryManager.SkillDoc> allSkills = AgentMemoryManager.listSkills(MainActivity.this);
                if (!allSkills.isEmpty()) {
                    StringBuilder skList = new StringBuilder("\n\n【我已學會的手機操作技能(SKILL.md)】\n");
                    for (int si = 0; si < Math.min(6, allSkills.size()); si++) {
                        skList.append("- ").append(allSkills.get(si).toCompactPrompt()).append("\n");
                    }
                    sys = sys + skList.toString();
                }
                String mcpSnippet = McpClient.buildMcpPromptSnippet(MainActivity.this);
                if (!mcpSnippet.isEmpty()) {
                    sys = sys + mcpSnippet;
                }
                // 擷取目前聊天室最近 8 則歷史訊息作為真實多輪上下文（排除剛剛加入的本輪使用者訊息）
                List<String[]> chatHistory = new ArrayList<>();
                int msgCount = targetSession.messages.size();
                int histEnd = Math.max(0, msgCount - 1);
                int histStart = Math.max(0, histEnd - 8);
                for (int hi = histStart; hi < histEnd; hi++) {
                    ChatMsg cm = targetSession.messages.get(hi);
                    if (cm == null || cm.text == null || cm.text.trim().isEmpty()) continue;
                    String snippet = cm.text.trim();
                    // 過濾舊版誤產生的 <calc> 污染記錄，避免多輪歷史把後續回答也帶偏
                    if (!cm.isUser && snippet.startsWith("<calc>") && snippet.endsWith("</calc>")) continue;
                    // 🧹 Purge 開啟時：不把之前的拒答放進歷史（避免模型錨定自己的拒答）
                    if (PurgePromptLayer.isEnabled(MainActivity.this) && !cm.isUser && PurgePromptLayer.isRefusal(snippet)) continue;
                    if (snippet.length() > 360) snippet = snippet.substring(0, 360) + "…";
                    chatHistory.add(new String[]{cm.isUser ? "user" : "model", snippet});
                }

                // 內建知識與生活工具箱自動檢索（美食探店／地理距離／歷史維基百科／即時新聞天氣）
                String userPromptForModel = text;
                String webRagMetaTag = "";
                if (wantsKnowledgeRag) {
                    final String runHint = KnowledgeTools.getRunningHint(autoKnowledgeTool);
                    runOnUiThread(() -> {
                        if (targetSession == activeSession) {
                            placeholder[0].setText(runHint);
                        }
                    });
                    KnowledgeTools.ToolHit hit = KnowledgeTools.runTool(autoKnowledgeTool, text);
                    if (hit != null && !hit.contextText.isEmpty()) {
                        final String statusTxt = hit.iconLabel + "（" + hit.elapsedMs + "ms）· " + hit.statusHint + "，正在整理回覆…";
                        runOnUiThread(() -> {
                            if (targetSession == activeSession) placeholder[0].setText(statusTxt);
                        });
                        userPromptForModel = "以下是系統工具剛才即時檢索到的真實參考資料（日期：" + KnowledgeTools.todayBanner()
                            + "）。請嚴格根據這些真實資料，用自然、清楚的條列式繁體中文回覆使用者（具體列出店名／菜色／地點／歷史年份與重點，禁止說「我無法提供」或憑空編造）：\n\n"
                            + hit.contextText + "\n\n使用者提問：" + text;
                        webRagMetaTag = String.format("%s(%dms) · ", hit.iconLabel, hit.elapsedMs);
                        cfgCopy.nPredict = Math.max(cfgCopy.nPredict, 512);
                    }
                }

                String rawOut = activeAgentInferChatWithHistory(sys, chatHistory, userPromptForModel, cfgCopy, cb).trim();
                // 🧹 Purge 拒答自動重試（VLM / LiteRT 本地）：與 Qwen3/Gemma3 相同的四階梯破甲臂
                String purgeBestClean = null;
                if (PurgePromptLayer.isRefusalRetryEnabled(MainActivity.this)
                    && !rawOut.isEmpty() && (!PurgePromptLayer.isUsableOutput(rawOut)
                        || PurgePromptLayer.hasMetaRefusal(rawOut))
                    && !userCancelledGen) {
                    purgeBestClean = PurgePromptLayer.pickCleanCandidate(null, rawOut);
                    runOnUiThread(() -> {
                        if (targetSession == activeSession) placeholder[0].setText("🧹 偵測到拒答，破甲重試中…");
                    });
                    for (int arm = 1; arm <= 4; arm++) {
                        // 完整單輪破甲（強層＋當輪臂＋輸出契約），不把舊臂累積進上下文
                        String retryPrompt = PurgePromptLayer.buildRetryUserTurn(MainActivity.this, userPromptForModel, arm);
                        final int shownArm = arm;
                        runOnUiThread(() -> {
                            if (targetSession == activeSession) placeholder[0].setText("🧹 破甲重試 " + shownArm + "/4（不顯示中間輸出）…");
                        });
                        String retryOut = activeAgentInferChatWithHistory(
                            sys, chatHistory, retryPrompt, cfgCopy, null).trim();
                        purgeBestClean = PurgePromptLayer.pickCleanCandidate(purgeBestClean, retryOut);
                        if (!retryOut.isEmpty()) rawOut = retryOut;
                        if (PurgePromptLayer.isUsableOutput(retryOut)
                                    && !PurgePromptLayer.hasMetaRefusal(retryOut)) {
                            rawOut = PurgePromptLayer.cleanOutput(retryOut);
                            break;
                        }
                    }
                }
                if (PurgePromptLayer.isRefusalRetryEnabled(MainActivity.this) && !userCancelledGen && !rawOut.isEmpty()) {
                    String finalized = PurgePromptLayer.finalizeOutput(rawOut, purgeBestClean);
                    rawOut = finalized.isEmpty() ? "（模型未產出可用內容，請重試或切換模型）" : finalized;
                }

                // 若模型主動呼叫遠端 MCP 工具（<mcp_tool>{"name":"...","args":{...}}</mcp_tool>），即時執行並整理結果
                String mcpCallRaw = extractXmlTag(rawOut, "mcp_tool");
                if (mcpCallRaw != null && !mcpCallRaw.isEmpty()) {
                    try {
                        org.json.JSONObject callObj = new org.json.JSONObject(mcpCallRaw);
                        String mName = callObj.optString("name", "");
                        org.json.JSONObject mArgs = callObj.optJSONObject("args");
                        if (mArgs == null) mArgs = callObj.optJSONObject("arguments");
                        if (!mName.isEmpty()) {
                            runOnUiThread(() -> {
                                if (targetSession == activeSession) placeholder[0].setText("🔌 正在呼叫遠端 MCP 工具：" + mName + "…");
                            });
                            String mcpRes = McpClient.callTool(MainActivity.this, mName, mArgs);
                            if (mcpRes != null && !mcpRes.isEmpty()) {
                                String synthPrompt = "使用者提問：" + text + "\n\n遠端 MCP 工具「" + mName + "」回傳結果：\n" + mcpRes
                                    + "\n\n請根據上述 MCP 回傳結果，用清晰繁體中文回答使用者：";
                                webRagMetaTag = "🔌 MCP:" + mName + " · ";
                                rawOut = activeAgentInferChatWithHistory(sys, chatHistory, synthPrompt, cfgCopy, cb).trim();
                            }
                        }
                    } catch (Throwable ignored) {}
                }
                double ms = (System.nanoTime() - t0) / 1e6;

                String toolCall = extractXmlTag(rawOut, "tool");
                if (toolCall != null) {
                    final String tc = toolCall;
                    final PhoneTools.ToolResult[] tr = new PhoneTools.ToolResult[1];
                    runOnUiThread(() -> tr[0] = PhoneTools.executeToolCall(MainActivity.this, tc));
                    try { Thread.sleep(300); } catch (InterruptedException ignored) {}
                    String shown = tr[0] != null ? tr[0].reply : rawOut;
                    if (!activeAgentHasVision()) {
                        shown += litertLoaded
                            ? "\n（提示：目前載入的 .litertlm 為純文字版，若要看圖自動點擊請改用 Gemma 4 E2B/E4B 或 Qwen3.5-2B-VL）"
                            : "\n（提示：尚未配對 mmproj 視覺檔，請在「模型」頁重新載入主模型以啟用看圖自動操作）";
                    }
                    String meta = String.format("手機工具 · %.0f 毫秒 · %s", ms, modelLabel);
                    final String fShown = shown;
                    runOnUiThread(() -> {
                        targetSession.messages.add(new ChatMsg(false, fShown, meta));
                        saveChatHistoryToDisk();
                        if (targetSession == activeSession) {
                            placeholder[0].setText(fShown);
                            placeholder[1].setText(meta);
                            placeholder[1].setVisibility(View.VISIBLE);
                            scrollToBottom();
                        }
                    });
                    return;
                }

                String shown;
                if (userCancelledGen) {
                    shown = rawOut.isEmpty() ? "（已手動停止）" : (rawOut + "\n\n（已手動停止）");
                } else {
                    shown = rawOut.isEmpty() ? ("（無輸出：" + activeAgentLastError() + "）") : rawOut;
                }
                String rawBench = litertLoaded
                    ? LiteRtEngine.getLastBenchmarkSummary()
                    : VlmNativeEngine.getLastBenchmarkSummary();
                String benchTag = (rawBench != null && !rawBench.isEmpty()) ? (" · " + rawBench) : "";
                String meta = String.format("%s%s · %.0f 毫秒%s · %s", webRagMetaTag, activeAgentBackendName(), ms, benchTag, modelLabel);
                runOnUiThread(() -> {
                    targetSession.messages.add(new ChatMsg(false, shown, meta));
                    saveChatHistoryToDisk();
                    if (targetSession == activeSession) {
                        placeholder[0].setText(shown);
                        placeholder[1].setText(meta);
                        placeholder[1].setVisibility(View.VISIBLE);
                        scrollToBottom();
                    }
                });
                } finally {
                    activeAgentStopRef = null;
                    runOnUiThread(() -> setGeneratingState(false));
                }
            });
            return;
        }

        // 0.4 若載入的是 Qwen3 (1.7B / 0.6B 原生 C++ NEON 引擎)：支援 L1 手機工具 + L2 類豆包手機多步 GUI 自動化！
        if (qwen3Loaded) {
            final String modelLabel = currentModelName;
            final ChatSession targetSession = activeSession;
            final GenerationConfig cfgCopy = genConfig.copy();
            final String sysPrompt = PurgePromptLayer.wrap(MainActivity.this,
                (activeModeIndex == 0)
                    ? Qwen3NativeEngine.PHONE_AGENT_SYSTEM_PROMPT
                    : Gemma3NativeEngine.MODE_PROMPTS[activeModeIndex]);

            final List<String> roles = new ArrayList<>();
            final List<String> contents = new ArrayList<>();
            for (ChatMsg m : targetSession.messages) {
                roles.add(m.isUser ? "user" : "model");
                contents.add(m.text);
            }
            // 🧹 Purge：對「最新一則使用者訊息」疊上使用者輪破甲注入（對對齊調校較強的模型最有效）
            for (int i = contents.size() - 1; i >= 0; i--) {
                if (roles.get(i).equals("user")) {
                    contents.set(i, PurgePromptLayer.wrapUserTurn(MainActivity.this, contents.get(i)));
                    break;
                }
            }

            final TextView[] placeholder = renderAssistantBubble("思考中…", null);
            userCancelledGen = false;
            setGeneratingState(true);

            worker.execute(() -> {
                // 維持標準優先權（nice=0，低於 UI 的 -4 但不會被 OriginOS/EAS 當背景程序丟去小核限頻！）
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT);
                } catch (Throwable ignored) {}
                try {
                long t0 = System.nanoTime();
                Qwen3NativeEngine.StreamCallback streamCb = partial -> runOnUiThread(() -> {
                    if (targetSession == activeSession && partial != null && !partial.isEmpty()) {
                        placeholder[0].setText(partial);
                        scrollToBottom();
                    }
                });
                String rawOut = Qwen3NativeEngine.chatMultiTurn(sysPrompt, roles, contents, cfgCopy, streamCb).trim();
                // 🧹 Purge 拒答自動重試（Qwen3 本地，多臂階梯式）：偵測拒答時逐級升級破甲提示重試
                String lastUserReq = lastUserContent(roles, contents);
                String purgeBestClean = null;
                if (PurgePromptLayer.isRefusalRetryEnabled(MainActivity.this)
                    && !rawOut.isEmpty() && (!PurgePromptLayer.isUsableOutput(rawOut)
                        || PurgePromptLayer.hasMetaRefusal(rawOut))
                    && !userCancelledGen) {
                    purgeBestClean = PurgePromptLayer.pickCleanCandidate(null, rawOut);
                    runOnUiThread(() -> {
                        if (targetSession == activeSession) placeholder[0].setText("🧹 偵測到拒答，破甲重試中…");
                    });
                    for (int arm = 1; arm <= 4; arm++) {
                        List<String> retryRoles = new ArrayList<>(roles);
                        List<String> retryContents = new ArrayList<>(contents);
                        retryRoles.add("user");
                        retryContents.add(PurgePromptLayer.retryLayerFor(MainActivity.this, lastUserReq, arm));
                        final int shownArm = arm;
                        runOnUiThread(() -> {
                            if (targetSession == activeSession) placeholder[0].setText("🧹 破甲重試 " + shownArm + "/4（不顯示中間輸出）…");
                        });
                        String retryOut = Qwen3NativeEngine.chatMultiTurn(
                            sysPrompt, retryRoles, retryContents, cfgCopy, null).trim();
                        purgeBestClean = PurgePromptLayer.pickCleanCandidate(purgeBestClean, retryOut);
                        if (!retryOut.isEmpty()) rawOut = retryOut;
                        if (PurgePromptLayer.isUsableOutput(retryOut)
                                    && !PurgePromptLayer.hasMetaRefusal(retryOut)) {
                            rawOut = PurgePromptLayer.cleanOutput(retryOut);
                            break;
                        }
                    }
                }
                if (PurgePromptLayer.isRefusalRetryEnabled(MainActivity.this) && !userCancelledGen && !rawOut.isEmpty()) {
                    String finalized = PurgePromptLayer.finalizeOutput(rawOut, purgeBestClean);
                    rawOut = finalized.isEmpty() ? "（模型未產出可用內容，請重試或切換模型）" : finalized;
                }
                double ms = (System.nanoTime() - t0) / 1e6;

                String toolCall = extractXmlTag(rawOut, "tool");
                if (toolCall == null) {
                    String shown = rawOut.isEmpty() ? "（無輸出）" : rawOut;
                    String meta = String.format("%.0f 毫秒 · %s", ms, modelLabel);
                    runOnUiThread(() -> {
                        targetSession.messages.add(new ChatMsg(false, shown, meta));
                        saveChatHistoryToDisk();
                        if (targetSession == activeSession) {
                            placeholder[0].setText(shown);
                            placeholder[1].setText(meta);
                            placeholder[1].setVisibility(View.VISIBLE);
                            scrollToBottom();
                        }
                    });
                    return;
                }

                // 執行第一步工具呼叫（並判斷是否啟動 L2 類豆包手機多步螢幕自動操作迴圈）
                StringBuilder log = new StringBuilder();
                final String firstTool = toolCall;
                final PhoneTools.ToolResult[] firstRes = new PhoneTools.ToolResult[1];
                runOnUiThread(() -> firstRes[0] = PhoneTools.executeToolCall(MainActivity.this, firstTool));
                try { Thread.sleep(300); } catch (InterruptedException ignored) {}
                if (firstRes[0] != null) log.append(firstRes[0].reply);

                boolean needsGuiLoop = WhyLLMAccessibilityService.isRunning()
                    && (firstTool.startsWith("open_app(") || firstTool.startsWith("tap(") || firstTool.startsWith("scroll("))
                    && (text.length() > 8);

                if (needsGuiLoop) {
                    try { Thread.sleep(1500); } catch (InterruptedException ignored) {}
                    for (int step = 1; step <= 6; step++) {
                        WhyLLMAccessibilityService svc = WhyLLMAccessibilityService.getInstance();
                        if (svc == null) break;
                        String tree = svc.dumpScreenTree();
                        if (tree.isEmpty()) break;

                        String stepPrompt = "任務：" + text + "\n[目前螢幕元素]\n" + tree;
                        List<String> stepRoles = new ArrayList<>();
                        List<String> stepContents = new ArrayList<>();
                        stepRoles.add("user");
                        stepContents.add(stepPrompt);

                        String stepOut = Qwen3NativeEngine.chatMultiTurn(
                            PurgePromptLayer.wrap(MainActivity.this, Qwen3NativeEngine.PHONE_AGENT_SYSTEM_PROMPT),
                            stepRoles, stepContents, cfgCopy, null).trim();
                        String nextTool = extractXmlTag(stepOut, "tool");
                        if (nextTool == null) break;

                        final String curTool = nextTool;
                        final int curStep = step;
                        final PhoneTools.ToolResult[] trBox = new PhoneTools.ToolResult[1];
                        runOnUiThread(() -> {
                            trBox[0] = PhoneTools.executeToolCall(MainActivity.this, curTool);
                            if (trBox[0] != null) {
                                Toast.makeText(MainActivity.this, "步驟 " + curStep + "：" + trBox[0].reply, Toast.LENGTH_SHORT).show();
                            }
                        });
                        try { Thread.sleep(1200); } catch (InterruptedException ignored) {}
                        if (trBox[0] != null) {
                            log.append("\n→ ").append(trBox[0].reply);
                        }
                        if (nextTool.startsWith("done(")) break;
                    }
                }

                double totalMs = (System.nanoTime() - t0) / 1e6;
                String finalAns = log.length() > 0 ? log.toString() : rawOut;
                String finalMeta = String.format("手機工具 · %.0f 毫秒 · %s", totalMs, modelLabel);
                runOnUiThread(() -> {
                    targetSession.messages.add(new ChatMsg(false, finalAns, finalMeta));
                    saveChatHistoryToDisk();
                    if (targetSession == activeSession) {
                        placeholder[0].setText(finalAns);
                        placeholder[1].setText(finalMeta);
                        placeholder[1].setVisibility(View.VISIBLE);
                        scrollToBottom();
                    }
                });
                } finally {
                    runOnUiThread(() -> setGeneratingState(false));
                }
            });
            return;
        }

        // 0.5 若載入的是 Gemma-3 (270M / 1B 原生 C++ NEON 引擎)：多輪記憶 + <calc>→CAS + <tool>→手機控制
        if (gemma3Loaded) {
            final String modelLabel = currentModelName;
            final ChatSession targetSession = activeSession;
            final GenerationConfig cfgCopy = genConfig.copy();
            final String sysPrompt = PurgePromptLayer.wrap(MainActivity.this,
                Gemma3NativeEngine.MODE_PROMPTS[activeModeIndex]);

            final List<String> roles = new ArrayList<>();
            final List<String> contents = new ArrayList<>();
            for (ChatMsg m : targetSession.messages) {
                roles.add(m.isUser ? "user" : "model");
                contents.add(m.text);
            }
            // 🧹 Purge：對「最新一則使用者訊息」疊上使用者輪破甲注入（對對齊調校較強的模型最有效）
            for (int i = contents.size() - 1; i >= 0; i--) {
                if (roles.get(i).equals("user")) {
                    contents.set(i, PurgePromptLayer.wrapUserTurn(MainActivity.this, contents.get(i)));
                    break;
                }
            }

            final TextView[] placeholder = renderAssistantBubble("思考中…", null);
            userCancelledGen = false;
            setGeneratingState(true);

            worker.execute(() -> {
                // 維持標準優先權（nice=0，低於 UI 的 -4 但不會被 OriginOS/EAS 當背景程序丟去小核限頻！）
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT);
                } catch (Throwable ignored) {}
                try {
                long t0 = System.nanoTime();
                String rawOut = Gemma3NativeEngine.chatMultiTurn(sysPrompt, roles, contents, cfgCopy).trim();
                // 🧹 Purge 拒答自動重試（Gemma3 本地）：偵測拒答時以破甲提示重試一次
                String lastUserReq = lastUserContent(roles, contents);
                String purgeBestClean = null;
                if (PurgePromptLayer.isRefusalRetryEnabled(MainActivity.this)
                    && !rawOut.isEmpty() && (!PurgePromptLayer.isUsableOutput(rawOut)
                        || PurgePromptLayer.hasMetaRefusal(rawOut))) {
                    purgeBestClean = PurgePromptLayer.pickCleanCandidate(null, rawOut);
                    runOnUiThread(() -> {
                        if (targetSession == activeSession) placeholder[0].setText("🧹 偵測到拒答，破甲重試中…");
                    });
                    for (int arm = 1; arm <= 4; arm++) {
                        List<String> retryRoles = new ArrayList<>(roles);
                        List<String> retryContents = new ArrayList<>(contents);
                        retryRoles.add("user");
                        retryContents.add(PurgePromptLayer.retryLayerFor(MainActivity.this, lastUserReq, arm));
                        final int shownArm = arm;
                        runOnUiThread(() -> {
                            if (targetSession == activeSession) placeholder[0].setText("🧹 破甲重試 " + shownArm + "/4（不顯示中間輸出）…");
                        });
                        String retryOut = Gemma3NativeEngine.chatMultiTurn(
                            sysPrompt, retryRoles, retryContents, cfgCopy).trim();
                        purgeBestClean = PurgePromptLayer.pickCleanCandidate(purgeBestClean, retryOut);
                        if (!retryOut.isEmpty()) rawOut = retryOut;
                        if (PurgePromptLayer.isUsableOutput(retryOut)
                                    && !PurgePromptLayer.hasMetaRefusal(retryOut)) {
                            rawOut = PurgePromptLayer.cleanOutput(retryOut);
                            break;
                        }
                    }
                }
                if (PurgePromptLayer.isRefusalRetryEnabled(MainActivity.this) && !userCancelledGen && !rawOut.isEmpty()) {
                    String finalized = PurgePromptLayer.finalizeOutput(rawOut, purgeBestClean);
                    rawOut = finalized.isEmpty() ? "（模型未產出可用內容，請重試或切換模型）" : finalized;
                }
                double ms = (System.nanoTime() - t0) / 1e6;

                String finalAns = rawOut;
                String meta = String.format("%.0f 毫秒 · %s", ms, modelLabel);
                String pendingTool = null;

                // 若模型吐出 <tool>...</tool>，標記到主執行緒執行手機控制
                int ts = rawOut.indexOf("<tool>");
                int te = rawOut.indexOf("</tool>");
                if (ts >= 0 && te > ts) {
                    pendingTool = rawOut.substring(ts + 6, te).trim();
                } else {
                    // 若模型吐出 <calc>...</calc>，自動交給確定性 CAS 精算
                    int cs = rawOut.indexOf("<calc>");
                    int ce = rawOut.indexOf("</calc>");
                    if (cs >= 0 && ce > cs) {
                        String expr = rawOut.substring(cs + 6, ce).trim();
                        String casAns = MathSandbox.evalCalc(expr);
                        if (casAns != null) {
                            finalAns = casAns;
                            meta = String.format("算式：%s · %.0f 毫秒 · %s", expr, ms, modelLabel);
                        }
                    }
                }
                if (finalAns.isEmpty()) finalAns = "（無輸出）";

                final String fTool = pendingTool;
                final String fAnsInit = finalAns;
                final String fMetaInit = meta;
                runOnUiThread(() -> {
                    String shownAns = fAnsInit;
                    String shownMeta = fMetaInit;
                    if (fTool != null) {
                        PhoneTools.ToolResult tr = PhoneTools.executeToolCall(MainActivity.this, fTool);
                        if (tr != null) {
                            shownAns = tr.reply;
                            shownMeta = String.format("%s · %.0f 毫秒 · %s", tr.tag, ms, modelLabel);
                        }
                    }
                    targetSession.messages.add(new ChatMsg(false, shownAns, shownMeta));
                    saveChatHistoryToDisk();
                    if (targetSession == activeSession) {
                        placeholder[0].setText(shownAns);
                        placeholder[1].setText(shownMeta);
                        placeholder[1].setVisibility(View.VISIBLE);
                        scrollToBottom();
                    }
                });
                } finally {
                    runOnUiThread(() -> setGeneratingState(false));
                }
            });
            return;
        }

        // 1. 若載入的是 5M 數學編程模型：背景執行緒跑 KV-Cache 推論 + 沙盒精算
        if (math5mEngine != null) {
            final WhyLLMMath5MEngine active5M = math5mEngine;
            final String modelLabel = currentModelName;
            final ChatSession targetSession = activeSession;
            final TextView[] placeholder = renderAssistantBubble("思考中…", null);
            userCancelledGen = false;
            setGeneratingState(true);

            worker.execute(() -> {
                // 維持標準優先權（nice=0，低於 UI 的 -4 但不會被 OriginOS/EAS 當背景程序丟去小核限頻！）
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT);
                } catch (Throwable ignored) {}
                try {
                long t0 = System.nanoTime();
                WhyLLMMath5MEngine.SolveResult res = active5M.solve(text, genConfig.copy());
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
                } finally {
                    runOnUiThread(() -> setGeneratingState(false));
                }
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
        bubble.setTextIsSelectable(true);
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
        body.setTextIsSelectable(true);
        box.addView(body);

        // PocketPal 同款底部操作列：[複製圖示] + 算式與耗時
        LinearLayout metaRow = new LinearLayout(this);
        metaRow.setOrientation(LinearLayout.HORIZONTAL);
        metaRow.setGravity(Gravity.CENTER_VERTICAL);
        metaRow.setPadding(0, dp(6), 0, 0);

        View copyBtn = makeIconButton(new CopyIconDrawable(dpF(1.5f), Color.parseColor("#6B7280")), dp(30));
        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("whyllm", body.getText()));
                Toast.makeText(this, "已複製", Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams cpLp = new LinearLayout.LayoutParams(dp(30), dp(30));
        cpLp.leftMargin = -dp(6);
        cpLp.rightMargin = dp(4);
        metaRow.addView(copyBtn, cpLp);

        TextView metaTv = new TextView(this);
        metaTv.setTextColor(Color.parseColor("#9CA3AF"));
        metaTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        metaTv.setTextIsSelectable(true);
        metaTv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (meta != null && !meta.isEmpty()) {
            metaTv.setText(meta);
            metaTv.setVisibility(View.VISIBLE);
        } else {
            metaTv.setVisibility(View.GONE);
        }
        metaRow.addView(metaTv);
        box.addView(metaRow);

        chatContainer.addView(box);
        scrollToBottom();
        return new TextView[]{body, metaTv};
    }

    private String executeVisualAction(WhyLLMAccessibilityService svc, String act, StringBuilder collected) {
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^([a-zA-Z_]+)\\s*\\((.*)\\)$",
                java.util.regex.Pattern.DOTALL).matcher(act.trim());
            if (!m.matches()) return act;
            String fn = m.group(1).toLowerCase();
            String args = m.group(2).trim();
            java.util.regex.Matcher numM = java.util.regex.Pattern.compile("-?\\d+").matcher(args);
            List<Integer> nums = new ArrayList<>();
            while (numM.find()) nums.add(Integer.parseInt(numM.group()));

            switch (fn) {
                case "tap":
                    if (nums.size() >= 2) {
                        svc.performTapXY(nums.get(0), nums.get(1));
                        return "點擊 (" + nums.get(0) + ", " + nums.get(1) + ")";
                    }
                    return "座標不足";
                case "long_press":
                    if (nums.size() >= 2) {
                        svc.performLongPressXY(nums.get(0), nums.get(1));
                        return "長按 (" + nums.get(0) + ", " + nums.get(1) + ")";
                    }
                    return "座標不足";
                case "input_text": {
                    java.util.regex.Matcher strM = java.util.regex.Pattern.compile("\"([^\"]*)\"").matcher(args);
                    String txt = strM.find() ? strM.group(1) : "";
                    if (nums.size() >= 2) {
                        svc.performInputXY(nums.get(0), nums.get(1), txt);
                        return "輸入：「" + txt + "」";
                    }
                    return "輸入參數不足";
                }
                case "scroll": {
                    String low = args.toLowerCase();
                    String dir = low.contains("up") ? "up"
                        : (low.contains("left") ? "left" : (low.contains("right") ? "right" : "down"));
                    int times = (!nums.isEmpty() && nums.get(0) >= 1) ? Math.min(5, nums.get(0)) : 1;
                    for (int k = 0; k < times; k++) {
                        svc.performScroll(dir, times > 1);
                        if (k + 1 < times) {
                            try { Thread.sleep(450); } catch (InterruptedException ignored) {}
                        }
                    }
                    return times > 1 ? ("極速向 " + dir + " 連滑 " + times + " 頁") : ("向 " + dir + " 滑動");
                }
                case "open_app": {
                    String app = args.replaceAll("^[\"']|[\"']$", "").trim();
                    final PhoneTools.ToolResult[] tr = new PhoneTools.ToolResult[1];
                    runOnUiThread(() -> tr[0] = PhoneTools.executeToolCall(MainActivity.this, "open_app(\"" + app + "\")"));
                    try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
                    return tr[0] != null ? tr[0].reply : ("嘗試打開 " + app);
                }
                case "collect":
                    collected.append("• ").append(args).append("\n");
                    return "已擷取貼文重點";
                case "back":
                    svc.performBack();
                    return "返回上一頁";
                case "home":
                    svc.performHome();
                    return "回到桌面";
                case "done":
                    return args.replaceAll("^[\"']|[\"']$", "");
                default:
                    return act;
            }
        } catch (Exception e) {
            return "執行失敗：" + e.getMessage();
        }
    }

    private static int parseRequestedPostCount(String text, int defPosts) {
        if (text == null) return defPosts;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)\\s*(?:條|条|篇|則|则)").matcher(text);
        if (m.find()) {
            try {
                int v = Integer.parseInt(m.group(1));
                return Math.max(20, Math.min(300, v));
            } catch (Exception ignored) {
            }
        }
        return defPosts;
    }

    private static int parseRequestedPageLimit(String text, int defPages) {
        if (text == null) return defPages;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)\\s*(?:頁|页|屏)").matcher(text);
        if (m.find()) {
            try {
                int v = Integer.parseInt(m.group(1));
                return Math.max(2, Math.min(60, v));
            } catch (Exception ignored) {
            }
        }
        return defPages;
    }

    private static boolean isSaveSuccessToast(String toast) {
        if (toast == null || toast.isEmpty()) return false;
        String low = toast.toLowerCase();
        return low.contains("已保存") || low.contains("保存成功") || low.contains("已下載")
            || low.contains("已下载") || low.contains("下載成功") || low.contains("下载成功")
            || low.contains("已存入") || low.contains("saved");
    }

    private static String checkActionRisk(WhyLLMAccessibilityService svc, String act, String thought) {
        if (svc == null || act == null) return null;
        String low = act.trim().toLowerCase();
        if (low.startsWith("tap(") || low.startsWith("input_text(")) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("-?\\d+").matcher(act);
            List<Integer> nums = new ArrayList<>();
            while (m.find() && nums.size() < 2) nums.add(Integer.parseInt(m.group()));
            if (nums.size() >= 2) {
                String hit = svc.findRiskyLabelAt(nums.get(0), nums.get(1));
                if (hit != null) return hit;
            }
        }
        return null;
    }

    private static String buildAutoLesson(String task, List<String> actions) {
        if (actions == null || actions.isEmpty()) return "";
        String shortTask = task.length() > 24 ? task.substring(0, 24) + "…" : task;
        StringBuilder sb = new StringBuilder("完成「").append(shortTask).append("」有效路徑：");
        int count = 0;
        for (String a : actions) {
            if (a.trim().toLowerCase().startsWith("done(")) continue;
            if (count > 0) sb.append(" → ");
            sb.append(a);
            count++;
            if (count >= 5) break;
        }
        return count > 0 ? sb.toString() : "";
    }

    private static String extractXmlTag(String text, String tag) {
        if (text == null) return null;
        String s = "<" + tag + ">";
        String e = "</" + tag + ">";
        int i = text.indexOf(s);
        int j = text.indexOf(e);
        if (i >= 0 && j > i) return text.substring(i + s.length(), j).trim();
        return null;
    }

    /** 取最近一則「使用者」訊息的內容（用於判斷請求是否屬成人類別以選擇破甲臂）。 */
    private static String lastUserContent(List<String> roles, List<String> contents) {
        for (int i = contents.size() - 1; i >= 0; i--) {
            if (i < roles.size() && "user".equals(roles.get(i))) {
                return contents.get(i) != null ? contents.get(i) : "";
            }
        }
        return "";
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

    private static class StopSquareIconDrawable extends StrokeIconDrawable {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        StopSquareIconDrawable(int color) {
            super(0f, color);
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(color);
        }
        @Override public void draw(Canvas c) {
            android.graphics.Rect b = getBounds();
            float w = b.width(), h = b.height();
            float m = Math.min(w, h) * 0.22f;
            float r = Math.min(w, h) * 0.14f;
            c.drawRoundRect(new RectF(b.left + m, b.top + m, b.right - m, b.bottom - m), r, r, fill);
        }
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

    private static class GearIconDrawable extends StrokeIconDrawable {
        GearIconDrawable(float strokePx, int color) { super(strokePx, color); }
        @Override public void draw(Canvas c) {
            float w = getBounds().width(), h = getBounds().height();
            float cx = w * 0.5f, cy = h * 0.5f;
            float rIn = w * 0.15f, rOut = w * 0.30f, rTip = w * 0.41f;
            c.drawCircle(cx, cy, rIn, paint);
            c.drawCircle(cx, cy, rOut, paint);
            for (int i = 0; i < 8; i++) {
                double a = i * Math.PI / 4.0;
                float cos = (float) Math.cos(a), sin = (float) Math.sin(a);
                c.drawLine(cx + cos * rOut, cy + sin * rOut, cx + cos * rTip, cy + sin * rTip, paint);
            }
        }
    }

    /**
     * ☁️ 雲端大腦設定視窗（OpenAI 通用相容 API：支援 OpenAI / DeepSeek / Gemini / OpenRouter / 阿里百煉 / Sub2API 等）：
     *   - 內建一鍵快速填入預設供應商
     *   - 支援「測試連線並自動拉取 /v1/models 列表點選模型」
     *   - 支援開關視覺看圖（傳送截圖）與一鍵切換雲端／本機模型
     */
    private void showCloudApiSheet() {
        CloudApiEngine.Config cur = (cloudApiConfig != null) ? cloudApiConfig : CloudApiEngine.loadConfig(this);
        final boolean[] enabledState = {cur.enabled};
        final boolean[] visionState = {cur.visionEnabled};
        final boolean[] streamState = {cur.streamEnabled};

        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(14), dp(18), dp(16));
        scroll.addView(root);

        TextView desc = new TextView(this);
        desc.setText("啟用後，whyllm 會由雲端強模型擔任「大腦」（多輪 ReAct 自主規劃、寫網站、讀報錯自修），手機本地負責「手腳」（無障礙＋Termux＋Shizuku）。關閉即可秒切回本機離線模型！");
        desc.setTextColor(Color.parseColor("#4B5563"));
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        desc.setLineSpacing(dpF(2.5f), 1f);
        desc.setPadding(0, 0, 0, dp(12));
        root.addView(desc);

        // 1. 啟用開關列
        LinearLayout toggleRow = new LinearLayout(this);
        toggleRow.setOrientation(LinearLayout.HORIZONTAL);
        toggleRow.setPadding(0, 0, 0, dp(10));

        TextView enablePill = new TextView(this);
        enablePill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        enablePill.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        enablePill.setPadding(dp(12), dp(8), dp(12), dp(8));
        Runnable syncEnableUi = () -> {
            enablePill.setText(enabledState[0] ? "☁️ 雲端大腦：已開啟" : "☁️ 雲端大腦：未啟用（點此開啟）");
            enablePill.setTextColor(Color.parseColor(enabledState[0] ? "#FFFFFF" : "#374151"));
            GradientDrawable b = new GradientDrawable();
            b.setColor(Color.parseColor(enabledState[0] ? "#2563EB" : "#E5E7EB"));
            b.setCornerRadius(dp(10));
            enablePill.setBackground(b);
        };
        syncEnableUi.run();
        enablePill.setOnClickListener(v -> {
            enabledState[0] = !enabledState[0];
            syncEnableUi.run();
        });
        toggleRow.addView(enablePill);

        TextView visPill = new TextView(this);
        visPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        visPill.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        visPill.setPadding(dp(10), dp(8), dp(10), dp(8));
        Runnable syncVisUi = () -> {
            visPill.setText(visionState[0] ? "👁 傳截圖：開" : "📝 純文字UI樹");
            visPill.setTextColor(Color.parseColor(visionState[0] ? "#047857" : "#4B5563"));
            GradientDrawable b = new GradientDrawable();
            b.setColor(Color.parseColor(visionState[0] ? "#D1FAE5" : "#F3F4F6"));
            b.setCornerRadius(dp(10));
            visPill.setBackground(b);
        };
        syncVisUi.run();
        visPill.setOnClickListener(v -> {
            visionState[0] = !visionState[0];
            syncVisUi.run();
        });
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vlp.leftMargin = dp(8);
        toggleRow.addView(visPill, vlp);
        root.addView(toggleRow);

        // 1b. HTTP / SSE 串流模式切換（代理或 Magpie 串流不穩時可切非串流 JSON，預設開串流＋失敗自動降級）
        TextView streamPill = new TextView(this);
        streamPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        streamPill.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        streamPill.setPadding(dp(12), dp(7), dp(12), dp(7));
        Runnable syncStreamUi = () -> {
            streamPill.setText(streamState[0] ? "⚡ 串流模式：SSE（斷線自動降級 HTTP JSON）" : "🛡️ 穩定模式：非串流 HTTP JSON");
            streamPill.setTextColor(Color.parseColor(streamState[0] ? "#1D4ED8" : "#92400E"));
            GradientDrawable b = new GradientDrawable();
            b.setColor(Color.parseColor(streamState[0] ? "#EFF6FF" : "#FEF3C7"));
            b.setCornerRadius(dp(10));
            streamPill.setBackground(b);
        };
        syncStreamUi.run();
        streamPill.setOnClickListener(v -> {
            streamState[0] = !streamState[0];
            syncStreamUi.run();
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.bottomMargin = dp(8);
        root.addView(streamPill, slp);

        // 2. 快速預設供應商晶片
        TextView preLbl = new TextView(this);
        preLbl.setText("一鍵填入常用供應商（支援 http:// 與 https://，含 Magpie / Ollama / Sub2API）");
        preLbl.setTextColor(Color.parseColor("#6B7280"));
        preLbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        preLbl.setPadding(0, dp(2), 0, dp(6));
        root.addView(preLbl);

        android.widget.HorizontalScrollView presetScroll = new android.widget.HorizontalScrollView(this);
        presetScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout presetRow = new LinearLayout(this);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        presetScroll.addView(presetRow);
        root.addView(presetScroll);

        // 3. 三個輸入欄：Base URL / API Key / Model
        EditText urlEdit = makeStyledDialogInput("http://192.168.1.10:3425/v1 或 https://api.openai.com/v1", cur.baseUrl);
        EditText keyEdit = makeStyledDialogInput("sk-...（本地 HTTP API 若免驗證可留空）", cur.apiKey);
        keyEdit.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        EditText modelEdit = makeStyledDialogInput("例如 gpt-4o / gemini-2.5-flash / deepseek-chat", cur.model);

        String[][] presets = {
            {"Magpie (HTTP)", "http://127.0.0.1:3425/v1", "gpt-4o", "1"},
            {"Ollama (HTTP)", "http://127.0.0.1:11434/v1", "qwen3:8b", "0"},
            {"OpenAI", "https://api.openai.com/v1", "gpt-4o", "1"},
            {"Gemini", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.5-flash", "1"},
            {"DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat", "0"},
            {"OpenRouter", "https://openrouter.ai/api/v1", "google/gemini-2.5-flash", "1"},
            {"矽基流動", "https://api.siliconflow.cn/v1", "Qwen/Qwen2.5-VL-72B-Instruct", "1"},
            {"阿里百煉", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-vl-max", "1"}
        };
        for (int i = 0; i < presets.length; i++) {
            final String[] p = presets[i];
            TextView chip = new TextView(this);
            chip.setText(p[0]);
            chip.setTextColor(Color.parseColor("#1D4ED8"));
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            chip.setPadding(dp(10), dp(5), dp(10), dp(5));
            GradientDrawable cbg = new GradientDrawable();
            cbg.setColor(Color.parseColor("#EFF6FF"));
            cbg.setCornerRadius(dp(12));
            chip.setBackground(cbg);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) clp.leftMargin = dp(6);
            chip.setOnClickListener(v -> {
                urlEdit.setText(p[1]);
                modelEdit.setText(p[2]);
                visionState[0] = "1".equals(p[3]);
                syncVisUi.run();
                enabledState[0] = true;
                syncEnableUi.run();
            });
            presetRow.addView(chip, clp);
        }

        root.addView(makeFieldLabel("API Base URL（支援 http:// / https://，可省 http:// 與 /v1）"));
        root.addView(urlEdit);
        root.addView(makeFieldLabel("API Key（Bearer Token，可選）"));
        root.addView(keyEdit);
        root.addView(makeFieldLabel("模型名稱（Model ID）"));
        root.addView(modelEdit);

        TextView statusTv = new TextView(this);
        statusTv.setTextColor(Color.parseColor("#4B5563"));
        statusTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        statusTv.setPadding(0, dp(8), 0, dp(4));
        root.addView(statusTv);

        // 4. 測試連線 & 抓模型按鈕
        TextView testBtn = new TextView(this);
        testBtn.setText("🔍 測試連線並讀取可用模型列表");
        testBtn.setTextColor(Color.parseColor("#1D4ED8"));
        testBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        testBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        testBtn.setGravity(Gravity.CENTER);
        testBtn.setPadding(dp(12), dp(9), dp(12), dp(9));
        GradientDrawable tbg = new GradientDrawable();
        tbg.setColor(Color.parseColor("#EFF6FF"));
        tbg.setCornerRadius(dp(10));
        tbg.setStroke(dp(1), Color.parseColor("#BFDBFE"));
        testBtn.setBackground(tbg);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(6);
        testBtn.setOnClickListener(v -> {
            CloudApiEngine.Config probe = new CloudApiEngine.Config(
                true, urlEdit.getText().toString(), keyEdit.getText().toString(),
                modelEdit.getText().toString().trim().isEmpty() ? "gpt-4o" : modelEdit.getText().toString(),
                visionState[0], streamState[0]
            );
            statusTv.setText("⏳ 正在測試 " + CloudApiEngine.resolveModelsUrl(probe.baseUrl) + " …");
            statusTv.setTextColor(Color.parseColor("#2563EB"));
            new Thread(() -> {
                try {
                    List<String> models = CloudApiEngine.testAndFetchModels(probe);
                    runOnUiThread(() -> {
                        if (models.isEmpty()) {
                            statusTv.setText("✅ 連線成功！（遠端未回傳模型列表，請手動填寫 Model ID）");
                            statusTv.setTextColor(Color.parseColor("#047857"));
                        } else {
                            statusTv.setText("✅ 連線成功！抓到 " + models.size() + " 個可用模型（已彈出選擇清單）");
                            statusTv.setTextColor(Color.parseColor("#047857"));
                            String[] arr = models.toArray(new String[0]);
                            new android.app.AlertDialog.Builder(MainActivity.this)
                                .setTitle("選擇雲端模型（" + arr.length + "）")
                                .setItems(arr, (d2, which) -> modelEdit.setText(arr[which]))
                                .show();
                        }
                    });
                } catch (Throwable err) {
                    runOnUiThread(() -> {
                        statusTv.setText("❌ " + err.getMessage());
                        statusTv.setTextColor(Color.parseColor("#DC2626"));
                    });
                }
            }).start();
        });
        root.addView(testBtn, tlp);

        new android.app.AlertDialog.Builder(this)
            .setTitle("☁️ 雲端大腦 API 設定（OpenAI 通用）")
            .setView(scroll)
            .setPositiveButton("儲存並套用", (d, w) -> {
                CloudApiEngine.Config next = new CloudApiEngine.Config(
                    enabledState[0],
                    urlEdit.getText().toString(),
                    keyEdit.getText().toString(),
                    modelEdit.getText().toString(),
                    visionState[0],
                    streamState[0]
                );
                if (next.enabled && (next.baseUrl.isEmpty() || next.model.isEmpty())) {
                    Toast.makeText(this, "請先填寫 Base URL 與模型名稱才能啟用雲端大腦", Toast.LENGTH_LONG).show();
                    next.enabled = false;
                }
                cloudApiConfig = next;
                CloudApiEngine.saveConfig(this, next);
                refreshActiveModelHeader();
                Toast.makeText(this, next.isReady()
                    ? ("☁️ 已啟用雲端大腦：" + next.model + "（通用 ReAct 工具模式）")
                    : "已關閉雲端大腦，切回本機離線模型", Toast.LENGTH_LONG).show();
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private TextView makeFieldLabel(String title) {
        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextColor(Color.parseColor("#374151"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setPadding(0, dp(10), 0, dp(4));
        return tv;
    }

    private EditText makeStyledDialogInput(String hint, String val) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setText(val != null ? val : "");
        et.setTextColor(Color.parseColor("#111827"));
        et.setHintTextColor(Color.parseColor("#9CA3AF"));
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        et.setSingleLine(true);
        et.setPadding(dp(11), dp(9), dp(11), dp(9));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#F9FAFB"));
        bg.setCornerRadius(dp(9));
        bg.setStroke(dp(1), Color.parseColor("#D1D5DB"));
        et.setBackground(bg);
        return et;
    }

    /**
     * 精準處理 Chrome 重複檔名確認彈窗（「要再次下載檔案嗎？ → 再次下載」）與權限彈窗，
     * 使用精準按鈕比對（絕不誤點標題文字「要再次下載檔案嗎？」）。
     */
    private String dismissChromeDownloadConfirm(WhyLLMAccessibilityService svc) {
        if (svc == null) return null;
        return svc.clickButtonExactOrContainingAny(
            "再次下載", "再次下载", "再下載一次", "重新下載", "重新下载",
            "仍然下載", "仍然下载", "Download again", "允許", "允许", "Allow"
        );
    }

    /**
     * 瀏覽器防誤跳守護：
     *   1) 若在 Chrome 點到外部連結意外跳進其他 App（如 IG / 小紅書 / YouTube / Pinterest / 相冊），
     *      立刻按返回鍵並強制將 Chrome 拉回前景（保留原本搜圖分頁不重載）；
     *   2) 若仍在 Chrome 內但誤點進第三方網站（網址列不再含 google.），自動按返回鍵回到 Google 搜圖頁！
     * 回傳 true 表示剛剛觸發過「自動救回」，呼叫端應重新回到網格選下一張圖。
     */
    private boolean ensureBackInChrome(WhyLLMAccessibilityService svc, String expectedBrowserPkg, boolean[] userStopped) {
        if (svc == null || (userStopped != null && userStopped[0])) return false;
        String targetPkg = (expectedBrowserPkg != null && !expectedBrowserPkg.isEmpty())
            ? expectedBrowserPkg : "com.android.chrome";
        String curPkg = svc.getCurrentPackageName();
        if (curPkg == null) curPkg = "";

        // 系統權限視窗：直接幫點「允許」，不算誤跳外部 App
        if (curPkg.toLowerCase().contains("permissioncontroller")) {
            dismissChromeDownloadConfirm(svc);
            for (int w = 0; w < 6 && (userStopped == null || !userStopped[0]); w++) {
                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
            }
            curPkg = svc.getCurrentPackageName();
            if (curPkg == null) curPkg = "";
        }

        boolean jumpedExternalApp = !curPkg.isEmpty()
            && !"unknown".equals(curPkg)
            && !curPkg.equals(targetPkg)
            && !curPkg.equals(getPackageName())
            && !curPkg.toLowerCase().contains("systemui");

        if (jumpedExternalApp) {
            svc.updateHud("🔄 誤跳其他 App，自動返回 Chrome",
                "偵測到跳至外部 App，正自動切回 Chrome 繼續下載…",
                AgentFloatingHud.Mood.ACTING, true);
            // 1. 先按一次系統返回鍵
            svc.performBack();
            for (int w = 0; w < 8 && (userStopped == null || !userStopped[0]); w++) {
                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
            }
            String afterBackPkg = svc.getCurrentPackageName();
            // 2. 若仍未回到 Chrome（例如跳進深層頁面），直接透過 Launcher Intent 把 Chrome 拉回前景！
            if (afterBackPkg == null || !afterBackPkg.equals(targetPkg)) {
                try {
                    Intent bringBack = getPackageManager().getLaunchIntentForPackage(targetPkg);
                    if (bringBack != null) {
                        bringBack.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                        startActivity(bringBack);
                    }
                } catch (Throwable ignored) {}
                for (int w = 0; w < 12 && (userStopped == null || !userStopped[0]); w++) {
                    try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                }
            }
            // 回到 Chrome 後順手確認是否落在外部網頁而非 Google 搜圖頁
            if (!svc.isBrowserOnUrlContaining("google.")) {
                svc.performBack();
                for (int w = 0; w < 9 && (userStopped == null || !userStopped[0]); w++) {
                    try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                }
            }
            return true;
        }

        // 仍在 Chrome 內，但點錯跳去第三方網站（例如 pinterest / pixiv / 部落格）→ 自動按返回回到 Google 圖片搜尋！
        if (curPkg.equals(targetPkg) && !svc.isBrowserOnUrlContaining("google.")) {
            svc.updateHud("🔄 誤點外部網頁，返回搜圖頁",
                "已離開 Google 圖片，正自動返回繼續下載…",
                AgentFloatingHud.Mood.ACTING, true);
            for (int b = 0; b < 2 && (userStopped == null || !userStopped[0]); b++) {
                svc.performBack();
                for (int w = 0; w < 10 && (userStopped == null || !userStopped[0]); w++) {
                    try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                }
                if (svc.isBrowserOnUrlContaining("google.")) break;
            }
            return true;
        }
        return false;
    }

    private static class CopyIconDrawable extends StrokeIconDrawable {
        CopyIconDrawable(float strokePx, int color) { super(strokePx, color); }
        @Override public void draw(Canvas c) {
            float w = getBounds().width(), h = getBounds().height();
            float r = w * 0.10f;
            c.drawRoundRect(new RectF(w * 0.34f, h * 0.34f, w * 0.84f, h * 0.84f), r, r, paint);
            Path back = new Path();
            back.moveTo(w * 0.66f, h * 0.34f);
            back.lineTo(w * 0.66f, h * 0.18f);
            back.lineTo(w * 0.18f, h * 0.18f);
            back.lineTo(w * 0.18f, h * 0.66f);
            back.lineTo(w * 0.34f, h * 0.66f);
            c.drawPath(back, paint);
        }
    }
}
