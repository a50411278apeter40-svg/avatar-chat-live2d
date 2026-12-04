#import <Foundation/Foundation.h>

/// iOS 전용 변환(영상 프레임·PDF 페이지·썸네일). AVFoundation / PDFKit 으로 구현한다(IosMedia).
/// 시험 환경에서는 nil 이어도 된다.
@protocol MediaDecoder <NSObject>
- (NSArray<NSData *> *)videoFramesOf:(NSString *)path max:(NSInteger)max error:(NSString **)error;   // JPEG
/// 영상의 소리(없으면 nil). 형식은 videoAudioMime.
- (NSData *)videoAudioOf:(NSString *)path;
- (NSString *)videoAudioMime;
- (NSArray<NSData *> *)pdfPagesOf:(NSString *)path max:(NSInteger)max error:(NSString **)error;       // JPEG
- (NSData *)thumbnailOf:(NSString *)path kind:(NSString *)kind size:(NSInteger)size;                  // JPEG
@end

/// 대화에 올린 파일. 안드로이드 Attachments.java 와 같은 규칙:
///  - 파일은 대화 폴더의 files/ 로 복사해 보관한다(원본이 지워져도 기록·미리보기가 유지된다).
///  - 이미지·오디오는 inlineData 로, 영상은 프레임 8장+소리, PDF 는 앞 6쪽을 이미지로 사용자 메시지에 넣는다.
///  - 그 밖의 파일은 경로만 안내하고 AI 가 read_uploaded_file 도구로 읽는다.
/// 로그에는 base64 를 넣지 않고 메타(이름·종류·크기)만 저장한다.
@interface Attachments : NSObject
+ (long long)maxUploadBytes;     // 200MB
+ (long long)maxInlineBytes;     // 18MB
+ (NSString *)safeName:(NSString *)name;
/// src 파일을 filesDir 로 복사하고 메타를 돌려준다. 같은 이름이면 번호를 붙인다. 실패하면 nil + error.
+ (NSDictionary *)saveFile:(NSString *)src displayName:(NSString *)displayName filesDir:(NSString *)filesDir error:(NSString **)error;
+ (NSDictionary *)saveData:(NSData *)data displayName:(NSString *)displayName filesDir:(NSString *)filesDir error:(NSString **)error;
/// 첨부 하나를 Gemini 파트 배열로. 실패하면 사유를 글자 파트로 돌려준다.
+ (NSArray<NSDictionary *> *)partsFor:(NSDictionary *)att decoder:(id<MediaDecoder>)dec;
/// 사용자 메시지의 Gemini 파트 배열: [글자, 첨부 블록...].
+ (NSArray<NSDictionary *> *)messageParts:(NSString *)userText atts:(NSArray<NSDictionary *> *)atts decoder:(id<MediaDecoder>)dec;
+ (NSString *)describe:(NSDictionary *)att;
@end
