#import "Attachments.h"
#import "FileReader.h"

@implementation Attachments

+ (long long)maxUploadBytes { return 200LL * 1024 * 1024; }
+ (long long)maxInlineBytes { return 18LL * 1024 * 1024; }

static NSString *Now(void) {
    static NSDateFormatter *f; static dispatch_once_t once;
    dispatch_once(&once, ^{ f = [NSDateFormatter new]; f.dateFormat = @"yyyy-MM-dd HH:mm:ss"; f.locale = [NSLocale localeWithLocaleIdentifier:@"ko_KR"]; });
    return [f stringFromDate:[NSDate date]];
}

+ (NSString *)safeName:(NSString *)name {
    NSString *n = name ?: @"";
    n = [n stringByReplacingOccurrencesOfString:@"[\\\\/:*?\"<>|\\x00-\\x1f]" withString:@"_" options:NSRegularExpressionSearch range:NSMakeRange(0, n.length)];
    n = [n stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    n = [n stringByReplacingOccurrencesOfString:@"^[ .]+|[ .]+$" withString:@"" options:NSRegularExpressionSearch range:NSMakeRange(0, n.length)];
    if (n.length == 0) n = @"file";
    return n.length > 120 ? [n substringToIndex:120] : n;
}

/// 같은 이름이면 stem_1.ext, stem_2.ext ...
+ (NSString *)uniquePathIn:(NSString *)dir name:(NSString *)name {
    NSFileManager *fm = NSFileManager.defaultManager;
    NSString *dst = [dir stringByAppendingPathComponent:name];
    NSString *stem = name, *ext = @"";
    NSRange dot = [name rangeOfString:@"." options:NSBackwardsSearch];
    if (dot.location != NSNotFound && dot.location > 0) { stem = [name substringToIndex:dot.location]; ext = [name substringFromIndex:dot.location]; }
    int n = 1;
    while ([fm fileExistsAtPath:dst]) dst = [dir stringByAppendingPathComponent:[NSString stringWithFormat:@"%@_%d%@", stem, n++, ext]];
    return dst;
}

+ (NSDictionary *)metaFor:(NSString *)path size:(long long)size {
    NSString *name = path.lastPathComponent;
    return @{@"name": name, @"path": path, @"size": @(size), @"kind": [FileReader kindOf:name], @"t": Now()};
}

+ (NSDictionary *)saveData:(NSData *)data displayName:(NSString *)displayName filesDir:(NSString *)filesDir error:(NSString **)error {
    [NSFileManager.defaultManager createDirectoryAtPath:filesDir withIntermediateDirectories:YES attributes:nil error:nil];
    if ((long long)data.length > [self maxUploadBytes]) { if (error) *error = @"파일이 너무 커요. 200MB 이하만 올릴 수 있어요."; return nil; }
    NSString *dst = [self uniquePathIn:filesDir name:[self safeName:displayName]];
    if (![data writeToFile:dst atomically:YES]) { if (error) *error = @"파일을 저장하지 못했어요."; return nil; }
    return [self metaFor:dst size:(long long)data.length];
}

+ (NSDictionary *)saveFile:(NSString *)src displayName:(NSString *)displayName filesDir:(NSString *)filesDir error:(NSString **)error {
    NSFileManager *fm = NSFileManager.defaultManager;
    NSDictionary *at = [fm attributesOfItemAtPath:src error:nil];
    if (!at || ![at[NSFileType] isEqualToString:NSFileTypeRegular]) { if (error) *error = [NSString stringWithFormat:@"파일이 없어요: %@", src.lastPathComponent]; return nil; }
    long long size = [at[NSFileSize] longLongValue];
    if (size > [self maxUploadBytes]) { if (error) *error = @"파일이 너무 커요. 200MB 이하만 올릴 수 있어요."; return nil; }
    [fm createDirectoryAtPath:filesDir withIntermediateDirectories:YES attributes:nil error:nil];
    NSString *dst = [self uniquePathIn:filesDir name:[self safeName:displayName.length ? displayName : src.lastPathComponent]];
    NSError *e = nil;
    if (![fm copyItemAtPath:src toPath:dst error:&e]) { if (error) *error = @"파일을 복사하지 못했어요."; return nil; }
    return [self metaFor:dst size:size];
}

#pragma mark - 모델 입력 블록

static NSDictionary *TextPart(NSString *s) { return @{@"text": s}; }
static NSDictionary *Inline(NSString *mime, NSData *data) {
    return @{@"inlineData": @{@"mimeType": mime, @"data": [data base64EncodedStringWithOptions:0]}};
}

+ (NSArray<NSDictionary *> *)partsFor:(NSDictionary *)att decoder:(id<MediaDecoder>)dec {
    NSMutableArray *out = [NSMutableArray array];
    NSString *path = att[@"path"] ?: @"";
    NSString *name = att[@"name"] ?: path.lastPathComponent;
    NSString *kind = att[@"kind"] ?: [FileReader kindOf:name];
    NSDictionary *fa = [NSFileManager.defaultManager attributesOfItemAtPath:path error:nil];
    BOOL isFile = [fa[NSFileType] isEqualToString:NSFileTypeRegular];
    long long size = att[@"size"] ? [att[@"size"] longLongValue] : [fa[NSFileSize] longLongValue];
    long long actual = [fa[NSFileSize] longLongValue];
    NSString *head = [NSString stringWithFormat:@"[업로드한 파일: %@ (%@, %@)]", name, [FileReader humanSize:size], kind];
    if (!isFile) { [out addObject:TextPart([head stringByAppendingString:@" (파일이 지워져서 볼 수 없어요)"])]; return out; }
    BOOL pdf = [[FileReader ext:name] isEqualToString:@"pdf"];
    if ([kind isEqualToString:@"image"] || [kind isEqualToString:@"audio"]) {
        BOOL img = [kind isEqualToString:@"image"];
        if (actual > [self maxInlineBytes]) {
            [out addObject:TextPart([head stringByAppendingString:img ? @" (이미지가 너무 커서 보내지 못했어요)" : @" (오디오가 너무 길어서 보내지 못했어요. 18MB 이하만 가능해요)"])];
            return out;
        }
        NSData *d = [NSData dataWithContentsOfFile:path];
        if (!d) { [out addObject:TextPart([head stringByAppendingString:@" (멀티모달 변환 실패: 파일을 읽지 못했어요. read_uploaded_file 도구로 정보를 확인하세요.)"])]; return out; }
        [out addObject:TextPart(head)];
        [out addObject:Inline([FileReader mimeOf:name], d)];
    } else if ([kind isEqualToString:@"video"]) {
        if (!dec) { [out addObject:TextPart([head stringByAppendingString:@" (이 환경에서는 영상을 풀 수 없어요)"])]; return out; }
        NSString *err = nil;
        NSArray<NSData *> *frames = [dec videoFramesOf:path max:8 error:&err];
        if (!frames) { [out addObject:TextPart([NSString stringWithFormat:@"%@ (멀티모달 변환 실패: %@. read_uploaded_file 도구로 정보를 확인하세요.)", head, err ?: @"오류"])]; return out; }
        [out addObject:TextPart([NSString stringWithFormat:@"%@ 영상에서 균등 간격으로 뽑은 프레임 %lu장%@예요.", head, (unsigned long)frames.count, frames.count ? @"과 소리" : @""])];
        for (NSUInteger i = 0; i < frames.count; i++) {
            [out addObject:TextPart([NSString stringWithFormat:@"프레임 %lu/%lu", (unsigned long)i + 1, (unsigned long)frames.count])];
            [out addObject:Inline(@"image/jpeg", frames[i])];
        }
        NSData *snd = [dec videoAudioOf:path];
        if (snd.length > 0 && (long long)snd.length <= [self maxInlineBytes]) [out addObject:Inline([dec videoAudioMime], snd)];
    } else if (pdf) {
        if (!dec) { [out addObject:TextPart([head stringByAppendingString:@" (이 환경에서는 PDF 를 그릴 수 없어요)"])]; return out; }
        NSString *err = nil;
        NSArray<NSData *> *pages = [dec pdfPagesOf:path max:6 error:&err];
        if (!pages) { [out addObject:TextPart([NSString stringWithFormat:@"%@ (멀티모달 변환 실패: %@. read_uploaded_file 도구로 정보를 확인하세요.)", head, err ?: @"오류"])]; return out; }
        [out addObject:TextPart([NSString stringWithFormat:@"%@ PDF 앞쪽 %lu쪽을 이미지로 바꿨어요. 더 많은 쪽이 필요하면 사용자에게 말해 달라고 하세요.", head, (unsigned long)pages.count])];
        for (NSUInteger i = 0; i < pages.count; i++) { [out addObject:TextPart([NSString stringWithFormat:@"PDF %lu쪽", (unsigned long)i + 1])]; [out addObject:Inline(@"image/jpeg", pages[i])]; }
    } else {
        [out addObject:TextPart([NSString stringWithFormat:@"%@ 이 파일은 read_uploaded_file(name='%@') 도구로 읽을 수 있어요.", head, name])];
    }
    return out;
}

+ (NSArray<NSDictionary *> *)messageParts:(NSString *)userText atts:(NSArray<NSDictionary *> *)atts decoder:(id<MediaDecoder>)dec {
    NSMutableArray *a = [NSMutableArray array];
    NSString *t = [userText ?: @"" stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    [a addObject:TextPart(t.length == 0 ? @"(첨부 파일을 확인해 주세요)" : userText)];
    for (NSDictionary *att in atts) [a addObjectsFromArray:[self partsFor:att decoder:dec]];
    return a;
}

+ (NSString *)describe:(NSDictionary *)att {
    return [NSString stringWithFormat:@"%@ (%@)", att[@"name"] ?: @"", [FileReader humanSize:[att[@"size"] longLongValue]]];
}
@end
