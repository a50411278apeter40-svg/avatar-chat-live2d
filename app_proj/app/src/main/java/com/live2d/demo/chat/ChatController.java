package com.live2d.demo.chat;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.live2d.demo.chat.tools.AvatarTools;
import com.live2d.demo.chat.tools.BrowserTools;
import com.live2d.demo.chat.tools.FileTools;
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
    }

    private final Context ctx;
    private final Ui ui;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ChatStore store;
    private final Avatar avatar;
    private final String systemPrompt;
    private final String model;
    private final List<Tool> tools = new ArrayList<>();
    private final Speaker speaker;
    private GeminiClient client;
    private volatile String apiKey;
    private Thread worker;
    private volatile boolean cancelled = false;
    private volatile boolean streamDone = true;
    private boolean speaking = false;
    private final StringBuilder bubbleText = new StringBuilder();
    private final java.util.ArrayDeque<StreamParser.Segment> pendingActions = new java.util.ArrayDeque<>();

    public ChatController(Context ctx, Ui ui, Avatar avatar, String apiKey, String model,
                          BrowserTools.Host browserHost, SystemTools.Info sysInfo) throws Exception {
        this.ctx = ctx.getApplicationContext();
        this.ui = ui; this.avatar = avatar; this.apiKey = apiKey; this.model = model;
        this.systemPrompt = readAsset("system_prompt.txt");
        this.store = new ChatStore(new File(ctx.getFilesDir(), "history"));
        this.store.load();

        // ---- 도구 등록 (데스크톱과 같은 이름): 실패한 그룹은 건너뛰고 앱은 계속 동작
        File work = new File(ctx.getFilesDir(), "workspace");
        tools.addAll(FileTools.build(work));
        tools.addAll(WebTools.build());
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

    public int toolCount() { return tools.size(); }
    public boolean hasKey() { return apiKey != null && !apiKey.trim().isEmpty(); }
    public void setApiKey(String k) { this.apiKey = k == null ? "" : k.trim(); }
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
    public void ask(final String userText) {
        if (userText == null || userText.trim().isEmpty()) return;
        if (!hasKey()) { ui.notice("먼저 Gemini API 키를 입력해 주세요."); return; }
        if (worker != null && worker.isAlive()) { ui.notice("아직 대답하는 중이에요."); return; }
        stopSpeaking();
        cancelled = false;
        streamDone = false;
        bubbleText.setLength(0);
        ui.setBusy(true);
        ui.showBubble(userText, true);
        store.add("user", userText);
        avatar.setExpression("thinking", 0.5);
        final List<GeminiClient.Message> hist = new ArrayList<>(store.forModel());
        final int startSize = hist.size();
        client = new GeminiClient(apiKey, model);
        final StreamParser parser = new StreamParser();
        final StringBuilder full = new StringBuilder();

        worker = new Thread(new Runnable() {
            @Override public void run() {
                String err = null;
                try {
                    client.runWithTools(systemPrompt, hist, tools, 10, new GeminiClient.Listener() {
                        @Override public void onToken(String t) {
                            full.append(t);
                            for (final StreamParser.Segment s : parser.feed(t)) enqueue(s);
                        }
                    }, new GeminiClient.ToolObserver() {
                        @Override public void onToolStart(final String name, JSONObject args) {
                            // 도구가 도는 동안 말풍선에 진행 상황을 보여 준다
                            main.post(new Runnable() { public void run() { if (!speaking) ui.showBubble(toolLabel(name), false); } });
                        }
                        @Override public void onToolEnd(String name, String result) { }
                    });
                    for (StreamParser.Segment s : parser.flush()) enqueue(s);
                } catch (Exception e) {
                    err = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                }
                final String error = err;
                final String reply = StreamParser.stripTags(full.toString());
                main.post(new Runnable() { public void run() { finishTurn(error, reply); } });
            }
        }, "gemini-stream");
        worker.start();
    }

    static String toolLabel(String name) {
        switch (name) {
            case "google_search": case "duckduckgo_search": return "검색하는 중…";
            case "wikipedia": return "백과사전을 찾는 중…";
            case "arxiv": return "논문을 찾는 중…";
            case "navigate_browser": case "click_element": case "extract_text": case "extract_hyperlinks": case "get_elements": return "웹페이지를 보는 중…";
            case "read_file": case "write_file": case "list_directory": case "file_search": case "copy_file": case "move_file": case "file_delete": return "파일을 다루는 중…";
            case "system_status": return "폰 상태를 확인하는 중…";
            default: return "처리하는 중…";
        }
    }

    private void enqueue(final StreamParser.Segment s) {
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

    private void finishTurn(String error, String reply) {
        streamDone = true;
        ui.setBusy(false);
        if (error != null) {
            ui.notice(error);
            ui.showBubble(error, false);
            ui.hideBubble(6000);
            avatar.setExpression("worried", 0.6);
        }
        if (reply != null && !reply.isEmpty()) {
            store.add("model", reply);
            store.save();
            maybeSummarizeAsync();
        } else if (error != null) {
            store.removeLastIfUser();
            store.save();
        }
        if (!speaker.isBusy()) maybeIdle();
    }

    private void maybeSummarizeAsync() {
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
                String out = new GeminiClient(apiKey, model).stream(sys, h, null);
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
