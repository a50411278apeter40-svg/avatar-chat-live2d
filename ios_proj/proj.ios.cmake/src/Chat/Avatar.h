#import <Foundation/Foundation.h>
#import "StreamParser.h"

/// 표정/제스처/립싱크를 파라미터 값으로 바꾼다. 안드로이드 Avatar.java 와 같은 계산.
/// tick:dt 는 매 프레임 호출되고, 계산한 값은 sink 블록(보통 LAppModel::SetOverrides)으로 한 번에 보낸다.
typedef void (^AvatarSink)(const char *const *names, const float *values, int n);

@interface Avatar : NSObject
- (instancetype)initWithMotionData:(NSData *)json sink:(AvatarSink)sink;
- (BOOL)hasExpression:(NSString *)n;
- (BOOL)hasGesture:(NSString *)n;
- (void)setExpression:(NSString *)name intensity:(double)intensity;
- (void)playGesture:(NSString *)name intensity:(double)intensity;
- (void)setSpeaking:(BOOL)s;
- (void)setMouth:(float)v;
- (void)run:(ChatAction *)a;
- (void)tick:(double)dt;
@end
