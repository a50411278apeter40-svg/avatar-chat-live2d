#import <Foundation/Foundation.h>
#import "Tool.h"

/// 지금 대화의 업로드 폴더를 돌려주는 블록(대화를 바꿔도 항상 현재 대화 기준).
typedef NSString *(^FilesDirBlock)(void);

/// 올린 파일 도구 3개 + 추가 도구. 안드로이드 MoreTools.java 와 같은 이름·인자·결과 문구.
@interface MoreTools : NSObject
+ (NSArray<id<ChatTool>> *)uploadToolsWithDir:(FilesDirBlock)dir;    // list_uploaded_files, read_uploaded_file, read_uploaded_zip_member
+ (NSArray<id<ChatTool>> *)moreTools;                                // unit_convert, datetime_info, text_stats, random_pick, encode_decode, ...
// 시험용으로 공개(순수 함수)
+ (NSString *)findIn:(NSString *)dir name:(NSString *)name;
+ (NSString *)convertUnits:(double)value from:(NSString *)frm to:(NSString *)to;
+ (NSString *)datetimeInfo:(NSString *)action date:(NSString *)date days:(NSInteger)days tz:(NSString *)tz date2:(NSString *)date2 now:(NSDate *)now;
+ (NSString *)textStats:(NSString *)text;
+ (NSString *)randomPick:(NSString *)action min:(NSInteger)mn max:(NSInteger)mx options:(NSString *)options count:(NSInteger)count;
+ (NSString *)encodeDecode:(NSString *)action text:(NSString *)text;
+ (NSString *)g:(double)v;
+ (NSString *)gp:(double)v precision:(int)p;
@end
