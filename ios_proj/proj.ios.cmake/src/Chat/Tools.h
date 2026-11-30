#import <Foundation/Foundation.h>
#import "Tool.h"
#import "Avatar.h"

/// 안드로이드 FileTools / WebTools / SystemTools / AvatarTools 와 같은 이름·같은 인자의 도구들.
@interface ChatTools : NSObject
+ (NSArray<id<ChatTool>> *)fileToolsWithRoot:(NSString *)root;      // 7개
+ (NSArray<id<ChatTool>> *)webTools;                                 // 4개: wikipedia, duckduckgo_search, google_search, arxiv
+ (NSArray<id<ChatTool>> *)systemTools;                              // 2개: wait_seconds, system_status
+ (NSArray<id<ChatTool>> *)avatarToolsWith:(Avatar *)avatar;         // 2개: avatar_gesture, avatar_expression
@end
