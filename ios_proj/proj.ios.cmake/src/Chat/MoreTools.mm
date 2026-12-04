#import "MoreTools.h"
#import "FileReader.h"
#if __has_include(<CommonCrypto/CommonDigest.h>)
#import <CommonCrypto/CommonDigest.h>
#define HAVE_CC 1
#endif

static NSString *Str(NSDictionary *a, NSString *k, NSString *def) {
    id v = a[k];
    if ([v isKindOfClass:NSString.class]) return v;
    if ([v isKindOfClass:NSNumber.class]) return [v stringValue];
    return def;
}
/// 자바 optInt 처럼: 숫자면 정수로, 숫자 글자면 변환, 아니면 기본값.
static NSInteger Int(NSDictionary *a, NSString *k, NSInteger def) {
    id v = a[k];
    if ([v isKindOfClass:NSNumber.class]) return (NSInteger)[v doubleValue];
    if ([v isKindOfClass:NSString.class]) {
        NSScanner *s = [NSScanner scannerWithString:v]; double d;
        if ([s scanDouble:&d] && s.isAtEnd) return (NSInteger)d;
    }
    return def;
}
static double Dbl(NSDictionary *a, NSString *k, double def) {
    id v = a[k];
    if ([v isKindOfClass:NSNumber.class]) return [v doubleValue];
    if ([v isKindOfClass:NSString.class]) {
        NSScanner *s = [NSScanner scannerWithString:v]; double d;
        if ([s scanDouble:&d] && s.isAtEnd) return d;
    }
    return def;
}
static NSString *RE(NSString *s, NSString *pat, NSString *rep, NSRegularExpressionOptions o) {
    NSRegularExpression *re = [NSRegularExpression regularExpressionWithPattern:pat options:o error:nil];
    return re ? [re stringByReplacingMatchesInString:s options:0 range:NSMakeRange(0, s.length) withTemplate:rep] : s;
}
static NSString *Trim(NSString *s) { return [s ?: @"" stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet]; }

#pragma mark - 순서 보존 JSON (파이썬 json.dumps(ensure_ascii=False) 와 같은 출력, 숫자는 입력 글자 그대로)

@interface OJNum : NSObject @property (nonatomic, copy) NSString *raw; @end
@implementation OJNum @end
@interface OJNull : NSObject @end
@implementation OJNull @end
@interface OJObj : NSObject @property (nonatomic, strong) NSMutableArray *keys, *vals; @end
@implementation OJObj @end

@interface OJParser : NSObject { @public NSString *s; NSUInteger i; NSString *err; } @end
@implementation OJParser
- (unichar)c { return s.length > i ? [s characterAtIndex:i] : 0; }
- (void)ws { while (i < s.length && [@" \t\r\n" rangeOfString:[s substringWithRange:NSMakeRange(i, 1)]].location != NSNotFound) i++; }
- (id)fail:(NSString *)m { if (!err) err = [NSString stringWithFormat:@"%@ (position %lu)", m, (unsigned long)i]; return nil; }
- (BOOL)starts:(NSString *)t { return i + t.length <= s.length && [[s substringWithRange:NSMakeRange(i, t.length)] isEqualToString:t]; }
- (id)value {
    [self ws];
    if (i >= s.length) return [self fail:@"Expecting value"];
    unichar c = [self c];
    if (c == '{') return [self object];
    if (c == '[') return [self array];
    if (c == '"') return [self string];
    if ([self starts:@"true"]) { i += 4; return @YES; }
    if ([self starts:@"false"]) { i += 5; return @NO; }
    if ([self starts:@"null"]) { i += 4; return [OJNull new]; }
    if (c == '-' || (c >= '0' && c <= '9')) return [self number];
    return [self fail:@"Expecting value"];
}
static BOOL Dig(unichar c) { return c >= '0' && c <= '9'; }
- (id)number {
    NSUInteger st = i;
    if ([self c] == '-') i++;
    while (i < s.length && Dig([self c])) i++;
    if (i < s.length && [self c] == '.') { i++; while (i < s.length && Dig([self c])) i++; }
    if (i < s.length && ([self c] == 'e' || [self c] == 'E')) {
        i++;
        if (i < s.length && ([self c] == '+' || [self c] == '-')) i++;
        while (i < s.length && Dig([self c])) i++;
    }
    NSString *raw = [s substringWithRange:NSMakeRange(st, i - st)];
    if ([raw isEqualToString:@"-"]) return [self fail:@"Expecting value"];
    OJNum *n = [OJNum new]; n.raw = raw; return n;
}
- (id)string {
    i++;
    NSMutableString *sb = [NSMutableString string];
    while (i < s.length) {
        unichar c = [s characterAtIndex:i++];
        if (c == '"') return sb;
        if (c == '\\') {
            if (i >= s.length) break;
            unichar e = [s characterAtIndex:i++];
            switch (e) {
                case 'n': [sb appendString:@"\n"]; break;
                case 't': [sb appendString:@"\t"]; break;
                case 'r': [sb appendString:@"\r"]; break;
                case 'b': [sb appendString:@"\b"]; break;
                case 'f': [sb appendString:@"\f"]; break;
                case 'u': {
                    if (i + 4 > s.length) return [self fail:@"Invalid \\uXXXX escape"];
                    unsigned v = 0; NSScanner *sc = [NSScanner scannerWithString:[s substringWithRange:NSMakeRange(i, 4)]];
                    if (![sc scanHexInt:&v] || !sc.isAtEnd) return [self fail:@"Invalid \\uXXXX escape"];
                    unichar u = (unichar)v; [sb appendString:[NSString stringWithCharacters:&u length:1]];
                    i += 4; break;
                }
                default: { [sb appendString:[NSString stringWithCharacters:&e length:1]]; }
            }
        } else [sb appendString:[NSString stringWithCharacters:&c length:1]];
    }
    return [self fail:@"Unterminated string"];
}
- (id)array {
    i++;
    NSMutableArray *l = [NSMutableArray array];
    [self ws];
    if (i < s.length && [self c] == ']') { i++; return l; }
    for (;;) {
        id v = [self value]; if (!v) return nil;
        [l addObject:v];
        [self ws];
        if (i >= s.length) return [self fail:@"Expecting ',' delimiter"];
        unichar c = [s characterAtIndex:i++];
        if (c == ']') return l;
        if (c != ',') { i--; return [self fail:@"Expecting ',' delimiter"]; }
    }
}
- (id)object {
    i++;
    OJObj *m = [OJObj new]; m.keys = [NSMutableArray array]; m.vals = [NSMutableArray array];
    [self ws];
    if (i < s.length && [self c] == '}') { i++; return m; }
    for (;;) {
        [self ws];
        if (i >= s.length || [self c] != '"') return [self fail:@"Expecting property name enclosed in double quotes"];
        NSString *k = [self string]; if (!k) return nil;
        [self ws];
        if (i >= s.length || [self c] != ':') return [self fail:@"Expecting ':' delimiter"];
        i++;
        id v = [self value]; if (!v) return nil;
        // 같은 키가 다시 나오면 자바 LinkedHashMap.put 처럼 처음 자리의 값을 바꾼다
        NSUInteger at = [m.keys indexOfObject:k];
        if (at != NSNotFound) m.vals[at] = v; else { [m.keys addObject:k]; [m.vals addObject:v]; }
        [self ws];
        if (i >= s.length) return [self fail:@"Expecting ',' delimiter"];
        unichar c = [s characterAtIndex:i++];
        if (c == '}') return m;
        if (c != ',') { i--; return [self fail:@"Expecting ',' delimiter"]; }
    }
}
@end

static void OJQuote(NSMutableString *sb, NSString *s) {
    [sb appendString:@"\""];
    for (NSUInteger k = 0; k < s.length; k++) {
        unichar c = [s characterAtIndex:k];
        switch (c) {
            case '"': [sb appendString:@"\\\""]; break;
            case '\\': [sb appendString:@"\\\\"]; break;
            case '\n': [sb appendString:@"\\n"]; break;
            case '\r': [sb appendString:@"\\r"]; break;
            case '\t': [sb appendString:@"\\t"]; break;
            case '\b': [sb appendString:@"\\b"]; break;
            case '\f': [sb appendString:@"\\f"]; break;
            default:
                if (c < 0x20) [sb appendFormat:@"\\u%04x", c]; else [sb appendString:[NSString stringWithCharacters:&c length:1]];
        }
    }
    [sb appendString:@"\""];
}
static void OJNl(NSMutableString *sb, int ind, int lvl) { if (ind < 0) return; [sb appendString:@"\n"]; for (int k = 0; k < ind * lvl; k++) [sb appendString:@" "]; }
static void OJWrite(NSMutableString *sb, id v, int ind, int lvl) {
    if ([v isKindOfClass:OJNull.class]) [sb appendString:@"null"];
    else if ([v isKindOfClass:OJNum.class]) [sb appendString:((OJNum *)v).raw];
    else if ([v isKindOfClass:NSNumber.class]) [sb appendString:[v boolValue] ? @"true" : @"false"];
    else if ([v isKindOfClass:NSString.class]) OJQuote(sb, v);
    else if ([v isKindOfClass:NSArray.class]) {
        NSArray *l = v;
        if (l.count == 0) { [sb appendString:@"[]"]; return; }
        [sb appendString:@"["];
        for (NSUInteger k = 0; k < l.count; k++) { if (k) [sb appendString:@","]; OJNl(sb, ind, lvl + 1); OJWrite(sb, l[k], ind, lvl + 1); }
        OJNl(sb, ind, lvl); [sb appendString:@"]"];
    } else {
        OJObj *m = v;
        if (m.keys.count == 0) { [sb appendString:@"{}"]; return; }
        [sb appendString:@"{"];
        for (NSUInteger k = 0; k < m.keys.count; k++) {
            if (k) [sb appendString:@","];
            OJNl(sb, ind, lvl + 1); OJQuote(sb, m.keys[k]); [sb appendString:ind < 0 ? @":" : @": "]; OJWrite(sb, m.vals[k], ind, lvl + 1);
        }
        OJNl(sb, ind, lvl); [sb appendString:@"}"];
    }
}

#pragma mark - MoreTools


#pragma mark - 네트워크 응답 파서 (순수 함수: 자바와 같은 입력으로 대조 시험한다)

/// 순서 보존·숫자 원문 보존 파서로 JSON 을 읽는다(실패하면 nil). 날씨 숫자 '22.0' 을 '22' 로 바꾸지 않으려고 NSJSONSerialization 대신 쓴다.
static id OJParse(NSString *text) {
    OJParser *p = [OJParser new]; p->s = [text stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet] ?: @""; p->i = 0;
    id v = [p value];
    if (!v || p->err) return nil;
    return v;
}
static id OJGet(id obj, NSString *key) {
    if (![obj isKindOfClass:OJObj.class]) return nil;
    OJObj *o = obj; NSUInteger i = [o.keys indexOfObject:key];
    return i == NSNotFound ? nil : o.vals[i];
}
/// 자바 org.json 이 숫자를 글자로 낼 때와 같게: 지수(e/E)가 없으면 원문 그대로, 있으면 BigDecimal.toString() 규칙으로 바꾼다.
/// BigDecimal.toString: 값 = unscaled × 10^-scale, adjusted = -scale + (자릿수-1). scale>=0 이고 adjusted>=-6 이면 일반 표기, 아니면 d.dddE±n.
static NSString *JavaNumText(NSString *raw) {
    // org.json 은 값이 음수 영(-0, -0.00, -0.0E3 …)이면 Double -0.0 으로 다뤄 "-0.0" 으로 낸다
    if ([raw hasPrefix:@"-"]) {
        BOOL allZero = YES;
        for (NSUInteger q = 1; q < raw.length; q++) { unichar ch = [raw characterAtIndex:q]; if (ch == 'e' || ch == 'E') break; if (ch >= '1' && ch <= '9') { allZero = NO; break; } }
        if (allZero) return @"-0.0";
    }
    NSRange e = [raw rangeOfCharacterFromSet:[NSCharacterSet characterSetWithCharactersInString:@"eE"]];
    if (e.location == NSNotFound) return raw;
    NSString *mant = [raw substringToIndex:e.location];
    long long ex = [[raw substringFromIndex:e.location + 1] longLongValue];
    BOOL neg = [mant hasPrefix:@"-"];
    if (neg || [mant hasPrefix:@"+"]) mant = [mant substringFromIndex:1];
    NSRange dot = [mant rangeOfString:@"."];
    NSString *digits = dot.location == NSNotFound ? mant : [[mant substringToIndex:dot.location] stringByAppendingString:[mant substringFromIndex:dot.location + 1]];
    long long scale = (dot.location == NSNotFound ? 0 : (long long)(mant.length - dot.location - 1)) - ex;
    // 앞의 0 제거(BigDecimal 의 unscaled 값). 모두 0 이면 "0"
    NSUInteger k = 0; while (k + 1 < digits.length && [digits characterAtIndex:k] == '0') k++;
    digits = [digits substringFromIndex:k];
    if (digits.length == 0) digits = @"0";
    long long adjusted = -scale + ((long long)digits.length - 1);
    NSString *sign = neg ? @"-" : @"";
    if (scale >= 0 && adjusted >= -6) {
        if (scale == 0) return [sign stringByAppendingString:digits];
        if ((long long)digits.length > scale) {
            NSUInteger ip = digits.length - (NSUInteger)scale;
            return [NSString stringWithFormat:@"%@%@.%@", sign, [digits substringToIndex:ip], [digits substringFromIndex:ip]];
        }
        NSMutableString *z = [NSMutableString string];
        for (long long q = 0; q < scale - (long long)digits.length; q++) [z appendString:@"0"];
        return [NSString stringWithFormat:@"%@0.%@%@", sign, z, digits];
    }
    NSString *m = digits.length > 1 ? [NSString stringWithFormat:@"%@.%@", [digits substringToIndex:1], [digits substringFromIndex:1]] : digits;
    return [NSString stringWithFormat:@"%@%@E%@%lld", sign, m, adjusted >= 0 ? @"+" : @"", adjusted];
}

/// 자바 String.valueOf(JSONObject.get(k)) 와 같은 글자: 숫자는 원문 그대로, 문자열은 그대로, null 은 "null", 불은 true/false.
static NSString *OJText(id v) {
    if (!v) return @"null";
    if ([v isKindOfClass:OJNum.class]) return JavaNumText(((OJNum *)v).raw);
    if ([v isKindOfClass:OJNull.class]) return @"null";
    if ([v isKindOfClass:NSString.class]) return v;
    if ([v isKindOfClass:NSNumber.class]) return [v boolValue] ? @"true" : @"false";
    NSMutableString *sb = [NSMutableString string]; OJWrite(sb, v, -1, 0); return sb;
}
static double OJDouble(id v) { return [v isKindOfClass:OJNum.class] ? [((OJNum *)v).raw doubleValue] : ([v isKindOfClass:NSString.class] ? [v doubleValue] : NAN); }

/// 자바 Double.parseDouble 처럼 글자 전체가 숫자인지(앞뒤 공백 허용).
static BOOL StrictNumber(NSString *t) {
    NSString *x = [t stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    if (x.length == 0) return NO;
    NSScanner *sc = [NSScanner scannerWithString:x]; double d;
    return [sc scanDouble:&d] && sc.isAtEnd && isfinite(d);
}
/// 자바 String.valueOf(double) 과 같은 모양(37.5666791, 35.6, 151.2093): 최단 왕복 표기, 정수값이면 '.0'.
static NSString *FmtDouble(double v) {
    for (int p = 1; p <= 17; p++) {
        NSString *s = [NSString stringWithFormat:@"%.*g", p, v];
        if ([s doubleValue] == v) {
            if ([s rangeOfString:@"e"].location == NSNotFound && [s rangeOfString:@"."].location == NSNotFound) s = [s stringByAppendingString:@".0"];
            return s;
        }
    }
    return [NSString stringWithFormat:@"%.17g", v];
}

static NSString *WmoText(NSInteger code, NSString *unknown) {
    static NSDictionary *W; static dispatch_once_t once;
    dispatch_once(&once, ^{
        W = @{@0: @"맑음", @1: @"대체로 맑음", @2: @"구름 조금", @3: @"흐림", @45: @"안개", @48: @"서리 안개", @51: @"약한 이슬비", @53: @"이슬비", @55: @"강한 이슬비",
              @61: @"약한 비", @63: @"비", @65: @"강한 비", @66: @"약한 어는 비", @67: @"강한 어는 비", @71: @"약한 눈", @73: @"눈", @75: @"강한 눈", @77: @"싸락눈",
              @80: @"약한 소나기", @81: @"소나기", @82: @"강한 소나기", @85: @"약한 눈 소나기", @86: @"강한 눈 소나기", @95: @"천둥번개", @96: @"우박 동반 천둥번개", @99: @"강한 우박 천둥번개"};
    });
    return W[@(code)] ?: unknown;
}


/// 자바 MoreTools.FileReaderBridge.cleanText 와 같은 규칙.
static NSString *CleanText(NSString *html) {
    NSRegularExpressionOptions ci = NSRegularExpressionCaseInsensitive;
    NSString *s = RE(html, @"</(p|div|br|tr|li|h[1-6])\\s*>", @"\n", ci);
    s = RE(s, @"<br\\s*/?>", @"\n", ci);
    s = RE(s, @"<[^>]+>", @" ", 0);
    s = [s stringByReplacingOccurrencesOfString:@"&nbsp;" withString:@" "];
    s = [s stringByReplacingOccurrencesOfString:@"&lt;" withString:@"<"];
    s = [s stringByReplacingOccurrencesOfString:@"&gt;" withString:@">"];
    s = [s stringByReplacingOccurrencesOfString:@"&quot;" withString:@"\""];
    s = [s stringByReplacingOccurrencesOfString:@"&#39;" withString:@"'"];
    s = [s stringByReplacingOccurrencesOfString:@"&amp;" withString:@"&"];
    s = RE(s, @"[ \\t\\x0B\\f\\r]+", @" ", 0);
    s = RE(s, @"\\n\\s*\\n+", @"\n\n", 0);
    return [s stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
}
/// 자바 Http.stripTags 와 같은 규칙(제목용).
static NSString *StripTitle(NSString *html) {
    NSString *s = RE(html, @"<script.*?</script>", @" ", NSRegularExpressionCaseInsensitive | NSRegularExpressionDotMatchesLineSeparators);
    s = RE(s, @"<style.*?</style>", @" ", NSRegularExpressionCaseInsensitive | NSRegularExpressionDotMatchesLineSeparators);
    s = RE(s, @"<[^>]+>", @" ", NSRegularExpressionDotMatchesLineSeparators);
    for (NSArray *kv in @[@[@"&amp;", @"&"], @[@"&lt;", @"<"], @[@"&gt;", @">"], @[@"&quot;", @"\""], @[@"&#39;", @"'"], @[@"&nbsp;", @" "], @[@"&#x27;", @"'"], @[@"&middot;", @"·"]])
        s = [s stringByReplacingOccurrencesOfString:kv[0] withString:kv[1]];
    s = RE(s, @"\\s+", @" ", 0);
    return [s stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
}


@implementation MoreTools

/// 업로드 폴더 '안'의 파일만 찾는다. '..' 이나 절대경로로 폴더 밖 파일을 읽지 못하게 실제 경로를 검증한다.
+ (NSString *)findIn:(NSString *)dir name:(NSString *)name {
    NSFileManager *fm = NSFileManager.defaultManager;
    BOOL isDir = NO;
    if (dir.length == 0 || ![fm fileExistsAtPath:dir isDirectory:&isDir] || !isDir || name.length == 0) return nil;
    NSString *root = [dir stringByResolvingSymlinksInPath].stringByStandardizingPath;
    NSString *base = [[name stringByReplacingOccurrencesOfString:@"\\" withString:@"/"] lastPathComponent];   // 경로 부분은 버리고 파일 이름만
    if (base.length == 0 || [base isEqualToString:@"."] || [base isEqualToString:@".."] || [base isEqualToString:@"/"]) return nil;
    BOOL (^inside)(NSString *) = ^BOOL(NSString *p) {
        BOOL d = NO;
        if (![fm fileExistsAtPath:p isDirectory:&d] || d) return NO;
        NSString *real = [p stringByResolvingSymlinksInPath].stringByStandardizingPath;
        return [real hasPrefix:[root stringByAppendingString:@"/"]];
    };
    NSString *cand = [dir stringByAppendingPathComponent:base];
    if (inside(cand)) return cand;
    NSString *low = base.lowercaseString;
    for (NSString *n in [[fm contentsOfDirectoryAtPath:dir error:nil] sortedArrayUsingSelector:@selector(compare:)]) {
        NSString *p = [dir stringByAppendingPathComponent:n];
        NSString *ln = n.lowercaseString;
        if (inside(p) && ([ln isEqualToString:low] || [ln containsString:low])) return p;
    }
    return nil;
}

+ (NSArray<id<ChatTool>> *)uploadToolsWithDir:(FilesDirBlock)dirBlock {
    FilesDirBlock dir = [dirBlock copy];
    NSMutableArray *t = [NSMutableArray array];
    [t addObject:[BlockTool toolWithName:@"list_uploaded_files" desc:@"이 대화에 사용자가 올린 파일 목록(이름, 종류, 크기)을 보여 준다." specs:@[] run:^NSString *(NSDictionary *a) {
        NSString *d = dir();
        NSFileManager *fm = NSFileManager.defaultManager;
        NSMutableArray *l = [NSMutableArray array];
        for (NSString *n in [fm contentsOfDirectoryAtPath:d error:nil]) {
            BOOL isD = NO;
            if ([fm fileExistsAtPath:[d stringByAppendingPathComponent:n] isDirectory:&isD] && !isD) [l addObject:n];
        }
        if (l.count == 0) return @"이 대화에 올린 파일이 없어요.";
        NSMutableString *sb = [NSMutableString string];
        for (NSString *n in [l sortedArrayUsingSelector:@selector(compare:)]) {
            long long sz = [[fm attributesOfItemAtPath:[d stringByAppendingPathComponent:n] error:nil][NSFileSize] longLongValue];
            [sb appendFormat:@"%@  [%@, %@]\n", n, [FileReader kindOf:n], [FileReader humanSize:sz]];
        }
        return Trim(sb);
    }]];
    [t addObject:[BlockTool toolWithName:@"read_uploaded_file"
        desc:@"사용자가 올린 파일의 내용을 글자로 읽는다. Word(docx), Excel(xlsx), PowerPoint(pptx), HWPX(한글), CSV, JSON, HTML, XML, ODT, EPUB, ZIP 목록, 소스코드와 텍스트 등을 읽는다. name=파일 이름(list_uploaded_files 로 확인). 긴 파일은 start(시작 글자 위치)와 length(최대 30000)로 나눠 읽는다. 이미지·영상·오디오·PDF 는 대화에 첨부하면 AI 가 직접 보고 듣는다."
        specs:@[@"name:string:파일 이름:required", @"start:integer:시작 글자 위치(기본 0)", @"length:integer:읽을 글자 수(기본 12000, 최대 30000)"] run:^NSString *(NSDictionary *a) {
        NSString *name = Str(a, @"name", @"");
        NSString *f = [MoreTools findIn:dir() name:name];
        if (!f) return [NSString stringWithFormat:@"오류: '%@' 파일을 찾지 못했어요. list_uploaded_files 로 이름을 확인하세요.", name];
        NSInteger len = Int(a, @"length", 12000);
        return [FileReader read:f start:Int(a, @"start", 0) length:MAX(1, MIN(len, 30000))];
    }]];
    [t addObject:[BlockTool toolWithName:@"read_uploaded_zip_member" desc:@"올린 ZIP 파일 안의 파일 하나를 읽는다. name=ZIP 파일 이름, member=ZIP 안의 파일 경로(또는 끝부분)."
        specs:@[@"name:string:ZIP 파일 이름:required", @"member:string:ZIP 안의 파일 경로:required"] run:^NSString *(NSDictionary *a) {
        NSString *name = Str(a, @"name", @"");
        NSString *f = [MoreTools findIn:dir() name:name];
        if (!f) return [NSString stringWithFormat:@"오류: '%@' 파일을 찾지 못했어요.", name];
        return [FileReader readZipMember:f member:Str(a, @"member", @"") length:12000];
    }]];
    return t;
}

#pragma mark - 숫자 표기 (파이썬 '{v:g}')

+ (NSString *)g:(double)v { return [self gp:v precision:6]; }

static NSString *StripZeros(NSString *s) {
    if ([s rangeOfString:@"."].location == NSNotFound) return s;
    NSUInteger e = s.length;
    while (e > 0 && [s characterAtIndex:e - 1] == '0') e--;
    if (e > 0 && [s characterAtIndex:e - 1] == '.') e--;
    return [s substringToIndex:e];
}

+ (NSString *)gp:(double)v precision:(int)p {
    if (v == 0) return @"0";
    if (isnan(v)) return @"NaN";
    if (isinf(v)) return v > 0 ? @"Infinity" : @"-Infinity";
    // 반올림 '뒤'의 지수로 표기 방식을 정한다(999999.5 → 반올림하면 1e+06 이 되는 경우까지 파이썬 %g 와 같게).
    // %.{p-1}e 가 정확한 이진 값 기준으로 반올림한 지수를 준다.
    NSString *e = [NSString stringWithFormat:@"%.*e", p - 1, v];
    int exp = [[e substringFromIndex:[e rangeOfString:@"e"].location + 1] intValue];
    if (exp < -4 || exp >= p) {
        NSRange r = [e rangeOfString:@"e"];
        NSString *m = StripZeros([e substringToIndex:r.location]);
        return [NSString stringWithFormat:@"%@e%@%@%d", m, exp < 0 ? @"-" : @"+", abs(exp) < 10 ? @"0" : @"", abs(exp)];
    }
    return StripZeros([NSString stringWithFormat:@"%.*f", MAX(0, p - 1 - exp), v]);
}

#pragma mark - 단위 변환

+ (NSString *)convertUnits:(double)value from:(NSString *)frm to:(NSString *)to {
    static NSDictionary *ALIAS; static NSArray *TABLES; static NSDictionary *SPEED; static dispatch_once_t once;
    dispatch_once(&once, ^{
        NSArray *al = @[@"미터", @"m", @"킬로미터", @"km", @"센티미터", @"cm", @"밀리미터", @"mm", @"인치", @"inch", @"피트", @"ft", @"마일", @"mile", @"야드", @"yd",
                        @"킬로그램", @"kg", @"그램", @"g", @"톤", @"t", @"파운드", @"lb", @"온스", @"oz", @"리터", @"l", @"밀리리터", @"ml", @"갤런", @"gal",
                        @"초", @"s", @"분", @"min", @"시간", @"h", @"일", @"day", @"주", @"week", @"섭씨", @"c", @"화씨", @"f", @"켈빈", @"k",
                        @"°c", @"c", @"°f", @"f", @"celsius", @"c", @"fahrenheit", @"f", @"kelvin", @"k", @"km/h", @"kmh", @"mph", @"mph", @"m/s", @"ms", @"kph", @"kmh"];
        NSMutableDictionary *m = [NSMutableDictionary dictionary];
        for (NSUInteger i = 0; i + 1 < al.count; i += 2) m[al[i]] = al[i + 1];
        ALIAS = m;
        TABLES = @[@{@"m": @1.0, @"km": @1000.0, @"cm": @0.01, @"mm": @0.001, @"inch": @0.0254, @"in": @0.0254, @"ft": @0.3048, @"yd": @0.9144, @"mile": @1609.344, @"mi": @1609.344},
                   @{@"kg": @1.0, @"g": @0.001, @"mg": @1e-6, @"t": @1000.0, @"lb": @0.45359237, @"oz": @0.028349523125},
                   @{@"l": @1.0, @"ml": @0.001, @"gal": @3.785411784, @"cup": @0.2365882365, @"floz": @0.0295735296},
                   @{@"b": @1.0, @"kb": @1024.0, @"mb": @1048576.0, @"gb": @1073741824.0, @"tb": @1099511627776.0},
                   @{@"s": @1.0, @"sec": @1.0, @"min": @60.0, @"h": @3600.0, @"hr": @3600.0, @"day": @86400.0, @"week": @604800.0}];
        SPEED = @{@"kmh": @(1 / 3.6), @"mph": @0.44704, @"ms": @1.0};
    });
    NSString *fl = Trim(frm).lowercaseString, *tl = Trim(to).lowercaseString;
    NSString *f = ALIAS[fl] ?: fl, *t = ALIAS[tl] ?: tl;
    NSSet *temps = [NSSet setWithArray:@[@"c", @"f", @"k"]];
    if ([temps containsObject:f] && [temps containsObject:t]) {
        double c = [f isEqualToString:@"c"] ? value : [f isEqualToString:@"f"] ? (value - 32) * 5 / 9 : value - 273.15;
        double r = [t isEqualToString:@"c"] ? c : [t isEqualToString:@"f"] ? c * 9 / 5 + 32 : c + 273.15;
        return [NSString stringWithFormat:@"%@ %@ = %@ %@", [self g:value], frm, [self gp:r precision:4], to];
    }
    if (SPEED[f] && SPEED[t]) return [NSString stringWithFormat:@"%@ %@ = %@ %@", [self g:value], frm, [self gp:value * [SPEED[f] doubleValue] / [SPEED[t] doubleValue] precision:6], to];
    for (NSDictionary *tb in TABLES)
        if (tb[f] && tb[t]) return [NSString stringWithFormat:@"%@ %@ = %@ %@", [self g:value], frm, [self gp:value * [tb[f] doubleValue] / [tb[t] doubleValue] precision:10], to];
    return [NSString stringWithFormat:@"오류: '%@' 에서 '%@' 로 바꾸는 방법을 몰라요. (길이, 무게, 부피, 온도, 속도, 시간, 데이터 크기를 지원해요)", frm, to];
}

#pragma mark - 날짜·시간

/// YYYY-MM-DD 만 받는다(자바 LocalDate.parse 와 같은 엄격함: 없는 날짜는 오류).
static NSDateComponents *ParseYMD(NSString *s, NSString **err) {
    NSString *t = Trim(s);
    NSRegularExpression *re = [NSRegularExpression regularExpressionWithPattern:@"^(\\d{4})-(\\d{2})-(\\d{2})$" options:0 error:nil];
    NSTextCheckingResult *m = [re firstMatchInString:t options:0 range:NSMakeRange(0, t.length)];
    if (!m) { *err = [NSString stringWithFormat:@"Invalid isoformat string: '%@'", s]; return nil; }
    NSInteger y = [[t substringWithRange:[m rangeAtIndex:1]] integerValue], mo = [[t substringWithRange:[m rangeAtIndex:2]] integerValue], d = [[t substringWithRange:[m rangeAtIndex:3]] integerValue];
    if (mo < 1 || mo > 12) { *err = [NSString stringWithFormat:@"Text '%@' could not be parsed: Invalid value for MonthOfYear (valid values 1 - 12): %ld", t, (long)mo]; return nil; }
    if (d < 1 || d > 31) { *err = [NSString stringWithFormat:@"Text '%@' could not be parsed: Invalid value for DayOfMonth (valid values 1 - 28/31): %ld", t, (long)d]; return nil; }
    BOOL leap = (y % 4 == 0 && y % 100 != 0) || y % 400 == 0;
    NSInteger dim[] = {31, leap ? 29 : 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31};
    if (d > dim[mo - 1]) {
        NSArray *mn = @[@"JANUARY", @"FEBRUARY", @"MARCH", @"APRIL", @"MAY", @"JUNE", @"JULY", @"AUGUST", @"SEPTEMBER", @"OCTOBER", @"NOVEMBER", @"DECEMBER"];
        if (mo == 2 && d == 29) *err = [NSString stringWithFormat:@"Text '%@' could not be parsed: Invalid date 'February 29' as '%ld' is not a leap year", t, (long)y];
        else *err = [NSString stringWithFormat:@"Text '%@' could not be parsed: Invalid date '%@ %ld'", t, mn[mo - 1], (long)d];
        return nil;
    }
    NSDateComponents *c = [NSDateComponents new]; c.year = y; c.month = mo; c.day = d;
    return c;
}

// 날짜 계산은 순수(proleptic) 그레고리력으로 직접 한다. NSCalendar 는 1582년 이전을 율리우스력으로 계산해 자바 LocalDate 와 어긋난다.
// 알고리즘: Howard Hinnant 의 days_from_civil / civil_from_days (1970-01-01 = 0일).
static long long DaysFromCivil(long long y, long long m, long long d) {
    y -= m <= 2;
    long long era = (y >= 0 ? y : y - 399) / 400;
    long long yoe = y - era * 400;
    long long doy = (153 * (m + (m > 2 ? -3 : 9)) + 2) / 5 + d - 1;
    long long doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    return era * 146097 + doe - 719468;
}
static void CivilFromDays(long long z, long long *py, long long *pm, long long *pd) {
    z += 719468;
    long long era = (z >= 0 ? z : z - 146096) / 146097;
    long long doe = z - era * 146097;
    long long yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    long long y = yoe + era * 400;
    long long doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    long long mp = (5 * doy + 2) / 153;
    long long d = doy - (153 * mp + 2) / 5 + 1;
    long long m = mp + (mp < 10 ? 3 : -9);
    *py = y + (m <= 2); *pm = m; *pd = d;
}
static NSDateComponents *Comps(long long y, long long m, long long d) { NSDateComponents *c = [NSDateComponents new]; c.year = (NSInteger)y; c.month = (NSInteger)m; c.day = (NSInteger)d; return c; }
/// 자바 LocalDate.toString(): 연도가 0~9999 면 4자리, 음수면 -0273, 10000 이상이면 +10000.
static NSString *YMD(NSDateComponents *c) {
    long long y = c.year;
    NSString *ys = (y >= 0 && y <= 9999) ? [NSString stringWithFormat:@"%04lld", y] : (y < 0 ? [NSString stringWithFormat:@"-%04lld", -y] : [NSString stringWithFormat:@"+%lld", y]);
    return [NSString stringWithFormat:@"%@-%02ld-%02ld", ys, (long)c.month, (long)c.day];
}
static NSString *WdOf(NSDateComponents *c) {
    long long z = DaysFromCivil(c.year, c.month, c.day);
    long long w = ((z % 7) + 7 + 4) % 7;          // 1970-01-01 은 목요일(4). 0=일 .. 6=토
    NSArray *k = @[@"일", @"월", @"화", @"수", @"목", @"금", @"토"];
    return k[w];
}
static NSDateComponents *AddDays(NSDateComponents *c, NSInteger n) {
    long long y, m, d; CivilFromDays(DaysFromCivil(c.year, c.month, c.day) + n, &y, &m, &d);
    return Comps(y, m, d);
}
static NSInteger DaysBetween(NSDateComponents *a, NSDateComponents *b) { return (NSInteger)(DaysFromCivil(b.year, b.month, b.day) - DaysFromCivil(a.year, a.month, a.day)); }

+ (NSString *)datetimeInfo:(NSString *)action date:(NSString *)date days:(NSInteger)days tz:(NSString *)tz date2:(NSString *)date2 now:(NSDate *)nowDate {
    NSTimeZone *zone = [NSTimeZone timeZoneWithName:tz.length ? tz : @"Asia/Seoul"] ?: NSTimeZone.systemTimeZone;
    NSCalendar *zc = [[NSCalendar alloc] initWithCalendarIdentifier:NSCalendarIdentifierGregorian]; zc.timeZone = zone;
    NSDateComponents *today = [zc components:NSCalendarUnitYear | NSCalendarUnitMonth | NSCalendarUnitDay | NSCalendarUnitHour | NSCalendarUnitMinute | NSCalendarUnitSecond fromDate:nowDate];
    NSDateComponents *todayD = [NSDateComponents new]; todayD.year = today.year; todayD.month = today.month; todayD.day = today.day;
    if (action.length == 0 || [action isEqualToString:@"now"])
        return [NSString stringWithFormat:@"%@ %02ld:%02ld:%02ld (%@요일, %@)", YMD(todayD), (long)today.hour, (long)today.minute, (long)today.second, WdOf(todayD), tz];
    NSString *err = nil;
    NSDateComponents *d1 = date.length == 0 ? todayD : ParseYMD(date, &err);
    if (!d1) return [NSString stringWithFormat:@"오류: 날짜 형식은 YYYY-MM-DD 여야 해요. (%@)", err];
    if ([action isEqualToString:@"weekday"]) return [NSString stringWithFormat:@"%@ 은 %@요일이에요.", YMD(d1), WdOf(d1)];
    if ([action isEqualToString:@"add"]) {
        NSDateComponents *r = AddDays(d1, days);
        return [NSString stringWithFormat:@"%@ 에서 %ld일 %@은 %@ (%@요일)이에요.", YMD(d1), (long)days, days >= 0 ? @"후" : @"전", YMD(r), WdOf(r)];
    }
    if ([action isEqualToString:@"diff"]) {
        NSDateComponents *d2 = ParseYMD(date2 ?: @"", &err);
        if (!d2) return [NSString stringWithFormat:@"오류: 날짜 형식은 YYYY-MM-DD 여야 해요. (%@)", err];
        return [NSString stringWithFormat:@"%@ 와 %@ 사이는 %ld일이에요.", YMD(d1), YMD(d2), (long)labs((long)DaysBetween(d1, d2))];
    }
    if ([action isEqualToString:@"dday"]) {
        NSInteger n = DaysBetween(todayD, d1);
        if (n > 0) return [NSString stringWithFormat:@"%@ 까지 %ld일 남았어요.", YMD(d1), (long)n];
        if (n == 0) return [NSString stringWithFormat:@"%@ 는 오늘이에요.", YMD(d1)];
        return [NSString stringWithFormat:@"%@ 는 %ld일 지났어요.", YMD(d1), (long)-n];
    }
    return @"오류: action 은 now, weekday, add, diff, dday 중 하나여야 해요.";
}

/// 파이썬 len() 처럼 이모지 같은 글자 하나를 1자로 센다(NSString.length 는 UTF-16 단위라 서로게이트 쌍을 2로 센다).
static NSUInteger CodePoints(NSString *s) {
    NSUInteger n = 0;
    for (NSUInteger i = 0; i < s.length; i++) {
        unichar c = [s characterAtIndex:i];
        if (c >= 0xD800 && c <= 0xDBFF && i + 1 < s.length) { unichar d = [s characterAtIndex:i + 1]; if (d >= 0xDC00 && d <= 0xDFFF) i++; }
        n++;
    }
    return n;
}

#pragma mark - 글자 통계 · 무작위 · 인코딩

+ (NSString *)textStats:(NSString *)text {
    text = text ?: @"";
    NSRegularExpression *wre = [NSRegularExpression regularExpressionWithPattern:@"[\\p{L}\\p{N}_가-힣]+" options:0 error:nil];
    NSArray *ms = [wre matchesInString:text options:0 range:NSMakeRange(0, text.length)];
    NSMutableArray *order = [NSMutableArray array];
    NSMutableDictionary<NSString *, NSNumber *> *freq = [NSMutableDictionary dictionary];
    for (NSTextCheckingResult *m in ms) {
        NSString *w = [text substringWithRange:m.range];
        if (CodePoints(w) <= 1) continue;                 // 파이썬 len(w) > 1
        NSString *k = [w lowercaseStringWithLocale:[NSLocale localeWithLocaleIdentifier:@"en_US_POSIX"]];   // 로케일 영향 없이(파이썬 str.lower 와 같게)
        if (!freq[k]) { [order addObject:k]; freq[k] = @0; }
        freq[k] = @(freq[k].integerValue + 1);
    }
    // 파이썬 Counter.most_common: 횟수 내림차순, 같으면 처음 나온 순서(안정 정렬)
    NSArray *sorted = [order sortedArrayWithOptions:NSSortStable usingComparator:^NSComparisonResult(NSString *x, NSString *y) {
        NSInteger a = freq[x].integerValue, b = freq[y].integerValue;
        return a > b ? NSOrderedAscending : (a < b ? NSOrderedDescending : NSOrderedSame);
    }];
    NSMutableString *tops = [NSMutableString string];
    for (NSUInteger i = 0; i < MIN((NSUInteger)8, sorted.count); i++) [tops appendFormat:@"%@%@(%@)", i ? @", " : @"", sorted[i], freq[sorted[i]]];
    NSInteger sents = 0;
    NSRegularExpression *sre = [NSRegularExpression regularExpressionWithPattern:@"[.!?。！？]+\\s*|\\n+" options:0 error:nil];
    NSUInteger last = 0;
    NSMutableArray *pieces = [NSMutableArray array];
    for (NSTextCheckingResult *m in [sre matchesInString:text options:0 range:NSMakeRange(0, text.length)]) {
        [pieces addObject:[text substringWithRange:NSMakeRange(last, m.range.location - last)]];
        last = NSMaxRange(m.range);
    }
    [pieces addObject:[text substringFromIndex:last]];
    for (NSString *p in pieces) if (Trim(p).length) sents++;
    NSString *noSp = [text stringByReplacingOccurrencesOfString:@"\\s" withString:@"" options:NSRegularExpressionSearch range:NSMakeRange(0, text.length)];
    NSInteger lines = 1;
    for (NSUInteger i = 0; i < text.length; i++) if ([text characterAtIndex:i] == '\n') lines++;
    return [NSString stringWithFormat:@"글자 %lu자(공백 제외 %lu자), 단어 %lu개, 줄 %ld줄, 문장 %ld개\n자주 나온 단어: %@",
            (unsigned long)CodePoints(text), (unsigned long)CodePoints(noSp), (unsigned long)ms.count, (long)lines, (long)sents, tops];
}

+ (NSString *)randomPick:(NSString *)action min:(NSInteger)mn max:(NSInteger)mx options:(NSString *)options count:(NSInteger)count {
    count = MAX(1, MIN(count, 100));
    if (action.length == 0) action = @"number";
    if ([action isEqualToString:@"number"]) {
        if (mn > mx) { NSInteger t = mn; mn = mx; mx = t; }
        NSMutableString *sb = [NSMutableString string];
        for (NSInteger i = 0; i < count; i++) [sb appendFormat:@"%@%lld", i ? @", " : @"", (long long)mn + (long long)arc4random_uniform((uint32_t)(mx - mn + 1))];
        return sb;
    }
    if ([action isEqualToString:@"choice"]) {
        NSMutableArray *o = [NSMutableArray array];
        NSString *src = options ?: @"";
        for (NSString *x in [[src stringByReplacingOccurrencesOfString:@"[,，、\\n]" withString:@"\u0001" options:NSRegularExpressionSearch range:NSMakeRange(0, src.length)] componentsSeparatedByString:@"\u0001"])
            if (Trim(x).length) [o addObject:Trim(x)];
        if (o.count == 0) return @"오류: options 에 쉼표로 고를 항목을 적어 주세요.";
        return o[arc4random_uniform((uint32_t)o.count)];
    }
    if ([action isEqualToString:@"dice"]) {
        NSMutableString *sb = [NSMutableString string]; NSInteger sum = 0;
        for (NSInteger i = 0; i < count; i++) { NSInteger d = 1 + arc4random_uniform(6); sum += d; [sb appendFormat:@"%@%ld", i ? @", " : @"", (long)d]; }
        if (count > 1) [sb appendFormat:@" (합 %ld)", (long)sum];
        return sb;
    }
    if ([action isEqualToString:@"coin"]) return arc4random_uniform(2) ? @"앞면" : @"뒷면";
    return @"오류: action 은 number, choice, dice, coin 중 하나예요.";
}

static int HexVal(uint8_t c) { if (c >= '0' && c <= '9') return c - '0'; if (c >= 'a' && c <= 'f') return c - 'a' + 10; if (c >= 'A' && c <= 'F') return c - 'A' + 10; return -1; }

/// 파이썬 bytes.decode('utf-8', 'replace') 와 같게: 잘못된 바이트 '부분'마다 U+FFFD 하나(최대 부분 시퀀스 규칙).
static NSString *PyUtf8Replace(NSData *data) {
    const uint8_t *b = (const uint8_t *)data.bytes; NSUInteger n = data.length, i = 0;
    NSMutableString *sb = [NSMutableString string];
    unichar fffd = 0xFFFD;
    while (i < n) {
        uint32_t c = b[i];
        if (c < 0x80) { unichar u = (unichar)c; [sb appendString:[NSString stringWithCharacters:&u length:1]]; i++; continue; }
        int need; uint32_t lo = 0x80, hi = 0xBF, cp;
        if (c >= 0xC2 && c <= 0xDF) { need = 1; cp = c & 0x1F; }
        else if (c == 0xE0) { need = 2; cp = c & 0x0F; lo = 0xA0; }
        else if ((c >= 0xE1 && c <= 0xEC) || c == 0xEE || c == 0xEF) { need = 2; cp = c & 0x0F; }
        else if (c == 0xED) { need = 2; cp = c & 0x0F; hi = 0x9F; }
        else if (c == 0xF0) { need = 3; cp = c & 0x07; lo = 0x90; }
        else if (c >= 0xF1 && c <= 0xF3) { need = 3; cp = c & 0x07; }
        else if (c == 0xF4) { need = 3; cp = c & 0x07; hi = 0x8F; }
        else { [sb appendString:[NSString stringWithCharacters:&fffd length:1]]; i++; continue; }
        NSUInteger j = i + 1; int k = 0;
        for (; k < need; k++, j++) {
            if (j >= n) break;
            uint32_t d = b[j];
            if (d < (k == 0 ? lo : 0x80) || d > (k == 0 ? hi : 0xBF)) break;
            cp = (cp << 6) | (d & 0x3F);
        }
        if (k < need) { [sb appendString:[NSString stringWithCharacters:&fffd length:1]]; i = j; continue; }
        if (cp >= 0x10000) {
            uint32_t v = cp - 0x10000; unichar pair[2] = {(unichar)(0xD800 + (v >> 10)), (unichar)(0xDC00 + (v & 0x3FF))};
            [sb appendString:[NSString stringWithCharacters:pair length:2]];
        } else { unichar u = (unichar)cp; [sb appendString:[NSString stringWithCharacters:&u length:1]]; }
        i = j;
    }
    return sb;
}

static int B64Val(unichar c) {
    if (c >= 'A' && c <= 'Z') return c - 'A';
    if (c >= 'a' && c <= 'z') return c - 'a' + 26;
    if (c >= '0' && c <= '9') return c - '0' + 52;
    if (c == '+') return 62;
    if (c == '/') return 63;
    return -1;
}

/// exe 의 파이썬 base64.b64decode(text + '=' * (-len(text) % 4)).decode('utf-8', 'replace') 를 그대로 옮겼다.
/// 알고리즘은 CPython Modules/binascii.c 의 binascii_a2b_base64_impl(strict_mode=0).
static NSString *B64Decode(NSString *text) {
    for (NSUInteger i = 0; i < text.length; i++) if ([text characterAtIndex:i] > 127) return @"오류: ValueError: string argument should contain only ASCII characters";
    NSUInteger len = text.length;                                     // 모두 ASCII 라 글자 수 = 코드포인트 수
    NSInteger pad = (NSInteger)((4 - (len % 4)) % 4);
    NSMutableString *in = [text mutableCopy];
    for (NSInteger i = 0; i < pad; i++) [in appendString:@"="];
    NSMutableData *out = [NSMutableData data];
    int quadPos = 0, pads = 0; uint8_t leftchar = 0; BOOL done = NO;
    for (NSUInteger i = 0; i < in.length; i++) {
        unichar ch = [in characterAtIndex:i];
        if (ch == '=') {
            if (quadPos >= 2 && quadPos + ++pads >= 4) { done = YES; break; }    // 패딩이 끝나면 뒤는 무시(CPython 의 goto done)
            continue;
        }
        int v = B64Val(ch);
        if (v < 0) continue;                                          // 알파벳 밖 글자는 건너뛴다
        pads = 0;
        uint8_t o;
        switch (quadPos) {
            case 0: quadPos = 1; leftchar = (uint8_t)v; break;
            case 1: quadPos = 2; o = (uint8_t)((leftchar << 2) | (v >> 4)); [out appendBytes:&o length:1]; leftchar = (uint8_t)(v & 0x0f); break;
            case 2: quadPos = 3; o = (uint8_t)((leftchar << 4) | (v >> 2)); [out appendBytes:&o length:1]; leftchar = (uint8_t)(v & 0x03); break;
            default: quadPos = 0; o = (uint8_t)((leftchar << 6) | v); [out appendBytes:&o length:1]; leftchar = 0; break;
        }
    }
    if (!done && quadPos != 0) {
        if (quadPos == 1) return [NSString stringWithFormat:@"오류: Error: Invalid base64-encoded string: number of data characters (%lu) cannot be 1 more than a multiple of 4", (unsigned long)(out.length / 3 * 4 + 1)];
        return @"오류: Error: Incorrect padding";
    }
    return PyUtf8Replace(out);
}

static NSString *Hex(const unsigned char *b, size_t n) { NSMutableString *s = [NSMutableString string]; for (size_t i = 0; i < n; i++) [s appendFormat:@"%02x", b[i]]; return s; }

#ifdef HAVE_CC
static NSString *Digest(NSString *alg, NSData *d) {
    if ([alg isEqualToString:@"md5"]) { unsigned char o[CC_MD5_DIGEST_LENGTH]; CC_MD5(d.bytes, (CC_LONG)d.length, o); return Hex(o, sizeof o); }
    if ([alg isEqualToString:@"sha1"]) { unsigned char o[CC_SHA1_DIGEST_LENGTH]; CC_SHA1(d.bytes, (CC_LONG)d.length, o); return Hex(o, sizeof o); }
    unsigned char o[CC_SHA256_DIGEST_LENGTH]; CC_SHA256(d.bytes, (CC_LONG)d.length, o); return Hex(o, sizeof o);
}
#else
extern NSString *MoreToolsTestDigest(NSString *alg, NSData *d);      // 시험 환경(CommonCrypto 없음)에서만 링크 시 제공
static NSString *Digest(NSString *alg, NSData *d) { return MoreToolsTestDigest(alg, d); }
#endif

+ (NSString *)encodeDecode:(NSString *)action text:(NSString *)text {
    text = text ?: @"";
    NSData *u8 = [text dataUsingEncoding:NSUTF8StringEncoding];
    if ([action isEqualToString:@"base64_encode"]) return [u8 base64EncodedStringWithOptions:0];
    if ([action isEqualToString:@"base64_decode"]) return B64Decode(text);
    if ([action isEqualToString:@"url_encode"]) {
        // 자바 URLEncoder(+를 %20 으로 바꾼 것): 영숫자와 . - * _ 만 그대로
        NSMutableCharacterSet *ok = [NSMutableCharacterSet characterSetWithCharactersInString:@"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.-*_"];
        return [text stringByAddingPercentEncodingWithAllowedCharacters:ok] ?: @"";
    }
    if ([action isEqualToString:@"url_decode"]) {
        // 파이썬 urllib.parse.unquote 와 같게: '+' 는 그대로, '%XX'(16진수 두 자리)만 바이트로 풀고 잘못된 '%' 는 그대로, 깨진 UTF-8 은 U+FFFD
        NSMutableData *bo = [NSMutableData data];
        const uint8_t *src = (const uint8_t *)u8.bytes; NSUInteger n = u8.length;
        for (NSUInteger i = 0; i < n; i++) {
            if (src[i] == '%' && i + 2 <= n - 1 && HexVal(src[i + 1]) >= 0 && HexVal(src[i + 2]) >= 0) {
                uint8_t b = (uint8_t)(HexVal(src[i + 1]) * 16 + HexVal(src[i + 2])); [bo appendBytes:&b length:1]; i += 2;
            } else [bo appendBytes:&src[i] length:1];
        }
        return PyUtf8Replace(bo);
    }
    if ([@[@"md5", @"sha1", @"sha256"] containsObject:action]) return Digest(action, u8);
    if ([action isEqualToString:@"json_pretty"] || [action isEqualToString:@"json_minify"]) {
        OJParser *p = [OJParser new]; p->s = Trim(text); p->i = 0;
        id v = [p value];
        if (v) { [p ws]; if (p->i != p->s.length && !p->err) p->err = [NSString stringWithFormat:@"Extra data at position %lu", (unsigned long)p->i]; }
        if (!v || p->err) return [NSString stringWithFormat:@"오류: IllegalArgumentException: %@", p->err ?: @"Expecting value"];
        NSMutableString *sb = [NSMutableString string];
        OJWrite(sb, v, [action isEqualToString:@"json_pretty"] ? 2 : -1, 0);
        return sb;
    }
    return @"오류: 지원하지 않는 action 이에요.";
}

+ (NSArray<id<ChatTool>> *)moreTools {
    NSMutableArray *t = [NSMutableArray array];
    [t addObject:[BlockTool toolWithName:@"unit_convert" desc:@"단위를 바꾼다. 길이(m,km,cm,mm,inch,ft,yd,mile), 무게(kg,g,mg,t,lb,oz), 부피(l,ml,gal,cup), 온도(C,F,K, 섭씨/화씨/켈빈), 속도(km/h,mph,m/s), 시간(s,min,h,day,week), 데이터(B,KB,MB,GB,TB). 한글 단위명(킬로미터, 파운드 등)도 된다."
        specs:@[@"value:number:바꿀 값:required", @"from_unit:string:원래 단위:required", @"to_unit:string:바꿀 단위:required"] run:^NSString *(NSDictionary *a) {
        return [MoreTools convertUnits:Dbl(a, @"value", 0) from:Str(a, @"from_unit", @"") to:Str(a, @"to_unit", @"")];
    }]];
    [t addObject:[BlockTool toolWithName:@"datetime_info" desc:@"날짜·시간을 다룬다. action='now'(지금 시각, tz 시간대), 'weekday'(date 의 요일), 'add'(date 에 days 일 더하거나 뺌), 'diff'(date 와 date2 사이 일수), 'dday'(오늘부터 date 까지 남은 일수). 날짜는 YYYY-MM-DD. tz 예: Asia/Seoul, UTC, America/New_York."
        specs:@[@"action:string:now|weekday|add|diff|dday", @"date:string:YYYY-MM-DD", @"days:integer:더할 일수", @"tz:string:시간대(기본 Asia/Seoul)", @"date2:string:diff 의 두 번째 날짜"] run:^NSString *(NSDictionary *a) {
        return [MoreTools datetimeInfo:Str(a, @"action", @"now") date:Str(a, @"date", @"") days:Int(a, @"days", 0) tz:Str(a, @"tz", @"Asia/Seoul") date2:Str(a, @"date2", @"") now:[NSDate date]];
    }]];
    [t addObject:[BlockTool toolWithName:@"text_stats" desc:@"글의 글자 수(공백 포함/제외), 단어 수, 줄 수, 문장 수와 자주 나오는 단어를 센다." specs:@[@"text:string:분석할 글:required"] run:^NSString *(NSDictionary *a) {
        return [MoreTools textStats:Str(a, @"text", @"")];
    }]];
    [t addObject:[BlockTool toolWithName:@"random_pick" desc:@"무작위 선택. action='number'(minimum~maximum 정수 count 개), 'choice'(options 를 쉼표로 나열해 하나 고름), 'dice'(주사위 count 개), 'coin'(동전)."
        specs:@[@"action:string:number|choice|dice|coin", @"minimum:integer:최솟값(기본 1)", @"maximum:integer:최댓값(기본 100)", @"options:string:쉼표로 나열한 선택지", @"count:integer:개수(기본 1)"] run:^NSString *(NSDictionary *a) {
        return [MoreTools randomPick:Str(a, @"action", @"number") min:Int(a, @"minimum", 1) max:Int(a, @"maximum", 100) options:Str(a, @"options", @"") count:Int(a, @"count", 1)];
    }]];
    [t addObject:[BlockTool toolWithName:@"encode_decode" desc:@"인코딩·해시 도구. action: base64_encode, base64_decode, url_encode, url_decode, md5, sha1, sha256, json_pretty, json_minify."
        specs:@[@"action:string:수행할 작업:required", @"text:string:대상 글:required"] run:^NSString *(NSDictionary *a) {
        return [MoreTools encodeDecode:Str(a, @"action", @"") text:Str(a, @"text", @"")];
    }]];
    return t;
}

#pragma mark - 네트워크 응답 파서(메서드)

+ (NSDictionary *)parseNominatim:(NSString *)body {
    // 자바처럼 엄격하게: display_name·lat·lon 이 모두 '문자열' 로 있고, lat/lon 은 완전한 숫자여야 한다(아니면 못 찾은 것으로 본다)
    id a = OJParse(body ?: @"");
    if (![a isKindOfClass:NSArray.class] || [a count] == 0) return nil;
    id o = [a firstObject];
    id dn = OJGet(o, @"display_name"), la = OJGet(o, @"lat"), lo = OJGet(o, @"lon");
    if (![dn isKindOfClass:NSString.class] || ![la isKindOfClass:NSString.class] || ![lo isKindOfClass:NSString.class]) return nil;
    if (!StrictNumber(la) || !StrictNumber(lo)) return nil;
    NSString *name = [[[dn componentsSeparatedByString:@","] firstObject] stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    return @{@"name": name ?: @"", @"lat": FmtDouble([la doubleValue]), @"lon": FmtDouble([lo doubleValue])};
}

+ (NSDictionary *)parseOpenMeteoGeo:(NSString *)body {
    id res = OJGet(OJParse(body ?: @""), @"results");
    if (![res isKindOfClass:NSArray.class] || [res count] == 0) return nil;
    id x = [res firstObject];
    id nm = OJGet(x, @"name"), la = OJGet(x, @"latitude"), lo = OJGet(x, @"longitude");
    if (![nm isKindOfClass:NSString.class] || ![la isKindOfClass:OJNum.class] || ![lo isKindOfClass:OJNum.class]) return nil;
    return @{@"name": nm, @"lat": FmtDouble(OJDouble(la)), @"lon": FmtDouble(OJDouble(lo))};
}

+ (NSString *)weatherReport:(NSString *)name body:(NSString *)body {
    id w = OJParse(body ?: @"");
    id c = OJGet(w, @"current"), d = OJGet(w, @"daily");
    if (!c || !d) return nil;
    NSMutableString *sb = [NSMutableString string];
    [sb appendFormat:@"[%@] 지금: %@, %@°C (체감 %@°C), 습도 %@%%, 바람 %@km/h, 강수 %@mm", name,
        WmoText((NSInteger)OJDouble(OJGet(c, @"weather_code")), @"알 수 없음"), OJText(OJGet(c, @"temperature_2m")), OJText(OJGet(c, @"apparent_temperature")),
        OJText(OJGet(c, @"relative_humidity_2m")), OJText(OJGet(c, @"wind_speed_10m")), OJText(OJGet(c, @"precipitation"))];
    NSArray *time = OJGet(d, @"time"), *code = OJGet(d, @"weather_code"), *tmin = OJGet(d, @"temperature_2m_min"), *tmax = OJGet(d, @"temperature_2m_max"), *pp = OJGet(d, @"precipitation_probability_max");
    if (![time isKindOfClass:NSArray.class]) return sb;
    for (NSUInteger i = 0; i < time.count; i++)
        [sb appendFormat:@"\n%@: %@, %@~%@°C, 강수확률 %@%%", OJText(time[i]),
            WmoText(i < code.count ? (NSInteger)OJDouble(code[i]) : -1, @"?"),
            i < tmin.count ? OJText(tmin[i]) : @"null", i < tmax.count ? OJText(tmax[i]) : @"null", i < pp.count ? OJText(pp[i]) : @"null"];
    return sb;
}

+ (NSString *)pageText:(NSString *)html finalUrl:(NSString *)finalUrl maxChars:(NSInteger)maxChars {
    html = html ?: @"";
    NSRegularExpressionOptions cis = NSRegularExpressionCaseInsensitive | NSRegularExpressionDotMatchesLineSeparators;
    NSRegularExpression *tre = [NSRegularExpression regularExpressionWithPattern:@"<title[^>]*>(.*?)</title>" options:cis error:nil];
    NSTextCheckingResult *tm = [tre firstMatchInString:html options:0 range:NSMakeRange(0, html.length)];
    NSString *title = tm ? StripTitle([html substringWithRange:[tm rangeAtIndex:1]]) : @"";
    NSString *body = RE(html, @"<(script|style|noscript|nav|footer|header|aside|form|iframe)[^>]*>.*?</\\1>", @" ", cis);
    NSRegularExpression *are = [NSRegularExpression regularExpressionWithPattern:@"<(article|main)[^>]*>(.*)</\\1>" options:cis error:nil];
    NSTextCheckingResult *am = [are firstMatchInString:body options:0 range:NSMakeRange(0, body.length)];
    if (am) body = [body substringWithRange:[am rangeAtIndex:2]];
    NSString *text = CleanText(body);
    maxChars = MAX(500, MIN(maxChars, 20000));
    NSString *cut = (NSInteger)text.length > maxChars ? [[text substringToIndex:maxChars] stringByAppendingString:@"\n...(잘림)"] : text;
    return [NSString stringWithFormat:@"[%@] %@\n%@", title, finalUrl ?: @"", cut];
}

+ (NSString *)parseTranslate:(NSString *)body to:(NSString *)to {
    id j = OJParse(body ?: @"");
    if (![j isKindOfClass:NSArray.class] || [j count] == 0) return nil;
    id segs = [j objectAtIndex:0];
    if (![segs isKindOfClass:NSArray.class]) return nil;
    NSMutableString *out = [NSMutableString string];
    for (id s in segs) if ([s isKindOfClass:NSArray.class] && [s count] > 0 && [[s objectAtIndex:0] isKindOfClass:NSString.class]) [out appendString:[s objectAtIndex:0]];
    // 자바 optString(2, "?"): 값이 있으면 그 글자(문자열이 아니면 그 표기), 없거나 null 이면 "?"
    NSString *src = @"?";
    if ([j count] > 2) { id v = [j objectAtIndex:2]; if (v && ![v isKindOfClass:OJNull.class]) src = OJText(v); }
    return [NSString stringWithFormat:@"[%@ -> %@] %@", src, to, out];
}
@end
