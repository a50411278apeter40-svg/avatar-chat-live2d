package com.live2d.demo.chat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.message.VideoContent;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import dev.langchain4j.http.client.okhttp.OkHttpClientBuilder;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonRawSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.chat.response.StreamingHandle;
import dev.langchain4j.model.openai.OpenAiChatRequestParameters;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;

/**
 * 서버(OpenAI 형식)와의 통신·스트리밍·도구 호출 파싱을 LangChain4j(LangChain 의 JVM 판)에 맡기는 클라이언트.
 *
 * 앱은 저장 형식(파트 배열)과 도구 실행 루프(ReAct)·보정 규칙을 그대로 두고, 서버로 보내는 한 번의 요청/응답만 이 클래스가 한다.
 * 입력은 {@link GeminiClient#toOpenAiMessages} 가 만든 OpenAI 메시지 JSON(검증된 변환: 도구 결과 라벨·이미지·호출 짝 포함)이고,
 * 출력은 기존 {@link GeminiClient.Turn} 이라 위쪽 코드는 바뀌지 않는다.
 *
 * 서버 특이사항:
 *  - 오디오는 OpenAI 표준 input_audio 가 아니라 audio_url(data URI) 로만 받는다 → {@link AudioUrlFixingClient} 가 요청 본문에서 바꿔 보낸다.
 *  - 추론은 delta.reasoning_content 로 온다 → returnThinking(true).
 *  - 서버 기본 최대 토큰이 1024 라 긴 도구 인자가 끊긴다 → maxCompletionTokens.
 *  - thinking 은 chat_template_kwargs.enable_thinking=false 로 끈다(서버가 이 필드를 읽는다).
 */
final class LcClient {
    private final String baseUrl, apiKey, model;
    private volatile StreamingHandle handle;
    private volatile boolean cancelled;

    LcClient(String baseUrl, String apiKey, String model) { this.baseUrl = baseUrl; this.apiKey = apiKey; this.model = model; }

    void cancel() {
        cancelled = true;
        StreamingHandle h = handle;
        if (h != null) { try { h.cancel(); } catch (Throwable ignore) { } }
    }

    // ---------------------------------------------------------------- 요청 변환

    /** OpenAI 메시지 JSON → LangChain4j 메시지. 첫 항목은 system. */
    static List<ChatMessage> toLcMessages(JSONArray arr) throws JSONException {
        List<ChatMessage> out = new ArrayList<>();
        Map<String, String> idToName = new HashMap<>();            // 호출 id → 도구 이름(결과 메시지에 이름이 필요하다)
        for (int i = 0; i < arr.length(); i++) {
            JSONObject m = arr.getJSONObject(i);
            String role = m.optString("role");
            if ("system".equals(role)) {
                out.add(SystemMessage.from(m.optString("content")));
            } else if ("assistant".equals(role)) {
                List<ToolExecutionRequest> calls = new ArrayList<>();
                JSONArray tcs = m.optJSONArray("tool_calls");
                if (tcs != null) for (int k = 0; k < tcs.length(); k++) {
                    JSONObject tc = tcs.getJSONObject(k), fn = tc.getJSONObject("function");
                    String id = tc.optString("id"), name = fn.optString("name");
                    idToName.put(id, name);
                    calls.add(ToolExecutionRequest.builder().id(id).name(name).arguments(fn.optString("arguments", "{}")).build());
                }
                String text = m.isNull("content") ? null : m.optString("content", null);
                if (text != null && text.isEmpty()) text = null;
                if (calls.isEmpty()) out.add(AiMessage.from(text == null ? "" : text));
                else out.add(text == null ? AiMessage.from(calls) : AiMessage.from(text, calls));
            } else if ("tool".equals(role)) {
                String id = m.optString("tool_call_id");
                out.add(ToolExecutionResultMessage.from(id, idToName.getOrDefault(id, ""), m.optString("content")));
            } else {                                                 // user
                Object c = m.opt("content");
                if (c instanceof JSONArray) {
                    JSONArray parts = (JSONArray) c;
                    List<Content> contents = new ArrayList<>();
                    for (int k = 0; k < parts.length(); k++) {
                        JSONObject p = parts.getJSONObject(k);
                        String type = p.optString("type");
                        if ("text".equals(type)) contents.add(TextContent.from(p.optString("text")));
                        else if ("image_url".equals(type)) contents.add(ImageContent.from(p.getJSONObject("image_url").optString("url")));
                        else if ("audio_url".equals(type)) {
                            DataUri d = DataUri.parse(p.getJSONObject("audio_url").optString("url"));
                            contents.add(AudioContent.from(d.base64, d.mime));
                        } else if ("video_url".equals(type)) {
                            DataUri d = DataUri.parse(p.getJSONObject("video_url").optString("url"));
                            contents.add(VideoContent.from(d.base64, d.mime));
                        }
                    }
                    if (contents.isEmpty()) contents.add(TextContent.from(""));
                    out.add(UserMessage.from(contents));
                } else out.add(UserMessage.from(c == null ? "" : String.valueOf(c)));
            }
        }
        return out;
    }

    /** data URI("data:audio/wav;base64,....") 분해. */
    static final class DataUri {
        final String mime, base64;
        private DataUri(String mime, String base64) { this.mime = mime; this.base64 = base64; }
        static DataUri parse(String url) {
            int comma = url.indexOf(',');
            String head = comma < 0 ? "" : url.substring(0, comma), data = comma < 0 ? url : url.substring(comma + 1);
            String mime = "application/octet-stream";
            if (head.startsWith("data:")) { String h = head.substring(5); int semi = h.indexOf(';'); mime = semi < 0 ? h : h.substring(0, semi); }
            return new DataUri(mime, data);
        }
    }

    /** 앱 도구(JSON Schema) → LangChain4j 도구 명세. 스키마는 원문 그대로 넘긴다(변환 중 훼손 방지). */
    static List<ToolSpecification> toSpecs(List<Tool> tools) {
        List<ToolSpecification> out = new ArrayList<>();
        if (tools == null) return out;
        for (Tool t : tools) {
            ToolSpecification.Builder b = ToolSpecification.builder().name(t.name()).description(t.description());
            JSONObject p = t.parameters();
            JSONObject props = p == null ? null : p.optJSONObject("properties");
            if (props != null && props.length() > 0) {
                JsonObjectSchema.Builder ob = JsonObjectSchema.builder();
                java.util.Iterator<String> it = props.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    ob.addProperty(k, JsonRawSchema.builder().schema(props.optJSONObject(k).toString()).build());
                }
                JSONArray req = p.optJSONArray("required");
                if (req != null && req.length() > 0) { List<String> r = new ArrayList<>(); for (int i = 0; i < req.length(); i++) r.add(req.optString(i)); ob.required(r); }
                b.parameters(ob.build());
            }
            out.add(b.build());
        }
        return out;
    }

    // ---------------------------------------------------------------- 서버 형식 맞춤(오디오)

    /** 요청 본문의 input_audio 블록을 서버가 읽는 audio_url(data URI) 로 바꿔 보내는 HttpClient 래퍼. */
    static final class AudioUrlFixingClient implements HttpClient {
        private final HttpClient inner;
        AudioUrlFixingClient(HttpClient inner) { this.inner = inner; }

        static String fixBody(String body) {
            if (body == null || !body.contains("\"input_audio\"")) return body;
            try {
                JSONObject o = new JSONObject(body);
                JSONArray msgs = o.optJSONArray("messages");
                if (msgs == null) return body;
                boolean changed = false;
                for (int i = 0; i < msgs.length(); i++) {
                    JSONObject m = msgs.optJSONObject(i);
                    JSONArray parts = m == null ? null : m.optJSONArray("content");
                    if (parts == null) continue;
                    for (int k = 0; k < parts.length(); k++) {
                        JSONObject p = parts.optJSONObject(k);
                        if (p == null || !"input_audio".equals(p.optString("type"))) continue;
                        JSONObject ia = p.optJSONObject("input_audio");
                        if (ia == null) continue;
                        String fmt = ia.optString("format", "wav");
                        String mime = "mp3".equals(fmt) ? "audio/mpeg" : "audio/" + fmt;
                        JSONObject fixed = new JSONObject().put("type", "audio_url")
                                .put("audio_url", new JSONObject().put("url", "data:" + mime + ";base64," + ia.optString("data")));
                        parts.put(k, fixed);
                        changed = true;
                    }
                }
                return changed ? o.toString() : body;
            } catch (JSONException e) { return body; }
        }

        private HttpRequest fixed(HttpRequest r) {
            String nb = fixBody(r.body());
            if (nb == null || nb.equals(r.body())) return r;
            return HttpRequest.builder().method(r.method()).url(r.url()).addHeaders(flat(r.headers())).body(nb).build();
        }

        private static Map<String, String> flat(Map<String, List<String>> h) {
            Map<String, String> m = new HashMap<>();
            for (Map.Entry<String, List<String>> e : h.entrySet()) if (!e.getValue().isEmpty()) m.put(e.getKey(), e.getValue().get(0));
            return m;
        }

        @Override public SuccessfulHttpResponse execute(HttpRequest r) { return inner.execute(fixed(r)); }
        @Override public void execute(HttpRequest r, ServerSentEventParser p, ServerSentEventListener l) { inner.execute(fixed(r), p, l); }
    }

    /** OkHttp 위에 오디오 맞춤 래퍼를 얹은 빌더. */
    static final class AudioFixingBuilder implements HttpClientBuilder {
        private final OkHttpClientBuilder base = new OkHttpClientBuilder();
        @Override public Duration connectTimeout() { return base.connectTimeout(); }
        @Override public HttpClientBuilder connectTimeout(Duration d) { base.connectTimeout(d); return this; }
        @Override public Duration readTimeout() { return base.readTimeout(); }
        @Override public HttpClientBuilder readTimeout(Duration d) { base.readTimeout(d); return this; }
        @Override public HttpClient build() { return new AudioUrlFixingClient(base.build()); }
    }

    // ---------------------------------------------------------------- 한 번의 요청

    /** 한 번의 서버 요청. 글 조각은 l.onToken 으로, 추론은 반환 Turn.reasoning 으로 돌려준다. 오류는 IOException(한국어). */
    GeminiClient.Turn stream(JSONArray openAiMessages, List<Tool> tools, String forcedTool, int maxTokens, GeminiClient.Listener l) throws IOException {
        cancelled = false;
        final StringBuilder text = new StringBuilder(), reasoning = new StringBuilder();
        CompletableFuture<ChatResponse> done = new CompletableFuture<>();
        try {
            Map<String, Object> extra = new HashMap<>();
            Map<String, Object> kw = new HashMap<>(); kw.put("enable_thinking", false);
            extra.put("chat_template_kwargs", kw);                                      // 이 서버는 reasoning_effort 가 아니라 이 필드로 thinking 을 끈다
            if (forcedTool != null) {                                                    // 특정 도구 강제(표준 ToolChoice 는 AUTO/REQUIRED/NONE 뿐이라 요청 본문에 직접 넣는다)
                if ("required".equals(forcedTool)) extra.put("tool_choice", "required");
                else {
                    Map<String, Object> fn = new HashMap<>(); fn.put("name", forcedTool);
                    Map<String, Object> tc = new HashMap<>(); tc.put("type", "function"); tc.put("function", fn);
                    extra.put("tool_choice", tc);
                }
            }
            OpenAiChatRequestParameters params = OpenAiChatRequestParameters.builder()
                    .maxCompletionTokens(maxTokens).customParameters(extra).build();
            OpenAiStreamingChatModel m = OpenAiStreamingChatModel.builder()
                    .httpClientBuilder(new AudioFixingBuilder())
                    .baseUrl(baseUrl).apiKey(apiKey).modelName(model)
                    .temperature(0.9).returnThinking(true)
                    .timeout(Duration.ofMillis(300000)).build();
            ChatRequest req = ChatRequest.builder()
                    .messages(toLcMessages(openAiMessages))
                    .toolSpecifications(toSpecs(tools))
                    .parameters(params).build();
            m.chat(req, new StreamingChatResponseHandler() {
                @Override public void onPartialResponse(String p) {
                    if (cancelled || p == null || p.isEmpty()) return;
                    text.append(p);
                    if (l != null) l.onToken(p);
                }
                @Override public void onPartialThinking(PartialThinking t) { if (t != null && t.text() != null) reasoning.append(t.text()); }
                @Override public void onPartialResponse(dev.langchain4j.model.chat.response.PartialResponse pr, dev.langchain4j.model.chat.response.PartialResponseContext ctx) {
                    handle = ctx.streamingHandle();
                    onPartialResponse(pr.text());
                }
                @Override public void onPartialThinking(PartialThinking t, dev.langchain4j.model.chat.response.PartialThinkingContext ctx) {
                    handle = ctx.streamingHandle();
                    onPartialThinking(t);
                }
                @Override public void onCompleteResponse(ChatResponse r) { done.complete(r); }
                @Override public void onError(Throwable e) { done.completeExceptionally(e); }
            });
            ChatResponse r;
            try { r = done.get(310, TimeUnit.SECONDS); }
            catch (TimeoutException e) { cancel(); throw new IOException("AI 서버 응답이 너무 오래 걸려요. 서버가 깨어나는 중일 수 있으니 잠시 뒤에 다시 말해 주세요."); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); cancel(); throw new IOException("요청이 취소됐어요."); }
            return toTurn(r, text.toString(), reasoning.toString());
        } catch (ExecutionException e) {
            throw mapError(e.getCause() == null ? e : e.getCause());
        } catch (JSONException e) {
            throw new IOException("요청을 만들지 못했어요: " + e.getMessage());
        } catch (RuntimeException e) {
            throw mapError(e);
        } finally {
            handle = null;
        }
    }

    private static GeminiClient.Turn toTurn(ChatResponse r, String streamedText, String streamedReasoning) throws IOException {
        try {
            AiMessage ai = r.aiMessage();
            String text = streamedText.isEmpty() && ai != null && ai.text() != null ? ai.text() : streamedText;
            JSONArray parts = new JSONArray();
            if (!text.isEmpty()) parts.put(new JSONObject().put("text", text));
            List<JSONObject> calls = new ArrayList<>();
            java.util.Set<String> broken = new java.util.HashSet<>();
            int n = 0;
            if (ai != null && ai.hasToolExecutionRequests()) for (ToolExecutionRequest t : ai.toolExecutionRequests()) {
                if (t.name() == null || t.name().isEmpty()) continue;
                JSONObject args; boolean bad = false;
                String a = t.arguments() == null ? "" : t.arguments().trim();
                try { args = a.isEmpty() ? new JSONObject() : new JSONObject(a); }
                catch (JSONException e) { args = new JSONObject(); bad = true; }          // 빈 인자로 속여 실행하지 않는다: 호출 쪽이 모델에게 '인자가 깨졌다'고 알린다
                String id = t.id() == null || t.id().isEmpty() ? "call_" + (++n) + "_" + t.name() : t.id();
                if (bad) broken.add(id);
                JSONObject fc = new JSONObject().put("name", t.name()).put("args", args).put("id", id);
                parts.put(new JSONObject().put("functionCall", fc));
                calls.add(fc);
            }
            GeminiClient.Turn turn = new GeminiClient.Turn(text, parts);
            turn.calls.addAll(calls);
            String reasoning = streamedReasoning.isEmpty() && ai != null && ai.thinking() != null ? ai.thinking() : streamedReasoning;
            turn.reasoning = reasoning == null ? "" : reasoning;
            String fr = r.finishReason() == null ? "" : r.finishReason().name();
            turn.finishReason = "LENGTH".equals(fr) ? "length" : ("TOOL_EXECUTION".equals(fr) ? "tool_calls" : "stop".toLowerCase());
            turn.brokenCallIds.addAll(broken);
            if ("length".equals(turn.finishReason)) for (JSONObject fc : calls) turn.brokenCallIds.add(fc.optString("id"));   // 토큰 한도로 끊긴 응답의 호출은 믿을 수 없다
            return turn;
        } catch (JSONException e) { throw new IOException("응답 정리 실패: " + e.getMessage()); }
    }

    /** LangChain4j 예외 → 기존과 같은 한국어 오류(HTTP 코드와 서버 사유를 함께). */
    static IOException mapError(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof HttpException) {
                HttpException h = (HttpException) t;
                return new IOException(GeminiClient.friendlyError(h.statusCode(), h.getMessage()));
            }
            if (t instanceof java.net.UnknownHostException || t instanceof java.net.ConnectException)
                return new IOException("AI 서버에 연결하지 못했어요. 인터넷 연결을 확인해 주세요.");
            if (t instanceof java.net.SocketTimeoutException)
                return new IOException("AI 서버 응답이 너무 오래 걸려요. 서버가 깨어나는 중일 수 있으니 잠시 뒤에 다시 말해 주세요.");
            if (t.getCause() == t) break;
        }
        String msg = String.valueOf(e.getMessage());
        if (msg.contains("Failed to connect") || msg.contains("Unable to resolve host") || msg.contains("UnknownHost"))
            return new IOException("AI 서버에 연결하지 못했어요. 인터넷 연결을 확인해 주세요.");
        if (msg.toLowerCase(java.util.Locale.ROOT).contains("timeout") || msg.contains("timed out"))
            return new IOException("AI 서버 응답이 너무 오래 걸려요. 서버가 깨어나는 중일 수 있으니 잠시 뒤에 다시 말해 주세요.");
        return new IOException("AI 서버와 통신하지 못했어요: " + (msg.length() > 120 ? msg.substring(0, 120) + "…" : msg));
    }
}
