package com.live2d.demo.chat;

/**
 * 아바타 머리 위치(C++ 렌더러가 그려진 화면에서 직접 잰 값)로 생각 풍선·말풍선의 화면 위치를 계산한다. 안드로이드 UI 클래스에 의존하지 않는 순수 계산이라 JVM 에서 시험할 수 있다.
 * 데스크톱(thought_bubble.py)과 같은 규칙: 머리 중심이 풍선 몸통의 위쪽 40% 지점에 오고, 꼬리는 항상 머리 높이를 가리킨다.
 */
public final class HeadLayout {
    /** 머리 중심 = 머리끝 + 모델 높이(머리끝~아래 끝)의 23.8%, 턱 = 46.6%. 피부색(얼굴) 분석으로 확인한 이 모델의 비율. */
    public static final float HEAD_CENTER_K = 0.238f;
    public static final float HEAD_CHIN_K = 0.466f;

    /** C++ 가 보낸 한 줄("HEADPOS top=0.1881 bottom=0.9976 cx=0.5248 w=300 h=420")에서 읽은 값. 비율은 화면 크기 대비. */
    public static final class Head {
        public final float top, bottom, cx;
        public final int w, h;
        Head(float top, float bottom, float cx, int w, int h) { this.top = top; this.bottom = bottom; this.cx = cx; this.w = w; this.h = h; }
        /** 머리 중심의 화면 y(px). */
        public float centerY(int screenH) { return (top + (bottom - top) * HEAD_CENTER_K) * screenH; }
        /** 머리끝의 화면 y(px). */
        public float topY(int screenH) { return top * screenH; }
        public float cxX(int screenW) { return cx * screenW; }
    }

    /** 풍선 배치 결과: 풍선 몸통 위쪽 y(px, 화면 기준)와 풍선 안의 꼬리 y(px). */
    public static final class Placement {
        public final int top, tailY;
        Placement(int top, int tailY) { this.top = top; this.tailY = tailY; }
    }

    private HeadLayout() {}

    /** HEADPOS 줄을 읽는다. 형식이 다르거나 값이 이상하면 null. */
    public static Head parse(String line) {
        if (line == null || !line.startsWith("HEADPOS ")) return null;
        try {
            float top = Float.NaN, bottom = Float.NaN, cx = Float.NaN; int w = 0, h = 0;
            for (String tok : line.substring(8).trim().split("\\s+")) {
                int eq = tok.indexOf('=');
                if (eq <= 0) continue;
                String k = tok.substring(0, eq), v = tok.substring(eq + 1);
                switch (k) {
                    case "top": top = Float.parseFloat(v); break;
                    case "bottom": bottom = Float.parseFloat(v); break;
                    case "cx": cx = Float.parseFloat(v); break;
                    case "w": w = Integer.parseInt(v); break;
                    case "h": h = Integer.parseInt(v); break;
                    default: break;
                }
            }
            if (Float.isNaN(top) || Float.isNaN(bottom) || Float.isNaN(cx)) return null;
            if (top < 0f || bottom > 1.001f || bottom <= top || cx < 0f || cx > 1f) return null;
            return new Head(top, bottom, cx, w, h);
        } catch (RuntimeException e) { return null; }
    }

    /** 여러 줄 중 가장 마지막 HEADPOS 를 고른다(없으면 null). */
    public static Head latest(java.util.List<String> lines) {
        Head last = null;
        for (String s : lines) { Head h = parse(s); if (h != null) last = h; }
        return last;
    }

    /**
     * 생각 풍선 위치. headCenterY: 머리 중심의 화면 y, bodyH: 풍선 몸통 높이, totalH: 꼬리까지 포함한 풍선 전체 높이, screenH: 화면 높이.
     * 풍선이 화면 위아래로 벗어나면 눌러 넣고, 꼬리 y 는 눌린 뒤의 위치로 다시 계산해 항상 실제 머리 높이를 가리키게 한다.
     */
    public static Placement thought(float headCenterY, int bodyH, int totalH, int screenH, int minTop, int bottomReserve) {
        int top = Math.round(headCenterY - bodyH * 0.4f);
        int maxTop = Math.max(minTop, screenH - bottomReserve - totalH);
        top = Math.min(Math.max(minTop, top), maxTop);
        return new Placement(top, Math.round(headCenterY - top));
    }
}
