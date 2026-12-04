package com.live2d.demo.chat;

import java.util.ArrayList;
import java.util.List;

/**
 * 구름 모양 윤곽 계산 (데스크톱 thought_bubble.py 의 cloud_ellipses 와 같은 규칙). 순수 계산이라 JVM 에서 파이썬과 대조 시험할 수 있다.
 * w x h 안을 둥실한 구름으로 채우는 타원들: 가운데 큰 몸통 타원 + 위·아래·양옆 가장자리의 작은 타원들이 겹쳐 물결 모양이 된다.
 */
public final class CloudShape {
    private CloudShape() { }

    /** 타원 하나(바깥 사각형). */
    public static final class Oval {
        public final double x0, y0, x1, y1;
        Oval(double x0, double y0, double x1, double y1) { this.x0 = x0; this.y0 = y0; this.x1 = x1; this.y1 = y1; }
    }

    /** 시드 고정 의사난수(선형 합동): 크기가 같으면 같은 구름이 나온다. 파이썬 구현과 같은 상수·같은 연산. */
    private static final class Rng {
        long s;
        Rng(long seed) { s = seed; }
        double next() { s = (s * 1103515245L + 12345L) & 0x7fffffffL; return s / (double) 0x7fffffffL; }
    }

    public static List<Oval> ellipses(int w, int h, int seed) {
        List<Oval> out = new ArrayList<>();
        out.add(new Oval(w * 0.07, h * 0.12, w * 0.93, h * 0.88));                    // 몸통
        Rng rng = new Rng(seed);
        double rx = w * 0.12;
        int nTop = Math.max(4, (int) (w / (rx * 1.5)));
        for (int i = 0; i < nTop; i++) {                                              // 위쪽 물결
            double cx = w * 0.10 + (w * 0.80) * (i + 0.5) / nTop;
            double rr = rx * (0.85 + 0.35 * rng.next());
            out.add(new Oval(cx - rr, h * 0.02, cx + rr, h * 0.02 + rr * 1.5));
        }
        for (int i = 0; i < nTop; i++) {                                              // 아래쪽 물결
            double cx = w * 0.10 + (w * 0.80) * (i + 0.5) / nTop;
            double rr = rx * (0.85 + 0.35 * rng.next());
            out.add(new Oval(cx - rr, h * 0.98 - rr * 1.5, cx + rr, h * 0.98));
        }
        double ry = h * 0.16;
        int nSide = Math.max(2, (int) (h / (ry * 1.5)));
        for (int i = 0; i < nSide; i++) {                                             // 양옆 물결
            double cy = h * 0.12 + (h * 0.76) * (i + 0.5) / nSide;
            double rr = ry * (0.85 + 0.3 * rng.next());
            out.add(new Oval(w * 0.01, cy - rr, w * 0.01 + rr * 1.5, cy + rr));
            out.add(new Oval(w * 0.99 - rr * 1.5, cy - rr, w * 0.99, cy + rr));
        }
        return out;
    }
}
