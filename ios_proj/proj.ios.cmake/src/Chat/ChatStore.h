#import <Foundation/Foundation.h>
#import "GeminiClient.h"
#import "Attachments.h"

/// 대화기록 저장/복원. log.jsonl(전체, 추가만) + state.json(모델에 보낼 요약+최근 대화, 원자적 교체). 안드로이드 ChatStore.java 와 같은 규칙.
@interface ChatStore : NSObject
@property (nonatomic, copy) NSString *summary;
@property (nonatomic, readonly) NSMutableArray<GeminiMessage *> *messages;
- (instancetype)initWithDir:(NSString *)dir;
- (void)load;
- (void)add:(NSString *)role text:(NSString *)text;
/// 첨부가 있으면 메타(이름·경로·종류·크기)만 로그에 남긴다. 파일 내용은 대화 폴더 files/ 에 있다.
- (void)add:(NSString *)role text:(NSString *)text atts:(NSArray<NSDictionary *> *)atts;
/// 영상·PDF 변환기(iOS 구현). 없으면 영상·PDF 는 안내 문구만 보낸다.
@property (nonatomic, strong) id<MediaDecoder> decoder;
/// 첨부가 있는 사용자 메시지 중 가장 최근 이만큼만 실제 내용(이미지·소리 등)을 모델에 보낸다.
+ (NSInteger)keepAttTurns;
- (void)save;
- (NSArray<GeminiMessage *> *)forModel;
- (BOOL)needsSummary;
- (NSInteger)summaryCut;
- (NSString *)transcriptUpTo:(NSInteger)upTo;
- (void)applySummary:(NSString *)s upTo:(NSInteger)upTo;
- (void)removeLastIfUser;
- (void)clear;
@end
