#import "ChatStore.h"

static const NSInteger kMaxChars = 24000;   // 이 길이를 넘으면 오래된 대화를 요약으로 접는다
static const NSInteger kKeepTurns = 4;      // 요약하지 않고 원문 유지할 최근 사용자 발화 수

@implementation ChatStore {
    NSString *_dir, *_log, *_state;
    NSMutableArray<GeminiMessage *> *_messages;
}
- (NSMutableArray<GeminiMessage *> *)messages { return _messages; }
+ (NSInteger)keepAttTurns { return 2; }

/// 저장된 한 줄({role,text,atts?}) 에서 메시지를 만든다.
+ (GeminiMessage *)messageFrom:(NSDictionary *)m {
    GeminiMessage *g = [GeminiMessage role:m[@"role"] text:m[@"text"]];
    if ([m[@"atts"] isKindOfClass:NSArray.class]) for (id x in m[@"atts"]) if ([x isKindOfClass:NSDictionary.class]) [g.atts addObject:x];
    return g;
}

- (instancetype)initWithDir:(NSString *)dir {
    if ((self = [super init])) {
        _dir = dir; _summary = @""; _messages = [NSMutableArray array];
        [NSFileManager.defaultManager createDirectoryAtPath:dir withIntermediateDirectories:YES attributes:nil error:nil];
        _log = [dir stringByAppendingPathComponent:@"log.jsonl"];
        _state = [dir stringByAppendingPathComponent:@"state.json"];
    }
    return self;
}

- (void)load {
    @synchronized (self) {
        [_messages removeAllObjects]; _summary = @"";
        NSData *d = [NSData dataWithContentsOfFile:_state];
        if (d) {
            NSDictionary *o = [NSJSONSerialization JSONObjectWithData:d options:0 error:nil];
            if ([o isKindOfClass:NSDictionary.class]) {
                _summary = o[@"summary"] ?: @"";
                for (NSDictionary *m in o[@"messages"]) if (m[@"role"] && m[@"text"]) [_messages addObject:[ChatStore messageFrom:m]];
                [self normalize];
                return;
            }
        }
        [self recoverFromLog];     // state 가 없거나 깨졌으면 로그에서 복구
    }
}

- (void)recoverFromLog {
    NSString *all = [NSString stringWithContentsOfFile:_log encoding:NSUTF8StringEncoding error:nil];
    if (!all) return;
    NSMutableArray<GeminiMessage *> *list = [NSMutableArray array];
    for (NSString *ln in [all componentsSeparatedByString:@"\n"]) {
        if (!ln.length) continue;
        NSDictionary *m = [NSJSONSerialization JSONObjectWithData:[ln dataUsingEncoding:NSUTF8StringEncoding] options:0 error:nil];
        if ([m isKindOfClass:NSDictionary.class] && m[@"role"] && m[@"text"]) [list addObject:[ChatStore messageFrom:m]];
    }
    NSInteger from = MAX(0, (NSInteger)list.count - 40);
    [_messages addObjectsFromArray:[list subarrayWithRange:NSMakeRange(from, list.count - from)]];
    [self normalize];
}

/// Gemini 는 'user 로 시작하고 user/model 이 번갈아' 와야 한다. 어긋난 부분을 정리한다.
- (void)normalize {
    NSMutableArray<GeminiMessage *> *out = [NSMutableArray array];
    for (GeminiMessage *m in _messages) {
        if ([[m.text stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet] length] == 0 && m.atts.count == 0) continue;
        if (out.count == 0) { if (![m.role isEqualToString:@"user"]) continue; [out addObject:m]; continue; }
        GeminiMessage *last = out.lastObject;
        if ([last.role isEqualToString:m.role]) {      // 같은 역할이 연속이면 합친다(첨부도 함께)
            GeminiMessage *merged = [GeminiMessage role:m.role text:[NSString stringWithFormat:@"%@\n%@", last.text, m.text]];
            [merged.atts addObjectsFromArray:last.atts]; [merged.atts addObjectsFromArray:m.atts];
            [out replaceObjectAtIndex:out.count - 1 withObject:merged];
        }
        else [out addObject:m];
    }
    [_messages setArray:out];
}

- (void)add:(NSString *)role text:(NSString *)text { [self add:role text:text atts:nil]; }

- (void)add:(NSString *)role text:(NSString *)text atts:(NSArray<NSDictionary *> *)atts {
    @synchronized (self) {
        GeminiMessage *gm = [GeminiMessage role:role text:text];
        if (atts) [gm.atts addObjectsFromArray:atts];
        [_messages addObject:gm];
        NSMutableDictionary *rec = [@{@"t": @((long long)(NSDate.date.timeIntervalSince1970 * 1000)), @"role": role, @"text": text} mutableCopy];
        if (atts.count) rec[@"atts"] = atts;
        NSData *j = [NSJSONSerialization dataWithJSONObject:rec options:0 error:nil];
        if (!j) return;
        NSMutableData *line = [j mutableCopy]; [line appendBytes:"\n" length:1];
        NSFileHandle *h = [NSFileHandle fileHandleForWritingAtPath:_log];
        if (!h) { [line writeToFile:_log atomically:YES]; return; }
        [h seekToEndOfFile]; [h writeData:line]; [h closeFile];
    }
}

- (void)save {
    @synchronized (self) {
        NSMutableArray *a = [NSMutableArray array];
        for (GeminiMessage *m in _messages) {
            NSMutableDictionary *o = [@{@"role": m.role, @"text": m.text} mutableCopy];
            if (m.atts.count) o[@"atts"] = m.atts;
            [a addObject:o];
        }
        NSData *j = [NSJSONSerialization dataWithJSONObject:@{@"summary": _summary ?: @"", @"messages": a} options:0 error:nil];
        [j writeToFile:_state atomically:YES];      // atomically: 임시 파일에 쓴 뒤 교체
    }
}

- (NSInteger)chars { NSInteger n = _summary.length; for (GeminiMessage *m in _messages) n += m.text.length; return n; }

/// 모델에 보낼 대화: 요약이 있으면 맨 앞에 요약 한 쌍(user/model)을 붙인다.
- (NSArray<GeminiMessage *> *)forModel {
    @synchronized (self) {
        NSMutableArray *out = [NSMutableArray array];
        if (_summary.length) {
            [out addObject:[GeminiMessage role:@"user" text:[@"[이전 대화 요약]\n" stringByAppendingString:_summary]]];
            [out addObject:[GeminiMessage role:@"model" text:@"네, 이전 대화 내용을 기억하고 있어요."]];
        }
        // 첨부가 있는 사용자 메시지 중 가장 최근 N개만 실제 내용(이미지·소리 등)을 보낸다.
        // 오래된 것은 '이름만 있는 글자'로 줄여, 긴 대화에서 요청이 계속 커지지 않게 한다. AI 는 필요하면 도구로 다시 읽는다.
        NSInteger withAtts = 0;
        for (GeminiMessage *m in _messages) if ([m.role isEqualToString:@"user"] && m.atts.count) withAtts++;
        NSInteger seen = 0;
        for (GeminiMessage *m in _messages) {
            if (m.atts.count == 0 || ![m.role isEqualToString:@"user"]) { [out addObject:m]; continue; }
            seen++;
            if (withAtts - seen < [ChatStore keepAttTurns]) {
                [out addObject:[GeminiMessage role:m.role parts:[Attachments messageParts:m.text atts:m.atts decoder:self.decoder]]];
            } else {
                NSMutableString *sb = [NSMutableString stringWithString:m.text ?: @""];
                [sb appendString:@"\n[예전에 올린 파일:"];
                for (NSDictionary *a in m.atts) [sb appendFormat:@" %@", [Attachments describe:a]];
                [sb appendString:@" — 내용이 필요하면 read_uploaded_file 도구로 다시 읽을 수 있어요]"];
                [out addObject:[GeminiMessage role:m.role text:sb]];
            }
        }
        return out;
    }
}

- (BOOL)needsSummary {
    @synchronized (self) {
        NSInteger users = 0; for (GeminiMessage *m in _messages) if ([m.role isEqualToString:@"user"]) users++;
        return [self chars] > kMaxChars && users > kKeepTurns;
    }
}

/// 요약 대상(오래된 부분)의 경계 인덱스. 경계는 항상 user 발화 앞이다.
- (NSInteger)summaryCut {
    @synchronized (self) {
        NSMutableArray<NSNumber *> *starts = [NSMutableArray array];
        for (NSUInteger i = 0; i < _messages.count; i++) if ([_messages[i].role isEqualToString:@"user"]) [starts addObject:@(i)];
        if ((NSInteger)starts.count <= kKeepTurns) return 0;
        return [starts[starts.count - kKeepTurns] integerValue];
    }
}

- (NSString *)transcriptUpTo:(NSInteger)upTo {
    @synchronized (self) {
        NSMutableString *sb = [NSMutableString string];
        for (NSInteger i = 0; i < upTo && i < (NSInteger)_messages.count; i++) {
            GeminiMessage *m = _messages[i];
            NSString *t = m.text.length > 700 ? [m.text substringToIndex:700] : m.text;
            [sb appendFormat:@"%@%@\n", [m.role isEqualToString:@"user"] ? @"사용자: " : @"AI: ", t];
        }
        return sb;
    }
}

- (void)applySummary:(NSString *)s upTo:(NSInteger)upTo {
    @synchronized (self) {
        if ([[s stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet] length] == 0 || upTo <= 0 || upTo > (NSInteger)_messages.count) return;
        _summary = s.length > 3500 ? [s substringFromIndex:s.length - 3500] : s;
        NSArray *rest = [_messages subarrayWithRange:NSMakeRange(upTo, _messages.count - upTo)];
        [_messages setArray:rest];
        [self normalize];
        [self save];
    }
}

/// 응답을 못 받았을 때 마지막 사용자 발화를 기록(상태)에서 뺀다. 로그에는 남는다.
- (void)removeLastIfUser {
    @synchronized (self) { if (_messages.count && [_messages.lastObject.role isEqualToString:@"user"]) [_messages removeLastObject]; }
}

- (void)clear { @synchronized (self) { _summary = @""; [_messages removeAllObjects]; [self save]; } }
@end
