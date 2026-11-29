package com.live2d.demo.chat;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import java.util.ArrayList;

/**
 * 음성인식(안드로이드 내장 SpeechRecognizer, API 키 불필요). 한 번 말하면 결과를 돌려주고 멈춘다.
 * SpeechRecognizer 는 한 번에 한 언어만 받으므로 한국어/영어를 전환해서 쓴다. 메인 스레드에서만 호출할 것.
 */
public class VoiceInput {
    public interface Callback {
        void onPartial(String text);                 // 말하는 도중의 중간 결과
        void onResult(String text);                  // 최종 결과(비어 있지 않음)
        void onError(String friendlyMessage);        // 사용자에게 보여 줄 한국어 메시지
        void onStateChanged(boolean listening);
    }

    private final Context ctx;
    private final Callback cb;
    private final Handler main = new Handler(Looper.getMainLooper());
    private SpeechRecognizer rec;
    private boolean listening = false;
    private String lang = "ko-KR";

    public VoiceInput(Context ctx, Callback cb) { this.ctx = ctx.getApplicationContext(); this.cb = cb; }

    public static boolean available(Context c) { return SpeechRecognizer.isRecognitionAvailable(c); }
    public boolean isListening() { return listening; }
    public String language() { return lang; }
    public void setLanguage(String l) { this.lang = l; }

    public void start() {
        if (listening) return;
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) { cb.onError("이 폰에는 음성인식 기능이 없어요. 'Google' 앱이 설치되어 있는지 확인해 주세요."); return; }
        destroy();
        rec = SpeechRecognizer.createSpeechRecognizer(ctx);
        rec.setRecognitionListener(new RecognitionListener() {
            @Override public void onReadyForSpeech(Bundle p) { setListening(true); }
            @Override public void onBeginningOfSpeech() { }
            @Override public void onRmsChanged(float v) { }
            @Override public void onBufferReceived(byte[] b) { }
            @Override public void onEndOfSpeech() { }
            @Override public void onError(int code) { setListening(false); handleError(code); }
            @Override public void onResults(Bundle r) {
                setListening(false);
                ArrayList<String> l = r.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                String best = (l == null || l.isEmpty()) ? "" : l.get(0).trim();
                if (best.isEmpty()) cb.onError("잘 못 들었어요. 다시 말해 주세요."); else cb.onResult(best);
            }
            @Override public void onPartialResults(Bundle r) {
                ArrayList<String> l = r.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                if (l != null && !l.isEmpty()) cb.onPartial(l.get(0));
            }
            @Override public void onEvent(int t, Bundle b) { }
        });
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang);
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.getPackageName());
        try { rec.startListening(i); setListening(true); }
        catch (Throwable e) { setListening(false); cb.onError("음성인식을 시작하지 못했어요: " + e.getMessage()); }
    }

    public void stop() {
        if (rec != null && listening) { try { rec.stopListening(); } catch (Throwable ignore) { } }
        setListening(false);
    }

    public void destroy() {
        if (rec != null) { try { rec.cancel(); rec.destroy(); } catch (Throwable ignore) { } rec = null; }
        setListening(false);
    }

    private void setListening(boolean v) { if (listening != v) { listening = v; cb.onStateChanged(v); } }

    static String errorMessage(int code) {
        switch (code) {
            case SpeechRecognizer.ERROR_AUDIO: return "마이크 소리를 받지 못했어요.";
            case SpeechRecognizer.ERROR_CLIENT: return "";                       // 직접 취소한 경우: 조용히 넘어간다
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS: return "마이크 권한이 필요해요. 설정에서 허용해 주세요.";
            case SpeechRecognizer.ERROR_NETWORK: case SpeechRecognizer.ERROR_NETWORK_TIMEOUT: return "음성인식에 인터넷이 필요해요. 연결을 확인해 주세요.";
            case SpeechRecognizer.ERROR_NO_MATCH: return "잘 못 알아들었어요. 다시 말해 주세요.";
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY: return "음성인식이 바빠요. 잠시 뒤에 다시 눌러 주세요.";
            case SpeechRecognizer.ERROR_SERVER: return "음성인식 서버에 문제가 있어요.";
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT: return "말씀이 들리지 않았어요. 다시 눌러 말해 주세요.";
            default: return "음성인식 오류(" + code + ")";
        }
    }

    private void handleError(int code) {
        String m = errorMessage(code);
        if (!m.isEmpty()) cb.onError(m);
    }
}
