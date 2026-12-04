#import "ChatOverlay.h"
#import "Avatar.h"
#import "ThoughtCloudView.h"
#import "IosMedia.h"
#import "FileReader.h"
#import <PhotosUI/PhotosUI.h>
#import <UniformTypeIdentifiers/UniformTypeIdentifiers.h>

static NSString *const kKeyDefaults = @"gemini_api_key";
static NSString *const kModel = @"gemma-4-26b-a4b-it";

@interface ChatOverlay () <UITextFieldDelegate, UIDocumentPickerDelegate, PHPickerViewControllerDelegate>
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
    UIButton *_send, *_gearBtn, *_attachBtn, *_chatsBtn;
    UIView *_chips;                                  // 보낼 첨부 칩(입력줄 바로 위)
    NSMutableArray<NSDictionary *> *_pending;        // 아직 보내지 않은 첨부 메타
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
            _ctl.mediaDecoder = [IosMedia new];          // 영상 프레임·소리, PDF 페이지
        }
        _pending = [NSMutableArray array];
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
    // 📎 첨부, 💬 대화 목록 (입력줄 왼쪽)
    _attachBtn = [UIButton buttonWithType:UIButtonTypeSystem];
    [_attachBtn setTitle:@"📎" forState:UIControlStateNormal];
    _attachBtn.titleLabel.font = [UIFont systemFontOfSize:20];
    _attachBtn.accessibilityLabel = @"파일 첨부";
    [_attachBtn addTarget:self action:@selector(onAttach) forControlEvents:UIControlEventTouchUpInside];
    [_bar addSubview:_attachBtn];
    _chatsBtn = [UIButton buttonWithType:UIButtonTypeSystem];
    [_chatsBtn setTitle:@"💬" forState:UIControlStateNormal];
    _chatsBtn.titleLabel.font = [UIFont systemFontOfSize:20];
    _chatsBtn.accessibilityLabel = @"대화 목록";
    [_chatsBtn addTarget:self action:@selector(onChats) forControlEvents:UIControlEventTouchUpInside];
    [_bar addSubview:_chatsBtn];
    _chips = [UIView new];
    [h addSubview:_chips];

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
    _attachBtn.frame = CGRectMake(6, 0, 38, barH);
    _chatsBtn.frame = CGRectMake(44, 0, 38, barH);
    _send.frame = CGRectMake(_bar.bounds.size.width - 76, 0, 68, barH);
    _field.frame = CGRectMake(86, 0, _bar.bounds.size.width - 86 - 76, barH);
    [self layoutChipsAbove:barY margin:margin width:W];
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
    BOOL empty = [[t stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet] length] == 0;
    if (empty && _pending.count == 0) return;
    if ([_ctl isBusy]) { [self notice:@"아직 대답하는 중이에요."]; return; }
    NSArray *atts = [_pending copy];
    _field.text = @"";
    [_pending removeAllObjects]; [self renderChips];
    [self clearThoughts];                              // 새 질문: 지난 생각은 지우고 새로 시작
    [_ctl ask:t atts:atts];
}

// ---- 📎 첨부 ----------------------------------------------------------------------------
- (void)onAttach {
    UIAlertController *a = [UIAlertController alertControllerWithTitle:@"파일 첨부" message:@"사진·영상·소리는 AI 가 직접 보고 듣고, 문서는 AI 가 파일 리더로 읽어요." preferredStyle:UIAlertControllerStyleActionSheet];
    [a addAction:[UIAlertAction actionWithTitle:@"사진·영상 보관함" style:UIAlertActionStyleDefault handler:^(UIAlertAction *x) { [self pickPhotos]; }]];
    [a addAction:[UIAlertAction actionWithTitle:@"파일 앱에서 고르기" style:UIAlertActionStyleDefault handler:^(UIAlertAction *x) { [self pickFiles]; }]];
    [a addAction:[UIAlertAction actionWithTitle:@"취소" style:UIAlertActionStyleCancel handler:nil]];
    a.popoverPresentationController.sourceView = _attachBtn;           // 아이패드
    a.popoverPresentationController.sourceRect = _attachBtn.bounds;
    [[self topVC] presentViewController:a animated:YES completion:nil];
}

- (void)pickPhotos {
    PHPickerConfiguration *c = [PHPickerConfiguration new];        // 사진 권한 요청 없이 고른 것만 받는다
    c.selectionLimit = 5;
    c.filter = [PHPickerFilter anyFilterMatchingSubfilters:@[PHPickerFilter.imagesFilter, PHPickerFilter.videosFilter]];
    PHPickerViewController *p = [[PHPickerViewController alloc] initWithConfiguration:c];
    p.delegate = self;
    [[self topVC] presentViewController:p animated:YES completion:nil];
}

- (void)picker:(PHPickerViewController *)picker didFinishPicking:(NSArray<PHPickerResult *> *)results {
    [picker dismissViewControllerAnimated:YES completion:nil];
    for (PHPickerResult *r in results) {
        NSItemProvider *ip = r.itemProvider;
        NSString *type = [ip hasItemConformingToTypeIdentifier:UTTypeMovie.identifier] ? UTTypeMovie.identifier : UTTypeImage.identifier;
        if (![ip hasItemConformingToTypeIdentifier:type]) continue;
        NSString *suggested = ip.suggestedName.length ? ip.suggestedName : @"사진";
        // 파일 표현을 받는다(원본 형식 유지). 콜백 안에서만 유효한 임시 파일이라 바로 대화 폴더로 복사한다.
        [ip loadFileRepresentationForTypeIdentifier:type completionHandler:^(NSURL *url, NSError *e) {
            if (!url) { dispatch_async(dispatch_get_main_queue(), ^{ [self notice:@"사진을 가져오지 못했어요."]; }); return; }
            NSString *ext = url.pathExtension.length ? url.pathExtension : ([type isEqualToString:UTTypeMovie.identifier] ? @"mov" : @"jpg");
            NSString *name = suggested.pathExtension.length ? suggested : [suggested stringByAppendingPathExtension:ext];
            [self addUploadPath:url.path name:name];
        }];
    }
}

- (void)pickFiles {
    UIDocumentPickerViewController *d = [[UIDocumentPickerViewController alloc] initForOpeningContentTypes:@[UTTypeItem] asCopy:YES];
    d.allowsMultipleSelection = YES;
    d.delegate = self;
    [[self topVC] presentViewController:d animated:YES completion:nil];
}

- (void)documentPicker:(UIDocumentPickerViewController *)controller didPickDocumentsAtURLs:(NSArray<NSURL *> *)urls {
    for (NSURL *u in urls) {
        BOOL scoped = [u startAccessingSecurityScopedResource];
        [self addUploadPath:u.path name:u.lastPathComponent];
        if (scoped) [u stopAccessingSecurityScopedResource];
    }
}

/// 대화 폴더로 복사(호출 스레드에서 바로 복사한다: 선택기 임시 파일은 콜백이 끝나면 지워질 수 있다) → 메인에서 칩 추가.
- (void)addUploadPath:(NSString *)path name:(NSString *)name {
    NSString *err = nil;
    NSDictionary *m = [_ctl addUploadFromPath:path displayName:name error:&err];
    dispatch_async(dispatch_get_main_queue(), ^{
        if (!m) { [self notice:err ?: @"파일을 올리지 못했어요."]; return; }
        [self->_pending addObject:m];
        [self renderChips];
        [self notice:[NSString stringWithFormat:@"첨부: %@ (%@)", m[@"name"], [FileReader humanSize:[m[@"size"] longLongValue]]]];
    });
}

static NSString *KindIcon(NSString *kind, NSString *name) {
    if ([kind isEqualToString:@"image"]) return @"🖼";
    if ([kind isEqualToString:@"video"]) return @"🎬";
    if ([kind isEqualToString:@"audio"]) return @"🎵";
    if ([[FileReader ext:name] isEqualToString:@"pdf"]) return @"📕";
    return @"📄";
}

/// 보낼 첨부를 칩으로 보여 준다. 사진은 작은 미리보기, 칩을 누르면 뺀다.
- (void)renderChips {
    for (UIView *v in [_chips.subviews copy]) [v removeFromSuperview];
    for (NSUInteger i = 0; i < _pending.count; i++) {
        NSDictionary *m = _pending[i];
        UIButton *b = [UIButton buttonWithType:UIButtonTypeSystem];
        NSString *name = m[@"name"] ?: @"파일";
        if (name.length > 16) name = [[name substringToIndex:15] stringByAppendingString:@"…"];
        [b setTitle:[NSString stringWithFormat:@" %@ %@  ✕", KindIcon(m[@"kind"], m[@"name"] ?: @""), name] forState:UIControlStateNormal];
        b.titleLabel.font = [UIFont systemFontOfSize:13 weight:UIFontWeightMedium];
        b.tintColor = UIColor.whiteColor;
        b.backgroundColor = [UIColor colorWithWhite:0.15 alpha:0.85];
        b.layer.cornerRadius = 14;
        b.tag = (NSInteger)i;
        b.accessibilityLabel = [NSString stringWithFormat:@"%@ 첨부 빼기", m[@"name"]];
        [b addTarget:self action:@selector(onChipTap:) forControlEvents:UIControlEventTouchUpInside];
        if ([m[@"kind"] isEqualToString:@"image"]) {          // 사진은 미리보기를 왼쪽에
            UIImage *im = [UIImage imageWithContentsOfFile:m[@"path"]];
            if (im) {
                UIImageView *iv = [[UIImageView alloc] initWithImage:im];
                iv.contentMode = UIViewContentModeScaleAspectFill; iv.clipsToBounds = YES; iv.layer.cornerRadius = 10;
                iv.frame = CGRectMake(4, 4, 20, 20); iv.userInteractionEnabled = NO;
                [b addSubview:iv];
                [b setTitle:[NSString stringWithFormat:@"      %@  ✕", name] forState:UIControlStateNormal];
            }
        }
        [_chips addSubview:b];
    }
    [self layout];
}

- (void)onChipTap:(UIButton *)b {
    if (b.tag >= 0 && b.tag < (NSInteger)_pending.count) [_pending removeObjectAtIndex:(NSUInteger)b.tag];
    [self renderChips];
}

- (void)layoutChipsAbove:(CGFloat)barY margin:(CGFloat)margin width:(CGFloat)W {
    CGFloat x = 0, y = 0, rowH = 28, gap = 6, maxW = W - margin * 2;
    for (UIView *v in _chips.subviews) {
        CGSize s = [v sizeThatFits:CGSizeMake(maxW, rowH)];
        CGFloat w = MIN(MAX(s.width + 12, 60), maxW);
        if (x > 0 && x + w > maxW) { x = 0; y += rowH + gap; }
        v.frame = CGRectMake(x, y, w, rowH);
        x += w + gap;
    }
    CGFloat h = _chips.subviews.count ? y + rowH : 0;
    _chips.frame = CGRectMake(margin, barY - h - 8, maxW, h);
}

// ---- 💬 대화 목록 ------------------------------------------------------------------------
- (void)onChats {
    UIAlertController *a = [UIAlertController alertControllerWithTitle:[NSString stringWithFormat:@"대화: %@", [_ctl currentTitle]] message:nil preferredStyle:UIAlertControllerStyleActionSheet];
    [a addAction:[UIAlertAction actionWithTitle:@"＋ 새 대화" style:UIAlertActionStyleDefault handler:^(UIAlertAction *x) {
        if ([self->_ctl newConversation]) { [self->_pending removeAllObjects]; [self renderChips]; [self clearThoughts]; [self notice:@"새 대화를 시작했어요."]; }
    }]];
    NSString *cur = [_ctl currentConversationId];
    NSArray<ConvItem *> *list = [_ctl conversations:@""];
    for (NSUInteger i = 0; i < MIN((NSUInteger)12, list.count); i++) {          // 최근 12개(액션시트가 너무 길지 않게)
        ConvItem *it = list[i];
        BOOL isCur = [it.cid isEqualToString:cur];
        NSString *title = [NSString stringWithFormat:@"%@%@ · %ld개", isCur ? @"✓ " : @"", it.title, (long)it.count];
        [a addAction:[UIAlertAction actionWithTitle:title style:UIAlertActionStyleDefault handler:^(UIAlertAction *x) { [self openConversation:it]; }]];
    }
    if (list.count > 12) [a addAction:[UIAlertAction actionWithTitle:@"🔎 대화 검색…" style:UIAlertActionStyleDefault handler:^(UIAlertAction *x) { [self searchChats]; }]];
    [a addAction:[UIAlertAction actionWithTitle:@"닫기" style:UIAlertActionStyleCancel handler:nil]];
    a.popoverPresentationController.sourceView = _chatsBtn;
    a.popoverPresentationController.sourceRect = _chatsBtn.bounds;
    [[self topVC] presentViewController:a animated:YES completion:nil];
}

/// 대화 하나: 열기 / 이름 바꾸기 / 지우기
- (void)openConversation:(ConvItem *)it {
    UIAlertController *a = [UIAlertController alertControllerWithTitle:it.title message:[NSString stringWithFormat:@"%@ 수정 · 메시지 %ld개", it.updated ?: @"", (long)it.count] preferredStyle:UIAlertControllerStyleAlert];
    [a addAction:[UIAlertAction actionWithTitle:@"이 대화로 바꾸기" style:UIAlertActionStyleDefault handler:^(UIAlertAction *x) {
        if ([self->_ctl switchConversation:it.cid]) {
            [self->_pending removeAllObjects]; [self renderChips]; [self clearThoughts];
            GeminiMessage *last = [self->_ctl messagesOf:@""].lastObject;
            [self notice:[NSString stringWithFormat:@"'%@' 대화로 바꿨어요.", it.title]];
            if (last.text.length) { [self showBubble:last.text user:[last.role isEqualToString:@"user"]]; [self hideBubbleAfter:4]; }
        }
    }]];
    [a addAction:[UIAlertAction actionWithTitle:@"이름 바꾸기" style:UIAlertActionStyleDefault handler:^(UIAlertAction *x) { [self renameConversation:it]; }]];
    [a addAction:[UIAlertAction actionWithTitle:@"지우기" style:UIAlertActionStyleDestructive handler:^(UIAlertAction *x) {
        UIAlertController *c = [UIAlertController alertControllerWithTitle:@"대화를 지울까요?" message:@"대화 기록과 올린 파일이 모두 지워져요." preferredStyle:UIAlertControllerStyleAlert];
        [c addAction:[UIAlertAction actionWithTitle:@"지우기" style:UIAlertActionStyleDestructive handler:^(UIAlertAction *y) {
            if ([self->_ctl deleteConversation:it.cid]) [self notice:[NSString stringWithFormat:@"'%@' 대화를 지웠어요.", it.title]];
        }]];
        [c addAction:[UIAlertAction actionWithTitle:@"취소" style:UIAlertActionStyleCancel handler:nil]];
        [[self topVC] presentViewController:c animated:YES completion:nil];
    }]];
    [a addAction:[UIAlertAction actionWithTitle:@"닫기" style:UIAlertActionStyleCancel handler:nil]];
    [[self topVC] presentViewController:a animated:YES completion:nil];
}

- (void)renameConversation:(ConvItem *)it {
    UIAlertController *a = [UIAlertController alertControllerWithTitle:@"대화 이름" message:nil preferredStyle:UIAlertControllerStyleAlert];
    [a addTextFieldWithConfigurationHandler:^(UITextField *tf) { tf.text = it.title; tf.clearButtonMode = UITextFieldViewModeWhileEditing; }];
    [a addAction:[UIAlertAction actionWithTitle:@"저장" style:UIAlertActionStyleDefault handler:^(UIAlertAction *x) {
        [self->_ctl renameConversation:it.cid title:a.textFields.firstObject.text];
    }]];
    [a addAction:[UIAlertAction actionWithTitle:@"취소" style:UIAlertActionStyleCancel handler:nil]];
    [[self topVC] presentViewController:a animated:YES completion:nil];
}

- (void)searchChats {
    UIAlertController *a = [UIAlertController alertControllerWithTitle:@"대화 검색" message:@"제목과 내용에서 찾아요." preferredStyle:UIAlertControllerStyleAlert];
    [a addTextFieldWithConfigurationHandler:^(UITextField *tf) { tf.placeholder = @"찾을 말"; }];
    [a addAction:[UIAlertAction actionWithTitle:@"찾기" style:UIAlertActionStyleDefault handler:^(UIAlertAction *x) {
        NSArray<ConvItem *> *found = [self->_ctl conversations:a.textFields.firstObject.text];
        UIAlertController *r = [UIAlertController alertControllerWithTitle:[NSString stringWithFormat:@"%lu개 찾음", (unsigned long)found.count] message:nil preferredStyle:UIAlertControllerStyleActionSheet];
        for (NSUInteger i = 0; i < MIN((NSUInteger)15, found.count); i++) {
            ConvItem *it = found[i];
            [r addAction:[UIAlertAction actionWithTitle:it.title style:UIAlertActionStyleDefault handler:^(UIAlertAction *y) { [self openConversation:it]; }]];
        }
        [r addAction:[UIAlertAction actionWithTitle:@"닫기" style:UIAlertActionStyleCancel handler:nil]];
        r.popoverPresentationController.sourceView = self->_chatsBtn;
        r.popoverPresentationController.sourceRect = self->_chatsBtn.bounds;
        [[self topVC] presentViewController:r animated:YES completion:nil];
    }]];
    [a addAction:[UIAlertAction actionWithTitle:@"취소" style:UIAlertActionStyleCancel handler:nil]];
    [[self topVC] presentViewController:a animated:YES completion:nil];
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
    [a addAction:[UIAlertAction actionWithTitle:@"지금 대화 기억 지우기" style:UIAlertActionStyleDestructive handler:^(UIAlertAction *x) { [self->_ctl resetMemory]; [self notice:@"지금 대화의 기억을 지웠어요."]; }]];
    [a addAction:[UIAlertAction actionWithTitle:@"닫기" style:UIAlertActionStyleCancel handler:nil]];
    [[self topVC] presentViewController:a animated:YES completion:nil];
}

- (void)tick:(double)dt { [_avatar tick:dt]; }
@end
