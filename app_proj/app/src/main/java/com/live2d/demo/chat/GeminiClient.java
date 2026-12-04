package com.live2d.demo.chat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Gemini REST 스트리밍(SSE) 클라이언트. 외부 라이브러리 없이 HttpURLConnection 만 사용한다. */
public class GeminiClient {
    public interface Listener {
        void onToken(String text);          // 응답 조각이 올 때마다 (백그라운드 스레드)
    }

    public static class Message {
        public final String role;           // "user" | "model"
        public final String text;
        /** 있으면 text 대신 이 파트 배열을 그대로 보낸다(함수 호출/응답, thoughtSignature 등 원본 보존). */
        public final JSONArray rawParts;
        /** 이 메시지에 올린 파일의 메타(이름·경로·종류·크기). 모델에 보낼 때 ChatStore 가 파트로 바꾼다. */
        public final java.util.List<JSONObject> atts = new java.util.ArrayList<>();
        public Message(String role, String text) { this.role = role; this.text = text; this.rawParts = null; }
        public Message(String role, JSONArray rawParts) { this.role = role; this.text = ""; this.rawParts = rawParts; }
    }

    /** 도구를 포함한 한 번의 모델 호출 결과. */
    public static class Turn {
        public final String text;                 // 모델이 말한 글(태그 포함)
        public final JSONArray modelParts;        // 모델 응답의 파트 원본(함수 호출이 있으면 그대로 다음 요청에 넣는다)
        public final java.util.List<JSONObject> calls = new java.util.ArrayList<>();   // {name,args,id}
        Turn(String text, JSONArray parts) { this.text = text; this.modelParts = parts; }
    }

    private final String apiKey;
    private final String model;
    /** 테스트에서 모의 서버로 바꿀 수 있게 열어 둔다. 기본값은 실제 Gemini 주소. */
    public static String baseUrl = "https://generativelanguage.googleapis.com";
    private volatile HttpURLConnection current;
    private volatile boolean cancelled;

    public GeminiClient(String apiKey, String model) {
        this.apiKey = apiKey;
        this.model = model;
    }

    public void cancel() {
        cancelled = true;
        HttpURLConnection c = current;
        if (c != null) c.disconnect();
    }

    /** 요청 본문 생성 (테스트 가능하도록 분리). */
    /** 테스트용: 도구 선언이 들어간 실제 요청 본문. */
    public static String buildBodyForTest(String sys, List<Message> h, List<Tool> tools) throws JSONException { return buildBody(sys, h, 0.9, tools); }

    static String buildBody(String systemPrompt, List<Message> history, double temperature) throws JSONException {
        return buildBody(systemPrompt, history, temperature, null);
    }

    static String buildBody(String systemPrompt, List<Message> history, double temperature, List<Tool> tools) throws JSONException {
        JSONObject body = new JSONObject();
        body.put("systemInstruction", new JSONObject().put("parts", new JSONArray().put(new JSONObject().put("text", systemPrompt))));
        JSONArray contents = new JSONArray();
        for (Message m : history) {
            JSONArray parts = m.rawParts != null ? m.rawParts : new JSONArray().put(new JSONObject().put("text", m.text));
            contents.put(new JSONObject().put("role", m.role).put("parts", parts));
        }
        body.put("contents", contents);
        // 대화용 아바타라 깊은 추론이 필요 없다. Gemma 4/Gemini 의 '생각' 단계를 최소로 줄여 첫 글자가 나오기까지의 지연을 줄인다.
        body.put("generationConfig", new JSONObject().put("temperature", temperature)
                .put("thinkingConfig", new JSONObject().put("thinkingLevel", "minimal")));
        if (tools != null && !tools.isEmpty()) {
            JSONArray decls = new JSONArray();
            for (Tool t : tools) {
                JSONObject d = new JSONObject().put("name", t.name()).put("description", t.description());
                JSONObject p = t.parameters();
                if (p != null && p.optJSONObject("properties") != null && p.optJSONObject("properties").length() > 0) d.put("parameters", p);
                decls.put(d);
            }
            body.put("tools", new JSONArray().put(new JSONObject().put("functionDeclarations", decls)));
        }
        return body.toString();
    }

    /** SSE 한 줄("data: {...}")에서 텍스트 조각을 꺼낸다. 없으면 null. (테스트 가능하도록 분리) */
    static String parseSseLine(String line) throws JSONException {
        if (line == null || !line.startsWith("data:")) return null;
        String json = line.substring(5).trim();
        if (json.isEmpty() || json.equals("[DONE]")) return null;
        JSONObject o = new JSONObject(json);
        JSONArray cands = o.optJSONArray("candidates");
        if (cands == null || cands.length() == 0) {
            JSONObject fb = o.optJSONObject("promptFeedback");
            if (fb != null && fb.has("blockReason")) return "\u0000BLOCKED:" + fb.optString("blockReason");
            return null;
        }
        JSONObject content = cands.getJSONObject(0).optJSONObject("content");
        if (content == null) return null;
        JSONArray parts = content.optJSONArray("parts");
        if (parts == null) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length(); i++) {
            JSONObject p = parts.getJSONObject(i);
            if (p.optBoolean("thought", false)) continue;     // 생각 요약은 말하지 않는다
            sb.append(p.optString("text", ""));
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** 스트리밍 호출. 전체 응답 텍스트를 돌려준다. 오류는 IOException 으로 던진다(메시지는 사용자에게 보여줄 수 있는 한국어). */
    public String stream(String systemPrompt, List<Message> history, Listener l) throws IOException {
        cancelled = false;
        HttpURLConnection c = null;
        try {
            URL url = new URL(baseUrl + "/v1beta/models/" + model
                    + ":streamGenerateContent?alt=sse");
            c = (HttpURLConnection) url.openConnection();
            current = c;
            c.setRequestMethod("POST");
            c.setConnectTimeout(15000);
            c.setReadTimeout(60000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setRequestProperty("x-goog-api-key", apiKey);          // 키는 URL 이 아니라 헤더로 보낸다(로그 유출 방지)
            byte[] bytes;
            try { bytes = buildBody(systemPrompt, history, 0.9).getBytes(StandardCharsets.UTF_8); }
            catch (JSONException e) { throw new IOException("요청을 만들지 못했어요: " + e.getMessage()); }
            try (OutputStream os = c.getOutputStream()) { os.write(bytes); }

            int code = c.getResponseCode();
            if (code != 200) {
                String err = readAll(c.getErrorStream());
                throw new IOException(friendlyError(code, err));
            }
            StringBuilder all = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (cancelled) break;
                    String t;
                    try { t = parseSseLine(line); } catch (JSONException e) { continue; }
                    if (t == null) continue;
                    if (t.startsWith("\u0000BLOCKED:")) throw new IOException("안전 정책 때문에 답할 수 없는 요청이에요. (" + t.substring(9) + ")");
                    all.append(t);
                    if (l != null) l.onToken(t);
                }
            }
            return all.toString();
        } catch (java.net.UnknownHostException | java.net.SocketTimeoutException | java.net.ConnectException e) {
            throw new IOException("인터넷에 연결할 수 없어요. 네트워크를 확인해 주세요.");
        } finally {
            current = null;
            if (c != null) c.disconnect();
        }
    }


    /**
     * 도구를 쓸 수 있는 스트리밍 호출 한 번. 텍스트 조각은 listener 로 바로 흘리고,
     * 응답의 파트 원본(함수 호출·thoughtSignature 포함)을 모아 Turn 으로 돌려준다.
     * 함수 호출이 있으면 turn.calls 가 비어 있지 않다.
     */
    public Turn streamTurn(String systemPrompt, List<Message> history, List<Tool> tools, Listener l) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return streamTurnOnce(systemPrompt, history, tools, l);
            } catch (IOException e) {
                last = e;
                String m = String.valueOf(e.getMessage());
                boolean transientServer = m.contains("Gemini 서버에 문제가 있어요(HTTP 500")
                        || m.contains("HTTP 502") || m.contains("HTTP 503") || m.contains("HTTP 504");
                if (!transientServer || cancelled || attempt == 2) throw e;
                try { Thread.sleep(1500L * (attempt + 1)); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); throw e; }
            }
        }
        throw last;
    }

    private Turn streamTurnOnce(String systemPrompt, List<Message> history, List<Tool> tools, Listener l) throws IOException {
        cancelled = false;
        HttpURLConnection c = null;
        try {
            URL url = new URL(baseUrl + "/v1beta/models/" + model + ":streamGenerateContent?alt=sse");
            c = (HttpURLConnection) url.openConnection();
            current = c;
            c.setRequestMethod("POST");
            c.setConnectTimeout(15000);
            c.setReadTimeout(90000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setRequestProperty("x-goog-api-key", apiKey);
            byte[] bytes;
            try { bytes = buildBody(systemPrompt, history, 0.9, tools).getBytes(StandardCharsets.UTF_8); }
            catch (JSONException e) { throw new IOException("요청을 만들지 못했어요: " + e.getMessage()); }
            try (OutputStream os = c.getOutputStream()) { os.write(bytes); }
            int code = c.getResponseCode();
            if (code != 200) throw new IOException(friendlyError(code, readAll(c.getErrorStream())));

            StringBuilder text = new StringBuilder();
            JSONArray parts = new JSONArray();
            Turn[] holder = new Turn[1];
            try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (cancelled) break;
                    if (!line.startsWith("data:")) continue;
                    String json = line.substring(5).trim();
                    if (json.isEmpty() || json.equals("[DONE]")) continue;
                    JSONObject o;
                    try { o = new JSONObject(json); } catch (JSONException e) { continue; }
                    JSONArray cands = o.optJSONArray("candidates");
                    if (cands == null || cands.length() == 0) {
                        JSONObject fb = o.optJSONObject("promptFeedback");
                        if (fb != null && fb.has("blockReason")) throw new IOException("안전 정책 때문에 답할 수 없는 요청이에요. (" + fb.optString("blockReason") + ")");
                        continue;
                    }
                    JSONObject content = cands.getJSONObject(0).optJSONObject("content");
                    if (content == null) continue;
                    JSONArray ps = content.optJSONArray("parts");
                    if (ps == null) continue;
                    for (int i = 0; i < ps.length(); i++) {
                        JSONObject part = ps.getJSONObject(i);
                        if (part.optBoolean("thought", false) && !part.has("functionCall")) { parts.put(part); continue; }   // 생각 요약은 말하지 않되 보존
                        parts.put(part);
                        if (part.has("text") && !part.optBoolean("thought", false)) {
                            String t = part.optString("text", "");
                            if (!t.isEmpty()) { text.append(t); if (l != null) l.onToken(t); }
                        }
                    }
                }
            } catch (JSONException e) {
                throw new IOException("응답을 읽지 못했어요: " + e.getMessage());
            }
            Turn turn = new Turn(text.toString(), mergeTextParts(parts));
            for (int i = 0; i < turn.modelParts.length(); i++) {
                JSONObject part = turn.modelParts.optJSONObject(i);
                if (part != null && part.has("functionCall")) {
                    JSONObject fc = part.optJSONObject("functionCall");
                    if (fc != null) turn.calls.add(fc);
                }
            }
            return turn;
        } catch (java.net.UnknownHostException | java.net.SocketTimeoutException | java.net.ConnectException e) {
            throw new IOException("인터넷에 연결할 수 없어요. 네트워크를 확인해 주세요.");
        } finally {
            current = null;
            if (c != null) c.disconnect();
        }
    }

    /** 스트리밍으로 잘게 나뉜 텍스트 파트를 이어 붙인다. 서명(thoughtSignature)이 달린 파트와 함수 호출 파트는 그대로 둔다. */
    static JSONArray mergeTextParts(JSONArray parts) throws IOException {
        try {
            JSONArray out = new JSONArray();
            JSONObject pending = null;
            for (int i = 0; i < parts.length(); i++) {
                JSONObject p = parts.getJSONObject(i);
                boolean plain = p.has("text") && !p.optBoolean("thought", false) && !p.has("functionCall");
                if (plain) {
                    if (pending != null) {
                        pending.put("text", pending.getString("text") + p.getString("text"));
                        // 뒤 조각에 서명이 붙어 오면 합친 파트가 그 서명을 갖도록 한다
                        for (java.util.Iterator<String> it = p.keys(); it.hasNext(); ) { String k = it.next(); if (!k.equals("text")) pending.put(k, p.get(k)); }
                    } else pending = new JSONObject(p.toString());
                } else {
                    if (pending != null) { out.put(pending); pending = null; }
                    out.put(p);
                }
            }
            if (pending != null) out.put(pending);
            return out;
        } catch (JSONException e) { throw new IOException("응답 정리 실패: " + e.getMessage()); }
    }

    /**
     * 도구 호출 루프: 모델이 함수를 부르면 실행해서 결과를 돌려주고, 최종 텍스트가 나올 때까지 반복(최대 maxRounds).
     * history 는 호출 도중 새로 생긴 모델/함수응답 메시지가 추가된 채로 남는다(호출자가 저장).
     */
    public String runWithTools(String systemPrompt, List<Message> history, List<Tool> tools, int maxRounds,
                               Listener l, ToolObserver obs) throws IOException {
        StringBuilder all = new StringBuilder();
        java.util.Map<String, Tool> byName = new java.util.HashMap<>();
        for (Tool t : tools) byName.put(t.name(), t);
        java.util.List<String> recent = new java.util.ArrayList<>();        // 같은 호출 반복 감지
        for (int round = 0; round < maxRounds; round++) {
            Turn turn = streamTurn(systemPrompt, history, tools, l);
            all.append(turn.text);
            if (turn.calls.isEmpty()) return all.toString();
            // 모델 파트 원본(함수 호출 + 서명)을 그대로 대화에 추가
            history.add(new Message("model", turn.modelParts));
            JSONArray responses = new JSONArray();
            // 한 번에 여러 도구를 동시에 부를 수 있다. 모두 실행한 결과를 한꺼번에 돌려주고, 모델이 보고 또 부를 수 있다(연속 호출).
            if (turn.calls.size() > 1 && obs != null) obs.onNote("도구 " + turn.calls.size() + "개를 한꺼번에 써요");
            for (JSONObject fc : turn.calls) {
                if (cancelled) break;
                String name = fc.optString("name");
                JSONObject args = fc.optJSONObject("args"); if (args == null) args = new JSONObject();
                if (obs != null) obs.onToolStart(name, args);
                String sig = name + "|" + args.toString();
                recent.add(sig);
                String result;
                Tool t = byName.get(name);
                boolean repeated = recent.size() >= REPEAT_LIMIT;
                for (int k = 1; repeated && k <= REPEAT_LIMIT; k++) if (!recent.get(recent.size() - k).equals(sig)) repeated = false;
                if (repeated) {
                    result = "경고: 같은 도구(" + name + ")를 같은 인자로 " + REPEAT_LIMIT + "번 연속 불렀어요. 같은 결과만 나와요. "
                            + "다른 도구나 다른 인자로 바꿔서 시도하거나, 지금까지 알아낸 것으로 사용자에게 답하세요.";
                    if (obs != null) obs.onNote("같은 방법이 반복돼서 다른 방법을 찾아요");
                } else if (t == null) result = "오류: 알 수 없는 도구 '" + name + "'";
                else {
                    try { result = t.run(args); }
                    catch (Throwable e) { result = "오류: " + e.getClass().getSimpleName() + ": " + (e.getMessage() == null ? "" : e.getMessage()); }
                }
                if (result == null) result = "";
                if (result.length() > 12000) result = result.substring(0, 12000) + "\n...(너무 길어 잘렸어요)";
                if (obs != null) obs.onToolEnd(name, result);
                try {
                    JSONObject fr = new JSONObject().put("name", name)
                            .put("response", new JSONObject().put(result.startsWith("오류") ? "error" : "result", result));
                    if (fc.has("id")) fr.put("id", fc.getString("id"));
                    responses.put(new JSONObject().put("functionResponse", fr));
                } catch (JSONException e) { throw new IOException("도구 결과를 만들지 못했어요"); }
            }
            history.add(new Message("user", responses));
            if (cancelled) break;
            if (round == maxRounds - 1 && obs != null) obs.onNote("도구를 " + maxRounds + "번 써서 여기서 마무리해요");
        }
        return all.toString();
    }

    public interface ToolObserver {
        void onToolStart(String name, JSONObject args);
        void onToolEnd(String name, String result);
        /** ReAct 안내: 도구를 여러 개 동시에 쓸 때, 같은 호출이 반복될 때, 횟수 한도에 닿았을 때. */
        void onNote(String message);
    }

    /** 같은 도구를 같은 인자로 이만큼 연속 부르면 '다른 방법을 써라' 고 알린다(무한 반복 방지). */
    public static final int REPEAT_LIMIT = 3;

    static String friendlyError(int code, String body) {
        String msg = "";
        try { msg = new JSONObject(body).getJSONObject("error").optString("message", ""); } catch (Exception ignore) { }
        switch (code) {
            case 400: return msg.contains("API key") ? "API 키가 올바르지 않아요. 키를 다시 확인해 주세요." : "요청이 잘못됐어요: " + shorten(msg);
            case 401: case 403: return "API 키가 거부됐어요. 키가 맞는지, 사용 설정이 되어 있는지 확인해 주세요.";
            case 404: return "모델을 찾을 수 없어요. 모델 이름을 확인해 주세요: " + shorten(msg);
            case 429: return "요청이 너무 많거나 무료 한도를 넘었어요. 잠시 뒤에 다시 해 보세요.";
            default:  return code >= 500
                    ? "Gemini 서버에 문제가 있어요(HTTP " + code + (msg.isEmpty() ? "" : ": " + shorten(msg)) + "). 잠시 뒤에 다시 해 보세요."
                    : "오류 " + code + ": " + shorten(msg);
        }
    }

    private static String shorten(String s) { return s.length() > 120 ? s.substring(0, 120) + "…" : s; }

    private static String readAll(InputStream is) throws IOException {
        if (is == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line; while ((line = br.readLine()) != null) sb.append(line);
        }
        return sb.toString();
    }
}
