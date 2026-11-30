#import <Foundation/Foundation.h>

/// 스트리밍 토큰 -> (문장, 동작 목록). 안드로이드 StreamParser.java 와 같은 규칙.
/// [expr:happy] [gest:nod] 인라인 태그를 뽑아내고 문장 단위로 끊는다. 토큰 경계에서 태그가 잘려도 안전하다.
@interface ChatAction : NSObject
@property (nonatomic, copy) NSString *type;      // expression | gesture | motion
@property (nonatomic, copy) NSString *name;
@property (nonatomic) double intensity;
@end

@interface ChatSegment : NSObject
@property (nonatomic, copy) NSString *text;
@property (nonatomic, strong) NSArray<ChatAction *> *actions;
@end

@interface StreamParser : NSObject
- (NSArray<ChatSegment *> *)feed:(NSString *)chunk;
- (NSArray<ChatSegment *> *)flush;
+ (NSString *)stripTags:(NSString *)s;
@end
