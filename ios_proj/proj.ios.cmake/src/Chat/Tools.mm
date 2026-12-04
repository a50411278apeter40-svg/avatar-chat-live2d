#import "Tools.h"
#import "MoreTools.h"
#import <UIKit/UIKit.h>
#include <sys/utsname.h>
#include <mach/mach.h>

static NSString *Str(NSDictionary *a, NSString *k, NSString *def) {
    id v = a[k];
    if ([v isKindOfClass:NSString.class]) return v;
    if ([v isKindOfClass:NSNumber.class]) return [v stringValue];
    return def;
}
static double Num(NSDictionary *a, NSString *k, double def) { id v = a[k]; return [v isKindOfClass:NSNumber.class] ? [v doubleValue] : def; }

// =================================================================== HTTP
static NSString *const UA_MOBILE = @"Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1";
static NSString *const UA_DESKTOP = @"Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

static NSString *Enc(NSString *s) {
    NSMutableCharacterSet *ok = [NSMutableCharacterSet alphanumericCharacterSet];
    [ok addCharactersInString:@"-._~"];
    return [s stringByAddingPercentEncodingWithAllowedCharacters:ok] ?: s;
}

typedef struct { NSInteger code; NSString *body; NSString *finalUrl; } HttpResp;   // finalUrl: 리다이렉트 뒤 주소(웹페이지 읽기에서 보여 준다)

// 동기 GET (도구는 백그라운드 스레드에서 실행된다). 응답은 3MB 까지만 읽는다.
static HttpResp HttpGet(NSString *url, NSString *ua, NSTimeInterval timeout) {
    __block HttpResp r = {0, @""};
    NSMutableURLRequest *req = [NSMutableURLRequest requestWithURL:[NSURL URLWithString:url]];
    req.timeoutInterval = timeout;
    [req setValue:ua forHTTPHeaderField:@"User-Agent"];
    [req setValue:@"text/html,application/json,application/xml;q=0.9,*/*;q=0.8" forHTTPHeaderField:@"Accept"];
    [req setValue:@"ko-KR,ko;q=0.9,en-US;q=0.8,en;q=0.7" forHTTPHeaderField:@"Accept-Language"];
    dispatch_semaphore_t sem = dispatch_semaphore_create(0);
    NSURLSessionConfiguration *cfg = NSURLSessionConfiguration.ephemeralSessionConfiguration;
    cfg.timeoutIntervalForRequest = timeout;
    NSURLSession *s = [NSURLSession sessionWithConfiguration:cfg];
    [[s dataTaskWithRequest:req completionHandler:^(NSData *d, NSURLResponse *resp, NSError *e) {
        if (!e) {
            r.code = [(NSHTTPURLResponse *)resp statusCode];
            r.finalUrl = resp.URL.absoluteString;
            if (d.length > 3000000) d = [d subdataWithRange:NSMakeRange(0, 3000000)];
            r.body = [[NSString alloc] initWithData:d encoding:NSUTF8StringEncoding] ?: @"";
        }
        dispatch_semaphore_signal(sem);
    }] resume];
    dispatch_semaphore_wait(sem, dispatch_time(DISPATCH_TIME_NOW, (int64_t)((timeout + 3) * NSEC_PER_SEC)));
    [s finishTasksAndInvalidate];
    return r;
}

static NSString *Replace(NSString *s, NSString *pat, NSString *with) {
    return [s stringByReplacingOccurrencesOfString:pat withString:with options:NSRegularExpressionSearch range:NSMakeRange(0, s.length)];
}

static NSString *StripTags(NSString *html) {
    NSString *s = Replace(html, @"(?is)<script.*?</script>", @" ");
    s = Replace(s, @"(?is)<style.*?</style>", @" ");
    s = Replace(s, @"<[^>]+>", @" ");
    s = [s stringByReplacingOccurrencesOfString:@"&amp;" withString:@"&"];
    s = [s stringByReplacingOccurrencesOfString:@"&lt;" withString:@"<"];
    s = [s stringByReplacingOccurrencesOfString:@"&gt;" withString:@">"];
    s = [s stringByReplacingOccurrencesOfString:@"&quot;" withString:@"\""];
    s = [s stringByReplacingOccurrencesOfString:@"&#39;" withString:@"'"];
    s = [s stringByReplacingOccurrencesOfString:@"&#x27;" withString:@"'"];
    s = [s stringByReplacingOccurrencesOfString:@"&nbsp;" withString:@" "];
    s = [s stringByReplacingOccurrencesOfString:@"&middot;" withString:@"·"];
    s = Replace(s, @"\\s+", @" ");
    return [s stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
}

// 정규식의 모든 일치(캡처 그룹 배열)
static NSArray<NSTextCheckingResult *> *Matches(NSString *pat, NSString *s, NSRegularExpressionOptions opts) {
    NSRegularExpression *re = [NSRegularExpression regularExpressionWithPattern:pat options:opts error:nil];
    return [re matchesInString:s options:0 range:NSMakeRange(0, s.length)];
}
static NSString *Grp(NSString *s, NSTextCheckingResult *m, NSUInteger i) {
    if (i >= m.numberOfRanges) return @"";
    NSRange r = [m rangeAtIndex:i];
    return r.location == NSNotFound ? @"" : [s substringWithRange:r];
}

// =================================================================== 검색 결과 형식
@interface Hit : NSObject
@property (nonatomic, copy) NSString *title, *url, *snippet;
@end
@implementation Hit
@end
static Hit *MakeHit(NSString *t, NSString *u, NSString *s) { Hit *h = [Hit new]; h.title = t; h.url = u; h.snippet = s; return h; }

static NSString *Fmt(NSString *engine, NSString *q, NSArray<Hit *> *hits) {
    NSMutableString *sb = [NSMutableString stringWithFormat:@"[검색엔진: %@] '%@' 결과 %lu건", engine, q, (unsigned long)hits.count];
    int i = 1;
    for (Hit *h in hits) [sb appendFormat:@"\n%d. %@\n   %@\n   %@", i++, h.title, h.url, h.snippet];
    return sb;
}

// ------------------------------------------------------------------ 위키백과
static NSString *Wikipedia(NSString *query, NSString *lang) {
    NSString *base = [NSString stringWithFormat:@"https://%@.wikipedia.org", lang];
    HttpResp s = HttpGet([NSString stringWithFormat:@"%@/w/api.php?action=query&list=search&srsearch=%@&format=json&srlimit=3&utf8=1", base, Enc(query)], UA_DESKTOP, 12);
    if (s.code != 200) return [NSString stringWithFormat:@"오류: 위키백과 응답 %ld", (long)s.code];
    NSDictionary *j = [NSJSONSerialization JSONObjectWithData:[s.body dataUsingEncoding:NSUTF8StringEncoding] options:0 error:nil];
    NSArray *arr = j[@"query"][@"search"];
    if (![arr isKindOfClass:NSArray.class] || arr.count == 0)
        return [lang isEqualToString:@"ko"] ? Wikipedia(query, @"en") : [NSString stringWithFormat:@"위키백과에서 '%@'을(를) 찾지 못했어요.", query];
    NSMutableString *out = [NSMutableString string];
    for (NSUInteger i = 0; i < MIN((NSUInteger)2, arr.count); i++) {
        NSString *title = arr[i][@"title"];
        HttpResp r = HttpGet([NSString stringWithFormat:@"%@/w/api.php?action=query&prop=extracts&exintro=1&explaintext=1&redirects=1&titles=%@&format=json&utf8=1", base, Enc(title)], UA_DESKTOP, 12);
        NSDictionary *rj = [NSJSONSerialization JSONObjectWithData:[r.body dataUsingEncoding:NSUTF8StringEncoding] options:0 error:nil];
        NSDictionary *pages = rj[@"query"][@"pages"];
        NSString *ext = @"";
        for (NSString *k in pages) { ext = pages[k][@"extract"] ?: @""; break; }
        if (ext.length > 1800) ext = [[ext substringToIndex:1800] stringByAppendingString:@"…"];
        [out appendFormat:@"제목: %@\n%@\n\n", title, ext];
    }
    return [out stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
}

// ------------------------------------------------------------------ DuckDuckGo (HTML 버전)
static NSArray<Hit *> *Ddg(NSString *q, NSInteger max) {
    HttpResp r = HttpGet([NSString stringWithFormat:@"https://html.duckduckgo.com/html/?q=%@&kl=kr-kr", Enc(q)], UA_DESKTOP, 12);
    NSMutableArray<Hit *> *out = [NSMutableArray array];
    if (r.code != 200) return out;
    for (NSTextCheckingResult *m in Matches(@"<a[^>]*class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>.*?(?:<a[^>]*class=\"result__snippet\"[^>]*>(.*?)</a>)?", r.body, NSRegularExpressionDotMatchesLineSeparators)) {
        if ((NSInteger)out.count >= max) break;
        NSString *url = Grp(r.body, m, 1);
        NSArray *u = Matches(@"uddg=([^&]+)", url, 0);
        if (u.count) url = [Grp(url, u[0], 1) stringByRemovingPercentEncoding] ?: url;
        if ([url hasPrefix:@"//"]) url = [@"https:" stringByAppendingString:url];
        [out addObject:MakeHit(StripTags(Grp(r.body, m, 2)), url, StripTags(Grp(r.body, m, 3)))];
    }
    return out;
}

// ------------------------------------------------------------------ Bing
/// Bing 의 /ck/a?...&u=a1<base64url> 리디렉트를 실제 주소로 푼다.
static NSString *UnBing(NSString *href) {
    NSString *h = [href stringByReplacingOccurrencesOfString:@"&amp;" withString:@"&"];
    NSArray *b = Matches(@"[?&]u=a1([A-Za-z0-9_\\-]+)", h, 0);
    if (b.count) {
        NSMutableString *x = [NSMutableString stringWithString:Grp(h, b[0], 1)];
        [x replaceOccurrencesOfString:@"-" withString:@"+" options:0 range:NSMakeRange(0, x.length)];
        [x replaceOccurrencesOfString:@"_" withString:@"/" options:0 range:NSMakeRange(0, x.length)];
        while (x.length % 4 != 0) [x appendString:@"="];
        NSData *d = [[NSData alloc] initWithBase64EncodedString:x options:0];
        NSString *s = d ? [[NSString alloc] initWithData:d encoding:NSUTF8StringEncoding] : nil;
        if (s) return s;
    }
    return h;
}

static NSArray<Hit *> *Bing(NSString *q, NSInteger max, NSString *lang) {
    HttpResp r = HttpGet([NSString stringWithFormat:@"https://www.bing.com/search?q=%@&setlang=%@&cc=%@", Enc(q), lang, [lang isEqualToString:@"ko"] ? @"KR" : @"US"], UA_DESKTOP, 12);
    NSMutableArray<Hit *> *out = [NSMutableArray array];
    if (r.code != 200) return out;
    for (NSTextCheckingResult *blk in Matches(@"<li class=\"b_algo\"[^>]*>(.*?)</li>", r.body, NSRegularExpressionDotMatchesLineSeparators)) {
        if ((NSInteger)out.count >= max) break;
        NSString *x = Grp(r.body, blk, 1);
        NSArray *h2 = Matches(@"<h2[^>]*>\\s*<a[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>", x, NSRegularExpressionDotMatchesLineSeparators);
        if (!h2.count) continue;
        NSArray *p = Matches(@"<p[^>]*>(.*?)</p>", x, NSRegularExpressionDotMatchesLineSeparators);
        NSString *snip = p.count ? StripTags(Grp(x, p[0], 1)) : @"";
        if (snip.length > 300) snip = [snip substringToIndex:300];
        [out addObject:MakeHit(StripTags(Grp(x, h2[0], 2)), UnBing(Grp(x, h2[0], 1)), snip)];
    }
    return out;
}

// ------------------------------------------------------------------ Google
static NSArray<Hit *> *Google(NSString *q, NSInteger max, NSString *lang) {
    HttpResp r = HttpGet([NSString stringWithFormat:@"https://www.google.com/search?q=%@&hl=%@&gl=%@&num=%ld&pws=0", Enc(q), lang, [lang isEqualToString:@"ko"] ? @"kr" : @"us", (long)max], UA_MOBILE, 12);
    NSMutableArray<Hit *> *out = [NSMutableArray array];
    if (r.code != 200 || [r.body containsString:@"enablejs"] || [r.body containsString:@"unusual traffic"]) return out;
    NSMutableSet *seen = [NSMutableSet set];
    for (NSTextCheckingResult *m in Matches(@"<a href=\"/url\\?q=([^\"&]+)[^\"]*\"[^>]*>(.*?)</a>", r.body, NSRegularExpressionDotMatchesLineSeparators)) {
        if ((NSInteger)out.count >= max) break;
        NSString *url = [Grp(r.body, m, 1) stringByRemovingPercentEncoding] ?: @"";
        if ([url containsString:@"google.com"] || [seen containsObject:url]) continue;
        [seen addObject:url];
        NSString *title = StripTags(Grp(r.body, m, 2));
        if (title.length < 2) continue;
        [out addObject:MakeHit(title, url, @"")];
    }
    return out;
}

static NSString *WebSearch(NSString *q, NSInteger n, NSString *lang) {
    n = MAX(1, MIN(n, 15));
    NSMutableString *notes = [NSMutableString string];
    NSArray<Hit *> *h = Google(q, n, lang);
    if (h.count) return Fmt(@"google", q, h);
    [notes appendString:@"google 결과 없음/차단, "];
    h = Bing(q, n, lang);
    if (h.count) return Fmt(@"bing(구글 대체)", q, h);
    [notes appendString:@"bing 결과 없음, "];
    h = Ddg(q, n);
    if (h.count) return Fmt(@"duckduckgo(구글 대체)", q, h);
    [notes appendString:@"duckduckgo 결과 없음"];
    return [NSString stringWithFormat:@"검색 결과를 가져오지 못했어요. (%@) 잠시 후 다시 시도하세요.", notes];
}

// ------------------------------------------------------------------ arXiv
static NSString *XmlTag(NSString *x, NSString *t) {
    NSArray *m = Matches([NSString stringWithFormat:@"<%@[^>]*>(.*?)</%@>", t, t], x, NSRegularExpressionDotMatchesLineSeparators);
    if (!m.count) return @"";
    return [Replace(Grp(x, m[0], 1), @"\\s+", @" ") stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
}
static NSString *Arxiv(NSString *q) {
    HttpResp r = HttpGet([NSString stringWithFormat:@"https://export.arxiv.org/api/query?search_query=all:%@&start=0&max_results=4&sortBy=relevance", Enc(q)], UA_DESKTOP, 15);
    if (r.code != 200) return [NSString stringWithFormat:@"오류: arXiv 응답 %ld", (long)r.code];
    NSMutableString *sb = [NSMutableString string]; int n = 0;
    for (NSTextCheckingResult *e in Matches(@"<entry>(.*?)</entry>", r.body, NSRegularExpressionDotMatchesLineSeparators)) {
        NSString *x = Grp(r.body, e, 1);
        NSString *title = XmlTag(x, @"title"), *summary = XmlTag(x, @"summary"), *pub = XmlTag(x, @"published"), *eid = XmlTag(x, @"id");
        NSMutableArray *names = [NSMutableArray array];
        for (NSTextCheckingResult *au in Matches(@"<author>\\s*<name>(.*?)</name>", x, NSRegularExpressionDotMatchesLineSeparators)) {
            if (names.count >= 4) break;
            [names addObject:[Grp(x, au, 1) stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet]];
        }
        if (summary.length > 500) summary = [[summary substringToIndex:500] stringByAppendingString:@"…"];
        [sb appendFormat:@"제목: %@\n게재: %@ | 저자: %@\n링크: %@\n초록: %@\n\n", title, pub.length >= 10 ? [pub substringToIndex:10] : pub, [names componentsJoinedByString:@", "], eid, summary];
        n++;
    }
    return n == 0 ? [NSString stringWithFormat:@"arXiv 에서 '%@' 관련 논문을 찾지 못했어요.", q] : [sb stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
}

// =================================================================== 도구 모음
@implementation ChatTools

// root 밖으로 벗어나는 경로(.. 이나 심볼릭 링크)를 막는다. 막히면 nil 과 error.
static NSString *Resolve(NSString *root, NSString *rel, NSString **error) {
    if (!rel) rel = @"";
    NSString *full = [rel hasPrefix:@"/"] ? rel : [root stringByAppendingPathComponent:rel];
    NSString *rp = [[root stringByResolvingSymlinksInPath] stringByStandardizingPath];
    NSString *p = [[full stringByStandardizingPath] stringByResolvingSymlinksInPath];
    if (![p isEqualToString:rp] && ![p hasPrefix:[rp stringByAppendingString:@"/"]]) {
        *error = [NSString stringWithFormat:@"작업 폴더 밖은 접근할 수 없어요: %@", rel];
        return nil;
    }
    return p;
}

+ (NSArray<id<ChatTool>> *)fileToolsWithRoot:(NSString *)root {
    NSFileManager *fm = NSFileManager.defaultManager;
    [fm createDirectoryAtPath:root withIntermediateDirectories:YES attributes:nil error:nil];
    NSMutableArray *t = [NSMutableArray array];

    [t addObject:[BlockTool toolWithName:@"read_file" desc:@"작업 폴더의 텍스트 파일을 읽는다." specs:@[@"file_path:string:읽을 파일 경로:required"] run:^NSString *(NSDictionary *a) {
        NSString *err = nil; NSString *p = Resolve(root, Str(a, @"file_path", @""), &err);
        if (!p) return [@"오류: " stringByAppendingString:err];
        BOOL dir = NO;
        if (![fm fileExistsAtPath:p isDirectory:&dir] || dir) return [@"오류: 파일이 없어요: " stringByAppendingString:p.lastPathComponent];
        unsigned long long sz = [[fm attributesOfItemAtPath:p error:nil] fileSize];
        if (sz > 2000000) return [NSString stringWithFormat:@"오류: 파일이 너무 커요(%llu바이트)", sz];
        return [NSString stringWithContentsOfFile:p encoding:NSUTF8StringEncoding error:nil] ?: @"오류: 텍스트로 읽을 수 없는 파일이에요.";
    }]];

    [t addObject:[BlockTool toolWithName:@"write_file" desc:@"작업 폴더에 텍스트 파일을 쓴다(없으면 만든다). append=true 면 뒤에 덧붙인다."
                                   specs:@[@"file_path:string:쓸 파일 경로:required", @"text:string:파일에 쓸 내용:required", @"append:boolean:true 면 이어 붙임"] run:^NSString *(NSDictionary *a) {
        NSString *err = nil; NSString *p = Resolve(root, Str(a, @"file_path", @""), &err);
        if (!p) return [@"오류: " stringByAppendingString:err];
        [fm createDirectoryAtPath:p.stringByDeletingLastPathComponent withIntermediateDirectories:YES attributes:nil error:nil];
        NSData *data = [Str(a, @"text", @"") dataUsingEncoding:NSUTF8StringEncoding];
        if ([a[@"append"] boolValue] && [fm fileExistsAtPath:p]) {
            NSFileHandle *h = [NSFileHandle fileHandleForWritingAtPath:p];
            [h seekToEndOfFile]; [h writeData:data]; [h closeFile];
        } else if (![data writeToFile:p atomically:YES]) return @"오류: 파일을 쓰지 못했어요.";
        return [NSString stringWithFormat:@"파일에 썼어요: %@ (%llu바이트)", p.lastPathComponent, [[fm attributesOfItemAtPath:p error:nil] fileSize]];
    }]];

    [t addObject:[BlockTool toolWithName:@"list_directory" desc:@"작업 폴더 안 폴더의 파일·폴더 목록을 보여 준다. 비우면 작업 폴더 전체." specs:@[@"dir_path:string:폴더 경로(비우면 작업 폴더)"] run:^NSString *(NSDictionary *a) {
        NSString *err = nil; NSString *p = Resolve(root, Str(a, @"dir_path", @"."), &err);
        if (!p) return [@"오류: " stringByAppendingString:err];
        BOOL dir = NO;
        if (![fm fileExistsAtPath:p isDirectory:&dir] || !dir) return [@"오류: 폴더가 없어요: " stringByAppendingString:Str(a, @"dir_path", @".")];
        NSArray *names = [[fm contentsOfDirectoryAtPath:p error:nil] sortedArrayUsingSelector:@selector(compare:)];
        if (!names.count) return @"(비어 있음)";
        NSMutableString *sb = [NSMutableString string];
        for (NSString *n in names) {
            BOOL d = NO; NSString *fp = [p stringByAppendingPathComponent:n];
            [fm fileExistsAtPath:fp isDirectory:&d];
            if (d) [sb appendFormat:@"[폴더] %@\n", n];
            else [sb appendFormat:@"%@ (%lluB)\n", n, [[fm attributesOfItemAtPath:fp error:nil] fileSize]];
        }
        return [sb stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    }]];

    [t addObject:[BlockTool toolWithName:@"file_search" desc:@"폴더 안에서 파일 이름 패턴(*, ? 사용 가능)으로 찾는다." specs:@[@"dir_path:string:찾을 폴더", @"pattern:string:파일명 패턴 예: *.txt:required"] run:^NSString *(NSDictionary *a) {
        NSString *err = nil; NSString *p = Resolve(root, Str(a, @"dir_path", @"."), &err);
        if (!p) return [@"오류: " stringByAppendingString:err];
        NSString *glob = Str(a, @"pattern", @"*");
        NSMutableArray *found = [NSMutableArray array];
        NSDirectoryEnumerator *en = [fm enumeratorAtPath:p];
        NSString *rel;
        NSPredicate *pred = [NSPredicate predicateWithFormat:@"SELF LIKE %@", glob];
        NSString *rootStd = [root stringByStandardizingPath];
        while ((rel = [en nextObject]) && found.count < 200) {
            NSString *full = [p stringByAppendingPathComponent:rel];
            BOOL d = NO; [fm fileExistsAtPath:full isDirectory:&d];
            if (!d && [pred evaluateWithObject:rel.lastPathComponent]) {
                NSString *shown = [full hasPrefix:rootStd] ? [full substringFromIndex:rootStd.length + 1] : rel;
                [found addObject:shown];
            }
        }
        return found.count ? [found componentsJoinedByString:@"\n"] : @"찾은 파일이 없어요.";
    }]];

    [t addObject:[BlockTool toolWithName:@"copy_file" desc:@"파일을 복사한다." specs:@[@"source_path:string:원본:required", @"destination_path:string:복사본 경로:required"] run:^NSString *(NSDictionary *a) {
        NSString *e1 = nil, *e2 = nil;
        NSString *s = Resolve(root, Str(a, @"source_path", @""), &e1), *d = Resolve(root, Str(a, @"destination_path", @""), &e2);
        if (!s || !d) return [@"오류: " stringByAppendingString:e1 ?: e2];
        BOOL dir = NO;
        if (![fm fileExistsAtPath:s isDirectory:&dir] || dir) return @"오류: 원본 파일이 없어요.";
        [fm createDirectoryAtPath:d.stringByDeletingLastPathComponent withIntermediateDirectories:YES attributes:nil error:nil];
        [fm removeItemAtPath:d error:nil];
        NSError *e = nil;
        if (![fm copyItemAtPath:s toPath:d error:&e]) return [@"오류: " stringByAppendingString:e.localizedDescription];
        return [NSString stringWithFormat:@"복사했어요: %@ -> %@", s.lastPathComponent, d.lastPathComponent];
    }]];

    [t addObject:[BlockTool toolWithName:@"move_file" desc:@"파일을 옮기거나 이름을 바꾼다." specs:@[@"source_path:string:원본:required", @"destination_path:string:새 경로:required"] run:^NSString *(NSDictionary *a) {
        NSString *e1 = nil, *e2 = nil;
        NSString *s = Resolve(root, Str(a, @"source_path", @""), &e1), *d = Resolve(root, Str(a, @"destination_path", @""), &e2);
        if (!s || !d) return [@"오류: " stringByAppendingString:e1 ?: e2];
        if (![fm fileExistsAtPath:s]) return @"오류: 원본이 없어요.";
        [fm createDirectoryAtPath:d.stringByDeletingLastPathComponent withIntermediateDirectories:YES attributes:nil error:nil];
        [fm removeItemAtPath:d error:nil];
        NSError *e = nil;
        if (![fm moveItemAtPath:s toPath:d error:&e]) return [@"오류: " stringByAppendingString:e.localizedDescription];
        return [NSString stringWithFormat:@"옮겼어요: %@ -> %@", s.lastPathComponent, d.lastPathComponent];
    }]];

    [t addObject:[BlockTool toolWithName:@"file_delete" desc:@"파일을 지운다(폴더는 지우지 않는다)." specs:@[@"file_path:string:지울 파일:required"] run:^NSString *(NSDictionary *a) {
        NSString *err = nil; NSString *p = Resolve(root, Str(a, @"file_path", @""), &err);
        if (!p) return [@"오류: " stringByAppendingString:err];
        BOOL dir = NO;
        if (![fm fileExistsAtPath:p isDirectory:&dir]) return @"오류: 파일이 없어요.";
        if (dir) return @"오류: 폴더는 지우지 않아요.";
        return [fm removeItemAtPath:p error:nil] ? [@"지웠어요: " stringByAppendingString:p.lastPathComponent] : @"오류: 지우지 못했어요.";
    }]];
    return t;
}

+ (NSArray<id<ChatTool>> *)webTools {
    return @[
        [BlockTool toolWithName:@"wikipedia" desc:@"위키백과에서 개념·인물·사건 등을 찾아 요약을 돌려준다. 한국어 위키백과를 먼저 보고 없으면 영어를 본다." specs:@[@"query:string:찾을 주제:required"] run:^NSString *(NSDictionary *a) {
            return Wikipedia(Str(a, @"query", @""), @"ko");
        }],
        [BlockTool toolWithName:@"duckduckgo_search" desc:@"DuckDuckGo 웹 검색. 제목/URL/요약을 돌려준다." specs:@[@"query:string:검색어:required", @"max_results:integer:결과 수(1~12)"] run:^NSString *(NSDictionary *a) {
            NSString *q = Str(a, @"query", @""); NSInteger n = MAX(1, MIN((NSInteger)Num(a, @"max_results", 6), 12));
            NSArray *h = Ddg(q, n);
            return h.count ? Fmt(@"DuckDuckGo", q, h) : @"검색 결과가 없어요. google_search 를 써 보세요.";
        }],
        [BlockTool toolWithName:@"google_search" desc:@"구글 웹 검색(차단되면 Bing, DuckDuckGo 로 자동 대체). 최신 정보·뉴스·사실 확인에 쓴다."
                         specs:@[@"query:string:검색어:required", @"num_results:integer:결과 수(1~15)", @"lang:string:ko 또는 en"] run:^NSString *(NSDictionary *a) {
            return WebSearch(Str(a, @"query", @""), (NSInteger)Num(a, @"num_results", 8), Str(a, @"lang", @"ko"));
        }],
        [BlockTool toolWithName:@"arxiv" desc:@"arXiv 에서 논문을 검색해 제목·저자·초록을 돌려준다." specs:@[@"query:string:검색어(영어 권장):required"] run:^NSString *(NSDictionary *a) {
            return Arxiv(Str(a, @"query", @""));
        }],
        // ---- 날씨 · 웹페이지 · 번역 (안드로이드 MoreTools 와 같은 URL·같은 결과 문구. 응답 해석은 MoreTools 의 파서가 한다)
        [BlockTool toolWithName:@"weather" desc:@"도시의 현재 날씨와 며칠간 예보(최대 7일)를 알려 준다. place 는 한글/영문 지명(예: 서울, 부산, Tokyo). 키 불필요."
                         specs:@[@"place:string:도시 이름:required", @"days:integer:예보 일수(기본 3, 최대 7)"] run:^NSString *(NSDictionary *a) {
            NSString *place = Str(a, @"place", @"");
            // 한글 지명은 Open-Meteo 지오코딩이 못 찾으므로 OSM Nominatim 을 먼저 쓴다
            NSDictionary *g = [MoreTools parseNominatim:HttpGet([NSString stringWithFormat:@"https://nominatim.openstreetmap.org/search?q=%@&format=json&limit=1&accept-language=ko", Enc(place)], UA_DESKTOP, 12).body];
            if (!g) g = [MoreTools parseOpenMeteoGeo:HttpGet([NSString stringWithFormat:@"https://geocoding-api.open-meteo.com/v1/search?name=%@&count=1&language=ko", Enc(place)], UA_DESKTOP, 12).body];
            if (!g) return [NSString stringWithFormat:@"오류: '%@' 위치를 찾지 못했어요. 도시 이름을 더 정확히 알려 주세요.", place];
            NSInteger days = (NSInteger)Num(a, @"days", 3); if (days <= 0) days = 3; days = MAX(1, MIN(days, 7));
            NSString *url = [NSString stringWithFormat:@"https://api.open-meteo.com/v1/forecast?latitude=%@&longitude=%@&timezone=auto&forecast_days=%ld"
                             "&current=temperature_2m,apparent_temperature,relative_humidity_2m,wind_speed_10m,weather_code,precipitation"
                             "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max", g[@"lat"], g[@"lon"], (long)days];
            HttpResp r = HttpGet(url, UA_DESKTOP, 15);
            NSString *rep = r.code == 200 ? [MoreTools weatherReport:g[@"name"] body:r.body] : nil;
            return rep ?: [NSString stringWithFormat:@"오류: 날씨 정보를 받지 못했어요(응답 %ld).", (long)r.code];
        }],
        [BlockTool toolWithName:@"fetch_webpage" desc:@"웹페이지 주소의 본문 글을 가져온다(광고·메뉴 제거). 검색 결과의 링크를 실제로 읽을 때 쓴다. max_chars 최대 20000."
                         specs:@[@"url:string:웹페이지 주소:required", @"max_chars:integer:가져올 최대 글자 수(기본 8000)"] run:^NSString *(NSDictionary *a) {
            NSString *url = Str(a, @"url", @"");
            NSRegularExpression *sch = [NSRegularExpression regularExpressionWithPattern:@"^https?://" options:0 error:nil];
            if (![sch firstMatchInString:url options:0 range:NSMakeRange(0, url.length)]) url = [@"https://" stringByAppendingString:url];
            if (![NSURL URLWithString:url]) return @"오류: 올바른 웹 주소가 아니에요.";
            HttpResp r = HttpGet(url, UA_DESKTOP, 20);
            if (r.code != 200) return [NSString stringWithFormat:@"오류: 페이지 응답 %ld", (long)r.code];
            return [MoreTools pageText:r.body finalUrl:r.finalUrl ?: url maxChars:(NSInteger)Num(a, @"max_chars", 8000)];
        }],
        [BlockTool toolWithName:@"translate_text" desc:@"글을 번역한다. to_language 는 언어 코드(ko, en, ja, zh-CN, es, fr, de 등). from_language 를 비우면 자동 감지. 키 불필요."
                         specs:@[@"text:string:번역할 글:required", @"to_language:string:도착 언어 코드(기본 ko)", @"from_language:string:원래 언어 코드(기본 auto)"] run:^NSString *(NSDictionary *a) {
            NSString *text = Str(a, @"text", @""), *to = Str(a, @"to_language", @"ko"), *src = Str(a, @"from_language", @"auto");
            if (text.length > 4500) return @"오류: 한 번에 번역하기엔 글이 너무 길어요(4500자 이하).";
            HttpResp r = HttpGet([NSString stringWithFormat:@"https://translate.googleapis.com/translate_a/single?client=gtx&sl=%@&tl=%@&dt=t&q=%@", Enc(src), Enc(to), Enc(text)], UA_DESKTOP, 15);
            if (r.code != 200) return [NSString stringWithFormat:@"오류: 번역 서비스 응답 %ld", (long)r.code];
            return [MoreTools parseTranslate:r.body to:to] ?: @"오류: 번역 결과를 읽지 못했어요.";
        }],
    ];
}

+ (NSArray<id<ChatTool>> *)systemTools {
    return @[
        [BlockTool toolWithName:@"wait_seconds" desc:@"지정한 시간(초) 동안 기다린다. 최대 30초." specs:@[@"seconds:number:기다릴 초:required"] run:^NSString *(NSDictionary *a) {
            double s = MAX(0.0, MIN(30.0, Num(a, @"seconds", 1)));
            [NSThread sleepForTimeInterval:s];
            return [NSString stringWithFormat:@"%g초 기다렸어요.", s];
        }],
        [BlockTool toolWithName:@"system_status" desc:@"이 폰의 상태(배터리, 메모리, 저장공간, 네트워크, 기기 정보, 현재 시각)를 알려 준다." specs:@[] run:^NSString *(NSDictionary *a) {
            NSDateFormatter *f = [NSDateFormatter new];
            f.locale = [NSLocale localeWithLocaleIdentifier:@"ko_KR"]; f.dateFormat = @"yyyy-MM-dd (E) HH:mm:ss zzz";
            __block NSString *battery = @"알 수 없음";
            dispatch_sync(dispatch_get_main_queue(), ^{
                UIDevice *d = UIDevice.currentDevice; d.batteryMonitoringEnabled = YES;
                if (d.batteryLevel >= 0) {
                    NSString *st = d.batteryState == UIDeviceBatteryStateCharging ? @" (충전 중)" : d.batteryState == UIDeviceBatteryStateFull ? @" (완충)" : @"";
                    battery = [NSString stringWithFormat:@"%d%%%@", (int)lround(d.batteryLevel * 100), st];
                }
            });
            struct utsname u; uname(&u);
            double totalGB = NSProcessInfo.processInfo.physicalMemory / 1073741824.0;
            NSDictionary *fs = [NSFileManager.defaultManager attributesOfFileSystemForPath:NSHomeDirectory() error:nil];
            double freeGB = [fs[NSFileSystemFreeSize] doubleValue] / 1073741824.0, allGB = [fs[NSFileSystemSize] doubleValue] / 1073741824.0;
            return [NSString stringWithFormat:@"시각: %@\n기기: %s, iOS %@\n배터리: %@\n메모리: 전체 %.1fGB\n저장공간: 여유 %.0fGB / 전체 %.0fGB\n네트워크: 확인 불가(요청이 성공하면 연결됨)",
                    [f stringFromDate:NSDate.date], u.machine, UIDevice.currentDevice.systemVersion, battery, totalGB, freeGB, allGB];
        }],
    ];
}

+ (NSArray<id<ChatTool>> *)avatarToolsWith:(Avatar *)avatar {
    NSArray *G = @[@"nod", @"shake_head", @"tilt_head", @"wave", @"bow", @"look_left", @"look_right", @"look_up", @"look_down", @"blink", @"shrug", @"lean_in", @"cheer", @"hello_shy", @"goodbye", @"pointing", @"hands_up_surprise", @"hug_self", @"nod_big", @"nod_small", @"nod_slow", @"shake_slow", @"tilt_right", @"tilt_left", @"curious", @"sway_happy", @"bounce", @"dance_sway", @"dance_spin_look", @"look_around", @"peek_left", @"peek_right", @"bow_deep", @"thinking_hmm", @"shy_hide", @"laugh", @"sad_droop", @"angry_stomp", @"sleepy_nod", @"wink_tilt", @"hair_flip", @"flower_wiggle", @"stretch", @"excited_jump", @"whisper", @"facepalm_oops"];
    NSArray *E = @[@"neutral", @"happy", @"sad", @"angry", @"surprised", @"shy", @"thinking", @"sleepy", @"smug", @"worried"];
    return @[
        [BlockTool toolWithName:@"avatar_gesture" desc:[@"아바타에게 몸/머리 제스처를 시킨다. 말하는 내용과 정확히 일치하는 동작만 사용할 것. 가능한 값: " stringByAppendingString:[G componentsJoinedByString:@", "]]
                         specs:@[@"gesture:string:실행할 제스처:required", @"intensity:number:동작 크기 0~1"] run:^NSString *(NSDictionary *a) {
            NSString *g = Str(a, @"gesture", @"");
            if (![G containsObject:g]) return [NSString stringWithFormat:@"알 수 없는 제스처: %@. 가능: %@", g, [G componentsJoinedByString:@", "]];
            double in = MAX(0.0, MIN(1.0, Num(a, @"intensity", 0.6)));
            dispatch_async(dispatch_get_main_queue(), ^{ [avatar playGesture:g intensity:in]; });
            return [NSString stringWithFormat:@"제스처 '%@' 예약됨", g];
        }],
        [BlockTool toolWithName:@"avatar_expression" desc:[@"아바타의 표정(감정)을 바꾼다. 말하는 감정과 일치해야 한다. 가능한 값: " stringByAppendingString:[E componentsJoinedByString:@", "]]
                         specs:@[@"emotion:string:표정/감정:required", @"intensity:number:표정 세기 0~1"] run:^NSString *(NSDictionary *a) {
            NSString *e = Str(a, @"emotion", @"");
            if (![E containsObject:e]) return [NSString stringWithFormat:@"알 수 없는 감정: %@. 가능: %@", e, [E componentsJoinedByString:@", "]];
            double in = MAX(0.0, MIN(1.0, Num(a, @"intensity", 0.7)));
            dispatch_async(dispatch_get_main_queue(), ^{ [avatar setExpression:e intensity:in]; });
            return [NSString stringWithFormat:@"표정 '%@' 예약됨", e];
        }],
    ];
}
@end
