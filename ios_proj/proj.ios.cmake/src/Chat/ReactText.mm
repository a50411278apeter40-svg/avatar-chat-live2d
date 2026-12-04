#import "ReactText.h"

static NSDictionary<NSString *, NSString *> *ToolKo() {
    static NSDictionary *d; static dispatch_once_t once;
    dispatch_once(&once, ^{
        d = @{
            @"google_search": @"구글에서 검색", @"duckduckgo_search": @"덕덕고에서 검색", @"wikipedia": @"위키백과 찾기", @"arxiv": @"논문 찾기",
            @"read_file": @"파일 읽기", @"write_file": @"파일 쓰기", @"list_directory": @"폴더 보기", @"file_search": @"파일 찾기",
            @"copy_file": @"파일 복사", @"move_file": @"파일 옮기기", @"file_delete": @"파일 지우기",
            @"Python_REPL": @"파이썬 실행", @"navigate_browser": @"웹페이지 열기", @"click_element": @"웹페이지 클릭", @"extract_text": @"웹페이지 글 읽기",
            @"extract_hyperlinks": @"웹페이지 링크 보기", @"get_elements": @"웹페이지 요소 찾기", @"current_webpage": @"현재 웹페이지 확인", @"previous_webpage": @"뒤로 가기",
            @"screen_capture": @"화면 보기", @"mouse_move": @"마우스 이동", @"mouse_click": @"마우스 클릭", @"mouse_drag": @"마우스 끌기", @"mouse_scroll": @"마우스 스크롤",
            @"keyboard_type": @"글자 입력", @"keyboard_press": @"키 누르기", @"wait_seconds": @"잠시 기다리기",
            @"process_list": @"실행 중인 프로그램 보기", @"process_info": @"프로그램 정보 보기", @"process_kill": @"프로그램 끄기", @"process_start": @"프로그램 실행", @"system_status": @"컴퓨터 상태 보기",
            @"media_read": @"이미지·영상·소리 확인", @"media_info": @"미디어 정보 보기",
            @"list_uploaded_files": @"올린 파일 목록 보기", @"read_uploaded_file": @"올린 파일 읽기", @"read_uploaded_zip_member": @"압축 파일 안 읽기",
            @"calculator": @"계산", @"unit_convert": @"단위 바꾸기", @"datetime_info": @"날짜·시간 확인", @"weather": @"날씨 확인", @"fetch_webpage": @"웹페이지 본문 읽기",
            @"translate_text": @"번역", @"text_stats": @"글자 수 세기", @"random_pick": @"무작위 고르기", @"encode_decode": @"인코딩·해시",
            @"avatar_expression": @"표정 바꾸기", @"avatar_gesture": @"동작 하기", @"avatar_model_motion": @"모션 재생",
        };
    });
    return d;
}

static NSString *Clean(NSString *s) { return [s stringByReplacingOccurrencesOfString:@"\n" withString:@" "]; }

// 파이썬 len()/슬라이싱은 유니코드 코드포인트 기준이다. NSString 은 UTF-16 이라 서로게이트 쌍이 있으면 길이가 다를 수 있어 코드포인트로 센다.
static NSUInteger CPLen(NSString *s) {
    return [s dataUsingEncoding:NSUTF32LittleEndianStringEncoding].length / 4;
}

static NSString *CPPrefix(NSString *s, NSUInteger n) {
    NSData *d = [s dataUsingEncoding:NSUTF32LittleEndianStringEncoding];
    if (d.length / 4 <= n) return s;
    NSData *p = [d subdataWithRange:NSMakeRange(0, n * 4)];
    return [[NSString alloc] initWithData:p encoding:NSUTF32LittleEndianStringEncoding];
}

static NSString *Clip(NSString *s, NSUInteger max) {
    return CPLen(s) <= max ? s : [CPPrefix(s, max - 3) stringByAppendingString:@"…"];
}

static NSString *ArgDesc(id v) {
    if ([v isKindOfClass:NSNumber.class]) {
        NSNumber *n = v;
        if (strcmp([n objCType], @encode(BOOL)) == 0 && [n isKindOfClass:NSClassFromString(@"__NSCFBoolean")]) return [n boolValue] ? @"True" : @"False";
        return [n stringValue];
    }
    return [v description] ?: @"";
}

@implementation ReactText

+ (NSString *)describeCall:(NSString *)name args:(NSDictionary *)args {
    NSString *label = ToolKo()[name] ?: name;
    NSString *shown = @"";
    static NSArray *keys; static dispatch_once_t once;
    dispatch_once(&once, ^{ keys = @[@"query", @"url", @"file_path", @"dir_path", @"name", @"expression", @"place", @"text", @"command", @"code",
                                      @"source_path", @"pattern", @"key", @"keys", @"member", @"x"]; });
    for (NSString *k in keys) {
        id v = args[k];
        if (v && [[ArgDesc(v) stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet] length] > 0) {
            shown = Clean([ArgDesc(v) stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet]);
            break;
        }
    }
    if (shown.length == 0 && args.count > 0) {
        NSString *k0 = [args.allKeys sortedArrayUsingSelector:@selector(compare:)].firstObject;   // 키 순서는 구현마다 다르니 정렬한 첫 키를 쓴다
        shown = [NSString stringWithFormat:@"%@=%@", k0, ArgDesc(args[k0])];
    }
    shown = Clip(shown, 60);
    return shown.length == 0 ? label : [NSString stringWithFormat:@"%@: %@", label, shown];
}

+ (NSString *)summarizeResult:(NSString *)name content:(NSString *)content {
    NSString *t = Clean([(content ?: @"") stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet]);
    if (t.length == 0) return @"결과가 비어 있어요";
    if ([t hasPrefix:@"도구 오류"] || [t hasPrefix:@"오류"] || [t hasPrefix:@"경고"])
        return CPLen(t) <= 90 ? [@"⚠ " stringByAppendingString:t] : [[@"⚠ " stringByAppendingString:CPPrefix(t, 87)] stringByAppendingString:@"…"];
    return [NSString stringWithFormat:@"결과(%lu자): %@", (unsigned long)CPLen(t), Clip(t, 80)];
}
@end
