import com.live2d.demo.chat.*; import com.live2d.demo.chat.tools.*; import org.json.*; import java.util.*;
public class Audit {
    static class R { List<String> said = new ArrayList<>(), think = new ArrayList<>(); int reqs; boolean gaveUp; String err; String stopped; List<String> results = new ArrayList<>(); }
    static int nReqs() throws Exception { java.io.File f = new java.io.File("/tmp/oa/reqs.jsonl"); return f.exists() ? java.nio.file.Files.readAllLines(f.toPath()).size() : 0; }
    static String lastBody(int from) throws Exception { List<String> l = java.nio.file.Files.readAllLines(new java.io.File("/tmp/oa/reqs.jsonl").toPath()); return l.get(from); }
    static R run(String q) throws Exception {
        GeminiClient.baseUrl = "http://127.0.0.1:8765/v1";
        final R r = new R();
        List<Tool> tools = new ArrayList<>(MoreTools.buildMore());
        final List<String> names = new ArrayList<>(); for (Tool t : tools) names.add(t.name());
        final StreamParser parser = new StreamParser(names);
        final SpeechHold hold = new SpeechHold(new SpeechHold.Sink() {
            public void say(StreamParser.Segment s) { if (!s.text.isEmpty()) r.said.add(s.text); }
            public void think(String t) { r.think.add("생각:" + t); }
            public void carryActions(List<StreamParser.Action> a) { parser.addPending(a); }
        });
        List<GeminiClient.Message> h = new ArrayList<>(); h.add(new GeminiClient.Message("user", q));
        int before = nReqs(); GeminiClient c = new GeminiClient("m");
        try {
            c.runWithTools("시스템", h, tools, 6, new GeminiClient.Listener() {
                public void onTurnStart() { hold.startRound(); }
                public void onToken(String t) { hold.firstChunk(System.currentTimeMillis()); for (StreamParser.Segment s : parser.feed(t)) hold.add(s); }
                public boolean onTurnEnd(boolean hasCalls) { for (StreamParser.Segment s : parser.flush()) hold.add(s); boolean f = hold.looksFaked(hasCalls); hold.endRound(hasCalls || f); return f; }
            }, new GeminiClient.ToolObserver() {
                public void onToolStart(String n, JSONObject a) { r.think.add("실행:" + n + a); }
                public void onToolEnd(String n, String res) { r.results.add(n + "=" + res); }
                public void onNote(String m) { r.think.add("안내:" + m); }
                public void onWait(boolean w) { }
                public void onReasoning(String t) { r.think.add("생각:" + t); }
            });
        } catch (Exception e) { r.err = e.getMessage(); }
        r.reqs = nReqs() - before; r.gaveUp = c.fakeGaveUp; r.stopped = c.stoppedNotice; return r;
    }
    static void show(String label, R r) { System.out.println("=== " + label + "\n  요청 " + r.reqs + "회 | 생각/실행 " + r.think + "\n  도구 결과 " + r.results + "\n  말 " + r.said + (r.err != null ? "\n  오류 " + r.err : "")); }
    public static void main(String[] a) throws Exception {
        List<String> found = new ArrayList<>();
        // 1) 서버가 추론을 reasoning_content 로 보냄 -> 생각 풍선에 나와야 한다
        R r1 = run("SRV_REASON 지금 몇 시야"); show("1. reasoning_content", r1);
        if (!r1.think.toString().contains("datetime_info 도구를 써야 한다")) found.add("1: 서버의 reasoning_content 가 생각 풍선에 안 나옴(앱이 버림)");
        // 2) 서버가 인자를 {"input": ...} 로 감쌈 -> 계산이 되어야 한다
        R r2 = run("SRV_INPUT 2+3*4 계산해"); show("2. {input:...} 인자", r2);
        if (r2.results.toString().contains("오류") || !r2.results.toString().contains("14")) found.add("2: 서버가 {input:...} 로 감싼 인자를 도구가 못 읽음: " + r2.results);
        // 3) 없는 도구 이름 -> 사용 가능한 도구를 알려 줘서 스스로 고칠 수 있어야 한다
        R r3 = run("SRV_NOTOOL 시간 알려줘"); show("3. 없는 도구 이름", r3);
        String res3 = r3.results.isEmpty() ? "" : r3.results.get(0);
        if (!res3.contains("datetime_info")) found.add("3: 알 수 없는 도구일 때 쓸 수 있는 도구 이름을 안 알려 줌: " + res3);
        // 4) 토큰 한도로 잘린 응답(finish_reason=length, 인자 JSON 끊김) -> 빈 인자로 실행하면 안 된다
        R r4 = run("SRV_LENGTH 파일에 길게 써줘"); show("4. 잘린 응답", r4);
        if (r4.results.toString().contains("write_file=") && !r4.results.toString().contains("끊겨서 실행하지 않았어요")) found.add("4: 깨진 인자인데 실행됨: " + r4.results);
        if (r4.reqs > 3) found.add("4: 끊긴 응답이 연속인데 계속 요청함(요청 " + r4.reqs + "회)");
        if (r4.stopped == null) found.add("4: 연속으로 끊겼는데 사용자에게 알리는 문장이 없음");
        // 6) 동시 호출 2개: 결과가 순서대로 모두 돌아가 서버가 둘을 구분해 답해야 한다
        R r6 = run("SRV_PARALLEL 서울이랑 부산"); show("6. 동시 호출", r6);
        if (!r6.said.toString().contains("둘 다 확인했어요")) found.add("6: 동시 호출의 결과가 순서대로 모델에 안 돌아감: " + r6.said);
        if (r6.results.size() != 2) found.add("6: 도구 결과가 2개여야 함: " + r6.results.size());
        // 5) 요청에 max_tokens 를 보내는가(서버 기본 1024 에서 잘림 방지)
        String body = lastBody(nReqs() - 1);
        boolean hasMax = body.contains("\"max_tokens\"") || body.contains("\"max_completion_tokens\"");
        System.out.println("=== 5. 요청 본문에 max_tokens: " + hasMax);
        if (!hasMax) found.add("5: 요청에 max_tokens 가 없어 서버 기본값 1024 에서 응답이 잘림");
        System.out.println("\n발견된 문제 " + found.size() + "개:"); for (String f : found) System.out.println("  - " + f);
    }
}
