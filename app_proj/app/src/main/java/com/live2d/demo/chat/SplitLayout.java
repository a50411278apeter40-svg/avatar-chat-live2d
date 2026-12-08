package com.live2d.demo.chat;

/**
 * 브라우저를 열었을 때 화면을 위·아래로 나누는 계산. 안드로이드 뷰 없이 시험할 수 있도록 순수 계산으로 분리했다.
 * 위쪽 [0, browserH) = 브라우저, 아래쪽 [aiTop, total) = AI(아바타 + 말풍선·생각 풍선 + 입력창). 두 영역은 겹치지도 틈이 생기지도 않는다.
 * 홀수 높이에서 'h/2 + h/2' 로 하면 1px 틈이 생기므로 위쪽을 내림, 아래쪽을 나머지로 한다.
 */
public final class SplitLayout {
    public final int browserH;   // 브라우저 높이(px)
    public final int aiTop;      // AI 영역이 시작하는 y(px) = 아바타 GL 뷰·채팅 UI 의 topMargin

    private SplitLayout(int browserH, int aiTop) { this.browserH = browserH; this.aiTop = aiTop; }

    /** total: 두 영역을 담는 부모의 높이(px). 브라우저가 닫혀 있으면(open=false) 브라우저 0, AI 가 전체를 쓴다. */
    public static SplitLayout of(int total, boolean open) {
        if (total <= 0 || !open) return new SplitLayout(0, 0);
        int top = total / 2;                       // 위 절반(내림)
        return new SplitLayout(top, top);          // 아래 절반 = total - top (홀수면 1px 더 크다)
    }

    /**
     * 분할 중 말풍선이 얼굴(턱)을 가리지 않는 최대 줄 수. 말풍선은 입력창 바로 위에 놓이고 위로 자라므로, 윗끝이 턱보다 아래에 있어야 한다.
     * 모델 위치는 폰 실측 비율(머리끝 30.2%, 아래끝 71.1%, 턱 = 머리끝 + 모델높이×0.563)이고 영역 크기에 비례한다(네이티브가 영역에 맞춰 다시 그린다).
     * areaH: AI 영역 높이(px), inputH: 입력창(칩·입력줄·버튼줄) 높이(px), lineH: 말풍선 한 줄 높이(px), padV: 말풍선 위아래 패딩 합(px), gap: 입력창과 말풍선 사이(px).
     * 최소 1줄은 보장한다(공간이 아주 좁은 화면도 말풍선이 사라지지는 않게). 상한은 9줄(기존 값).
     */
    public static int maxBubbleLines(int areaH, int inputH, int lineH, int padV, int gap) {
        if (areaH <= 0 || lineH <= 0) return 1;
        float top = 0.302f * areaH, bot = 0.711f * areaH, chin = top + (bot - top) * HeadLayout.HEAD_CHIN_K;
        float bubbleBottom = areaH - inputH - gap;
        int n = (int) Math.floor((bubbleBottom - chin - padV) / lineH);
        return Math.max(1, Math.min(9, n));
    }

    /** AI 영역의 높이. */
    public int aiHeight(int total) { return Math.max(0, total - aiTop); }
}
