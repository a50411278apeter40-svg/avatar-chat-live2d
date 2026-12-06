package com.live2d.demo.chat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** 대화기록 저장/복원. log.jsonl(전체, 추가만) + state.json(모델에 보낼 요약+최근 대화, 원자적 교체). */
public class ChatStore {
    private final File dir;
    private final File log;
    private final File state;
    public String summary = "";
    public final List<GeminiClient.Message> messages = new ArrayList<>();

    public static final int MAX_CHARS = 24000;      // 이 길이를 넘으면 오래된 대화를 요약으로 접는다
    public static final int KEEP_TURNS = 4;         // 요약하지 않고 원문 유지할 최근 사용자 발화 수

    public ChatStore(File dir) {
        this.dir = dir;
        dir.mkdirs();
        this.log = new File(dir, "log.jsonl");
        this.state = new File(dir, "state.json");
    }

    public synchronized void load() {
        messages.clear();
        summary = "";
        try {
            if (state.exists()) {
                JSONObject o = new JSONObject(new String(Files.readAllBytes(state.toPath()), StandardCharsets.UTF_8));
                summary = o.optString("summary", "");
                JSONArray a = o.optJSONArray("messages");
                if (a != null) for (int i = 0; i < a.length(); i++) {
                    JSONObject m = a.getJSONObject(i);
                    messages.add(withAtts(new GeminiClient.Message(m.getString("role"), m.getString("text")), m.optJSONArray("atts")));
                }
                normalize();
                return;
            }
        } catch (Exception ignore) { /* 깨졌으면 로그에서 복구 */ }
        recoverFromLog();
    }

    private void recoverFromLog() {
        try {
            if (!log.exists()) return;
            List<String> lines = Files.readAllLines(log.toPath(), StandardCharsets.UTF_8);
            List<GeminiClient.Message> all = new ArrayList<>();
            for (String ln : lines) {
                try { JSONObject m = new JSONObject(ln); all.add(withAtts(new GeminiClient.Message(m.getString("role"), m.getString("text")), m.optJSONArray("atts"))); }
                catch (Exception ignore) { }
            }
            int from = Math.max(0, all.size() - 40);
            messages.addAll(all.subList(from, all.size()));
            normalize();
        } catch (IOException ignore) { }
    }

    /** Gemini 는 'user 로 시작하고 user/model 이 번갈아' 와야 한다. 어긋난 부분을 정리한다. */
    synchronized void normalize() {
        List<GeminiClient.Message> out = new ArrayList<>();
        for (GeminiClient.Message m : messages) {
            if ((m.text == null || m.text.trim().isEmpty()) && m.atts.isEmpty()) continue;
            if (out.isEmpty()) { if (!m.role.equals("user")) continue; out.add(m); continue; }
            GeminiClient.Message last = out.get(out.size() - 1);
            if (last.role.equals(m.role)) {      // 같은 역할이 연속이면 합친다(첨부도 함께)
                GeminiClient.Message merged = new GeminiClient.Message(m.role, last.text + "\n" + m.text);
                merged.atts.addAll(last.atts); merged.atts.addAll(m.atts);
                out.set(out.size() - 1, merged);
            } else out.add(m);
        }
        messages.clear();
        messages.addAll(out);
    }

    public synchronized void add(String role, String text) { add(role, text, null); }

    /** 첨부가 있으면 메타(이름·경로·종류·크기)만 로그에 남긴다. 파일 내용은 대화 폴더 files/ 에 있다. */
    public synchronized void add(String role, String text, List<JSONObject> atts) {
        GeminiClient.Message m = new GeminiClient.Message(role, text);
        if (atts != null) m.atts.addAll(atts);
        messages.add(m);
        try (FileOutputStream f = new FileOutputStream(log, true)) {
            JSONObject o = new JSONObject().put("t", System.currentTimeMillis()).put("role", role).put("text", text);
            if (atts != null && !atts.isEmpty()) o.put("atts", new JSONArray(atts));
            f.write((o.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignore) { }
    }

    private static GeminiClient.Message withAtts(GeminiClient.Message m, JSONArray a) {
        if (a != null) for (int i = 0; i < a.length(); i++) { JSONObject x = a.optJSONObject(i); if (x != null) m.atts.add(x); }
        return m;
    }

    public synchronized void save() {
        try {
            JSONArray a = new JSONArray();
            for (GeminiClient.Message m : messages) {
                JSONObject o = new JSONObject().put("role", m.role).put("text", m.text);
                if (!m.atts.isEmpty()) o.put("atts", new JSONArray(m.atts));
                a.put(o);
            }
            File tmp = new File(dir, "state.json.tmp");
            Files.write(tmp.toPath(), new JSONObject().put("summary", summary).put("messages", a).toString().getBytes(StandardCharsets.UTF_8));
            Files.move(tmp.toPath(), state.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception ignore) { }
    }

    public synchronized int chars() {
        int n = summary.length();
        for (GeminiClient.Message m : messages) n += m.text.length();
        return n;
    }

    /** 모델에 보낼 대화: 요약이 있으면 맨 앞에 요약 한 쌍(user/model)을 붙인다. */
    public synchronized List<GeminiClient.Message> forModel() {
        List<GeminiClient.Message> out = new ArrayList<>();
        if (!summary.isEmpty()) {
            out.add(new GeminiClient.Message("user", "[이전 대화 요약]\n" + summary));
            out.add(new GeminiClient.Message("model", "네, 이전 대화 내용을 기억하고 있어요."));
        }
        // 첨부가 있는 사용자 메시지 중 가장 최근 KEEP_ATT_TURNS 개만 실제 내용(이미지·소리 등)을 보낸다.
        // 오래된 것은 '이름만 있는 글자'로 줄여, 긴 대화에서 요청이 계속 커지지 않게 한다. AI 는 필요하면 도구로 다시 읽는다.
        int withAtts = 0;
        for (GeminiClient.Message m : messages) if (m.role.equals("user") && !m.atts.isEmpty()) withAtts++;
        int seen = 0;
        for (GeminiClient.Message m : messages) {
            // 옛 대화에 저장된 '[click_element(...)]' 같은 도구 흉내 글은 모델에게 그대로 보이면 또 따라 쓴다: 모델에게는 정상 문구로 바꿔 보인다(저장 파일은 그대로)
            if (m.role.equals("model") && m.rawParts == null && StreamParser.isOnlyFakeToolCalls(m.text)) { out.add(new GeminiClient.Message("model", "(도구를 사용했어요)")); continue; }
            if (m.atts.isEmpty() || !m.role.equals("user")) { out.add(m); continue; }
            seen++;
            if (withAtts - seen < KEEP_ATT_TURNS) {
                out.add(new GeminiClient.Message(m.role, Attachments.messageParts(m.text, m.atts, decoder)));
            } else {
                StringBuilder sb = new StringBuilder(m.text == null ? "" : m.text);
                sb.append("\n[예전에 올린 파일:");
                for (JSONObject a : m.atts) sb.append(' ').append(Attachments.describe(a));
                sb.append(" — 내용이 필요하면 read_uploaded_file 도구로 다시 읽을 수 있어요]");
                out.add(new GeminiClient.Message(m.role, sb.toString()));
            }
        }
        return out;
    }

    public static final int KEEP_ATT_TURNS = 2;

    /** 영상·PDF 변환기(안드로이드 구현). */
    public volatile Attachments.MediaDecoder decoder;

    public synchronized boolean needsSummary() {
        int users = 0;
        for (GeminiClient.Message m : messages) if (m.role.equals("user")) users++;
        return chars() > MAX_CHARS && users > KEEP_TURNS;
    }

    /** 요약 대상(오래된 부분)의 텍스트와 경계 인덱스를 돌려준다. 경계는 항상 user 발화 앞이다. */
    public synchronized int[] summaryCut() {
        List<Integer> starts = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) if (messages.get(i).role.equals("user")) starts.add(i);
        if (starts.size() <= KEEP_TURNS) return new int[]{0};
        return new int[]{starts.get(starts.size() - KEEP_TURNS)};
    }

    public synchronized String transcript(int upTo) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < upTo && i < messages.size(); i++) {
            GeminiClient.Message m = messages.get(i);
            String t = m.text.length() > 700 ? m.text.substring(0, 700) : m.text;
            sb.append(m.role.equals("user") ? "사용자: " : "AI: ").append(t).append("\n");
        }
        return sb.toString();
    }

    public synchronized void applySummary(String newSummary, int upTo) {
        if (newSummary == null || newSummary.trim().isEmpty() || upTo <= 0 || upTo > messages.size()) return;
        summary = newSummary.length() > 3500 ? newSummary.substring(newSummary.length() - 3500) : newSummary;
        List<GeminiClient.Message> rest = new ArrayList<>(messages.subList(upTo, messages.size()));
        messages.clear();
        messages.addAll(rest);
        normalize();
        save();
    }

    /** 응답을 못 받았을 때 마지막 사용자 발화를 기록(상태)에서 뺀다. 로그에는 남는다. */
    public synchronized void removeLastIfUser() {
        if (!messages.isEmpty() && messages.get(messages.size() - 1).role.equals("user")) messages.remove(messages.size() - 1);
    }

    public synchronized void clear() {
        summary = "";
        messages.clear();
        save();
    }
}
