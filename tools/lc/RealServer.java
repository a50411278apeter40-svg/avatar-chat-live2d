import com.live2d.demo.chat.*; import com.live2d.demo.chat.tools.*; import org.json.*; import java.util.*;
/** 실서버(HF Space)에 완성된 앱 코드(GeminiClient.runWithTools + 실제 도구 49개)를 붙여 도구 호출·연속 호출이 되는지 본다. */
public class RealServer {
    public static void main(String[] a) throws Exception {
        GeminiClient.baseUrl = "https://peterpeter8585-ai-workflow.hf.space/v1";
        List<Tool> tools = new ArrayList<>(MoreTools.buildMore());
        System.out.println("도구 " + tools.size() + "개(이 시험은 MoreTools 만, 앱은 아바타·파일 도구 포함)");
        String[] qs = a.length > 0 ? a : new String[]{"지금 몇 시야?", "12.5*8+3 계산해줘", "지금 몇 시인지 확인하고, 그 시각에서 2+3*4 도 계산해서 둘 다 알려줘", "안녕! 오늘 기분 어때?"};
        for (String q : qs) {
            final List<String> said = new ArrayList<>(), acts = new ArrayList<>(), obs = new ArrayList<>(), think = new ArrayList<>();
            List<String> names = new ArrayList<>(); for (Tool t : tools) names.add(t.name());
            final StreamParser parser = new StreamParser(names);
            final SpeechHold hold = new SpeechHold(new SpeechHold.Sink() {
                public void say(StreamParser.Segment s) { if (!s.text.isEmpty()) said.add(s.text); }
                public void think(String t) { think.add(t); }
                public void carryActions(List<StreamParser.Action> x) { parser.addPending(x); }
            });
            List<GeminiClient.Message> h = new ArrayList<>(); h.add(new GeminiClient.Message("user", q));
            GeminiClient c = new GeminiClient("google/gemma-4-E4B-it"); long t0 = System.currentTimeMillis(); String err = null;
            try {
                c.runWithTools("당신은 아바타 도우미입니다. 한국어로 짧게 답하세요.", h, tools, 8, new GeminiClient.Listener() {
                    public void onTurnStart() { hold.startRound(); }
                    public void onToken(String t) { hold.firstChunk(System.currentTimeMillis()); for (StreamParser.Segment s : parser.feed(t)) hold.add(s); }
                    public boolean onTurnEnd(boolean hasCalls) { for (StreamParser.Segment s : parser.flush()) hold.add(s); boolean f = hold.looksFaked(hasCalls); hold.endRound(hasCalls || f); return f; }
                }, new GeminiClient.ToolObserver() {
                    public void onToolStart(String n, JSONObject x) { acts.add(n + x); }
                    public void onToolEnd(String n, String res) { obs.add(res.length() > 60 ? res.substring(0, 60) : res); }
                    public void onNote(String m) { think.add("note:" + m); }
                    public void onWait(boolean w) { }
                    public void onReasoning(String t) { think.add("reason:" + t); }
                });
            } catch (Exception e) { err = e.getMessage(); }
            System.out.println("\n=== " + q + "  (" + (System.currentTimeMillis() - t0) / 1000 + "s)");
            System.out.println("  호출: " + acts); System.out.println("  결과: " + obs); System.out.println("  말: " + said); if (!think.isEmpty()) System.out.println("  생각: " + think);
            if (err != null) System.out.println("  오류: " + err); if (c.stoppedNotice != null) System.out.println("  중단안내: " + c.stoppedNotice); if (c.fakeGaveUp) System.out.println("  fakeGaveUp=true(모델이 호출 못 냄)");
        }
    }
}
