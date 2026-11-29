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
        public Message(String role, String text) { this.role = role; this.text = text; }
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
    static String buildBody(String systemPrompt, List<Message> history, double temperature) throws JSONException {
        JSONObject body = new JSONObject();
        body.put("systemInstruction", new JSONObject().put("parts", new JSONArray().put(new JSONObject().put("text", systemPrompt))));
        JSONArray contents = new JSONArray();
        for (Message m : history) {
            contents.put(new JSONObject()
                    .put("role", m.role)
                    .put("parts", new JSONArray().put(new JSONObject().put("text", m.text))));
        }
        body.put("contents", contents);
        body.put("generationConfig", new JSONObject().put("temperature", temperature));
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

    static String friendlyError(int code, String body) {
        String msg = "";
        try { msg = new JSONObject(body).getJSONObject("error").optString("message", ""); } catch (Exception ignore) { }
        switch (code) {
            case 400: return msg.contains("API key") ? "API 키가 올바르지 않아요. 키를 다시 확인해 주세요." : "요청이 잘못됐어요: " + shorten(msg);
            case 401: case 403: return "API 키가 거부됐어요. 키가 맞는지, 사용 설정이 되어 있는지 확인해 주세요.";
            case 404: return "모델을 찾을 수 없어요. 모델 이름을 확인해 주세요: " + shorten(msg);
            case 429: return "요청이 너무 많거나 무료 한도를 넘었어요. 잠시 뒤에 다시 해 보세요.";
            default:  return code >= 500 ? "Gemini 서버에 문제가 있어요. 잠시 뒤에 다시 해 보세요." : "오류 " + code + ": " + shorten(msg);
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
