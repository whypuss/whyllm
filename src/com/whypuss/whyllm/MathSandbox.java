package com.whypuss.whyllm;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.List;

/**
 * 確定性數學／代數 CAS 引擎（零幻覺、0 延遲、跨平台統一規格）：
 *   1. 統一輸入正規化：×→*、÷→/、（→(、）→)、²→^2、³→^3、π→pi、√→sqrt、°→deg
 *   2. 嚴格消除歧義：% 專為後綴百分比（*0.01），取餘一律用 mod（歐幾里得正餘數，與 Python 對齊）
 *   3. 精確大數：階乘 n!、組合 C(n,k)、排列 P(n,k) 全部使用 BigInteger（20! 零精度遺失）
 *   4. AST 支援巢狀絕對值 |3 - |1 - 5||、隱式乘法 2(3+4) / 2pi、科學函數 sin/cos/tan/ln/log/log2/exp/cbrt
 *   5. 確定性代數求解器：自動解任意一元一次（含括號如 3(x-2)=15、2(x+3)=5x-1）、一元二次、二元一次聯立方程
 */
public class MathSandbox {

    public static class CasResult {
        public final String normalizedExpr;
        public final String answer;
        public final boolean isEquation;

        public CasResult(String normalizedExpr, String answer, boolean isEquation) {
            this.normalizedExpr = normalizedExpr;
            this.answer = answer;
            this.isEquation = isEquation;
        }
    }

    /** 判斷使用者輸入是否屬於純數學算式或標準代數方程（不含中文自然語言）。 */
    public static boolean isPureMathInput(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 200) return false;
        // 含中文漢字一律視為自然語言應用題，交給 LLM
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return false;
        }
        // 必須至少包含一個數字、常數 π/pi，或數學函數呼叫（如 cos(pi)）
        boolean hasMathAtom = s.contains("pi") || s.contains("π")
            || s.contains("sin(") || s.contains("cos(") || s.contains("tan(")
            || s.contains("ln(") || s.contains("log(") || s.contains("exp(") || s.contains("sqrt(");
        if (!hasMathAtom) {
            for (int i = 0; i < s.length(); i++) {
                if (Character.isDigit(s.charAt(i))) {
                    hasMathAtom = true;
                    break;
                }
            }
        }
        return hasMathAtom;
    }

    /** 統一對外入口：自動路由純算式、一元方程、二元聯立方程；無法解析回傳 null。 */
    public static CasResult trySolve(String raw) {
        if (!isPureMathInput(raw)) return null;
        String norm = normalize(raw);
        if (norm.isEmpty()) return null;

        // 1. 二元一次聯立方程（含 ; 或換行，且含兩個 '='）
        if ((norm.contains(";") || norm.contains("\n")) && norm.contains("=")) {
            String[] eqs = norm.split("[;\\n]+");
            if (eqs.length == 2 && eqs[0].contains("=") && eqs[1].contains("=")) {
                String sol = solveLinear2Var(eqs[0].trim(), eqs[1].trim());
                if (sol != null) return new CasResult(norm, sol, true);
            }
        }

        // 2. 單一方程（含 '=' 且不含 '=='）
        if (norm.contains("=") && !norm.contains("==")) {
            String[] sides = norm.split("=");
            if (sides.length == 2 && !sides[0].trim().isEmpty() && !sides[1].trim().isEmpty()) {
                String sol = solveSingleEquation(sides[0].trim(), sides[1].trim());
                if (sol != null) return new CasResult(norm, sol, true);
            }
            return null;
        }

        // 3. 純數算式
        String val = evalCalc(norm);
        if (val != null) {
            return new CasResult(norm, val, false);
        }
        return null;
    }

    /** 無損正規化手機與鍵盤常見符號。 */
    public static String normalize(String raw) {
        if (raw == null) return "";
        String s = raw.trim()
            .replace("×", "*")
            .replace("·", "*")
            .replace("÷", "/")
            .replace("−", "-")
            .replace("–", "-")
            .replace("（", "(")
            .replace("）", ")")
            .replace("[", "(")
            .replace("]", ")")
            .replace("；", ";")
            .replace("，", ",")
            .replace("％", "%")
            .replace("＝", "=")
            .replace("**", "^")
            .replace("²", "^2")
            .replace("³", "^3")
            .replace("π", "pi")
            .replace("°", "*(pi/180)");

        // 將 √144 或 √(x+1) 轉為 sqrt(...)
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '√') {
                sb.append("sqrt");
                int j = i + 1;
                while (j < s.length() && Character.isWhitespace(s.charAt(j))) j++;
                if (j < s.length() && s.charAt(j) == '(') {
                    // 已經有括號，直接交給後續
                } else {
                    int start = j;
                    while (j < s.length() && (Character.isDigit(s.charAt(j)) || s.charAt(j) == '.')) j++;
                    if (j > start) {
                        sb.append('(').append(s, start, j).append(')');
                        i = j - 1;
                    }
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    /** 向下相容：執行純數算式（供 5M 模型 <calc> 與 CAS 共用）。 */
    public static String evalCalc(String expr) {
        if (expr == null) return null;
        String s = normalize(expr);
        if (s.isEmpty() || s.length() > 200) return null;
        try {
            Parser p = new Parser(s, null, 0.0, null, 0.0);
            Object val = p.parseTop();
            p.skipWs();
            if (p.pos != s.length()) return null;
            if (val instanceof String) return (String) val;
            if (val instanceof BigInteger) return val.toString();
            double d = ((Number) val).doubleValue();
            if (!Double.isFinite(d)) return null;
            return fmtNum(d);
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== 確定性代數方程求解（多項式差值取樣，支援任意括號展開） ====================

    private static String solveSingleEquation(String lhs, String rhs) {
        String var = findSingleVariable(lhs + " " + rhs);
        if (var == null) return null;
        String diffExpr = "(" + lhs + ")-(" + rhs + ")";
        try {
            // 對 f(v) = lhs - rhs 取 5 個點驗證是否為最高 2 次多項式：f(v) = a*v^2 + b*v + c
            double f0 = evalWithVar(diffExpr, var, 0.0);
            double f1 = evalWithVar(diffExpr, var, 1.0);
            double fm1 = evalWithVar(diffExpr, var, -1.0);
            double f2 = evalWithVar(diffExpr, var, 2.0);
            double f3 = evalWithVar(diffExpr, var, 3.0);

            double c = f0;
            double a = (f1 + fm1 - 2.0 * f0) / 2.0;
            double b = (f1 - fm1) / 2.0;

            // 驗證 f(2) 與 f(3) 是否完全符合二次/一次多項式模型
            double pred2 = a * 4.0 + b * 2.0 + c;
            double pred3 = a * 9.0 + b * 3.0 + c;
            if (Math.abs(f2 - pred2) > 1e-6 || Math.abs(f3 - pred3) > 1e-6) {
                return null;
            }

            if (Math.abs(a) < 1e-9) {
                // 一元一次 b*v + c = 0
                if (Math.abs(b) < 1e-9) {
                    return Math.abs(c) < 1e-9 ? "無限多解" : "無解";
                }
                return var + " = " + fmtNum(-c / b);
            } else {
                // 一元二次 a*v^2 + b*v + c = 0
                String roots = quad(a, b, c);
                return var + " = " + roots;
            }
        } catch (Exception e) {
            return null;
        }
    }

    private static String solveLinear2Var(String eq1, String eq2) {
        String[] s1 = eq1.split("=");
        String[] s2 = eq2.split("=");
        if (s1.length != 2 || s2.length != 2) return null;
        String d1 = "(" + s1[0].trim() + ")-(" + s1[1].trim() + ")";
        String d2 = "(" + s2[0].trim() + ")-(" + s2[1].trim() + ")";
        try {
            // d1(x,y) = a1*x + b1*y + k1 = 0 => a1*x + b1*y = -k1
            double k1 = evalWith2Vars(d1, "x", 0, "y", 0);
            double a1 = evalWith2Vars(d1, "x", 1, "y", 0) - k1;
            double b1 = evalWith2Vars(d1, "x", 0, "y", 1) - k1;
            double check1 = evalWith2Vars(d1, "x", 2, "y", 3) - (a1 * 2 + b1 * 3 + k1);
            if (Math.abs(check1) > 1e-6) return null;

            double k2 = evalWith2Vars(d2, "x", 0, "y", 0);
            double a2 = evalWith2Vars(d2, "x", 1, "y", 0) - k2;
            double b2 = evalWith2Vars(d2, "x", 0, "y", 1) - k2;
            double check2 = evalWith2Vars(d2, "x", 2, "y", 3) - (a2 * 2 + b2 * 3 + k2);
            if (Math.abs(check2) > 1e-6) return null;

            return lin2(a1, b1, -k1, a2, b2, -k2);
        } catch (Exception e) {
            return null;
        }
    }

    private static double evalWithVar(String expr, String var, double val) {
        Parser p = new Parser(expr, var, val, null, 0.0);
        Object out = p.parseTop();
        p.skipWs();
        if (p.pos != expr.length() || !(out instanceof Number)) throw new IllegalArgumentException("bad expr");
        double d = ((Number) out).doubleValue();
        if (!Double.isFinite(d)) throw new IllegalArgumentException("non-finite");
        return d;
    }

    private static double evalWith2Vars(String expr, String v1, double val1, String v2, double val2) {
        Parser p = new Parser(expr, v1, val1, v2, val2);
        Object out = p.parseTop();
        p.skipWs();
        if (p.pos != expr.length() || !(out instanceof Number)) throw new IllegalArgumentException("bad expr");
        double d = ((Number) out).doubleValue();
        if (!Double.isFinite(d)) throw new IllegalArgumentException("non-finite");
        return d;
    }

    private static String findSingleVariable(String expr) {
        String found = null;
        int i = 0;
        while (i < expr.length()) {
            if (Character.isLetter(expr.charAt(i))) {
                int start = i;
                while (i < expr.length() && (Character.isLetterOrDigit(expr.charAt(i)) || expr.charAt(i) == '_')) i++;
                String tok = expr.substring(start, i);
                if (isReservedWord(tok)) continue;
                if (tok.length() == 1) {
                    if (found == null) found = tok;
                    else if (!found.equals(tok)) return null; // 多於一個未知數
                }
            } else {
                i++;
            }
        }
        return found;
    }

    private static boolean isReservedWord(String tok) {
        switch (tok) {
            case "sqrt": case "cbrt": case "abs": case "pow": case "round":
            case "floor": case "ceil": case "min": case "max": case "gcd":
            case "lcm": case "quad": case "lin2": case "fact": case "comb":
            case "perm": case "C": case "P": case "sin": case "cos": case "tan":
            case "asin": case "acos": case "atan": case "ln": case "log":
            case "log2": case "exp": case "pi": case "e": case "mod": case "deg":
                return true;
            default:
                return false;
        }
    }

    // ==================== 數值格式化與精確大數函數 ====================

    public static String fmtNum(double val) {
        if (Math.abs(val) < 1e-12) return "0";
        long r = Math.round(val);
        if (Math.abs(val) < 9e15 && Math.abs(val - r) < 1e-9) {
            return Long.toString(r);
        }
        BigDecimal bd = BigDecimal.valueOf(val).round(new MathContext(10));
        String s = bd.stripTrailingZeros().toPlainString();
        return "-0".equals(s) ? "0" : s;
    }

    private static BigInteger factorialBig(int n) {
        if (n < 0 || n > 100) throw new IllegalArgumentException("factorial out of range");
        BigInteger res = BigInteger.ONE;
        for (int i = 2; i <= n; i++) res = res.multiply(BigInteger.valueOf(i));
        return res;
    }

    private static BigInteger combBig(int n, int k) {
        if (n < 0 || k < 0 || k > n || n > 100) throw new IllegalArgumentException("comb out of range");
        if (k > n - k) k = n - k;
        BigInteger res = BigInteger.ONE;
        for (int i = 1; i <= k; i++) {
            res = res.multiply(BigInteger.valueOf(n - k + i)).divide(BigInteger.valueOf(i));
        }
        return res;
    }

    private static BigInteger permBig(int n, int k) {
        if (n < 0 || k < 0 || k > n || n > 100) throw new IllegalArgumentException("perm out of range");
        BigInteger res = BigInteger.ONE;
        for (int i = 0; i < k; i++) res = res.multiply(BigInteger.valueOf(n - i));
        return res;
    }

    private static String quad(double a, double b, double c) {
        if (Math.abs(a) < 1e-12) {
            if (Math.abs(b) < 1e-12) throw new IllegalArgumentException("degenerate");
            return fmtNum(-c / b);
        }
        double disc = b * b - 4.0 * a * c;
        if (disc < -1e-9) return "無實數解";
        disc = Math.max(0.0, disc);
        double sq = Math.sqrt(disc);
        double r1 = (-b - sq) / (2.0 * a);
        double r2 = (-b + sq) / (2.0 * a);
        if (Math.abs(r1 - r2) < 1e-9) return fmtNum(r1);
        double lo = Math.min(r1, r2);
        double hi = Math.max(r1, r2);
        return fmtNum(lo) + ", " + fmtNum(hi);
    }

    private static String lin2(double a1, double b1, double c1, double a2, double b2, double c2) {
        double det = a1 * b2 - a2 * b1;
        if (Math.abs(det) < 1e-12) return "無唯一解";
        double x = (c1 * b2 - c2 * b1) / det;
        double y = (a1 * c2 - a2 * c1) / det;
        return "x=" + fmtNum(x) + ", y=" + fmtNum(y);
    }

    private static long gcd(long a, long b) {
        a = Math.abs(a);
        b = Math.abs(b);
        while (b != 0) {
            long t = a % b;
            a = b;
            b = t;
        }
        return a;
    }

    /** 與 Python 一致的歐幾里得正餘數（-7 mod 3 = 2）。 */
    private static double floorMod(double a, double b) {
        if (Math.abs(b) < 1e-12) throw new IllegalArgumentException("mod by zero");
        return a - Math.floor(a / b) * b;
    }

    // ==================== 遞迴下降 AST 解析器 ====================

    private static final class Parser {
        final String s;
        final String var1, var2;
        final double val1, val2;
        int pos = 0;

        Parser(String s, String var1, double val1, String var2, double val2) {
            this.s = s;
            this.var1 = var1;
            this.val1 = val1;
            this.var2 = var2;
            this.val2 = val2;
        }

        void skipWs() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++;
        }

        boolean eat(char ch) {
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ch) {
                pos++;
                return true;
            }
            return false;
        }

        boolean eatWord(String w) {
            skipWs();
            int len = w.length();
            if (pos + len <= s.length() && s.regionMatches(pos, w, 0, len)) {
                if (pos + len == s.length() || !Character.isLetterOrDigit(s.charAt(pos + len))) {
                    pos += len;
                    return true;
                }
            }
            return false;
        }

        boolean peekStartsImplicitMul() {
            skipWs();
            if (pos >= s.length()) return false;
            char c = s.charAt(pos);
            if (c == '(') return true;
            if (Character.isLetter(c)) {
                // 不要把 "mod" 當隱式乘法
                if (pos + 3 <= s.length() && s.regionMatches(pos, "mod", 0, 3)
                    && (pos + 3 == s.length() || !Character.isLetterOrDigit(s.charAt(pos + 3)))) {
                    return false;
                }
                return true;
            }
            return false;
        }

        Object parseTop() {
            skipWs();
            int save = pos;
            if (pos < s.length() && Character.isLetter(s.charAt(pos))) {
                String id = readIdent();
                if (("quad".equals(id) || "lin2".equals(id)) && eat('(')) {
                    List<Double> args = readArgList();
                    if ("quad".equals(id) && args.size() == 3) {
                        return quad(args.get(0), args.get(1), args.get(2));
                    }
                    if ("lin2".equals(id) && args.size() == 6) {
                        return lin2(args.get(0), args.get(1), args.get(2), args.get(3), args.get(4), args.get(5));
                    }
                    throw new IllegalArgumentException("bad args");
                }
                // 單純大數階乘 / 組合 / 排列（直接回傳 BigInteger 保持 100% 精確）
                if (("fact".equals(id) || "comb".equals(id) || "C".equals(id) || "perm".equals(id) || "P".equals(id)) && eat('(')) {
                    List<Double> args = readArgList();
                    skipWs();
                    if (pos == s.length()) {
                        if ("fact".equals(id) && args.size() == 1) return factorialBig((int) Math.round(args.get(0)));
                        if (("comb".equals(id) || "C".equals(id)) && args.size() == 2)
                            return combBig((int) Math.round(args.get(0)), (int) Math.round(args.get(1)));
                        if (("perm".equals(id) || "P".equals(id)) && args.size() == 2)
                            return permBig((int) Math.round(args.get(0)), (int) Math.round(args.get(1)));
                    }
                }
            }
            pos = save;

            // 支援單一「20!」直接回傳 BigInteger（避免 double 精度遺失）
            int saveFact = pos;
            skipWs();
            int dStart = pos;
            while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
            if (pos > dStart && pos < s.length() && s.charAt(pos) == '!') {
                int n = Integer.parseInt(s.substring(dStart, pos));
                pos++;
                skipWs();
                if (pos == s.length()) {
                    return factorialBig(n);
                }
            }
            pos = saveFact;

            return parseAddSub();
        }

        double parseAddSub() {
            double v = parseMulDiv();
            while (true) {
                if (eat('+')) v += parseMulDiv();
                else if (eat('-')) v -= parseMulDiv();
                else return v;
            }
        }

        double parseMulDiv() {
            double v = parseUnary();
            while (true) {
                if (eat('*')) v *= parseUnary();
                else if (eat('/')) {
                    double d = parseUnary();
                    if (Math.abs(d) < 1e-15) throw new IllegalArgumentException("div by zero");
                    v /= d;
                } else if (eatWord("mod")) {
                    v = floorMod(v, parseUnary());
                } else if (peekStartsImplicitMul()) {
                    v *= parseUnary();
                } else {
                    return v;
                }
            }
        }

        double parseUnary() {
            if (eat('+')) return parseUnary();
            if (eat('-')) return -parseUnary();
            return parsePower();
        }

        double parsePower() {
            double base = parsePostfix();
            if (eat('^')) {
                double exp = parseUnary();
                if (Math.abs(exp) > 1000) throw new IllegalArgumentException("exp too large");
                return Math.pow(base, exp);
            }
            return base;
        }

        double parsePostfix() {
            double v = parsePrimary();
            while (true) {
                if (eat('%')) {
                    v *= 0.01;
                } else if (eat('!')) {
                    int n = (int) Math.round(v);
                    if (Math.abs(v - n) > 1e-9 || n < 0 || n > 100) throw new IllegalArgumentException("bad fact");
                    v = factorialBig(n).doubleValue();
                } else {
                    break;
                }
            }
            return v;
        }

        double parsePrimary() {
            skipWs();
            if (eat('(')) {
                double v = parseAddSub();
                if (!eat(')')) throw new IllegalArgumentException("missing )");
                return v;
            }
            // AST 支援巢狀絕對值 |3 - |1 - 5||
            if (eat('|')) {
                double v = parseAddSub();
                if (!eat('|')) throw new IllegalArgumentException("missing |");
                return Math.abs(v);
            }
            if (pos < s.length() && Character.isLetter(s.charAt(pos))) {
                String id = readIdent();
                if ("pi".equals(id)) return Math.PI;
                if ("e".equals(id) && !(id.equals(var1) || id.equals(var2))) return Math.E;
                if (id.equals(var1)) return val1;
                if (id.equals(var2)) return val2;
                if (!eat('(')) throw new IllegalArgumentException("expected ( after " + id);
                List<Double> args = readArgList();
                switch (id) {
                    case "sqrt": return Math.sqrt(args.get(0));
                    case "cbrt": return Math.cbrt(args.get(0));
                    case "abs": return Math.abs(args.get(0));
                    case "pow": return Math.pow(args.get(0), args.get(1));
                    case "round": return Math.rint(args.get(0));
                    case "floor": return Math.floor(args.get(0));
                    case "ceil": return Math.ceil(args.get(0));
                    case "min": return Math.min(args.get(0), args.get(1));
                    case "max": return Math.max(args.get(0), args.get(1));
                    case "sin": return Math.sin(args.get(0));
                    case "cos": return Math.cos(args.get(0));
                    case "tan": return Math.tan(args.get(0));
                    case "asin": return Math.asin(args.get(0));
                    case "acos": return Math.acos(args.get(0));
                    case "atan": return Math.atan(args.get(0));
                    case "ln": return Math.log(args.get(0));
                    case "log": return Math.log10(args.get(0));
                    case "log2": return Math.log(args.get(0)) / Math.log(2.0);
                    case "exp": return Math.exp(args.get(0));
                    case "fact": return factorialBig((int) Math.round(args.get(0))).doubleValue();
                    case "comb": case "C": return combBig((int) Math.round(args.get(0)), (int) Math.round(args.get(1))).doubleValue();
                    case "perm": case "P": return permBig((int) Math.round(args.get(0)), (int) Math.round(args.get(1))).doubleValue();
                    case "gcd": return gcd(Math.round(args.get(0)), Math.round(args.get(1)));
                    case "lcm": {
                        long a = Math.abs(Math.round(args.get(0)));
                        long b = Math.abs(Math.round(args.get(1)));
                        return (a == 0 || b == 0) ? 0 : (a / gcd(a, b)) * b;
                    }
                    default: throw new IllegalArgumentException("unknown fn: " + id);
                }
            }
            int start = pos;
            while (pos < s.length() && (Character.isDigit(s.charAt(pos)) || s.charAt(pos) == '.')) pos++;
            if (pos == start) throw new IllegalArgumentException("expected number at " + pos);
            return Double.parseDouble(s.substring(start, pos));
        }

        String readIdent() {
            int start = pos;
            while (pos < s.length() && (Character.isLetterOrDigit(s.charAt(pos)) || s.charAt(pos) == '_')) pos++;
            return s.substring(start, pos);
        }

        List<Double> readArgList() {
            List<Double> args = new ArrayList<>();
            if (!eat(')')) {
                do {
                    args.add(parseAddSub());
                } while (eat(','));
                if (!eat(')')) throw new IllegalArgumentException("missing )");
            }
            return args;
        }
    }
}
