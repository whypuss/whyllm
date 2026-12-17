package com.whypuss.whyllm;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 跨 App 雙腦自動比價規劃器（零寫死 UI，支援手機上任意已安裝購物／訂房／外賣／社群 App）：
 * - 偵測比價意圖並從指令中動態解析出多個目標 App（最多 4 個）＋ 商品關鍵字
 * - 過濾雜訊按鈕，保留真實商品卡片（商品名稱＋價格＋銷量／店鋪）
 * - 產出結構化比價 Prompt 交由 Gemma 4 LiteRT 一次完成對比表＋最划算推薦＋防踩坑提醒
 */
public class MultiAppComparePlanner {

    public static final String COMPARE_SYSTEM_PROMPT =
        "你是 whyllm 專業跨平台比價分析師。以下資料是剛才依序從使用者手機上多個真實 App 擷取到的商品與價格清單。\n"
            + "請嚴格依據這些真實擷取數據（嚴禁憑空編造價格或店名），用清晰繁體中文輸出：\n"
            + "1. 【各平台價格對比】：逐一列出每個平台抓到的代表商品、真實價格區間與主流規格；\n"
            + "2. 【最划算推薦】：直接指出哪個平台／哪款最划算及理由；\n"
            + "3. 【防踩坑提醒】：辨識出明顯是配件／保護套／二手／單耳機等低價引流項，提醒避免誤判。";

    public static class TargetApp {
        public final String displayName;
        public final String packageName;
        public final String matchedAlias;

        public TargetApp(String displayName, String packageName, String matchedAlias) {
            this.displayName = displayName;
            this.packageName = packageName;
            this.matchedAlias = matchedAlias;
        }
    }

    public static class ComparePlan {
        public final List<TargetApp> apps;
        public final String productQuery;

        public ComparePlan(List<TargetApp> apps, String productQuery) {
            this.apps = apps;
            this.productQuery = productQuery;
        }
    }

    // 常見購物／外賣／訂房／二手 App 簡繁中英別名（僅供包名匹配，操作完全動態通用）
    private static final String[][] SHOPPING_ALIASES = {
        {"淘寶", "com.taobao.taobao"}, {"淘宝", "com.taobao.taobao"}, {"taobao", "com.taobao.taobao"},
        {"天貓", "com.tmall.wireless"}, {"天猫", "com.tmall.wireless"},
        {"京東", "com.jingdong.app.mall"}, {"京东", "com.jingdong.app.mall"}, {"jd", "com.jingdong.app.mall"},
        {"拼多多", "com.xunmeng.pinduoduo"}, {"pdd", "com.xunmeng.pinduoduo"},
        {"拼多多極速版", "com.xunmeng.pinduoduo.lite"}, {"拼多多极速版", "com.xunmeng.pinduoduo.lite"},
        {"拼多多", "com.xunmeng.pinduoduo.lite"}, {"temu", "com.einnovation.temu"},
        {"閑魚", "com.taobao.idlefish"}, {"闲鱼", "com.taobao.idlefish"},
        {"得物", "com.shizhuang.duapp"},
        {"唯品會", "com.achievo.vipshop"}, {"唯品会", "com.achievo.vipshop"},
        {"小紅書", "com.xingin.xhs"}, {"小红书", "com.xingin.xhs"},
        {"抖音", "com.ss.android.ugc.aweme"},
        {"hktvmall", "com.hktv.android.hktvmall"}, {"hktv", "com.hktv.android.hktvmall"},
        {"亞馬遜", "com.amazon.mShop.android.shopping"}, {"亚马逊", "com.amazon.mShop.android.shopping"}, {"amazon", "com.amazon.mShop.android.shopping"},
        {"蝦皮", "com.shopee.tw"}, {"虾皮", "com.shopee.tw"}, {"shopee", "com.shopee.tw"},
        {"旋轉拍賣", "com.thecarousell.Carousell"}, {"carousell", "com.thecarousell.Carousell"},
        {"美團", "com.sankuai.meituan"}, {"美团", "com.sankuai.meituan"},
        {"美團外賣", "com.sankuai.meituan.takeoutnew"}, {"美团外卖", "com.sankuai.meituan.takeoutnew"},
        {"餓了麼", "me.ele"}, {"饿了么", "me.ele"},
        {"keeta", "com.sankuai.meituan.keeta"},
        {"foodpanda", "com.global.foodpanda.android"},
        {"deliveroo", "com.deliveroo.orderapp"},
        {"攜程", "ctrip.android.view"}, {"携程", "ctrip.android.view"},
        {"trip.com", "ctrip.english"}, {"trip", "ctrip.english"},
        {"agoda", "com.agoda.mobile.consumer"},
        {"booking", "com.booking"},
        {"klook", "com.klook"},
        {"飛豬", "com.taobao.trip"}, {"飞猪", "com.taobao.trip"},
        {"去哪兒", "com.Qunar"}, {"去哪儿", "com.Qunar"},
        {"大眾點評", "com.dianping.v1"}, {"大众点评", "com.dianping.v1"},
        {"price.com", "hk.com.price.android"}, {"price", "hk.com.price.android"},
        {"百佳", "com.asw.pns"}, {"惠康", "com.dfi.yuu"}
    };

    private static final Pattern PRICE_CUE = Pattern.compile(
        "(¥|￥|HK\\$|NT\\$|US\\$|\\$|MOP|RMB|\\d+\\s*(?:元|蚊|塊|块|起|折)|券後|券后|到手|預估|预估|已售|付款|評價|评价)"
    );

    public static boolean isCompareIntent(String text) {
        if (text == null) return false;
        String lower = text.toLowerCase(Locale.US);
        if (lower.contains("對比") || lower.contains("对比")
            || lower.contains("比價") || lower.contains("比价")
            || lower.contains("比較") || lower.contains("比较")
            || lower.contains("哪個便宜") || lower.contains("哪个便宜")
            || lower.contains("哪家便宜") || lower.contains("邊間平") || lower.contains("邊個平")
            || lower.contains("最便宜") || lower.contains("最平") || lower.contains("最划算")
            || lower.contains("最低價") || lower.contains("最低价") || lower.contains("便宜")
            || lower.contains("性價比") || lower.contains("性价比")
            || lower.contains("格價") || lower.contains("格价")) {
            return true;
        }
        // 若同一句同時提到 2 個以上購物／外賣／訂房別名（如「淘寶和拼多多」），自動視為跨 App 比價！
        Set<String> hitPkgs = new LinkedHashSet<>();
        for (String[] pair : SHOPPING_ALIASES) {
            if (lower.contains(pair[0].toLowerCase(Locale.US))) {
                hitPkgs.add(pair[1]);
                if (hitPkgs.size() >= 2) return true;
            }
        }
        return false;
    }

    // 記憶體快取已安裝 App 清單，避免每次比價重複掃描 200 個 APK 資源造成啟動卡頓！
    private static List<String[]> cachedLauncherApps = null;
    private static long cachedLauncherTimeMs = 0L;

    private static List<String[]> getCachedLauncherApps(Context ctx) {
        long now = System.currentTimeMillis();
        if (cachedLauncherApps != null && (now - cachedLauncherTimeMs) < 120_000L) {
            return cachedLauncherApps;
        }
        PackageManager pm = ctx.getPackageManager();
        String myPkg = ctx.getPackageName();
        Intent q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> installed = pm.queryIntentActivities(q, 0);
        List<String[]> list = new ArrayList<>(installed.size());
        for (ResolveInfo ri : installed) {
            String pkg = ri.activityInfo.packageName;
            if (myPkg.equals(pkg)) continue;
            CharSequence l = ri.loadLabel(pm);
            String label = (l != null) ? l.toString().trim() : "";
            if (label.length() >= 2) {
                list.add(new String[]{label, pkg});
            }
        }
        cachedLauncherApps = list;
        cachedLauncherTimeMs = now;
        return list;
    }

    /**
     * 從使用者一句話中解析出 2~4 個「手機上真的有裝的」目標 App ＋ 乾淨商品關鍵字。
     * 若未達 2 個已安裝 App，回傳 null（交給原本單 App 或一般聯網流程處理）。
     */
    public static ComparePlan parse(Context ctx, String userText) {
        if (!isCompareIntent(userText)) return null;

        String lower = userText.toLowerCase(Locale.US);
        PackageManager pm = ctx.getPackageManager();

        // 依在句子中出現的位置排序，確保操作順序符合使用者口吻
        List<int[]> posAndIdx = new ArrayList<>();
        List<TargetApp> found = new ArrayList<>();
        Set<String> seenPkg = new LinkedHashSet<>();

        // 1. 先比對購物／外賣／訂房別名表（僅收入手機真的有裝的 App，0ms 無需掃描全部桌面圖示！）
        Set<String> matchedAliasKeys = new LinkedHashSet<>();
        for (String[] pair : SHOPPING_ALIASES) {
            String alias = pair[0];
            String pkg = pair[1];
            String aliasLow = alias.toLowerCase(Locale.US);
            int idx = lower.indexOf(aliasLow);
            if (idx < 0 || seenPkg.contains(pkg) || matchedAliasKeys.contains(aliasLow)) continue;
            if (pm.getLaunchIntentForPackage(pkg) != null) {
                seenPkg.add(pkg);
                matchedAliasKeys.add(aliasLow);
                posAndIdx.add(new int[]{idx, found.size()});
                found.add(new TargetApp(alias, pkg, alias));
            }
        }

        // 2. 僅在別名表未湊齊 2 個 App 時，才查快取的桌面已安裝 App 清單（避免啟動比價卡頓 2~3 秒！）
        if (found.size() < 2) {
            for (String[] entry : getCachedLauncherApps(ctx)) {
                String label = entry[0];
                String pkg = entry[1];
                if (seenPkg.contains(pkg)) continue;
                int idx = lower.indexOf(label.toLowerCase(Locale.US));
                if (idx >= 0) {
                    seenPkg.add(pkg);
                    posAndIdx.add(new int[]{idx, found.size()});
                    found.add(new TargetApp(label, pkg, label));
                }
            }
        }

        if (found.size() < 2) return null;

        posAndIdx.sort((a, b) -> Integer.compare(a[0], b[0]));
        List<TargetApp> ordered = new ArrayList<>();
        for (int[] pi : posAndIdx) {
            ordered.add(found.get(pi[1]));
            if (ordered.size() >= 4) break;
        }

        // 3. 抽出乾淨商品關鍵字（優先只取第一子句，避開「，找一個最便宜的給我」等尾句污染搜尋框！）
        String firstClause = userText.split("[，,。！？!?\\n]")[0];
        String prod = extractProductFromClause(firstClause, ordered);
        if (prod.isEmpty()) {
            prod = extractProductFromClause(userText, ordered);
        }

        return new ComparePlan(ordered, prod);
    }

    private static String extractProductFromClause(String raw, List<TargetApp> ordered) {
        if (raw == null) return "";
        String prod = raw;
        for (TargetApp ta : ordered) {
            prod = prod.replaceAll("(?i)" + Pattern.quote(ta.matchedAlias), " ");
            prod = prod.replaceAll("(?i)" + Pattern.quote(ta.displayName), " ");
        }
        return prod.replaceAll("(幫我|帮我|請|请|去|在|打開|打开|對比|对比|比較|比较|比價|比价|格價|格价|一下|看看|看下|買|买|查|找|搵|搜|搜尋|搜索|哪個便宜|哪个便宜|哪家便宜|邊間平|邊個平|最便宜|最划算|最平|最低價|最低价|便宜|找一個|找一个|挑一個|挑一个|選一個|选一个|給我|给我|的價格|的价格|價格|价格|價錢|价钱|多少錢|多少钱|的|和|與|与|跟|同|還有|还有|以及|兩個|两个|幾個|几个|哪個|哪个|哪家|app|App|APP|[、，,。！？!?])", " ")
            .replaceAll("\\s+", " ").trim();
    }

    /** 診斷用：若使用者想比價但其中某個 App 未被系統偵測到，回傳明確提示原因（不靜默卡住）。 */
    public static String diagnoseMissingCompareApps(Context ctx, String userText) {
        if (!isCompareIntent(userText) || userText == null) return "";
        String lower = userText.toLowerCase(Locale.US);
        PackageManager pm = ctx.getPackageManager();
        Set<String> missing = new LinkedHashSet<>();
        Set<String> present = new LinkedHashSet<>();
        for (String[] pair : SHOPPING_ALIASES) {
            String alias = pair[0];
            String pkg = pair[1];
            if (!lower.contains(alias.toLowerCase(Locale.US))) continue;
            if (pm.getLaunchIntentForPackage(pkg) != null) {
                present.add(alias);
            } else {
                missing.add(alias);
            }
        }
        missing.removeAll(present);
        if (missing.isEmpty()) return "";
        return "（系統未偵測到已安裝：" + String.join("、", missing)
            + "；若手機其實有裝，請到「系統設定 → 應用程式 → whyllm → 權限 → 讀取已安裝應用列表」改為允許）";
    }

    /** 判斷文字片段是否包含真實價格線索。 */
    public static boolean looksLikePriceItem(String s) {
        if (s == null || s.length() < 4) return false;
        return PRICE_CUE.matcher(s).find();
    }

    /** 清洗並篩選每個 App 的商品價格清單（優先含價格符號的卡片，限制長度防超出上下文）。 */
    public static List<String> selectTopPriceItems(List<String> rawItems, int maxCount) {
        List<String> priced = new ArrayList<>();
        List<String> others = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String item : rawItems) {
            if (item == null) continue;
            String clean = item.replaceAll("\\s+", " ").trim();
            if (clean.length() < 4 || !seen.add(clean)) continue;
            if (clean.length() > 110) clean = clean.substring(0, 110) + "…";
            if (looksLikePriceItem(clean)) priced.add(clean);
            else if (clean.length() >= 8) others.add(clean);
        }
        List<String> out = new ArrayList<>(priced.subList(0, Math.min(maxCount, priced.size())));
        int remain = maxCount - out.size();
        for (int i = 0; i < remain && i < others.size(); i++) {
            out.add(others.get(i));
        }
        return out;
    }

    public static String buildComparisonPrompt(
        ComparePlan plan,
        LinkedHashMap<String, List<String>> appItemsMap,
        String rawUserText
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("使用者原始要求：").append(rawUserText).append("\n");
        if (!plan.productQuery.isEmpty()) {
            sb.append("比價商品：").append(plan.productQuery).append("\n");
        }
        sb.append("\n以下是剛才從各平台真實擷取的商品與價格卡片：\n");
        for (Map.Entry<String, List<String>> e : appItemsMap.entrySet()) {
            sb.append("\n=== 平台：").append(e.getKey()).append(" ===\n");
            List<String> top = selectTopPriceItems(e.getValue(), 16);
            if (top.isEmpty()) {
                sb.append("（未抓到文字價格，請參考附帶畫面或註明該平台無文字資料）\n");
            } else {
                for (int i = 0; i < top.size(); i++) {
                    sb.append(i + 1).append(". ").append(top.get(i)).append("\n");
                }
            }
        }
        sb.append("\n請產出完整的跨平台價格對比報告與最划算推薦。");
        return sb.toString();
    }
}
