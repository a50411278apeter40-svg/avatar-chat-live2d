package com.live2d.demo.chat;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * 문장을 큐에 넣으면 순서대로 읽어 준다. edge-tts(키 불필요)로 mp3 를 받아 MediaPlayer 로 재생하고,
 * 실패하면 안드로이드 내장 TTS 로 대신 읽는다. 다음 문장은 미리 합성해 두어 문장 사이 끊김을 줄인다.
 * 모든 콜백은 메인 스레드에서 호출된다.
 */
public class Speaker {
    public interface Listener {
        void onSpeakStart(String text, boolean usedEdge);
        void onMouth(float open);          // 입 벌림(재생 위치 기준)
        void onSegmentEnd();               // 한 문장 끝
        void onAllDone();                  // 큐가 비었을 때
        void onNotice(String msg);         // 예: "음성 서버 연결 실패, 기기 음성으로 읽어요"
    }

    private static class Item {
        final String text; Future<EdgeTts.Clip> clip;
        Future<float[]> pcm;             // Supertonic(로컬 신경망) 결과: 44.1kHz 모노
        Item(String t) { text = t; }
    }

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private final EdgeTts edge;
    private final Listener l;
    private final ArrayDeque<Item> queue = new ArrayDeque<>();
    private boolean playing = false;
    private int generation = 0;          // stop() 때마다 증가: 늦게 도착한 옛 결과를 버리기 위함
    private MediaPlayer player;
    private File tmp;
    private TextToSpeech tts;
    private boolean ttsReady = false;
    private boolean notifiedFallback = false;
    private int edgeFailures = 0;
    /** 기본은 기기(구글/삼성) 신경망 음성. edge-tts 는 기기 음성이 없거나 실패할 때만 쓴다. */
    private final SupertonicTts supertonic;   // exe 와 같은 로컬 TTS
    private final boolean preferDevice = false;
    private int utterSeq = 0;
    private int speakingUtterances = 0;

    public Speaker(Context ctx, String voice, String rate, Listener l) {
        this.ctx = ctx.getApplicationContext();
        this.edge = new EdgeTts(voice, rate, "+0Hz");
        this.l = l;
        this.supertonic = new SupertonicTts(ctx, "F1");
        // 모델이 없으면 첫 사용 때 내려받는다(약 385MB, 1회). 미리 백그라운드로 준비한다.
        pool.execute(new Runnable() { public void run() { supertonic.prepare(); } });
        initFallbackTts();
    }

    private void initFallbackTts() {
        tts = new TextToSpeech(ctx, new TextToSpeech.OnInitListener() {
            @Override public void onInit(int status) {
                if (status == TextToSpeech.SUCCESS) {
                    tts.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
                    int r = tts.setLanguage(Locale.KOREAN);
                    ttsReady = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED;
                    tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                        @Override public void onStart(String id) { }
                        @Override public void onDone(String id) { main.post(new Runnable() { public void run() { deviceUtteranceEnded(); } }); }
                        @Override public void onError(String id) { main.post(new Runnable() { public void run() { deviceUtteranceEnded(); } }); }
                        @Override public void onRangeStart(String id, final int s, final int e, int f) {
                            main.post(new Runnable() { public void run() { pulse(e - s); } });
                        }
                    });
                }
            }
        });
    }

    public void enqueue(final String text) {
        if (text == null || text.trim().isEmpty()) return;
        final Item it = new Item(text.trim());
        final int gen = generation;
        // 다음 문장을 미리 합성 시작 (재생 중이어도 병렬로 받아 둔다)
        it.pcm = pool.submit(new java.util.concurrent.Callable<float[]>() {
            @Override public float[] call() { return supertonic.synth(it.text); }
        });
        it.clip = pool.submit(new java.util.concurrent.Callable<EdgeTts.Clip>() {
            @Override public EdgeTts.Clip call() {
                // Supertonic 이 성공하면 edge-tts 는 쓰지 않는다(불필요한 네트워크 호출 방지)
                try { if (it.pcm.get() != null) return null; } catch (Throwable ignore) { }
                return edge.synth(it.text);
            }
        });
        queue.add(it);
        if (!playing) playNext(gen);
    }

    public boolean isBusy() { return playing || !queue.isEmpty() || speakingUtterances > 0; }

    /** 기기 내장 TTS 로 한 문장을 말한다. 문장은 큐로 이어 붙인다. */
    private void speakWithDevice(String text) {
        final int gen = generation;
        final String id = "u" + (++utterSeq);
        speakingUtterances++;
        l.onSpeakStart(text, false);
        int r = tts.speak(text, TextToSpeech.QUEUE_ADD, null, id);
        if (r != TextToSpeech.SUCCESS) {         // 기기 음성 실패 -> edge-tts 로
            speakingUtterances = Math.max(0, speakingUtterances - 1);
            ttsReady = false;
            enqueueEdge(text);
        }
    }

    private void enqueueEdge(final String text) {
        final Item it = new Item(text.trim());
        final int gen = generation;
        it.clip = pool.submit(new java.util.concurrent.Callable<EdgeTts.Clip>() {
            @Override public EdgeTts.Clip call() { return edge.synth(it.text); }
        });
        queue.add(it);
        if (!playing) playNext(gen);
    }

    private void playNext(final int gen) {
        if (gen != generation) return;
        final Item it = queue.poll();
        if (it == null) { playing = false; l.onMouth(0f); l.onAllDone(); return; }
        playing = true;
        // 합성 결과를 백그라운드에서 기다린 뒤 메인에서 재생
        pool.execute(new Runnable() {
            @Override public void run() {
                float[] pcm = null;
                try { pcm = it.pcm.get(40, java.util.concurrent.TimeUnit.SECONDS); } catch (Throwable ignore) { }
                EdgeTts.Clip c = null;
                if (pcm == null) { try { c = it.clip.get(20, java.util.concurrent.TimeUnit.SECONDS); } catch (Throwable ignore) { } }
                final float[] fpcm = pcm; final EdgeTts.Clip clip = c;
                main.post(new Runnable() { public void run() { if (gen == generation) startItem(it, fpcm, clip); } });
            }
        });
    }

    private void startItem(Item it, float[] pcm, EdgeTts.Clip clip) {
        if (pcm != null && pcm.length > 0) {
            try { playPcm(it.text, pcm); return; } catch (Throwable e) { /* 실패하면 아래 폴백 */ }
        }
        if (clip != null && clip.mp3 != null && clip.mp3.length > 0) {
            edgeFailures = 0;
            try { playMp3(it.text, clip); return; } catch (Throwable e) { /* 재생 실패 -> 폴백 */ }
        } else {
            edgeFailures++;
        }
        if (!notifiedFallback && edgeFailures >= 1) {
            notifiedFallback = true;
            l.onNotice("음성 서버(edge-tts)에 연결하지 못해 기기 음성으로 읽어요.");
        }
        speakWithDeviceTts(it.text);
    }

    private void playMp3(String text, EdgeTts.Clip clip) throws Exception {
        releasePlayer();
        tmp = File.createTempFile("tts", ".mp3", ctx.getCacheDir());
        try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(clip.mp3); }
        final MediaPlayer mp = new MediaPlayer();
        player = mp;
        mp.setAudioAttributes(new AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).setUsage(AudioAttributes.USAGE_MEDIA).build());
        mp.setDataSource(tmp.getAbsolutePath());
        mp.prepare();
        final WordLip lip = new WordLip(clip.words, mp.getDuration() / 1000.0);
        final boolean haveWords = clip.words != null && !clip.words.isEmpty();
        final int gen = generation;
        mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override public void onCompletion(MediaPlayer m) { if (gen == generation) { l.onMouth(0f); segmentEnded(); } }
        });
        mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override public boolean onError(MediaPlayer m, int w, int e) { if (gen == generation) { segmentEnded(); } return true; }
        });
        l.onSpeakStart(text, true);
        mp.start();
        // 재생 위치를 화면 주사율마다 읽어 입 모양을 만든다(아바타 틱과 같은 프레임 박자)
        android.view.Choreographer.getInstance().postFrameCallback(new android.view.Choreographer.FrameCallback() {
            @Override public void doFrame(long frameTimeNanos) {
                if (gen != generation || player != mp) return;
                try {
                    if (mp.isPlaying()) {
                        double t = mp.getCurrentPosition() / 1000.0;
                        l.onMouth(haveWords ? lip.at(t) : (float) (0.25 + 0.3 * Math.abs(Math.sin(t * 9))));
                    }
                } catch (IllegalStateException ignore) { return; }
                android.view.Choreographer.getInstance().postFrameCallback(this);
            }
        });
    }

    /** Supertonic 파형(44.1kHz float)을 AudioTrack 으로 재생하며, 진폭으로 입 모양을 만든다. */
    private void playPcm(String text, final float[] wav) throws Exception {
        releasePlayer();
        final int sr = 44100;
        final short[] pcm16 = new short[wav.length];
        for (int i = 0; i < wav.length; i++) {
            float v = Math.max(-1f, Math.min(1f, wav[i]));
            pcm16[i] = (short) (v * 32767f);
        }
        // 20ms 창의 음량을 미리 구해 둔다(재생 위치 -> 입 벌림)
        final int hop = sr / 50;
        final float[] env = new float[(pcm16.length + hop - 1) / hop];
        for (int k = 0; k < env.length; k++) {
            int s0 = k * hop, s1 = Math.min(pcm16.length, s0 + hop);
            double sum = 0;
            for (int i = s0; i < s1; i++) sum += (double) pcm16[i] * pcm16[i];
            env[k] = s1 > s0 ? (float) Math.min(1.0, Math.sqrt(sum / (s1 - s0)) / 9000.0) : 0f;
        }
        final android.media.AudioTrack track = new android.media.AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(new android.media.AudioFormat.Builder()
                        .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sr).setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(android.media.AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm16.length * 2)
                .build();
        audioTrack = track;
        track.write(pcm16, 0, pcm16.length);
        final int gen = generation;
        final long startNanos = System.nanoTime();
        track.setPlaybackPositionUpdateListener(new android.media.AudioTrack.OnPlaybackPositionUpdateListener() {
            @Override public void onMarkerReached(android.media.AudioTrack t) { }
            @Override public void onPeriodicNotification(android.media.AudioTrack t) { }
        });
        l.onSpeakStart(text, true);
        track.play();
        android.view.Choreographer.getInstance().postFrameCallback(new android.view.Choreographer.FrameCallback() {
            @Override public void doFrame(long frameTimeNanos) {
                if (gen != generation || audioTrack != track) return;
                long played = System.nanoTime() - startNanos;
                int idx = (int) (played / 20_000_000L);
                if (idx >= env.length) { l.onMouth(0f); try { track.stop(); track.release(); } catch (Throwable ignored) { } audioTrack = null; segmentEnded(); return; }
                l.onMouth(env[idx]);
                android.view.Choreographer.getInstance().postFrameCallback(this);
            }
        });
    }

    private android.media.AudioTrack audioTrack;

    private void speakWithDeviceTts(String text) {
        l.onSpeakStart(text, false);
        if (ttsReady) {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "d" + System.nanoTime());
        } else {
            // 음성 엔진이 전혀 없으면 글자 수에 비례해 입만 움직이다 넘어간다
            final int gen = generation;
            final long until = System.nanoTime() + Math.max(900, text.length() * 120L) * 1_000_000L;
            main.post(new Runnable() { public void run() {
                if (gen != generation) return;
                if (System.nanoTime() >= until) { l.onMouth(0f); segmentEnded(); return; }
                l.onMouth((float) (0.3 + 0.3 * Math.abs(Math.sin(System.nanoTime() / 1.4e8))));
                main.postDelayed(this, 40);
            } });
        }
    }

    private long lastPulse;
    private void pulse(int len) {
        l.onMouth(0.5f + Math.min(0.3f, len * 0.05f));
        lastPulse = System.nanoTime();
        main.postDelayed(new Runnable() { public void run() { if (System.nanoTime() - lastPulse > 70_000_000L) l.onMouth(0.1f); } }, 90);
    }

    private void segmentEnded() {
        l.onSegmentEnd();
        playNext(generation);
    }

    private void releasePlayer() {
        if (player != null) { try { player.release(); } catch (Throwable ignore) { } player = null; }
        if (tmp != null) { tmp.delete(); tmp = null; }
    }

    /** 말을 즉시 멈추고 큐를 비운다. */
    private void deviceUtteranceEnded() {
        speakingUtterances = Math.max(0, speakingUtterances - 1);
        l.onMouth(0f);
        l.onSegmentEnd();
        if (speakingUtterances == 0 && queue.isEmpty() && !playing) l.onAllDone();
    }

    public void stop() {
        generation++;
        queue.clear();
        playing = false;
        releasePlayer();
        if (tts != null) tts.stop();
        l.onMouth(0f);
    }

    public void shutdown() {
        stop();
        pool.shutdownNow();
        if (tts != null) tts.shutdown();
    }
}
