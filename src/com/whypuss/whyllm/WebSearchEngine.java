package com.whypuss.whyllm;

import android.net.Uri;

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
 * 輕量級即時聯網搜尋與新聞 RAG 引擎（零 API Key、免驗證碼、百毫秒級回傳）：
 * - 熱門頭條：Google News RSS (HK/TW 繁中) + Bing News RSS 自動備援
 * - 即時主題搜尋：Google News Search RSS + Bing News Search RSS
 * - 即時天氣：wttr.in + 新聞氣象備援
 */
public class WebSearchEngine {

    public static class SearchResult {
        public final String sourceLabel;
        public final int itemCount;
        public final String contextText;
        public final long elapsedMs;

        public SearchResult(String sourceLabel, int itemCount, String contextText, long elapsedMs) {
            this.sourceLabel = sourceLabel;
            this.itemCount = itemCount;
            this.contextText = contextText;
            this.elapsedMs = elapsedMs;
        }
    }

    private static final String[] NEWS_KEYWORDS = {
        "新聞", "新闻", "頭條", "头条", "熱搜", "热搜", "時事", "时事",
        "要聞", "要闻", "熱門話題", "热门话题", "發生什麼", "发生什么",
        "大事", "國際新聞", "国际新闻", "科技新聞", "科技新闻", "財經新聞", "财经新闻"
    };

    private static final String[] LIVE_KEYWORDS = {
        "今天", "今日", "最新", "現在", "现在", "目前", "剛剛", "刚刚", "昨天", "本週", "本周",
        "股價", "股价", "匯率", "汇率", "比特幣", "比特币", "btc", "eth", "金價", "金价", "油價", "油价",
        "天氣", "天气", "氣溫", "气温", "下雨", "比分", "賽程", "赛程", "誰贏", "谁赢",
        "幫我查", "帮我查", "查一下", "搜一下", "上網查", "上网查", "聯網", "联网", "2026"
    };

    private static final Pattern ITEM_PATTERN = Pattern.compile("<item>(.*?)</item>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern TITLE_PATTERN = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern DESC_PATTERN = Pattern.compile("<description>(.*?)</description>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern PUB_PATTERN = Pattern.compile("<pubDate>(.*?)</pubDate>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern SOURCE_PATTERN = Pattern.compile("<source[^>]*>(.*?)</source>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);

    /** 判斷使用者提問是否需要即時聯網檢索（自動避開手機 App 操控與圖片下載指令）。 */
    public static boolean needsWebSearch(String userText) {
        if (userText == null) return false;
        String t = userText.trim();
        if (t.length() < 2) return false;
        String lower = t.toLowerCase(Locale.US);

        // 避開明確的手機 App 操作與找圖下載指令（這些交給手機代理）
        if (lower.contains("打開") || lower.contains("打开") || lower.contains("下載") || lower.contains("下载")
            || lower.contains("保存圖片") || lower.contains("保存图片") || lower.contains("相冊") || lower.contains("相册")
            || lower.contains("threads") || lower.contains("小紅書") || lower.contains("小红书")
            || lower.contains("抖音") || lower.contains("鬧鐘") || lower.contains("闹钟")
            || lower.contains("手電筒") || lower.contains("手电筒")) {
            return false;
        }

        for (String kw : NEWS_KEYWORDS) {
            if (lower.contains(kw)) return true;
        }
        for (String kw : LIVE_KEYWORDS) {
            if (lower.contains(kw)) return true;
        }
        return false;
    }

    public static SearchResult searchLive(String userText) {
        long t0 = System.nanoTime();
        String todayStr = new SimpleDateFormat("yyyy-MM-dd (E) HH:mm", Locale.TRADITIONAL_CHINESE).format(new Date());
        String trimmed = userText != null ? userText.trim() : "";
        String lower = trimmed.toLowerCase(Locale.US);

        // 1. 天氣特化快路徑（wttr.in）
        if (lower.contains("天氣") || lower.contains("天气") || lower.contains("氣溫") || lower.contains("气温")) {
            String city = extractWeatherCity(trimmed);
            String wttr = fetchWeather(city);
            if (wttr != null && !wttr.isEmpty()) {
                long ms = (System.nanoTime() - t0) / 1_000_000L;
                String ctx = "【即時聯網天氣（" + todayStr + "）】\n" + wttr;
                return new SearchResult("即時天氣", 1, ctx, ms);
            }
        }

        // 2. 判斷是「綜合熱門新聞頭條」還是「指定主題即時搜尋」
        boolean isGeneralTopNews = isGeneralHeadlinesQuery(trimmed);
        List<String> lines = new ArrayList<>();
        String sourceLabel = "Google News";

        if (isGeneralTopNews) {
            // 同時嘗試香港與台灣繁中頭條，保留最新不重複的 12 則
            String xmlHk = httpGetText("https://news.google.com/rss?hl=zh-HK&gl=HK&ceid=HK:zh-Hant", 6500);
            String xmlTw = httpGetText("https://news.google.com/rss?hl=zh-TW&gl=TW&ceid=TW:zh-Hant", 6500);
            Set<String> dedup = new LinkedHashSet<>();
            parseRssItems(xmlHk, dedup, 7);
            parseRssItems(xmlTw, dedup, 12);
            lines.addAll(dedup);

            if (lines.isEmpty()) {
                sourceLabel = "Bing News";
                String xmlBing = httpGetText("https://www.bing.com/news/search?q=" + Uri.encode("今日熱門新聞") + "&format=rss", 7500);
                parseRssItems(xmlBing, dedup, 12);
                lines.addAll(dedup);
            }
        } else {
            String query = cleanSearchQuery(trimmed);
            String enc = Uri.encode(query);
            Set<String> dedup = new LinkedHashSet<>();

            String xmlG = httpGetText("https://news.google.com/rss/search?q=" + enc + "&hl=zh-TW&gl=TW&ceid=TW:zh-Hant", 7000);
            parseRssItems(xmlG, dedup, 10);
            if (dedup.size() < 3) {
                String xmlB = httpGetText("https://www.bing.com/news/search?q=" + enc + "&format=rss", 7500);
                parseRssItems(xmlB, dedup, 10);
                if (lines.isEmpty() && !dedup.isEmpty()) sourceLabel = "Google/Bing News";
            }
            lines.addAll(dedup);
        }

        long ms = (System.nanoTime() - t0) / 1_000_000L;
        if (lines.isEmpty()) {
            return new SearchResult("聯網失敗", 0, "", ms);
        }

        StringBuilder sb = new StringBuilder();
        sb.append("【即時聯網檢索結果 · 目前時間：").append(todayStr).append(" · 來源：").append(sourceLabel).append("】\n");
        int idx = 1;
        for (String line : lines) {
            sb.append(idx++).append(". ").append(line).append("\n");
            if (sb.length() > 1800) break;
        }
        return new SearchResult(sourceLabel, lines.size(), sb.toString().trim(), ms);
    }

    private static boolean isGeneralHeadlinesQuery(String text) {
        String stripped = text
            .replaceAll("(幫我|帮我|請問|请问|看看|查一下|搜一下|總結|总结|整理|今天|今日|最新|現在|现在|熱門|热门|頭條|头条|新聞|新闻|要聞|要闻|熱搜|热搜|時事|时事|有什麼|有什么|發生什麼事|发生什么事|大事|[？?！!，,。\\s])", "");
        return stripped.isEmpty();
    }

    private static String cleanSearchQuery(String text) {
        String q = text
            .replaceAll("(幫我查一下|帮我查一下|幫我查|帮我查|查一下|搜一下|上網查|上网查|請問|请问|幫我|帮我|聯網|联网|告訴我|告诉我)", " ")
            .replaceAll("[？?！!。]", " ")
            .replaceAll("\\s+", " ").trim();
        return q.isEmpty() ? text : q;
    }

    private static String extractWeatherCity(String text) {
        String c = text
            .replaceAll("(今天|今日|明天|現在|现在|目前|天氣|天气|氣溫|气温|怎麼樣|怎么样|如何|會不會下雨|会不会下雨|幫我查|帮我查|查一下|請問|请问|的|[？?！!，,。\\s])", "");
        return c.isEmpty() ? "Hong+Kong" : c;
    }

    private static String fetchWeather(String city) {
        try {
            String url = "https://wttr.in/" + Uri.encode(city) + "?format=%l:+%C+%t+(體感+%f)+濕度%h+風速%w&lang=zh-tw";
            String res = httpGetText(url, 5000);
            if (res != null) {
                res = res.trim();
                if (!res.isEmpty() && !res.toLowerCase().contains("unknown location") && !res.startsWith("<")) {
                    return res;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static void parseRssItems(String xml, Set<String> out, int maxTotal) {
        if (xml == null || xml.isEmpty()) return;
        Matcher m = ITEM_PATTERN.matcher(xml);
        while (m.find() && out.size() < maxTotal) {
            String item = m.group(1);
            String title = extractTag(TITLE_PATTERN, item);
            if (title.isEmpty()) continue;
            String source = extractTag(SOURCE_PATTERN, item);
            String pub = extractTag(PUB_PATTERN, item);
            String desc = extractTag(DESC_PATTERN, item);
            // 去除 HTML 標籤（Google News description 常是 <a>...）
            desc = desc.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();

            StringBuilder entry = new StringBuilder(title);
            if (!source.isEmpty() && !title.contains(source)) {
                entry.append(" [").append(source).append("]");
            }
            if (!desc.isEmpty() && !desc.contains(title) && desc.length() > 12) {
                if (desc.length() > 70) desc = desc.substring(0, 70) + "…";
                entry.append(" — ").append(desc);
            }
            if (!pub.isEmpty()) {
                // 精簡日期：保留像 "17 Dec 2026 04:23"
                String shortPub = pub.replaceFirst("^[A-Za-z]{3},\\s*", "").replaceFirst(":\\d\\d\\s*GMT.*$", "");
                if (!shortPub.isEmpty()) entry.append(" (").append(shortPub).append(")");
            }
            out.add(entry.toString());
        }
    }

    private static String extractTag(Pattern p, String src) {
        Matcher m = p.matcher(src);
        if (!m.find()) return "";
        String raw = m.group(1);
        if (raw == null) return "";
        raw = raw.trim();
        if (raw.startsWith("<![CDATA[") && raw.endsWith("]]>")) {
            raw = raw.substring(9, raw.length() - 3);
        }
        return unescapeHtml(raw).replaceAll("\\s+", " ").trim();
    }

    private static String unescapeHtml(String s) {
        return s.replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ");
    }

    private static String httpGetText(String urlStr, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            String cur = urlStr;
            for (int hops = 0; hops < 4; hops++) {
                URL url = new URL(cur);
                conn = (HttpURLConnection) url.openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(timeoutMs);
                conn.setReadTimeout(timeoutMs);
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36");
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
                        if (sb.length() > 160_000) break;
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
}
