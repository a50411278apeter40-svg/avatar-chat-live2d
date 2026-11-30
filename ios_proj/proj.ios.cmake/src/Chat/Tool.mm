#import "Tool.h"

@implementation BlockTool {
    NSString *_name, *_desc; NSDictionary *_params; ChatToolBlock _block;
}
+ (instancetype)toolWithName:(NSString *)name desc:(NSString *)desc specs:(NSArray<NSString *> *)specs run:(ChatToolBlock)block {
    BlockTool *t = [BlockTool new];
    t->_name = name; t->_desc = desc; t->_block = [block copy];
    NSMutableDictionary *props = [NSMutableDictionary dictionary];
    NSMutableArray *req = [NSMutableArray array];
    for (NSString *spec in specs) {
        NSArray *p = [spec componentsSeparatedByString:@":"];
        if (p.count < 3) continue;
        NSString *type = p[1];
        NSMutableDictionary *d = [@{@"type": type, @"description": p[2]} mutableCopy];
        if ([type isEqualToString:@"array"]) d[@"items"] = @{@"type": @"string"};     // Gemini 는 array 에 items 가 없으면 400
        props[p[0]] = d;
        if (p.count > 3 && [p[3] isEqualToString:@"required"]) [req addObject:p[0]];
    }
    NSMutableDictionary *schema = [@{@"type": @"object", @"properties": props} mutableCopy];
    if (req.count) schema[@"required"] = req;
    t->_params = schema;
    return t;
}
- (NSString *)name { return _name; }
- (NSString *)toolDescription { return _desc; }
- (NSDictionary *)parameters { return _params; }
- (NSString *)run:(NSDictionary *)args { return _block(args ?: @{}); }
@end
