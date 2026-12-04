#import <Foundation/Foundation.h>

/// 구름 모양 윤곽 계산. 데스크톱 thought_bubble.py 의 cloud_ellipses, 안드로이드 CloudShape.java 와 같은 규칙이다.
/// w x h 안을 둥실한 구름으로 채우는 타원들: 가운데 큰 몸통 타원 + 위·아래·양옆 가장자리의 작은 타원들이 겹쳐 물결 모양이 된다.
/// 각 원소는 길이 4 의 NSArray<NSNumber *> (x0, y0, x1, y1).
@interface CloudShape : NSObject
+ (NSArray<NSArray<NSNumber *> *> *)ellipsesWithWidth:(int)w height:(int)h seed:(int)seed;
@end
