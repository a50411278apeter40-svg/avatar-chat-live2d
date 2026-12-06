package com.live2d.demo.chat;

/**
 * 아바타 머리 위치(C++ 렌더러가 그려진 화면에서 직접 잰 값)로 생각 풍선·말풍선의 화면 위치를 계산한다. 안드로이드 UI 클래스에 의존하지 않는 순수 계산이라 JVM 에서 시험할 수 있다.
 * 데스크톱(thought_bubble.py)과 같은 규칙: 머리 중심이 풍선 몸통의 위쪽 40% 지점에 오고, 꼬리는 항상 머리 높이를 가리킨다.
 */
public final class HeadLayout {
    /**
     * 풍선 꼬리가 가리킬 곳 = 눈 높이 = 머리끝 + 모델이 그려진 높이(머리끝~아래 끝)의 42.0%.
     * 실제 폰 스크린샷(473x1024)에서 잰 값: 머리끝 y309, 눈 감은 선 y485, 아래 끝 y728 → (485-309)/(728-309)=0.420.
     * 데스크톱(exe)의 0.238 은 하반신이 포함된 렌더라 폰과 모델 높이가 달라 쓰면 안 된다(그대로 쓰면 눈보다 76px 위를 가리켰다).
     * 같은 C++ 렌더 코드(SetHeight/SetWidth 규칙)를 쓰므로 기기가 달라도 이 비율은 같다.
     */
    public static final float HEAD_CENTER_K = 0.420f;
    public static final float HEAD_CHIN_K = 0.563f;                 // 턱 끝: 폰 실측 (545-309)/419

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
     * 폰 배치 결과: 풍선 몸통의 위쪽 y(px), 풍선이 쓸 수 있는 최대 몸통 높이(px), 꼬리 끝(머리를 가리키는 곳)의 y(px).
     * 폰 화면은 폭이 좁고 아바타가 화면 폭 거의 전체를 차지해 데스크톱처럼 '옆'에 놓을 공간이 없다. 풍선을 눈 높이에 두면 얼굴을 덮는다.
     * 그래서 말풍선 아래~머리끝 위의 빈 공간에 놓고, 꼬리 동그라미들이 아래로 내려와 머리(눈)를 향한다.
     * 풍선 아래 끝은 머리끝에서 {@link #FACE_CLEARANCE} 만큼만 내려와 얼굴(눈·입)은 절대 가리지 않는다.
     */
    public static final class Phone {
        public final int top, maxBodyH, tipY;
        public Phone(int top, int maxBodyH, int tipY) { this.top = top; this.maxBodyH = maxBodyH; this.tipY = tipY; }
    }

    /** 풍선 아래 끝이 머리끝 아래로 내려와도 되는 최대 거리(px 가 아니라 모델 높이 대비 비율). 머리카락·이마까지만 가리고 눈(0.42)은 남긴다. */
    public static final float FACE_CLEARANCE = 0.08f;          // 머리끝~이마는 모델 높이의 약 9.5%(폰 실측). 그 안에서 풍선이 끝난다

    /**
     * @param headTopY    머리끝의 화면 y(px)
     * @param eyeY        눈 높이의 화면 y(px) (꼬리가 가리킬 곳)
     * @param modelH      모델이 그려진 높이(머리끝~아래 끝, px)
     * @param bubbleBottomY 말풍선 아래 끝 y(px). 풍선은 이 아래에서 시작한다(없으면 minTop)
     * @param tailH       꼬리(동그라미들)가 차지하는 높이(px)
     * @param bodyH       풍선 몸통이 원하는 높이(px)
     */
    public static Phone phone(float headTopY, float eyeY, float modelH, float bubbleBottomY, int minTop, int tailH, int bodyH) {
        // 꼬리 끝(= 풍선 전체의 아래 끝)이 머리끝에서 FACE_CLEARANCE 만큼만 내려오게 한다. 꼬리를 한계 '밖'에 더하면 꼬리가 얼굴 위를 덮는다(실제 폰 측정으로 확인한 버그).
        float limitBottom = headTopY + modelH * FACE_CLEARANCE;                  // 꼬리까지 포함한 풍선 아래 끝의 한계
        int areaTop = Math.round(Math.max(minTop, bubbleBottomY + 8));
        int maxBody = Math.max(0, Math.round(limitBottom - tailH - areaTop));    // 몸통이 쓸 수 있는 높이
        int usedBody = Math.min(bodyH, maxBody);
        // 풍선 몸통의 아래 끝을 (한계 - 꼬리)에 붙여, 줄이 적을 땐 머리 가까이·줄이 많으면 위로 자란다
        int top = Math.round(limitBottom - tailH - usedBody);
        top = Math.max(areaTop, top);
        return new Phone(top, maxBody, Math.round(eyeY));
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
