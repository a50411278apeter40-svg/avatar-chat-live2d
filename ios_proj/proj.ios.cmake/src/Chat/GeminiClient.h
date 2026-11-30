#import <Foundation/Foundation.h>
#import "Tool.h"

/// Gemini REST 스트리밍(SSE) 클라이언트. 안드로이드 GeminiClient.java 와 같은 규칙(thoughtSignature 보존, 5xx 재시도).
@interface GeminiMessage : NSObject
@property (nonatomic, copy) NSString *role;                 // user | model
@property (nonatomic, copy) NSString *text;
@property (nonatomic, strong) NSArray *rawParts;            // 있으면 text 대신 이 파트 배열을 그대로 보낸다
+ (instancetype)role:(NSString *)role text:(NSString *)text;
+ (instancetype)role:(NSString *)role parts:(NSArray *)parts;
@end

@interface GeminiClient : NSObject
@property (nonatomic, copy) NSString *baseUrl;
- (instancetype)initWithKey:(NSString *)key model:(NSString *)model;
- (void)cancel;
/// 도구 호출 루프. 블로킹 호출이므로 백그라운드 스레드에서 부른다. 실패하면 NO + error(사용자에게 보일 수 있는 한국어).
- (BOOL)runWithTools:(NSString *)systemPrompt
             history:(NSMutableArray<GeminiMessage *> *)history
               tools:(NSArray<id<ChatTool>> *)tools
           maxRounds:(int)maxRounds
             onToken:(void (^)(NSString *token))onToken
           onToolStart:(void (^)(NSString *name))onToolStart
               result:(NSString **)result
                error:(NSString **)error;
/// 도구 없이 한 번 스트리밍(요약용). 전체 텍스트를 돌려준다.
- (NSString *)streamPlain:(NSString *)systemPrompt history:(NSArray<GeminiMessage *> *)history error:(NSString **)error;
+ (NSString *)friendlyErrorForCode:(NSInteger)code body:(NSData *)body;
@end
