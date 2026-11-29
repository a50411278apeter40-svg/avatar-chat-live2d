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
        public final String text;
        public final List<Action> actions;
        Segment(String text, List<Action> actions) { this.text = text; this.actions = actions; }
    }

    private static final Pattern TAG_RE = Pattern.compile("\\[(expr|gest|motion):([A-Za-z0-9_\\-]+)(?::([0-9.]+))?\\]");
    private static final Pattern SENT_END_RE = Pattern.compile("(?<=[.!?。！？…~])\\s+|\\n+");
    private static final int MAX_PENDING_TAG = 40;

    private StringBuilder buf = new StringBuilder();
    private String rawTail = "";
    private List<Action> pending = new ArrayList<>();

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
            char c = text.charAt(i);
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
        if (!rawTail.isEmpty()) {
            if (!rawTail.startsWith("[")) buf.append(rawTail);
            rawTail = "";
        }
        drain(true, result);
        if (!pending.isEmpty()) { result.add(new Segment("", pending)); pending = new ArrayList<>(); }
        return result;
    }

    public static String stripTags(String s) {
        return TAG_RE.matcher(s).replaceAll("").replaceAll("\\s+", " ").trim();
    }
}
