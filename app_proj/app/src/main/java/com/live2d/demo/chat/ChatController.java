package com.live2d.demo.chat;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 입력 -> Gemini 스트리밍 -> 문장별 동작+TTS+말풍선. 모든 UI 콜백은 메인 스레드에서 호출된다. */
public class ChatController {
    public interface Ui {
        void showBubble(String text, boolean user);     // 말풍선 텍스트(스트리밍 중 계속 갱신)
        void hideBubble(long afterMs);
        void setBusy(boolean busy);
        void notice(String msg);                         // 오류/안내(토스트 같은 짧은 문구)
    }

    private final Context ctx;
    private final Ui ui;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ChatStore store;
    private final Avatar avatar;
    private final String systemPrompt;
    private final String model;
    private GeminiClient client;
    private volatile String apiKey;

    private TextToSpeech tts;
    private volatile boolean ttsReady = false;
    private final ArrayDeque<StreamParser.Segment> speakQueue = new ArrayDeque<>();
    private boolean speaking = false;
    private int utterSeq = 0;
    private volatile boolean streamDone = true;
    private volatile boolean cancelled = false;
    private Thread worker;
    private final StringBuilder bubbleText = new StringBuilder();

    public ChatController(Context ctx, Ui ui, Avatar avatar, String apiKey, String model) throws Exception {
        this.ctx = ctx.getApplicationContext();
        this.ui = ui;
        this.avatar = avatar;
        this.apiKey = apiKey;
        this.model = model;
        this.systemPrompt = readAsset("system_prompt.txt");
        this.store = new ChatStore(new File(ctx.getFilesDir(), "history"));
        this.store.load();
        initTts();
    }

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

    // ---------------------------------------------------------------- TTS (안드로이드 내장, 키 불필요)
    private void initTts() {
        tts = new TextToSpeech(ctx, new TextToSpeech.OnInitListener() {
            @Override public void onInit(int status) {
                if (status != TextToSpeech.SUCCESS) { ttsReady = false; return; }
                int r = tts.setLanguage(Locale.KOREAN);
                ttsReady = (r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED);
                tts.setSpeechRate(1.05f);
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String id) { main.post(new Runnable() { public void run() { avatar.setSpeaking(true); } }); }
                    @Override public void onDone(String id) { main.post(new Runnable() { public void run() { onSegmentSpoken(); } }); }
                    @Override public void onError(String id) { main.post(new Runnable() { public void run() { onSegmentSpoken(); } }); }
                    @Override public void onRangeStart(String id, final int start, final int end, int frame) {
                        // 음성 진행 위치마다 입을 한 번 크게 열어 음절 리듬을 만든다 (TTS 는 오디오 샘플을 주지 않는다)
                        main.post(new Runnable() { public void run() { pulseMouth(end - start); } });
                    }
                });
            }
        });
    }

    private long lastPulse = 0;
    private void pulseMouth(int len) {
        avatar.setMouth(0.55f + Math.min(0.35f, len * 0.06f));
        lastPulse = System.nanoTime();
        main.postDelayed(new Runnable() { public void run() {
            if (System.nanoTime() - lastPulse > 70_000_000L) avatar.setMouth(0.12f);
        } }, 90);
    }

    public boolean ttsAvailable() { return ttsReady; }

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
        final List<GeminiClient.Message> hist = store.forModel();
        client = new GeminiClient(apiKey, model);
        final StreamParser parser = new StreamParser();
        final StringBuilder full = new StringBuilder();

        worker = new Thread(new Runnable() {
            @Override public void run() {
                String err = null;
                try {
                    client.stream(systemPrompt, hist, new GeminiClient.Listener() {
                        @Override public void onToken(String t) {
                            full.append(t);
                            for (final StreamParser.Segment s : parser.feed(t)) enqueue(s);
                        }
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

    private void enqueue(final StreamParser.Segment s) {
        main.post(new Runnable() { public void run() {
            if (cancelled) return;
            speakQueue.add(s);
            if (!speaking) speakNext();
        } });
    }

    private void speakNext() {
        StreamParser.Segment s = speakQueue.poll();
        if (s == null) { speaking = false; avatar.setSpeaking(false); maybeIdle(); return; }
        speaking = true;
        for (StreamParser.Action a : s.actions) avatar.run(a);          // 이 문장을 읽기 시작하는 순간 동작 실행
        if (s.text.isEmpty()) { onSegmentSpoken(); return; }
        if (bubbleText.length() > 0) bubbleText.append(' ');
        bubbleText.append(s.text);
        ui.showBubble(bubbleText.toString(), false);
        if (ttsReady) {
            avatar.setSpeaking(true);
            tts.speak(s.text, TextToSpeech.QUEUE_FLUSH, null, "u" + (++utterSeq));
        } else {
            // 음성 엔진이 없으면 글자 수에 비례해 입만 움직이다가 다음 문장으로 (소리는 없음)
            avatar.setSpeaking(true);
            final int ms = Math.max(900, s.text.length() * 120);
            final long until = System.nanoTime() + ms * 1_000_000L;
            final Runnable[] r = new Runnable[1];
            r[0] = new Runnable() { public void run() {
                if (cancelled) return;
                if (System.nanoTime() >= until) { onSegmentSpoken(); return; }
                avatar.setMouth((float) (0.3 + 0.3 * Math.abs(Math.sin(System.nanoTime() / 1.4e8))));
                main.postDelayed(this, 40);
            } };
            main.post(r[0]);
        }
    }

    private void onSegmentSpoken() {
        if (cancelled) return;
        avatar.setMouth(0f);
        speakNext();
    }

    private void maybeIdle() {
        if (streamDone && speakQueue.isEmpty() && !speaking) {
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
            // 응답이 없으니 방금 사용자 발화를 기록에서 빼서 'user 연속' 상태를 막는다
            store.removeLastIfUser();
            store.save();
        }
        if (!speaking && speakQueue.isEmpty()) maybeIdle();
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
            } catch (Exception ignore) { /* 실패하면 원문을 그대로 두고 다음 턴에 다시 시도 */ }
        } }, "summarizer").start();
    }

    public void stopSpeaking() {
        cancelled = true;
        speakQueue.clear();
        speaking = false;
        if (tts != null) tts.stop();
        if (client != null) client.cancel();
        avatar.setSpeaking(false);
        cancelled = false;
    }

    public void resetMemory() { store.clear(); }

    public void shutdown() {
        cancelled = true;
        if (client != null) client.cancel();
        if (tts != null) { tts.stop(); tts.shutdown(); }
        store.save();
    }
}
