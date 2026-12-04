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
@property (nonatomic, strong) NSMutableArray *parts;       // 모델 응답 파트 원본(글 파트 + functionCall 파트, 저장 형식)
@property (nonatomic, strong) NSMutableDictionary<NSNumber *, NSMutableArray *> *calls;   // tool_calls 조각 모음: index → [id, name, arguments]
@property (nonatomic, copy) NSString *streamError;         // 스트림 도중 서버가 보낸 error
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
        _parts = [NSMutableArray array]; _text = [NSMutableString string]; _calls = [NSMutableDictionary dictionary];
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
    if ([o[@"error"] isKindOfClass:NSDictionary.class] || [o[@"detail"] isKindOfClass:NSString.class]) { _streamError = json; return; }
    NSArray *choices = o[@"choices"];
    if (![choices isKindOfClass:NSArray.class] || choices.count == 0) return;
    NSDictionary *delta = [choices[0] isKindOfClass:NSDictionary.class] ? choices[0][@"delta"] : nil;
    if (![delta isKindOfClass:NSDictionary.class]) return;
    id c = delta[@"content"];
    if ([c isKindOfClass:NSString.class] && [(NSString *)c length] > 0) { [_text appendString:c]; if (_onToken) _onToken(c); }
    NSArray *tcs = delta[@"tool_calls"];
    if ([tcs isKindOfClass:NSArray.class]) {
        NSUInteger pos = 0;
        for (NSDictionary *tc in tcs) {
            if (![tc isKindOfClass:NSDictionary.class]) { pos++; continue; }
            NSNumber *idx = [tc[@"index"] isKindOfClass:NSNumber.class] ? tc[@"index"] : @(pos);
            pos++;
            NSMutableArray *slot = _calls[idx];
            if (!slot) { slot = [@[@"", @"", @""] mutableCopy]; _calls[idx] = slot; }
            if ([tc[@"id"] isKindOfClass:NSString.class] && [tc[@"id"] length]) slot[0] = tc[@"id"];
            NSDictionary *fn = [tc[@"function"] isKindOfClass:NSDictionary.class] ? tc[@"function"] : nil;
            if ([fn[@"name"] isKindOfClass:NSString.class]) slot[1] = [slot[1] stringByAppendingString:fn[@"name"]];
            if ([fn[@"arguments"] isKindOfClass:NSString.class]) slot[2] = [slot[2] stringByAppendingString:fn[@"arguments"]];
        }
    }
}
/// 스트림이 끝나면 모은 글과 호출을 저장 형식의 파트 배열로 만든다.
- (void)finish {
    if (_text.length) [_parts addObject:@{@"text": [_text copy]}];
    int n = 0;
    for (NSNumber *k in [_calls.allKeys sortedArrayUsingSelector:@selector(compare:)]) {
        NSArray *slot = _calls[k];
        if ([slot[1] length] == 0) continue;
        NSDictionary *args = @{};
        NSData *ad = [[slot[2] stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet] dataUsingEncoding:NSUTF8StringEncoding];
        if (ad.length) { id j = [NSJSONSerialization JSONObjectWithData:ad options:0 error:nil]; if ([j isKindOfClass:NSDictionary.class]) args = j; }
        NSString *cid = [slot[0] length] ? slot[0] : [NSString stringWithFormat:@"call_%d_%@", ++n, slot[1]];
        [_parts addObject:@{@"functionCall": @{@"name": slot[1], @"args": args, @"id": cid}}];
    }
}
- (void)URLSession:(NSURLSession *)s task:(NSURLSessionTask *)t didCompleteWithError:(NSError *)e {
    _netError = e;
    dispatch_semaphore_signal(_done);
}
@end

@implementation GeminiClient {
    NSString *_model;
    NSURLSession *_session;
    SseTask *_current;
    volatile BOOL _cancelled;
}

/// AI 서버(OpenAI 형식). 키는 내장(노출돼도 무관한 공용 키)이라 사용자가 입력하지 않는다.
NSString *const kAIServerBaseUrl = @"https://peterpeter8585-ai-workflow.hf.space/v1";
NSString *const kAIServerApiKey = @"1234";
NSString *const kAIServerModel = @"google/gemma-4-E4B-it";

- (instancetype)initWithModel:(NSString *)model {
    if ((self = [super init])) { _model = model.length ? [model copy] : kAIServerModel; _baseUrl = kAIServerBaseUrl; _apiKey = kAIServerApiKey; }
    return self;
}

- (void)cancel { _cancelled = YES; [_current.task cancel]; }

+ (NSString *)friendlyErrorForCode:(NSInteger)code body:(NSData *)body {
    NSString *msg = @"";
    id j = body.length ? [NSJSONSerialization JSONObjectWithData:body options:0 error:nil] : nil;
    if ([j isKindOfClass:NSDictionary.class]) {
        if (j[@"detail"]) msg = [NSString stringWithFormat:@"%@", j[@"detail"]];
        else if ([j[@"error"] isKindOfClass:NSDictionary.class]) msg = j[@"error"][@"message"] ?: @"";
        else if ([j[@"message"] isKindOfClass:NSString.class]) msg = j[@"message"];
    } else if (body.length) msg = [[NSString alloc] initWithData:body encoding:NSUTF8StringEncoding] ?: @"";
    NSString *low = msg.lowercaseString;
    NSString *(^shorten)(NSString *) = ^NSString *(NSString *s) { return s.length > 120 ? [[s substringToIndex:120] stringByAppendingString:@"…"] : s; };
    if ([low containsString:@"gpu duration"] || [low containsString:@"zerogpu"] || ([low containsString:@"quota"] && [low containsString:@"gpu"]))
        return @"AI 서버의 무료 GPU 사용 한도에 걸렸어요. 서버 관리자가 한도를 풀거나 잠시 뒤에 다시 시도해야 해요.";
    switch (code) {
        case 401: case 403: return @"AI 서버가 내장 키를 받아 주지 않아요(인증 오류).";
        case 404: return [@"AI 서버에 요청한 모델이 없어요: " stringByAppendingString:shorten(msg)];
        case 429: return @"AI 서버 요청이 너무 많아요. 잠시 뒤에 다시 시도해 주세요.";
        case 400: return [@"요청이 잘못됐어요: " stringByAppendingString:shorten(msg)];
        default:
            if (code >= 500) return [NSString stringWithFormat:@"AI 서버가 오류를 냈어요(HTTP %ld%@). 잠시 뒤에 다시 시도해 주세요.", (long)code, msg.length ? [@": " stringByAppendingString:shorten(msg)] : @""];
            return [NSString stringWithFormat:@"오류 %ld: %@", (long)code, shorten(msg)];
    }
}

/// 저장된 대화(파트 배열)를 OpenAI 메시지 배열로 바꾼다.
/// model 글 → assistant.content, functionCall → assistant.tool_calls(id 가 없으면 만든다), user 의 functionResponse → role:tool(tool_call_id 로 짝),
/// inlineData 이미지/오디오/영상 → image_url(data URI)/input_audio/video_url. 생각(thought) 파트는 보내지 않는다.
+ (NSArray *)openAiMessages:(NSString *)sys history:(NSArray<GeminiMessage *> *)history {
    NSMutableArray *out = [NSMutableArray arrayWithObject:@{@"role": @"system", @"content": sys ?: @""}];
    NSMutableArray<NSString *> *pending = [NSMutableArray array];      // 아직 결과를 받지 못한 호출 id(순서대로)
    int seq = 0;
    for (GeminiMessage *m in history) {
        NSArray *parts = m.rawParts ?: @[@{@"text": m.text ?: @""}];
        BOOL isModel = [m.role isEqualToString:@"model"];
        NSMutableString *text = [NSMutableString string];
        NSMutableArray *content = [NSMutableArray array];
        NSMutableArray *calls = [NSMutableArray array];
        for (NSDictionary *p in parts) {
            if ([p[@"thought"] boolValue] && !p[@"functionCall"]) continue;
            if ([p[@"functionCall"] isKindOfClass:NSDictionary.class]) {
                NSDictionary *fc = p[@"functionCall"];
                NSString *cid = [fc[@"id"] isKindOfClass:NSString.class] && [fc[@"id"] length] ? fc[@"id"] : [NSString stringWithFormat:@"call_%d_%@", ++seq, fc[@"name"] ?: @""];
                [pending addObject:cid];
                NSDictionary *args = [fc[@"args"] isKindOfClass:NSDictionary.class] ? fc[@"args"] : @{};
                NSData *aj = [NSJSONSerialization dataWithJSONObject:args options:0 error:nil];
                [calls addObject:@{@"id": cid, @"type": @"function", @"function": @{@"name": fc[@"name"] ?: @"", @"arguments": aj ? ([[NSString alloc] initWithData:aj encoding:NSUTF8StringEncoding] ?: @"{}") : @"{}"}}];
            } else if ([p[@"functionResponse"] isKindOfClass:NSDictionary.class]) {
                NSDictionary *fr = p[@"functionResponse"];
                NSString *cid = [fr[@"id"] isKindOfClass:NSString.class] && [fr[@"id"] length] ? fr[@"id"] : (pending.count ? pending.firstObject : @"call_x");
                if ([pending containsObject:cid]) [pending removeObject:cid];
                NSDictionary *resp = [fr[@"response"] isKindOfClass:NSDictionary.class] ? fr[@"response"] : @{};
                NSString *r = resp[@"result"] ?: resp[@"error"];
                if (!r) { NSData *d = [NSJSONSerialization dataWithJSONObject:resp options:0 error:nil]; r = d ? [[NSString alloc] initWithData:d encoding:NSUTF8StringEncoding] : @""; }
                [out addObject:@{@"role": @"tool", @"tool_call_id": cid, @"content": r}];
            } else if ([p[@"inlineData"] isKindOfClass:NSDictionary.class]) {
                NSDictionary *d = p[@"inlineData"];
                NSString *mime = d[@"mimeType"] ?: @"application/octet-stream", *data = d[@"data"] ?: @"";
                if ([mime hasPrefix:@"image/"]) [content addObject:@{@"type": @"image_url", @"image_url": @{@"url": [NSString stringWithFormat:@"data:%@;base64,%@", mime, data]}}];
                else if ([mime hasPrefix:@"audio/"]) {
                    NSString *fmt = [mime substringFromIndex:6];
                    if ([fmt isEqualToString:@"mpeg"]) fmt = @"mp3"; else if ([fmt isEqualToString:@"x-wav"]) fmt = @"wav";
                    [content addObject:@{@"type": @"input_audio", @"input_audio": @{@"data": data, @"format": fmt}}];
                } else if ([mime hasPrefix:@"video/"]) [content addObject:@{@"type": @"video_url", @"video_url": @{@"url": [NSString stringWithFormat:@"data:%@;base64,%@", mime, data]}}];
                else [text appendFormat:@"[첨부: %@]", mime];
            } else if ([p[@"text"] isKindOfClass:NSString.class]) {
                if (isModel) [text appendString:p[@"text"]]; else [content addObject:@{@"type": @"text", @"text": p[@"text"]}];
            }
        }
        if (isModel) {
            if (text.length == 0 && calls.count == 0) continue;
            NSMutableDictionary *a = [@{@"role": @"assistant", @"content": text.length ? [text copy] : (id)NSNull.null} mutableCopy];
            if (calls.count) a[@"tool_calls"] = calls;
            [out addObject:a];
        } else if (content.count) {
            BOOL onlyText = YES;
            for (NSDictionary *c in content) if (![c[@"type"] isEqualToString:@"text"]) { onlyText = NO; break; }
            if (onlyText) { NSMutableArray *ts = [NSMutableArray array]; for (NSDictionary *c in content) [ts addObject:c[@"text"]]; [out addObject:@{@"role": @"user", @"content": [ts componentsJoinedByString:@"\n"]}]; }
            else [out addObject:@{@"role": @"user", @"content": content}];
        }
    }
    return out;
}

- (NSData *)buildBody:(NSString *)sys history:(NSArray<GeminiMessage *> *)history tools:(NSArray<id<ChatTool>> *)tools {
    NSMutableDictionary *body = [@{
        @"model": _model, @"stream": @YES, @"temperature": @0.9,
        // 대화용 아바타라 깊은 추론이 필요 없다. 생각 단계를 최소로(서버가 지원하지 않으면 무시된다).
        @"reasoning_effort": @"minimal",
        @"messages": [GeminiClient openAiMessages:sys history:history],
    } mutableCopy];
    if (tools.count) {
        NSMutableArray *arr = [NSMutableArray array];
        for (id<ChatTool> t in tools) {
            NSDictionary *p = t.parameters;
            NSDictionary *params = [p[@"properties"] count] > 0 ? p : @{@"type": @"object", @"properties": @{}};
            [arr addObject:@{@"type": @"function", @"function": @{@"name": t.name, @"description": t.toolDescription, @"parameters": params}}];
        }
        body[@"tools"] = arr;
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
    NSString *base = _baseUrl;
    while ([base hasSuffix:@"/"]) base = [base substringToIndex:base.length - 1];
    NSMutableURLRequest *req = [NSMutableURLRequest requestWithURL:[NSURL URLWithString:[base stringByAppendingString:@"/chat/completions"]]];
    req.HTTPMethod = @"POST";
    req.timeoutInterval = 300;                                       // 서버가 GPU 를 깨우는 동안 첫 응답이 늦을 수 있다
    [req setValue:@"application/json; charset=utf-8" forHTTPHeaderField:@"Content-Type"];
    [req setValue:[@"Bearer " stringByAppendingString:_apiKey] forHTTPHeaderField:@"Authorization"];
    [req setValue:@"text/event-stream" forHTTPHeaderField:@"Accept"];
    req.HTTPBody = [self buildBody:sys history:history tools:tools];

    SseTask *st = [SseTask new];
    st.onToken = onToken;
    NSURLSessionConfiguration *cfg = NSURLSessionConfiguration.ephemeralSessionConfiguration;
    cfg.timeoutIntervalForRequest = 300;
    cfg.timeoutIntervalForResource = 900;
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
        if (c == NSURLErrorTimedOut) *error = @"AI 서버 응답이 너무 오래 걸려요. 서버가 깨어나는 중일 수 있으니 잠시 뒤에 다시 말해 주세요.";
        else if (c == NSURLErrorNotConnectedToInternet || c == NSURLErrorCannotFindHost || c == NSURLErrorCannotConnectToHost || c == NSURLErrorNetworkConnectionLost)
            *error = @"AI 서버에 연결하지 못했어요. 인터넷 연결을 확인해 주세요.";
        else *error = [@"네트워크 오류: " stringByAppendingString:st.netError.localizedDescription];
        return nil;
    }
    if (st.status != 200) { *error = [GeminiClient friendlyErrorForCode:st.status body:st.errBody]; return nil; }
    if (st.streamError) { *error = [GeminiClient friendlyErrorForCode:500 body:[st.streamError dataUsingEncoding:NSUTF8StringEncoding]]; return nil; }
    [st finish];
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
        BOOL transient = [err containsString:@"(HTTP 502"] || [err containsString:@"(HTTP 503"] || [err containsString:@"(HTTP 504"];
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
        NSArray *modelParts = st.parts;                      // 글 파트 + functionCall 파트(이미 합쳐짐)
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
