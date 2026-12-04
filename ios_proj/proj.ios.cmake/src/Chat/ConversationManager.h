#import <Foundation/Foundation.h>

/// 대화 목록의 한 항목.
@interface ConvItem : NSObject
@property (nonatomic, copy) NSString *cid;
@property (nonatomic, copy) NSString *title;
@property (nonatomic, copy) NSString *created;
@property (nonatomic, copy) NSString *updated;
@property (nonatomic, assign) NSInteger count;
@property (nonatomic, assign) long long order;
@end

/// 여러 개의 대화를 나눠 저장·전환·삭제한다. 안드로이드 ConversationManager.java 와 같은 폴더 규칙:
///   history/index.json, history/c_<id>/(log.jsonl, state.json, meta.json, files/)
/// 예전 단일 대화(history/log.jsonl, state.json)는 처음 한 번 '이전 대화' 로 옮긴다(원본은 지우지 않는다).
@interface ConversationManager : NSObject
- (instancetype)initWithRoot:(NSString *)root;
@property (nonatomic, readonly, copy) NSString *currentId;
- (NSString *)folderFor:(NSString *)cid;          // nil/빈 문자열이면 현재 대화
- (NSString *)filesDirFor:(NSString *)cid;        // 올린 파일 원본 폴더(없으면 만든다)
- (ConvItem *)itemFor:(NSString *)cid;
- (NSArray<ConvItem *> *)listing;                 // 최근 수정 순
- (NSArray<ConvItem *> *)search:(NSString *)query;
- (NSString *)newConversation:(NSString *)title;  // 빈 '새 대화' 가 이미 있으면 그걸 쓴다
- (BOOL)switchTo:(NSString *)cid;
- (void)rename:(NSString *)cid title:(NSString *)title;
- (void)touch:(NSString *)cid count:(NSInteger)count firstUser:(NSString *)firstUser;
- (BOOL)deleteConversation:(NSString *)cid;
+ (NSString *)autoTitle:(NSString *)text;
@end
