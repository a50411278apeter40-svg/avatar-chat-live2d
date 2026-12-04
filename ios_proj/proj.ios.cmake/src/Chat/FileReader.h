#import <Foundation/Foundation.h>

/// AI 가 쓰는 '파일 리더': 올린 파일의 내용을 글자로 바꿔 돌려준다. 안드로이드 FileReader.java 와 같은 규칙·같은 문구.
/// 이미지·오디오·영상은 멀티모달로 따로 보내고, PDF 는 페이지 이미지로 보낸다(여기서는 안내 문구만).
@interface FileReader : NSObject
+ (NSInteger)maxChars;                                  // 12000
+ (NSString *)ext:(NSString *)name;                     // 소문자 확장자
+ (NSString *)kindOf:(NSString *)name;                  // image | video | audio | file
+ (NSString *)mimeOf:(NSString *)name;
+ (NSString *)humanSize:(long long)n;                   // 1.5MB
+ (NSString *)decode:(NSData *)d;                       // BOM·UTF-8·CP949 판별
+ (BOOL)looksBinary:(NSData *)d;
+ (NSString *)stripTags:(NSString *)s;
/// 파일을 글자로 읽는다. start/length 로 이어 읽을 수 있다.
+ (NSString *)read:(NSString *)path start:(NSInteger)start length:(NSInteger)length;
/// zip 안의 항목 하나 읽기(글자로 읽히는 것만).
+ (NSString *)readZipMember:(NSString *)path member:(NSString *)member length:(NSInteger)length;
@end
