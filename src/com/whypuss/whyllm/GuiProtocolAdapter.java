package com.whypuss.whyllm;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 原廠 GUI Agent 協議自動適配器：
 * - 自動辨識 豆包 UI-TARS（1.0 / 1.5 / 2B / 7B）、阿里通義 MAI-UI（2B / 8B）與通用模型（Gemma 4 / Qwen3.5）
 * - 使用各模型訓練時的 100% 原廠系統提示詞與動作格式，並統一轉譯為 whyllm 執行器指令
 */
public class GuiProtocolAdapter {

    public enum Protocol {
        WHYLLM_DEFAULT,
        UI_TARS,
        MAI_UI
    }

    public static class ParsedDecision {
        public final String thought;
        public final String action; // 統一標準格式：tap(x,y) / long_press(x,y) / scroll(...) / ...

        public ParsedDecision(String thought, String action) {
            this.thought = thought != null ? thought.trim() : "";
            this.action = action != null ? action.trim() : null;
        }
    }

    private static final Pattern POINT_TAG = Pattern.compile("<point>\\s*(\\d+)\\s+(\\d+)\\s*</point>");
    private static final Pattern BOX_PAIR = Pattern.compile("\\(\\s*(\\d+)\\s*,\\s*(\\d+)");
    private static final Pattern SINGLE_QUOTED = Pattern.compile("['\"]([^'\"]*)['\"]");

    public static Protocol detectProtocol(String modelFileName) {
        if (modelFileName == null) return Protocol.WHYLLM_DEFAULT;
        String lower = modelFileName.toLowerCase(Locale.US);
        if (lower.contains("ui-tars") || lower.contains("uitars")) {
            return Protocol.UI_TARS;
        }
        if (lower.contains("mai-ui") || lower.contains("mai_ui")) {
            return Protocol.MAI_UI;
        }
        return Protocol.WHYLLM_DEFAULT;
    }

    public static String getProtocolBadge(Protocol p) {
        if (p == Protocol.UI_TARS) return "豆包 UI-TARS 協議";
        if (p == Protocol.MAI_UI) return "通義 MAI-UI 協議";
        return "whyllm 標準協議";
    }

    /** 取得對應模型的原廠訓練系統提示詞。 */
    public static String buildSystemPrompt(Protocol protocol, String userInstruction) {
        if (protocol == Protocol.UI_TARS) {
            return "You are a GUI agent. You are given a task and your action history, with screenshots. You need to perform the next action to complete the task.\n\n"
                + "## Output Format\n"
                + "Thought: ...\n"
                + "Action: ...\n\n"
                + "## Action Space\n"
                + "click(point='<point>x1 y1</point>')\n"
                + "long_press(point='<point>x1 y1</point>')\n"
                + "type(content='')\n"
                + "scroll(point='<point>x1 y1</point>', direction='down or up or right or left')\n"
                + "open_app(app_name='')\n"
                + "press_home()\n"
                + "press_back()\n"
                + "finished(content='xxx')\n\n"
                + "## Note\n"
                + "- Use Traditional Chinese in `Thought` part.\n"
                + "- Write a short plan and summarize your next action in one sentence in `Thought` part.\n"
                + "- Coordinates are normalized 0 to 1000.\n\n"
                + "## User Instruction\n"
                + (userInstruction != null ? userInstruction : "");
        }
        if (protocol == Protocol.MAI_UI) {
            return "You are a GUI agent. You are given a task and your action history, with screenshots. You need to perform the next action to complete the task.\n\n"
                + "## Output Format\n"
                + "Return the thinking process in <thinking> </thinking> tags, and a json object within <tool_call></tool_call> XML tags:\n"
                + "<thinking>\n...\n</thinking>\n"
                + "<tool_call>\n{\"name\": \"mobile_use\", \"arguments\": <args-json-object>}\n</tool_call>\n\n"
                + "## Action Space\n"
                + "{\"action\": \"click\", \"coordinate\": [x, y]}\n"
                + "{\"action\": \"long_press\", \"coordinate\": [x, y]}\n"
                + "{\"action\": \"type\", \"text\": \"\"}\n"
                + "{\"action\": \"swipe\", \"direction\": \"up or down or left or right\", \"coordinate\": [x, y]}\n"
                + "{\"action\": \"open\", \"text\": \"app_name\"}\n"
                + "{\"action\": \"system_button\", \"button\": \"back or home\"}\n"
                + "{\"action\": \"wait\"}\n"
                + "{\"action\": \"terminate\", \"status\": \"success\"}\n"
                + "{\"action\": \"answer\", \"text\": \"xxx\"}\n\n"
                + "## Note\n"
                + "- Write a concise plan in Traditional Chinese in <thinking></thinking>.\n"
                + "- Coordinates are normalized 0 to 999.\n"
                + "- Follow the Action Space strictly.";
        }
        return VlmNativeEngine.VISUAL_AGENT_SYSTEM_PROMPT;
    }

    /** 解析模型輸出，將 UI-TARS / MAI-UI 原廠動作語法轉成 whyllm 統一執行指令。 */
    public static ParsedDecision parseOutput(Protocol protocol, String rawOut, int imgW, int imgH, boolean isUiTars15) {
        if (rawOut == null || rawOut.trim().isEmpty()) {
            return new ParsedDecision("", null);
        }
        String trimmed = rawOut.trim();

        // 1. 優先試 MAI-UI 格式（<thinking> + <tool_call>{...}</tool_call>）
        if (protocol == Protocol.MAI_UI || trimmed.contains("<tool_call>")) {
            ParsedDecision mai = parseMaiUi(trimmed);
            if (mai != null && mai.action != null) return mai;
        }

        // 2. 試豆包 UI-TARS 格式（Thought: ... / Action: ...）
        if (protocol == Protocol.UI_TARS || trimmed.contains("Action:") || trimmed.contains("start_box") || trimmed.contains("<point>")) {
            ParsedDecision tars = parseUiTars(trimmed, imgW, imgH, isUiTars15);
            if (tars != null && tars.action != null) return tars;
        }

        // 3. 退回 whyllm 標準格式（<thought> + <action>）
        String th = extractXmlTag(trimmed, "thought");
        if (th == null) th = extractXmlTag(trimmed, "thinking");
        String act = extractXmlTag(trimmed, "action");
        return new ParsedDecision(th, act);
    }

    private static ParsedDecision parseUiTars(String text, int imgW, int imgH, boolean isUiTars15) {
        String thought = "";
        String actionLine = null;

        int tIdx = text.indexOf("Thought:");
        int aIdx = text.indexOf("Action:");
        if (tIdx >= 0) {
            int end = (aIdx > tIdx) ? aIdx : text.length();
            thought = text.substring(tIdx + 8, end).trim();
        }
        if (aIdx >= 0) {
            actionLine = text.substring(aIdx + 7).trim();
            int nl = actionLine.indexOf('\n');
            if (nl > 0) actionLine = actionLine.substring(0, nl).trim();
        } else {
            // 某些模型會直接吐 click(...) 不帶 Action:
            for (String line : text.split("\n")) {
                String l = line.trim();
                if (l.startsWith("click(") || l.startsWith("long_press(") || l.startsWith("scroll(")
                    || l.startsWith("type(") || l.startsWith("open_app(") || l.startsWith("press_back")
                    || l.startsWith("press_home") || l.startsWith("finished(")) {
                    actionLine = l;
                    break;
                }
            }
        }
        if (actionLine == null || actionLine.isEmpty()) return null;

        String low = actionLine.toLowerCase(Locale.US);
        if (low.startsWith("click(") || low.startsWith("left_double(") || low.startsWith("tap(")) {
            int[] xy = extractUiTarsPoint(actionLine, imgW, imgH, isUiTars15);
            if (xy != null) return new ParsedDecision(thought, "tap(" + xy[0] + ", " + xy[1] + ")");
        } else if (low.startsWith("long_press(")) {
            int[] xy = extractUiTarsPoint(actionLine, imgW, imgH, isUiTars15);
            if (xy != null) return new ParsedDecision(thought, "long_press(" + xy[0] + ", " + xy[1] + ")");
        } else if (low.startsWith("scroll(")) {
            String dir = "down";
            if (low.contains("up")) dir = "up";
            else if (low.contains("left")) dir = "left";
            else if (low.contains("right")) dir = "right";
            return new ParsedDecision(thought, "scroll(\"" + dir + "\", 1)");
        } else if (low.startsWith("type(")) {
            String content = extractNamedArg(actionLine, "content");
            if (content == null) content = extractFirstQuoted(actionLine);
            if (content != null) {
                content = content.replace("\\n", "").replace("\"", "");
                return new ParsedDecision(thought, "input_text(500, 120, \"" + content + "\")");
            }
        } else if (low.startsWith("open_app(")) {
            String app = extractNamedArg(actionLine, "app_name");
            if (app == null) app = extractFirstQuoted(actionLine);
            if (app != null && !app.isEmpty()) {
                return new ParsedDecision(thought, "open_app(\"" + app.replace("\"", "") + "\")");
            }
        } else if (low.startsWith("press_back")) {
            return new ParsedDecision(thought, "back()");
        } else if (low.startsWith("press_home")) {
            return new ParsedDecision(thought, "home()");
        } else if (low.startsWith("finished(")) {
            String msg = extractNamedArg(actionLine, "content");
            if (msg == null) msg = extractFirstQuoted(actionLine);
            return new ParsedDecision(thought, "done(\"" + (msg != null ? msg.replace("\"", "") : "已完成") + "\")");
        }
        return null;
    }

    private static int[] extractUiTarsPoint(String actionLine, int imgW, int imgH, boolean isUiTars15) {
        int rawX = -1, rawY = -1;
        Matcher pm = POINT_TAG.matcher(actionLine);
        if (pm.find()) {
            rawX = Integer.parseInt(pm.group(1));
            rawY = Integer.parseInt(pm.group(2));
        } else {
            Matcher bm = BOX_PAIR.matcher(actionLine);
            if (bm.find()) {
                rawX = Integer.parseInt(bm.group(1));
                rawY = Integer.parseInt(bm.group(2));
            }
        }
        if (rawX < 0 || rawY < 0) return null;

        // UI-TARS-1.5 在部分情況輸出相對於輸入截圖尺寸的像素座標（<= imgW, <= imgH）；若判斷是像素座標則歸一化至 0~1000
        if (isUiTars15 && imgW > 0 && imgH > 0 && rawX <= imgW && rawY <= imgH && imgW <= 450) {
            int nx = Math.max(0, Math.min(1000, Math.round(rawX * 1000f / imgW)));
            int ny = Math.max(0, Math.min(1000, Math.round(rawY * 1000f / imgH)));
            return new int[]{nx, ny};
        }
        return new int[]{Math.max(0, Math.min(1000, rawX)), Math.max(0, Math.min(1000, rawY))};
    }

    private static ParsedDecision parseMaiUi(String text) {
        String thought = extractXmlTag(text, "thinking");
        if (thought == null) thought = extractXmlTag(text, "thought");
        String toolCall = extractXmlTag(text, "tool_call");
        if (toolCall == null || toolCall.isEmpty()) return null;

        try {
            JSONObject obj = new JSONObject(toolCall);
            JSONObject args = obj.optJSONObject("arguments");
            if (args == null) args = obj;
            String act = args.optString("action", "").toLowerCase(Locale.US);
            JSONArray coord = args.optJSONArray("coordinate");

            if ("click".equals(act) && coord != null && coord.length() >= 2) {
                int x = clamp1000(coord.optInt(0, 500));
                int y = clamp1000(coord.optInt(1, 500));
                return new ParsedDecision(thought, "tap(" + x + ", " + y + ")");
            } else if ("long_press".equals(act) && coord != null && coord.length() >= 2) {
                int x = clamp1000(coord.optInt(0, 500));
                int y = clamp1000(coord.optInt(1, 500));
                return new ParsedDecision(thought, "long_press(" + x + ", " + y + ")");
            } else if ("swipe".equals(act)) {
                String dir = args.optString("direction", "down").toLowerCase(Locale.US);
                return new ParsedDecision(thought, "scroll(\"" + dir + "\", 1)");
            } else if ("type".equals(act)) {
                String txt = args.optString("text", "").replace("\"", "");
                return new ParsedDecision(thought, "input_text(500, 120, \"" + txt + "\")");
            } else if ("open".equals(act)) {
                String app = args.optString("text", "").replace("\"", "");
                return new ParsedDecision(thought, "open_app(\"" + app + "\")");
            } else if ("system_button".equals(act)) {
                String btn = args.optString("button", "back").toLowerCase(Locale.US);
                return new ParsedDecision(thought, "home".equals(btn) ? "home()" : "back()");
            } else if ("terminate".equals(act)) {
                String st = args.optString("status", "success");
                return new ParsedDecision(thought, "done(\"" + ("success".equals(st) ? "已完成" : "任務結束") + "\")");
            } else if ("answer".equals(act)) {
                String ans = args.optString("text", "已完成").replace("\"", "");
                return new ParsedDecision(thought, "done(\"" + ans + "\")");
            } else if ("wait".equals(act)) {
                return new ParsedDecision(thought, "scroll(\"down\", 1)");
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static int clamp1000(int v) {
        return Math.max(0, Math.min(1000, v));
    }

    private static String extractNamedArg(String line, String key) {
        Pattern p = Pattern.compile(key + "\\s*=\\s*['\"]([^'\"]*)['\"]");
        Matcher m = p.matcher(line);
        return m.find() ? m.group(1) : null;
    }

    private static String extractFirstQuoted(String line) {
        Matcher m = SINGLE_QUOTED.matcher(line);
        return m.find() ? m.group(1) : null;
    }

    private static String extractXmlTag(String text, String tag) {
        String open = "<" + tag + ">";
        String close = "</" + tag + ">";
        int s = text.indexOf(open);
        int e = text.indexOf(close);
        if (s >= 0 && e > s) {
            return text.substring(s + open.length(), e).trim();
        }
        return null;
    }
}
