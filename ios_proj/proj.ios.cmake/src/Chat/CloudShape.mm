#import "CloudShape.h"

@implementation CloudShape

+ (NSArray<NSArray<NSNumber *> *> *)ellipsesWithWidth:(int)w height:(int)h seed:(int)seed {
    NSMutableArray *out = [NSMutableArray array];
    void (^add)(double, double, double, double) = ^(double x0, double y0, double x1, double y1) {
        [out addObject:@[@(x0), @(y0), @(x1), @(y1)]];
    };
    add(w * 0.07, h * 0.12, w * 0.93, h * 0.88);                                  // 몸통
    // 시드 고정 의사난수(선형 합동): 크기가 같으면 같은 구름이 나온다. 파이썬·자바 구현과 같은 상수·같은 연산.
    __block long long s = seed;
    double (^rnd)(void) = ^double {
        s = (s * 1103515245LL + 12345LL) & 0x7fffffffLL;
        return s / (double)0x7fffffffLL;
    };
    double rx = w * 0.12;
    int nTop = MAX(4, (int)(w / (rx * 1.5)));
    for (int i = 0; i < nTop; i++) {                                              // 위쪽 물결
        double cx = w * 0.10 + (w * 0.80) * (i + 0.5) / nTop;
        double rr = rx * (0.85 + 0.35 * rnd());
        add(cx - rr, h * 0.02, cx + rr, h * 0.02 + rr * 1.5);
    }
    for (int i = 0; i < nTop; i++) {                                              // 아래쪽 물결
        double cx = w * 0.10 + (w * 0.80) * (i + 0.5) / nTop;
        double rr = rx * (0.85 + 0.35 * rnd());
        add(cx - rr, h * 0.98 - rr * 1.5, cx + rr, h * 0.98);
    }
    double ry = h * 0.16;
    int nSide = MAX(2, (int)(h / (ry * 1.5)));
    for (int i = 0; i < nSide; i++) {                                             // 양옆 물결
        double cy = h * 0.12 + (h * 0.76) * (i + 0.5) / nSide;
        double rr = ry * (0.85 + 0.3 * rnd());
        add(w * 0.01, cy - rr, w * 0.01 + rr * 1.5, cy + rr);
        add(w * 0.99 - rr * 1.5, cy - rr, w * 0.99, cy + rr);
    }
    return out;
}
@end
