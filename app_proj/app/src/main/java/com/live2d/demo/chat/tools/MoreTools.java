package com.live2d.demo.chat.tools;

import com.live2d.demo.chat.FileReader;
import com.live2d.demo.chat.Tool;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 올린 파일 도구 3개 + 추가 도구 9개 (데스크톱 exe 의 more_tools.py 와 같은 이름·인자·결과 형식).
 * 순수 JVM 코드(안드로이드 클래스 없음)라 샌드박스 JVM 에서 시험할 수 있다.
 */
public final class MoreTools {
    private MoreTools() { }

    /** 지금 대화의 업로드 폴더를 돌려주는 함수(대화를 바꿔도 항상 현재 대화 기준). */
    public interface FilesDir { File get(); }

    // ================================================================= 올린 파일 도구
    /** 업로드 폴더 '안'의 파일만 찾는다. '..' 이나 절대경로로 폴더 밖 파일을 읽지 못하게 실제 경로를 검증한다. */
    static File find(File dir, String name) {
        try {
            if (dir == null || !dir.isDirectory() || name == null || name.isEmpty()) return null;
            String root = dir.getCanonicalPath();
            String base = new File(name.replace('\\', '/')).getName();          // 경로 부분은 버리고 파일 이름만 쓴다
            if (base.isEmpty() || base.equals(".") || base.equals("..")) return null;
            File cand = new File(dir, base);
            if (inside(cand, root)) return cand;
            String low = base.toLowerCase(Locale.ROOT);
            File[] fs = dir.listFiles();
            if (fs != null) {
                Arrays.sort(fs);
                for (File f : fs) if (inside(f, root) && (f.getName().toLowerCase(Locale.ROOT).equals(low) || f.getName().toLowerCase(Locale.ROOT).contains(low))) return f;
            }
        } catch (Exception ignore) { }
        return null;
    }

    private static boolean inside(File f, String root) throws Exception {
        if (!f.isFile()) return false;
        String p = f.getCanonicalPath();
        return p.startsWith(root + File.separator);
    }

    public static List<Tool> buildUpload(final FilesDir dir) {
        List<Tool> t = new ArrayList<>();
        t.add(new Schema("list_uploaded_files", "이 대화에 사용자가 올린 파일 목록(이름, 종류, 크기)을 보여 준다.") {
            public String run(JSONObject a) {
                File d = dir.get();
                File[] fs = d != null && d.isDirectory() ? d.listFiles() : null;
                List<File> l = new ArrayList<>();
                if (fs != null) for (File f : fs) if (f.isFile()) l.add(f);
                if (l.isEmpty()) return "이 대화에 올린 파일이 없어요.";
                java.util.Collections.sort(l);
                StringBuilder sb = new StringBuilder();
                for (File f : l) sb.append(f.getName()).append("  [").append(FileReader.kindOf(f.getName())).append(", ").append(FileReader.humanSize(f.length())).append("]\n");
                return sb.toString().trim();
            }
        });
        t.add(new Schema("read_uploaded_file",
                "사용자가 올린 파일의 내용을 글자로 읽는다. Word(docx), Excel(xlsx), PowerPoint(pptx), HWPX(한글), CSV, JSON, HTML, XML, ODT, EPUB, ZIP 목록, 소스코드와 텍스트 등을 읽는다. "
                        + "name=파일 이름(list_uploaded_files 로 확인). 긴 파일은 start(시작 글자 위치)와 length(최대 30000)로 나눠 읽는다. "
                        + "이미지·영상·오디오·PDF 는 대화에 첨부하면 AI 가 직접 보고 듣는다.",
                "name:string:파일 이름:required", "start:integer:시작 글자 위치(기본 0)", "length:integer:읽을 글자 수(기본 12000, 최대 30000)") {
            public String run(JSONObject a) {
                File f = find(dir.get(), str(a, "name", ""));
                if (f == null) return "오류: '" + str(a, "name", "") + "' 파일을 찾지 못했어요. list_uploaded_files 로 이름을 확인하세요.";
                int len = a.optInt("length", 12000);
                return FileReader.read(f, a.optInt("start", 0), Math.max(1, Math.min(len, 30000)));
            }
        });
        t.add(new Schema("read_uploaded_zip_member", "올린 ZIP 파일 안의 파일 하나를 읽는다. name=ZIP 파일 이름, member=ZIP 안의 파일 경로(또는 끝부분).",
                "name:string:ZIP 파일 이름:required", "member:string:ZIP 안의 파일 경로:required") {
            public String run(JSONObject a) {
                File f = find(dir.get(), str(a, "name", ""));
                if (f == null) return "오류: '" + str(a, "name", "") + "' 파일을 찾지 못했어요.";
                return FileReader.readZipMember(f, str(a, "member", ""), 12000);
            }
        });
        return t;
    }

    // ================================================================= 계산기 (안전한 식 평가: 재귀 하강 파서)
    /** 값과 '파이썬에서 int 인가' 를 함께 들고 다닌다(5 와 5.0 을 구분해 파이썬과 같은 표기를 내기 위해). */
    static final class Val {
        final double v; final boolean isInt;
        /** 정수일 때 정확한 값(파이썬 int 는 임의 정밀도라, 2^53 을 넘는 정수도 정확해야 한다). 작은 정수는 null 이어도 v 로 충분. */
        final java.math.BigInteger big;
        Val(double v, boolean isInt) { this.v = v; this.isInt = isInt; this.big = null; }
        Val(java.math.BigInteger b) { this.v = b.doubleValue(); this.isInt = true; this.big = b; }
        static Val i(double v) { return new Val(v, true); }
        static Val f(double v) { return new Val(v, false); }
        java.math.BigInteger bi() { return big != null ? big : new java.math.BigDecimal(v).toBigInteger(); }
        /** 정확한 정수 연산 결과를 만든다: 작으면 일반 값, 크면 BigInteger 로 보존. */
        static Val ofBig(java.math.BigInteger b) { return b.bitLength() < 52 ? new Val(b.doubleValue(), true) : new Val(b); }
    }

    static final class Calc {
        private final String s;
        private int i = 0;
        Calc(String s) { this.s = s; }

        static Val eval(String expr) {
            boolean funcsWithCommas = Pattern.compile("\\b(min|max|sum|comb|perm|gcd|round)\\(").matcher(expr).find();
            String e = expr.replace("^", "**").replace("×", "*").replace("÷", "/");
            if (!funcsWithCommas) e = e.replace(",", "");               // 1,234 같은 천 단위 쉼표 허용
            if (e.length() > 300) throw new IllegalArgumentException("식이 너무 길어요");
            Calc c = new Calc(e.trim());
            Val v = c.expr();
            c.ws();
            if (c.i < c.s.length()) throw new IllegalArgumentException("지원하지 않는 식이에요");
            if (!v.isInt && Double.isInfinite(v.v)) throw new IllegalArgumentException("(34, 'Numerical result out of range')");
            if (!v.isInt && Double.isNaN(v.v)) throw new IllegalArgumentException("계산 결과가 숫자가 아니에요(복소수 등은 지원하지 않아요)");
            return v;
        }

        void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }
        boolean eat(String t) { ws(); if (s.startsWith(t, i)) { i += t.length(); return true; } return false; }

        Val expr() {
            Val v = term();
            for (;;) {
                if (eat("+")) { Val r = term(); v = (v.isInt && r.isInt) ? Val.ofBig(v.bi().add(r.bi())) : new Val(v.v + r.v, false); }
                else if (eat("-")) { Val r = term(); v = (v.isInt && r.isInt) ? Val.ofBig(v.bi().subtract(r.bi())) : new Val(v.v - r.v, false); }
                else return v;
            }
        }

        Val term() {
            Val v = unary();
            for (;;) {
                ws();
                if (s.startsWith("**", i)) return v;
                if (eat("//")) {
                    Val r = unary(); zero(r);
                    if (v.isInt && r.isInt) { java.math.BigInteger[] qr = v.bi().divideAndRemainder(r.bi()); java.math.BigInteger q = qr[0];
                        if (qr[1].signum() != 0 && (qr[1].signum() != r.bi().signum())) q = q.subtract(java.math.BigInteger.ONE); v = Val.ofBig(q); }
                    else v = new Val(Math.floor(v.v / r.v), false);
                }
                else if (eat("*")) { Val r = unary(); v = (v.isInt && r.isInt) ? Val.ofBig(v.bi().multiply(r.bi())) : new Val(v.v * r.v, false); }
                else if (eat("/")) { Val r = unary(); zero(r); v = Val.f(v.isInt && r.isInt ? trueDivide(v.bi(), r.bi()) : v.v / r.v); }
                else if (eat("%")) {
                    Val r = unary(); zero(r);
                    if (v.isInt && r.isInt) { java.math.BigInteger m = v.bi().mod(r.bi().abs()); if (r.bi().signum() < 0 && m.signum() != 0) m = m.add(r.bi()); v = Val.ofBig(m); }
                    else v = new Val(v.v - Math.floor(v.v / r.v) * r.v, false);
                }
                else return v;
            }
        }

        static void zero(Val r) { if (r.v == 0) throw new ArithmeticException("0 으로 나눌 수 없어요"); }

        Val unary() {
            if (eat("-")) { Val u = unary(); return u.isInt ? Val.ofBig(u.bi().negate()) : new Val(-u.v, false); }
            if (eat("+")) return unary();
            return power();
        }

        Val power() {
            Val b = atom();
            ws();
            if (s.startsWith("**", i)) {
                i += 2;
                Val e = unary();                                       // 우결합: 2**3**2 = 2**9
                if (Math.abs(e.v) > 1000 || Math.abs(b.v) > 1e12) throw new IllegalArgumentException("거듭제곱이 너무 커요");
                // 파이썬: 정수 ** 음수 정수 = float, 정수 ** 정수(>=0) = int
                if (b.isInt && e.isInt && e.v >= 0) return Val.ofBig(b.bi().pow((int) e.v));
                double pw = Math.pow(b.v, e.v);
                if (Double.isInfinite(pw)) throw new IllegalArgumentException("(34, 'Numerical result out of range')");
                return new Val(pw, false);
            }
            return b;
        }

        Val atom() {
            ws();
            if (i >= s.length()) throw new IllegalArgumentException("지원하지 않는 식이에요");
            char c = s.charAt(i);
            if (c == '(') {
                i++;
                Val v = expr();
                if (!eat(")")) throw new IllegalArgumentException("괄호가 닫히지 않았어요");
                return v;
            }
            if (Character.isDigit(c) || c == '.') {
                int st = i;
                boolean isInt = true;
                while (i < s.length() && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '.')) { if (s.charAt(i) == '.') isInt = false; i++; }
                if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E') && i + 1 < s.length()
                        && (Character.isDigit(s.charAt(i + 1)) || ((s.charAt(i + 1) == '+' || s.charAt(i + 1) == '-') && i + 2 < s.length() && Character.isDigit(s.charAt(i + 2))))) {
                    isInt = false;
                    i += 2;
                    while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
                }
                String lit = s.substring(st, i);
                return isInt ? Val.ofBig(new java.math.BigInteger(lit)) : new Val(Double.parseDouble(lit), false);
            }
            if (Character.isLetter(c)) {
                int st = i;
                while (i < s.length() && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_')) i++;
                String name = s.substring(st, i);
                ws();
                if (i < s.length() && s.charAt(i) == '(') {
                    i++;
                    List<Val> args = new ArrayList<>();
                    ws();
                    if (!eat(")")) {
                        do { args.add(expr()); } while (eat(","));
                        if (!eat(")")) throw new IllegalArgumentException("괄호가 닫히지 않았어요");
                    }
                    return call(name, args);
                }
                switch (name) {
                    case "pi": return Val.f(Math.PI);
                    case "e": return Val.f(Math.E);
                    case "tau": return Val.f(2 * Math.PI);
                    default: throw new IllegalArgumentException("지원하지 않는 식이에요");
                }
            }
            throw new IllegalArgumentException("지원하지 않는 식이에요");
        }

        static double arg(List<Val> a, int n) {
            if (a.size() <= n) throw new IllegalArgumentException("인자가 부족해요");
            return a.get(n).v;
        }

        /** 파이썬 int/int(true division): 정확한 몫을 가장 가까운 double 로 '한 번만' 반올림한다(짝수 쪽). 자바 BigDecimal.divide(DECIMAL64) 는 16자리로 먼저 잘라 마지막 자리가 어긋난다. */
    static double trueDivide(java.math.BigInteger a, java.math.BigInteger b) {
        if (a.signum() == 0) return 0.0;
        boolean neg = a.signum() != b.signum();
        java.math.BigInteger x = a.abs(), y = b.abs();
        long s = Math.max(0, 55L - (x.bitLength() - y.bitLength()));
        java.math.BigInteger[] qr = x.shiftLeft((int) s).divideAndRemainder(y);
        java.math.BigInteger q = qr[0];
        int drop = q.bitLength() - 53;
        java.math.BigInteger hi = q.shiftRight(drop), lo = q.subtract(hi.shiftLeft(drop));
        java.math.BigInteger half = java.math.BigInteger.ONE.shiftLeft(drop - 1);
        int c = lo.compareTo(half);
        boolean up = c > 0 || (c == 0 && (qr[1].signum() != 0 || hi.testBit(0)));
        if (up) hi = hi.add(java.math.BigInteger.ONE);
        double d = Math.scalb(hi.doubleValue(), (int) (drop - s));
        return neg ? -d : d;
    }

    static double fact(double x) {
            if (x < 0 || x != Math.floor(x)) throw new IllegalArgumentException("factorial 은 0 이상의 정수만 돼요");
            if (x > 170) throw new IllegalArgumentException("숫자가 너무 커요");
            double r = 1;
            for (int k = 2; k <= (int) x; k++) r *= k;
            return r;
        }

        static boolean allInt(List<Val> a) { for (Val x : a) if (!x.isInt) return false; return true; }

        static Val call(String n, List<Val> a) {
            switch (n) {
                case "sqrt": { double x = arg(a, 0); if (x < 0) throw new IllegalArgumentException("math domain error"); return Val.f(Math.sqrt(x)); }
                case "sin": return Val.f(Math.sin(arg(a, 0)));
                case "cos": return Val.f(Math.cos(arg(a, 0)));
                case "tan": return Val.f(Math.tan(arg(a, 0)));
                case "asin": return Val.f(Math.asin(arg(a, 0)));
                case "acos": return Val.f(Math.acos(arg(a, 0)));
                case "atan": return Val.f(Math.atan(arg(a, 0)));
                case "log": { double x = arg(a, 0); if (x <= 0) throw new IllegalArgumentException("math domain error"); return Val.f(a.size() > 1 ? Math.log(x) / Math.log(arg(a, 1)) : Math.log(x)); }
                case "log10": { double x = arg(a, 0); if (x <= 0) throw new IllegalArgumentException("math domain error"); return Val.f(Math.log10(x)); }
                case "log2": { double x = arg(a, 0); if (x <= 0) throw new IllegalArgumentException("math domain error"); return Val.f(Math.log(x) / Math.log(2)); }
                case "exp": return Val.f(Math.exp(arg(a, 0)));
                case "floor": return Val.i(Math.floor(arg(a, 0)));
                case "ceil": return Val.i(Math.ceil(arg(a, 0)));
                case "factorial": return Val.i(fact(arg(a, 0)));
                case "gcd": { long x = (long) Math.abs(arg(a, 0)), y = (long) Math.abs(arg(a, 1)); while (y != 0) { long t = x % y; x = y; y = t; } return Val.i(x); }
                case "radians": return Val.f(arg(a, 0) * (Math.PI / 180.0));        // 파이썬 math.radians: x * (pi/180)
                case "degrees": return Val.f(arg(a, 0) * (180.0 / Math.PI));        // 파이썬 math.degrees: x * (180/pi)
                case "fabs": return Val.f(Math.abs(arg(a, 0)));
                case "abs": return new Val(Math.abs(arg(a, 0)), a.get(0).isInt);
                case "comb": {
                    double nn = arg(a, 0), k = arg(a, 1);
                    if (nn < 0 || k < 0 || nn != Math.floor(nn) || k != Math.floor(k)) throw new IllegalArgumentException("comb 은 0 이상의 정수만 돼요");
                    if (k > nn) return Val.i(0);
                    java.math.BigInteger r = java.math.BigInteger.ONE;
                    long kk = (long) Math.min(k, nn - k);
                    for (long x = 1; x <= kk; x++) r = r.multiply(java.math.BigInteger.valueOf((long) nn - kk + x)).divide(java.math.BigInteger.valueOf(x));
                    return Val.i(r.doubleValue());
                }
                case "perm": {
                    double nn = arg(a, 0), k = a.size() > 1 ? arg(a, 1) : arg(a, 0);
                    if (nn < 0 || k < 0 || nn != Math.floor(nn) || k != Math.floor(k)) throw new IllegalArgumentException("perm 은 0 이상의 정수만 돼요");
                    if (k > nn) return Val.i(0);
                    java.math.BigInteger r = java.math.BigInteger.ONE;
                    for (long x = 0; x < (long) k; x++) r = r.multiply(java.math.BigInteger.valueOf((long) nn - x));
                    return Val.i(r.doubleValue());
                }
                case "round": {
                    double x = arg(a, 0);
                    if (a.size() == 1) return Val.i(Math.rint(x));         // 파이썬 round(x): 가장 가까운 짝수, int
                    // 파이썬은 2.675 를 이진수 근사값(2.67499999…)으로 보고 반올림하므로 2.67 이 된다. BigDecimal(double) 이 같은 정확한 값을 준다.
                    double r = new java.math.BigDecimal(x).setScale((int) arg(a, 1), java.math.RoundingMode.HALF_EVEN).doubleValue();
                    return new Val(r, a.get(0).isInt);
                }
                case "min": { Val m = a.get(0); for (Val x : a) if (x.v < m.v) m = x; return m; }       // 파이썬: 고른 값 그대로(타입 포함)
                case "max": { Val m = a.get(0); for (Val x : a) if (x.v > m.v) m = x; return m; }
                case "sum": { double m = 0; for (Val x : a) m += x.v; return new Val(m, allInt(a)); }     // 파이썬 sum(1,2,3) 은 오류라 파이썬 쪽을 고친다
                default: throw new IllegalArgumentException("지원하지 않는 식이에요");
            }
        }
    }

    /** 파이썬의 '{v:g}' / 정수면 정수로, 아니면 소수로 보기 좋게. */
    static String num(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return String.valueOf(v);
        if (v == Math.rint(v) && Math.abs(v) < 1e15) return String.valueOf((long) v);
        String s = String.format(Locale.US, "%.12g", v);
        if (s.contains("e")) return s;
        if (s.contains(".")) s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        return s;
    }

    /** 파이썬 '{v:g}' (유효숫자 6자리, 불필요한 0 제거) */
    static String g(double v) { return gp(v, 6); }

    /** 정확한 이진 값(BigDecimal(double))을 기준으로 소수 digits 자리까지 반올림한다. 파이썬·C printf 와 같다(자바 String.format 은 HALF_UP 이라 273.15 → 273.2 로 어긋난다). */
    static String fixed(double v, int digits) {
        return new java.math.BigDecimal(v).setScale(Math.max(0, digits), java.math.RoundingMode.HALF_EVEN).toPlainString();
    }

    /** 정확한 이진 값 기준 지수 표기(d.ddde+XX). 유효숫자 sig 자리. */
    static String sci(double v, int sig) {
        java.math.BigDecimal bd = new java.math.BigDecimal(Math.abs(v)).round(new java.math.MathContext(sig, java.math.RoundingMode.HALF_EVEN));
        String digits = bd.unscaledValue().toString();
        int exp = bd.precision() - bd.scale() - 1;
        while (digits.length() < sig) digits += "0";
        digits = digits.substring(0, sig);
        String m = sig > 1 ? digits.charAt(0) + "." + digits.substring(1) : digits;
        return (v < 0 ? "-" : "") + m + "e" + (exp < 0 ? "-" : "+") + (Math.abs(exp) < 10 ? "0" : "") + Math.abs(exp);
    }

    static String gp(double v, int p) {
        if (v == 0) return "0";
        if (Double.isNaN(v) || Double.isInfinite(v)) return String.valueOf(v);
        // 반올림 뒤의 지수로 표기 방식을 정한다(99999.95 → 반올림하면 1e+05 가 되는 경우까지 파이썬 %g 와 같게)
        java.math.BigDecimal r = new java.math.BigDecimal(Math.abs(v)).round(new java.math.MathContext(p, java.math.RoundingMode.HALF_EVEN));
        int exp = r.precision() - r.scale() - 1;
        String s;
        if (exp < -4 || exp >= p) {
            s = sci(v, p);
            String[] parts = s.split("e");
            String m = parts[0].contains(".") ? parts[0].replaceAll("0+$", "").replaceAll("\\.$", "") : parts[0];
            return m + "e" + parts[1];
        }
        s = fixed(v, Math.max(0, p - 1 - exp));
        if (s.contains(".")) s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        return s;
    }

    // ================================================================= 단위 변환
    private static final Map<String, Double> LEN = tbl("m", 1.0, "km", 1000.0, "cm", 0.01, "mm", 0.001, "inch", 0.0254, "in", 0.0254, "ft", 0.3048, "yd", 0.9144, "mile", 1609.344, "mi", 1609.344);
    private static final Map<String, Double> MASS = tbl("kg", 1.0, "g", 0.001, "mg", 1e-6, "t", 1000.0, "lb", 0.45359237, "oz", 0.028349523125);
    private static final Map<String, Double> VOL = tbl("l", 1.0, "ml", 0.001, "gal", 3.785411784, "cup", 0.2365882365, "floz", 0.0295735296);
    private static final Map<String, Double> DATA = tbl("b", 1.0, "kb", 1024.0, "mb", 1048576.0, "gb", 1073741824.0, "tb", 1099511627776.0);
    private static final Map<String, Double> TIME = tbl("s", 1.0, "sec", 1.0, "min", 60.0, "h", 3600.0, "hr", 3600.0, "day", 86400.0, "week", 604800.0);
    private static final Map<String, String> ALIAS = new HashMap<>();
    static {
        String[] al = {"미터", "m", "킬로미터", "km", "센티미터", "cm", "밀리미터", "mm", "인치", "inch", "피트", "ft", "마일", "mile", "야드", "yd",
                "킬로그램", "kg", "그램", "g", "톤", "t", "파운드", "lb", "온스", "oz", "리터", "l", "밀리리터", "ml", "갤런", "gal",
                "초", "s", "분", "min", "시간", "h", "일", "day", "주", "week", "섭씨", "c", "화씨", "f", "켈빈", "k",
                "°c", "c", "°f", "f", "celsius", "c", "fahrenheit", "f", "kelvin", "k", "km/h", "kmh", "mph", "mph", "m/s", "ms", "kph", "kmh"};
        for (int i = 0; i < al.length; i += 2) ALIAS.put(al[i], al[i + 1]);
    }

    private static Map<String, Double> tbl(Object... kv) {
        Map<String, Double> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], (Double) kv[i + 1]);
        return m;
    }

    static String convertUnits(double value, String frm, String to) {
        String f = ALIAS.containsKey(frm.trim().toLowerCase(Locale.ROOT)) ? ALIAS.get(frm.trim().toLowerCase(Locale.ROOT)) : frm.trim().toLowerCase(Locale.ROOT);
        String t = ALIAS.containsKey(to.trim().toLowerCase(Locale.ROOT)) ? ALIAS.get(to.trim().toLowerCase(Locale.ROOT)) : to.trim().toLowerCase(Locale.ROOT);
        if (isTemp(f) && isTemp(t)) {
            double c = f.equals("c") ? value : f.equals("f") ? (value - 32) * 5 / 9 : value - 273.15;
            double r = t.equals("c") ? c : t.equals("f") ? c * 9 / 5 + 32 : c + 273.15;
            return g(value) + " " + frm + " = " + gp(r, 4) + " " + to;
        }
        Map<String, Double> speeds = tbl("kmh", 1 / 3.6, "mph", 0.44704, "ms", 1.0);
        if (speeds.containsKey(f) && speeds.containsKey(t)) return g(value) + " " + frm + " = " + gp(value * speeds.get(f) / speeds.get(t), 6) + " " + to;
        for (Map<String, Double> table : Arrays.asList(LEN, MASS, VOL, DATA, TIME))
            if (table.containsKey(f) && table.containsKey(t)) return g(value) + " " + frm + " = " + gp(value * table.get(f) / table.get(t), 10) + " " + to;
        return "오류: '" + frm + "' 에서 '" + to + "' 로 바꾸는 방법을 몰라요. (길이, 무게, 부피, 온도, 속도, 시간, 데이터 크기를 지원해요)";
    }

    private static boolean isTemp(String u) { return u.equals("c") || u.equals("f") || u.equals("k"); }

    // ================================================================= 날짜·시간
    static String datetimeInfo(String action, String date, int days, String tz, String date2) {
        ZoneId zone;
        try { zone = ZoneId.of(tz == null || tz.isEmpty() ? "Asia/Seoul" : tz); } catch (Exception e) { zone = ZoneId.systemDefault(); }
        ZonedDateTime now = ZonedDateTime.now(zone);
        String wd = "월화수목금토일";
        try {
            if (action == null || action.equals("now"))
                return now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + " (" + wd.charAt(now.getDayOfWeek().getValue() - 1) + "요일, " + tz + ")";
            LocalDate d1 = date == null || date.isEmpty() ? now.toLocalDate() : parseDate(date);
            switch (action) {
                case "weekday": return d1 + " 은 " + wd.charAt(d1.getDayOfWeek().getValue() - 1) + "요일이에요.";
                case "add": {
                    LocalDate r = d1.plusDays(days);
                    return d1 + " 에서 " + days + "일 " + (days >= 0 ? "후" : "전") + "은 " + r + " (" + wd.charAt(r.getDayOfWeek().getValue() - 1) + "요일)이에요.";
                }
                case "diff": {
                    LocalDate d2 = parseDate(date2);
                    return d1 + " 와 " + d2 + " 사이는 " + Math.abs(ChronoUnit.DAYS.between(d1, d2)) + "일이에요.";
                }
                case "dday": {
                    long n = ChronoUnit.DAYS.between(now.toLocalDate(), d1);
                    return n > 0 ? d1 + " 까지 " + n + "일 남았어요." : n == 0 ? d1 + " 는 오늘이에요." : d1 + " 는 " + (-n) + "일 지났어요.";
                }
                default: return "오류: action 은 now, weekday, add, diff, dday 중 하나여야 해요.";
            }
        } catch (Exception e) {
            return "오류: 날짜 형식은 YYYY-MM-DD 여야 해요. (" + e.getMessage() + ")";
        }
    }

    private static LocalDate parseDate(String s) {
        String t = s.trim();
        if (!t.matches("\\d{4}-\\d{2}-\\d{2}")) throw new IllegalArgumentException("Invalid isoformat string: '" + s + "'");
        return LocalDate.parse(t);        // 2026-02-30 같은 없는 날짜는 DateTimeParseException(메시지에 사유)
    }

    // ================================================================= 글자 통계 · 무작위 · 인코딩
    static String textStats(String text) {
        List<String> words = new ArrayList<>();
        Matcher wm = Pattern.compile("[\\p{L}\\p{N}_가-힣]+").matcher(text);
        while (wm.find()) words.add(wm.group());
        Map<String, Integer> freq = new LinkedHashMap<>();
        for (String w : words) if (w.codePointCount(0, w.length()) > 1) freq.merge(w.toLowerCase(Locale.ROOT), 1, Integer::sum);   // 파이썬 len(w) > 1
        List<Map.Entry<String, Integer>> es = new ArrayList<>(freq.entrySet());
        // 파이썬 Counter.most_common: 횟수 내림차순, 같으면 처음 나온 순서
        List<Map.Entry<String, Integer>> sorted = new ArrayList<>(es);
        java.util.Collections.sort(sorted, (x, y) -> y.getValue() - x.getValue());        // 안정 정렬이라 처음 나온 순서 유지
        StringBuilder tops = new StringBuilder();
        for (int i = 0; i < Math.min(8, sorted.size()); i++) tops.append(i > 0 ? ", " : "").append(sorted.get(i).getKey()).append("(").append(sorted.get(i).getValue()).append(")");
        int sents = 0;
        for (String p : text.split("[.!?。！？]+\\s*|\\n+")) if (!p.trim().isEmpty()) sents++;
        String ns = text.replaceAll("(?U)\\s", "");      // (?U): 파이썬처럼 유니코드 공백(\u00a0, \u2028 등)도 공백으로 본다
        int noSpace = ns.codePointCount(0, ns.length());      // 파이썬 len() 처럼 이모지 같은 글자 하나를 1자로 센다
        int lines = 1;
        for (int i = 0; i < text.length(); i++) if (text.charAt(i) == '\n') lines++;
        return "글자 " + text.codePointCount(0, text.length()) + "자(공백 제외 " + noSpace + "자), 단어 " + words.size() + "개, 줄 " + lines + "줄, 문장 " + sents + "개\n자주 나온 단어: " + tops;
    }

    static String randomPick(String action, int min, int max, String options, int count) {
        Random r = new Random();
        count = Math.max(1, Math.min(count, 100));
        if (action == null) action = "number";
        switch (action) {
            case "number": {
                if (min > max) { int t = min; min = max; max = t; }
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < count; i++) sb.append(i > 0 ? ", " : "").append(min + r.nextInt(max - min + 1));
                return sb.toString();
            }
            case "choice": {
                List<String> o = new ArrayList<>();
                for (String x : options.split("[,，、\\n]")) if (!x.trim().isEmpty()) o.add(x.trim());
                if (o.isEmpty()) return "오류: options 에 쉼표로 고를 항목을 적어 주세요.";
                return o.get(r.nextInt(o.size()));
            }
            case "dice": {
                StringBuilder sb = new StringBuilder();
                int sum = 0;
                for (int i = 0; i < count; i++) { int d = 1 + r.nextInt(6); sum += d; sb.append(i > 0 ? ", " : "").append(d); }
                return sb + (count > 1 ? " (합 " + sum + ")" : "");
            }
            case "coin": return r.nextBoolean() ? "앞면" : "뒷면";
            default: return "오류: action 은 number, choice, dice, coin 중 하나예요.";
        }
    }


    /**
     * base64 풀기. exe 의 파이썬 base64.b64decode(text + '=' * (-len(text) % 4)).decode('utf-8', 'replace') 를 그대로 옮겼다.
     * 알고리즘은 CPython Modules/binascii.c 의 binascii_a2b_base64_impl(strict_mode=0).
     */
    static String b64decode(String text) {
        for (int i = 0; i < text.length(); i++) if (text.charAt(i) > 127) return "오류: ValueError: string argument should contain only ASCII characters";
        int pad = Math.floorMod(-text.codePointCount(0, text.length()), 4);
        StringBuilder in = new StringBuilder(text);
        for (int i = 0; i < pad; i++) in.append('=');
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int quadPos = 0, leftchar = 0, pads = 0;
        boolean done = false;      // 패딩이 완성돼 끝난 경우(오류 검사를 건너뛴다. CPython 의 goto done)
        loop:
        for (int i = 0; i < in.length(); i++) {
            char ch = in.charAt(i);
            if (ch == '=') {
                if (quadPos >= 2 && quadPos + ++pads >= 4) { done = true; break loop; }      // 패딩이 끝나면 뒤는 무시
                continue;
            }
            int v = B64VAL(ch);
            if (v < 0) continue;                                             // 알파벳 밖 글자는 건너뛴다
            pads = 0;
            switch (quadPos) {
                case 0: quadPos = 1; leftchar = v; break;
                case 1: quadPos = 2; out.write(((leftchar << 2) | (v >> 4)) & 0xff); leftchar = v & 0x0f; break;
                case 2: quadPos = 3; out.write(((leftchar << 4) | (v >> 2)) & 0xff); leftchar = v & 0x03; break;
                default: quadPos = 0; out.write(((leftchar << 6) | v) & 0xff); leftchar = 0; break;
            }
        }
        if (!done && quadPos != 0) {
            if (quadPos == 1) return "오류: Error: Invalid base64-encoded string: number of data characters (" + (out.size() / 3 * 4 + 1) + ") cannot be 1 more than a multiple of 4";
            return "오류: Error: Incorrect padding";
        }
        return pyUtf8Replace(out.toByteArray());
    }

    private static int B64VAL(char c) {
        if (c >= 'A' && c <= 'Z') return c - 'A';
        if (c >= 'a' && c <= 'z') return c - 'a' + 26;
        if (c >= '0' && c <= '9') return c - '0' + 52;
        if (c == '+') return 62;
        if (c == '/') return 63;
        return -1;
    }

    /**
     * 파이썬 bytes.decode('utf-8', 'replace') 와 같게: 잘못된 바이트 '부분'마다 U+FFFD 하나(최대 부분 시퀀스 규칙).
     * 자바 new String(…, UTF_8) 도 같은 규칙(Unicode 권장 'maximal subpart')을 쓰지만 확실히 하려고 직접 구현한다.
     */
    static String pyUtf8Replace(byte[] b) {
        StringBuilder sb = new StringBuilder();
        int i = 0, n = b.length;
        while (i < n) {
            int c = b[i] & 0xff;
            if (c < 0x80) { sb.append((char) c); i++; continue; }
            int need, lo = 0x80, hi = 0xBF, cp;
            if (c >= 0xC2 && c <= 0xDF) { need = 1; cp = c & 0x1F; }
            else if (c == 0xE0) { need = 2; cp = c & 0x0F; lo = 0xA0; }
            else if (c >= 0xE1 && c <= 0xEC || c == 0xEE || c == 0xEF) { need = 2; cp = c & 0x0F; }
            else if (c == 0xED) { need = 2; cp = c & 0x0F; hi = 0x9F; }
            else if (c == 0xF0) { need = 3; cp = c & 0x07; lo = 0x90; }
            else if (c >= 0xF1 && c <= 0xF3) { need = 3; cp = c & 0x07; }
            else if (c == 0xF4) { need = 3; cp = c & 0x07; hi = 0x8F; }
            else { sb.append('\uFFFD'); i++; continue; }
            int j = i + 1, k = 0;
            for (; k < need; k++, j++) {
                if (j >= n) break;
                int d = b[j] & 0xff;
                if (d < (k == 0 ? lo : 0x80) || d > (k == 0 ? hi : 0xBF)) break;
                cp = (cp << 6) | (d & 0x3F);
            }
            if (k < need) { sb.append('\uFFFD'); i = j; continue; }    // 끊긴 부분 전체를 FFFD 하나로
            sb.appendCodePoint(cp);
            i = j;
        }
        return sb.toString();
    }

    /** URL 풀기. 파이썬 urllib.parse.unquote 와 같은 동작: '+' 는 그대로(공백 아님), 잘못된 '%' 는 그대로 두고, 깨진 UTF-8 은 U+FFFD. */
    static String urlDecode(String text) {
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] src = text.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < src.length; i++) {
            // '%' 뒤에 16진수 두 자리(i+1, i+2)가 모두 있을 때만 바이트로 푼다 → 마지막 인덱스는 i+2 <= src.length-1
            if (src[i] == '%' && i + 2 <= src.length - 1 && Character.digit(src[i + 1], 16) >= 0 && Character.digit(src[i + 2], 16) >= 0) {
                bo.write(Character.digit(src[i + 1], 16) * 16 + Character.digit(src[i + 2], 16));
                i += 2;
            } else bo.write(src[i]);
        }
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }

    static String hex(byte[] b) { StringBuilder s = new StringBuilder(); for (byte x : b) s.append(String.format("%02x", x)); return s.toString(); }

    static String encodeDecode(String action, String text) {
        try {
            switch (action) {
                case "base64_encode": return java.util.Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
                case "base64_decode": return b64decode(text);
                case "url_encode": return java.net.URLEncoder.encode(text, "UTF-8").replace("+", "%20");
                case "url_decode": return urlDecode(text);
                case "md5": return hex(MessageDigest.getInstance("MD5").digest(text.getBytes(StandardCharsets.UTF_8)));
                case "sha1": return hex(MessageDigest.getInstance("SHA-1").digest(text.getBytes(StandardCharsets.UTF_8)));
                case "sha256": return hex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
                case "json_pretty": return OrderedJson.write(OrderedJson.parse(text), 2);
                case "json_minify": return OrderedJson.write(OrderedJson.parse(text), -1);
                default: return "오류: 지원하지 않는 action 이에요.";
            }
        } catch (Exception e) {
            return "오류: " + e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
        }
    }

    // ================================================================= 네트워크 도구 (날씨 · 웹페이지 · 번역)
    private static final Map<Integer, String> WMO = new HashMap<>();
    static {
        Object[] w = {0, "맑음", 1, "대체로 맑음", 2, "구름 조금", 3, "흐림", 45, "안개", 48, "서리 안개", 51, "약한 이슬비", 53, "이슬비", 55, "강한 이슬비",
                61, "약한 비", 63, "비", 65, "강한 비", 66, "약한 어는 비", 67, "강한 어는 비", 71, "약한 눈", 73, "눈", 75, "강한 눈", 77, "싸락눈",
                80, "약한 소나기", 81, "소나기", 82, "강한 소나기", 85, "약한 눈 소나기", 86, "강한 눈 소나기", 95, "천둥번개", 96, "우박 동반 천둥번개", 99, "강한 우박 천둥번개"};
        for (int i = 0; i < w.length; i += 2) WMO.put((Integer) w[i], (String) w[i + 1]);
    }

    /** Nominatim JSON → {이름, 위도, 경도}. 못 찾으면 null. (네트워크와 분리해 같은 입력으로 시험할 수 있다) */
    static Object[] parseNominatim(String body) throws Exception {
        JSONArray j = new JSONArray(body);
        if (j.length() == 0) return null;
        JSONObject o = j.getJSONObject(0);
        return new Object[]{o.getString("display_name").split(",")[0].trim(), Double.parseDouble(o.getString("lat")), Double.parseDouble(o.getString("lon"))};
    }

    /** Open-Meteo 지오코딩 JSON → {이름, 위도, 경도}. 못 찾으면 null. */
    static Object[] parseOpenMeteoGeo(String body) throws Exception {
        JSONArray res = new JSONObject(body).optJSONArray("results");
        if (res == null || res.length() == 0) return null;
        JSONObject x = res.getJSONObject(0);
        return new Object[]{x.getString("name"), x.getDouble("latitude"), x.getDouble("longitude")};
    }

    static double[] geocode(String place, String[] nameOut) throws Exception {
        try {   // 한글 지명은 Open-Meteo 지오코딩이 못 찾으므로 OSM Nominatim 을 먼저 쓴다
            Http.Resp r = Http.get("https://nominatim.openstreetmap.org/search?q=" + Http.enc(place) + "&format=json&limit=1&accept-language=ko", Http.UA_DESKTOP, null, 12000);
            Object[] g = parseNominatim(r.body);
            if (g != null) { nameOut[0] = (String) g[0]; return new double[]{(Double) g[1], (Double) g[2]}; }
        } catch (Exception ignore) { }
        Http.Resp r = Http.get("https://geocoding-api.open-meteo.com/v1/search?name=" + Http.enc(place) + "&count=1&language=ko", Http.UA_DESKTOP, null, 12000);
        Object[] g = parseOpenMeteoGeo(r.body);
        if (g == null) return null;
        nameOut[0] = (String) g[0];
        return new double[]{(Double) g[1], (Double) g[2]};
    }

    /** Open-Meteo 예보 JSON → 보고서 글. (네트워크와 분리해 같은 입력으로 시험할 수 있다) */
    static String weatherText(String name, String json) throws Exception {
        JSONObject w = new JSONObject(json);
        JSONObject c = w.getJSONObject("current"), d = w.getJSONObject("daily");
        StringBuilder sb = new StringBuilder();
        sb.append("[").append(name).append("] 지금: ").append(WMO.getOrDefault(c.getInt("weather_code"), "알 수 없음")).append(", ")
                .append(c.get("temperature_2m")).append("°C (체감 ").append(c.get("apparent_temperature")).append("°C), 습도 ")
                .append(c.get("relative_humidity_2m")).append("%, 바람 ").append(c.get("wind_speed_10m")).append("km/h, 강수 ").append(c.get("precipitation")).append("mm");
        JSONArray time = d.getJSONArray("time"), code = d.getJSONArray("weather_code"), tmin = d.getJSONArray("temperature_2m_min"),
                tmax = d.getJSONArray("temperature_2m_max"), pp = d.getJSONArray("precipitation_probability_max");
        for (int i = 0; i < time.length(); i++)
            sb.append("\n").append(time.getString(i)).append(": ").append(WMO.getOrDefault(code.getInt(i), "?")).append(", ").append(tmin.get(i)).append("~").append(tmax.get(i))
                    .append("°C, 강수확률 ").append(pp.get(i)).append("%");
        return sb.toString();
    }

    static String weatherReport(String place, int days) throws Exception {
        String[] name = {place};
        double[] ll = geocode(place, name);
        if (ll == null) return "오류: '" + place + "' 위치를 찾지 못했어요. 도시 이름을 더 정확히 알려 주세요.";
        days = Math.max(1, Math.min(days <= 0 ? 3 : days, 7));
        String url = "https://api.open-meteo.com/v1/forecast?latitude=" + ll[0] + "&longitude=" + ll[1] + "&timezone=auto&forecast_days=" + days
                + "&current=temperature_2m,apparent_temperature,relative_humidity_2m,wind_speed_10m,weather_code,precipitation"
                + "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max";
        return weatherText(name[0], Http.get(url, Http.UA_DESKTOP, null, 15000).body);
    }

    /** 웹페이지 HTML → "[제목] 주소\n본문". (네트워크와 분리해 같은 입력으로 시험할 수 있다) */
    static String pageText(String html, String finalUrl, int maxChars) {
        Matcher tm = Pattern.compile("(?is)<title[^>]*>(.*?)</title>").matcher(html);
        String title = tm.find() ? Http.stripTags(tm.group(1)) : "";
        String body = html.replaceAll("(?is)<(script|style|noscript|nav|footer|header|aside|form|iframe)[^>]*>.*?</\\1>", " ");
        Matcher am = Pattern.compile("(?is)<(article|main)[^>]*>(.*)</\\1>").matcher(body);
        if (am.find()) body = am.group(2);
        String text = FileReaderBridge.cleanText(body);
        maxChars = Math.max(500, Math.min(maxChars, 20000));
        return "[" + title + "] " + finalUrl + "\n" + (text.length() > maxChars ? text.substring(0, maxChars) + "\n...(잘림)" : text);
    }

    static String fetchPageText(String url, int maxChars) throws Exception {
        if (!url.matches("^https?://.*")) url = "https://" + url;
        Http.Resp r = Http.get(url, Http.UA_DESKTOP, null, 20000);
        if (r.code != 200) return "오류: 페이지 응답 " + r.code;
        return pageText(r.body, r.finalUrl, maxChars);
    }

    /** 구글 번역 JSON → "[감지언어 -> 도착언어] 번역문". (네트워크와 분리해 같은 입력으로 시험할 수 있다) */
    static String parseTranslate(String body, String to) throws Exception {
        JSONArray j = new JSONArray(body);
        JSONArray segs = j.getJSONArray(0);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < segs.length(); i++) { JSONArray s = segs.optJSONArray(i); if (s != null && !s.isNull(0)) out.append(s.getString(0)); }
        return "[" + j.optString(2, "?") + " -> " + to + "] " + out;
    }

    static String translate(String text, String to, String source) throws Exception {
        if (text.length() > 4500) return "오류: 한 번에 번역하기엔 글이 너무 길어요(4500자 이하).";
        Http.Resp r = Http.get("https://translate.googleapis.com/translate_a/single?client=gtx&sl=" + Http.enc(source) + "&tl=" + Http.enc(to) + "&dt=t&q=" + Http.enc(text),
                Http.UA_DESKTOP, null, 15000);
        if (r.code != 200) return "오류: 번역 서비스 응답 " + r.code;
        return parseTranslate(r.body, to);
    }

    /** 태그를 떼고 줄바꿈을 정리한다(FileReader.stripTags 는 패키지 전용이라 여기서 같은 규칙으로 구현). */
    static final class FileReaderBridge {
        static String cleanText(String html) {
            String s = html.replaceAll("(?i)</(p|div|br|tr|li|h[1-6])\\s*>", "\n").replaceAll("(?i)<br\\s*/?>", "\n").replaceAll("<[^>]+>", " ");
            s = s.replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&");
            return s.replaceAll("[ \\t\\x0B\\f\\r]+", " ").replaceAll("\\n\\s*\\n+", "\n\n").trim();
        }
    }

    // ================================================================= 도구 조립
    public static List<Tool> buildMore() {
        List<Tool> t = new ArrayList<>();
        t.add(new Schema("calculator", "수학 식을 정확히 계산한다. 사칙연산, 거듭제곱(^ 또는 **), 괄호, sqrt/sin/cos/log/factorial/min/max/round 등과 pi, e 를 쓸 수 있다. "
                + "예: '(12.5*8+3)^2', 'sqrt(144)+log10(1000)'. 암산하지 말고 숫자 계산은 이 도구를 써라.", "expression:string:계산할 식:required") {
            public String run(JSONObject a) {
                String ex = str(a, "expression", "");
                try { return ex + " = " + pyNumber(Calc.eval(ex)); }
                catch (ArithmeticException e) { return "오류: 0으로 나눌 수 없어요."; }
                catch (Exception e) { return "오류: " + e.getMessage(); }
            }
        });
        t.add(new Schema("unit_convert", "단위를 바꾼다. 길이(m,km,cm,mm,inch,ft,yd,mile), 무게(kg,g,mg,t,lb,oz), 부피(l,ml,gal,cup), 온도(C,F,K, 섭씨/화씨/켈빈), "
                + "속도(km/h,mph,m/s), 시간(s,min,h,day,week), 데이터(B,KB,MB,GB,TB). 한글 단위명(킬로미터, 파운드 등)도 된다.",
                "value:number:바꿀 값:required", "from_unit:string:원래 단위:required", "to_unit:string:바꿀 단위:required") {
            public String run(JSONObject a) { return convertUnits(a.optDouble("value", 0), str(a, "from_unit", ""), str(a, "to_unit", "")); }
        });
        t.add(new Schema("datetime_info", "날짜·시간을 다룬다. action='now'(지금 시각, tz 시간대), 'weekday'(date 의 요일), 'add'(date 에 days 일 더하거나 뺌), "
                + "'diff'(date 와 date2 사이 일수), 'dday'(오늘부터 date 까지 남은 일수). 날짜는 YYYY-MM-DD. tz 예: Asia/Seoul, UTC, America/New_York.",
                "action:string:now|weekday|add|diff|dday", "date:string:YYYY-MM-DD", "days:integer:더할 일수", "tz:string:시간대(기본 Asia/Seoul)", "date2:string:diff 의 두 번째 날짜") {
            public String run(JSONObject a) { return datetimeInfo(str(a, "action", "now"), str(a, "date", ""), a.optInt("days", 0), str(a, "tz", "Asia/Seoul"), str(a, "date2", "")); }
        });
        t.add(new Schema("weather", "도시의 현재 날씨와 며칠간 예보(최대 7일)를 알려 준다. place 는 한글/영문 지명(예: 서울, 부산, Tokyo). 키 불필요.",
                "place:string:도시 이름:required", "days:integer:예보 일수(기본 3, 최대 7)") {
            public String run(JSONObject a) throws Exception { return weatherReport(str(a, "place", ""), a.optInt("days", 3)); }
        });
        t.add(new Schema("fetch_webpage", "웹페이지 주소의 본문 글을 가져온다(광고·메뉴 제거). 검색 결과의 링크를 실제로 읽을 때 쓴다. max_chars 최대 20000.",
                "url:string:웹페이지 주소:required", "max_chars:integer:가져올 최대 글자 수(기본 8000)") {
            public String run(JSONObject a) throws Exception { return fetchPageText(str(a, "url", ""), a.optInt("max_chars", 8000)); }
        });
        t.add(new Schema("translate_text", "글을 번역한다. to_language 는 언어 코드(ko, en, ja, zh-CN, es, fr, de 등). from_language 를 비우면 자동 감지. 키 불필요.",
                "text:string:번역할 글:required", "to_language:string:도착 언어 코드(기본 ko)", "from_language:string:원래 언어 코드(기본 auto)") {
            public String run(JSONObject a) throws Exception { return translate(str(a, "text", ""), str(a, "to_language", "ko"), str(a, "from_language", "auto")); }
        });
        t.add(new Schema("text_stats", "글의 글자 수(공백 포함/제외), 단어 수, 줄 수, 문장 수와 자주 나오는 단어를 센다.", "text:string:분석할 글:required") {
            public String run(JSONObject a) { return textStats(str(a, "text", "")); }
        });
        t.add(new Schema("random_pick", "무작위 선택. action='number'(minimum~maximum 정수 count 개), 'choice'(options 를 쉼표로 나열해 하나 고름), 'dice'(주사위 count 개), 'coin'(동전).",
                "action:string:number|choice|dice|coin", "minimum:integer:최솟값(기본 1)", "maximum:integer:최댓값(기본 100)", "options:string:쉼표로 나열한 선택지", "count:integer:개수(기본 1)") {
            public String run(JSONObject a) { return randomPick(str(a, "action", "number"), a.optInt("minimum", 1), a.optInt("maximum", 100), str(a, "options", ""), a.optInt("count", 1)); }
        });
        t.add(new Schema("encode_decode", "인코딩·해시 도구. action: base64_encode, base64_decode, url_encode, url_decode, md5, sha1, sha256, json_pretty, json_minify.",
                "action:string:수행할 작업:required", "text:string:대상 글:required") {
            public String run(JSONObject a) { return encodeDecode(str(a, "action", ""), str(a, "text", "")); }
        });
        return t;
    }

    /** 파이썬 결과 표기: int 는 정수(1만 이상이면 천 단위 쉼표), float 는 repr(5.0, 0.30000000000000004). */
    static String pyNumber(Val val) {
        double v = val.v;
        if (Double.isNaN(v) || Double.isInfinite(v)) return Double.isNaN(v) ? "nan" : (v > 0 ? "inf" : "-inf");
        if (val.isInt) {
            java.math.BigInteger b = val.bi();
            String d = b.abs().toString();
            String sgn = b.signum() < 0 ? "-" : "";
            return b.abs().compareTo(java.math.BigInteger.valueOf(10000)) >= 0 ? sgn + d.replaceAll("(\\d)(?=(\\d{3})+$)", "$1,") : sgn + d;
        }
        return pyRepr(v);
    }

    /** a(양수)를 유효숫자 sig 자리로 정확히(BigDecimal(double) HALF_EVEN) 반올림한 "d.ddde±XX" 문자열. */
    static String sciExact(double a, int sig) {
        java.math.BigDecimal bd = new java.math.BigDecimal(a).round(new java.math.MathContext(sig, java.math.RoundingMode.HALF_EVEN));
        String digits = bd.unscaledValue().toString();
        int exp = bd.precision() - bd.scale() - 1;
        StringBuilder d = new StringBuilder(digits);
        while (d.length() < sig) d.append('0');
        String m = sig > 1 ? d.charAt(0) + "." + d.substring(1, sig) : d.substring(0, 1);
        return m + "e" + (exp < 0 ? "-" : "+") + Math.abs(exp);
    }

    /**
     * 파이썬 float repr 과 같은 모양: 최단 왕복 문자열, 정수형 값은 '5.0', 지수가 -4 미만이거나 16 이상이면 지수 표기.
     * 자바 Double.toString 은 JDK 17 까지 최단 표기를 보장하지 않아(9.7890385966202592e+16 처럼 길게 나옴) 직접 구한다:
     * 유효숫자 1~17자리 중 다시 읽었을 때 같은 double 이 되는 가장 짧은 것.
     */
    static String pyRepr(double v) {
        if (v == 0) return (1 / v < 0) ? "-0.0" : "0.0";
        double a = Math.abs(v);
        String sign = v < 0 ? "-" : "";
        String e = null;
        for (int p = 1; p <= 17; p++) {
            String t = sciExact(a, p);        // 정확한 이진 값(BigDecimal) 기준으로 반올림(파이썬·C 와 같다). String.format 은 Double.toString 값 위에서 반올림해 어긋난다
            if (Double.parseDouble(t) == a) { e = t; break; }
        }
        if (e == null) e = sciExact(a, 17);
        int ei = e.indexOf('e');
        String mant = e.substring(0, ei);
        int exp10 = Integer.parseInt(e.substring(ei + 1));
        String digits = mant.replace(".", "").replaceAll("0+$", "");
        if (digits.isEmpty()) digits = "0";
        if (exp10 < -4 || exp10 >= 16) {
            String m = digits.length() > 1 ? digits.charAt(0) + "." + digits.substring(1) : digits;
            return sign + m + "e" + (exp10 < 0 ? "-" : "+") + (Math.abs(exp10) < 10 ? "0" : "") + Math.abs(exp10);
        }
        String plain;
        if (exp10 >= 0) {
            if (digits.length() <= exp10 + 1) { StringBuilder z = new StringBuilder(digits); while (z.length() < exp10 + 1) z.append('0'); plain = z + ".0"; }
            else plain = digits.substring(0, exp10 + 1) + "." + digits.substring(exp10 + 1);
        } else {
            StringBuilder z = new StringBuilder("0."); for (int k = 0; k < -exp10 - 1; k++) z.append('0'); plain = z + digits;
        }
        return sign + plain;
    }

    public static List<Tool> build(FilesDir dir) {
        List<Tool> t = new ArrayList<>(buildUpload(dir));
        t.addAll(buildMore());
        return t;
    }
}
