#import <Foundation/Foundation.h>
#import "Avatar.h"
#import "ConversationManager.h"
#import "Attachments.h"
#import "GeminiClient.h"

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
/// 글과 함께 올린 파일(사진·소리·영상·문서 등)을 보낸다. 글이 없어도 첨부만으로 보낼 수 있다.
- (void)ask:(NSString *)text atts:(NSArray<NSDictionary *> *)atts;

// ---- 여러 대화 / 첨부 (안드로이드 ChatController 와 같은 API)
- (NSArray<ConvItem *> *)conversations:(NSString *)query;
- (NSString *)currentConversationId;
- (NSString *)currentTitle;
/// 새 대화를 시작한다. 답하는 중이면 거절(기록이 섞이지 않게).
- (BOOL)newConversation;
- (BOOL)switchConversation:(NSString *)cid;
- (BOOL)deleteConversation:(NSString *)cid;
- (void)renameConversation:(NSString *)cid title:(NSString *)title;
/// 화면에 보여 줄 대화 내용(도구 호출은 생략). cid 가 비면 현재 대화.
- (NSArray<GeminiMessage *> *)messagesOf:(NSString *)cid;
/// 사진·문서 등을 현재 대화 폴더로 복사한다(이름·크기·종류 메타를 돌려준다). 오래 걸릴 수 있어 백그라운드에서 부른다.
- (NSDictionary *)addUploadFromPath:(NSString *)path displayName:(NSString *)name error:(NSString **)error;
- (NSDictionary *)addUploadData:(NSData *)data displayName:(NSString *)name error:(NSString **)error;
/// 영상·PDF 변환기(iOS 구현). 없으면 영상·PDF 는 안내 문구만 보낸다.
@property (nonatomic, strong) id<MediaDecoder> mediaDecoder;
- (void)stop;
- (void)resetMemory;
- (BOOL)isBusy;
@end
