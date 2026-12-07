import com.live2d.demo.chat.*; import org.json.*; import java.util.*;
public class NoRetryTest {
    static Tool tool(final String n, final String ret) { return new Tool() {
        public String name() { return n; } public String description() { return n; }
        public JSONObject parameters() { try { return new JSONObject().put("type","object").put("properties", new JSONObject()); } catch (Exception e) { return null; } }
        public String run(JSONObject a) { return ret; } }; }
    static List<String> reqs() throws Exception {
        List<String> out = new ArrayList<>();
        java.io.File f = new java.io.File("/tmp/oa/reqs.jsonl"); if (!f.exists()) return out;
        for (String l : java.nio.file.Files.readAllLines(f.toPath())) out.add(l); return out;
    }
    static String run(final String label, String question, final List<String> said, final List<String> think, final int[] nCalls) throws Exception {
        GeminiClient.baseUrl = "http://127.0.0.1:8765/v1";
        List<Tool> tools = new ArrayList<>();
        for (String n : new String[]{"navigate_browser","calculator","weather"}) tools.add(tool(n, "ok"));
        tools.add(tool("datetime_info", "2026-12-06 16:31:44 (일요일, Asia/Seoul)"));
        final List<String> names = new ArrayList<>(); for (Tool t : tools) names.add(t.name());
        final StreamParser parser = new StreamParser(names);
        final SpeechHold hold = new SpeechHold(new SpeechHold.Sink() {
            public void say(StreamParser.Segment s) { if (!s.text.isEmpty()) said.add(s.text); }
            public void think(String t) { think.add("생각:" + t); }
            public void carryActions(List<StreamParser.Action> a) { parser.addPending(a); }
        });
        List<GeminiClient.Message> h = new ArrayList<>(); h.add(new GeminiClient.Message("user", question));
        int before = reqs().size();
        GeminiClient c = new GeminiClient("m");
        c.runWithTools("시스템", h, tools, 6, new GeminiClient.Listener() {
            public void onTurnStart() { hold.startRound(); }
            public void onToken(String t) { hold.firstChunk(System.currentTimeMillis()); for (StreamParser.Segment s : parser.feed(t)) hold.add(s); }
            public boolean onTurnEnd(boolean hasCalls) {
                for (StreamParser.Segment s : parser.flush()) hold.add(s);
                boolean faked = hold.looksFaked(hasCalls); hold.endRound(hasCalls || faked); return faked; }
        }, new GeminiClient.ToolObserver() {
            public void onToolStart(String n, JSONObject a) { think.add("실행:" + n); nCalls[0]++; }
            public void onToolEnd(String n, String r) { think.add("결과:" + r); }
            public void onNote(String m) { think.add("안내:" + m); }
            public void onWait(boolean w) { }
        });
        System.out.println("=== " + label + "\n  서버 요청 수: " + (reqs().size() - before) + "\n  생각/실행: " + think + "\n  말: " + said + "\n  fakeGaveUp=" + c.fakeGaveUp);
        return String.valueOf(reqs().size() - before) + "|" + c.fakeGaveUp;
    }
    public static void main(String[] a) throws Exception {
        List<String> bad = new ArrayList<>();
        // 1) 스크린샷 그대로: 시간 질문 + 모델이 지시를 무시하고 생각만 함 -> 앱이 대신 실행하지 않는다(사용자 지시: 반드시 모델이 도구로), 재요청도 없다
        List<String> s1 = new ArrayList<>(), t1 = new ArrayList<>(); int[] n1 = {0};
        String r1 = run("시간 질문(모델이 도구를 무시)", "IGNORE_MODE 지금 몇 시야", s1, t1, n1);
        if (!r1.equals("1|true")) bad.add("시간: 요청 1번에 fakeGaveUp=true 여야 함(재요청·대신 실행 없음): " + r1);
        if (n1[0] != 0) bad.add("시간: 앱이 도구를 대신 실행함(금지): " + n1[0]);
        if (t1.toString().contains("앱이 대신")) bad.add("시간: '앱이 대신' 안내가 나옴(금지)");
        if (t1.toString().contains("다시 요청")) bad.add("시간: '다시 요청' 안내가 나옴");
        for (String x : s1) if (x.contains("해야겠")) bad.add("시간: 계획 글이 말로 샘: " + x);
        // 1-b) 모델이 지시를 따르면 실제로 도구를 부른다: 요청 2번, 첫 요청에만 지시, 저장 대화(history)엔 없음
        List<String> s1b = new ArrayList<>(), t1b = new ArrayList<>(); int[] n1b = {0};
        int before = reqs().size();
        String r1b = run("시간 질문(모델이 지시를 따름)", "NUDGE_MODE 지금 몇 시야", s1b, t1b, n1b);
        List<String> all = reqs();
        if (!r1b.startsWith("2|")) bad.add("지시: 요청이 2번이어야 함: " + r1b);
        if (all.size() - before == 2) {
            if (!all.get(before).contains("도구를 직접 호출해서")) bad.add("지시: 첫 요청에 도구 호출 지시가 없음");
            if (all.get(before + 1).contains("도구를 직접 호출해서")) bad.add("지시: 도구 결과 뒤 요청에도 지시가 남음");
        }
        if (n1b[0] != 1) bad.add("지시: 모델이 도구를 정확히 1번 불러야 함: " + n1b[0]);
        if (!s1b.toString().contains("지금은")) bad.add("지시: 최종 답을 말하지 않음");
        // 2) 일반 질문: 생각만 하면 재요청 없이 끝, 안내 문장은 컨트롤러가 말하니 여기선 fakeGaveUp 로 확인
        List<String> s2 = new ArrayList<>(), t2 = new ArrayList<>(); int[] n2 = {0};
        String r2 = run("일반 질문(계획만 말함)", "PLAN_MODE NONAME 네이버 열어줘", s2, t2, n2);
        if (!r2.equals("1|true")) bad.add("일반: 요청 1번에 fakeGaveUp=true 여야 함: " + r2);
        if (n2[0] != 0) bad.add("일반: 도구가 실행되면 안 됨: " + n2[0]);
        if (t2.toString().contains("다시 요청")) bad.add("일반: '다시 요청' 안내가 나옴");
        for (String x : s2) if (x.contains("해야겠")) bad.add("일반: 계획 글이 말로 샘: " + x);
        System.out.println("\n문제: " + (bad.isEmpty() ? "없음" : bad));
    }
}
