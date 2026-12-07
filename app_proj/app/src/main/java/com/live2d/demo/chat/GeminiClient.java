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

/**
 * AI 서버 클라이언트: OpenAI API 형식(/v1/chat/completions, SSE 스트리밍, tool_calls)으로만 요청한다.
 * 외부 라이브러리 없이 HttpURLConnection 만 사용한다. 키는 내장(공용 키)이라 사용자가 입력하지 않는다.
 * 클래스 이름은 호출부를 건드리지 않으려고 그대로 두었다. 대화 기록은 예전 저장 형식(파트 배열)을 유지하고,
 * 서버로 보낼 때만 OpenAI 메시지로 바꾸며, 응답은 같은 파트 형식으로 되돌려 저장한다(기존 대화 파일이 그대로 열린다).
 */
public class GeminiClient {
    public interface Listener {
        void onToken(String text);          // 응답 조각이 올 때마다 (백그라운드 스레드)
        /** 서버로 새 요청을 보내기 직전(라운드마다). */
        void onTurnStart();
        /** 서버 응답 하나가 끝났다. hasCalls 이면 이 응답은 도구를 부르는 응답이다(그 본문은 사용자에게 할 말이 아니라 추론). */
        /** 반환값 true 면 이 응답은 도구를 글로만 흉내 낸 것이니 교정 안내를 붙여 같은 단계를 다시 요청한다(최대 FAKE_CALL_RETRIES 번). */
        boolean onTurnEnd(boolean hasCalls);
    }

    /** 모델이 도구를 실제로 부르지 않고 글로만 흉내 냈을 때 같은 단계를 다시 요청하는 최대 횟수. */
    /** 서버로 보내는 최대 생성 토큰 수. */
    public static final int MAX_TOKENS = 2048;     // 서버 기본 1024 는 긴 도구 인자가 끊기고, 너무 크면 서버의 GPU 시간 한도(@spaces.GPU 기본값)에 걸릴 수 있어 중간값
    public static final int FAKE_CALL_RETRIES = 0;     // 사용자 지시: 생각만 하고 도구를 안 불렀다고 자동으로 다시 요청하지 않는다(0=끔)
    /** 도구를 부르겠다고 생각만 하고 실제로는 부르지 않은 경우의 안내(글로 도구 모양을 적은 것이 아니라 '~해야겠어요' 같은 계획만 말했다). */
    public static final String PLAN_ONLY_NOTICE = "방금 답은 도구를 쓰겠다는 계획만 말하고 실제로 부르지는 않았어요. 설명 없이 지금 바로 필요한 도구를 실제 도구 호출 기능으로 부르세요. "
            + "결과를 받은 뒤에 그 값으로 답하세요.";

    /** '도구이름 인자 값, ...' 한 줄 요약(긴 값은 줄인다, 괄호 없음). 결과가 어느 호출의 것인지 표시하는 데 쓴다. */
    static String callSummary(String name, JSONObject args) {
        StringBuilder sb = new StringBuilder(name);
        boolean first = true;
        for (java.util.Iterator<String> it = args.keys(); it.hasNext(); ) {
            String k = it.next();
            String v = String.valueOf(args.opt(k));
            if (v.length() > 40) v = v.substring(0, 40) + "…";
            sb.append(first ? " 에 " : ", ").append(k).append("=").append(v.replace("\n", " "));
            first = false;
        }
        return sb.toString();
    }

    /**
     * 서버(normalize_arguments)는 모델이 JSON 이 아닌 평문을 인자로 쓰면 {"input": "<원문>"} 으로 감싼다.
     * 도구가 'input' 을 모르면(필수 인자도 못 채운 상태) 그 값을 도구의 첫 필수 인자(없으면 첫 글자 인자)로 옮겨 실행되게 한다.
     * 도구가 원래 input 인자를 가졌거나, 필수 인자가 이미 채워져 있으면 건드리지 않는다.
     */
    static JSONObject unwrapInputArg(Tool t, JSONObject args) {
        try {
            if (args == null || args.length() != 1 || !args.has("input")) return args;
            JSONObject schema = t.parameters();
            JSONObject props = schema == null ? null : schema.optJSONObject("properties");
            if (props != null && props.has("input")) return args;
            String target = null;
            JSONArray req = schema == null ? null : schema.optJSONArray("required");
            if (req != null && req.length() > 0) target = req.optString(0);
            if ((target == null || target.isEmpty()) && props != null) {
                for (java.util.Iterator<String> it = props.keys(); it.hasNext(); ) {
                    String k = it.next(); JSONObject pk = props.optJSONObject(k);
                    if (pk != null && "string".equals(pk.optString("type"))) { target = k; break; }
                }
            }
            if (target == null || target.isEmpty()) return args;
            JSONObject propT = props == null ? null : props.optJSONObject(target);
            if (propT != null && !"string".equals(propT.optString("type", "string"))) return args;     // 글자 인자가 아니면 옮기지 않는다
            return new JSONObject().put(target, args.optString("input"));
        } catch (Exception e) { return args; }
    }

    /** 글에서 부르려던 도구 이름(가장 먼저 나온 것, 같은 위치면 긴 이름). 영문 식별자 경계에서만 맞는 것으로 본다. 없으면 null. 파이썬 stream_parser.tool_named_in 과 같다. */
    public static String toolNamedIn(String text, java.util.Collection<String> names) {
        if (text == null || text.isEmpty() || names == null) return null;
        String best = null; int bestPos = -1;
        for (String n : names) {
            if (n == null || n.isEmpty()) continue;
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?<![A-Za-z0-9_])" + java.util.regex.Pattern.quote(n) + "(?![A-Za-z0-9_])").matcher(text);
            if (m.find() && (best == null || m.start() < bestPos || (m.start() == bestPos && n.length() > best.length()))) { best = n; bestPos = m.start(); }
        }
        return best;
    }

    /** 글에 '이름(' 모양(도구 호출을 글로 적은 것)이 있는가. */
    public static boolean isMimicOf(String text, String name) {
        return name != null && text != null && java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(name) + "\\s*\\(").matcher(text).find();
    }

    public static final String FAKE_CALL_NOTICE = "방금 답에 도구 호출을 글자로 적었지만 실제 도구는 부르지 않았어요. 도구는 글로 쓰면 실행되지 않아요. "
            + "필요한 도구를 반드시 실제 도구 호출 기능으로 부르고, 결과를 받은 뒤에 그 값으로 답하세요.";

    public static class Message {
        public final String role;           // "user" | "model"
        public final String text;
        /** 있으면 text 대신 이 파트 배열을 그대로 쓴다(함수 호출/응답, 첨부 등 원본 보존). */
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
        public String reasoning = "";             // 서버가 분리해 준 추론(delta.reasoning_content). 생각 풍선에 보인다
        public String finishReason = "";          // 서버가 알려 준 종료 사유(stop / tool_calls / length)
        public final java.util.Set<String> brokenCallIds = new java.util.HashSet<>();   // 인자 JSON 이 깨져(잘림 등) 실행하면 안 되는 호출 id
        public final java.util.List<JSONObject> calls = new java.util.ArrayList<>();   // {name,args,id}
        Turn(String text, JSONArray parts) { this.text = text; this.modelParts = parts; }
    }

    /** AI 서버(OpenAI 형식). 테스트에서 모의 서버로 바꿀 수 있게 열어 둔다. */
    public static String baseUrl = "https://peterpeter8585-ai-workflow.hf.space/v1";
    /** 내장 키(노출돼도 무관한 공용 키). */
    public static String apiKey = "1234";
    /** 내장 모델. */
    public static final String DEFAULT_MODEL = "google/gemma-4-E4B-it";
    private final String model;
    private volatile HttpURLConnection current;
    private volatile boolean cancelled;

    public GeminiClient(String model) {
        this.model = (model == null || model.isEmpty()) ? DEFAULT_MODEL : model;
    }

    public void cancel() {
        cancelled = true;
        HttpURLConnection c = current;
        if (c != null) c.disconnect();
    }

    /** 테스트용: 도구 선언이 들어간 실제 요청 본문. */
    public static String buildBodyForTest(String sys, List<Message> h, List<Tool> tools) throws JSONException { return buildBody("google/gemma-4-E4B-it", sys, h, 0.9, tools, true); }

    static String buildBody(String model, String systemPrompt, List<Message> history, double temperature, List<Tool> tools, boolean stream) throws JSONException {
        return buildBody(model, systemPrompt, history, temperature, tools, stream, null);
    }

    /** retryForce: 도구를 부르겠다고만 하고 안 부른 응답을 다시 요청할 때 강제할 도구 이름 또는 "required"(아무 도구나 하나는 반드시). null 이면 질문 기준 강제만. */
    static String buildBody(String model, String systemPrompt, List<Message> history, double temperature, List<Tool> tools, boolean stream, String retryForce) throws JSONException {
        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("stream", stream);
        body.put("temperature", temperature);
        // 이 서버는 reasoning_effort 를 읽지 않고 chat_template_kwargs.enable_thinking(기본 켜짐)을 읽는다. 대화용이라 끈다(첫 글자가 빨라진다).
        body.put("chat_template_kwargs", new JSONObject().put("enable_thinking", false));
        // 서버는 max_tokens 를 안 보내면 기본 1024 토큰에서 응답을 끊는다. 긴 도구 인자(파일 쓰기·코드)나 긴 답이 중간에 잘려 깨진 도구 호출이 되므로 넉넉히 보낸다.
        body.put("max_tokens", MAX_TOKENS);
        body.put("messages", toOpenAiMessages(systemPrompt, history));
        if (tools != null && !tools.isEmpty()) {
            JSONArray arr = new JSONArray();
            for (Tool t : tools) {
                JSONObject fn = new JSONObject().put("name", t.name()).put("description", t.description());
                JSONObject p = t.parameters();
                if (p != null && p.optJSONObject("properties") != null && p.optJSONObject("properties").length() > 0) fn.put("parameters", p);
                else fn.put("parameters", new JSONObject().put("type", "object").put("properties", new JSONObject()));
                arr.put(new JSONObject().put("type", "function").put("function", fn));
            }
            body.put("tools", arr);
            // 시각·계산·날씨·기기 상태처럼 도구로만 정확히 알 수 있는 질문은 서버의 tool_choice 로 그 도구를 강제한다
            // (서버가 'You MUST call the tool ...' 를 모델에게 덧붙인다). 도구 결과가 이미 왔으면 auto 로 둬 다음 단계는 모델이 고른다.
            String forced = forcedToolFor(history, tools);
            if (retryForce != null) {
                // 재요청: 모델이 부르려던 도구를 지정하거나, 못 찾았으면 아무 도구나 하나는 반드시 부르게 한다. 도구 결과가 이미 오면(forcedToolFor 가 null) 호출하는 쪽이 retryForce 를 null 로 둔다.
                if ("required".equals(retryForce)) body.put("tool_choice", "required");
                else body.put("tool_choice", new JSONObject().put("type", "function").put("function", new JSONObject().put("name", retryForce)));
            } else if (forced != null) body.put("tool_choice", new JSONObject().put("type", "function").put("function", new JSONObject().put("name", forced)));
        }
        return body.toString();
    }

    /** 마지막 사용자 질문에 꼭 필요한 도구. 그 질문 뒤에 이미 도구 결과가 있거나 해당 없으면 null. */
    static String forcedToolFor(List<Message> history, List<Tool> tools) {
        int lastUser = -1;
        for (int i = history.size() - 1; i >= 0; i--) {
            Message m = history.get(i);
            if (!"user".equals(m.role)) continue;
            if (isToolResultMessage(m)) continue;                       // 도구 결과도 user 역할로 저장된다: 진짜 사용자 질문만 센다
            if (m.text != null && m.text.startsWith(FAKE_CALL_NOTICE.substring(0, 12))) continue;   // 교정 안내는 질문이 아니다
            lastUser = i; break;
        }
        if (lastUser < 0) return null;
        for (int i = lastUser + 1; i < history.size(); i++) if (isToolResultMessage(history.get(i))) return null;   // 이미 도구를 썼다
        java.util.List<String> names = new java.util.ArrayList<>();
        for (Tool t : tools) names.add(t.name());
        String q = history.get(lastUser).text;
        if ((q == null || q.isEmpty()) && history.get(lastUser).rawParts != null) {
            StringBuilder sb = new StringBuilder();
            for (int k = 0; k < history.get(lastUser).rawParts.length(); k++) sb.append(history.get(lastUser).rawParts.optJSONObject(k) == null ? "" : history.get(lastUser).rawParts.optJSONObject(k).optString("text", "")).append(' ');
            q = sb.toString();
        }
        return RequiredTool.forQuestion(q, names);
    }

    /** 최근 limitTurns 번의 사용자 질문 안에서 모델이 부른 도구 이름들(중복 제거). '다시 해 봐' 같은 후속 질문에서 직전에 쓰던 도구를 이어 보낼 때 쓴다. */
    static java.util.List<String> recentToolNames(List<Message> history, int limitTurns) {
        java.util.List<String> names = new java.util.ArrayList<>();
        int turns = 0;
        for (int i = history.size() - 1; i >= 0; i--) {
            Message m = history.get(i);
            if ("user".equals(m.role) && !isToolResultMessage(m)) { if (++turns > limitTurns) break; continue; }
            if (!"model".equals(m.role) || m.rawParts == null) continue;
            for (int k = 0; k < m.rawParts.length(); k++) {
                JSONObject p = m.rawParts.optJSONObject(k);
                JSONObject fc = p == null ? null : p.optJSONObject("functionCall");
                String n = fc == null ? "" : fc.optString("name", "");
                if (!n.isEmpty() && !names.contains(n)) names.add(n);
            }
        }
        return names;
    }

    /** 마지막 '진짜' 사용자 질문 글(도구 결과·교정 안내는 제외). */
    static String lastUserQuestion(List<Message> history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            Message m = history.get(i);
            if (!"user".equals(m.role) || isToolResultMessage(m)) continue;
            if (m.text != null && m.text.startsWith(FAKE_CALL_NOTICE.substring(0, 12))) continue;
            String q = m.text;
            if ((q == null || q.isEmpty()) && m.rawParts != null) {
                StringBuilder sb = new StringBuilder();
                for (int k = 0; k < m.rawParts.length(); k++) { JSONObject p = m.rawParts.optJSONObject(k); if (p != null) sb.append(p.optString("text", "")).append(' '); }
                q = sb.toString();
            }
            return q == null ? "" : q;
        }
        return "";
    }

    private static boolean isToolResultMessage(Message m) {
        if (m.rawParts == null) return false;
        for (int i = 0; i < m.rawParts.length(); i++) { org.json.JSONObject p = m.rawParts.optJSONObject(i); if (p != null && p.has("functionResponse")) return true; }
        return false;
    }

    /**
     * 저장된 대화(파트 배열)를 OpenAI 메시지 배열로 바꾼다.
     * - model 의 text → assistant.content, functionCall → assistant.tool_calls(id 가 없으면 만들어 붙인다)
     * - user 의 functionResponse → role:tool(tool_call_id 로 짝을 맞춘다)
     * - inlineData(이미지/오디오) → image_url / audio_url / video_url(모두 data URI). 생각(thought) 파트는 보내지 않는다.
     */
    static JSONArray toOpenAiMessages(String systemPrompt, List<Message> history) throws JSONException {
        JSONArray out = new JSONArray();
        out.put(new JSONObject().put("role", "system").put("content", systemPrompt));
        java.util.ArrayDeque<String> pendingIds = new java.util.ArrayDeque<>();   // 아직 결과를 받지 못한 호출 id(순서대로)
        java.util.Map<String, String> callLabel = new java.util.HashMap<>();       // 호출 id → '도구이름(인자 요약)': 서버가 tool_call_id 를 버려서 결과가 어느 호출의 것인지 모델이 알 수 없다
        int seq = 0;
        for (Message m : history) {
            JSONArray parts = m.rawParts != null ? m.rawParts : new JSONArray().put(new JSONObject().put("text", m.text));
            boolean isModel = "model".equals(m.role);
            StringBuilder text = new StringBuilder();
            JSONArray content = new JSONArray();                 // user 의 멀티모달 내용
            JSONArray calls = new JSONArray();
            for (int i = 0; i < parts.length(); i++) {
                JSONObject p = parts.getJSONObject(i);
                if (p.optBoolean("thought", false) && !p.has("functionCall")) continue;
                if (p.has("functionCall")) {
                    JSONObject fc = p.getJSONObject("functionCall");
                    String id = fc.optString("id", "");
                    if (id.isEmpty()) id = "call_" + (++seq) + "_" + fc.optString("name");
                    pendingIds.add(id);
                    JSONObject args = fc.optJSONObject("args"); if (args == null) args = new JSONObject();
                    callLabel.put(id, callSummary(fc.optString("name"), args));
                    calls.put(new JSONObject().put("id", id).put("type", "function")
                            .put("function", new JSONObject().put("name", fc.optString("name")).put("arguments", args.toString())));
                } else if (p.has("functionResponse")) {
                    JSONObject fr = p.getJSONObject("functionResponse");
                    String id = fr.optString("id", "");
                    if (id.isEmpty()) id = pendingIds.isEmpty() ? "call_x" : pendingIds.poll();
                    else pendingIds.remove(id);
                    JSONObject resp = fr.optJSONObject("response");
                    String result = resp == null ? "" : (resp.has("result") ? resp.optString("result") : resp.optString("error", resp.toString()));
                    String label = callLabel.get(id);
                    if (label == null) label = fr.optString("name", "");
                    // 서버는 tool_call_id·name 을 모델에 넘기지 않는다. 도구를 동시에 여러 개(또는 같은 도구를 인자만 바꿔) 부르면 결과가 어느 호출의 것인지 순서로만 짐작하게 되므로 결과 앞에 호출을 적는다.
                    // 모델이 그대로 따라 말해도 도구 호출 글('이름(...)')이나 대괄호 글로 오인되지 않게, 괄호·대괄호 없는 평문 한 줄로 쓴다.
                    if (label != null && !label.isEmpty()) result = "다음은 " + label + " 를 넣어 실행한 결과예요.\n" + result;
                    out.put(new JSONObject().put("role", "tool").put("tool_call_id", id).put("content", result));
                } else if (p.has("inlineData")) {
                    JSONObject d = p.getJSONObject("inlineData");
                    String mime = d.optString("mimeType", "application/octet-stream"), data = d.optString("data", "");
                    if (mime.startsWith("image/")) {
                        content.put(new JSONObject().put("type", "image_url").put("image_url", new JSONObject().put("url", "data:" + mime + ";base64," + data)));
                    } else if (mime.startsWith("audio/")) {
                        // 이 서버는 오디오를 audio_url(data URI)로 받는다(OpenAI 의 input_audio 형식은 처리하지 않는다).
                        content.put(new JSONObject().put("type", "audio_url").put("audio_url", new JSONObject().put("url", "data:" + mime + ";base64," + data)));
                    } else if (mime.startsWith("video/")) {
                        content.put(new JSONObject().put("type", "video_url").put("video_url", new JSONObject().put("url", "data:" + mime + ";base64," + data)));
                    } else {
                        text.append("[첨부: ").append(mime).append("]");
                    }
                } else if (p.has("text")) {
                    if (isModel) text.append(p.optString("text", ""));
                    else content.put(new JSONObject().put("type", "text").put("text", p.optString("text", "")));
                }
            }
            if (isModel) {
                if (text.length() == 0 && calls.length() == 0) continue;
                JSONObject a = new JSONObject().put("role", "assistant");
                a.put("content", text.length() == 0 ? JSONObject.NULL : text.toString());
                if (calls.length() > 0) a.put("tool_calls", calls);
                out.put(a);
            } else if (content.length() > 0) {
                // 글자뿐이면 문자열로, 미디어가 섞여 있으면 파트 배열로 보낸다
                boolean onlyText = true;
                for (int i = 0; i < content.length(); i++) if (!"text".equals(content.getJSONObject(i).optString("type"))) { onlyText = false; break; }
                if (onlyText) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < content.length(); i++) { if (i > 0) sb.append("\n"); sb.append(content.getJSONObject(i).optString("text")); }
                    out.put(new JSONObject().put("role", "user").put("content", sb.toString()));
                } else out.put(new JSONObject().put("role", "user").put("content", content));
            }
        }
        return out;
    }

    /** OpenAI 스트림 한 줄("data: {...}")에서 글자 조각을 꺼낸다. 없으면 null. (테스트 가능하도록 분리) */
    static String parseSseLine(String line) throws JSONException {
        if (line == null || !line.startsWith("data:")) return null;
        String json = line.substring(5).trim();
        if (json.isEmpty() || json.equals("[DONE]")) return null;
        JSONObject o = new JSONObject(json);
        JSONArray choices = o.optJSONArray("choices");
        if (choices == null || choices.length() == 0) return null;
        JSONObject delta = choices.getJSONObject(0).optJSONObject("delta");
        if (delta == null) return null;
        String c = delta.optString("content", "");
        return c.isEmpty() ? null : c;
    }

    /** 스트림으로 조각조각 오는 tool_calls 를 index 별로 이어 붙인다. */
    static final class CallAcc {
        final java.util.TreeMap<Integer, String[]> byIndex = new java.util.TreeMap<>();   // index → {id, name, arguments}
        void add(JSONArray tcs) {
            for (int i = 0; i < tcs.length(); i++) {
                JSONObject tc = tcs.optJSONObject(i); if (tc == null) continue;
                int idx = tc.optInt("index", i);
                String[] slot = byIndex.get(idx);
                if (slot == null) { slot = new String[]{"", "", ""}; byIndex.put(idx, slot); }
                if (tc.has("id") && !tc.isNull("id") && !tc.optString("id").isEmpty()) slot[0] = tc.optString("id");
                JSONObject fn = tc.optJSONObject("function");
                if (fn != null) {
                    if (fn.has("name") && !fn.isNull("name")) slot[1] += fn.optString("name");
                    if (fn.has("arguments") && !fn.isNull("arguments")) slot[2] += fn.optString("arguments");
                }
            }
        }
    }

    private HttpURLConnection open(int readTimeoutMs, byte[] body) throws IOException {
        URL url = new URL(baseUrl.replaceAll("/+$", "") + "/chat/completions");
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        current = c;
        c.setRequestMethod("POST");
        c.setConnectTimeout(20000);
        c.setReadTimeout(readTimeoutMs);       // 서버가 GPU 를 깨우는 동안 첫 응답이 늦을 수 있다
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.setRequestProperty("Authorization", "Bearer " + apiKey);
        c.setRequestProperty("Accept", "text/event-stream");
        try (OutputStream os = c.getOutputStream()) { os.write(body); }
        return c;
    }

    /** 스트리밍 호출(도구 없음). 전체 응답 텍스트를 돌려준다. 오류는 IOException 으로 던진다(메시지는 사용자에게 보여줄 수 있는 한국어). */
    public String stream(String systemPrompt, List<Message> history, Listener l) throws IOException {
        cancelled = false;
        HttpURLConnection c = null;
        try {
            byte[] bytes;
            try { bytes = buildBody(model, systemPrompt, history, 0.9, null, true).getBytes(StandardCharsets.UTF_8); }
            catch (JSONException e) { throw new IOException("요청을 만들지 못했어요: " + e.getMessage()); }
            c = open(300000, bytes);
            int code = c.getResponseCode();
            if (code != 200) throw new IOException(friendlyError(code, readAll(c.getErrorStream())));
            StringBuilder all = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (cancelled) break;
                    String t;
                    try { t = parseSseLine(line); } catch (JSONException e) { continue; }
                    if (t == null) continue;
                    all.append(t);
                    if (l != null) l.onToken(t);
                }
            }
            return all.toString();
        } catch (java.net.UnknownHostException | java.net.ConnectException e) {
            throw new IOException("AI 서버에 연결하지 못했어요. 인터넷 연결을 확인해 주세요.");
        } catch (java.net.SocketTimeoutException e) {
            throw new IOException("AI 서버 응답이 너무 오래 걸려요. 서버가 깨어나는 중일 수 있으니 잠시 뒤에 다시 말해 주세요.");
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
    /** 이번 요청에만 쓰는 재요청 강제값(도구 이름 또는 "required"). 루프가 정하고, 도구가 실행되면 null 로 되돌린다. */
    volatile String retryForce = null;

    public Turn streamTurn(String systemPrompt, List<Message> history, List<Tool> tools, Listener l) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return streamTurnOnce(systemPrompt, history, tools, l);
            } catch (IOException e) {
                last = e;
                String m = String.valueOf(e.getMessage());
                boolean transientServer = m.contains("HTTP 502") || m.contains("HTTP 503") || m.contains("HTTP 504");   // GPU 한도 오류(500)는 재시도해도 같아서 제외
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
            byte[] bytes;
            try { bytes = buildBody(model, systemPrompt, history, 0.9, tools, true, retryForce).getBytes(StandardCharsets.UTF_8); }
            catch (JSONException e) { throw new IOException("요청을 만들지 못했어요: " + e.getMessage()); }
            c = open(300000, bytes);
            int code = c.getResponseCode();
            if (code != 200) throw new IOException(friendlyError(code, readAll(c.getErrorStream())));

            StringBuilder text = new StringBuilder();
            StringBuilder reasoning = new StringBuilder();
            String[] finish = {""};
            CallAcc acc = new CallAcc();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (cancelled) break;
                    if (!line.startsWith("data:")) continue;
                    String json = line.substring(5).trim();
                    if (json.isEmpty() || json.equals("[DONE]")) continue;
                    JSONObject o;
                    try { o = new JSONObject(json); } catch (JSONException e) { continue; }
                    JSONObject err = o.optJSONObject("error");
                    if (err != null) throw new IOException(friendlyError(500, o.toString()));
                    JSONArray choices = o.optJSONArray("choices");
                    if (choices == null || choices.length() == 0) continue;
                    String fr = choices.getJSONObject(0).optString("finish_reason", "");
                    if (!fr.isEmpty() && !"null".equals(fr)) finish[0] = fr;
                    JSONObject delta = choices.getJSONObject(0).optJSONObject("delta");
                    if (delta == null) continue;
                    String rc = delta.optString("reasoning_content", "");
                    if (!rc.isEmpty()) reasoning.append(rc);
                    String t = delta.optString("content", "");
                    if (!t.isEmpty()) { text.append(t); if (l != null) l.onToken(t); }
                    JSONArray tcs = delta.optJSONArray("tool_calls");
                    if (tcs != null) acc.add(tcs);
                }
            } catch (JSONException e) {
                throw new IOException("응답을 읽지 못했어요: " + e.getMessage());
            }
            // 모은 결과를 예전 저장 형식(파트 배열)으로 되돌린다: 글 파트 + functionCall 파트들
            JSONArray parts = new JSONArray();
            try {
                if (text.length() > 0) parts.put(new JSONObject().put("text", text.toString()));
                int n = 0;
                java.util.List<JSONObject> calls = new java.util.ArrayList<>();
                java.util.Set<String> broken = new java.util.HashSet<>();
                for (String[] slot : acc.byIndex.values()) {
                    if (slot[1].isEmpty()) continue;
                    JSONObject args;
                    boolean bad = false;
                    try { args = slot[2].trim().isEmpty() ? new JSONObject() : new JSONObject(slot[2]); }
                    catch (JSONException e) { args = new JSONObject(); bad = true; }     // 빈 인자로 속여 실행하지 않는다: 호출 쪽이 모델에게 '인자가 깨졌다'고 알린다
                    String id = slot[0].isEmpty() ? "call_" + (++n) + "_" + slot[1] : slot[0];
                    if (bad) broken.add(id);
                    JSONObject fc = new JSONObject().put("name", slot[1]).put("args", args).put("id", id);
                    parts.put(new JSONObject().put("functionCall", fc));
                    calls.add(fc);
                }
                Turn turn = new Turn(text.toString(), parts);
                turn.calls.addAll(calls);
                turn.reasoning = reasoning.toString();
                turn.finishReason = finish[0];
                turn.brokenCallIds.addAll(broken);
                if ("length".equals(finish[0])) for (JSONObject fc : calls) turn.brokenCallIds.add(fc.optString("id"));   // 토큰 한도로 끊긴 응답의 호출은 믿을 수 없다
                return turn;
            } catch (JSONException e) { throw new IOException("응답 정리 실패: " + e.getMessage()); }
        } catch (java.net.UnknownHostException | java.net.ConnectException e) {
            throw new IOException("AI 서버에 연결하지 못했어요. 인터넷 연결을 확인해 주세요.");
        } catch (java.net.SocketTimeoutException e) {
            throw new IOException("AI 서버 응답이 너무 오래 걸려요. 서버가 깨어나는 중일 수 있으니 잠시 뒤에 다시 말해 주세요.");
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
    /** 마지막 runWithTools 가 '도구를 글로만 흉내 내는 응답'을 재시도로도 고치지 못해 포기했는가. */
    public volatile boolean fakeGaveUp = false;
    /** 도구 호출이 계속 깨지거나 같은 호출만 반복해 루프를 중간에 끝냈을 때의 사용자 안내 문장(없으면 null). 컨트롤러가 말한다. */
    public volatile String stoppedNotice = null;
    static final int BROKEN_LIMIT = 2;      // 인자가 깨진(끊긴) 호출이 이만큼 연속되면 더 부르지 않고 끝낸다

    public String runWithTools(String systemPrompt, List<Message> history, List<Tool> tools, int maxRounds,
                               Listener l, ToolObserver obs) throws IOException {
        StringBuilder all = new StringBuilder();
        java.util.Map<String, Tool> byName = new java.util.HashMap<>();
        for (Tool t : tools) byName.put(t.name(), t);
        java.util.List<String> recent = new java.util.ArrayList<>();        // 같은 호출 반복 감지
        java.util.List<Message> scratch = new java.util.ArrayList<>();      // 모델에게만 보이는 임시 교정 메시지(저장하지 않는다)
        retryForce = null;                                                     // 새 질문은 강제 없이 시작한다(이전 질문의 재요청 강제가 남지 않게)
        final boolean SELECT_TOOLS = false;                                    // 질문별 도구 선별: 끔(항상 전체 도구 전송)
        int fakeRetries = 0;
        // 질문에 맞는 도구만 보낸다(작은 모델은 도구 정의가 수십 개면 헷갈려 도구를 안 부르고 지어낸다). 도구가 이미 실행됐거나 전체 재요청 중이면 전체를 보낸다.
        java.util.List<String> allNames = new java.util.ArrayList<>();
        for (Tool t : tools) allNames.add(t.name());
        final String question = lastUserQuestion(history);
        boolean toolUsed = false, sendAll = false;
        // '다시 해 봐'·'계속' 같은 후속 질문은 키워드가 없어 핵심 도구만 가는데, 직전에 쓰던 도구가 사라지면 모델이 호출 형식으로 못 내고 글로만 쓴다: 직전 도구를 함께 보낸다.
        final java.util.List<String> followTools = ToolSelect.isFollowup(question) ? recentToolNames(history, 3) : new java.util.ArrayList<String>();
        fakeGaveUp = false; stoppedNotice = null;
        int brokenStreak = 0;
        for (int round = 0; round < maxRounds; round++) {
            // 서버 응답을 기다리는 동안 '생각중...': 요청을 보내기 직전에 켜고, 첫 글자가 오거나(오류·취소 포함) 끝나면 반드시 끈다
            final boolean[] waitOn = {false};
            if (obs != null) { obs.onWait(true); waitOn[0] = true; }
            final Listener inner = l;
            final ToolObserver wobs = obs;
            Listener wrapped = new Listener() {
                @Override public void onToken(String t) {
                    if (waitOn[0] && wobs != null) { wobs.onWait(false); waitOn[0] = false; }
                    if (inner != null) inner.onToken(t);
                }
                @Override public void onTurnStart() { }
                @Override public boolean onTurnEnd(boolean hasCalls) { return false; }
            };
            if (inner != null) inner.onTurnStart();
            Turn turn;
            final java.util.Set<String> sentNames = new java.util.HashSet<>();
            List<Tool> sendTools = tools;
            // 도구는 항상 전체를 보낸다. 질문별로 골라 보내면(예전 4~19개) 모델이 쓰려던 도구가 목록에 없어서 호출 형식으로 못 내고 '~해야겠다'는 생각만 하다 끝났다.
            // 시간·계산·날씨 같은 확실한 질문은 tool_choice 로 해당 도구를 강제하는 것만 유지한다.
            if (!SELECT_TOOLS) sentNames.addAll(allNames);
            else if (!toolUsed && !sendAll && fakeRetries == 0) {
                String forcedName = forcedToolFor(history, tools);
                sentNames.addAll(ToolSelect.selectNames(question, allNames, forcedName, followTools));
                sendTools = new java.util.ArrayList<>();
                for (Tool t : tools) if (sentNames.contains(t.name())) sendTools.add(t);
            } else sentNames.addAll(allNames);
            List<Message> sendHist = scratch.isEmpty() ? history : new java.util.ArrayList<Message>(history);
            if (!scratch.isEmpty()) sendHist.addAll(scratch);
            try { turn = streamTurn(systemPrompt, sendHist, sendTools, wrapped); }
            finally { if (waitOn[0] && obs != null) { obs.onWait(false); waitOn[0] = false; } }
            if (SELECT_TOOLS && !sendAll && !turn.calls.isEmpty()) {      // 선별을 끄면 보낸 목록이 곧 전체라 '목록 밖' 판정이 없다(켜 있을 때만)
                boolean outside = false;
                for (JSONObject c : turn.calls) if (!sentNames.contains(c.optString("name"))) outside = true;
                if (outside) {                                                  // 골라 보낸 목록에 없는 도구를 불렀다: 필요한 도구가 빠졌던 것이니 전체 도구로 다시 요청한다
                    sendAll = true;
                    if (inner != null) inner.onTurnEnd(false);                  // 이 응답의 보류된 말은 버리지 않고 내보낸다(대개 추론이라 생각 풍선으로 간다)
                    if (obs != null) obs.onNote("필요한 도구가 빠져 있어서 전체 도구로 다시 요청해요");
                    round--;
                    continue;
                }
            }
            if (obs != null && turn.reasoning != null && !turn.reasoning.trim().isEmpty()) obs.onReasoning(turn.reasoning.trim());   // 서버가 정제해 준 추론을 버리지 않고 생각 풍선에 보인다
            boolean faked = inner != null && inner.onTurnEnd(!turn.calls.isEmpty());   // 도구 호출 여부가 확정됐다: 컨트롤러가 보류한 말을 말/생각으로 나눠 내보내고, 글로만 흉내 낸 응답인지 알려 준다
            // [사용자 지시] 생각만 하고 도구를 안 불렀다고 자동 재요청하지 않는다. FAKE_CALL_RETRIES 는 0 으로 두고 올리지 말 것(아래 블록은 꺼져 있다).
            if (faked && turn.calls.isEmpty() && fakeRetries < FAKE_CALL_RETRIES) {
                fakeRetries++;
                String named = toolNamedIn(turn.text, allNames);                  // 모델이 부르려던 도구(글에 이름이 있으면)
                boolean mimic = isMimicOf(turn.text, named);                       // '이름(인자)' 모양으로 적었나, 아니면 '~해야겠어요' 처럼 계획만 말했나
                retryForce = named != null ? named : "required";                   // 그 도구를 tool_choice 로 지정해 반드시 실제로 부르게 한다(못 찾으면 아무 도구나 하나는 부르게)
                if (obs != null) obs.onNote((mimic ? "도구를 글로만 적어서" : "도구를 부르겠다고만 하고 안 불러서") + " 실제로 부르도록 다시 요청해요");
                // 흉내 낸 응답과 교정 안내는 모델에게만 보이는 임시 메시지다: 이번 요청에만 쓰고 저장된 대화(history)에는 남기지 않는다
                scratch.add(new Message("model", turn.text));
                scratch.add(new Message("user", mimic ? FAKE_CALL_NOTICE : PLAN_ONLY_NOTICE));
                round--;                                                       // 같은 단계를 다시 요청(라운드를 소모하지 않는다)
                continue;
            }
            // 시각·날짜 질문이면 모델이 호출을 못 냈어도 앱이 datetime_info 를 대신 실행해 결과를 준다(자동 재요청이 아니다: 모델에게 다시 시키지 않고 앱이 직접 한다).
            // 인자 없이(now) 안전하게 실행되는 도구만 대상이다. 계산·날씨는 식·도시를 잘못 뽑으면 틀린 값을 주므로 하지 않는다.
            if (faked && turn.calls.isEmpty() && !toolUsed && byName.containsKey("datetime_info")
                    && "datetime_info".equals(forcedToolFor(history, tools))) {
                try {
                    if (obs != null) { obs.onNote("모델이 도구를 못 불러서 앱이 대신 현재 시각을 확인했어요"); }
                    JSONObject args = new JSONObject().put("action", "now");
                    String callId = "app_" + System.currentTimeMillis();
                    if (obs != null) obs.onToolStart("datetime_info", args);
                    String result;
                    try { result = byName.get("datetime_info").run(args); }
                    catch (Throwable e) { result = "오류: " + e.getClass().getSimpleName() + ": " + (e.getMessage() == null ? "" : e.getMessage()); }
                    if (result == null) result = "";
                    if (obs != null) obs.onToolEnd("datetime_info", result);
                    JSONObject fc = new JSONObject().put("name", "datetime_info").put("args", args).put("id", callId);
                    history.add(new Message("model", new JSONArray().put(new JSONObject().put("functionCall", fc))));
                    JSONObject fr = new JSONObject().put("name", "datetime_info").put("id", callId)
                            .put("response", new JSONObject().put(result.startsWith("오류") ? "error" : "result", result));
                    history.add(new Message("user", new JSONArray().put(new JSONObject().put("functionResponse", fr))));
                    toolUsed = true; retryForce = null;
                    scratch.clear();
                    round--;                                                   // 결과를 가지고 모델이 최종 답을 한다(라운드를 소모하지 않는다)
                    continue;
                } catch (JSONException e) { /* 합성 실패: 아래 안내 문장으로 넘어간다 */ }
            }
            if (faked && turn.calls.isEmpty()) { fakeGaveUp = true; retryForce = null; return all.toString(); }        // 재시도를 다 썼다: 컨트롤러가 사용자에게 안내한다
            scratch.clear();                                                   // 정상 응답이 나왔으니 임시 교정 메시지는 버린다
            all.append(turn.text);
            if (turn.calls.isEmpty()) return all.toString();
            // 모델 파트 원본(함수 호출 + 서명)을 그대로 대화에 추가
            history.add(new Message("model", turn.modelParts));
            if (!turn.brokenCallIds.isEmpty()) brokenStreak++; else brokenStreak = 0;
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
                toolUsed = true;                                                // 도구가 실행됐다: 다음 단계부터는 전체 도구를 보내 연쇄 호출이 막히지 않게 한다
                retryForce = null;                                              // 재요청 강제도 푼다(안 풀면 도구 결과를 받고도 또 도구를 부르도록 강제당해 최종 답을 못 한다)
                Tool t = byName.get(name);
                final boolean brokenCall = turn.brokenCallIds.contains(fc.optString("id"));
                if (!brokenCall && t != null) args = unwrapInputArg(t, args);      // 서버가 평문 인자를 {"input": "..."} 로 감싸 보낸 경우 실제 인자 이름으로 푼다
                boolean repeated = recent.size() >= REPEAT_LIMIT;
                for (int k = 1; repeated && k <= REPEAT_LIMIT; k++) if (!recent.get(recent.size() - k).equals(sig)) repeated = false;
                if (repeated) {
                    result = "경고: 같은 도구(" + name + ")를 같은 인자로 " + REPEAT_LIMIT + "번 연속 불렀어요. 같은 결과만 나와요. "
                            + "다른 도구나 다른 인자로 바꿔서 시도하거나, 지금까지 알아낸 것으로 사용자에게 답하세요.";
                    if (obs != null) obs.onNote("같은 방법이 반복돼서 다른 방법을 찾아요");
                } else if (brokenCall) {
                    // 응답이 토큰 한도 등으로 끊겨 인자가 깨졌다: 빈 인자로 실행하면 엉뚱한 결과가 나오니 실행하지 않고 모델에게 알려 다시 부르게 한다
                    result = "오류: 도구 '" + name + "' 호출의 인자가 중간에 끊겨서 실행하지 않았어요. 인자를 짧게 줄여서 같은 도구를 다시 부르세요(긴 내용은 여러 번에 나눠서).";
                    if (obs != null) obs.onNote("응답이 중간에 끊겨 '" + name + "' 을(를) 실행하지 않았어요");
                } else if (t == null) result = "오류: '" + name + "' 라는 도구는 없어요. 사용할 수 있는 도구: " + String.join(", ", allNames) + ". 이 중에서 알맞은 것을 골라 다시 부르세요.";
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
            if (brokenStreak >= BROKEN_LIMIT) {
                // 응답이 두 번 연속 중간에 끊겼다: 같은 길이를 또 요구하면 또 끊기므로 40번 반복하지 않고 사용자에게 알리고 끝낸다
                stoppedNotice = "응답이 길어서 중간에 끊겨 도구를 실행하지 못했어요. 내용을 더 짧게 나눠서 다시 말씀해 주시겠어요?";
                if (obs != null) obs.onNote("응답이 두 번 연속 끊겨서 여기서 멈춰요");
                return all.toString();
            }
            if (round == maxRounds - 1 && obs != null) obs.onNote("도구를 " + maxRounds + "번 써서 여기서 마무리해요");
        }
        return all.toString();
    }

    public interface ToolObserver {
        void onToolStart(String name, JSONObject args);
        void onToolEnd(String name, String result);
        /** ReAct 안내: 도구를 여러 개 동시에 쓸 때, 같은 호출이 반복될 때, 횟수 한도에 닿았을 때. */
        void onNote(String message);
        /** 서버로 요청을 보내고 응답을 기다리는 동안 true(생각 풍선의 '생각중...'), 첫 조각이 오거나 끝나면 false. */
        void onWait(boolean waiting);
        /** 서버가 분리해 준 추론(reasoning_content). 생각 풍선에 한국어 그대로 보인다. 기본은 무시. */
        default void onReasoning(String text) { }
    }

    /** 같은 도구를 같은 인자로 이만큼 연속 부르면 '다른 방법을 써라' 고 알린다(무한 반복 방지). */
    public static final int REPEAT_LIMIT = 3;

    static String friendlyError(int code, String body) {
        String msg = "";
        try {
            JSONObject o = new JSONObject(body);
            if (o.has("detail")) msg = String.valueOf(o.opt("detail"));
            else if (o.optJSONObject("error") != null) msg = o.getJSONObject("error").optString("message", "");
            else if (o.has("message")) msg = o.optString("message");
        } catch (Exception ignore) { msg = body == null ? "" : body; }
        String low = msg.toLowerCase(java.util.Locale.ROOT);
        if (low.contains("gpu duration") || low.contains("zerogpu") || (low.contains("quota") && low.contains("gpu")))
            return "AI 서버의 무료 GPU 사용 한도에 걸렸어요. 서버 관리자가 한도를 풀거나 잠시 뒤에 다시 시도해야 해요.";
        switch (code) {
            case 401: case 403: return "AI 서버가 내장 키를 받아 주지 않아요(인증 오류).";
            case 404: return "AI 서버에 요청한 모델이 없어요: " + shorten(msg);
            case 429: return "AI 서버 요청이 너무 많아요. 잠시 뒤에 다시 시도해 주세요.";
            case 400: return "요청이 잘못됐어요: " + shorten(msg);
            default:  return code >= 500
                    ? "AI 서버가 오류를 냈어요(HTTP " + code + (msg.isEmpty() ? "" : ": " + shorten(msg)) + "). 잠시 뒤에 다시 시도해 주세요."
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
