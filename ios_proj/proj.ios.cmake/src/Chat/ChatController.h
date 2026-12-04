#import <Foundation/Foundation.h>
#import "Avatar.h"

@protocol ChatUi <NSObject>
- (void)showBubble:(NSString *)text user:(BOOL)user;
- (void)hideBubbleAfter:(NSTimeInterval)seconds;
- (void)setBusy:(BOOL)busy;
- (void)notice:(NSString *)msg;
/// ReAct 추론·도구 사용·결과를 구름 모양 생각 풍선에 보여 준다(말풍선·TTS 와 완전히 별개). kind = think | act | observe | warn | note
- (void)showThought:(NSString *)text kind:(NSString *)kind;
/// 한 번의 응답(생각·도구 사용)이 끝났을 때: 생각 풍선을 잠시 뒤 닫는다.
- (void)endThoughtsAfter:(NSTimeInterval)seconds;
@end

/// ReAct 연속 호출 한도: 생각 → 도구 → 관찰을 이 횟수까지 이어 간다.
extern const int kChatMaxToolRounds;

/// 입력 -> Gemini(도구 호출 포함) 스트리밍 -> 문장별 동작 + 말풍선. 모든 UI 콜백은 메인 스레드에서 호출된다.
/// 안드로이드 ChatController.java 와 같은 흐름.
@interface ChatController : NSObject
- (instancetype)initWithUi:(id<ChatUi>)ui avatar:(Avatar *)avatar apiKey:(NSString *)key model:(NSString *)model;
@property (nonatomic, readonly) NSInteger toolCount;
@property (nonatomic, readonly) NSInteger restoredCount;
- (BOOL)hasKey;
- (void)setApiKey:(NSString *)key;
- (void)ask:(NSString *)text;
- (void)stop;
- (void)resetMemory;
- (BOOL)isBusy;
@end
