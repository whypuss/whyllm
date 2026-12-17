package com.whypuss.whyllm;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 內建知識與生活工具箱（零 API Key、免驗證碼、亞秒級真實檢索）：
 * 1. food_guide      ：美食與探店（Google 美食檢索 + OSM Nominatim 真實餐廳 + 維基飲食文化）
 * 2. geo_lookup      ：地理、座標、國家/城市百科、兩地精確距離（Nominatim + Haversine + Wikipedia）
 * 3. wiki_encyclopedia：歷史事件、朝代人物、科學百科（中文維基百科繁中 API）
 * 4. web_news_weather ：即時新聞與天氣（委派 WebSearchEngine）
 */
public class KnowledgeTools {

    public static final String PREFS_TOOLS = "whyllm_prefs";
    public static final String KEY_TOOL_NEWS = "web_search_enabled";
    public static final String KEY_TOOL_FOOD = "tool_food_enabled";
    public static final String KEY_TOOL_GEO  = "tool_geo_enabled";
    public static final String KEY_TOOL_WIKI = "tool_wiki_enabled";

    public static class ToolHit {
        public final String toolId;
        public final String iconLabel;
        public final String statusHint;
        public final String contextText;
        public final long elapsedMs;

        public ToolHit(String toolId, String iconLabel, String statusHint, String contextText, long elapsedMs) {
            this.toolId = toolId;
            this.iconLabel = iconLabel;
            this.statusHint = statusHint;
            this.contextText = contextText;
            this.elapsedMs = elapsedMs;
        }
    }

    private static final String[] FOOD_KWS = {
        "好吃", "美食", "餐廳", "餐厅", "吃什麼", "吃什么", "必吃", "必食", "推介",
        "小吃", "小食", "宵夜", "夜宵", "早茶", "茶餐廳", "茶餐厅", "拉麵", "拉面",
        "火鍋", "火锅", "咖啡廳", "咖啡厅", "甜品", "探店", "名產", "名产", "手信", "特產", "特产",
        "好玩", "景點", "景点", "旅遊攻略", "旅游攻略"
    };

    private static final String[] GEO_KWS = {
        "多遠", "多远", "距離", "距离", "在哪裡", "在哪里", "在哪", "位於", "位于",
        "首都", "省會", "省会", "面積", "面积", "人口", "經緯度", "经纬度", "座標", "坐标",
        "屬於哪", "属于哪", "哪個國家", "哪个国家", "哪個省", "哪个省", "最高山", "最長河", "最长河",
        "地理", "地形", "氣候", "气候", "時區", "时区", "海拔", "大洲", "海峽", "海峡", "島嶼", "岛屿"
    };

    private static final String[] HISTORY_WIKI_KWS = {
        "歷史", "历史", "朝代", "哪一年", "發生過", "发生过", "什麼時候發生", "什么时候发生", "誰發明", "谁发明",
        "誰是", "谁是", "是什麼意思", "是什么意思", "介紹一下", "介绍一下", "起源", "由來", "由来",
        "典故", "成語", "成语", "人物", "戰爭", "战争", "革命", "條約", "条约", "帝國", "帝国",
        "唐朝", "宋朝", "明朝", "清朝", "漢朝", "汉朝", "秦朝", "三國", "三国", "二戰", "二战", "一戰", "一战",
        "羅馬", "罗马", "希臘", "希腊", "埃及", "文藝復興", "文艺复兴", "工業革命", "工业革命",
        "安史之亂", "安史之乱", "鴉片戰爭", "鸦片战争", "甲午", "辛亥", "冷戰", "冷战",
        "原理", "定義", "定义", "維基", "维基", "百科"
    };

    private static final Pattern YEAR_PATTERN = Pattern.compile("(?:1[0-9]{3}|20[0-2][0-9])\\s*年");
    private static final Pattern DIST_PATTERN = Pattern.compile("([\\u4e00-\\u9fa5A-Za-z]{2,12})(?:到|至|離|离|與|与|和)([\\u4e00-\\u9fa5A-Za-z]{2,12})(?:有)?(?:多遠|多远|距離|距离|幾公里|几公里)");
    private static final Pattern RSS_ITEM = Pattern.compile("<item>(.*?)</item>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern RSS_TITLE = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);

    public static boolean isPhoneControlIntent(String userText) {
        if (userText == null) return false;
        String lower = userText.toLowerCase(Locale.US);
        return MultiAppComparePlanner.isCompareIntent(userText)
            || lower.contains("打開") || lower.contains("打开")
            || lower.contains("下載") || lower.contains("下载")
            || lower.contains("保存圖片") || lower.contains("保存图片")
            || lower.contains("相冊") || lower.contains("相册")
            || lower.contains("threads") || lower.contains("小紅書") || lower.contains("小红书")
            || lower.contains("抖音") || lower.contains("鬧鐘") || lower.contains("闹钟")
            || lower.contains("手電筒") || lower.contains("手电筒");
    }

    /** 0ms 意圖偵測：判斷應優先走哪個內建知識/生活工具（若不需外部知識回傳 null）。 */
    public static String detectAutoTool(Context ctx, String userText) {
        if (userText == null || userText.trim().length() < 2) return null;
        if (isPhoneControlIntent(userText)) return null;

        SharedPreferences prefs = ctx.getSharedPreferences(PREFS_TOOLS, Context.MODE_PRIVATE);
        boolean enNews = prefs.getBoolean(KEY_TOOL_NEWS, true);
        boolean enFood = prefs.getBoolean(KEY_TOOL_FOOD, true);
        boolean enGeo  = prefs.getBoolean(KEY_TOOL_GEO, true);
        boolean enWiki = prefs.getBoolean(KEY_TOOL_WIKI, true);

        String lower = userText.trim().toLowerCase(Locale.US);

        if (enFood) {
            for (String kw : FOOD_KWS) {
                if (lower.contains(kw)) return "food_guide";
            }
        }
        if (enGeo) {
            for (String kw : GEO_KWS) {
                if (lower.contains(kw)) return "geo_lookup";
            }
        }
        if (enNews && WebSearchEngine.needsWebSearch(userText)) {
            return "web_news";
        }
        if (enWiki) {
            if (YEAR_PATTERN.matcher(userText).find()) return "wiki_search";
            for (String kw : HISTORY_WIKI_KWS) {
                if (lower.contains(kw)) return "wiki_search";
            }
        }
        return null;
    }

    public static String getRunningHint(String toolId) {
        if ("food_guide".equals(toolId)) return "🍽️ 正在查詢當地必吃美食與真實餐廳…";
        if ("geo_lookup".equals(toolId)) return "🗺️ 正在查詢地理座標、距離與百科資料…";
        if ("wiki_search".equals(toolId)) return "📚 正在檢索中文維基百科（歷史／百科）…";
        if ("web_news".equals(toolId)) return "🌐 正在即時聯網搜尋最新新聞／資料…";
        return "🔧 正在執行工具查詢…";
    }

    public static ToolHit runTool(String toolId, String queryText) {
        if ("food_guide".equals(toolId)) return runFoodGuide(queryText);
        if ("geo_lookup".equals(toolId)) return runGeoLookup(queryText);
        if ("wiki_search".equals(toolId)) return runWikiSearch(queryText);
        if ("web_news".equals(toolId)) {
            WebSearchEngine.SearchResult sr = WebSearchEngine.searchLive(queryText);
            if (sr != null && sr.itemCount > 0 && !sr.contextText.isEmpty()) {
                return new ToolHit("web_news", "🌐 " + sr.sourceLabel + " " + sr.itemCount + "條",
                    "已抓到 " + sr.itemCount + " 條即時資料", sr.contextText, sr.elapsedMs);
            }
            return null;
        }
        return null;
    }

    /** 1. 美食與探店工具：Google 美食檢索 + OSM Nominatim 真實餐廳 + 維基當地飲食文化 */
    public static ToolHit runFoodGuide(String userText) {
        long t0 = System.nanoTime();
        String place = extractPlaceForFood(userText);
        String searchBase = place.isEmpty() ? userText.trim() : place;
        StringBuilder sb = new StringBuilder();
        int hits = 0;

        // A. 維基當地飲食文化／特色菜
        String wikiFood = fetchWikiSummary(searchBase + "飲食文化");
        if (wikiFood.isEmpty()) wikiFood = fetchWikiSummary(searchBase + "菜");
        if (wikiFood.isEmpty()) wikiFood = fetchWikiSummary(searchBase + "美食");
        if (!wikiFood.isEmpty()) {
            sb.append("【當地特色飲食文化（維基百科）】\n").append(wikiFood).append("\n\n");
            hits++;
        }

        // B. Google 美食攻略推薦（最新 2026 必吃清單）
        List<String> foodNews = fetchGoogleRssTitles(searchBase + " 必吃 美食 推薦", 6);
        if (!foodNews.isEmpty()) {
            sb.append("【最新美食攻略與必吃清單】\n");
            for (int i = 0; i < foodNews.size(); i++) {
                sb.append(i + 1).append(". ").append(foodNews.get(i)).append("\n");
            }
            sb.append("\n");
            hits += foodNews.size();
        }

        // C. OpenStreetMap Nominatim 真實餐廳與地址
        List<String> osmPlaces = fetchNominatimPlaces(searchBase + " 餐廳", 6);
        if (!osmPlaces.isEmpty()) {
            sb.append("【OpenStreetMap 真實餐廳與地點】\n");
            for (String p : osmPlaces) {
                sb.append("- ").append(p).append("\n");
            }
            hits += osmPlaces.size();
        }

        long ms = (System.nanoTime() - t0) / 1_000_000L;
        if (sb.length() == 0) return null;
        return new ToolHit("food_guide", "🍽️ 美食工具 " + hits + "筆", "已查到「" + searchBase + "」美食與餐廳", sb.toString().trim(), ms);
    }

    /** 2. 地理與距離工具：兩地精確直線距離計算 + Nominatim 地理資訊 + 維基百科地理摘要 */
    public static ToolHit runGeoLookup(String userText) {
        long t0 = System.nanoTime();
        StringBuilder sb = new StringBuilder();
        int hits = 0;

        // A. 若問兩地距離（如「香港到東京有多遠」），直接雙點定位＋Haversine 精確計算公里數！
        Matcher dm = DIST_PATTERN.matcher(userText);
        if (dm.find()) {
            String p1 = dm.group(1).trim();
            String p2 = dm.group(2).trim();
            double[] c1 = fetchNominatimCoords(p1);
            double[] c2 = fetchNominatimCoords(p2);
            if (c1 != null && c2 != null) {
                double km = haversineKm(c1[0], c1[1], c2[0], c2[1]);
                double flightHrs = km / 820.0 + 0.5;
                sb.append(String.format(Locale.US,
                    "【精確地理距離計算（OpenStreetMap）】\n- 起點 %s：(%.4f, %.4f)\n- 終點 %s：(%.4f, %.4f)\n- 兩地大圓直線距離：約 %.1f 公里（直飛航程約 %.1f 小時）\n\n",
                    p1, c1[0], c1[1], p2, c2[0], c2[1], km, flightHrs));
                hits += 2;
            }
        }

        // B. 抽取地名查 Nominatim + 維基百科地理摘要
        String subject = cleanGeoSubject(userText);
        if (!subject.isEmpty()) {
            List<String> nom = fetchNominatimPlaces(subject, 2);
            if (!nom.isEmpty()) {
                sb.append("【地理定位資訊（OpenStreetMap）】\n");
                for (String n : nom) sb.append("- ").append(n).append("\n");
                sb.append("\n");
                hits += nom.size();
            }
            String wiki = fetchWikiSummary(subject);
            if (!wiki.isEmpty()) {
                sb.append("【地理百科摘要（維基百科）】\n").append(wiki).append("\n");
                hits++;
            }
        }

        long ms = (System.nanoTime() - t0) / 1_000_000L;
        if (sb.length() == 0) return null;
        return new ToolHit("geo_lookup", "🗺️ 地理工具 " + hits + "筆", "已查到地理與百科資料", sb.toString().trim(), ms);
    }

    /** 3. 歷史與百科工具（中文維基百科繁中 API） */
    public static ToolHit runWikiSearch(String userText) {
        long t0 = System.nanoTime();
        String subject = cleanWikiQuery(userText);
        StringBuilder sb = new StringBuilder();
        int hits = 0;

        try {
            String url = "https://zh.wikipedia.org/w/api.php?action=query&list=search&srsearch="
                + Uri.encode(subject) + "&format=json&utf8=1&srlimit=3";
            String raw = httpGet(url, "zh-Hant,zh-TW;q=0.9", 6500);
            if (raw != null && raw.startsWith("{")) {
                JSONObject obj = new JSONObject(raw);
                JSONArray arr = obj.getJSONObject("query").getJSONArray("search");
                for (int i = 0; i < Math.min(2, arr.length()); i++) {
                    JSONObject item = arr.getJSONObject(i);
                    String title = item.optString("title", "");
                    if (title.isEmpty()) continue;
                    String summary = fetchWikiSummaryExact(title);
                    if (!summary.isEmpty()) {
                        sb.append("【維基百科：").append(title).append("】\n").append(summary).append("\n\n");
                        hits++;
                    } else {
                        String snip = item.optString("snippet", "").replaceAll("<[^>]+>", "");
                        if (!snip.isEmpty()) {
                            sb.append("【").append(title).append("】").append(snip).append("\n\n");
                            hits++;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        long ms = (System.nanoTime() - t0) / 1_000_000L;
        if (sb.length() == 0) return null;
        return new ToolHit("wiki_search", "📚 維基百科 " + hits + "條", "已查到中文維基百科條目", sb.toString().trim(), ms);
    }

    /** 供模型主動呼叫 <tool>...</tool> 時使用的統一入口 */
    public static String executeExplicitTool(String name, String arg) {
        if ("food_guide".equals(name)) {
            ToolHit h = runFoodGuide(arg);
            return h != null ? h.contextText : "查無相關美食資料";
        }
        if ("geo_lookup".equals(name)) {
            ToolHit h = runGeoLookup(arg);
            return h != null ? h.contextText : "查無相關地理資料";
        }
        if ("wiki_search".equals(name)) {
            ToolHit h = runWikiSearch(arg);
            return h != null ? h.contextText : "查無相關百科條目";
        }
        if ("web_news".equals(name)) {
            ToolHit h = runTool("web_news", arg);
            return h != null ? h.contextText : "查無即時新聞資料";
        }
        return null;
    }

    private static String extractPlaceForFood(String text) {
        String s = text.split("[，,。！？!?\\n]")[0];
        s = s.replaceAll("(請問|请问|幫我|帮我|推薦|推荐|推介|查一下|找一下|有什麼|有什么|哪裡|哪里|什麼|什么|地方|好吃|美食|餐廳|餐厅|必吃|必食|小吃|小食|吃什麼|吃什么|名產|名产|手信|特產|特产|好玩|景點|景点|的|嗎|吗|啊|呀|呢)", " ")
            .replaceAll("\\s+", " ").trim();
        return s;
    }

    private static String cleanGeoSubject(String text) {
        String s = text.split("[，,。！？!?\\n]")[0];
        s = s.replaceAll("(請問|请问|幫我|帮我|查一下|在哪裡|在哪里|在哪|位於|位于|首都|省會|省会|面積|面积|人口|經緯度|经纬度|座標|坐标|屬於哪個國家|属于哪个国家|地理|地形|氣候|气候|是多少|是什麼|是什么|有多大|有什麼|有什么|的|嗎|吗|呢)", " ")
            .replaceAll("\\s+", " ").trim();
        return s.isEmpty() ? text.trim() : s;
    }

    private static String cleanWikiQuery(String text) {
        String s = text.split("[，,。！？!?\\n]")[0];
        s = s.replaceAll("(請問|请问|幫我|帮我|查一下|介紹一下|介绍一下|講講|讲讲|解釋一下|解释一下|說說|说说|是什麼意思|是什么意思|是什麼|是什么|誰是|谁是|的歷史|的历史|歷史|历史|的起源|的由來|的由来|維基百科|维基百科|百科|嗎|吗|呢)", " ")
            .replaceAll("\\s+", " ").trim();
        return s.isEmpty() ? text.trim() : s;
    }

    private static String fetchWikiSummary(String query) {
        try {
            String url = "https://zh.wikipedia.org/w/api.php?action=query&list=search&srsearch="
                + Uri.encode(query) + "&format=json&utf8=1&srlimit=1";
            String raw = httpGet(url, "zh-Hant,zh-TW;q=0.9", 5500);
            if (raw == null || !raw.startsWith("{")) return "";
            JSONArray arr = new JSONObject(raw).getJSONObject("query").getJSONArray("search");
            if (arr.length() == 0) return "";
            String title = arr.getJSONObject(0).optString("title", "");
            return title.isEmpty() ? "" : fetchWikiSummaryExact(title);
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String fetchWikiSummaryExact(String title) {
        try {
            String url = "https://zh.wikipedia.org/api/rest_v1/page/summary/" + Uri.encode(title);
            String raw = httpGet(url, "zh-Hant", 5500);
            if (raw == null || !raw.startsWith("{")) return "";
            JSONObject obj = new JSONObject(raw);
            String ext = obj.optString("extract", "").trim();
            if (ext.length() > 420) ext = ext.substring(0, 420) + "…";
            return ext;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static List<String> fetchNominatimPlaces(String query, int limit) {
        List<String> out = new ArrayList<>();
        try {
            String url = "https://nominatim.openstreetmap.org/search?q="
                + Uri.encode(query) + "&format=json&accept-language=zh-TW&limit=" + limit;
            String raw = httpGet(url, "zh-TW,zh-Hant;q=0.9", 5500);
            if (raw == null || !raw.startsWith("[")) return out;
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String name = o.optString("display_name", "").trim();
                String lat = o.optString("lat", "");
                String lon = o.optString("lon", "");
                if (!name.isEmpty()) {
                    if (name.length() > 90) name = name.substring(0, 90) + "…";
                    out.add(name + (!lat.isEmpty() ? String.format(" (%.3f, %.3f)", Double.parseDouble(lat), Double.parseDouble(lon)) : ""));
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static double[] fetchNominatimCoords(String place) {
        try {
            String url = "https://nominatim.openstreetmap.org/search?q="
                + Uri.encode(place) + "&format=json&accept-language=zh-TW&limit=1";
            String raw = httpGet(url, "zh-TW", 5500);
            if (raw == null || !raw.startsWith("[")) return null;
            JSONArray arr = new JSONArray(raw);
            if (arr.length() == 0) return null;
            JSONObject o = arr.getJSONObject(0);
            return new double[]{Double.parseDouble(o.getString("lat")), Double.parseDouble(o.getString("lon"))};
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static double haversineKm(double lat1, double lon1, double lat2, double lon2) {
        double R = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
            + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
            * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return R * 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(1.0 - a));
    }

    private static List<String> fetchGoogleRssTitles(String query, int maxItems) {
        Set<String> dedup = new LinkedHashSet<>();
        String xml = httpGet(
            "https://news.google.com/rss/search?q=" + Uri.encode(query) + "&hl=zh-TW&gl=TW&ceid=TW:zh-Hant",
            "zh-TW,zh-Hant;q=0.9", 6000
        );
        if (xml != null) {
            Matcher m = RSS_ITEM.matcher(xml);
            while (m.find() && dedup.size() < maxItems) {
                Matcher tm = RSS_TITLE.matcher(m.group(1));
                if (tm.find()) {
                    String t = tm.group(1).trim();
                    if (t.startsWith("<![CDATA[") && t.endsWith("]]>")) t = t.substring(9, t.length() - 3);
                    t = t.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replaceAll("\\s+", " ").trim();
                    if (!t.isEmpty()) dedup.add(t);
                }
            }
        }
        return new ArrayList<>(dedup);
    }

    private static String httpGet(String urlStr, String acceptLang, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            String cur = urlStr;
            for (int hops = 0; hops < 4; hops++) {
                URL url = new URL(cur);
                conn = (HttpURLConnection) url.openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(timeoutMs);
                conn.setReadTimeout(timeoutMs);
                conn.setRequestProperty("User-Agent", "whyllm/7.4.0 (Android; https://github.com/whypuss/whyllm)");
                if (acceptLang != null) conn.setRequestProperty("Accept-Language", acceptLang);
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (loc == null || loc.isEmpty()) return null;
                    cur = new URL(url, loc).toString();
                    continue;
                }
                if (code != 200) return null;
                StringBuilder sb = new StringBuilder();
                try (InputStream is = conn.getInputStream();
                     BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    char[] buf = new char[4096];
                    int n;
                    while ((n = br.read(buf)) != -1) {
                        sb.append(buf, 0, n);
                        if (sb.length() > 140_000) break;
                    }
                }
                return sb.toString();
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    public static String todayBanner() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }
}
