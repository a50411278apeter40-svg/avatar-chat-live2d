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
        if (text == null || text.isEmpty() || toolNames == null || toolNames.isEmpty()) return false;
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
                i = end + 1;                    // 태그 형식이 아닌 대괄호는 제거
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
