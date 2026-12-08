import com.live2d.demo.chat.*; import com.live2d.demo.chat.tools.*; import org.json.*; import java.util.*;
/** 새 프로토콜(글 속 <tool_call>) 종단 시험: 파이썬 tool_text_e2e.py 와 같은 시나리오. 서버(TXT_ 모드)는 프로토콜을 어기면 빈 응답을 준다. */
public class TextProto {
    static class R { List<String> said = new ArrayList<>(), think = new ArrayList<>(), acts = new ArrayList<>(), obs = new ArrayList<>(); int reqs; String err; String stopped; boolean gaveUp; List<GeminiClient.Message> hist; }
    static List<String> lines() throws Exception { java.io.File f = new java.io.File("/tmp/oa/reqs.jsonl"); return f.exists() ? java.nio.file.Files.readAllLines(f.toPath()) : new ArrayList<>(); }
    static List<Tool> tools() { List<Tool> t = new ArrayList<>(MoreTools.buildMore()); return t; }
    static R run(String q, GeminiClient c, List<GeminiClient.Message> h, List<Tool> tools) throws Exception {
        final R r = new R(); r.hist = h;
        final List<String> names = new ArrayList<>(); for (Tool t : tools) names.add(t.name());
        final StreamParser parser = new StreamParser(names);
        final SpeechHold hold = new SpeechHold(new SpeechHold.Sink() {
            public void say(StreamParser.Segment s) { if (!s.text.isEmpty()) r.said.add(s.text); }
            public void think(String t) { r.think.add("think:" + t); }
            public void carryActions(List<StreamParser.Action> a) { parser.addPending(a); }
        });
        h.add(new GeminiClient.Message("user", q)); int before = lines().size();
        try {
            c.runWithTools("시스템", h, tools, 8, new GeminiClient.Listener() {
                public void onTurnStart() { hold.startRound(); }
                public void onToken(String t) { hold.firstChunk(System.currentTimeMillis()); for (StreamParser.Segment s : parser.feed(t)) hold.add(s); }
                public boolean onTurnEnd(boolean hasCalls) { for (StreamParser.Segment s : parser.flush()) hold.add(s); boolean f = hold.looksFaked(hasCalls); hold.endRound(hasCalls || f); return f; }
            }, new GeminiClient.ToolObserver() {
                public void onToolStart(String n, JSONObject a) { r.acts.add(n); }
                public void onToolEnd(String n, String res) { r.obs.add(n + "=" + res); }
                public void onNote(String m) { r.think.add("note:" + m); }
                public void onWait(boolean w) { }
                public void onReasoning(String t) { r.think.add("reason:" + t); }
            });
        } catch (Exception e) { r.err = e.getMessage(); }
        r.reqs = lines().size() - before; r.stopped = c.stoppedNotice; r.gaveUp = c.fakeGaveUp; return r;
    }
    static R run(String q) throws Exception { return run(q, new GeminiClient("m"), new ArrayList<>(), tools()); }
    static JSONObject body(int i) throws Exception { return new JSONObject(lines().get(i)).getJSONObject("body"); }
    static List<String> bad = new ArrayList<>();
    static void chk(boolean c, String m) { if (!c) bad.add(m); }
    static void show(String l, R r) { System.out.println("=== " + l + "\n  요청 " + r.reqs + " | 말 " + r.said + "\n  호출 " + r.acts + " | 생각 " + r.think + (r.err != null ? "\n  오류 " + r.err : "")); }
    static boolean said(R r, String s) { for (String x : r.said) if (x.contains(s)) return true; return false; }
    public static void main(String[] a) throws Exception {
        GeminiClient.baseUrl = "http://127.0.0.1:8765/v1";
        int s0 = lines().size(); R r = run("TXT_TIME 지금 몇 시야"); show("1 시각", r);
        chk(r.reqs == 2 && said(r, "지금은") && said(r, "2026"), "1: 도구 결과를 읽고 답하지 않음 " + r.said + " 요청 " + r.reqs);
        for (int i = s0; i < s0 + r.reqs; i++) {
            JSONObject b = body(i);
            chk(!b.has("tools"), "프로토콜: 서버로 tools 를 보냄");
            JSONArray ms = b.getJSONArray("messages"); String sys = ms.getJSONObject(0).getString("content");
            chk(sys.contains("<tool_call>") && sys.contains("- datetime_info("), "프로토콜: 시스템 프롬프트에 도구 목록·규칙 없음");
            for (int k = 0; k < ms.length(); k++) chk(!"tool".equals(ms.getJSONObject(k).optString("role")), "프로토콜: role:tool 이 서버로 감");
        }
        { JSONArray ms = body(s0 + 1).getJSONArray("messages"); boolean userRes = false, asstCall = false;
          for (int k = 0; k < ms.length(); k++) { JSONObject m = ms.getJSONObject(k); String c = m.optString("content"); if ("user".equals(m.optString("role")) && c.startsWith("도구 결과:")) userRes = true; if ("assistant".equals(m.optString("role")) && c.contains("<tool_call>")) asstCall = true; }
          chk(userRes, "프로토콜: 결과가 user 메시지('도구 결과:')로 안 감"); chk(asstCall, "프로토콜: 호출이 글로 안 돌아감"); }
        for (String x : r.said) chk(!x.toLowerCase().contains("tool_call") && !x.contains("{"), "말에 호출 글자가 샘 " + x);

        r = run("TXT_CHAIN 서울 날씨 확인하고 통계"); show("2 연쇄", r);
        chk(r.reqs == 3 && r.acts.size() == 2 && said(r, "두 단계를 마쳤어요"), "2: 연쇄 " + r.reqs + " " + r.acts + " " + r.said);
        r = run("TXT_PAR 서울 부산"); show("3 동시 2개", r);
        chk(r.acts.size() == 2 && said(r, "둘 다 확인했어요"), "3: 동시 호출 결과 순서 " + r.said);
        r = run("TXT_STR 계산"); show("4 arguments 문자열", r);
        chk(!r.obs.isEmpty() && r.obs.get(0).contains("103"), "4: 문자열 인자가 안 옮겨짐 " + r.obs);
        r = run("TXT_CUT 길게 써줘"); show("5 끊긴 호출", r);
        chk(r.reqs <= 3, "5: 끊긴 응답이 연속인데 계속 요청 " + r.reqs);
        chk(r.stopped != null && r.stopped.contains("끊겨"), "5: 사용자 안내 없음 " + r.stopped);
        for (String x : r.said) chk(!x.contains("{") && !x.contains("tool_call"), "5: 잘린 호출 글이 말로 샘 " + x);
        r = run("TXT_LEAD 시각"); show("6 호출 앞 군말", r);
        chk(!said(r, "확인해 볼게요") && r.acts.size() == 1 && said(r, "확인했어요"), "6: 군말이 말로 나감 " + r.said);
        r = run("TXT_NONE 안녕"); show("7 일반 대화", r);
        chk(r.reqs == 1 && said(r, "안녕하세요") && r.acts.isEmpty(), "7: 일반 대화 " + r.reqs + " " + r.said);
        r = run("TXT_UNKNOWN 시간"); show("8 없는 도구", r);
        chk(said(r, "확인했어요"), "8: 스스로 고치지 못함 " + r.said);
        r = run("TXT_IGNORE 지금 몇 시야"); show("9 모델이 무시", r);
        chk(r.reqs == 1 && r.acts.isEmpty() && r.gaveUp, "9: 요청 1·실행 0·fakeGaveUp 이어야 함 " + r.reqs + " " + r.acts + " " + r.gaveUp);
        { String all = r.think.toString(); chk(!all.contains("앱이 대신") && !all.contains("다시 요청"), "9: 금지 안내가 나옴"); }
        int b0 = lines().size(); r = run("TXT_NUDGE 지금 몇 시야"); show("10 직접 호출 지시", r);
        chk(r.reqs == 2 && body(b0).getJSONArray("messages").toString().contains("도구를 직접 호출해서"), "10: 첫 요청에 지시가 없음");
        { JSONArray ms = body(b0 + 1).getJSONArray("messages"); boolean left = false; for (int k = 0; k < ms.length(); k++) { JSONObject m = ms.getJSONObject(k); if ("user".equals(m.optString("role")) && m.optString("content").contains("도구를 직접 호출해서")) left = true; } chk(!left, "10: 도구 결과 뒤 요청에 지시가 남음"); }
        chk(r.acts.size() == 1 && said(r, "지금은"), "10: 지시를 보고 호출·답하지 않음");
        { boolean saved = false; for (GeminiClient.Message m : r.hist) if (m.rawParts != null && m.rawParts.toString().contains("도구를 직접 호출해서")) saved = true; chk(!saved, "10: 저장 대화에 지시가 남음"); }
        r = run("TXT_REASON 지금 몇 시야"); show("11 평문 추론", r);
        chk(!said(r, "확인해야겠") && !said(r, "datetime_info"), "11: 추론이 말로 샘 " + r.said);
        chk(r.think.toString().contains("datetime_info") && said(r, "지금은"), "11: 추론이 풍선으로 안 가거나 답이 없음 " + r.think + r.said);
        r = run("TXT_RC 지금 몇 시야"); show("12 reasoning_content", r);
        chk(r.think.toString().contains("reason:시각을 물었으니"), "12: reasoning_content 가 풍선에 안 나옴 " + r.think);
        r = run("TXT_THINKCALL 시각 확인하고 계산"); show("15 [think:]+호출 연속", r);
        chk(r.reqs == 3 && r.acts.size() == 2, "15: 요청 3·호출 2 여야 함 " + r.reqs + " " + r.acts);
        { int th = 0; for (String x : r.think) if (x.startsWith("think:")) th++; chk(th >= 2, "15: 호출 앞 생각이 풍선으로 안 감 " + r.think); }
        chk(said(r, "지금은") && said(r, "계산은 2"), "15: 최종 답 " + r.said);
        for (String x : r.said) chk(!x.toLowerCase().contains("think") && !x.contains("tool_call") && !x.contains("[") && !x.contains("{"), "15: 말에 생각·호출 글자가 샘 " + x);
        // 14 후속 질문 3턴
        GeminiClient c = new GeminiClient("m"); List<GeminiClient.Message> h = new ArrayList<>(); List<Tool> tl = tools(); List<String> outs = new ArrayList<>();
        for (String q : new String[]{"TXT_FOLLOW 지금 몇 시야", "TXT_FOLLOW 2+2 는", "TXT_FOLLOW 또 시간"}) {
            R rr = run(q, c, h, tl); outs.add(rr.reqs + "/" + rr.acts.size() + "/" + (said(rr, "번째 답") ? "답" : "무답"));
        }
        System.out.println("=== 14 후속 질문: " + outs);
        for (String o : outs) chk(o.equals("2/1/답"), "14: 후속 질문에서 도구가 안 불리거나 요청 수가 다름 " + outs);
        chk(body(lines().size() - 1).optInt("max_completion_tokens", body(lines().size() - 1).optInt("max_tokens", 0)) >= 2000, "max_tokens 가 없거나 작음");
        System.out.println("\n문제 " + bad.size() + "개: " + bad);
    }
}
