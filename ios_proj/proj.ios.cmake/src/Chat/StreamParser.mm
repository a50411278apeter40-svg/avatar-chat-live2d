#import "StreamParser.h"

@implementation ChatAction
@end
@implementation ChatSegment
@end

static NSRegularExpression *TagRE() {
    static NSRegularExpression *re; static dispatch_once_t once;
    dispatch_once(&once, ^{ re = [NSRegularExpression regularExpressionWithPattern:@"^\\[(expr|gest|motion):([A-Za-z0-9_\\-]+)(?::([0-9.]+))?\\]$" options:0 error:nil]; });
    return re;
}
static NSRegularExpression *TagAnyRE() {
    static NSRegularExpression *re; static dispatch_once_t once;
    dispatch_once(&once, ^{ re = [NSRegularExpression regularExpressionWithPattern:@"\\[(expr|gest|motion):([A-Za-z0-9_\\-]+)(?::([0-9.]+))?\\]" options:0 error:nil]; });
    return re;
}
static NSRegularExpression *SentEndRE() {
    // 문장부호 뒤의 공백, 또는 줄바꿈
    static NSRegularExpression *re; static dispatch_once_t once;
    dispatch_once(&once, ^{ re = [NSRegularExpression regularExpressionWithPattern:@"(?<=[.!?。！？…~])\\s+|\\n+" options:0 error:nil]; });
    return re;
}

static NSString *const kThinkOpen = @"[think:";
static const NSUInteger kMaxThink = 1200;       // 생각 하나의 최대 길이(넘으면 거기서 잘라 낸다)

static NSRegularExpression *ThinkRE() {
    static NSRegularExpression *re; static dispatch_once_t once;
    dispatch_once(&once, ^{ re = [NSRegularExpression regularExpressionWithPattern:@"\\[think:(?:[^\\[\\]]|\\[[^\\[\\]]*\\])*\\]?" options:NSRegularExpressionDotMatchesLineSeparators error:nil]; });
    return re;
}

static ChatAction *ToAction(NSString *kind, NSString *name, NSString *val) {
    ChatAction *a = [ChatAction new];
    double inten = -1;
    if (val.length > 0) inten = [val doubleValue];
    if ([kind isEqualToString:@"expr"]) { a.type = @"expression"; a.name = name; a.intensity = inten >= 0 ? inten : 0.7; }
    else if ([kind isEqualToString:@"gest"]) { a.type = @"gesture"; a.name = name; a.intensity = inten >= 0 ? inten : 0.6; }
    else { a.type = @"motion"; a.name = name; a.intensity = inten >= 0 ? inten : 0; }
    return a;
}

@implementation StreamParser {
    NSMutableString *_buf;
    NSString *_rawTail;
    NSMutableArray<ChatAction *> *_pending;
    NSMutableString *_thinkBuf;      // nil 이면 생각 밖, 아니면 '[think:' 이후를 모으는 중
    int _thinkDepth;                 // 생각 안에서 열린 '[' 의 수(짝이 맞는 ']' 는 생각의 글자)
}

- (instancetype)init {
    if ((self = [super init])) { _buf = [NSMutableString string]; _rawTail = @""; _pending = [NSMutableArray array]; }
    return self;
}

- (ChatSegment *)make:(NSString *)text {
    NSString *t = [[text stringByReplacingOccurrencesOfString:@"\\s+" withString:@" " options:NSRegularExpressionSearch range:NSMakeRange(0, text.length)]
                   stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    if (t.length == 0) return nil;
    ChatSegment *s = [ChatSegment new]; s.text = t; s.actions = [_pending copy];
    [_pending removeAllObjects];
    return s;
}

- (void)emitThink:(NSMutableArray<ChatSegment *> *)result {
    NSString *raw = _thinkBuf ?: @"";
    NSString *t = [[raw stringByReplacingOccurrencesOfString:@"\\s+" withString:@" " options:NSRegularExpressionSearch range:NSMakeRange(0, raw.length)]
                   stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    _thinkBuf = nil; _thinkDepth = 0;
    if (t.length > 0) { ChatSegment *s = [ChatSegment new]; s.text = t; s.actions = @[]; s.think = YES; [result addObject:s]; }
}

- (void)drain:(BOOL)force into:(NSMutableArray<ChatSegment *> *)result {
    while (YES) {
        NSTextCheckingResult *m = [SentEndRE() firstMatchInString:_buf options:0 range:NSMakeRange(0, _buf.length)];
        if (!m) break;
        NSString *sent = [_buf substringToIndex:m.range.location];
        NSString *rest = [_buf substringFromIndex:NSMaxRange(m.range)];
        _buf = [NSMutableString stringWithString:rest];
        ChatSegment *seg = [self make:sent];
        if (seg) [result addObject:seg];
    }
    if (force && [[_buf stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet] length] > 0) {
        ChatSegment *seg = [self make:_buf];
        _buf = [NSMutableString string];
        if (seg) [result addObject:seg];
    }
}

- (NSArray<ChatSegment *> *)feed:(NSString *)chunk {
    NSMutableArray<ChatSegment *> *result = [NSMutableArray array];
    NSString *text = [_rawTail stringByAppendingString:chunk];
    _rawTail = @"";
    NSMutableString *out = [NSMutableString string];
    NSUInteger i = 0, n = text.length;
    while (i < n) {
        // --- 생각을 모으는 중: 짝이 없는 ']' 까지 전부 생각의 글자
        if (_thinkBuf != nil) {
            BOOL closed = NO; NSUInteger j = i;
            while (j < n) {
                unichar ch = [text characterAtIndex:j];
                if (ch == '[') _thinkDepth++;
                else if (ch == ']') { if (_thinkDepth == 0) { closed = YES; break; } _thinkDepth--; }
                j++;
            }
            [_thinkBuf appendString:[text substringWithRange:NSMakeRange(i, j - i)]];
            if (!closed) {
                i = n;
                if (_thinkBuf.length > kMaxThink) [self emitThink:result];
                break;
            }
            i = j + 1;
            [self emitThink:result];
            continue;
        }
        unichar c = [text characterAtIndex:i];
        if (c == '[' && n - i >= kThinkOpen.length && [[text substringWithRange:NSMakeRange(i, kThinkOpen.length)] isEqualToString:kThinkOpen]) {
            // 말 문장이 진행 중이면 먼저 확정해서, 생각이 말 사이에 끼어도 순서가 지켜지게 한다
            [_buf appendString:out]; [out setString:@""];
            if ([[_buf stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet] length] > 0) [self drain:YES into:result];
            _thinkBuf = [NSMutableString string]; _thinkDepth = 0;
            i += kThinkOpen.length;
            continue;
        }
        if (c == '[' && n - i < kThinkOpen.length && [kThinkOpen hasPrefix:[text substringFromIndex:i]]) {
            _rawTail = [text substringFromIndex:i];                    // "[thi" 처럼 태그 이름이 잘려 들어옴
            break;
        }
        if (c == '[') {
            NSRange endR = [text rangeOfString:@"]" options:0 range:NSMakeRange(i, n - i)];
            if (endR.location == NSNotFound) {
                if (n - i <= 40) { _rawTail = [text substringFromIndex:i]; break; }
                [out appendFormat:@"%C", c]; i++; continue;
            }
            NSString *cand = [text substringWithRange:NSMakeRange(i, endR.location - i + 1)];
            NSTextCheckingResult *m = [TagRE() firstMatchInString:cand options:0 range:NSMakeRange(0, cand.length)];
            if (m) {
                [_buf appendString:out]; [out setString:@""];
                if ([[_buf stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet] length] > 0) [self drain:YES into:result];
                NSString *val = [m rangeAtIndex:3].location == NSNotFound ? nil : [cand substringWithRange:[m rangeAtIndex:3]];
                [_pending addObject:ToAction([cand substringWithRange:[m rangeAtIndex:1]], [cand substringWithRange:[m rangeAtIndex:2]], val)];
                i = endR.location + 1;
                continue;
            }
            i = endR.location + 1;      // 태그 형식이 아닌 대괄호는 제거
            continue;
        }
        [out appendFormat:@"%C", c]; i++;
    }
    [_buf appendString:out];
    [self drain:NO into:result];
    return result;
}

- (NSArray<ChatSegment *> *)flush {
    NSMutableArray<ChatSegment *> *result = [NSMutableArray array];
    if (_thinkBuf != nil) [self emitThink:result];                     // ']' 없이 끝난 생각도 버리지 않고 보여 준다
    if (_rawTail.length > 0) {
        if (![_rawTail hasPrefix:@"["]) [_buf appendString:_rawTail];
        _rawTail = @"";
    }
    [self drain:YES into:result];
    if (_pending.count > 0) {
        ChatSegment *s = [ChatSegment new]; s.text = @""; s.actions = [_pending copy];
        [_pending removeAllObjects]; [result addObject:s];
    }
    return result;
}

- (NSArray<ChatSegment *> *)feedAll:(NSString *)text {
    NSMutableArray<ChatSegment *> *out = [NSMutableArray arrayWithArray:[self feed:text]];
    [out addObjectsFromArray:[self flush]];
    return out;
}

+ (NSString *)stripTags:(NSString *)s {
    s = [ThinkRE() stringByReplacingMatchesInString:s options:0 range:NSMakeRange(0, s.length) withTemplate:@""];
    NSString *r = [TagAnyRE() stringByReplacingMatchesInString:s options:0 range:NSMakeRange(0, s.length) withTemplate:@""];
    r = [r stringByReplacingOccurrencesOfString:@"\\s+" withString:@" " options:NSRegularExpressionSearch range:NSMakeRange(0, r.length)];
    return [r stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
}
@end
