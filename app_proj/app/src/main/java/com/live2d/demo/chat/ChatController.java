package com.live2d.demo.chat;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.live2d.demo.chat.tools.AvatarTools;
import com.live2d.demo.chat.tools.BrowserTools;
import com.live2d.demo.chat.tools.FileTools;
import com.live2d.demo.JniBridgeJava;
import com.live2d.demo.chat.tools.MoreTools;
import com.live2d.demo.chat.tools.SystemTools;
import com.live2d.demo.chat.tools.WebTools;

import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** 입력 -> Gemini(도구 호출 포함) 스트리밍 -> 문장별 동작 + edge-tts 읽기 + 말풍선. 모든 UI 콜백은 메인 스레드에서 호출된다. */
public class ChatController {
    public interface Ui {
        void showBubble(String text, boolean user);
        void hideBubble(long afterMs);
        void setBusy(boolean busy);
        void notice(String msg);
        /** ReAct 추론·도구 사용·결과를 구름 모양 생각 풍선에 보여 준다(말풍선·TTS 와 완전히 별개). kind = think | act | observe | warn | note */
        void showThought(String kind, String text);
        /** 한 번의 응답(생각·도구 사용)이 끝났을 때: 생각 풍선을 잠시 뒤 닫는다. */
        void endThoughts(long afterMs);
    }

    /** ReAct 연속 호출 한도: 생각 → 도구 → 관찰을 이 횟수까지 이어 간다. */
    public static final int MAX_TOOL_ROUNDS = 40;

    private final Context ctx;
    private final Ui ui;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile ChatStore store;                       // 현재 대화 폴더의 저장소(대화를 바꾸면 새로 연다)
    private final ConversationManager convs;                 // 여러 대화 목록·전환·삭제
    private final AndroidMedia media = new AndroidMedia();   // 영상 프레임·PDF 쪽·썸네일
    private final Avatar avatar;
    private final String systemPrompt;
    private final String model;
    private final List<Tool> tools = new ArrayList<>();
    private final Speaker speaker;
    private GeminiClient client;
    private Thread worker;
    private volatile boolean cancelled = false;
    private volatile boolean streamDone = true;
    private boolean speaking = false;
    private final StringBuilder bubbleText = new StringBuilder();
    private final java.util.ArrayDeque<StreamParser.Segment> pendingActions = new java.util.ArrayDeque<>();

    public ChatController(Context ctx, Ui ui, Avatar avatar, String model,
                          BrowserTools.Host browserHost, SystemTools.Info sysInfo) throws Exception {
        this.ctx = ctx.getApplicationContext();
        this.ui = ui; this.avatar = avatar; this.model = model;
        this.systemPrompt = readAsset("system_prompt.txt");
        this.convs = new ConversationManager(new File(ctx.getFilesDir(), "history"));
        openCurrentStore();

        // ---- 도구 등록 (데스크톱과 같은 이름): 실패한 그룹은 건너뛰고 앱은 계속 동작
        File work = new File(ctx.getFilesDir(), "workspace");
        tools.addAll(FileTools.build(work));
        tools.addAll(WebTools.build());
        tools.addAll(MoreTools.build(new MoreTools.FilesDir() { public File get() { return convs.filesDir(convs.currentId()); } }));   // 올린 파일 3 + 추가 9
        final com.live2d.demo.chat.tools.PythonTool pyTool;
        try { pyTool = new com.live2d.demo.chat.tools.PythonTool(new ChaquopyEngine(this.ctx, new File(ctx.getFilesDir(), "workspace"))); tools.add(pyTool); selfCheckPython(pyTool); }                          // Python_REPL: 폰 안의 진짜 파이썬(Chaquopy)
        catch (Throwable e) { JniBridgeJava.DIAG.add("파이썬 도구 등록 실패: " + e); }
        tools.addAll(SystemTools.build(sysInfo));
        tools.addAll(AvatarTools.build(avatar, new AvatarTools.Dispatcher() { public void post(Runnable r) { main.post(r); } }));
        if (browserHost != null) tools.addAll(BrowserTools.build(browserHost));

        this.speaker = new Speaker(ctx, "ko-KR-SunHiNeural", "+0%", new Speaker.Listener() {
            @Override public void onSpeakStart(String text, boolean usedEdge) { avatar.setSpeaking(true); }
            @Override public void onMouth(float open) { avatar.setMouth(open); }
            @Override public void onSegmentEnd() { avatar.setMouth(0f); speaking = false; onSegmentSpoken(); }
            @Override public void onAllDone() { speaking = false; avatar.setSpeaking(false); maybeIdle(); }
            @Override public void onNotice(String msg) { ChatController.this.ui.notice(msg); }
        });
    }

    // ---------------------------------------------------------------- 여러 대화 / 첨부
    private void openCurrentStore() {
        ChatStore st = new ChatStore(convs.folder(convs.currentId()));
        st.decoder = media;
        st.load();
        this.store = st;
    }

    private boolean busy() { return worker != null && worker.isAlive(); }

    public List<ConversationManager.Item> conversations(String query) { return convs.search(query); }
    public String currentConversationId() { return convs.currentId(); }
    public String currentTitle() { ConversationManager.Item x = convs.get(convs.currentId()); return x == null ? "대화" : x.title; }

    /** 새 대화를 시작한다. 답하는 중이면 거절(기록이 섞이지 않게). */
    public boolean newConversation() {
        if (busy()) { ui.notice("답하는 중이라 잠시 뒤에 바꿀 수 있어요."); return false; }
        stopSpeaking();
        store.save();
        convs.newConversation("새 대화");
        openCurrentStore();
        return true;
    }

    public boolean switchConversation(String id) {
        if (busy()) { ui.notice("답하는 중이라 잠시 뒤에 바꿀 수 있어요."); return false; }
        if (id.equals(convs.currentId())) return false;
        stopSpeaking();
        store.save();
        if (!convs.switchTo(id)) return false;
        openCurrentStore();
        return true;
    }

    public boolean deleteConversation(String id) {
        if (busy() && id.equals(convs.currentId())) { ui.notice("답하는 중에는 지금 대화를 지울 수 없어요."); return false; }
        boolean cur = id.equals(convs.currentId());
        boolean ok = convs.delete(id);
        if (ok && cur) openCurrentStore();
        return ok;
    }

    public void renameConversation(String id, String title) { convs.rename(id, title); }

    /** 화면에 보여 줄 대화 내용(도구 호출은 생략): [role, text, atts...]. id 가 비면 현재 대화. */
    public List<GeminiClient.Message> messagesOf(String id) {
        if (id == null || id.isEmpty() || id.equals(convs.currentId())) return new ArrayList<>(store.messages);
        ChatStore st = new ChatStore(convs.folder(id));
        st.load();
        return new ArrayList<>(st.messages);
    }

    /** 사진·문서 등을 현재 대화 폴더로 복사한다(이름·크기·종류 메타를 돌려준다). 오래 걸릴 수 있어 백그라운드 스레드에서 부른다. */
    public JSONObject addUpload(InputStream in, String displayName) throws Exception {
        return Attachments.save(in, displayName, convs.filesDir(convs.currentId()));
    }

    public File filesDir() { return convs.filesDir(convs.currentId()); }

    public File thumbnail(JSONObject att) { return thumbnail(att, convs.currentId()); }

    /** 미리보기용 썸네일(JPEG) 파일. 없으면 만들어 캐시한다. convId 는 그 첨부가 속한 대화. */
    public File thumbnail(JSONObject att, String convId) {
        try {
            File f = new File(att.optString("path"));
            File td = new File(convs.folder(convId), "thumbs");
            td.mkdirs();
            File t = new File(td, f.getName() + ".jpg");
            if (!t.exists()) {
                byte[] b = media.thumbnail(f, att.optString("kind", FileReader.kindOf(f.getName())), 220);
                if (b != null) java.nio.file.Files.write(t.toPath(), b);
            }
            return t.exists() ? t : null;
        } catch (Throwable e) { return null; }
    }

    public int toolCount() { return tools.size(); }
    public int restoredCount() { return store.messages.size(); }
    public boolean hasSummary() { return !store.summary.isEmpty(); }

    private String readAsset(String name) throws Exception {
        try (InputStream is = ctx.getAssets().open(name)) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[4096]; int n;
            while ((n = is.read(b)) > 0) bo.write(b, 0, n);
            return bo.toString("UTF-8");
        }
    }

    // ---------------------------------------------------------------- 대화
    public void ask(final String userText) { ask(userText, null); }

    /** 글과 함께 올린 파일(사진·소리·영상·문서 등)을 보낸다. 글이 없어도 첨부만으로 보낼 수 있다. */
    public void ask(final String userText, final List<JSONObject> atts) {
        final boolean hasAtts = atts != null && !atts.isEmpty();
        if ((userText == null || userText.trim().isEmpty()) && !hasAtts) return;
        if (worker != null && worker.isAlive()) { ui.notice("아직 대답하는 중이에요."); return; }
        stopSpeaking();
        cancelled = false;
        streamDone = false;
        bubbleText.setLength(0);
        ui.setBusy(true);
        final String shown = (userText == null || userText.trim().isEmpty()) ? "(파일 " + atts.size() + "개)" : userText;
        ui.showBubble(shown + (hasAtts ? "  📎" + atts.size() : ""), true);
        final String sendText = userText == null ? "" : userText;
        store.add("user", sendText, atts);
        convs.touch(convs.currentId(), store.messages.size(), shown);
        avatar.setExpression("thinking", 0.5);
        final ChatStore turnStore = store;                 // 이 응답이 속한 대화(응답 중에는 전환이 막혀 있지만, 끝까지 같은 저장소에 쓴다)
        final String turnId = convs.currentId();
        client = new GeminiClient(model);
        final List<String> toolNames = new ArrayList<>();
        for (Tool tl : tools) toolNames.add(tl.name());
        final StreamParser parser = new StreamParser(toolNames);            // 모델이 [think:] 없이 평문으로 쓴 도구 계획·호출 글을 걸러 내는 안전망에 쓴다
        final StringBuilder full = new StringBuilder();
        final StringBuilder spoken = new StringBuilder();                    // 실제로 말(TTS·말풍선)로 나간 문장만 모은다: 저장할 AI 응답은 이것이다(도구 흉내·추론 글은 저장하면 모델이 다음에 또 따라 한다)
        final boolean[] usedTools = {false};
        // 서버 응답의 말 문장을 '도구를 부르는 응답인지' 알 때까지 잠깐 보류한다(도구를 부르며 한 말은 추론이라 생각 풍선으로). 상한 0.8초.
        final SpeechHold hold = new SpeechHold(new SpeechHold.Sink() {
            @Override public void say(StreamParser.Segment sg) { if (!sg.text.isEmpty()) { if (spoken.length() > 0) spoken.append(' '); spoken.append(sg.text); } enqueueSay(sg); }
            @Override public void think(String text) { thought("think", text); }
            @Override public void carryActions(List<StreamParser.Action> actions) { parser.addPending(actions); }
        });

        worker = new Thread(new Runnable() {
            @Override public void run() {
                String err = null;
                try {
                    // 첨부한 영상·PDF 를 프레임·페이지 이미지로 바꾸는 일은 수 초 걸릴 수 있어 UI 스레드가 아니라 여기(작업 스레드)에서 한다
                    if (hasAtts) thought("note", "첨부한 파일을 AI 가 볼 수 있게 준비하고 있어요");
                    final List<GeminiClient.Message> hist = new ArrayList<>(turnStore.forModel());
                    client.runWithTools(systemPrompt, hist, tools, MAX_TOOL_ROUNDS, new GeminiClient.Listener() {
                        @Override public void onTurnStart() { hold.startRound(); }
                        @Override public void onToken(String t) {
                            full.append(t);
                            hold.firstChunk(System.currentTimeMillis());
                            for (final StreamParser.Segment s : parser.feed(t)) hold.add(s);
                            hold.tick(System.currentTimeMillis(), false);          // 상한을 넘겼는데 도구 호출 조짐이 없으면 말로 풀어 지연을 제한한다
                        }
                        @Override public boolean onTurnEnd(boolean hasCalls) {
                            for (StreamParser.Segment sg : parser.flush()) hold.add(sg);      // 남은 글자도 문장으로 확정한 뒤 한꺼번에 판정한다
                            boolean faked = hold.looksFaked(hasCalls);                          // 도구를 글로만 흉내 낸 응답이면 루프가 교정 안내를 붙여 다시 요청한다
                            hold.endRound(hasCalls || faked);                                   // 흉내 낸 글은 말하지 않고 생각 풍선에만 보낸다
                            return faked;
                        }
                    }, new GeminiClient.ToolObserver() {
                        // 도구 사용은 말풍선이 아니라 생각 풍선(구름)에 한국어로 보여 준다
                        @Override public void onToolStart(final String name, final JSONObject args) { usedTools[0] = true; thought("act", ReactText.describeCall(name, args)); }
                        @Override public void onToolEnd(String name, String result) {
                            String sum = ReactText.summarizeResult(name, result);
                            thought(sum.startsWith("⚠") ? "warn" : "observe", sum.startsWith("⚠ ") ? sum.substring(2) : sum);
                        }
                        @Override public void onWait(boolean waiting) { thought(waiting ? "wait_start" : "wait_end", ""); }
                        @Override public void onReasoning(String text) { thought("think", text); }       // 서버가 분리해 준 추론도 생각 풍선에 보인다
                        @Override public void onNote(final String message) {
                            thought("note", message);
                            if (message.endsWith("여기서 마무리해요")) {
                                // 한도에 닿으면 조용히 끝내지 않고 지금까지 알아낸 것을 말하게 한다
                                for (final StreamParser.Segment s : new StreamParser().feedAll("여기까지 알아본 내용을 정리해서 말씀드릴게요. 더 필요하면 이어서 말씀해 주세요.")) enqueueSay(s);    // 도구 호출이 아닌 마무리 멘트라 바로 말한다
                            }
                        }
                    });
                    for (StreamParser.Segment s : parser.flush()) hold.add(s);
                    hold.endRound(false);                                          // 취소·오류 등으로 보류 중이던 문장이 남았다면 말로 내보낸다(말이 사라지지 않게)
                    if (client.stoppedNotice != null) for (final StreamParser.Segment s : new StreamParser().feedAll(client.stoppedNotice)) enqueueSay(s);   // 도구가 계속 깨져 중간에 끝냈다: 사용자가 빈 화면만 보지 않게 한 문장 말한다
                    if (client.fakeGaveUp) for (final StreamParser.Segment s : new StreamParser().feedAll("도구를 쓰려다 실행하지 못했어요. 한 번 더 말씀해 주시겠어요?")) enqueueSay(s);   // 사용자가 아무 답도 못 듣지 않게
                } catch (Exception e) {
                    hold.endRound(false);
                    err = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                }
                final String error = err;
                // 저장할 응답은 '실제로 말한 문장'만이다. 서버가 보낸 전체 글(full)에는 도구를 부르며 쓴 추론과 '[click_element(...)]' 같은 도구 흉내가 섞여 있어
                // 그대로 저장하면 모델이 다음 질문에서 그 형식을 또 따라 쓴다. 말이 하나도 없이 도구만 쓴 턴은 표식만 남겨 대화 순서(사용자-AI)를 지킨다.
                String said = spoken.toString().trim();
                final String reply = !said.isEmpty() ? said : (usedTools[0] ? "(도구를 사용했어요)" : StreamParser.stripTags(full.toString()));
                main.post(new Runnable() { public void run() { finishTurn(error, reply, turnStore, turnId); } });
            }
        }, "gemini-stream");
        worker.start();
    }

    /** 생각 풍선에 한 줄 추가(메인 스레드에서 UI 갱신). */
    /** 앱을 연 뒤 2.5초쯤 지나 백그라운드에서 파이썬이 정말 도는지 한 번 확인하고 결과를 진단 기록에 남긴다(에뮬레이터 시험에서 로그로 확인한다). 사용자 화면·시작 속도에는 영향이 없다. */
    private void selfCheckPython(final com.live2d.demo.chat.tools.PythonTool t) {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Thread.sleep(2500);
                    long t0 = System.currentTimeMillis();
                    String a = t.run(new JSONObject().put("query", "print(6*7)"));
                    long t1 = System.currentTimeMillis();
                    String b = t.run(new JSONObject().put("query", "while True: pass").put("timeout_seconds", 1.0));
                    long t2 = System.currentTimeMillis();
                    String c = t.run(new JSONObject().put("query", "open('selfcheck.txt','w').write('ok')\nimport os\nprint(os.path.exists('selfcheck.txt'), WORKDIR)"));
                    String line = "PYSELFCHECK 1+1=" + a.trim() + " (" + (t1 - t0) + "ms) | 무한루프=" + b.trim().replace('\n', ' ') + " (" + (t2 - t1) + "ms) | 파일=" + c.trim().replace('\n', ' ') + " | info=" + t.info();
                    JniBridgeJava.DIAG.add(line);
                    android.util.Log.i("AvatarDIAG", line);                        // 에뮬레이터 시험이 logcat 에서 읽는다
                } catch (Throwable e) { String m = "PYSELFCHECK 실패 " + e; JniBridgeJava.DIAG.add(m); android.util.Log.e("AvatarDIAG", m); }
            }
        }, "py-selfcheck").start();
    }

    private void thought(final String kind, final String text) {
        boolean signal = kind.equals("wait_start") || kind.equals("wait_end");          // 대기 신호는 글이 없어도 전달한다
        if (!signal && (text == null || text.isEmpty())) return;
        main.post(new Runnable() { public void run() { if (!cancelled) ui.showThought(kind, text); } });
    }

    private void enqueue(final StreamParser.Segment s) {
        if (s.think) { thought("think", s.text); return; }              // [think:...] 는 말하지 않고 생각 풍선에만
        enqueueSay(s);
    }

    private void enqueueSay(final StreamParser.Segment s) {
        main.post(new Runnable() { public void run() {
            if (cancelled) return;
            for (StreamParser.Action a : s.actions) avatar.run(a);          // 이 문장 시작 시점에 동작 실행
            if (s.text.isEmpty()) return;
            if (bubbleText.length() > 0) bubbleText.append(' ');
            bubbleText.append(s.text);
            ui.showBubble(bubbleText.toString(), false);
            speaking = true;
            avatar.setSpeaking(true);
            speaker.enqueue(s.text);
        } });
    }

    private void onSegmentSpoken() { /* 문장 끝: 다음 문장은 Speaker 가 이어서 처리 */ }

    private void maybeIdle() {
        if (streamDone && !speaker.isBusy()) {
            avatar.setExpression("neutral", 1.0);
            ui.hideBubble(5000);
        }
    }

    private void finishTurn(String error, String reply, ChatStore st, String cid) {
        streamDone = true;
        ui.setBusy(false);
        ui.endThoughts(7000);                                  // 생각 풍선은 말풍선보다 오래 남겨 읽을 시간을 준다
        if (error != null) {
            ui.notice(error);
            ui.showBubble(error, false);
            ui.hideBubble(6000);
            avatar.setExpression("worried", 0.6);
        }
        if (reply != null && !reply.isEmpty()) {
            st.add("model", reply);
            st.save();
            convs.touch(cid, st.messages.size(), null);
            maybeSummarizeAsync(st);
        } else if (error != null) {
            st.removeLastIfUser();
            st.save();
            convs.touch(cid, st.messages.size(), null);
        }
        if (!speaker.isBusy()) maybeIdle();
    }

    private void maybeSummarizeAsync(final ChatStore store) {
        if (!store.needsSummary()) return;
        new Thread(new Runnable() { public void run() {
            try {
                int cut = store.summaryCut()[0];
                if (cut <= 0) return;
                String prompt = "[기존 요약]\n" + (store.summary.isEmpty() ? "(없음)" : store.summary) + "\n\n[새 대화]\n" + store.transcript(cut);
                List<GeminiClient.Message> h = new ArrayList<>();
                h.add(new GeminiClient.Message("user", prompt));
                String sys = "너는 대화 요약기다. '기존 요약'과 '새 대화'를 합쳐 하나의 한국어 요약으로 갱신하라. "
                        + "반드시 보존: 사용자 이름/선호/약속/목표, 진행 중인 일, 중요한 결정. 버려도 됨: 인사, 잡담. 간결한 항목으로 최대 3000자. 요약문만 출력.";
                String out = new GeminiClient(model).stream(sys, h, null);
                store.applySummary(out, cut);
            } catch (Exception ignore) { }
        } }, "summarizer").start();
    }

    public void stopSpeaking() {
        cancelled = true;
        speaker.stop();
        if (client != null) client.cancel();
        speaking = false;
        avatar.setSpeaking(false);
        cancelled = false;
    }

    public boolean isSpeaking() { return speaker.isBusy() || (worker != null && worker.isAlive()); }

    public void resetMemory() { store.clear(); }

    public void shutdown() {
        cancelled = true;
        if (client != null) client.cancel();
        speaker.shutdown();
        store.save();
    }
}
