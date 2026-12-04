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
