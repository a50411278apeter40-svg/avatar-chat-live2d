package com.live2d.demo.chat;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 스트리밍 토큰 -> (문장, 동작 목록). 데스크톱 stream_parser.py 와 같은 규칙.
 * [expr:happy] [gest:nod] 인라인 태그를 뽑아내고 문장 단위로 끊는다. 토큰 경계에서 태그가 잘려도 안전하다.
 */
public class StreamParser {
    public static class Action {
        public final String type;       // "expression" | "gesture"
        public final String name;
        public final double intensity;
        Action(String type, String name, double intensity) { this.type = type; this.name = name; this.intensity = intensity; }
        @Override public String toString() { return type + ":" + name + ":" + intensity; }
    }

    public static class Segment {
        public final String text;               // 말이면 TTS·말풍선에 쓸 문장, 생각이면 생각 풍선에 쓸 글
        public final List<Action> actions;
        public final boolean think;             // true 면 ReAct 추론('[think:...]') — 말하지 않고 생각 풍선에만 보인다
        Segment(String text, List<Action> actions) { this(text, actions, false); }
        Segment(String text, List<Action> actions, boolean think) { this.text = text; this.actions = actions; this.think = think; }
    }

    private static final Pattern TAG_RE = Pattern.compile("\\[(expr|gest|motion):([A-Za-z0-9_\\-]+)(?::([0-9.]+))?\\]");
    private static final Pattern SENT_END_RE = Pattern.compile("(?<=[.!?。！？…~])\\s+|\\n+");
    private static final int MAX_PENDING_TAG = 40;
    private static final String THINK_OPEN = "[think:";
    private static final int MAX_THINK = 1200;          // 생각 하나의 최대 길이(넘으면 거기서 잘라 낸다)
    private static final Pattern THINK_RE = Pattern.compile("\\[think:(?:[^\\[\\]]|\\[[^\\[\\]]*\\])*\\]?", Pattern.DOTALL);

    // ---- ReAct 라벨·자리표시자(파이썬 stream_parser.py 와 같은 규칙. 값은 파이썬에서 그대로 옮겼다)
    //  모델이 프롬프트의 ReAct 예시를 글로 따라 쓰면 '(행동) calculator(1+1)', '[action] datetime_info(...)' 같은 줄이 나온다 → 생각 풍선으로.
    //  '(최종) 답' 은 라벨만 떼고 말한다. '지금 시각은 [time] 입니다' 처럼 도구 결과 전에 지어낸 답은 말하면 깨지므로 생각으로.
    static final String[] REACT_LABELS = {"행동", "관찰", "생각", "action", "observation", "thought", "think", "act", "observe"};
    static final String[] FINAL_LABELS = {"최종", "최종 답", "답", "final", "answer"};
    static final String[] PLACEHOLDER_WORDS = {"time", "date", "datetime", "result", "results", "value", "answer", "output", "response", "data", "weather", "temperature", "temp", "number", "name", "city", "place", "current_time", "current_date", "now", "today", "sum", "total", "count", "price", "amount", "content", "text", "query", "tool_result", "calculation", "location"};
    static final char PLACEHOLDER_MARK = '\u2063';               // 보이지 않는 구분자: 자리표시자가 있던 자리를 문장 안에 표시한다

    private static String alt(String[] words, boolean longestFirst) {
        List<String> w = new ArrayList<>(java.util.Arrays.asList(words));
        if (longestFirst) java.util.Collections.sort(w, new java.util.Comparator<String>() { public int compare(String a, String b) { return b.length() - a.length(); } });
        StringBuilder sb = new StringBuilder();
        for (String x : w) { if (sb.length() > 0) sb.append('|'); sb.append(Pattern.quote(x)); }
        return sb.toString();
    }
    static final Pattern REACT_LABEL_RE = Pattern.compile("^\\s*(?:\\(\\s*(?:" + alt(REACT_LABELS, false) + ")\\s*\\)|\\[\\s*(?:" + alt(REACT_LABELS, false) + ")\\s*\\])\\s*[:：]?", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    static final Pattern FINAL_LABEL_RE = Pattern.compile("^\\s*(?:\\(\\s*(?:" + alt(FINAL_LABELS, false) + ")\\s*\\)|\\[\\s*(?:" + alt(FINAL_LABELS, false) + ")\\s*\\])\\s*[:：]?\\s*", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    static final Pattern PLACEHOLDER_RE = Pattern.compile("\\[\\s*(?:" + alt(PLACEHOLDER_WORDS, true) + ")\\s*\\]", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    // ---- 안전망: 모델이 [think:] 태그 없이 추론·도구 호출을 평문으로 써 버릴 때 말풍선·TTS 로 새지 않게 한다(파이썬 stream_parser.looks_like_reasoning 과 같은 규칙).
    //  A) 도구 호출 문법   : 알려진도구이름(  → 예) datetime_info(action="now")
    //  B) 계획 어투 + 도구 : 알려진 도구 이름이 들어 있고 '해야겠/사용해서/호출/써서/써야' 같은 계획 어투가 함께 있다.
    //  사용자 질문을 되짚는 문장("시간을 묻는 질문이네요")만으로는 정상 대화와 구별이 안 돼 판정하지 않는다(오탐 방지).
    static final String[] PLAN_WORDS = {"해야겠", "사용해서", "사용해야", "사용할게", "사용하겠", "호출", "써서", "써야", "써볼게", "써 볼게", "이용해서", "이용해야", "실행해야", "실행해서", "확인해야겠", "찾아봐야", "찾아봐야겠"};

    private static boolean isNameChar(char c) { return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_'; }

    /** name 이 text 안에 단어로 있는지(앞뒤가 이름 글자가 아님). paren 이면 바로 뒤(공백 허용)에 '(' 가 와야 한다. */
    private static boolean hasName(String text, String name, boolean paren) {
        int from = 0;
        while (true) {
            int i = text.indexOf(name, from);
            if (i < 0) return false;
            from = i + 1;
            if (i > 0 && isNameChar(text.charAt(i - 1))) continue;
            int e = i + name.length();
            if (paren) {
                int k = e; while (k < text.length() && Character.isWhitespace(text.charAt(k))) k++;
                if (k < text.length() && text.charAt(k) == '(') return true;
            } else if (e >= text.length() || !isNameChar(text.charAt(e))) return true;
        }
    }

    /** 말이 아니라 추론·도구 계획·도구 호출 글이면 true. toolNames: 이 앱에 등록된 도구 이름들. */
    public static boolean looksLikeReasoning(String text, java.util.Collection<String> toolNames) {
        if (text == null || text.isEmpty()) return false;
        if (REACT_LABEL_RE.matcher(text).find()) return true;           // (행동)/(관찰)/(생각)/[action] 같은 ReAct 라벨로 시작
        if (toolNames == null || toolNames.isEmpty()) return false;
        boolean mentioned = false;
        for (String n : toolNames) {
            if (n == null || n.isEmpty()) continue;
            if (hasName(text, n, true)) return true;                 // A
            if (!mentioned && hasName(text, n, false)) mentioned = true;
        }
        if (mentioned) for (String w : PLAN_WORDS) if (text.contains(w)) return true;   // B
        return false;
    }

    /** 생각으로 돌린 문장에 붙었던 표정·동작을 다음 말 문장에 붙이도록 되돌려 놓는다. */
    public void addPending(List<Action> actions) { pending.addAll(actions); }

    // ---- '[이름(인자)]' 처럼 도구 호출을 대괄호로 감싸 글로 쓴 것(파이썬 stream_parser._bracket_call_head 등과 같은 동작)
    //  지우지 않고 통째로 남겨 '도구 흉내' 문장으로 판정한다. 안의 '[ ]' 쌍과 따옴표 속 글자는 짝 세기에서 건너뛴다.
    static final int MAX_TOOLCALL_BRACKET = 600;

    private static boolean isBlank(char ch) { return ch == ' ' || ch == '\t'; }

    /** text[i] 가 '[' 이고 바로 뒤가 '알려진도구이름(' 인가. */
    boolean bracketCallHead(String text, int i) {
        if (toolNames.isEmpty()) return false;
        int j = i + 1;
        while (j < text.length() && isBlank(text.charAt(j))) j++;
        for (String n : toolNames) {
            if (n == null || n.isEmpty() || !text.startsWith(n, j)) continue;
            int k = j + n.length();
            while (k < text.length() && isBlank(text.charAt(k))) k++;
            if (k < text.length() && text.charAt(k) == '(') return true;
        }
        return false;
    }

    /** 아직 다 안 온 '[cl' 같은 꼬리가 도구 호출 머리일 가능성이 있는가(스트리밍 중 잘려 들어온 경우). */
    boolean bracketCallMaybeHead(String text, int i) {
        if (toolNames.isEmpty()) return false;
        int a = i + 1;
        while (a < text.length() && isBlank(text.charAt(a))) a++;
        String frag = text.substring(a);
        if (frag.indexOf('(') >= 0 || frag.indexOf('[') >= 0 || frag.indexOf(']') >= 0) return false;       // 이미 '(' 가 왔거나 새 '[' 가 시작됐으면 '아직 머리가 오는 중' 이 아니다(조각 크기에 따라 결과가 달라지지 않게)
        for (String n : toolNames) if (n != null && !n.isEmpty() && n.startsWith(frag)) return true;
        return false;
    }

    /** '[도구이름' 까지만 쓰고 '(' 없이 다음 '[' 가 시작된 깨진 형태인가. */
    boolean brokenBracketHead(String text, int i) {
        if (toolNames.isEmpty()) return false;
        int j = text.indexOf('[', i + 1);
        if (j == -1) return false;
        int a = i + 1, b = j;
        while (a < b && isBlank(text.charAt(a))) a++;
        while (b > a && isBlank(text.charAt(b - 1))) b--;
        String frag = text.substring(a, b);
        if (frag.isEmpty() || frag.indexOf('(') >= 0 || frag.indexOf(']') >= 0) return false;
        for (String n : toolNames) if (n != null && !n.isEmpty() && n.startsWith(frag)) return true;
        return false;
    }

    /** text[i]=='[' 에 짝이 맞는 ']' 의 위치(없으면 -1). */
    static int matchCloseBracket(String text, int i) {
        int depth = 0; char quote = 0;
        for (int j = i; j < text.length(); j++) {
            char ch = text.charAt(j);
            if (quote != 0) {
                if (ch == '\\') { j++; continue; }
                if (ch == quote) quote = 0;
            } else if (ch == '"' || ch == '\'') quote = ch;
            else if (ch == '[') depth++;
            else if (ch == ']') { depth--; if (depth == 0) return j; }
        }
        return -1;
    }

    // '(행동) calculator(1+1)' / '[click_element(selector="x")]' / 'calculator(expression="1+1")' 처럼, 한 줄 전체가 도구 호출 모양 글인가.
    // 저장된 옛 대화에서 모델이 또 따라 쓰지 않도록 걸러 낼 때 쓴다(도구 이름 목록 없이 모양만 본다). 줄 전체가 그 모양일 때만 참이라 '함수 f(x) 를 보세요' 같은 정상 글은 건드리지 않는다.
    private static final Pattern FAKE_CALL_HEAD_RE = Pattern.compile(
            "^\\s*(?:\\(\\s*(?:행동|관찰|생각|action|observation|thought|act|observe)\\s*\\)|\\[\\s*(?:action|act)\\s*\\])?\\s*\\[?\\s*[A-Za-z_][A-Za-z0-9_]*\\s*\\(",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    /** 한 줄 전체가 도구 호출 모양인가: 머리('[라벨] [이름(')가 있고, 괄호 짝이 맞게 닫힌 뒤 ']' 와 공백 말고 아무 글도 없다. 따옴표 속 괄호는 건너뛴다. */
    static boolean isFakeCallLine(String line) {
        Matcher m = FAKE_CALL_HEAD_RE.matcher(line);
        if (!m.find()) return false;
        int depth = 1; char quote = 0; int j = m.end();
        for (; j < line.length() && depth > 0; j++) {
            char ch = line.charAt(j);
            if (quote != 0) { if (ch == '\\') { j++; continue; } if (ch == quote) quote = 0; }
            else if (ch == '"' || ch == '\'') quote = ch;
            else if (ch == '(') depth++;
            else if (ch == ')') depth--;
        }
        if (depth != 0) return false;
        String rest = line.substring(j).trim();
        return rest.isEmpty() || rest.equals("]");
    }

    /** text 의 모든 비어 있지 않은 줄이 도구 호출 모양 글이면 true (정상 글이 하나라도 섞이면 false). 저장된 옛 대화에서 모델이 또 따라 쓰지 않게 걸러 낼 때 쓴다. */
    public static boolean isOnlyFakeToolCalls(String text) {
        if (text == null) return false;
        boolean any = false;
        for (String line : text.split("\\n")) {
            if (line.trim().isEmpty()) continue;
            if (!isFakeCallLine(line)) return false;
            any = true;
        }
        return any;
    }

    private java.util.Collection<String> toolNames = new ArrayList<>();
    public StreamParser() { }
    public StreamParser(java.util.Collection<String> toolNames) { this.toolNames = toolNames == null ? new ArrayList<String>() : new ArrayList<>(toolNames); }

    private StringBuilder buf = new StringBuilder();
    private String rawTail = "";
    private List<Action> pending = new ArrayList<>();
    private StringBuilder thinkBuf = null;              // null 이면 생각 밖, 아니면 '[think:' 이후를 모으는 중
    private int thinkDepth = 0;                         // 생각 안에서 열린 '[' 의 수(짝이 맞는 ']' 는 생각의 글자)

    private static Action toAction(String kind, String name, String val) {
        Double inten = null;
        if (val != null && !val.isEmpty()) { try { inten = Double.parseDouble(val); } catch (NumberFormatException ignore) { } }
        if (kind.equals("expr")) return new Action("expression", name, inten != null ? inten : 0.7);
        if (kind.equals("gest")) return new Action("gesture", name, inten != null ? inten : 0.6);
        return new Action("motion", name, inten != null ? inten : 0);
    }

    public List<Segment> feed(String chunk) {
        List<Segment> result = new ArrayList<>();
        String text = rawTail + chunk;
        rawTail = "";
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < text.length()) {
            // --- 생각을 모으는 중: 짝이 없는 ']' 까지 전부 생각의 글자
            if (thinkBuf != null) {
                boolean closed = false;
                int j = i;
                while (j < text.length()) {
                    char ch = text.charAt(j);
                    if (ch == '[') thinkDepth++;
                    else if (ch == ']') { if (thinkDepth == 0) { closed = true; break; } thinkDepth--; }
                    j++;
                }
                thinkBuf.append(text, i, j);
                if (!closed) {
                    i = text.length();
                    if (thinkBuf.length() > MAX_THINK) emitThink(result);
                    break;
                }
                i = j + 1;
                emitThink(result);
                continue;
            }
            char c = text.charAt(i);
            if (c == '[' && text.startsWith(THINK_OPEN, i)) {
                // 말 문장이 진행 중이면 먼저 확정해서, 생각이 말 사이에 끼어도 순서가 지켜지게 한다
                buf.append(out); out.setLength(0);
                if (buf.toString().trim().length() > 0) drain(true, result);
                thinkBuf = new StringBuilder();
                thinkDepth = 0;
                i += THINK_OPEN.length();
                continue;
            }
            if (c == '[' && text.length() - i < THINK_OPEN.length() && THINK_OPEN.startsWith(text.substring(i))) {
                rawTail = text.substring(i);                            // "[thi" 처럼 태그 이름이 잘려 들어옴
                break;
            }
            if (c == '[' && bracketCallMaybeHead(text, i)) {
                rawTail = text.substring(i); break;                                  // '[click_el' 처럼 도구 호출 머리가 아직 오는 중: 다음 조각을 기다린다(조각 경계에 상관없이 같은 결과가 되게)
            }
            if (c == '[' && brokenBracketHead(text, i)) {
                i = text.indexOf('[', i + 1);                                          // '[click_element[...' 처럼 머리를 쓰다 말고 새 '[' 가 시작됐다: 깨진 대괄호이니 그 조각은 말로 흘리지 않고 버린다
                continue;
            }
            if (c == '[' && bracketCallHead(text, i)) {
                // '[click_element(selector="a[href]")]' 처럼 도구 호출을 대괄호로 감싸 글로 쓴 것: 지우지 말고 통째로 남겨 '도구 흉내' 문장으로 판정한다
                int end = matchCloseBracket(text, i);
                if (end == -1) {
                    if (text.length() - i <= MAX_TOOLCALL_BRACKET) { rawTail = text.substring(i); break; }     // 아직 닫는 ']' 가 안 왔다: 다음 조각을 기다린다
                    out.append(c); i++; continue;                                                                // 너무 길면 포기하고 글자로 흘린다
                }
                out.append(text.substring(i + 1, end).trim());
                i = end + 1;
                continue;
            }
            if (c == '[') {
                int end = text.indexOf(']', i);
                if (end == -1) {
                    if (text.length() - i <= MAX_PENDING_TAG) { rawTail = text.substring(i); break; }
                    out.append(c); i++; continue;
                }
                Matcher m = TAG_RE.matcher(text.substring(i, end + 1));
                if (m.matches()) {
                    buf.append(out); out.setLength(0);
                    if (buf.toString().trim().length() > 0) drain(true, result);
                    pending.add(toAction(m.group(1), m.group(2), m.group(3)));
                    i = end + 1;
                    continue;
                }
                String raw = text.substring(i, end + 1);
                if (REACT_LABEL_RE.matcher(raw).find() || FINAL_LABEL_RE.matcher(raw).find()) out.append(raw);     // '[action]' 같은 ReAct 라벨은 남겨 그 문장이 생각으로 가게 한다
                else if (PLACEHOLDER_RE.matcher(raw).matches()) out.append(PLACEHOLDER_MARK);                      // '[time]' 자리표시자: 표식을 남겨 그 문장을 말하지 않고 생각으로 돌린다
                i = end + 1;                    // 그 밖의 대괄호는 제거(모델이 만든 가짜 동작 태그 [smile] 등)
                continue;
            }
            out.append(c); i++;
        }
        buf.append(out);
        drain(false, result);
        return result;
    }

    private void emitThink(List<Segment> result) {
        String t = thinkBuf == null ? "" : thinkBuf.toString().replaceAll("\\s+", " ").trim();
        thinkBuf = null;
        thinkDepth = 0;
        if (!t.isEmpty()) result.add(new Segment(t, new ArrayList<Action>(), true));
    }

    private void drain(boolean force, List<Segment> result) {
        while (true) {
            Matcher m = SENT_END_RE.matcher(buf);
            if (!m.find()) break;
            String sent = buf.substring(0, m.start());
            String rest = buf.substring(m.end());
            buf = new StringBuilder(rest);
            Segment seg = make(sent);
            if (seg != null) result.add(seg);
        }
        if (force && buf.toString().trim().length() > 0) {
            Segment seg = make(buf.toString());
            buf = new StringBuilder();
            if (seg != null) result.add(seg);
        }
    }

    private Segment make(String text) {
        text = text.replaceAll("\\s+", " ").trim();
        if (text.isEmpty()) return null;
        Matcher fm = FINAL_LABEL_RE.matcher(text);                           // '(최종) ...' 은 라벨만 떼고 말한다
        if (fm.find()) { String rest = text.substring(fm.end()).trim(); if (!rest.isEmpty()) text = rest; }
        if (text.indexOf(PLACEHOLDER_MARK) >= 0)                              // 도구 결과를 받기 전에 지어낸 답('지금 시각은 [time] 입니다.'): 말하면 문장이 깨지므로 생각으로
            return new Segment(text.replace(String.valueOf(PLACEHOLDER_MARK), "[…]"), new ArrayList<Action>(), true);
        if (looksLikeReasoning(text, toolNames)) return new Segment(text, new ArrayList<Action>(), true);   // [think:] 없이 평문으로 추론했다: 말하지 않고 생각 풍선으로(이 문장에 붙을 동작은 다음 말 문장을 위해 남겨 둔다)
        Segment s = new Segment(text, pending);
        pending = new ArrayList<>();
        return s;
    }

    public List<Segment> flush() {
        List<Segment> result = new ArrayList<>();
        if (thinkBuf != null) emitThink(result);           // ']' 없이 끝난 생각도 버리지 않고 보여 준다
        if (!rawTail.isEmpty()) {
            if (!rawTail.startsWith("[")) buf.append(rawTail);
            rawTail = "";
        }
        drain(true, result);
        if (!pending.isEmpty()) { result.add(new Segment("", pending)); pending = new ArrayList<>(); }
        return result;
    }

    /** 문자열 전체를 한 번에 넣고 남은 것까지 모두 꺼낸다(고정 문구 처리용). */
    public List<Segment> feedAll(String text) {
        List<Segment> out = new ArrayList<>(feed(text));
        out.addAll(flush());
        return out;
    }

    public static String stripTags(String s) {
        return TAG_RE.matcher(THINK_RE.matcher(s).replaceAll("")).replaceAll("").replaceAll("\\s+", " ").trim();
    }
}
