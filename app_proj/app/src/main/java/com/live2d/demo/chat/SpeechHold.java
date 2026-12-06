package com.live2d.demo.chat;

import java.util.ArrayList;
import java.util.List;

/**
 * 서버 응답의 말 문장을 '이 응답이 도구를 부르는 응답인지' 알 때까지 잠깐 잡아 두는 보류 장치(파이썬 agent.py 의 emit/release 와 같은 동작).
 *
 * 도구를 부르면서 한 말은 사용자에게 할 답이 아니라 '도구를 쓰겠다'는 추론이다(모델이 [think:] 를 안 쓰고 평문으로 쓰는 일이 있다).
 * 그래서 도구 호출이 확정되면 보류한 말을 생각 풍선으로 보내고, 도구 호출이 없으면 말한다.
 * 진짜 스트리밍 서버에서는 첫 조각이 온 뒤 HOLD_LIMIT_MS 가 지나도 도구 호출이 없으면 말로 풀고 그 응답은 더 보류하지 않는다(지연 상한).
 * 시계는 외부에서 주입해 시험할 수 있다.
 */
public final class SpeechHold {
    public static final long HOLD_LIMIT_MS = 800;

    /** 내보내기 대상: 말(TTS·말풍선) / 생각 풍선. */
    public interface Sink {
        void say(StreamParser.Segment s);
        void think(String text);
        void carryActions(List<StreamParser.Action> actions);   // 생각으로 돌린 문장에 붙었던 표정·동작을 다음 말에 붙인다
    }

    private final Sink sink;
    private final List<StreamParser.Segment> held = new ArrayList<>();
    private long since = 0;                 // 이번 응답의 첫 조각이 도착한 시각(ms)
    private boolean sinceSet = false;       // since 가 정해졌는가(시각 0 도 유효한 값이라 0 을 '없음' 표시로 쓰면 안 된다)
    private boolean streamOpen = false;     // true 면 상한을 넘겨 '진짜 스트리밍 응답' 으로 보고 더 보류하지 않는다
    private int thinkCount = 0, sayCount = 0;   // 이번 서버 응답에서 나온 생각·말 문장 수('도구를 글로만 흉내 냈나' 판정에 쓴다)

    public SpeechHold(Sink sink) { this.sink = sink; }

    /** 새 서버 응답을 기다리기 시작한다(라운드마다). */
    public synchronized void startRound() { held.clear(); since = 0; sinceSet = false; streamOpen = false; thinkCount = 0; sayCount = 0; }

    /** 첫 조각이 도착했다. 보류 상한은 이 시각부터 센다(문장이 확정된 때부터 세면 느린 서버에서 누적된다). */
    public synchronized void firstChunk(long nowMs) { if (!sinceSet) { since = nowMs; sinceSet = true; } }

    /** 파서가 확정한 문장 하나. */
    public synchronized void add(StreamParser.Segment s) {
        if (s.think) thinkCount++; else sayCount++;
        if (s.think && held.isEmpty()) { sink.think(s.text); return; }       // 앞에 보류 중인 말이 없으면 [think:] 정식 생각은 바로 풍선으로
        if (streamOpen && !s.think) { sink.say(s); return; }                  // 상한을 넘긴 응답: 기다리지 않고 바로 말한다
        held.add(s);
    }

    /** 조각이 올 때마다 호출: 상한을 넘겼고 아직 도구 호출 조짐이 없으면 말로 풀고 이번 응답은 더 보류하지 않는다. */
    public synchronized void tick(long nowMs, boolean toolCallsSeen) {
        if (held.isEmpty() || streamOpen || !sinceSet || toolCallsSeen) return;
        if (nowMs - since >= HOLD_LIMIT_MS) { streamOpen = true; flush(false); }
    }

    /** 응답이 끝났다. 도구 호출이 있으면 보류한 말도 생각으로, 없으면 말은 말로·생각은 생각으로 순서대로 내보낸다. */
    public synchronized void endRound(boolean hasCalls) { flush(hasCalls); }

    private void flush(boolean hasCalls) {
        List<StreamParser.Segment> segs = new ArrayList<>(held);
        held.clear();
        List<StreamParser.Action> carry = new ArrayList<>();
        for (StreamParser.Segment s : segs) {
            if (s.think) sink.think(s.text);
            else if (hasCalls) { carry.addAll(s.actions); if (!s.text.isEmpty()) sink.think(s.text); }
            else sink.say(s);
        }
        if (!carry.isEmpty()) sink.carryActions(carry);
    }

    /**
     * 이 응답이 '도구를 실제로 부르지 않고 글로만 흉내 낸' 응답인가: 도구 호출은 없고, 말(최종 답)은 하나도 없이 생각으로 분류된 글만 있다.
     * (정상 응답은 말 문장이 있고, 정식 [think:] 만 쓰고 도구를 부르면 hasCalls 가 true 다.)
     */
    public synchronized boolean looksFaked(boolean hasCalls) { return !hasCalls && thinkCount > 0 && sayCount == 0; }

    public synchronized int heldCount() { return held.size(); }
}
