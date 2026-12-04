#import "ChatOverlay.h"
#import "Avatar.h"
#import "ThoughtCloudView.h"

static NSString *const kKeyDefaults = @"gemini_api_key";
static NSString *const kModel = @"gemma-4-26b-a4b-it";

@interface ChatOverlay () <UITextFieldDelegate>
@end

@implementation ChatOverlay {
    __weak UIView *_host;
    Avatar *_avatar;
    ChatController *_ctl;
    UILabel *_bubble;
    ThoughtCloudView *_thought;                      // ReAct 추론·도구 사용을 보여 주는 구름 모양 생각 풍선(말풍선과 별개)
    dispatch_block_t _thoughtHide;
    UIView *_bar;
    UITextField *_field;
    UIButton *_send, *_gearBtn;
    UILabel *_status;
    dispatch_block_t _hideBlock;
}

- (instancetype)initWithHostView:(UIView *)host paramSink:(AvatarSink)sink {
    if ((self = [super init])) {
        _host = host;
        // 아바타 동작 엔진: 계산한 값을 현재 모델로 보낸다
        NSString *mp = [NSBundle.mainBundle pathForResource:@"motion_data" ofType:@"json"];
        NSData *md = mp ? [NSData dataWithContentsOfFile:mp] : nil;
        if (md) {
            _avatar = [[Avatar alloc] initWithMotionData:md sink:sink];
            NSString *key = [NSUserDefaults.standardUserDefaults stringForKey:kKeyDefaults] ?: @"";
            _ctl = [[ChatController alloc] initWithUi:self avatar:_avatar apiKey:key model:kModel];
        }
        [self buildUi];
        if (!_ctl) [self notice:@"동작 데이터(motion_data.json)를 찾지 못했어요."];
        else if (![_ctl hasKey]) [self notice:@"오른쪽 위 톱니바퀴(⚙︎)에서 Gemini API 키를 입력해 주세요."];
        else [self notice:[NSString stringWithFormat:@"준비됐어요. 도구 %ld개, 이전 대화 %ld개 복원", (long)_ctl.toolCount, (long)_ctl.restoredCount]];
    }
    return self;
}

- (void)buildUi {
    UIView *h = _host;
    // 말풍선(아바타 위쪽)
    _bubble = [UILabel new];
    _bubble.numberOfLines = 0; _bubble.textAlignment = NSTextAlignmentLeft;
    _bubble.font = [UIFont systemFontOfSize:16 weight:UIFontWeightMedium];
    _bubble.textColor = UIColor.blackColor;
    _bubble.backgroundColor = [UIColor colorWithWhite:1 alpha:0.94];
    _bubble.layer.cornerRadius = 16; _bubble.layer.masksToBounds = YES;
    _bubble.alpha = 0;
    [h addSubview:_bubble];

    // 생각 풍선(구름): 말풍선은 위쪽, 생각 풍선은 그 아래 왼쪽에 놓아 서로 겹치지 않게 한다. 꼬리는 아바타(오른쪽)를 가리킨다.
    _thought = [ThoughtCloudView new];
    _thought.tailRight = YES;
    [h addSubview:_thought];

    // 하단 입력창
    _bar = [UIView new];
    _bar.backgroundColor = [UIColor colorWithWhite:0.08 alpha:0.78];
    _bar.layer.cornerRadius = 22;
    [h addSubview:_bar];
    _field = [UITextField new];
    _field.delegate = self;
    _field.returnKeyType = UIReturnKeySend;
    _field.textColor = UIColor.whiteColor;
    _field.attributedPlaceholder = [[NSAttributedString alloc] initWithString:@"메시지를 입력하세요" attributes:@{NSForegroundColorAttributeName: [UIColor colorWithWhite:1 alpha:0.5]}];
    [_bar addSubview:_field];
    _send = [UIButton buttonWithType:UIButtonTypeSystem];
    [_send setTitle:@"보내기" forState:UIControlStateNormal];
    _send.titleLabel.font = [UIFont systemFontOfSize:16 weight:UIFontWeightSemibold];
    [_send addTarget:self action:@selector(onSend) forControlEvents:UIControlEventTouchUpInside];
    [_bar addSubview:_send];

    // 설정(API 키, 기억 지우기)
    _gearBtn = [UIButton buttonWithType:UIButtonTypeSystem];
    [_gearBtn setTitle:@"⚙︎" forState:UIControlStateNormal];
    _gearBtn.titleLabel.font = [UIFont systemFontOfSize:26];
    _gearBtn.tintColor = UIColor.whiteColor;
    _gearBtn.backgroundColor = [UIColor colorWithWhite:0 alpha:0.35];
    _gearBtn.layer.cornerRadius = 20;
    [_gearBtn addTarget:self action:@selector(onSettings) forControlEvents:UIControlEventTouchUpInside];
    [h addSubview:_gearBtn];

    // 상태 줄
    _status = [UILabel new];
    _status.font = [UIFont systemFontOfSize:12]; _status.textColor = [UIColor colorWithWhite:1 alpha:0.8];
    _status.numberOfLines = 2;
    [h addSubview:_status];

    [NSNotificationCenter.defaultCenter addObserver:self selector:@selector(onKeyboard:) name:UIKeyboardWillChangeFrameNotification object:nil];
    [self layout];
}

- (CGFloat)keyboardInset { return _kbInset; }
static CGFloat _kbInset = 0;
- (void)onKeyboard:(NSNotification *)n {
    CGRect end = [n.userInfo[UIKeyboardFrameEndUserInfoKey] CGRectValue];
    UIView *h = _host; if (!h) return;
    CGRect inView = [h convertRect:[h.window convertRect:end fromWindow:nil] fromView:nil];
    _kbInset = MAX(0, CGRectGetMaxY(h.bounds) - inView.origin.y);
    NSTimeInterval dur = [n.userInfo[UIKeyboardAnimationDurationUserInfoKey] doubleValue];
    [UIView animateWithDuration:dur animations:^{ [self layout]; }];
}

- (void)layout {
    UIView *h = _host; if (!h) return;
    UIEdgeInsets sa = h.safeAreaInsets;
    CGFloat W = h.bounds.size.width, H = h.bounds.size.height;
    CGFloat bottom = MAX(sa.bottom, _kbInset > 0 ? 0 : sa.bottom);
    CGFloat barH = 44, margin = 12;
    CGFloat barY = H - _kbInset - (_kbInset > 0 ? 0 : bottom) - barH - margin;
    _bar.frame = CGRectMake(margin, barY, W - margin * 2, barH);
    _send.frame = CGRectMake(_bar.bounds.size.width - 76, 0, 68, barH);
    _field.frame = CGRectMake(16, 0, _bar.bounds.size.width - 16 - 76, barH);
    _gearBtn.frame = CGRectMake(W - 40 - margin - sa.right, sa.top + 8, 40, 40);
    _status.frame = CGRectMake(margin + sa.left, sa.top + 8, W - 40 - margin * 3 - sa.left - sa.right, 34);
    CGFloat bw = W - margin * 2 - 24;
    CGSize fit = [_bubble sizeThatFits:CGSizeMake(bw - 28, CGFLOAT_MAX)];
    CGFloat bh = MIN(fit.height + 20, H * 0.34);
    _bubble.frame = CGRectMake(margin + 12, sa.top + 58, bw, MAX(bh, 40));
    // 생각 풍선: 말풍선 아래 왼쪽, 화면 폭의 약 3/4 까지만(오른쪽은 아바타 자리)
    CGSize ts = [_thought sizeForMaxWidth:W * 0.76];
    _thought.frame = CGRectMake(margin, sa.top + 58 + 56, ts.width, MIN(ts.height, H * 0.42));
}

// ---- ChatUi ---------------------------------------------------------------------------
- (void)showBubble:(NSString *)text user:(BOOL)user {
    if (_hideBlock) { dispatch_block_cancel(_hideBlock); _hideBlock = nil; }
    _bubble.text = [NSString stringWithFormat:@"  %@  ", text];
    _bubble.backgroundColor = user ? [UIColor colorWithRed:0.82 green:0.92 blue:1 alpha:0.95] : [UIColor colorWithWhite:1 alpha:0.94];
    _bubble.textAlignment = user ? NSTextAlignmentRight : NSTextAlignmentLeft;
    [self layout];
    [UIView animateWithDuration:0.15 animations:^{ self->_bubble.alpha = 1; }];
}
- (void)hideBubbleAfter:(NSTimeInterval)sec {
    if (_hideBlock) dispatch_block_cancel(_hideBlock);
    __weak ChatOverlay *w = self;
    _hideBlock = dispatch_block_create((dispatch_block_flags_t)0, ^{
        ChatOverlay *s = w;            // 약한 참조는 강한 참조로 한 번 받은 뒤에 쓴다
        if (!s) return;
        UILabel *b = s->_bubble;
        [UIView animateWithDuration:0.3 animations:^{ b.alpha = 0; }];
    });
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(sec * NSEC_PER_SEC)), dispatch_get_main_queue(), _hideBlock);
}
- (void)showThought:(NSString *)text kind:(NSString *)kind {
    if (_thoughtHide) { dispatch_block_cancel(_thoughtHide); _thoughtHide = nil; }
    [_thought addKind:kind text:text];
    [self layout];
    [_thought setNeedsDisplay];
}
- (void)endThoughtsAfter:(NSTimeInterval)sec {
    if (_thoughtHide) dispatch_block_cancel(_thoughtHide);
    __weak ChatOverlay *w = self;
    _thoughtHide = dispatch_block_create((dispatch_block_flags_t)0, ^{
        ChatOverlay *s = w;            // 약한 참조는 강한 참조로 한 번 받은 뒤에 쓴다
        if (s) [s->_thought clear];
    });
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(sec * NSEC_PER_SEC)), dispatch_get_main_queue(), _thoughtHide);
}
- (void)clearThoughts {
    if (_thoughtHide) { dispatch_block_cancel(_thoughtHide); _thoughtHide = nil; }
    [_thought clear];
}
- (void)setBusy:(BOOL)busy { _send.enabled = !busy; _send.alpha = busy ? 0.4 : 1.0; }
- (void)notice:(NSString *)msg { _status.text = msg; }

// ---- 동작 -------------------------------------------------------------------------------
- (void)onSend {
    NSString *t = _field.text ?: @"";
    if ([[t stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet] length] == 0) return;
    _field.text = @"";
    [self clearThoughts];                              // 새 질문: 지난 생각은 지우고 새로 시작
    [_ctl ask:t];
}
- (BOOL)textFieldShouldReturn:(UITextField *)tf { [self onSend]; return NO; }

- (UIViewController *)topVC {
    UIViewController *vc = nil;
    for (UIScene *s in UIApplication.sharedApplication.connectedScenes)
        if ([s isKindOfClass:UIWindowScene.class]) for (UIWindow *w in ((UIWindowScene *)s).windows) if (w.isKeyWindow) { vc = w.rootViewController; break; }
    while (vc.presentedViewController) vc = vc.presentedViewController;
    return vc;
}

- (void)onSettings {
    UIAlertController *a = [UIAlertController alertControllerWithTitle:@"설정" message:@"Gemini API 키는 이 폰에만 저장돼요." preferredStyle:UIAlertControllerStyleAlert];
    [a addTextFieldWithConfigurationHandler:^(UITextField *tf) {
        tf.placeholder = @"Gemini API 키"; tf.secureTextEntry = YES;
        tf.autocorrectionType = UITextAutocorrectionTypeNo; tf.autocapitalizationType = UITextAutocapitalizationTypeNone;
    }];
    [a addAction:[UIAlertAction actionWithTitle:@"키 저장" style:UIAlertActionStyleDefault handler:^(UIAlertAction *x) {
        NSString *k = [a.textFields.firstObject.text stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
        if (k.length) { [NSUserDefaults.standardUserDefaults setObject:k forKey:kKeyDefaults]; [self->_ctl setApiKey:k]; [self notice:@"API 키를 저장했어요."]; }
    }]];
    [a addAction:[UIAlertAction actionWithTitle:@"대화 기억 지우기" style:UIAlertActionStyleDestructive handler:^(UIAlertAction *x) { [self->_ctl resetMemory]; [self notice:@"대화 기억을 지웠어요."]; }]];
    [a addAction:[UIAlertAction actionWithTitle:@"닫기" style:UIAlertActionStyleCancel handler:nil]];
    [[self topVC] presentViewController:a animated:YES completion:nil];
}

- (void)tick:(double)dt { [_avatar tick:dt]; }
@end
