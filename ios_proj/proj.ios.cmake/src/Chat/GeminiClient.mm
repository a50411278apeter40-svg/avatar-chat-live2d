#import "GeminiClient.h"

@implementation GeminiMessage
- (instancetype)init { if ((self = [super init])) _atts = [NSMutableArray array]; return self; }
+ (instancetype)role:(NSString *)role text:(NSString *)text { GeminiMessage *m = [GeminiMessage new]; m.role = role; m.text = text; return m; }
+ (instancetype)role:(NSString *)role parts:(NSArray *)parts { GeminiMessage *m = [GeminiMessage new]; m.role = role; m.text = @""; m.rawParts = parts; return m; }
@end

// 한 번의 스트리밍 요청을 처리하는 델리게이트. SSE 줄을 모아 파트를 만든다.
@interface SseTask : NSObject <NSURLSessionDataDelegate>
@property (nonatomic, strong) NSMutableData *lineBuf;
@property (nonatomic, strong) NSMutableData *errBody;
@property (nonatomic) NSInteger status;
@property (nonatomic, strong) NSMutableArray *parts;       // 모델 응답 파트 원본
@property (nonatomic, strong) NSMutableString *text;
@property (nonatomic, copy) NSString *blocked;
@property (nonatomic, copy) void (^onToken)(NSString *);
@property (nonatomic, strong) dispatch_semaphore_t done;
@property (nonatomic, strong) NSError *netError;
@property (nonatomic, strong) NSURLSessionDataTask *task;
@end

@implementation SseTask
- (instancetype)init {
    if ((self = [super init])) {
        _lineBuf = [NSMutableData data]; _errBody = [NSMutableData data];
        _parts = [NSMutableArray array]; _text = [NSMutableString string];
        _done = dispatch_semaphore_create(0);
    }
    return self;
}
- (void)URLSession:(NSURLSession *)s dataTask:(NSURLSessionDataTask *)t didReceiveResponse:(NSURLResponse *)r completionHandler:(void (^)(NSURLSessionResponseDisposition))h {
    _status = [(NSHTTPURLResponse *)r statusCode];
    h(NSURLSessionResponseAllow);
}
- (void)URLSession:(NSURLSession *)s dataTask:(NSURLSessionDataTask *)t didReceiveData:(NSData *)data {
    if (_status != 200) { [_errBody appendData:data]; return; }
    [_lineBuf appendData:data];
    // 줄 단위로 처리(UTF-8 이 조각 경계에서 잘리지 않도록 바이트로 줄바꿈을 찾는다)
    while (YES) {
        const uint8_t *b = (const uint8_t *)_lineBuf.bytes;
        NSUInteger n = _lineBuf.length, nl = NSNotFound;
        for (NSUInteger i = 0; i < n; i++) if (b[i] == '\n') { nl = i; break; }
        if (nl == NSNotFound) break;
        NSString *line = [[NSString alloc] initWithBytes:b length:nl encoding:NSUTF8StringEncoding];
        [_lineBuf replaceBytesInRange:NSMakeRange(0, nl + 1) withBytes:NULL length:0];
        if (line) [self handleLine:[line stringByTrimmingCharactersInSet:NSCharacterSet.newlineCharacterSet]];
    }
}
- (void)handleLine:(NSString *)line {
    if (![line hasPrefix:@"data:"]) return;
    NSString *json = [[line substringFromIndex:5] stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
    if (json.length == 0 || [json isEqualToString:@"[DONE]"]) return;
    NSDictionary *o = [NSJSONSerialization JSONObjectWithData:[json dataUsingEncoding:NSUTF8StringEncoding] options:0 error:nil];
    if (![o isKindOfClass:NSDictionary.class]) return;
    NSArray *cands = o[@"candidates"];
    if (![cands isKindOfClass:NSArray.class] || cands.count == 0) {
        NSDictionary *fb = o[@"promptFeedback"];
        if ([fb isKindOfClass:NSDictionary.class] && fb[@"blockReason"]) _blocked = fb[@"blockReason"];
        return;
    }
    NSDictionary *content = cands[0][@"content"];
    NSArray *ps = [content isKindOfClass:NSDictionary.class] ? content[@"parts"] : nil;
    if (![ps isKindOfClass:NSArray.class]) return;
    for (NSDictionary *part in ps) {
        [_parts addObject:part];
        BOOL thought = [part[@"thought"] boolValue];
        NSString *t = part[@"text"];
        if (t.length > 0 && !thought) { [_text appendString:t]; if (_onToken) _onToken(t); }
    }
}
- (void)URLSession:(NSURLSession *)s task:(NSURLSessionTask *)t didCompleteWithError:(NSError *)e {
    _netError = e;
    dispatch_semaphore_signal(_done);
}
@end

@implementation GeminiClient {
    NSString *_key, *_model;
    NSURLSession *_session;
    SseTask *_current;
    volatile BOOL _cancelled;
}

- (instancetype)initWithKey:(NSString *)key model:(NSString *)model {
    if ((self = [super init])) { _key = [key copy]; _model = [model copy]; _baseUrl = @"https://generativelanguage.googleapis.com"; }
    return self;
}

- (void)cancel { _cancelled = YES; [_current.task cancel]; }

+ (NSString *)friendlyErrorForCode:(NSInteger)code body:(NSData *)body {
    NSString *msg = @"";
    id j = body.length ? [NSJSONSerialization JSONObjectWithData:body options:0 error:nil] : nil;
    if ([j isKindOfClass:NSDictionary.class] && [j[@"error"] isKindOfClass:NSDictionary.class]) msg = j[@"error"][@"message"] ?: @"";
    NSString *(^shorten)(NSString *) = ^NSString *(NSString *s) { return s.length > 120 ? [[s substringToIndex:120] stringByAppendingString:@"…"] : s; };
    switch (code) {
        case 400: return [msg containsString:@"API key"] ? @"API 키가 올바르지 않아요. 키를 다시 확인해 주세요." : [@"요청이 잘못됐어요: " stringByAppendingString:shorten(msg)];
        case 401: case 403: return @"API 키가 거부됐어요. 키가 맞는지, 사용 설정이 되어 있는지 확인해 주세요.";
        case 404: return [@"모델을 찾을 수 없어요. 모델 이름을 확인해 주세요: " stringByAppendingString:shorten(msg)];
        case 429: return @"요청이 너무 많거나 무료 한도를 넘었어요. 잠시 뒤에 다시 해 보세요.";
        default:
            if (code >= 500) return [NSString stringWithFormat:@"Gemini 서버에 문제가 있어요(HTTP %ld%@). 잠시 뒤에 다시 해 보세요.", (long)code, msg.length ? [@": " stringByAppendingString:shorten(msg)] : @""];
            return [NSString stringWithFormat:@"오류 %ld: %@", (long)code, shorten(msg)];
    }
}

- (NSData *)buildBody:(NSString *)sys history:(NSArray<GeminiMessage *> *)history tools:(NSArray<id<ChatTool>> *)tools {
    NSMutableArray *contents = [NSMutableArray array];
    for (GeminiMessage *m in history) {
        NSArray *parts = m.rawParts ?: @[@{@"text": m.text ?: @""}];
        [contents addObject:@{@"role": m.role, @"parts": parts}];
    }
    NSMutableDictionary *body = [@{
        @"systemInstruction": @{@"parts": @[@{@"text": sys}]},
        @"contents": contents,
        // 대화용 아바타라 깊은 추론이 필요 없다. 생각 단계를 최소로 줄여 첫 글자가 나오기까지의 지연을 줄인다.
        @"generationConfig": @{@"temperature": @0.9, @"thinkingConfig": @{@"thinkingLevel": @"minimal"}},
    } mutableCopy];
    if (tools.count) {
        NSMutableArray *decls = [NSMutableArray array];
        for (id<ChatTool> t in tools) {
            NSMutableDictionary *d = [@{@"name": t.name, @"description": t.toolDescription} mutableCopy];
            NSDictionary *p = t.parameters;
            if ([p[@"properties"] count] > 0) d[@"parameters"] = p;
            [decls addObject:d];
        }
        body[@"tools"] = @[@{@"functionDeclarations": decls}];
    }
    return [NSJSONSerialization dataWithJSONObject:body options:0 error:nil];
}

/// 스트리밍으로 잘게 나뉜 텍스트 파트를 이어 붙인다. 서명(thoughtSignature)이 달린 파트와 함수 호출 파트는 그대로 둔다.
+ (NSArray *)mergeTextParts:(NSArray *)parts {
    NSMutableArray *out = [NSMutableArray array];
    NSMutableDictionary *pending = nil;
    for (NSDictionary *p in parts) {
        BOOL plain = p[@"text"] && ![p[@"thought"] boolValue] && !p[@"functionCall"];
        if (plain) {
            if (pending) {
                pending[@"text"] = [pending[@"text"] stringByAppendingString:p[@"text"]];
                for (NSString *k in p) if (![k isEqualToString:@"text"]) pending[k] = p[k];      // 뒤 조각에 붙은 서명을 합친 파트가 갖게 한다
            } else pending = [p mutableCopy];
        } else {
            if (pending) { [out addObject:pending]; pending = nil; }
            [out addObject:p];
        }
    }
    if (pending) [out addObject:pending];
    return out;
}

// 한 번의 스트리밍 호출. 성공하면 task 를 채워 돌려준다.
- (SseTask *)streamOnce:(NSString *)sys history:(NSArray *)history tools:(NSArray *)tools onToken:(void (^)(NSString *))onToken error:(NSString **)error {
    _cancelled = NO;
    NSString *url = [NSString stringWithFormat:@"%@/v1beta/models/%@:streamGenerateContent?alt=sse", _baseUrl, _model];
    NSMutableURLRequest *req = [NSMutableURLRequest requestWithURL:[NSURL URLWithString:url]];
    req.HTTPMethod = @"POST";
    req.timeoutInterval = 90;
    [req setValue:@"application/json; charset=utf-8" forHTTPHeaderField:@"Content-Type"];
    [req setValue:_key forHTTPHeaderField:@"x-goog-api-key"];       // 키는 URL 이 아니라 헤더로 보낸다(로그 유출 방지)
    req.HTTPBody = [self buildBody:sys history:history tools:tools];

    SseTask *st = [SseTask new];
    st.onToken = onToken;
    NSURLSessionConfiguration *cfg = NSURLSessionConfiguration.ephemeralSessionConfiguration;
    cfg.timeoutIntervalForRequest = 90;
    NSURLSession *session = [NSURLSession sessionWithConfiguration:cfg delegate:st delegateQueue:nil];
    st.task = [session dataTaskWithRequest:req];
    _current = st; _session = session;
    [st.task resume];
    dispatch_semaphore_wait(st.done, DISPATCH_TIME_FOREVER);
    [session finishTasksAndInvalidate];
    _current = nil;

    if (_cancelled) return st;
    if (st.netError) {
        NSInteger c = st.netError.code;
        if (c == NSURLErrorNotConnectedToInternet || c == NSURLErrorTimedOut || c == NSURLErrorCannotFindHost || c == NSURLErrorCannotConnectToHost || c == NSURLErrorNetworkConnectionLost)
            *error = @"인터넷에 연결할 수 없어요. 네트워크를 확인해 주세요.";
        else *error = [@"네트워크 오류: " stringByAppendingString:st.netError.localizedDescription];
        return nil;
    }
    if (st.status != 200) { *error = [GeminiClient friendlyErrorForCode:st.status body:st.errBody]; return nil; }
    if (st.blocked) { *error = [NSString stringWithFormat:@"안전 정책 때문에 답할 수 없는 요청이에요. (%@)", st.blocked]; return nil; }
    return st;
}

// 5xx 는 최대 3번까지 자동 재시도한다.
- (SseTask *)streamTurn:(NSString *)sys history:(NSArray *)history tools:(NSArray *)tools onToken:(void (^)(NSString *))onToken error:(NSString **)error {
    NSString *last = nil;
    for (int attempt = 0; attempt < 3; attempt++) {
        NSString *err = nil;
        SseTask *st = [self streamOnce:sys history:history tools:tools onToken:onToken error:&err];
        if (st) return st;
        last = err;
        BOOL transient = [err containsString:@"(HTTP 500"] || [err containsString:@"(HTTP 502"] || [err containsString:@"(HTTP 503"] || [err containsString:@"(HTTP 504"];
        if (!transient || _cancelled || attempt == 2) break;
        [NSThread sleepForTimeInterval:1.5 * (attempt + 1)];
    }
    *error = last;
    return nil;
}

const int kReactRepeatLimit = 3;

- (BOOL)runWithTools:(NSString *)sys history:(NSMutableArray<GeminiMessage *> *)history tools:(NSArray<id<ChatTool>> *)tools maxRounds:(int)maxRounds
             onToken:(void (^)(NSString *))onToken onToolStart:(void (^)(NSString *, NSDictionary *))onToolStart
           onToolEnd:(void (^)(NSString *, NSString *))onToolEnd onNote:(void (^)(NSString *))onNote
              result:(NSString **)result error:(NSString **)error {
    NSMutableString *all = [NSMutableString string];
    NSMutableDictionary<NSString *, id<ChatTool>> *byName = [NSMutableDictionary dictionary];
    for (id<ChatTool> t in tools) byName[t.name] = t;
    NSMutableArray<NSString *> *recent = [NSMutableArray array];          // 같은 호출 반복 감지
    for (int round = 0; round < maxRounds; round++) {
        NSString *err = nil;
        SseTask *st = [self streamTurn:sys history:history tools:tools onToken:onToken error:&err];
        if (!st) { if (_cancelled) { *result = all; return YES; } *error = err; *result = all; return NO; }
        [all appendString:st.text];
        NSArray *modelParts = [GeminiClient mergeTextParts:st.parts];
        NSMutableArray<NSDictionary *> *calls = [NSMutableArray array];
        for (NSDictionary *p in modelParts) if ([p[@"functionCall"] isKindOfClass:NSDictionary.class]) [calls addObject:p[@"functionCall"]];
        if (calls.count == 0) { *result = all; return YES; }
        // 모델 파트 원본(함수 호출 + 서명)을 그대로 대화에 추가
        [history addObject:[GeminiMessage role:@"model" parts:modelParts]];
        NSMutableArray *responses = [NSMutableArray array];
        // 한 번에 여러 도구를 동시에 부를 수 있다. 모두 실행한 결과를 한꺼번에 돌려주고, 모델이 보고 또 부를 수 있다(연속 호출).
        if (calls.count > 1 && onNote) onNote([NSString stringWithFormat:@"도구 %lu개를 한꺼번에 써요", (unsigned long)calls.count]);
        for (NSDictionary *fc in calls) {
            if (_cancelled) break;
            NSString *name = fc[@"name"] ?: @"";
            NSDictionary *args = [fc[@"args"] isKindOfClass:NSDictionary.class] ? fc[@"args"] : @{};
            if (onToolStart) onToolStart(name, args);
            NSData *aj = [NSJSONSerialization dataWithJSONObject:args options:NSJSONWritingSortedKeys error:nil];
            NSString *sig = [NSString stringWithFormat:@"%@|%@", name, aj ? [[NSString alloc] initWithData:aj encoding:NSUTF8StringEncoding] : @""];
            [recent addObject:sig];
            BOOL repeated = recent.count >= (NSUInteger)kReactRepeatLimit;
            for (int k = 1; repeated && k <= kReactRepeatLimit; k++) if (![recent[recent.count - k] isEqualToString:sig]) repeated = NO;
            NSString *res;
            id<ChatTool> t = byName[name];
            if (repeated) {
                res = [NSString stringWithFormat:@"경고: 같은 도구(%@)를 같은 인자로 %d번 연속 불렀어요. 같은 결과만 나와요. 다른 도구나 다른 인자로 바꿔서 시도하거나, 지금까지 알아낸 것으로 사용자에게 답하세요.", name, kReactRepeatLimit];
                if (onNote) onNote(@"같은 방법이 반복돼서 다른 방법을 찾아요");
            } else if (!t) res = [NSString stringWithFormat:@"오류: 알 수 없는 도구 '%@'", name];
            else {
                @try { res = [t run:args]; }
                @catch (NSException *e) { res = [NSString stringWithFormat:@"오류: %@: %@", e.name, e.reason ?: @""]; }
            }
            if (!res) res = @"";
            if (res.length > 12000) res = [[res substringToIndex:12000] stringByAppendingString:@"\n...(너무 길어 잘렸어요)"];
            if (onToolEnd) onToolEnd(name, res);
            NSMutableDictionary *fr = [@{@"name": name, @"response": @{[res hasPrefix:@"오류"] ? @"error" : @"result": res}} mutableCopy];
            if (fc[@"id"]) fr[@"id"] = fc[@"id"];
            [responses addObject:@{@"functionResponse": fr}];
        }
        [history addObject:[GeminiMessage role:@"user" parts:responses]];
        if (_cancelled) break;
        if (round == maxRounds - 1 && onNote) onNote([NSString stringWithFormat:@"도구를 %d번 써서 여기서 마무리해요", maxRounds]);
    }
    *result = all;
    return YES;
}

- (NSString *)streamPlain:(NSString *)sys history:(NSArray<GeminiMessage *> *)history error:(NSString **)error {
    SseTask *st = [self streamTurn:sys history:history tools:nil onToken:nil error:error];
    return st ? st.text : nil;
}
@end
