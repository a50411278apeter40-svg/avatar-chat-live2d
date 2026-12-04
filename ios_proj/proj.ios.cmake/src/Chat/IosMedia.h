#import <Foundation/Foundation.h>
#import "Attachments.h"

/// iOS 의 영상·PDF 변환기: AVFoundation(프레임·소리), PDFKit(페이지), UIKit(썸네일). 안드로이드 AndroidMedia.java 와 같은 역할.
@interface IosMedia : NSObject <MediaDecoder>
@end
