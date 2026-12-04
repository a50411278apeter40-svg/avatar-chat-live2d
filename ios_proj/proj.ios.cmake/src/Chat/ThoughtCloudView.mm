#import "ThoughtCloudView.h"
#import "CloudShape.h"

static const NSInteger kMaxLines = 7;
static const NSUInteger kMaxLineChars = 90;

static NSString *Icon(NSString *kind) {
    if ([kind isEqualToString:@"think"]) return @"💭";
    if ([kind isEqualToString:@"act"]) return @"🔧";
    if ([kind isEqualToString:@"observe"]) return @"👀";
    if ([kind isEqualToString:@"warn"]) return @"⚠";
    return @"ℹ";
}

static UIColor *KindColor(NSString *kind) {
    if ([kind isEqualToString:@"think"]) return [UIColor colorWithRed:0x4A/255.0 green:0x3F/255.0 blue:0x78/255.0 alpha:1];
    if ([kind isEqualToString:@"act"]) return [UIColor colorWithRed:0x1F/255.0 green:0x5F/255.0 blue:0x8B/255.0 alpha:1];
    if ([kind isEqualToString:@"observe"]) return [UIColor colorWithRed:0x3D/255.0 green:0x6B/255.0 blue:0x4F/255.0 alpha:1];
    if ([kind isEqualToString:@"warn"]) return [UIColor colorWithRed:0x9A/255.0 green:0x4A/255.0 blue:0x1C/255.0 alpha:1];
    return [UIColor colorWithRed:0x6B/255.0 green:0x6F/255.0 blue:0x80/255.0 alpha:1];
}

@implementation ThoughtCloudView {
    NSMutableArray<NSArray<NSString *> *> *_lines;       // [kind, text]
    UIFont *_font, *_italic;
    CGFloat _padX, _padY, _tailW, _tailH;
}

- (instancetype)initWithFrame:(CGRect)f {
    if ((self = [super initWithFrame:f])) {
        _lines = [NSMutableArray array];
        _font = [UIFont systemFontOfSize:13];
        UIFontDescriptor *d = [[_font fontDescriptor] fontDescriptorWithSymbolicTraits:UIFontDescriptorTraitItalic];
        _italic = d ? [UIFont fontWithDescriptor:d size:13] : _font;
        _padX = 26; _padY = 22; _tailW = 40; _tailH = 38;
        _tailRight = YES;
        self.backgroundColor = UIColor.clearColor;
        self.opaque = NO;
        self.hidden = YES;
        self.userInteractionEnabled = NO;                 // 터치는 아래(아바타·입력창)로 통과시킨다
    }
    return self;
}

- (NSInteger)lineCount { return (NSInteger)_lines.count; }

static NSString *Clip(NSString *t) {
    NSString *s = [[t stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet]
                   stringByReplacingOccurrencesOfString:@"\\s+" withString:@" " options:NSRegularExpressionSearch range:NSMakeRange(0, t.length)];
    return s.length <= kMaxLineChars ? s : [[s substringToIndex:kMaxLineChars - 1] stringByAppendingString:@"…"];
}

- (void)addKind:(NSString *)kind text:(NSString *)text {
    [_lines addObject:@[kind, Clip(text)]];
    while ((NSInteger)_lines.count > kMaxLines) [_lines removeObjectAtIndex:0];
    self.hidden = NO;
    [self invalidateIntrinsicContentSize];
    [self setNeedsDisplay];
}

- (void)clear {
    [_lines removeAllObjects];
    self.hidden = YES;
    [self setNeedsDisplay];
}

- (void)setTailRight:(BOOL)right { if (right != _tailRight) { _tailRight = right; [self setNeedsDisplay]; } }

- (UIFont *)fontFor:(NSString *)kind { return [kind isEqualToString:@"think"] ? _italic : _font; }

/// 각 줄의 글 크기를 잰다(textW 폭 안에서 줄바꿈).
- (NSArray<NSValue *> *)measureLines:(CGFloat)textW {
    NSMutableArray *r = [NSMutableArray array];
    for (NSArray *l in _lines) {
        NSString *s = [NSString stringWithFormat:@"%@ %@", Icon(l[0]), l[1]];
        CGRect b = [s boundingRectWithSize:CGSizeMake(textW, CGFLOAT_MAX) options:NSStringDrawingUsesLineFragmentOrigin
                                attributes:@{NSFontAttributeName: [self fontFor:l[0]]} context:nil];
        [r addObject:[NSValue valueWithCGSize:CGSizeMake(ceil(b.size.width), ceil(b.size.height))]];
    }
    return r;
}

- (CGSize)sizeForMaxWidth:(CGFloat)maxWidth {
    CGFloat textW = MAX(140, maxWidth - (_padX * 2 + _tailW));
    CGFloat tw = 0, th = 0;
    for (NSValue *v in [self measureLines:textW]) { tw = MAX(tw, v.CGSizeValue.width); th += v.CGSizeValue.height + 3; }
    tw = MAX(tw, 120);
    return CGSizeMake(tw + _padX * 2 + _tailW, th + _padY * 2 + _tailH);
}

- (void)drawRect:(CGRect)rect {
    if (_lines.count == 0) return;
    CGSize full = [self sizeForMaxWidth:self.bounds.size.width];
    CGFloat bodyW = full.width - _tailW, bodyH = full.height - _tailH;
    CGFloat textW = MAX(140, self.bounds.size.width - (_padX * 2 + _tailW));
    CGFloat bx = _tailRight ? 0 : _tailW;
    CGContextRef c = UIGraphicsGetCurrentContext();
    NSArray<NSArray<NSNumber *> *> *ell = [CloudShape ellipsesWithWidth:(int)bodyW height:(int)bodyH seed:7];
    UIColor *edge = [UIColor colorWithRed:0xB9/255.0 green:0xAE/255.0 blue:0xE6/255.0 alpha:1];
    UIColor *fill = [UIColor colorWithRed:0xF3/255.0 green:0xF0/255.0 blue:0xFF/255.0 alpha:1];
    // 구름: 테두리색으로 크게 → 채움색으로 살짝 작게 (안쪽 타원 경계선이 안 보이게)
    CGContextSetFillColorWithColor(c, edge.CGColor);
    for (NSArray<NSNumber *> *o in ell) CGContextFillEllipseInRect(c, CGRectMake(bx + o[0].doubleValue, o[1].doubleValue, o[2].doubleValue - o[0].doubleValue, o[3].doubleValue - o[1].doubleValue));
    CGContextSetFillColorWithColor(c, fill.CGColor);
    for (NSArray<NSNumber *> *o in ell) CGContextFillEllipseInRect(c, CGRectMake(bx + o[0].doubleValue + 2.2, o[1].doubleValue + 2.2, o[2].doubleValue - o[0].doubleValue - 4.4, o[3].doubleValue - o[1].doubleValue - 4.4));
    // 글
    NSArray<NSValue *> *hs = [self measureLines:textW];
    CGFloat y = _padY;
    for (NSUInteger i = 0; i < _lines.count; i++) {
        NSArray *l = _lines[i];
        NSString *s = [NSString stringWithFormat:@"%@ %@", Icon(l[0]), l[1]];
        [s drawWithRect:CGRectMake(bx + _padX, y, textW, CGFLOAT_MAX) options:NSStringDrawingUsesLineFragmentOrigin
             attributes:@{NSFontAttributeName: [self fontFor:l[0]], NSForegroundColorAttributeName: KindColor(l[0])} context:nil];
        y += hs[i].CGSizeValue.height + 3;
    }
    // 꼬리: 점점 작아지는 동그라미 3개(아바타 쪽 아래로)
    CGFloat baseY = bodyH - 6;
    CGFloat spec[3][3] = {{9, 0.62, 4}, {6.5, 0.36, 20}, {4, 0.12, 33}};
    for (int i = 0; i < 3; i++) {
        CGFloat rr = spec[i][0];
        CGFloat cx = _tailRight ? bodyW + _tailW * (1 - spec[i][1]) : _tailW * spec[i][1];
        CGFloat cy = baseY + spec[i][2];
        CGRect circle = CGRectMake(cx - rr, cy - rr, rr * 2, rr * 2);
        CGContextSetFillColorWithColor(c, fill.CGColor); CGContextFillEllipseInRect(c, circle);
        CGContextSetStrokeColorWithColor(c, edge.CGColor); CGContextSetLineWidth(c, 2); CGContextStrokeEllipseInRect(c, circle);
    }
}
@end
