#import <Foundation/Foundation.h>

/// ReAct '행동·관찰'을 생각 풍선에 보여 줄 한국어 문장으로 만든다.
/// 데스크톱 agent.py 의 describe_call / summarize_result, 안드로이드 ReactText.java 와 같은 규칙이다.
@interface ReactText : NSObject
/// 도구 호출을 한국어 한 줄로: '구글에서 검색: 서울 날씨'. 긴 값은 줄여서 보여 준다.
+ (NSString *)describeCall:(NSString *)name args:(NSDictionary *)args;
/// 도구 결과를 생각 풍선에 맞게 짧게. 오류·경고는 '⚠ ' 로 시작한다.
+ (NSString *)summarizeResult:(NSString *)name content:(NSString *)content;
@end
