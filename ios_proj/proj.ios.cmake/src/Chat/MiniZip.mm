#import "MiniZip.h"
#include <zlib.h>

/// CP949(DOS 한국어). CFStringConvertEncodingToNSStringEncoding(kCFStringEncodingDOSKorean=0x0422) 의 값과 같다.
static const NSStringEncoding kCP949 = (NSStringEncoding)0x80000422;

@implementation MiniZipEntry
- (BOOL)isDirectory { return [_name hasSuffix:@"/"]; }
@end

static inline uint16_t U16(const uint8_t *p) { return (uint16_t)(p[0] | (p[1] << 8)); }
static inline uint32_t U32(const uint8_t *p) { return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24); }
static inline uint64_t U64(const uint8_t *p) { return (uint64_t)U32(p) | ((uint64_t)U32(p + 4) << 32); }

@implementation MiniZip {
    NSData *_data;
    NSMutableArray<MiniZipEntry *> *_entries;
    NSMutableDictionary<NSString *, MiniZipEntry *> *_byName;
}
- (NSArray<MiniZipEntry *> *)entries { return _entries; }

+ (instancetype)openPath:(NSString *)path error:(NSString **)error {
    NSData *d = [NSData dataWithContentsOfFile:path options:NSDataReadingMappedIfSafe error:nil];
    if (!d) { if (error) *error = @"파일을 열 수 없어요"; return nil; }
    MiniZip *z = [MiniZip new];
    z->_data = d; z->_entries = [NSMutableArray array]; z->_byName = [NSMutableDictionary dictionary];
    if (![z parse:error]) return nil;
    return z;
}

- (BOOL)parse:(NSString **)error {
    const uint8_t *b = (const uint8_t *)_data.bytes;
    NSUInteger n = _data.length;
    if (n < 22) { if (error) *error = @"압축 파일이 아니에요(너무 짧음)"; return NO; }
    // 끝에서 '중앙 디렉터리 끝' 서명(0x06054b50)을 찾는다(주석 최대 65535)
    NSInteger eocd = -1;
    NSInteger lo = MAX((NSInteger)0, (NSInteger)n - 22 - 65535);
    for (NSInteger i = (NSInteger)n - 22; i >= lo; i--) if (U32(b + i) == 0x06054b50) { eocd = i; break; }
    if (eocd < 0) { if (error) *error = @"압축 파일이 아니에요(목록을 찾지 못함)"; return NO; }
    uint64_t count = U16(b + eocd + 10), cdSize = U32(b + eocd + 12), cdOff = U32(b + eocd + 16);
    // ZIP64: 값이 꽉 차 있으면 ZIP64 끝 레코드를 따른다
    if (count == 0xFFFF || cdOff == 0xFFFFFFFF) {
        NSInteger loc = eocd - 20;
        if (loc >= 0 && U32(b + loc) == 0x07064b50) {
            uint64_t z64 = U64(b + loc + 8);
            if (z64 + 56 <= n && U32(b + z64) == 0x06064b50) { count = U64(b + z64 + 32); cdSize = U64(b + z64 + 40); cdOff = U64(b + z64 + 48); }
        }
    }
    if (cdOff + cdSize > n) { if (error) *error = @"압축 파일이 손상됐어요(목록 위치 오류)"; return NO; }
    uint64_t p = cdOff;
    for (uint64_t i = 0; i < count; i++) {
        if (p + 46 > n || U32(b + p) != 0x02014b50) { if (error) *error = @"압축 파일이 손상됐어요(목록 항목 오류)"; return NO; }
        uint16_t flags = U16(b + p + 8), method = U16(b + p + 10);
        uint64_t csize = U32(b + p + 20), usize = U32(b + p + 24);
        uint16_t nlen = U16(b + p + 28), xlen = U16(b + p + 30), clen = U16(b + p + 32);
        uint64_t loff = U32(b + p + 42);
        if (p + 46 + nlen + xlen + clen > n) { if (error) *error = @"압축 파일이 손상됐어요(항목 길이 오류)"; return NO; }
        NSData *nameData = [NSData dataWithBytes:b + p + 46 length:nlen];
        // 0x800 플래그 = UTF-8 이름. 아니어도 대부분 UTF-8 이고, 안 되면 CP949(한국 압축 프로그램) 로 읽는다
        NSString *name = [[NSString alloc] initWithData:nameData encoding:NSUTF8StringEncoding];
        if (!name && !(flags & 0x800)) name = [[NSString alloc] initWithData:nameData encoding:kCP949];
        if (!name) name = [[NSString alloc] initWithData:nameData encoding:NSISOLatin1StringEncoding];
        // ZIP64 추가 필드(0x0001): 꽉 찬 값만 순서대로 들어 있다
        const uint8_t *x = b + p + 46 + nlen, *xe = x + xlen;
        while (x + 4 <= xe) {
            uint16_t id = U16(x), sz = U16(x + 2);
            if (id == 0x0001) {
                const uint8_t *q = x + 4;
                if (usize == 0xFFFFFFFF && q + 8 <= x + 4 + sz) { usize = U64(q); q += 8; }
                if (csize == 0xFFFFFFFF && q + 8 <= x + 4 + sz) { csize = U64(q); q += 8; }
                if (loff == 0xFFFFFFFF && q + 8 <= x + 4 + sz) { loff = U64(q); q += 8; }
            }
            x += 4 + sz;
        }
        MiniZipEntry *e = [MiniZipEntry new];
        e.name = name; e.size = usize; e.compressedSize = csize; e.method = method; e.localOffset = loff;
        [_entries addObject:e];
        if (!_byName[name]) _byName[name] = e;
        p += 46 + nlen + xlen + clen;
    }
    return YES;
}

- (MiniZipEntry *)entryNamed:(NSString *)name { return name ? _byName[name] : nil; }

- (NSData *)dataFor:(MiniZipEntry *)e maxBytes:(uint64_t)maxBytes error:(NSString **)error {
    const uint8_t *b = (const uint8_t *)_data.bytes;
    NSUInteger n = _data.length;
    if (e.size > maxBytes) { if (error) *error = @"항목이 너무 커요"; return nil; }
    uint64_t lo = e.localOffset;
    if (lo + 30 > n || U32(b + lo) != 0x04034b50) { if (error) *error = @"항목 위치가 잘못됐어요"; return nil; }
    uint64_t start = lo + 30 + U16(b + lo + 26) + U16(b + lo + 28);
    if (start + e.compressedSize > n) { if (error) *error = @"항목 데이터가 잘렸어요"; return nil; }
    if (e.method == 0) return [NSData dataWithBytes:b + start length:(NSUInteger)e.compressedSize];
    if (e.method != 8) { if (error) *error = [NSString stringWithFormat:@"지원하지 않는 압축 방식(%u)이에요", e.method]; return nil; }
    NSMutableData *out = [NSMutableData dataWithLength:(NSUInteger)MIN(MAX(e.size, (uint64_t)1024), maxBytes)];
    z_stream s; memset(&s, 0, sizeof s);
    if (inflateInit2(&s, -MAX_WBITS) != Z_OK) { if (error) *error = @"압축 해제를 시작하지 못했어요"; return nil; }
    s.next_in = (Bytef *)(b + start); s.avail_in = (uInt)e.compressedSize;
    int r;
    do {
        if (s.total_out >= out.length) {
            if (out.length >= maxBytes) { inflateEnd(&s); if (error) *error = @"항목이 너무 커요"; return nil; }
            out.length = (NSUInteger)MIN((uint64_t)out.length * 2, maxBytes);
        }
        s.next_out = (Bytef *)out.mutableBytes + s.total_out;
        s.avail_out = (uInt)(out.length - s.total_out);
        r = inflate(&s, Z_NO_FLUSH);
    } while (r == Z_OK);
    inflateEnd(&s);
    if (r != Z_STREAM_END) { if (error) *error = @"압축 해제에 실패했어요(손상된 항목)"; return nil; }
    out.length = s.total_out;
    return out;
}
@end
