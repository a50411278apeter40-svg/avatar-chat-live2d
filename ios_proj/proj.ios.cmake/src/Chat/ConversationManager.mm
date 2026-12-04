#import "ConversationManager.h"

@implementation ConvItem
@end

static NSString *Now(void) {
    static NSDateFormatter *f; static dispatch_once_t once;
    dispatch_once(&once, ^{ f = [NSDateFormatter new]; f.dateFormat = @"yyyy-MM-dd HH:mm:ss"; f.locale = [NSLocale localeWithLocaleIdentifier:@"ko_KR"]; });
    return [f stringFromDate:[NSDate date]];
}
static long long NowMs(void) { return (long long)([[NSDate date] timeIntervalSince1970] * 1000.0); }

@implementation ConversationManager {
    NSString *_root;
    NSMutableArray<ConvItem *> *_items;
    NSString *_currentId;
}

- (NSString *)currentId { @synchronized (self) { return _currentId; } }

- (instancetype)initWithRoot:(NSString *)root {
    if ((self = [super init])) {
        _root = root; _items = [NSMutableArray array]; _currentId = @"";
        [NSFileManager.defaultManager createDirectoryAtPath:root withIntermediateDirectories:YES attributes:nil error:nil];
        [self loadIndex];
        [self migrateLegacy];
        if (_items.count == 0) [self newConversation:@"새 대화"];
        if ([self itemFor:_currentId] == nil) _currentId = [self sorted].firstObject.cid;
        [self saveIndex];
    }
    return self;
}

#pragma mark - 색인

- (BOOL)isDir:(NSString *)p { BOOL d = NO; return [NSFileManager.defaultManager fileExistsAtPath:p isDirectory:&d] && d; }

- (ConvItem *)make:(NSString *)cid title:(NSString *)t created:(NSString *)c updated:(NSString *)u count:(NSInteger)n order:(long long)o {
    ConvItem *x = [ConvItem new]; x.cid = cid; x.title = t; x.created = c; x.updated = u; x.count = n; x.order = o; return x;
}

- (void)loadIndex {
    [_items removeAllObjects];
    NSData *d = [NSData dataWithContentsOfFile:[_root stringByAppendingPathComponent:@"index.json"]];
    NSDictionary *o = d ? [NSJSONSerialization JSONObjectWithData:d options:0 error:nil] : nil;
    if (![o isKindOfClass:NSDictionary.class]) { _currentId = @""; [self rebuildFromFolders]; return; }
    _currentId = [o[@"current"] isKindOfClass:NSString.class] ? o[@"current"] : @"";
    for (NSDictionary *x in ([o[@"items"] isKindOfClass:NSArray.class] ? o[@"items"] : @[])) {
        if (![x isKindOfClass:NSDictionary.class] || ![x[@"id"] isKindOfClass:NSString.class]) continue;
        NSString *cid = x[@"id"];
        if (![self isDir:[_root stringByAppendingPathComponent:[@"c_" stringByAppendingString:cid]]]) continue;
        [_items addObject:[self make:cid title:x[@"title"] ?: @"대화" created:x[@"created"] ?: Now() updated:x[@"updated"] ?: Now()
                               count:[x[@"count"] integerValue] order:[x[@"order"] longLongValue]]];
    }
}

- (void)rebuildFromFolders {
    for (NSString *n in [NSFileManager.defaultManager contentsOfDirectoryAtPath:_root error:nil]) {
        if (![n hasPrefix:@"c_"] || ![self isDir:[_root stringByAppendingPathComponent:n]]) continue;
        NSString *cid = [n substringFromIndex:2], *title = @"이전 대화", *created = Now();
        NSData *d = [NSData dataWithContentsOfFile:[[_root stringByAppendingPathComponent:n] stringByAppendingPathComponent:@"meta.json"]];
        NSDictionary *m = d ? [NSJSONSerialization JSONObjectWithData:d options:0 error:nil] : nil;
        if ([m isKindOfClass:NSDictionary.class]) { title = m[@"title"] ?: title; created = m[@"created"] ?: created; }
        [_items addObject:[self make:cid title:title created:created updated:created count:0 order:0]];
    }
}

- (void)saveIndex {
    @synchronized (self) {
        NSMutableArray *a = [NSMutableArray array];
        for (ConvItem *x in _items)
            [a addObject:@{@"id": x.cid, @"title": x.title ?: @"", @"created": x.created ?: @"", @"updated": x.updated ?: @"", @"count": @(x.count), @"order": @(x.order)}];
        NSData *d = [NSJSONSerialization dataWithJSONObject:@{@"current": _currentId ?: @"", @"items": a} options:0 error:nil];
        if (!d) return;
        NSString *tmp = [_root stringByAppendingPathComponent:@"index.json.tmp"], *dst = [_root stringByAppendingPathComponent:@"index.json"];
        [d writeToFile:tmp atomically:NO];
        [NSFileManager.defaultManager removeItemAtPath:dst error:nil];
        [NSFileManager.defaultManager moveItemAtPath:tmp toPath:dst error:nil];
    }
}

- (void)writeMeta:(NSString *)cid title:(NSString *)title {
    NSData *d = [NSJSONSerialization dataWithJSONObject:@{@"title": title ?: @"", @"created": Now()} options:0 error:nil];
    [d writeToFile:[[self folderFor:cid] stringByAppendingPathComponent:@"meta.json"] atomically:YES];
}

/// 예전 단일 대화를 '이전 대화' 하나로 옮긴다. 이미 옮겼거나 예전 기록이 없으면 아무것도 하지 않는다.
- (void)migrateLegacy {
    NSFileManager *fm = NSFileManager.defaultManager;
    NSString *oldLog = [_root stringByAppendingPathComponent:@"log.jsonl"], *oldState = [_root stringByAppendingPathComponent:@"state.json"];
    NSString *mark = [_root stringByAppendingPathComponent:@".migrated"];
    BOOL hasLog = [fm fileExistsAtPath:oldLog], hasState = [fm fileExistsAtPath:oldState];
    if ([fm fileExistsAtPath:mark] || (!hasLog && !hasState)) return;                 // 한 번만(지운 대화가 되살아나지 않게)
    for (ConvItem *x in _items) if ([x.cid isEqualToString:@"legacy"]) { [fm createFileAtPath:mark contents:[NSData data] attributes:nil]; return; }
    NSString *dir = [self folderFor:@"legacy"];
    [fm createDirectoryAtPath:dir withIntermediateDirectories:YES attributes:nil error:nil];
    NSInteger count = 0;
    if (hasLog) {
        [fm removeItemAtPath:[dir stringByAppendingPathComponent:@"log.jsonl"] error:nil];
        [fm copyItemAtPath:oldLog toPath:[dir stringByAppendingPathComponent:@"log.jsonl"] error:nil];
        NSString *all = [NSString stringWithContentsOfFile:oldLog encoding:NSUTF8StringEncoding error:nil];
        for (NSString *ln in [all componentsSeparatedByString:@"\n"]) if (ln.length) count++;
    }
    if (hasState) {
        [fm removeItemAtPath:[dir stringByAppendingPathComponent:@"state.json"] error:nil];
        [fm copyItemAtPath:oldState toPath:[dir stringByAppendingPathComponent:@"state.json"] error:nil];
    }
    [self writeMeta:@"legacy" title:@"이전 대화"];
    NSString *t = Now();
    [_items addObject:[self make:@"legacy" title:@"이전 대화" created:t updated:t count:count order:1]];
    _currentId = @"legacy";                         // 사용자가 이어 쓰던 대화를 그대로 보여 준다
    [fm createFileAtPath:mark contents:[NSData data] attributes:nil];
}

#pragma mark - 조회

- (NSString *)folderFor:(NSString *)cid {
    @synchronized (self) {
        NSString *c = cid.length ? cid : _currentId;
        return [_root stringByAppendingPathComponent:[@"c_" stringByAppendingString:c ?: @""]];
    }
}
- (NSString *)filesDirFor:(NSString *)cid {
    NSString *d = [[self folderFor:cid] stringByAppendingPathComponent:@"files"];
    [NSFileManager.defaultManager createDirectoryAtPath:d withIntermediateDirectories:YES attributes:nil error:nil];
    return d;
}
- (ConvItem *)itemFor:(NSString *)cid {
    @synchronized (self) { for (ConvItem *x in _items) if ([x.cid isEqualToString:cid]) return x; return nil; }
}
- (NSArray<ConvItem *> *)sorted {
    return [_items sortedArrayUsingComparator:^NSComparisonResult(ConvItem *a, ConvItem *b) {
        if (a.order != b.order) return a.order > b.order ? NSOrderedAscending : NSOrderedDescending;   // 최근이 앞
        return [b.updated compare:a.updated];
    }];
}
- (NSArray<ConvItem *> *)listing { @synchronized (self) { return [self sorted]; } }

- (NSArray<ConvItem *> *)search:(NSString *)query {
    @synchronized (self) {
        NSString *q = [[query ?: @"" stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet] lowercaseString];
        if (q.length == 0) return [self sorted];
        NSMutableArray *out = [NSMutableArray array];
        for (ConvItem *x in [self sorted]) {
            if ([[x.title lowercaseString] containsString:q]) { [out addObject:x]; continue; }
            NSString *all = [NSString stringWithContentsOfFile:[[self folderFor:x.cid] stringByAppendingPathComponent:@"log.jsonl"] encoding:NSUTF8StringEncoding error:nil];
            if (all && [[all lowercaseString] containsString:q]) [out addObject:x];
        }
        return out;
    }
}

#pragma mark - 변경

- (NSString *)newConversation:(NSString *)title {
    @synchronized (self) {
        for (ConvItem *x in _items) if (x.count == 0 && [x.title isEqualToString:@"새 대화"]) {   // 빈 대화가 쌓이지 않게 재사용
            _currentId = x.cid; x.order = NowMs(); x.updated = Now(); [self saveIndex]; return x.cid;
        }
        NSString *cid = [[[[NSUUID UUID] UUIDString] stringByReplacingOccurrencesOfString:@"-" withString:@""] substringToIndex:10].lowercaseString;
        [NSFileManager.defaultManager createDirectoryAtPath:[self folderFor:cid] withIntermediateDirectories:YES attributes:nil error:nil];
        [self writeMeta:cid title:title];
        NSString *t = Now();
        [_items addObject:[self make:cid title:title created:t updated:t count:0 order:NowMs()]];
        _currentId = cid;
        [self saveIndex];
        return cid;
    }
}

- (BOOL)switchTo:(NSString *)cid {
    @synchronized (self) {
        if (![self itemFor:cid]) return NO;
        _currentId = cid; [self saveIndex]; return YES;
    }
}

- (void)rename:(NSString *)cid title:(NSString *)title {
    @synchronized (self) {
        ConvItem *x = [self itemFor:cid];
        NSString *t = [title ?: @"" stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
        if (!x || t.length == 0) return;
        x.title = t.length > 60 ? [t substringToIndex:60] : t;
        [self writeMeta:cid title:x.title]; [self saveIndex];
    }
}

/// 메시지가 오갈 때마다 호출: 개수·최근 수정 갱신, 첫 사용자 발화로 제목을 자동으로 정한다.
- (void)touch:(NSString *)cid count:(NSInteger)count firstUser:(NSString *)firstUser {
    @synchronized (self) {
        ConvItem *x = [self itemFor:cid];
        if (!x) return;
        x.count = count; x.order = NowMs(); x.updated = Now();
        if ([x.title isEqualToString:@"새 대화"] && [[firstUser ?: @"" stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet] length] > 0) {
            x.title = [ConversationManager autoTitle:firstUser];
            [self writeMeta:cid title:x.title];
        }
        [self saveIndex];
    }
}

/// 대화를 지운다(기록+올린 파일 폴더 전체). 마지막 하나를 지우면 새 빈 대화를 만든다.
- (BOOL)deleteConversation:(NSString *)cid {
    @synchronized (self) {
        ConvItem *x = [self itemFor:cid];
        if (!x) return NO;
        [NSFileManager.defaultManager removeItemAtPath:[self folderFor:cid] error:nil];
        [_items removeObject:x];
        if (_items.count == 0) [self newConversation:@"새 대화"];
        else if ([_currentId isEqualToString:cid]) _currentId = [self sorted].firstObject.cid;
        [self saveIndex];
        return YES;
    }
}

+ (NSString *)autoTitle:(NSString *)text {
    NSString *t = text ?: @"";
    t = [t stringByReplacingOccurrencesOfString:@"\\[[^\\]]*\\]" withString:@" " options:NSRegularExpressionSearch range:NSMakeRange(0, t.length)];
    t = [t stringByReplacingOccurrencesOfString:@"\\s+" withString:@" " options:NSRegularExpressionSearch range:NSMakeRange(0, t.length)];
    t = [t stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    if (t.length == 0) return @"새 대화";
    return t.length > 24 ? [[t substringToIndex:24] stringByAppendingString:@"…"] : t;
}
@end
