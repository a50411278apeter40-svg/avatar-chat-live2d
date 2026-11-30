#import <Foundation/Foundation.h>
#import "GeminiClient.h"

/// 대화기록 저장/복원. log.jsonl(전체, 추가만) + state.json(모델에 보낼 요약+최근 대화, 원자적 교체). 안드로이드 ChatStore.java 와 같은 규칙.
@interface ChatStore : NSObject
@property (nonatomic, copy) NSString *summary;
@property (nonatomic, readonly) NSMutableArray<GeminiMessage *> *messages;
- (instancetype)initWithDir:(NSString *)dir;
- (void)load;
- (void)add:(NSString *)role text:(NSString *)text;
- (void)save;
- (NSArray<GeminiMessage *> *)forModel;
- (BOOL)needsSummary;
- (NSInteger)summaryCut;
- (NSString *)transcriptUpTo:(NSInteger)upTo;
- (void)applySummary:(NSString *)s upTo:(NSInteger)upTo;
- (void)removeLastIfUser;
- (void)clear;
@end
