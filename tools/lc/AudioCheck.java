package com.live2d.demo.chat;
import org.json.*; import java.util.*;
public class AudioCheck { public static void main(String[] a) throws Exception {
    String b64 = Base64.getEncoder().encodeToString(new byte[]{1,2,3,4});
    List<GeminiClient.Message> h = new ArrayList<>();
    JSONArray parts = new JSONArray().put(new JSONObject().put("text", "이 소리 뭐야"))
        .put(new JSONObject().put("inlineData", new JSONObject().put("mimeType","audio/wav").put("data",b64)))
        .put(new JSONObject().put("inlineData", new JSONObject().put("mimeType","image/png").put("data",b64)))
        .put(new JSONObject().put("inlineData", new JSONObject().put("mimeType","video/mp4").put("data",b64)));
    h.add(new GeminiClient.Message("user", parts));
    JSONArray msgs = GeminiClient.requestMessages("시스템", h, new ArrayList<>());
    GeminiClient.baseUrl = "http://127.0.0.1:8765/v1";
    GeminiClient.Turn t = new LcClient(GeminiClient.baseUrl, "1234", "m").stream(msgs, new ArrayList<>(), null, 2048, null);
    System.out.println("응답 글: " + t.text);
} }
