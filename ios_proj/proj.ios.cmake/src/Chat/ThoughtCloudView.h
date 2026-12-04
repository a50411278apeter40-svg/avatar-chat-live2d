#import <UIKit/UIKit.h>

/// 생각 풍선(구름 모양). ReAct 방식의 '추론·도구 사용·결과'를 보여 준다. 말풍선과 완전히 분리돼 있어 말(TTS)과 섞이지 않는다.
/// 데스크톱 thought_bubble.py, 안드로이드 ThoughtCloudView.java 와 같은 모양·같은 규칙:
///  - 구름 윤곽: CloudShape 의 타원들을 테두리색 → 채움색 두 겹으로 그려 안쪽 경계선이 안 보이게 한다.
///  - 꼬리: 점점 작아지는 동그라미 3개(만화 속 생각 풍선), 아바타 쪽을 가리킨다.
///  - 줄이 쌓이는 로그: 최근 7줄. 종류별 아이콘 💭(생각) 🔧(도구 사용) 👀(결과) ⚠(주의) ℹ(안내).
@interface ThoughtCloudView : UIView
/// 한 줄 추가(최근 7줄만 유지). kind = think | act | observe | warn | note. 메인 스레드에서 호출.
- (void)addKind:(NSString *)kind text:(NSString *)text;
/// 다음 질문은 새 생각으로 시작한다.
- (void)clear;
/// 아바타가 풍선의 어느 쪽에 있나: YES 면 꼬리가 오른쪽.
@property (nonatomic) BOOL tailRight;
@property (nonatomic, readonly) NSInteger lineCount;
/// 가로 최대 폭이 maxWidth 일 때의 크기.
- (CGSize)sizeForMaxWidth:(CGFloat)maxWidth;
@end
