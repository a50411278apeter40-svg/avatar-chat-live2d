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
        unichar c = [text characterAtIndex:i];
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

+ (NSString *)stripTags:(NSString *)s {
    NSString *r = [TagAnyRE() stringByReplacingMatchesInString:s options:0 range:NSMakeRange(0, s.length) withTemplate:@""];
    r = [r stringByReplacingOccurrencesOfString:@"\\s+" withString:@" " options:NSRegularExpressionSearch range:NSMakeRange(0, r.length)];
    return [r stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
}
@end
