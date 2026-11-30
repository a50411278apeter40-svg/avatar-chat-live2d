#import <Foundation/Foundation.h>

/// AI 가 호출하는 도구. 안드로이드 Tool.java 와 같은 이름·같은 인자.
@protocol ChatTool <NSObject>
- (NSString *)name;
- (NSString *)toolDescription;
/// JSON Schema: {"type":"object","properties":{...},"required":[...]}
- (NSDictionary *)parameters;
/// 실행. 결과는 모델에게 돌려줄 문자열. 오류는 "오류: ..." 문자열로 돌려준다.
- (NSString *)run:(NSDictionary *)args;
@end

/// 블록으로 간단히 도구를 만드는 도우미. spec 은 "이름:타입:설명[:required]" 형식(안드로이드 Schema 와 같음).
typedef NSString *(^ChatToolBlock)(NSDictionary *args);
@interface BlockTool : NSObject <ChatTool>
+ (instancetype)toolWithName:(NSString *)name desc:(NSString *)desc specs:(NSArray<NSString *> *)specs run:(ChatToolBlock)block;
@end
