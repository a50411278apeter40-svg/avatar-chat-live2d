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
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint edgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint thinkPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final float dp;
    private boolean tailRight = false;               // 꼬리가 오른쪽(아바타가 풍선 오른쪽에 있음)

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
        padX = 26f * dp; padY = 22f * dp; tailW = 40f * dp; tailH = 38f * dp;
        setVisibility(GONE);
    }

    public static String icon(String kind) {
        switch (kind) {
            case "think": return "💭";
            case "act": return "🔧";
            case "observe": return "👀";
            case "warn": return "⚠";
            default: return "ℹ";
        }
    }

    private static int color(String kind) {
        switch (kind) {
            case "think": return 0xFF4A3F78;
            case "act": return 0xFF1F5F8B;
            case "observe": return 0xFF3D6B4F;
            case "warn": return 0xFF9A4A1C;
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
        setVisibility(GONE);
    }

    /** 아바타가 풍선의 어느 쪽에 있나: true 면 꼬리가 오른쪽. */
    public void setTailRight(boolean right) {
        if (right != tailRight) { tailRight = right; invalidate(); }
    }

    public int lineCount() { return lines.size(); }

    @Override protected void onMeasure(int wSpec, int hSpec) {
        int maxW = MeasureSpec.getMode(wSpec) == MeasureSpec.UNSPECIFIED ? (int) (320 * dp) : MeasureSpec.getSize(wSpec);
        int textW = Math.max((int) (140 * dp), maxW - (int) (padX * 2 + tailW));
        layouts.clear();
        int th = 0, tw = 0;
        for (Line l : lines) {
            TextPaint p = l.kind.equals("think") ? thinkPaint : textPaint;
            StaticLayout sl = StaticLayout.Builder.obtain(icon(l.kind) + " " + l.text, 0, (icon(l.kind) + " " + l.text).length(), p, textW)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).build();
            layouts.add(sl);
            th += sl.getHeight() + (int) (3 * dp);
            for (int i = 0; i < sl.getLineCount(); i++) tw = Math.max(tw, (int) Math.ceil(sl.getLineWidth(i)));
        }
        tw = Math.max(tw, (int) (120 * dp));
        bodyW = tw + (int) (padX * 2);
        bodyH = th + (int) (padY * 2);
        setMeasuredDimension(bodyW + (int) tailW, bodyH + (int) tailH);
    }

    @Override protected void onDraw(Canvas c) {
        if (lines.isEmpty() || layouts.size() != lines.size()) return;
        float bx = tailRight ? 0 : tailW;                       // 꼬리가 왼쪽이면 구름을 오른쪽으로 민다
        // 구름: 테두리색으로 크게 → 채움색으로 살짝 작게
        List<CloudShape.Oval> ell = CloudShape.ellipses(bodyW, bodyH, 7);
        RectF r = new RectF();
        for (CloudShape.Oval o : ell) { r.set((float) (bx + o.x0), (float) o.y0, (float) (bx + o.x1), (float) o.y1); c.drawOval(r, edgePaint); }
        float in = 2.2f * dp / 1.0f;
        for (CloudShape.Oval o : ell) { r.set((float) (bx + o.x0 + in), (float) (o.y0 + in), (float) (bx + o.x1 - in), (float) (o.y1 - in)); c.drawOval(r, fillPaint); }
        // 글
        float y = padY;
        for (int i = 0; i < lines.size(); i++) {
            Line l = lines.get(i);
            TextPaint p = l.kind.equals("think") ? thinkPaint : textPaint;
            p.setColor(color(l.kind));
            c.save();
            c.translate(bx + padX, y);
            layouts.get(i).draw(c);
            c.restore();
            y += layouts.get(i).getHeight() + 3 * dp;
        }
        // 꼬리: 점점 작아지는 동그라미 3개(아바타 쪽 아래로)
        float baseY = bodyH - 6 * dp;
        float[][] spec = {{9f, 0.62f, 4f}, {6.5f, 0.36f, 20f}, {4f, 0.12f, 33f}};
        Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        for (float[] s : spec) {
            float rr = s[0] * dp;
            float cx = tailRight ? bodyW + tailW * (1 - s[1]) : tailW * s[1];
            float cy = baseY + s[2] * dp;
            ring.setStyle(Paint.Style.FILL); ring.setColor(0xFFF3F0FF); c.drawCircle(cx, cy, rr, ring);
            ring.setStyle(Paint.Style.STROKE); ring.setStrokeWidth(2f * dp); ring.setColor(0xFFB9AEE6); c.drawCircle(cx, cy, rr, ring);
        }
    }
}
