#import "ChatController.h"
#import "ReactText.h"
#import <QuartzCore/QuartzCore.h>
#include <math.h>
#import "ChatStore.h"
#import "GeminiClient.h"
#import "StreamParser.h"
#import "Tools.h"
#import "MoreTools.h"

const int kChatMaxToolRounds = 40;

@implementation ChatController {
    __weak id<ChatUi> _ui;
    Avatar *_avatar;
    NSString *_model;
    NSString *_systemPrompt;
    ChatStore *_store;
    ConversationManager *_convs;       // 여러 대화 목록·전환·삭제
    id<MediaDecoder> _decoder;
    NSMutableArray<id<ChatTool>> *_tools;
    GeminiClient *_client;
    NSString *_apiKey;
    BOOL _busy;
    volatile BOOL _cancelled;
    NSMutableString *_bubbleText;
    NSTimeInterval _speakEnd;          // 말풍선 읽기 속도 흉내(목소리 대신 글자 수로 표시 시간 계산)
}

- (instancetype)initWithUi:(id<ChatUi>)ui avatar:(Avatar *)avatar apiKey:(NSString *)key model:(NSString *)model {
    if ((self = [super init])) {
        _ui = ui; _avatar = avatar; _apiKey = key ?: @""; _model = model; _bubbleText = [NSMutableString string];
        NSString *path = [NSBundle.mainBundle pathForResource:@"system_prompt" ofType:@"txt"];
        _systemPrompt = path ? [NSString stringWithContentsOfFile:path encoding:NSUTF8StringEncoding error:nil] : nil;
        if (_systemPrompt.length == 0) _systemPrompt = @"당신은 사용자의 폰 화면에 서 있는 Live2D 아바타입니다. 항상 한국어로 짧게 말하세요.";
        NSString *docs = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, YES).firstObject;
        _convs = [[ConversationManager alloc] initWithRoot:[docs stringByAppendingPathComponent:@"history"]];
        [self openCurrentStore];

        _tools = [NSMutableArray array];
        [_tools addObjectsFromArray:[ChatTools fileToolsWithRoot:[docs stringByAppendingPathComponent:@"workspace"]]];
        [_tools addObjectsFromArray:[ChatTools webTools]];
        // 올린 파일 3 + 추가 도구: 대화를 바꿔도 항상 '현재 대화' 의 업로드 폴더를 본다
        __weak ConversationManager *wc = _convs;
        [_tools addObjectsFromArray:[MoreTools uploadToolsWithDir:^NSString *{ ConversationManager *c = wc; return [c filesDirFor:c.currentId]; }]];
        [_tools addObjectsFromArray:[MoreTools moreTools]];
        [_tools addObjectsFromArray:[ChatTools systemTools]];
        [_tools addObjectsFromArray:[ChatTools avatarToolsWith:avatar]];
    }
    return self;
}

#pragma mark - 여러 대화 / 첨부

- (void)openCurrentStore {
    ChatStore *st = [[ChatStore alloc] initWithDir:[_convs folderFor:_convs.currentId]];
    st.decoder = _decoder;
    [st load];
    _store = st;
}
- (id<MediaDecoder>)mediaDecoder { return _decoder; }
- (void)setMediaDecoder:(id<MediaDecoder>)d { _decoder = d; _store.decoder = d; }

- (NSArray<ConvItem *> *)conversations:(NSString *)query { return [_convs search:query]; }
- (NSString *)currentConversationId { return _convs.currentId; }
- (NSString *)currentTitle { ConvItem *x = [_convs itemFor:_convs.currentId]; return x.title ?: @"대화"; }

- (BOOL)newConversation {
    if (_busy) { [_ui notice:@"답하는 중이라 잠시 뒤에 바꿀 수 있어요."]; return NO; }
    [_store save];
    [_convs newConversation:@"새 대화"];
    [self openCurrentStore];
    return YES;
}
- (BOOL)switchConversation:(NSString *)cid {
    if (_busy) { [_ui notice:@"답하는 중이라 잠시 뒤에 바꿀 수 있어요."]; return NO; }
    if ([cid isEqualToString:_convs.currentId]) return NO;
    [_store save];
    if (![_convs switchTo:cid]) return NO;
    [self openCurrentStore];
    return YES;
}
- (BOOL)deleteConversation:(NSString *)cid {
    BOOL cur = [cid isEqualToString:_convs.currentId];
    if (_busy && cur) { [_ui notice:@"답하는 중에는 지금 대화를 지울 수 없어요."]; return NO; }
    BOOL ok = [_convs deleteConversation:cid];
    if (ok && cur) [self openCurrentStore];
    return ok;
}
- (void)renameConversation:(NSString *)cid title:(NSString *)title { [_convs rename:cid title:title]; }

- (NSArray<GeminiMessage *> *)messagesOf:(NSString *)cid {
    if (cid.length == 0 || [cid isEqualToString:_convs.currentId]) return [_store.messages copy];
    ChatStore *st = [[ChatStore alloc] initWithDir:[_convs folderFor:cid]];
    [st load];
    return [st.messages copy];
}

- (NSDictionary *)addUploadFromPath:(NSString *)path displayName:(NSString *)name error:(NSString **)error {
    return [Attachments saveFile:path displayName:name filesDir:[_convs filesDirFor:_convs.currentId] error:error];
}
- (NSDictionary *)addUploadData:(NSData *)data displayName:(NSString *)name error:(NSString **)error {
    return [Attachments saveData:data displayName:name filesDir:[_convs filesDirFor:_convs.currentId] error:error];
}

- (NSInteger)toolCount { return _tools.count; }
- (NSInteger)restoredCount { return _store.messages.count; }
- (BOOL)hasKey { return [[_apiKey stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet] length] > 0; }
- (void)setApiKey:(NSString *)key { _apiKey = [[key ?: @"" stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet] copy]; }
- (BOOL)isBusy { return _busy; }
- (void)resetMemory { [_store clear]; }


- (void)onMain:(dispatch_block_t)b { if (NSThread.isMainThread) b(); else dispatch_async(dispatch_get_main_queue(), b); }

/// 생각 풍선에 한 줄 추가(메인 스레드에서 UI 갱신).
- (void)thought:(NSString *)text kind:(NSString *)kind {
    if (text.length == 0) return;
    [self onMain:^{ if (!self->_cancelled) [self->_ui showThought:text kind:kind]; }];
}

// 한 문장: 이 문장 시작 시점에 동작을 실행하고 말풍선에 이어 붙인다.
- (void)enqueue:(ChatSegment *)s {
    if (s.think) { [self thought:s.text kind:@"think"]; return; }       // [think:...] 는 말하지 않고 생각 풍선에만
    [self onMain:^{
        if (self->_cancelled) return;
        for (ChatAction *a in s.actions) [self->_avatar run:a];
        if (s.text.length == 0) return;
        if (self->_bubbleText.length > 0) [self->_bubbleText appendString:@" "];
        [self->_bubbleText appendString:s.text];
        [self->_ui showBubble:[self->_bubbleText copy] user:NO];
        // 목소리가 아직 없으므로 입 모양은 글자 수에 맞춰 잠깐 움직인다(말하는 느낌). 목소리를 붙이면 그쪽 진폭이 이 값을 대신한다.
        [self->_avatar setSpeaking:YES];
        NSTimeInterval dur = MAX(0.8, MIN(6.0, s.text.length * 0.11));
        self->_speakEnd = MAX(self->_speakEnd, CACurrentMediaTime() + dur);
        [self mouthLoop];
    }];
}

- (void)mouthLoop {
    if (_cancelled) { [_avatar setSpeaking:NO]; return; }
    NSTimeInterval now = CACurrentMediaTime();
    if (now >= _speakEnd) { [_avatar setMouth:0]; [_avatar setSpeaking:NO]; return; }
    // 사인파 두 개를 섞어 자연스럽게 여닫는다
    float m = 0.35f + 0.30f * sinf((float)now * 13.0f) + 0.2f * sinf((float)now * 7.3f + 1.1f);
    [_avatar setMouth:MAX(0.f, MIN(1.f, m))];
    __weak ChatController *w = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(0.03 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{ [w mouthLoop]; });
}

- (void)ask:(NSString *)userText { [self ask:userText atts:nil]; }

- (void)ask:(NSString *)userText atts:(NSArray<NSDictionary *> *)atts {
    BOOL hasAtts = atts.count > 0;
    if ([[userText stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet] length] == 0 && !hasAtts) return;
    if (![self hasKey]) { [_ui notice:@"먼저 Gemini API 키를 입력해 주세요."]; return; }
    if (_busy) { [_ui notice:@"아직 대답하는 중이에요."]; return; }
    _cancelled = NO; _busy = YES;
    [_bubbleText setString:@""]; _speakEnd = 0;
    [_ui setBusy:YES];
    NSString *shown = [[userText stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet] length] == 0
        ? [NSString stringWithFormat:@"(파일 %lu개)", (unsigned long)atts.count] : userText;
    [_ui showBubble:hasAtts ? [NSString stringWithFormat:@"%@  📎%lu", shown, (unsigned long)atts.count] : shown user:YES];
    ChatStore *turnStore = _store;                       // 이 응답이 속한 대화(응답 중에는 전환이 막혀 있지만, 끝까지 같은 저장소에 쓴다)
    NSString *turnId = _convs.currentId;
    [turnStore add:@"user" text:userText ?: @"" atts:atts];
    [_convs touch:turnId count:turnStore.messages.count firstUser:shown];
    [_avatar setExpression:@"thinking" intensity:0.5];

    GeminiClient *client = [[GeminiClient alloc] initWithKey:_apiKey model:_model];
    _client = client;
    StreamParser *parser = [StreamParser new];
    NSMutableString *full = [NSMutableString string];
    NSArray<id<ChatTool>> *tools = [_tools copy];
    NSString *sys = _systemPrompt;

    dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
        NSString *result = nil, *error = nil;
        // 첨부한 영상·PDF 를 프레임·페이지 이미지로 바꾸는 일은 수 초 걸릴 수 있어 메인 스레드가 아니라 여기(작업 스레드)에서 한다
        if (hasAtts) [self thought:@"첨부한 파일을 AI 가 볼 수 있게 준비하고 있어요" kind:@"note"];
        NSMutableArray<GeminiMessage *> *hist = [[turnStore forModel] mutableCopy];
        BOOL ok = [client runWithTools:sys history:hist tools:tools maxRounds:kChatMaxToolRounds
            onToken:^(NSString *t) {
                [full appendString:t];
                for (ChatSegment *s in [parser feed:t]) [self enqueue:s];
            }
            // 도구 사용은 말풍선이 아니라 생각 풍선(구름)에 한국어로 보여 준다
            onToolStart:^(NSString *name, NSDictionary *args) { [self thought:[ReactText describeCall:name args:args] kind:@"act"]; }
            onToolEnd:^(NSString *name, NSString *res) {
                NSString *sum = [ReactText summarizeResult:name content:res];
                if ([sum hasPrefix:@"⚠ "]) [self thought:[sum substringFromIndex:2] kind:@"warn"]; else [self thought:sum kind:@"observe"];
            }
            onNote:^(NSString *msg) {
                [self thought:msg kind:@"note"];
                if ([msg hasSuffix:@"여기서 마무리해요"]) {
                    // 한도에 닿으면 조용히 끝내지 않고 지금까지 알아낸 것을 말하게 한다
                    for (ChatSegment *s in [[StreamParser new] feedAll:@"여기까지 알아본 내용을 정리해서 말씀드릴게요. 더 필요하면 이어서 말씀해 주세요."]) [self enqueue:s];
                }
            }
            result:&result error:&error];
        if (ok) for (ChatSegment *s in [parser flush]) [self enqueue:s];
        NSString *reply = [StreamParser stripTags:full];
        NSString *err = ok ? nil : error;
        [self onMain:^{ [self finishTurn:err reply:reply store:turnStore convId:turnId]; }];
    });
}

- (void)finishTurn:(NSString *)error reply:(NSString *)reply store:(ChatStore *)turnStore convId:(NSString *)turnId {
    _busy = NO;
    [_ui setBusy:NO];
    [_ui endThoughtsAfter:7];                                          // 생각 풍선은 말풍선보다 오래 남겨 읽을 시간을 준다
    if (error) {
        [_ui notice:error];
        [_ui showBubble:error user:NO];
        [_ui hideBubbleAfter:6];
        [_avatar setExpression:@"worried" intensity:0.6];
    }
    if (reply.length > 0) {
        [turnStore add:@"model" text:reply];
        [turnStore save];
        [_convs touch:turnId count:turnStore.messages.count firstUser:nil];
        [self maybeSummarizeAsync:turnStore];
        // 말이 끝나는 시점에 표정을 되돌리고 말풍선을 숨긴다
        NSTimeInterval wait = MAX(0.0, _speakEnd - CACurrentMediaTime()) + 0.3;
        __weak ChatController *w = self;
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(wait * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            ChatController *s = w; if (!s || s->_busy) return;
            [s->_avatar setExpression:@"neutral" intensity:1.0];
            [s->_ui hideBubbleAfter:5];
        });
    } else if (error) {
        [turnStore removeLastIfUser];
        [turnStore save];
        [_convs touch:turnId count:turnStore.messages.count firstUser:nil];
    }
}

- (void)maybeSummarizeAsync:(ChatStore *)store {
    if (![store needsSummary]) return;
    NSString *key = _apiKey, *model = _model;
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
        NSInteger cut = [store summaryCut];
        if (cut <= 0) return;
        NSString *prompt = [NSString stringWithFormat:@"[기존 요약]\n%@\n\n[새 대화]\n%@", store.summary.length ? store.summary : @"(없음)", [store transcriptUpTo:cut]];
        NSString *sys = @"너는 대화 요약기다. '기존 요약'과 '새 대화'를 합쳐 하나의 한국어 요약으로 갱신하라. "
                        "반드시 보존: 사용자 이름/선호/약속/목표, 진행 중인 일, 중요한 결정. 버려도 됨: 인사, 잡담. 간결한 항목으로 최대 3000자. 요약문만 출력.";
        NSString *err = nil;
        NSString *out = [[[GeminiClient alloc] initWithKey:key model:model] streamPlain:sys history:@[[GeminiMessage role:@"user" text:prompt]] error:&err];
        if (out) [store applySummary:out upTo:cut];
    });
}

- (void)stop {
    _cancelled = YES;
    [_client cancel];
    [_avatar setSpeaking:NO];
    _busy = NO;
    [_ui setBusy:NO];
}
@end
