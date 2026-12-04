#import <Foundation/Foundation.h>

/// 아주 작은 ZIP 읽기(중앙 디렉터리 기반). 저장(0)·deflate(8) 방식만 지원한다. iOS 기본 SDK 의 libz 만 쓴다.
/// docx·xlsx·pptx·hwpx·odt·epub·zip 의 내용을 읽는 데 쓴다(안드로이드 java.util.zip.ZipFile 대용).
@interface MiniZipEntry : NSObject
@property (nonatomic, copy) NSString *name;
@property (nonatomic, assign) uint64_t size;            // 풀린 크기
@property (nonatomic, assign) uint64_t compressedSize;
@property (nonatomic, assign) uint16_t method;
@property (nonatomic, assign) uint64_t localOffset;
@property (nonatomic, readonly) BOOL isDirectory;
@end

@interface MiniZip : NSObject
/// 실패하면 nil (error 에 한국어 사유).
+ (instancetype)openPath:(NSString *)path error:(NSString **)error;
@property (nonatomic, readonly) NSArray<MiniZipEntry *> *entries;   // 파일 안의 순서 그대로
- (MiniZipEntry *)entryNamed:(NSString *)name;
/// 항목 내용. maxBytes 를 넘으면 nil + error.
- (NSData *)dataFor:(MiniZipEntry *)e maxBytes:(uint64_t)maxBytes error:(NSString **)error;
@end
