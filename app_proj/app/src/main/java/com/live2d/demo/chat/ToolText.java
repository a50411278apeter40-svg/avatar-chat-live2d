package com.live2d.demo.chat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 글로 쓴 도구 호출(&lt;tool_call&gt;{...}&lt;/tool_call&gt;)을 다루는 클래스(파이썬 app/tool_text.py 와 같은 동작).
 *
 * 왜 필요한가: 이 서버(HF Space)의 네이티브 도구 호출(tools → tool_calls)은 실서버 시험에서 같은 요청 5번 모두 모델이 추론만 하고
 * tool_calls 가 빈 채로 끝났다(서버 파싱 불안정). 도구 목록을 시스템 프롬프트에 적고 &lt;tool_call&gt; 글로 내게 하면
 * 도구 49개 전체로 8/8, 연속 호출(시각→계산, 날씨→파일 저장)도 성공했다. LangChain 의 텍스트 기반 ReAct 와 같은 원리다.
 * 서버가 role:tool 도 불안정하게 처리해(결과를 무시하고 지어냄) 도구 결과는 user 메시지('도구 결과:')로 돌려준다.
 */
final class ToolText {
    private ToolText() { }

    /**
     * 서버(HF Space)는 비스트리밍 응답에서는 지우지만 스트리밍 응답에는 Gemma 의 턴 종료 토큰 '&lt;turn|&gt;' 을 그대로 흘린다(실서버 확인).
     * 그대로 두면 말풍선·TTS·생각 풍선에 찍힌다. 조각 경계에서 쪼개져 와도 지우려고 필터가 꼬리를 보류한다.
     */
    static final String[] SPECIAL = { "<turn|>", "<|turn>", "<end_of_turn>", "<start_of_turn>", "<eos>", "<bos>", "<channel|>", "<|channel>" };

    static String stripSpecial(String text) {
        for (String t : SPECIAL) text = text.replace(t, "");
        return text;
    }

    static final String OPEN = "<tool_call>";
    static final String CLOSE = "</tool_call>";

    static final String RULES =
            "\n\n## 도구 호출 방법 (반드시 지키세요)\n"
            + "- 도구가 필요하면 다른 말 없이 <tool_call>{\"name\": \"도구이름\", \"arguments\": {\"인자\": 값}}</tool_call> 만 출력하세요. arguments 는 항상 JSON 객체입니다.\n"
            + "- 한 번에 여러 개가 필요하면 <tool_call> 블록을 여러 개 연달아 쓰세요.\n"
            + "- 도구 결과는 '도구 결과:' 로 시작하는 메시지로 돌아옵니다. 결과를 보고 더 필요하면 또 도구를 부르고, 충분하면 사용자에게 한국어로 답하세요.\n"
            + "- 결과에 없는 값은 지어내지 마세요. 도구가 필요한 질문은 반드시 도구를 먼저 부르세요.\n"
            + "- 도구가 필요 없는 대화는 도구 없이 그냥 답하세요.";

    /** 도구 목록을 한 줄씩 압축한 글: 이름(인자:타입, *는 필수): 설명. */
    static String catalog(List<Tool> tools) {
        StringBuilder sb = new StringBuilder();
        for (Tool t : tools) {
            JSONObject p = t.parameters();
            JSONObject props = p == null ? null : p.optJSONObject("properties");
            java.util.Set<String> req = new java.util.HashSet<>();
            JSONArray ra = p == null ? null : p.optJSONArray("required");
            if (ra != null) for (int i = 0; i < ra.length(); i++) req.add(ra.optString(i));
            StringBuilder args = new StringBuilder();
            if (props != null) {
                Iterator<String> it = props.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    JSONObject pk = props.optJSONObject(k);
                    if (args.length() > 0) args.append(", ");
                    args.append(k).append(req.contains(k) ? "*" : "").append(":").append(pk == null ? "string" : pk.optString("type", "string"));
                }
            }
            if (sb.length() > 0) sb.append("\n");
            sb.append("- ").append(t.name()).append("(").append(args).append("): ").append(t.description().replace("\n", " ").trim());
        }
        return sb.toString();
    }

    /** 시스템 프롬프트 끝에 붙일 도구 목록 + 호출 규칙. 도구가 없으면 빈 글. */
    static String systemAddendum(List<Tool> tools) {
        if (tools == null || tools.isEmpty()) return "";
        return "\n\n## 사용할 수 있는 도구 (이름(인자:타입, *는 필수): 설명)\n" + catalog(tools) + RULES;
    }

    // ---------------------------------------------------------------- 파싱

    static final class Call {
        final String name; final JSONObject args;
        Call(String name, JSONObject args) { this.name = name; this.args = args; }
    }

    static final class Parsed {
        final List<Call> calls = new ArrayList<>();
        boolean broken;                       // 닫는 태그도 없고 JSON 도 미완성인 블록이 있다(토큰 한도로 끊김): 실행하면 안 된다
    }

    private static final Pattern BLOCK = Pattern.compile("<tool_call>\\s*(.*?)\\s*(?:</tool_call>|$)", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);

    /**
     * 글 전체가 '엄격한' JSON 객체이면 그 객체, 아니면 null (파이썬 json.loads 와 같은 기준).
     * org.json 은 따옴표 없는 값('{"a": 글자}')·객체 뒤 쓰레기·작은따옴표·주석 등을 관대하게 받아들여, 깨진 호출이 임의 글자를 값으로 삼아 실행될 수 있다.
     * 그래서 RFC 8259 문법을 직접 검사한 뒤에만 org.json 으로 읽는다.
     */
    static JSONObject strictObject(String s) {
        if (s == null || !new Strict(s).valid()) return null;
        try { return new JSONObject(s); } catch (JSONException e) { return null; }
    }

    /** 최소한의 엄격한 JSON 문법 검사기(객체 하나). */
    private static final class Strict {
        private final String s; private int i;
        Strict(String s) { this.s = s; }
        boolean valid() { try { ws(); if (!obj()) return false; ws(); return i == s.length(); } catch (RuntimeException e) { return false; } }
        private void ws() { while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\n' || s.charAt(i) == '\r' || s.charAt(i) == '\t')) i++; }
        private boolean value() {
            ws();
            if (i >= s.length()) return false;
            char c = s.charAt(i);
            if (c == '{') return obj();
            if (c == '[') return arr();
            if (c == '"') return str();
            if (s.startsWith("true", i)) { i += 4; return true; }
            if (s.startsWith("false", i)) { i += 5; return true; }
            if (s.startsWith("null", i)) { i += 4; return true; }
            return num();
        }
        private boolean obj() {
            if (i >= s.length() || s.charAt(i) != '{') return false;
            i++; ws();
            if (i < s.length() && s.charAt(i) == '}') { i++; return true; }
            while (true) {
                ws(); if (!str()) return false;
                ws(); if (i >= s.length() || s.charAt(i) != ':') return false; i++;
                if (!value()) return false;
                ws(); if (i >= s.length()) return false;
                if (s.charAt(i) == ',') { i++; continue; }
                if (s.charAt(i) == '}') { i++; return true; }
                return false;
            }
        }
        private boolean arr() {
            i++; ws();
            if (i < s.length() && s.charAt(i) == ']') { i++; return true; }
            while (true) {
                if (!value()) return false;
                ws(); if (i >= s.length()) return false;
                if (s.charAt(i) == ',') { i++; continue; }
                if (s.charAt(i) == ']') { i++; return true; }
                return false;
            }
        }
        private boolean str() {
            if (i >= s.length() || s.charAt(i) != '"') return false;
            i++;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == '"') { i++; return true; }
                if (c < 0x20) return false;                                  // 제어 문자는 이스케이프해야 한다
                if (c == '\\') {
                    i++; if (i >= s.length()) return false;
                    char e = s.charAt(i);
                    if (e == 'u') { if (i + 4 >= s.length()) return false; for (int k = 1; k <= 4; k++) if (Character.digit(s.charAt(i + k), 16) < 0) return false; i += 5; continue; }
                    if ("\"\\/bfnrt".indexOf(e) < 0) return false;
                }
                i++;
            }
            return false;
        }
        private boolean num() {
            int st = i;
            if (i < s.length() && s.charAt(i) == '-') i++;
            if (i >= s.length()) return false;
            if (s.charAt(i) == '0') i++;
            else if (s.charAt(i) >= '1' && s.charAt(i) <= '9') while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
            else return false;
            if (i < s.length() && s.charAt(i) == '.') { i++; int d = i; while (i < s.length() && Character.isDigit(s.charAt(i))) i++; if (i == d) return false; }
            if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) { i++; if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++; int d = i; while (i < s.length() && Character.isDigit(s.charAt(i))) i++; if (i == d) return false; }
            return i > st;
        }
    }

    /** 잘리거나 느슨한 JSON 을 가능한 만큼 복구한다. 실패하면 null. (파이썬 tool_text._repair_json 과 같은 규칙) */
    static JSONObject repairJson(String raw) {
        raw = raw.trim();
        if (raw.isEmpty()) return null;
        String[] cands = { raw, raw + "}", raw + "}}", raw + "\"}", raw + "\"}}" };
        for (String c : cands) { JSONObject v = strictObject(c); if (v != null) return v; }
        String fixed = raw.replaceAll("([{,]\\s*)([A-Za-z_][A-Za-z0-9_]*)\\s*:", "$1\"$2\":");
        return strictObject(fixed);
    }

    /** arguments 가 문자열이거나 비어 있으면 도구의 첫 필수(없으면 첫 글자) 인자로 옮긴다. */
    static JSONObject normalizeArgs(Object args, JSONObject toolParams) {
        if (args instanceof JSONObject) return (JSONObject) args;
        if (args instanceof String) {
            String s = ((String) args).trim();
            if (s.startsWith("{")) { JSONObject v = repairJson(s); if (v != null) return v; }
            String key = null;
            if (toolParams != null) {
                JSONArray req = toolParams.optJSONArray("required");
                JSONObject props = toolParams.optJSONObject("properties");
                if (req != null && req.length() > 0) key = req.optString(0);
                else if (props != null) {
                    Iterator<String> it = props.keys();
                    while (it.hasNext()) { String k = it.next(); JSONObject pk = props.optJSONObject(k); if (pk != null && "string".equals(pk.optString("type"))) { key = k; break; } }
                }
            }
            try { return new JSONObject().put(key == null || key.isEmpty() ? "input" : key, s); } catch (JSONException e) { return new JSONObject(); }
        }
        return new JSONObject();
    }

    /** 글에서 호출을 뽑는다. toolDefs 는 문자열 arguments 를 알맞은 인자로 옮길 때 쓴다(없어도 된다). */
    static Parsed parse(String text, List<Tool> tools) {
        Parsed out = new Parsed();
        Matcher m = BLOCK.matcher(text == null ? "" : stripSpecial(text));
        while (m.find()) {
            String body = m.group(1);
            boolean closed = m.group(0).toLowerCase(Locale.ROOT).trim().endsWith(CLOSE);
            JSONObject v = null; boolean ok = false;
            v = strictObject(body); ok = v != null;
            if (!ok) {
                v = repairJson(body);
                if (!closed) { out.broken = true; continue; }       // 닫는 태그도 없고 JSON 도 깨졌다: 토큰 한도로 끊긴 것이다
            }
            if (v == null || v.optString("name", "").isEmpty()) continue;
            if (!closed && !ok) { out.broken = true; continue; }
            String name = v.optString("name").trim();
            JSONObject params = null;
            if (tools != null) for (Tool t : tools) if (t.name().equals(name)) { params = t.parameters(); break; }
            Object a = v.has("arguments") ? v.opt("arguments") : (v.has("args") ? v.opt("args") : v.opt("parameters"));
            out.calls.add(new Call(name, normalizeArgs(a, params)));
        }
        return out;
    }

    /** 글에서 호출 블록(닫히지 않은 꼬리 포함)을 지운 나머지(파이썬 strip_calls). */
    static String strip(String text) {
        return BLOCK.matcher(text == null ? "" : stripSpecial(text)).replaceAll("").trim();
    }

    /** 호출 목록을 모델이 낸 것과 같은 글(&lt;tool_call&gt; 블록 연달아)로. lead 는 호출 앞의 글. */
    static String callsToText(List<JSONObject> calls, String lead) {
        StringBuilder sb = new StringBuilder();
        if (lead != null && !lead.trim().isEmpty()) sb.append(lead.trim()).append("\n");
        for (JSONObject c : calls) {
            try {
                JSONObject o = new JSONObject().put("name", c.optString("name")).put("arguments", c.optJSONObject("args") == null ? new JSONObject() : c.optJSONObject("args"));
                sb.append(OPEN).append(o.toString()).append(CLOSE);
            } catch (JSONException e) { /* 건너뜀 */ }
        }
        return sb.toString();
    }

    /** 도구 결과들을 모델에게 돌려줄 user 메시지 글. 서버가 tool_call_id 를 모델에 넘기지 않으므로 어느 호출의 결과인지 글에 적는다(괄호·대괄호 없이). */
    static String resultMessage(List<String[]> results /* {이름, 인자요약, 결과} */) {
        StringBuilder sb = new StringBuilder("도구 결과:\n");
        boolean first = true;
        for (String[] r : results) {
            if (!first) sb.append("\n\n");
            first = false;
            sb.append(r[0]).append(r[1].isEmpty() ? " 실행 결과" : " 에 " + r[1] + " 를 넣어 실행한 결과").append(":\n").append(r[2]);
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- 스트림 걸러내기

    /**
     * 스트림 조각에서 &lt;tool_call&gt;...&lt;/tool_call&gt; 블록을 걷어내 모으고, 블록 밖 글만 돌려준다.
     * 조각이 어디서 끊겨도(예: '&lt;tool_' + 'call&gt;') 결과가 같다. 닫히지 않은 블록은 flush 후 dangling 에 남는다(끊김 판정용).
     */
    static final class Filter {
        private final StringBuilder buf = new StringBuilder();
        private boolean inside;
        private final StringBuilder block = new StringBuilder();
        final List<String> blocks = new ArrayList<>();
        String dangling = "";

        boolean inside() { return inside; }

        private String held = "";                                   // 특수 토큰의 앞부분일 수 있어 보류 중인 꼬리

        String feed(String chunk) { return stripSpecialHold(feedRaw(chunk)); }

        /** 블록 밖 글에서 특수 토큰을 지운다. 토큰의 앞부분으로 끝나는 꼬리는 다음 조각을 기다리려 보류한다. */
        private String stripSpecialHold(String text) {
            text = held + text; held = "";
            for (String t : SPECIAL) text = text.replace(t, "");
            int max = 0; for (String t : SPECIAL) max = Math.max(max, t.length());
            int keep = 0;
            for (int k = Math.min(max - 1, text.length()); k > 0 && keep == 0; k--) {
                String tail = text.substring(text.length() - k);
                for (String t : SPECIAL) if (t.startsWith(tail)) { keep = k; break; }
            }
            if (keep > 0) { held = text.substring(text.length() - keep); text = text.substring(0, text.length() - keep); }
            return text;
        }

        private String feedRaw(String chunk) {
            buf.append(chunk);
            StringBuilder out = new StringBuilder();
            while (true) {
                String b = buf.toString(), low = b.toLowerCase(Locale.ROOT);
                if (!inside) {
                    int i = low.indexOf(OPEN);
                    if (i >= 0) {
                        out.append(b, 0, i);
                        buf.setLength(0); buf.append(b.substring(i + OPEN.length()));
                        inside = true; block.setLength(0);
                        continue;
                    }
                    int keep = 0;                                     // 꼬리가 '<tool_call>' 의 앞부분일 수 있으면 남겨 둔다
                    for (int k = Math.min(OPEN.length() - 1, low.length()); k > 0; k--) {
                        if (OPEN.startsWith(low.substring(low.length() - k))) { keep = k; break; }
                    }
                    out.append(b, 0, b.length() - keep);
                    buf.setLength(0); buf.append(b.substring(b.length() - keep));
                    break;
                } else {
                    int i = low.indexOf(CLOSE);
                    if (i >= 0) {
                        block.append(b, 0, i);
                        blocks.add(block.toString().trim());
                        buf.setLength(0); buf.append(b.substring(i + CLOSE.length()));
                        inside = false; block.setLength(0);
                        continue;
                    }
                    int keep = 0;
                    for (int k = Math.min(CLOSE.length() - 1, low.length()); k > 0; k--) {
                        if (CLOSE.startsWith(low.substring(low.length() - k))) { keep = k; break; }
                    }
                    block.append(b, 0, b.length() - keep);
                    buf.setLength(0); buf.append(b.substring(b.length() - keep));
                    break;
                }
            }
            return out.toString();
        }

        String flush() {
            String rest = "";
            if (inside) dangling = (block.toString() + buf).trim();
            else rest = stripSpecialHold(buf.toString());
            rest += held;                                            // 끝까지 특수 토큰이 완성되지 않은 꼬리는 그냥 글이다
            held = "";
            buf.setLength(0); block.setLength(0); inside = false;
            return rest;
        }
    }
}
