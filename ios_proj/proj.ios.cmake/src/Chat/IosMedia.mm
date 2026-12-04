#import "IosMedia.h"
#import <UIKit/UIKit.h>
#import <AVFoundation/AVFoundation.h>
#import <PDFKit/PDFKit.h>
#import "FileReader.h"

@implementation IosMedia

/// 긴 변이 maxSide 가 되도록 줄이고 JPEG 로 만든다(요청 크기를 줄이기 위해).
static NSData *Jpeg(UIImage *img, CGFloat maxSide, CGFloat quality) {
    if (!img) return nil;
    CGSize s = img.size;
    CGFloat m = MAX(s.width, s.height);
    if (m > maxSide && m > 0) {
        CGFloat k = maxSide / m;
        CGSize ns = CGSizeMake(MAX(1, floor(s.width * k)), MAX(1, floor(s.height * k)));
        UIGraphicsImageRendererFormat *f = [UIGraphicsImageRendererFormat defaultFormat]; f.scale = 1; f.opaque = YES;
        img = [[[UIGraphicsImageRenderer alloc] initWithSize:ns format:f] imageWithActions:^(UIGraphicsImageRendererContext *c) {
            [UIColor.whiteColor setFill]; UIRectFill(CGRectMake(0, 0, ns.width, ns.height));
            [img drawInRect:CGRectMake(0, 0, ns.width, ns.height)];
        }];
    }
    return UIImageJPEGRepresentation(img, quality);
}

- (NSArray<NSData *> *)videoFramesOf:(NSString *)path max:(NSInteger)max error:(NSString **)error {
    AVURLAsset *asset = [AVURLAsset URLAssetWithURL:[NSURL fileURLWithPath:path] options:nil];
    double dur = CMTimeGetSeconds(asset.duration);
    if (!isfinite(dur) || dur <= 0) { if (error) *error = @"영상 길이를 알 수 없어요"; return nil; }
    AVAssetImageGenerator *gen = [AVAssetImageGenerator assetImageGeneratorWithAsset:asset];
    gen.appliesPreferredTrackTransform = YES;                       // 세로 영상 회전 보정
    gen.requestedTimeToleranceBefore = kCMTimeZero; gen.requestedTimeToleranceAfter = kCMTimeZero;
    gen.maximumSize = CGSizeMake(768, 768);
    NSMutableArray<NSData *> *out = [NSMutableArray array];
    NSInteger n = MAX(1, max);
    for (NSInteger i = 0; i < n; i++) {
        double t = dur * (i + 0.5) / n;                              // 균등 간격(각 구간의 가운데)
        NSError *e = nil; CMTime actual;
        CGImageRef cg = [gen copyCGImageAtTime:CMTimeMakeWithSeconds(t, 600) actualTime:&actual error:&e];
        if (!cg) continue;
        NSData *j = Jpeg([UIImage imageWithCGImage:cg], 768, 0.8); CGImageRelease(cg);
        if (j) [out addObject:j];
    }
    if (out.count == 0) { if (error) *error = @"영상에서 프레임을 뽑지 못했어요"; return nil; }
    return out;
}

- (NSString *)videoAudioMime { return @"audio/mp4"; }

/// 영상의 소리를 m4a(AAC) 로 뽑는다. 소리가 없으면 nil. 최대 60초 기다리므로 메인 스레드에서 부르면 안 된다(ChatStore.forModel 은 응답 작업 스레드에서 불린다).
- (NSData *)videoAudioOf:(NSString *)path {
    AVURLAsset *asset = [AVURLAsset URLAssetWithURL:[NSURL fileURLWithPath:path] options:nil];
    if ([asset tracksWithMediaType:AVMediaTypeAudio].count == 0) return nil;
    NSString *tmp = [NSTemporaryDirectory() stringByAppendingPathComponent:[NSString stringWithFormat:@"snd_%@.m4a", NSUUID.UUID.UUIDString]];
    AVAssetExportSession *ex = [[AVAssetExportSession alloc] initWithAsset:asset presetName:AVAssetExportPresetAppleM4A];
    if (!ex) return nil;
    ex.outputURL = [NSURL fileURLWithPath:tmp]; ex.outputFileType = AVFileTypeAppleM4A;
    dispatch_semaphore_t sem = dispatch_semaphore_create(0);
    [ex exportAsynchronouslyWithCompletionHandler:^{ dispatch_semaphore_signal(sem); }];
    dispatch_semaphore_wait(sem, dispatch_time(DISPATCH_TIME_NOW, (int64_t)(60 * NSEC_PER_SEC)));
    NSData *d = ex.status == AVAssetExportSessionStatusCompleted ? [NSData dataWithContentsOfFile:tmp] : nil;
    [NSFileManager.defaultManager removeItemAtPath:tmp error:nil];
    return d;
}

- (NSArray<NSData *> *)pdfPagesOf:(NSString *)path max:(NSInteger)max error:(NSString **)error {
    PDFDocument *doc = [[PDFDocument alloc] initWithURL:[NSURL fileURLWithPath:path]];
    if (!doc) { if (error) *error = @"PDF 를 열 수 없어요"; return nil; }
    if (doc.isLocked) { if (error) *error = @"암호가 걸린 PDF 라 열 수 없어요"; return nil; }
    NSMutableArray<NSData *> *out = [NSMutableArray array];
    NSInteger n = MIN((NSInteger)doc.pageCount, MAX(1, max));
    for (NSInteger i = 0; i < n; i++) {
        PDFPage *pg = [doc pageAtIndex:i];
        CGRect box = [pg boundsForBox:kPDFDisplayBoxMediaBox];
        if (box.size.width <= 0 || box.size.height <= 0) continue;
        CGFloat k = 1280.0 / MAX(box.size.width, box.size.height);
        CGSize sz = CGSizeMake(floor(box.size.width * k), floor(box.size.height * k));
        UIImage *img = [pg thumbnailOfSize:sz forBox:kPDFDisplayBoxMediaBox];
        NSData *j = Jpeg(img, 1280, 0.85);
        if (j) [out addObject:j];
    }
    if (out.count == 0) { if (error) *error = @"PDF 페이지를 그리지 못했어요"; return nil; }
    return out;
}

- (NSData *)thumbnailOf:(NSString *)path kind:(NSString *)kind size:(NSInteger)size {
    if ([kind isEqualToString:@"image"]) return Jpeg([UIImage imageWithContentsOfFile:path], size, 0.8);
    if ([kind isEqualToString:@"video"]) { NSArray *f = [self videoFramesOf:path max:1 error:nil]; return f.firstObject ? Jpeg([UIImage imageWithData:f.firstObject], size, 0.8) : nil; }
    if ([[FileReader ext:path.lastPathComponent] isEqualToString:@"pdf"]) { NSArray *p = [self pdfPagesOf:path max:1 error:nil]; return p.firstObject ? Jpeg([UIImage imageWithData:p.firstObject], size, 0.8) : nil; }
    return nil;
}
@end
