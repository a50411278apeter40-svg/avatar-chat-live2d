package com.live2d.demo.chat;

import com.live2d.demo.JniBridgeJava;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 표정/제스처/립싱크를 파라미터 값으로 바꿔 네이티브(JNI)에 전달한다.
 * 데스크톱 motion_engine 의 정의(motion_data.json)를 그대로 쓴다. 호출은 UI 스레드에서 16ms 마다 tick() 한다.
 */
public class Avatar {
    /** 파라미터를 네이티브로 보내는 통로 (테스트에서 가짜로 바꿀 수 있다). */
    public interface Sink { void set(String id, float v); }

    private final Sink sink;
    private final Map<String, Map<String, Double>> expressions = new HashMap<>();
    private final Map<String, JSONObject> gestures = new HashMap<>();

    // 표정: 목표값과 현재값을 스프링처럼 부드럽게 따라간다
    private final Map<String, Double> exprTarget = new HashMap<>();
    private final Map<String, Double> exprCur = new HashMap<>();

    private static class Active { JSONObject def; double t; double inten; }
    private final List<Active> active = new ArrayList<>();

    private volatile float mouth = 0f;          // 0~1, 말하는 동안 외부에서 갱신
    private volatile boolean speaking = false;
    private double clock = 0;

    public Avatar(String motionDataJson, Sink sink) throws JSONException {
        this.sink = sink != null ? sink : new Sink() { public void set(String id, float v) { JniBridgeJava.nativeSetParam(id, v); } };
        JSONObject root = new JSONObject(motionDataJson);
        JSONObject ex = root.getJSONObject("expressions");
        for (Iterator<String> it = ex.keys(); it.hasNext(); ) {
            String name = it.next(); JSONObject o = ex.getJSONObject(name); Map<String, Double> m = new HashMap<>();
            for (Iterator<String> k = o.keys(); k.hasNext(); ) {
                String p = k.next(); Object v = o.get(p);
                if (p.equals("eyeShift") && v instanceof JSONArray) {        // 시선 방향 (x, y)
                    JSONArray ar = (JSONArray) v;
                    m.put("eyeShiftX", ar.getDouble(0)); m.put("eyeShiftY", ar.getDouble(1));
                } else if (v instanceof Number) m.put(p, ((Number) v).doubleValue());
                // 그 밖의 숫자가 아닌 값은 무시 (앱이 죽지 않게)
            }
            expressions.put(name, m);
        }
        JSONObject g = root.getJSONObject("gestures");
        for (Iterator<String> it = g.keys(); it.hasNext(); ) { String name = it.next(); gestures.put(name, g.getJSONObject(name)); }
        setExpression("neutral", 1.0);
    }

    public boolean hasExpression(String n) { return expressions.containsKey(n); }
    public boolean hasGesture(String n) { return gestures.containsKey(n); }

    private static boolean isSpecial(String k) {
        return k.equals("eyeOpen") || k.equals("eyeShiftX") || k.equals("eyeShiftY") || k.equals("mouthBase");
    }

    private double eyeOpenTarget = 1.0, eyeOpenCur = 1.0, mouthBaseTarget = 0.0, mouthBaseCur = 0.0;
    private double blinkT = -1, nextBlink = 2.5;     // 깜빡임: 감기 0.085s, 뜨기 0.17s

    public synchronized void setExpression(String name, double intensity) {
        Map<String, Double> e = expressions.get(name);
        if (e == null) return;
        for (String p : new ArrayList<>(exprTarget.keySet())) exprTarget.put(p, 0.0);
        eyeOpenTarget = 1.0; mouthBaseTarget = 0.0;
        exprTarget.put("eyeShiftX", 0.0); exprTarget.put("eyeShiftY", 0.0);
        for (Map.Entry<String, Double> kv : e.entrySet()) {
            String key = kv.getKey(); double v = kv.getValue();
            if (key.equals("eyeOpen")) eyeOpenTarget = 1.0 + (v - 1.0) * intensity;     // 1.0 이 기본
            else if (key.equals("mouthBase")) mouthBaseTarget = v * intensity;
            else exprTarget.put(key, v * intensity);
        }
    }

    public synchronized void playGesture(String name, double intensity) {
        JSONObject d = gestures.get(name);
        if (d == null) return;
        Active a = new Active(); a.def = d; a.t = 0; a.inten = intensity;
        active.add(a);
    }

    public void setSpeaking(boolean s) { speaking = s; if (!s) mouth = 0f; }
    public void setMouth(float v) { mouth = Math.max(0f, Math.min(1f, v)); }

    /** StreamParser 가 뽑은 동작을 실행. */
    public void run(StreamParser.Action a) {
        if (a.type.equals("expression")) setExpression(a.name, a.intensity);
        else if (a.type.equals("gesture")) playGesture(a.name, a.intensity);
    }

    /** 제스처의 한 시점 값을 키프레임 사이 보간(부드러운 ease)으로 계산. */
    static Map<String, Double> sample(JSONObject def, double t) throws JSONException {
        JSONArray keys = def.getJSONArray("keys");
        Map<String, Double> out = new HashMap<>();
        // 모든 파라미터 이름 수집
        java.util.Set<String> names = new java.util.HashSet<>();
        for (int i = 0; i < keys.length(); i++) { JSONObject o = keys.getJSONArray(i).getJSONObject(1); for (Iterator<String> k = o.keys(); k.hasNext(); ) names.add(k.next()); }
        for (String n : names) {
            double prevT = 0, prevV = 0, nextT = def.getDouble("dur"), nextV = 0; boolean found = false;
            for (int i = 0; i < keys.length(); i++) {
                JSONArray kf = keys.getJSONArray(i); double kt = kf.getDouble(0); JSONObject o = kf.getJSONObject(1);
                double v = o.has(n) ? o.getDouble(n) : 0.0;
                if (kt <= t) { prevT = kt; prevV = v; }
                else { nextT = kt; nextV = v; found = true; break; }
            }
            if (!found) { out.put(n, prevV); continue; }
            double u = (nextT - prevT) <= 1e-9 ? 1 : (t - prevT) / (nextT - prevT);
            double e = u * u * (3 - 2 * u);                      // smoothstep
            out.put(n, prevV + (nextV - prevV) * e);
        }
        return out;
    }

    /** 매 프레임 호출. dt = 초. */
    public synchronized void tick(double dt) {
        clock += dt;
        Map<String, Double> sum = new HashMap<>();
        // 표정: 현재값이 목표값으로 부드럽게 수렴 (시정수 약 0.18초)
        double k = 1 - Math.exp(-dt / 0.18);
        for (Map.Entry<String, Double> kv : exprTarget.entrySet()) {
            double cur = exprCur.containsKey(kv.getKey()) ? exprCur.get(kv.getKey()) : 0.0;
            cur += (kv.getValue() - cur) * k;
            exprCur.put(kv.getKey(), cur);
            if (!isSpecial(kv.getKey())) sum.put(kv.getKey(), cur);
        }
        eyeOpenCur += (eyeOpenTarget - eyeOpenCur) * k;
        mouthBaseCur += (mouthBaseTarget - mouthBaseCur) * k;
        // 시선: 표정이 정한 방향 + 가끔 살짝 이동
        sum.merge("ParamEyeBallX", exprCur.getOrDefault("eyeShiftX", 0.0) + 0.12 * Math.sin(clock * 0.7), Double::sum);
        sum.merge("ParamEyeBallY", exprCur.getOrDefault("eyeShiftY", 0.0) + 0.08 * Math.sin(clock * 0.5 + 1.3), Double::sum);
        // 깜빡임
        nextBlink -= dt;
        if (blinkT < 0 && nextBlink <= 0) { blinkT = 0; nextBlink = 2.2 + 3.0 * (0.5 + 0.5 * Math.sin(clock * 1.7 + 0.3)); }
        double blinkMul = 1.0;
        if (blinkT >= 0) {
            blinkT += dt;
            if (blinkT < 0.085) blinkMul = 1.0 - blinkT / 0.085;
            else if (blinkT < 0.255) blinkMul = (blinkT - 0.085) / 0.17;
            else blinkT = -1;
        }
        double eyeOpen = Math.max(0.0, Math.min(1.2, eyeOpenCur)) * blinkMul;
        // 제스처
        for (int i = active.size() - 1; i >= 0; i--) {
            Active a = active.get(i); a.t += dt;
            try {
                if (a.t >= a.def.getDouble("dur")) { active.remove(i); continue; }
                for (Map.Entry<String, Double> kv : sample(a.def, a.t).entrySet()) {
                    if (!kv.getKey().startsWith("Param")) continue;       // blink 등은 파라미터가 아님
                    sum.merge(kv.getKey(), kv.getValue() * a.inten / 0.6, Double::sum);
                }
            } catch (JSONException e) { active.remove(i); }
        }
        // 숨쉬기와 살짝 흔들림(가만히 있어도 살아 있는 느낌)
        sum.merge("ParamBreath", 0.5 + 0.5 * Math.sin(clock * 1.9), Double::sum);
        sum.merge("ParamAngleX", 2.2 * Math.sin(clock * 0.55), Double::sum);
        sum.merge("ParamAngleZ", 1.4 * Math.sin(clock * 0.4 + 1.0), Double::sum);
        sum.merge("ParamBodyAngleX", 1.2 * Math.sin(clock * 0.45 + 2.0), Double::sum);
        for (Map.Entry<String, Double> kv : sum.entrySet()) sink.set(kv.getKey(), (float) (double) kv.getValue());
        sink.set("ParamEyeLOpen", (float) eyeOpen);
        sink.set("ParamEyeROpen", (float) eyeOpen);
        // 입 모양: 말하는 동안은 립싱크, 아니면 표정의 기본 벌림(놀람 등)
        sink.set("ParamMouthOpenY", speaking ? Math.max(mouth, (float) mouthBaseCur) : (float) mouthBaseCur);
    }
}
