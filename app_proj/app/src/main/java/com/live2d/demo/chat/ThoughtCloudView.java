package com.live2d.demo.chat;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * 생각 풍선 (구름 모양). ReAct 방식의 '추론·도구 사용·결과'를 보여 준다. 말풍선과 완전히 분리돼 있어 말(TTS)과 섞이지 않는다.
 *  - 구름 윤곽: CloudShape(데스크톱과 같은 규칙)의 타원들을 테두리색 → 채움색 두 겹으로 그려 안쪽 경계선이 안 보이게 한다.
 *  - 꼬리: 점점 작아지는 동그라미 3개(만화 속 생각 풍선), 아바타 쪽을 가리킨다.
 *  - 줄이 쌓이는 로그: 최근 MAX_LINES 줄. 종류별 아이콘 💭(생각) 🔧(도구 사용) 👀(결과) ⚠(주의) ℹ(안내).
 */
public class ThoughtCloudView extends View {
    public static final int MAX_LINES = 7;
    private static final int MAX_LINE_CHARS = 90;

    private static final class Line {
        final String kind, text;
        Line(String k, String t) { kind = k; text = t; }
    }

    private final List<Line> lines = new ArrayList<>();
    private final List<Line> shown = new ArrayList<>();                 // 지금 실제로 그린 줄(최대 높이 때문에 앞쪽 줄이 빠졌을 수 있다)
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint edgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint thinkPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final float dp;
    private boolean tailRight = false;               // 꼬리가 오른쪽(아바타가 풍선 오른쪽에 있음)
    private float tailY = -1f;                       // 꼬리 첫 동그라미의 풍선 안 세로 위치(px). 음수면 풍선 아래(기본). 머리 높이에 맞출 때 설정한다.
    private boolean tailDown = false;                // true 면 꼬리가 풍선 아래 중앙에서 아래(머리 쪽)로 내려온다(폰: 옆 공간이 없어 풍선을 머리 위에 둔다)
    private float tailDownX = -1f;                   // 꼬리 가로 위치(풍선 몸통 안 px). 음수면 가운데
    private int maxBodyPx = 0;                       // 0 이면 제한 없음. 넘으면 오래된 줄부터 빼서 맞춘다
    private boolean waiting = false;                 // 서버 응답을 기다리는 중이면 맨 아래에 '생각중...' 임시 줄(기록에 남지 않는다)
    private int dots = 3;                            // 점 개수 애니메이션(1~3)
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable dotTick = new Runnable() {
        @Override public void run() {
            if (!waiting) return;
            dots = dots % 3 + 1;                     // 1→2→3→1 …
            requestLayout(); invalidate();
            ui.postDelayed(this, 400);
        }
    };
    public static final String WAIT_TEXT = "생각중";

    // 레이아웃 결과(onMeasure 에서 계산)
    private final List<StaticLayout> layouts = new ArrayList<>();
    private int bodyW, bodyH;
    private float padX, padY, tailW, tailH;

    public ThoughtCloudView(Context c) {
        super(c);
        dp = c.getResources().getDisplayMetrics().density;
        fillPaint.setStyle(Paint.Style.FILL);
        edgePaint.setStyle(Paint.Style.FILL);
        edgePaint.setColor(0xFFB9AEE6);
        fillPaint.setColor(0xFFF3F0FF);
        thinkPaint.setTextSize(13f * dp); thinkPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.ITALIC));
        textPaint.setTextSize(13f * dp);
        padX = 22f * dp; padY = 14f * dp; tailW = 40f * dp; tailH = 22f * dp;
        setVisibility(GONE);
    }

    public static String icon(String kind) {
        switch (kind) {
            case "think": return "💭";
            case "act": return "🔧";
            case "observe": return "👀";
            case "warn": return "⚠";
            case "wait": return "💭";
            default: return "ℹ";
        }
    }

    private static int color(String kind) {
        switch (kind) {
            case "think": return 0xFF4A3F78;
            case "act": return 0xFF1F5F8B;
            case "observe": return 0xFF3D6B4F;
            case "warn": return 0xFF9A4A1C;
            case "wait": return 0xFF7A6FB0;
            default: return 0xFF6B6F80;
        }
    }

    private static String clip(String t) {
        String s = t.trim().replaceAll("\\s+", " ");
        return s.length() <= MAX_LINE_CHARS ? s : s.substring(0, MAX_LINE_CHARS - 1) + "…";
    }

    /** 한 줄 추가(최근 MAX_LINES 줄만 유지). 메인 스레드에서 호출. */
    public void add(String kind, String text) {
        lines.add(new Line(kind, clip(text)));
        while (lines.size() > MAX_LINES) lines.remove(0);
        setVisibility(VISIBLE);
        requestLayout();
        invalidate();
    }

    /** 다음 질문은 새 생각으로 시작한다. */
    public void clear() {
        lines.clear();
        waiting = false;
        ui.removeCallbacks(dotTick);
        setVisibility(GONE);
    }

    /** 아바타가 풍선의 어느 쪽에 있나: true 면 꼬리가 오른쪽. */
    public void setTailRight(boolean right) {
        if (right != tailRight) { tailRight = right; invalidate(); }
    }

    public int lineCount() { return lines.size(); }

    /** 화면에 그릴 줄: 기록된 줄 + (응답 대기 중이면) 점이 움직이는 '생각중...' 임시 줄. */
    private List<Line> visibleLines() {
        if (!waiting) return lines;
        List<Line> out = new ArrayList<>(lines);
        StringBuilder sb = new StringBuilder(WAIT_TEXT);
        for (int i = 0; i < dots; i++) sb.append('.');
        out.add(new Line("wait", sb.toString()));
        return out;
    }

    /** 사용자 요청을 서버로 보내고 응답을 기다리기 시작: '생각중...' 을 보인다. 메인 스레드에서 호출. */
    public void waitStart() {
        if (waiting) return;
        waiting = true; dots = 3;
        setVisibility(VISIBLE);
        requestLayout(); invalidate();
        ui.removeCallbacks(dotTick);
        ui.postDelayed(dotTick, 400);
    }

    /** 응답(첫 글자·도구 호출)이 왔다: '생각중...' 을 지운다. 보여 줄 내용이 하나도 없으면 풍선도 닫는다. */
    public void waitEnd() {
        if (!waiting) return;
        waiting = false;
        ui.removeCallbacks(dotTick);
        if (lines.isEmpty()) setVisibility(GONE);
        else { requestLayout(); invalidate(); }
    }

    public boolean isWaiting() { return waiting; }

    /** 꼬리가 가리킬 높이(풍선 안 px). 음수면 풍선 아래(기본). */
    public void setTailY(float y) {
        if (Math.abs(y - tailY) > 1f) { tailY = y; invalidate(); }
    }

    /** 꼬리를 풍선 아래로 내린다(머리 위에 풍선을 둘 때). x 는 풍선 몸통 안 가로 위치(px), 음수면 가운데. */
    public void setTailDown(boolean down, float x) {
        if (tailDown != down || Math.abs(tailDownX - x) > 1f) { tailDown = down; tailDownX = x; requestLayout(); invalidate(); }
    }

    /** 몸통이 쓸 수 있는 최대 높이(px). 0 이면 제한 없음. 넘치면 오래된 줄부터 빼고 최근 줄만 보여 준다. */
    public void setMaxBodyHeight(int px) {
        if (px != maxBodyPx) { maxBodyPx = Math.max(0, px); requestLayout(); invalidate(); }
    }

    /** 풍선 몸통 높이(px): 화면 위치를 정할 때 쓴다(머리 중심이 몸통의 위쪽 40% 에 오게). */
    public int bodyHeightPx() { return bodyH; }

    @Override protected void onMeasure(int wSpec, int hSpec) {
        int maxW = MeasureSpec.getMode(wSpec) == MeasureSpec.UNSPECIFIED ? (int) (320 * dp) : MeasureSpec.getSize(wSpec);
        int textW = Math.max((int) (140 * dp), maxW - (int) (padX * 2 + tailW));
        layouts.clear();
        shown.clear();
        List<Line> all = visibleLines();
        List<StaticLayout> built = new ArrayList<>();
        for (Line l : all) {
            TextPaint p = l.kind.equals("think") ? thinkPaint : textPaint;
            built.add(StaticLayout.Builder.obtain(icon(l.kind) + " " + l.text, 0, (icon(l.kind) + " " + l.text).length(), p, textW)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).build());
        }
        // 최대 높이를 넘으면 오래된(앞쪽) 줄부터 뺀다. 가장 최근 줄은 하나라도 남긴다(그 줄이 넘치면 어쩔 수 없이 넘친다)
        int first = 0;
        if (maxBodyPx > 0) {
            int budget = maxBodyPx - (int) (padY * 2);
            int sum = 0;
            first = built.size();
            for (int i = built.size() - 1; i >= 0; i--) {
                int hgt = built.get(i).getHeight() + (int) (3 * dp);
                if (sum + hgt > budget && first < built.size()) break;
                sum += hgt; first = i;
            }
        }
        int th = 0, tw = 0;
        for (int i = first; i < built.size(); i++) {
            StaticLayout sl = built.get(i);
            layouts.add(sl); shown.add(all.get(i));
            th += sl.getHeight() + (int) (3 * dp);
            for (int k = 0; k < sl.getLineCount(); k++) tw = Math.max(tw, (int) Math.ceil(sl.getLineWidth(k)));
        }
        tw = Math.max(tw, (int) (120 * dp));
        bodyW = tw + (int) (padX * 2);
        bodyH = th + (int) (padY * 2);
        if (tailDown) setMeasuredDimension(bodyW, bodyH + (int) tailH);               // 꼬리가 아래로: 옆 공간(tailW)은 필요 없다
        else setMeasuredDimension(bodyW + (int) tailW, bodyH + (int) tailH);
    }

    @Override protected void onDraw(Canvas c) {
        List<Line> vis = shown;
        if (vis.isEmpty() || layouts.size() != vis.size()) return;
        float bx = tailDown ? 0 : (tailRight ? 0 : tailW);       // 꼬리가 왼쪽이면 구름을 오른쪽으로 민다(아래 꼬리는 밀지 않는다)
        // 구름: 테두리색으로 크게 → 채움색으로 살짝 작게
        List<CloudShape.Oval> ell = CloudShape.ellipses(bodyW, bodyH, 7);
        RectF r = new RectF();
        for (CloudShape.Oval o : ell) { r.set((float) (bx + o.x0), (float) o.y0, (float) (bx + o.x1), (float) o.y1); c.drawOval(r, edgePaint); }
        float in = 2.2f * dp / 1.0f;
        for (CloudShape.Oval o : ell) { r.set((float) (bx + o.x0 + in), (float) (o.y0 + in), (float) (bx + o.x1 - in), (float) (o.y1 - in)); c.drawOval(r, fillPaint); }
        // 글
        float y = padY;
        for (int i = 0; i < vis.size(); i++) {
            Line l = vis.get(i);
            TextPaint p = l.kind.equals("think") ? thinkPaint : textPaint;
            p.setColor(color(l.kind));
            c.save();
            c.translate(bx + padX, y);
            layouts.get(i).draw(c);
            c.restore();
            y += layouts.get(i).getHeight() + 3 * dp;
        }
        if (tailDown) {                                          // 꼬리: 풍선 아래 중앙에서 아래(머리 쪽)로 점점 작아지는 동그라미 3개
            float cx = tailDownX >= 0 ? Math.min(Math.max(tailDownX, 20 * dp), bodyW - 20 * dp) : bodyW / 2f;
            float[][] sd = {{9f, 0.00f}, {6.5f, 0.45f}, {4f, 0.85f}};            // {반지름 dp, 꼬리 높이에서의 위치 비율}
            Paint ring2 = new Paint(Paint.ANTI_ALIAS_FLAG);
            for (int k = 0; k < sd.length; k++) {
                float rr = sd[k][0] * dp;
                float cy = bodyH - 2 * dp + tailH * sd[k][1] + rr;
                float ox = (k - 1) * 4 * dp;                                       // 살짝 비스듬히 내려오게
                ring2.setStyle(Paint.Style.FILL); ring2.setColor(0xFFF3F0FF); c.drawCircle(cx + ox, cy, rr, ring2);
                ring2.setStyle(Paint.Style.STROKE); ring2.setStrokeWidth(2f * dp); ring2.setColor(0xFFB9AEE6); c.drawCircle(cx + ox, cy, rr, ring2);
            }
            return;
        }
        // 꼬리: 점점 작아지는 동그라미 3개. 머리 높이(tailY)를 향해 풍선 옆면에서 아바타 쪽으로 이어진다(만화의 생각 풍선).
        float ty = tailY >= 0 ? tailY : bodyH - 6 * dp;
        ty = Math.min(Math.max(ty, 16 * dp), bodyH - 16 * dp);                 // 풍선 몸통 세로 범위 안으로
        float[][] spec = {{9f, 0.66f}, {6.5f, 0.38f}, {4f, 0.12f}};
        Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        for (int k = 0; k < spec.length; k++) {
            float[] sp = spec[k];
            float rr = sp[0] * dp;
            float cx = tailRight ? bodyW + tailW * (1 - sp[1]) : tailW * sp[1];
            float cy = ty + k * 3 * dp;                                          // 아바타에 가까울수록 살짝 아래로
            ring.setStyle(Paint.Style.FILL); ring.setColor(0xFFF3F0FF); c.drawCircle(cx, cy, rr, ring);
            ring.setStyle(Paint.Style.STROKE); ring.setStrokeWidth(2f * dp); ring.setColor(0xFFB9AEE6); c.drawCircle(cx, cy, rr, ring);
        }
    }
}
