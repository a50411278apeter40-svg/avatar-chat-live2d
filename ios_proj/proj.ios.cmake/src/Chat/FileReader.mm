#import "FileReader.h"
#import "MiniZip.h"

static const NSStringEncoding kCP949Enc = (NSStringEncoding)0x80000422;   // CP949(EUC-KR 상위 호환)

@implementation FileReader

+ (NSInteger)maxChars { return 12000; }

+ (NSSet *)set:(NSString *)s { return [NSSet setWithArray:[s componentsSeparatedByString:@" "]]; }

+ (NSString *)ext:(NSString *)name {
    NSRange r = [name rangeOfString:@"." options:NSBackwardsSearch];
    return r.location == NSNotFound ? @"" : [[name substringFromIndex:r.location + 1] lowercaseString];
}

+ (NSString *)kindOf:(NSString *)name {
    static NSSet *IMG, *VID, *AUD; static dispatch_once_t once;
    dispatch_once(&once, ^{
        IMG = [self set:@"png jpg jpeg gif webp bmp heic heif tif tiff avif"];
        VID = [self set:@"mp4 mov mkv avi webm m4v 3gp wmv flv mpeg mpg"];
        AUD = [self set:@"mp3 wav m4a aac ogg oga opus flac wma amr aiff"];
    });
    NSString *e = [self ext:name];
    if ([IMG containsObject:e]) return @"image";
    if ([VID containsObject:e]) return @"video";
    if ([AUD containsObject:e]) return @"audio";
    return @"file";
}

+ (NSString *)humanSize:(long long)n {
    double v = (double)n; NSArray *u = @[@"B", @"KB", @"MB", @"GB"]; NSUInteger i = 0;
    while (v >= 1024 && i < u.count - 1) { v /= 1024; i++; }
    if (i == 0) return [NSString stringWithFormat:@"%lldB", (long long)v];
    return [NSString stringWithFormat:@"%.1f%@", v, u[i]];
}

+ (NSString *)mimeOf:(NSString *)name {
    static NSDictionary *M; static dispatch_once_t once;
    dispatch_once(&once, ^{
        M = @{@"png": @"image/png", @"jpg": @"image/jpeg", @"jpeg": @"image/jpeg", @"gif": @"image/gif", @"webp": @"image/webp",
              @"bmp": @"image/bmp", @"heic": @"image/heic", @"heif": @"image/heif", @"mp3": @"audio/mpeg", @"wav": @"audio/wav",
              @"m4a": @"audio/mp4", @"aac": @"audio/aac", @"ogg": @"audio/ogg", @"oga": @"audio/ogg", @"opus": @"audio/ogg",
              @"flac": @"audio/flac", @"mp4": @"video/mp4", @"m4v": @"video/mp4", @"mov": @"video/quicktime", @"webm": @"video/webm",
              @"3gp": @"video/3gpp", @"pdf": @"application/pdf"};
    });
    return M[[self ext:name]] ?: @"application/octet-stream";
}

#pragma mark - 글자 판별

+ (NSString *)decode:(NSData *)d {
    const uint8_t *b = (const uint8_t *)d.bytes; NSUInteger n = d.length;
    if (n >= 3 && b[0] == 0xEF && b[1] == 0xBB && b[2] == 0xBF)
        return [[NSString alloc] initWithBytes:b + 3 length:n - 3 encoding:NSUTF8StringEncoding] ?: @"";
    if (n >= 2 && b[0] == 0xFF && b[1] == 0xFE) return [[NSString alloc] initWithBytes:b + 2 length:n - 2 encoding:NSUTF16LittleEndianStringEncoding] ?: @"";
    if (n >= 2 && b[0] == 0xFE && b[1] == 0xFF) return [[NSString alloc] initWithBytes:b + 2 length:n - 2 encoding:NSUTF16BigEndianStringEncoding] ?: @"";
    NSString *u = [[NSString alloc] initWithData:d encoding:NSUTF8StringEncoding];
    if (u) return u;                                                     // 올바른 UTF-8
    NSString *k = [[NSString alloc] initWithData:d encoding:kCP949Enc];   // 한국어 옛 문서
    if (k) return k;
    return [[NSString alloc] initWithData:d encoding:NSISOLatin1StringEncoding] ?: @"";
}

+ (BOOL)looksBinary:(NSData *)d {
    const uint8_t *b = (const uint8_t *)d.bytes; NSUInteger n = MIN(d.length, (NSUInteger)4096), bad = 0;
    if (n == 0) return NO;
    for (NSUInteger i = 0; i < n; i++) {
        uint8_t c = b[i];
        if (c == 0) return YES;
        if (c < 9 || (c > 13 && c < 32)) bad++;
    }
    return bad * 20 > n;          // 제어문자가 5% 넘으면 바이너리
}

static NSString *RE(NSString *s, NSString *pat, NSString *rep, NSRegularExpressionOptions o) {
    NSRegularExpression *re = [NSRegularExpression regularExpressionWithPattern:pat options:o error:nil];
    return re ? [re stringByReplacingMatchesInString:s options:0 range:NSMakeRange(0, s.length) withTemplate:rep] : s;
}

+ (NSString *)stripTags:(NSString *)s {
    if (!s) return @"";
    NSRegularExpressionOptions ci = NSRegularExpressionCaseInsensitive, cis = NSRegularExpressionCaseInsensitive | NSRegularExpressionDotMatchesLineSeparators;
    s = RE(s, @"<(script|style)[^>]*>.*?</\\1>", @" ", cis);
    s = RE(s, @"</(p|div|br|tr|li|h[1-6]|text:p|w:p|a:p)\\s*>", @"\n", ci);
    s = RE(s, @"<br\\s*/?>", @"\n", ci);
    s = RE(s, @"<[^>]+>", @" ", 0);
    s = [s stringByReplacingOccurrencesOfString:@"&nbsp;" withString:@" "];
    s = [s stringByReplacingOccurrencesOfString:@"&lt;" withString:@"<"];
    s = [s stringByReplacingOccurrencesOfString:@"&gt;" withString:@">"];
    s = [s stringByReplacingOccurrencesOfString:@"&quot;" withString:@"\""];
    s = [s stringByReplacingOccurrencesOfString:@"&apos;" withString:@"'"];
    s = [s stringByReplacingOccurrencesOfString:@"&amp;" withString:@"&"];
    s = RE(s, @"[ \\t\\x0B\\f\\r]+", @" ", 0);
    s = RE(s, @"\\n\\s*\\n+", @"\n\n", 0);
    return [s stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
}

#pragma mark - ZIP 계열

+ (NSString *)entry:(MiniZip *)z name:(NSString *)name {
    MiniZipEntry *e = [z entryNamed:name];
    if (!e) return @"";
    NSData *d = [z dataFor:e maxBytes:64ull * 1024 * 1024 error:nil];
    return d ? ([[NSString alloc] initWithData:d encoding:NSUTF8StringEncoding] ?: @"") : @"";
}

/// 이름 안의 첫 숫자로 비교(slide2 < slide10). 숫자가 없으면 글자 비교.
+ (NSArray<NSString *> *)numericSorted:(NSArray<NSString *> *)names {
    NSRegularExpression *d = [NSRegularExpression regularExpressionWithPattern:@"\\d+" options:0 error:nil];
    return [names sortedArrayWithOptions:NSSortStable usingComparator:^NSComparisonResult(NSString *a, NSString *b) {
        NSTextCheckingResult *x = [d firstMatchInString:a options:0 range:NSMakeRange(0, a.length)];
        NSTextCheckingResult *y = [d firstMatchInString:b options:0 range:NSMakeRange(0, b.length)];
        if (x && y) {
            long long p = [[a substringWithRange:x.range] longLongValue], q = [[b substringWithRange:y.range] longLongValue];
            return p < q ? NSOrderedAscending : (p > q ? NSOrderedDescending : NSOrderedSame);
        }
        return [a compare:b];
    }];
}

+ (BOOL)name:(NSString *)n matches:(NSString *)pat {
    NSRegularExpression *re = [NSRegularExpression regularExpressionWithPattern:[NSString stringWithFormat:@"^(?:%@)$", pat] options:0 error:nil];
    return [re firstMatchInString:n options:0 range:NSMakeRange(0, n.length)] != nil;
}

+ (NSString *)readXlsx:(MiniZip *)z names:(NSArray<NSString *> *)names {
    NSMutableArray<NSString *> *shared = [NSMutableArray array];
    NSString *ss = [self entry:z name:@"xl/sharedStrings.xml"];
    NSRegularExpressionOptions cis = NSRegularExpressionCaseInsensitive | NSRegularExpressionDotMatchesLineSeparators;
    NSRegularExpression *si = [NSRegularExpression regularExpressionWithPattern:@"<si>(.*?)</si>" options:cis error:nil];
    for (NSTextCheckingResult *m in [si matchesInString:ss options:0 range:NSMakeRange(0, ss.length)])
        [shared addObject:[[self stripTags:[ss substringWithRange:[m rangeAtIndex:1]]] stringByReplacingOccurrencesOfString:@"\n" withString:@" "]];
    NSRegularExpression *rowRe = [NSRegularExpression regularExpressionWithPattern:@"<row[^>]*>(.*?)</row>" options:cis error:nil];
    NSRegularExpression *cRe = [NSRegularExpression regularExpressionWithPattern:@"<c([^>]*?)(?:/>|>(.*?)</c>)" options:cis error:nil];
    NSRegularExpression *vRe = [NSRegularExpression regularExpressionWithPattern:@"<v>(.*?)</v>" options:cis error:nil];
    NSMutableString *sb = [NSMutableString string];
    int sheet = 0;
    for (NSString *n in [self numericSorted:names]) {
        if (![self name:n matches:@"xl/worksheets/sheet\\d+\\.xml"]) continue;
        [sb appendFormat:@"--- 시트 %d ---\n", ++sheet];
        NSString *xml = [self entry:z name:n];
        int rows = 0;
        for (NSTextCheckingResult *row in [rowRe matchesInString:xml options:0 range:NSMakeRange(0, xml.length)]) {
            if (rows++ >= 500) break;
            NSString *rx = [xml substringWithRange:[row rangeAtIndex:1]];
            NSMutableArray *cells = [NSMutableArray array];
            for (NSTextCheckingResult *c in [cRe matchesInString:rx options:0 range:NSMakeRange(0, rx.length)]) {
                NSString *attrs = [rx substringWithRange:[c rangeAtIndex:1]];
                NSString *inner = [c rangeAtIndex:2].location == NSNotFound ? @"" : [rx substringWithRange:[c rangeAtIndex:2]];
                NSTextCheckingResult *v = [vRe firstMatchInString:inner options:0 range:NSMakeRange(0, inner.length)];
                NSString *val = v ? [inner substringWithRange:[v rangeAtIndex:1]] : @"";
                if ([attrs containsString:@"t=\"s\""] && val.length) {
                    NSInteger k = [[val stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet] integerValue];
                    if (k >= 0 && k < (NSInteger)shared.count) val = shared[k];
                } else if ([attrs containsString:@"t=\"inlineStr\""]) val = [self stripTags:inner];
                [cells addObject:val];
            }
            [sb appendFormat:@"%@\n", [cells componentsJoinedByString:@"\t"]];
        }
    }
    return [sb stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
}

+ (NSString *)readZipText:(NSString *)path kind:(NSString *)kind error:(NSString **)error {
    MiniZip *z = [MiniZip openPath:path error:error];
    if (!z) return nil;
    NSMutableArray<NSString *> *names = [NSMutableArray array];
    for (MiniZipEntry *e in z.entries) [names addObject:e.name];
    NSMutableString *sb = [NSMutableString string];
    if ([kind isEqualToString:@"docx"]) return [self stripTags:[self entry:z name:@"word/document.xml"]];
    if ([@[@"odt", @"ods", @"odp"] containsObject:kind]) return [self stripTags:[self entry:z name:@"content.xml"]];
    if ([kind isEqualToString:@"hwpx"]) {
        for (NSString *n in [names sortedArrayUsingSelector:@selector(compare:)])
            if ([n hasPrefix:@"Contents/section"] && [n hasSuffix:@".xml"]) [sb appendFormat:@"%@\n", [self stripTags:[self entry:z name:n]]];
        return [sb stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    }
    if ([kind isEqualToString:@"xlsx"]) return [self readXlsx:z names:names];
    if ([kind isEqualToString:@"pptx"]) {
        for (NSString *n in [self numericSorted:names]) if ([self name:n matches:@"ppt/slides/slide\\d+\\.xml"]) {
            NSString *num = RE(n, @"\\D+", @"", 0);          // 파일 이름의 번호가 곧 슬라이드 번호
            [sb appendFormat:@"--- 슬라이드 %@ ---\n%@\n", num, [self stripTags:[self entry:z name:n]]];
        }
        return [sb stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    }
    if ([kind isEqualToString:@"epub"]) {
        NSRegularExpression *h = [NSRegularExpression regularExpressionWithPattern:@"^.*\\.(x?html?)$" options:NSRegularExpressionCaseInsensitive error:nil];
        for (NSString *n in names) if ([h firstMatchInString:n options:0 range:NSMakeRange(0, n.length)])
            [sb appendFormat:@"%@\n\n", [self stripTags:[self entry:z name:n]]];
        return [sb stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    }
    // 일반 zip: 목록
    [sb appendFormat:@"[압축 파일: 항목 %lu개]\n", (unsigned long)names.count];
    int shown = 0;
    for (MiniZipEntry *e in z.entries) {
        if (e.isDirectory) [sb appendFormat:@"- %@/\n", [e.name substringToIndex:e.name.length - 1]];
        else [sb appendFormat:@"- %@ (%@)\n", e.name, [self humanSize:(long long)e.size]];
        if (++shown >= 300) { [sb appendString:@"… 이하 생략\n"]; break; }
    }
    [sb appendString:@"안의 파일 하나를 읽으려면 read_uploaded_zip_member(name, member) 를 쓰세요."];
    return sb;
}

+ (NSString *)readZipMember:(NSString *)path member:(NSString *)member length:(NSInteger)length {
    NSString *err = nil;
    MiniZip *z = [MiniZip openPath:path error:&err];
    if (!z) return [NSString stringWithFormat:@"압축 항목을 읽지 못했어요: %@", err ?: @"알 수 없는 오류"];
    MiniZipEntry *e = [z entryNamed:member];
    if (!e) for (MiniZipEntry *x in z.entries) if ([x.name hasSuffix:member]) { e = x; break; }    // 이름 일부로도 찾는다
    if (!e) return [NSString stringWithFormat:@"압축 파일 안에 '%@' 이(가) 없어요.", member];
    if (e.size > 30ull * 1024 * 1024) return [NSString stringWithFormat:@"항목이 너무 커요(%@).", [self humanSize:(long long)e.size]];
    NSData *b = [z dataFor:e maxBytes:30ull * 1024 * 1024 error:&err];
    if (!b) return [NSString stringWithFormat:@"압축 항목을 읽지 못했어요: %@", err ?: @""];
    if ([self looksBinary:b]) return [NSString stringWithFormat:@"[%@] 은(는) 글자 파일이 아니에요(%@, %@).", member, [self humanSize:(long long)b.length], [self kindOf:member]];
    NSString *t = [self decode:b];
    return (NSInteger)t.length > length ? [NSString stringWithFormat:@"%@\n… (%lu자 중 앞부분)", [t substringToIndex:length], (unsigned long)t.length] : t;
}

#pragma mark - CSV

+ (NSString *)readCsv:(NSString *)text delim:(NSString *)delim {
    NSArray *lines = [RE(text, @"\\r\\n", @"\n", 0) componentsSeparatedByString:@"\n"];
    // 자바 split 처럼 끝의 빈 줄은 버린다
    NSInteger cnt = lines.count; while (cnt > 0 && [lines[cnt - 1] length] == 0) cnt--;
    NSMutableString *sb = [NSMutableString string];
    NSInteger shown = MIN(cnt, (NSInteger)200);
    for (NSInteger i = 0; i < shown; i++) [sb appendFormat:@"%@\n", [lines[i] stringByReplacingOccurrencesOfString:delim withString:@"\t"]];
    if (cnt > shown) [sb appendFormat:@"… 전체 %ld줄 중 앞 %ld줄", (long)cnt, (long)shown];
    return [sb stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
}

#pragma mark - 진입점

+ (NSString *)read:(NSString *)path start:(NSInteger)start length:(NSInteger)length {
    if (length <= 0) length = [self maxChars];
    if (start < 0) start = 0;
    NSString *name = path.lastPathComponent, *e = [self ext:name], *kind = [self kindOf:name];
    if ([kind isEqualToString:@"image"]) return [NSString stringWithFormat:@"[이미지 파일 %@] 이미지는 대화에 첨부하면 AI 가 직접 봅니다. (글자 읽기 대상이 아니에요)", name];
    if ([kind isEqualToString:@"audio"]) return [NSString stringWithFormat:@"[오디오 파일 %@] 오디오는 대화에 첨부하면 AI 가 직접 듣습니다.", name];
    if ([kind isEqualToString:@"video"]) return [NSString stringWithFormat:@"[영상 파일 %@] 영상은 대화에 첨부하면 AI 가 프레임과 소리로 이해합니다.", name];
    if ([e isEqualToString:@"pdf"]) return [NSString stringWithFormat:@"[PDF %@] PDF 는 대화에 첨부하면 페이지 이미지로 바꿔 AI 가 직접 봅니다.", name];
    NSString *body = nil, *err = nil;
    if ([@[@"docx", @"xlsx", @"pptx", @"odt", @"ods", @"odp", @"epub", @"hwpx"] containsObject:e]) body = [self readZipText:path kind:e error:&err];
    else if ([@[@"zip", @"jar", @"apk", @"ipa"] containsObject:e]) body = [self readZipText:path kind:@"zip" error:&err];
    else {
        NSData *b = [NSData dataWithContentsOfFile:path];
        if (!b) return [NSString stringWithFormat:@"[%@] 읽지 못했어요: 파일을 열 수 없어요", name];
        if ([e isEqualToString:@"csv"]) body = [self readCsv:[self decode:b] delim:@","];
        else if ([e isEqualToString:@"tsv"]) body = [self readCsv:[self decode:b] delim:@"\t"];
        else if ([@[@"html", @"htm", @"xml", @"svg", @"rtf"] containsObject:e]) body = [self stripTags:[self decode:b]];
        else {
            if ([self looksBinary:b]) return [NSString stringWithFormat:@"[%@] 글자로 읽을 수 없는 바이너리 파일이에요(%@). 형식: .%@", name, [self humanSize:(long long)b.length], e.length ? e : @"(없음)"];
            body = [self decode:b];
        }
    }
    if (!body) return [NSString stringWithFormat:@"[%@] 읽지 못했어요: %@", name, err ?: @"알 수 없는 오류"];
    if (body.length == 0) return [NSString stringWithFormat:@"[%@] 읽을 수 있는 글자가 없어요.", name];
    NSInteger total = body.length;
    if (start >= total) return [NSString stringWithFormat:@"[%@] 시작 위치(%ld)가 전체 길이(%ld자)를 넘었어요.", name, (long)start, (long)total];
    NSInteger end = MIN(total, start + length);
    NSString *out = [body substringWithRange:NSMakeRange(start, end - start)];
    if (end < total) out = [out stringByAppendingFormat:@"\n… (전체 %ld자 중 %ld~%ld. 이어서 읽으려면 start=%ld 로 다시 부르세요)", (long)total, (long)start, (long)end, (long)end];
    return out;
}
@end
