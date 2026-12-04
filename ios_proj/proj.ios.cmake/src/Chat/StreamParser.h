#import <Foundation/Foundation.h>

/// 스트리밍 토큰 -> (문장, 동작 목록). 안드로이드 StreamParser.java 와 같은 규칙.
/// [expr:happy] [gest:nod] 인라인 태그를 뽑아내고 문장 단위로 끊는다. 토큰 경계에서 태그가 잘려도 안전하다.
@interface ChatAction : NSObject
@property (nonatomic, copy) NSString *type;      // expression | gesture | motion
@property (nonatomic, copy) NSString *name;
@property (nonatomic) double intensity;
@end

@interface ChatSegment : NSObject
@property (nonatomic, copy) NSString *text;                  // 말이면 TTS·말풍선에 쓸 문장, 생각이면 생각 풍선에 쓸 글
@property (nonatomic, strong) NSArray<ChatAction *> *actions;
@property (nonatomic) BOOL think;                            // YES 면 ReAct 추론('[think:...]') — 말하지 않고 생각 풍선에만 보인다
@end

@interface StreamParser : NSObject
- (NSArray<ChatSegment *> *)feed:(NSString *)chunk;
- (NSArray<ChatSegment *> *)flush;
/// 문자열 전체를 한 번에 넣고 남은 것까지 모두 꺼낸다(고정 문구 처리용).
- (NSArray<ChatSegment *> *)feedAll:(NSString *)text;
+ (NSString *)stripTags:(NSString *)s;
@end
