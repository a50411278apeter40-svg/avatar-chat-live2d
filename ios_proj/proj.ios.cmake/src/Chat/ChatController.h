#import <Foundation/Foundation.h>
#import "Avatar.h"

@protocol ChatUi <NSObject>
- (void)showBubble:(NSString *)text user:(BOOL)user;
- (void)hideBubbleAfter:(NSTimeInterval)seconds;
- (void)setBusy:(BOOL)busy;
- (void)notice:(NSString *)msg;
@end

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
