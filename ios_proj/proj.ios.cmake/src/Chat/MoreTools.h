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
// ---- 네트워크 도구의 응답 파서(순수 함수). 네트워크 호출은 Tools.mm 가 하고, 받은 본문만 여기로 넘긴다(그래야 자바와 같은 입력으로 대조 시험할 수 있다).
/// Nominatim JSON → {name, lat, lon}. 못 찾으면 nil.
+ (NSDictionary *)parseNominatim:(NSString *)body;
/// Open-Meteo 지오코딩 JSON → {name, lat, lon}. 못 찾으면 nil.
+ (NSDictionary *)parseOpenMeteoGeo:(NSString *)body;
/// Open-Meteo 예보 JSON → 보고서 글. 형식이 다르면 nil.
+ (NSString *)weatherReport:(NSString *)name body:(NSString *)body;
/// 웹페이지 HTML → "[제목] 주소\n본문". maxChars 는 500~20000 으로 맞춘다.
+ (NSString *)pageText:(NSString *)html finalUrl:(NSString *)finalUrl maxChars:(NSInteger)maxChars;
/// 구글 번역 JSON → "[감지언어 -> 도착언어] 번역문". 형식이 다르면 nil.
+ (NSString *)parseTranslate:(NSString *)body to:(NSString *)to;
+ (NSString *)g:(double)v;
+ (NSString *)gp:(double)v precision:(int)p;
@end
