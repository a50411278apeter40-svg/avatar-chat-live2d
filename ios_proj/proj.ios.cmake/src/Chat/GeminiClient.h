#import <Foundation/Foundation.h>
#import "Tool.h"

/// AI 서버 클라이언트: OpenAI API 형식(/v1/chat/completions, SSE, tool_calls). 안드로이드 GeminiClient.java 와 같은 규칙.
/// 대화 기록은 예전 저장 형식(파트 배열)을 유지하고, 서버로 보낼 때만 OpenAI 메시지로 바꾼다. 키는 내장이라 입력받지 않는다.
@interface GeminiMessage : NSObject
@property (nonatomic, copy) NSString *role;                 // user | model
@property (nonatomic, copy) NSString *text;
@property (nonatomic, strong) NSArray *rawParts;            // 있으면 text 대신 이 파트 배열을 그대로 보낸다
@property (nonatomic, strong) NSMutableArray<NSDictionary *> *atts;   // 사용자가 올린 파일 메타(name·path·size·kind·t). 내용은 대화 폴더 files/ 에 있다
+ (instancetype)role:(NSString *)role text:(NSString *)text;
+ (instancetype)role:(NSString *)role parts:(NSArray *)parts;
@end

@interface GeminiClient : NSObject
@property (nonatomic, copy) NSString *baseUrl;
@property (nonatomic, copy) NSString *apiKey;
- (instancetype)initWithModel:(NSString *)model;
+ (NSArray *)openAiMessages:(NSString *)sys history:(NSArray<GeminiMessage *> *)history;
- (void)cancel;
/// 같은 도구를 같은 인자로 이만큼 연속 부르면 '다른 방법을 써라' 고 알린다(무한 반복 방지).
extern const int kReactRepeatLimit;

/// 도구 호출 루프(ReAct: 생각 → 도구 → 관찰을 maxRounds 번까지 이어 간다). 한 응답에서 도구를 여러 개 동시에 불러도 모두 실행해 한꺼번에 돌려준다.
/// 블로킹 호출이므로 백그라운드 스레드에서 부른다. 실패하면 NO + error(사용자에게 보일 수 있는 한국어).
/// onToolStart(name, args) / onToolEnd(name, result): 생각 풍선에 '행동·관찰' 을 보여 주기 위한 콜백.
/// onNote(message): 도구를 여러 개 동시에 쓸 때, 같은 호출이 반복될 때, 횟수 한도에 닿았을 때의 안내.
- (BOOL)runWithTools:(NSString *)systemPrompt
             history:(NSMutableArray<GeminiMessage *> *)history
               tools:(NSArray<id<ChatTool>> *)tools
           maxRounds:(int)maxRounds
             onToken:(void (^)(NSString *token))onToken
         onToolStart:(void (^)(NSString *name, NSDictionary *args))onToolStart
           onToolEnd:(void (^)(NSString *name, NSString *result))onToolEnd
              onNote:(void (^)(NSString *message))onNote
              result:(NSString **)result
               error:(NSString **)error;
/// 도구 없이 한 번 스트리밍(요약용). 전체 텍스트를 돌려준다.
- (NSString *)streamPlain:(NSString *)systemPrompt history:(NSArray<GeminiMessage *> *)history error:(NSString **)error;
+ (NSString *)friendlyErrorForCode:(NSInteger)code body:(NSData *)body;
@end

extern NSString *const kAIServerBaseUrl;
extern NSString *const kAIServerApiKey;
extern NSString *const kAIServerModel;
