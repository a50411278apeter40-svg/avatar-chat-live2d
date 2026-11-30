#import <UIKit/UIKit.h>
#import "ChatController.h"
#import "Avatar.h"

/// Metal 화면 위에 얹는 채팅 UI(말풍선, 입력창, 설정). ChatController 와 아바타를 소유하고 매 프레임 tick: 을 받는다.
@interface ChatOverlay : NSObject <ChatUi>
/// sink: 아바타가 계산한 파라미터 값을 받아 모델에 전달하는 블록(앱이 제공한다. 챗봇 쪽은 Live2D 헤더를 알지 못한다).
- (instancetype)initWithHostView:(UIView *)host paramSink:(AvatarSink)sink;
/// 매 프레임 호출. 아바타 값을 계산해 모델로 보낸다.
- (void)tick:(double)dt;
- (void)layout;
@end
