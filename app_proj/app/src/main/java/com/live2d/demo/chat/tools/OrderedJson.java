package com.live2d.demo.chat.tools;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 키 순서를 입력 그대로 유지하는 작은 JSON 파서·출력기 (파이썬 json.dumps(ensure_ascii=False) 와 같은 출력).
 * org.json 은 키를 정렬해 버려서 '데이터를 보기 좋게 정리/압축'하는 도구에는 쓸 수 없다.
 * 숫자는 입력 글자를 그대로 보존한다(1.0 이 1 로, 1e3 이 1000 으로 바뀌지 않게).
 */
final class OrderedJson {
    private OrderedJson() { }

    /** 숫자 리터럴을 글자 그대로 들고 다닌다. */
    static final class Num { final String raw; Num(String r) { raw = r; } }
    static final Object NULL = new Object();

    static Object parse(String s) {
        P p = new P(s.trim());
        Object v = p.value();
        p.ws();
        if (p.i != p.s.length()) throw new IllegalArgumentException("Extra data at position " + p.i);
        return v;
    }

    private static final class P {
        final String s; int i = 0;
        P(String s) { this.s = s; }
        void ws() { while (i < s.length() && " \t\r\n".indexOf(s.charAt(i)) >= 0) i++; }
        IllegalArgumentException err(String m) { return new IllegalArgumentException(m + " (position " + i + ")"); }

        Object value() {
            ws();
            if (i >= s.length()) throw err("Expecting value");
            char c = s.charAt(i);
            if (c == '{') return object();
            if (c == '[') return array();
            if (c == '"') return string();
            if (s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
            if (s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
            if (s.startsWith("null", i)) { i += 4; return NULL; }
            if (c == '-' || Character.isDigit(c)) return number();
            throw err("Expecting value");
        }

        Object number() {
            int st = i;
            if (s.charAt(i) == '-') i++;
            while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
            if (i < s.length() && s.charAt(i) == '.') { i++; while (i < s.length() && Character.isDigit(s.charAt(i))) i++; }
            if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                i++;
                if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
                while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
            }
            String raw = s.substring(st, i);
            if (raw.equals("-")) throw err("Expecting value");
            return new Num(raw);
        }

        String string() {
            i++;
            StringBuilder sb = new StringBuilder();
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (i >= s.length()) break;
                    char e = s.charAt(i++);
                    switch (e) {
                        case 'n': sb.append('\n'); break;
                        case 't': sb.append('\t'); break;
                        case 'r': sb.append('\r'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'u': {
                            if (i + 4 > s.length()) throw err("Invalid \\uXXXX escape");
                            sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            i += 4;
                            break;
                        }
                        default: sb.append(e);        // \" \\ \/
                    }
                } else sb.append(c);
            }
            throw err("Unterminated string");
        }

        Object array() {
            i++;
            List<Object> l = new ArrayList<>();
            ws();
            if (i < s.length() && s.charAt(i) == ']') { i++; return l; }
            for (;;) {
                l.add(value());
                ws();
                if (i >= s.length()) throw err("Expecting ',' delimiter");
                char c = s.charAt(i++);
                if (c == ']') return l;
                if (c != ',') { i--; throw err("Expecting ',' delimiter"); }
            }
        }

        Object object() {
            i++;
            Map<String, Object> m = new LinkedHashMap<>();
            ws();
            if (i < s.length() && s.charAt(i) == '}') { i++; return m; }
            for (;;) {
                ws();
                if (i >= s.length() || s.charAt(i) != '"') throw err("Expecting property name enclosed in double quotes");
                String k = string();
                ws();
                if (i >= s.length() || s.charAt(i) != ':') throw err("Expecting ':' delimiter");
                i++;
                m.put(k, value());
                ws();
                if (i >= s.length()) throw err("Expecting ',' delimiter");
                char c = s.charAt(i++);
                if (c == '}') return m;
                if (c != ',') { i--; throw err("Expecting ',' delimiter"); }
            }
        }
    }

    /** indent < 0 이면 한 줄(구분자 "," ":"), 아니면 들여쓰기 출력(구분자 ", " 가 아니라 줄바꿈, ": "). */
    static String write(Object v, int indent) {
        StringBuilder sb = new StringBuilder();
        w(sb, v, indent, 0);
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static void w(StringBuilder sb, Object v, int ind, int lvl) {
        if (v == NULL) sb.append("null");
        else if (v instanceof Boolean) sb.append(((Boolean) v) ? "true" : "false");
        else if (v instanceof Num) sb.append(((Num) v).raw);
        else if (v instanceof String) quote(sb, (String) v);
        else if (v instanceof List) {
            List<Object> l = (List<Object>) v;
            if (l.isEmpty()) { sb.append("[]"); return; }
            sb.append('[');
            for (int k = 0; k < l.size(); k++) {
                if (k > 0) sb.append(',');
                nl(sb, ind, lvl + 1);
                w(sb, l.get(k), ind, lvl + 1);
            }
            nl(sb, ind, lvl);
            sb.append(']');
        } else {
            Map<String, Object> m = (Map<String, Object>) v;
            if (m.isEmpty()) { sb.append("{}"); return; }
            sb.append('{');
            int k = 0;
            for (Map.Entry<String, Object> e : m.entrySet()) {
                if (k++ > 0) sb.append(',');
                nl(sb, ind, lvl + 1);
                quote(sb, e.getKey());
                sb.append(ind < 0 ? ":" : ": ");
                w(sb, e.getValue(), ind, lvl + 1);
            }
            nl(sb, ind, lvl);
            sb.append('}');
        }
    }

    private static void nl(StringBuilder sb, int ind, int lvl) {
        if (ind < 0) return;
        sb.append('\n');
        for (int k = 0; k < ind * lvl; k++) sb.append(' ');
    }

    /** 파이썬 json.dumps(ensure_ascii=False): 한글 등은 그대로, 제어문자·따옴표·역슬래시만 이스케이프. */
    private static void quote(StringBuilder sb, String s) {
        sb.append('"');
        for (int k = 0; k < s.length(); k++) {
            char c = s.charAt(k);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c)); else sb.append(c);
            }
        }
        sb.append('"');
    }
}
