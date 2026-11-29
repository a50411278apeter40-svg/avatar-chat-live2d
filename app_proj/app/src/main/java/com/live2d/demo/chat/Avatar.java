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
 * 표정/제스처/립싱크를 파라미터 값으로 바꿔 네이티브(JNI)에 전달한다. 데스크톱 motion_engine 의 정의(motion_data.json)를 쓴다.
 * 매 프레임(16ms) 실행되므로 tick() 은 객체를 새로 만들지 않는다(GC 일시정지가 프레임 끊김의 원인이 되기 때문):
 *  - 파라미터 이름은 시작 시 정수 인덱스로 등록하고, 값은 float[] 에 누적한다.
 *  - 제스처 키프레임은 시작 시 double[] 로 미리 변환해 둔다.
 *  - 네이티브로는 틱당 한 번 배치로 보낸다(JNI 호출과 문자열 변환 횟수를 줄이기 위해).
 */
public class Avatar {
    /** 이름 하나씩 보내는 통로(테스트·호환용). */
    public interface Sink { void set(String id, float v); }

    /** 한 틱의 모든 값을 한 번에 보내는 통로. ids[i] 의 값이 vals[i], 유효한 개수는 n. */
    public interface BatchSink { void set(String[] ids, float[] vals, int n); }

    private final BatchSink batch;

    // ---- 파라미터 인덱스 -------------------------------------------------------------
    private final Map<String, Integer> index = new HashMap<>();
    private final List<String> names = new ArrayList<>();
    private String[] idArr;
    private float[] outArr;
    private double[] sum;

    private int idx(String name) {
        Integer i = index.get(name);
        if (i == null) { i = names.size(); index.put(name, i); names.add(name); }
        return i;
    }

    // ---- 표정 -------------------------------------------------------------------------
    private static class Expr { int[] p; double[] v; double eyeOpen = 1.0, mouthBase = 0.0, shiftX = 0.0, shiftY = 0.0; }
    private final Map<String, Expr> expressions = new HashMap<>();
    private double[] exprTarget, exprCur;                 // 파라미터 인덱스별 목표/현재(표정이 건드리는 것만 의미)
    private double eyeOpenTarget = 1.0, eyeOpenCur = 1.0, mouthBaseTarget = 0.0, mouthBaseCur = 0.0;
    private double shiftXTarget = 0, shiftYTarget = 0, shiftXCur = 0, shiftYCur = 0;
    private double blinkT = -1, nextBlink = 2.5;

    // ---- 제스처 -----------------------------------------------------------------------
    private static class Gesture { String name; double dur; int[] p; double[] times; double[][] vals; }   // vals[k][j]: 키 k 의 파라미터 j 값
    private final Map<String, Gesture> gestures = new HashMap<>();
    private static class Active { Gesture g; double t; double inten; }
    private final Active[] active = new Active[8];
    private int activeN = 0;

    // ---- 외부 상태 --------------------------------------------------------------------
    private volatile float mouth = 0f;
    private volatile boolean speaking = false;
    private double clock = 0;

    private final int iBreath, iAngleX, iAngleZ, iBodyX, iEyeBallX, iEyeBallY, iEyeLOpen, iEyeROpen, iMouthOpen;

    public Avatar(String motionDataJson, Sink sink) throws JSONException {
        this(motionDataJson, sink == null ? null : wrap(sink), true);
    }

    public Avatar(String motionDataJson, BatchSink batch) throws JSONException {
        this(motionDataJson, batch, true);
    }

    /** 실제 앱에서 쓰는 생성자: 값을 JNI 배치로 네이티브에 보낸다. */
    public static Avatar forDevice(String motionDataJson) throws JSONException {
        return new Avatar(motionDataJson, (BatchSink) null, true);
    }

    private static BatchSink wrap(final Sink s) {
        return new BatchSink() { public void set(String[] ids, float[] v, int n) { for (int i = 0; i < n; i++) s.set(ids[i], v[i]); } };
    }

    private Avatar(String motionDataJson, BatchSink b, boolean internal) throws JSONException {
        this.batch = b != null ? b : new BatchSink() {
            public void set(String[] ids, float[] v, int n) { JniBridgeJava.nativeSetParams(ids, v, n); }
        };
        iBreath = idx("ParamBreath"); iAngleX = idx("ParamAngleX"); iAngleZ = idx("ParamAngleZ"); iBodyX = idx("ParamBodyAngleX");
        iEyeBallX = idx("ParamEyeBallX"); iEyeBallY = idx("ParamEyeBallY"); iEyeLOpen = idx("ParamEyeLOpen"); iEyeROpen = idx("ParamEyeROpen");
        iMouthOpen = idx("ParamMouthOpenY");
        JSONObject root = new JSONObject(motionDataJson);
        JSONObject ex = root.getJSONObject("expressions");
        for (Iterator<String> it = ex.keys(); it.hasNext(); ) {
            String name = it.next(); JSONObject o = ex.getJSONObject(name);
            Expr e = new Expr(); List<Integer> ps = new ArrayList<>(); List<Double> vs = new ArrayList<>();
            for (Iterator<String> k = o.keys(); k.hasNext(); ) {
                String p = k.next(); Object v = o.get(p);
                if (p.equals("eyeShift") && v instanceof JSONArray) { e.shiftX = ((JSONArray) v).getDouble(0); e.shiftY = ((JSONArray) v).getDouble(1); }
                else if (p.equals("eyeOpen") && v instanceof Number) e.eyeOpen = ((Number) v).doubleValue();
                else if (p.equals("mouthBase") && v instanceof Number) e.mouthBase = ((Number) v).doubleValue();
                else if (v instanceof Number) { ps.add(idx(p)); vs.add(((Number) v).doubleValue()); }
            }
            e.p = new int[ps.size()]; e.v = new double[ps.size()];
            for (int i = 0; i < e.p.length; i++) { e.p[i] = ps.get(i); e.v[i] = vs.get(i); }
            expressions.put(name, e);
        }
        JSONObject g = root.getJSONObject("gestures");
        for (Iterator<String> it = g.keys(); it.hasNext(); ) {
            String name = it.next(); JSONObject def = g.getJSONObject(name); JSONArray keys = def.getJSONArray("keys");
            Gesture gs = new Gesture(); gs.name = name; gs.dur = def.getDouble("dur");
            java.util.LinkedHashSet<String> pn = new java.util.LinkedHashSet<>();
            for (int i = 0; i < keys.length(); i++) { JSONObject o = keys.getJSONArray(i).getJSONObject(1); for (Iterator<String> k = o.keys(); k.hasNext(); ) { String p = k.next(); if (p.startsWith("Param")) pn.add(p); } }
            gs.p = new int[pn.size()]; int j = 0; List<String> pl = new ArrayList<>(pn); for (String p : pl) gs.p[j++] = idx(p);
            gs.times = new double[keys.length()]; gs.vals = new double[keys.length()][pl.size()];
            for (int i = 0; i < keys.length(); i++) {
                JSONArray kf = keys.getJSONArray(i); gs.times[i] = kf.getDouble(0); JSONObject o = kf.getJSONObject(1);
                for (int q = 0; q < pl.size(); q++) gs.vals[i][q] = o.has(pl.get(q)) ? o.getDouble(pl.get(q)) : 0.0;
            }
            gestures.put(name, gs);
        }
        int n = names.size();
        idArr = names.toArray(new String[0]); outArr = new float[n]; sum = new double[n];
        exprTarget = new double[n]; exprCur = new double[n];
        setExpression("neutral", 1.0);
    }

    public boolean hasExpression(String n) { return expressions.containsKey(n); }
    public boolean hasGesture(String n) { return gestures.containsKey(n); }

    public synchronized void setExpression(String name, double intensity) {
        Expr e = expressions.get(name);
        if (e == null) return;
        java.util.Arrays.fill(exprTarget, 0.0);
        eyeOpenTarget = 1.0 + (e.eyeOpen - 1.0) * intensity;
        mouthBaseTarget = e.mouthBase * intensity;
        shiftXTarget = e.shiftX * intensity; shiftYTarget = e.shiftY * intensity;
        for (int i = 0; i < e.p.length; i++) exprTarget[e.p[i]] = e.v[i] * intensity;
    }

    public synchronized void playGesture(String name, double intensity) {
        Gesture g = gestures.get(name);
        if (g == null) return;
        Active a = null;
        if (activeN < active.length) { a = active[activeN]; if (a == null) a = active[activeN] = new Active(); activeN++; }
        else a = active[active.length - 1];          // 가득 차면 마지막 칸을 새 제스처로 교체(오래된 것 하나 포기)
        a.g = g; a.t = 0; a.inten = intensity;
    }

    public void setSpeaking(boolean s) { speaking = s; if (!s) mouth = 0f; }
    public void setMouth(float v) { mouth = Math.max(0f, Math.min(1f, v)); }

    public void run(StreamParser.Action a) {
        if (a.type.equals("expression")) setExpression(a.name, a.intensity);
        else if (a.type.equals("gesture")) playGesture(a.name, a.intensity);
    }

    /** 제스처의 한 시점 값을 키프레임 사이 보간(smoothstep)으로 계산해 sum 에 더한다. 객체 생성 없음. */
    private void addGesture(Gesture g, double t, double scale) {
        double[] times = g.times; int nk = times.length;
        for (int q = 0; q < g.p.length; q++) {
            double prevT = 0, prevV = 0, nextT = g.dur, nextV = 0; boolean found = false;
            for (int i = 0; i < nk; i++) {
                double kt = times[i], v = g.vals[i][q];
                if (kt <= t) { prevT = kt; prevV = v; }
                else { nextT = kt; nextV = v; found = true; break; }
            }
            double val;
            if (!found) val = prevV;
            else { double u = (nextT - prevT) <= 1e-9 ? 1 : (t - prevT) / (nextT - prevT); double e = u * u * (3 - 2 * u); val = prevV + (nextV - prevV) * e; }
            sum[g.p[q]] += val * scale;
        }
    }

    /** 매 프레임 호출. dt = 초. 값을 계산해 배치로 한 번 전달한다. */
    public synchronized void tick(double dt) {
        clock += dt;
        java.util.Arrays.fill(sum, 0.0);
        double k = 1 - Math.exp(-dt / 0.18);
        for (int i = 0; i < exprCur.length; i++) {
            double t = exprTarget[i];
            if (t == 0.0 && exprCur[i] == 0.0) continue;
            exprCur[i] += (t - exprCur[i]) * k;
            sum[i] += exprCur[i];
        }
        eyeOpenCur += (eyeOpenTarget - eyeOpenCur) * k;
        mouthBaseCur += (mouthBaseTarget - mouthBaseCur) * k;
        shiftXCur += (shiftXTarget - shiftXCur) * k; shiftYCur += (shiftYTarget - shiftYCur) * k;
        sum[iEyeBallX] += shiftXCur + 0.12 * Math.sin(clock * 0.7);
        sum[iEyeBallY] += shiftYCur + 0.08 * Math.sin(clock * 0.5 + 1.3);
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
        for (int i = activeN - 1; i >= 0; i--) {
            Active a = active[i]; a.t += dt;
            if (a.t >= a.g.dur) { Active tmp = active[i]; active[i] = active[activeN - 1]; active[activeN - 1] = tmp; activeN--; continue; }
            addGesture(a.g, a.t, a.inten / 0.6);
        }
        sum[iBreath] += 0.5 + 0.5 * Math.sin(clock * 1.9);
        sum[iAngleX] += 2.2 * Math.sin(clock * 0.55);
        sum[iAngleZ] += 1.4 * Math.sin(clock * 0.4 + 1.0);
        sum[iBodyX] += 1.2 * Math.sin(clock * 0.45 + 2.0);
        sum[iEyeLOpen] = eyeOpen; sum[iEyeROpen] = eyeOpen;
        sum[iMouthOpen] = speaking ? Math.max(mouth, (float) mouthBaseCur) : (float) mouthBaseCur;
        for (int i = 0; i < sum.length; i++) outArr[i] = (float) sum[i];
        batch.set(idArr, outArr, outArr.length);
    }
}
