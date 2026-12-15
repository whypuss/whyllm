package com.whypuss.whyllm;

import java.util.ArrayList;
import java.util.List;

/**
 * 零依賴確定性數學計算沙盒（與 Python step5_calc_sandbox.py 完全對齊）
 * 支援：+ - * / ^ % 括號、負號、sqrt / abs / pow / round / floor / ceil / min / max / gcd / lcm / quad / lin2
 */
public class MathSandbox {

    public static String evalCalc(String expr) {
        if (expr == null) return null;
        String s = expr.trim().replace("**", "^");
        if (s.isEmpty() || s.length() > 160) return null;
        try {
            Parser p = new Parser(s);
            Object val = p.parseTop();
            p.skipWs();
            if (p.pos != s.length()) return null;
            if (val instanceof String) return (String) val;
            double d = ((Number) val).doubleValue();
            if (!Double.isFinite(d)) return null;
            return fmtNum(d);
        } catch (Exception e) {
            return null;
        }
    }

    public static String fmtNum(double val) {
        long r = Math.round(val);
        if (Math.abs(val - r) < 1e-9) {
            return Long.toString(r);
        }
        String s = String.format(java.util.Locale.US, "%.6f", val);
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '0') end--;
        if (end > 0 && s.charAt(end - 1) == '.') end--;
        s = s.substring(0, end);
        return "-0".equals(s) ? "0" : s;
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

    private static final class Parser {
        final String s;
        int pos = 0;

        Parser(String s) {
            this.s = s;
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
            }
            pos = save;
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
                else if (eat('/')) v /= parseUnary();
                else if (eat('%')) v %= parseUnary();
                else return v;
            }
        }

        double parseUnary() {
            if (eat('+')) return parseUnary();
            if (eat('-')) return -parseUnary();
            return parsePower();
        }

        double parsePower() {
            double base = parsePrimary();
            while (isPostfixPercent()) {
                eat('%');
                base *= 0.01;
            }
            if (eat('^')) {
                double exp = parseUnary();
                if (Math.abs(exp) > 100) throw new IllegalArgumentException("exp too large");
                return Math.pow(base, exp);
            }
            return base;
        }

        boolean isPostfixPercent() {
            int save = pos;
            skipWs();
            if (pos >= s.length() || s.charAt(pos) != '%') {
                pos = save;
                return false;
            }
            pos++;
            skipWs();
            boolean startsRightOperand = pos < s.length() && (
                Character.isDigit(s.charAt(pos)) || Character.isLetter(s.charAt(pos))
                    || s.charAt(pos) == '(' || s.charAt(pos) == '.'
            );
            pos = save;
            return !startsRightOperand;
        }

        double parsePrimary() {
            skipWs();
            if (eat('(')) {
                double v = parseAddSub();
                if (!eat(')')) throw new IllegalArgumentException("missing )");
                return v;
            }
            if (pos < s.length() && Character.isLetter(s.charAt(pos))) {
                String fn = readIdent();
                if (!eat('(')) throw new IllegalArgumentException("expected (");
                List<Double> args = readArgList();
                switch (fn) {
                    case "sqrt": return Math.sqrt(args.get(0));
                    case "abs": return Math.abs(args.get(0));
                    case "pow": return Math.pow(args.get(0), args.get(1));
                    case "round": return Math.rint(args.get(0));
                    case "floor": return Math.floor(args.get(0));
                    case "ceil": return Math.ceil(args.get(0));
                    case "min": return Math.min(args.get(0), args.get(1));
                    case "max": return Math.max(args.get(0), args.get(1));
                    case "gcd": return gcd(Math.round(args.get(0)), Math.round(args.get(1)));
                    case "lcm": {
                        long a = Math.abs(Math.round(args.get(0)));
                        long b = Math.abs(Math.round(args.get(1)));
                        return (a == 0 || b == 0) ? 0 : (a / gcd(a, b)) * b;
                    }
                    default: throw new IllegalArgumentException("unknown fn: " + fn);
                }
            }
            int start = pos;
            while (pos < s.length() && (Character.isDigit(s.charAt(pos)) || s.charAt(pos) == '.')) pos++;
            if (pos == start) throw new IllegalArgumentException("expected number");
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
