// 壳 0.4.9：macOS 系统原生播放（AVPlayer + AVPlayerItemVideoOutput 取 BGRA 帧）。C 接口与 Windows 版 zxnative.cpp 相同。
// 请求头 / 去广告由 Java 侧本机代理处理（地址是 127.0.0.1）；headers 参数也支持直接带（"名\t值\n…"，走 AVURLAssetHTTPHeaderFieldsKey）。
// 编译：clang -fobjc-arc -dynamiclib -arch x86_64 -mmacosx-version-min=10.15 zxnative.m -framework Foundation -framework AVFoundation -framework CoreMedia -framework CoreVideo -framework QuartzCore -o libzxnative.dylib
#import <Foundation/Foundation.h>
#import <AVFoundation/AVFoundation.h>
#import <CoreMedia/CoreMedia.h>
#import <CoreVideo/CoreVideo.h>
#import <QuartzCore/QuartzCore.h>
#include <stdint.h>
#include <string.h>
#include <stdio.h>
#include <math.h>

#define ZX_API __attribute__((visibility("default")))

@interface ZXPlayer : NSObject
@property (strong) AVPlayer *player;
@property (strong) AVPlayerItem *item;
@property (strong) AVPlayerItemVideoOutput *output;
@property (strong) id endObs;
@property (strong) id failObs;
@property (assign) int64_t startMs;
@property (assign) BOOL audioOnly;
@property (assign) BOOL seeked;
@property (assign) BOOL ended;
@property (assign) BOOL failed;
@property (assign) BOOL firstFrame;
@property (assign) int frames;
@property (copy) NSString *err;
@end

@implementation ZXPlayer
@end

static char g_lastErr[512];

static void cpy(char *buf, int len, NSString *s) {
    if (!buf || len <= 0) return;
    const char *u = s ? [s UTF8String] : "";
    snprintf(buf, (size_t)len, "%s", u ? u : "");
}

static NSString *describeError(NSError *e) {
    if (!e) return @"";
    NSMutableString *m = [NSMutableString stringWithFormat:@"%@（%@ %ld）", e.localizedDescription ?: @"", e.domain ?: @"", (long)e.code];
    NSError *u = e.userInfo[NSUnderlyingErrorKey];
    if (u) [m appendFormat:@" ← %@ %ld", u.domain ?: @"", (long)u.code];
    return m;
}

ZX_API int zx_version(void) { return 2; }

ZX_API void *zx_open(const char *url, const char *headers, int64_t startMs, int audioOnly) {
    @autoreleasepool {
        NSString *s = url ? [NSString stringWithUTF8String:url] : nil;
        if (s.length == 0) { snprintf(g_lastErr, sizeof(g_lastErr), "地址为空"); return NULL; }
        NSURL *u = [s hasPrefix:@"/"] ? [NSURL fileURLWithPath:s] : [NSURL URLWithString:s];
        if (!u) { snprintf(g_lastErr, sizeof(g_lastErr), "地址无效"); return NULL; }
        NSMutableDictionary *opts = [NSMutableDictionary dictionary];
        if (headers && headers[0]) {
            NSMutableDictionary *h = [NSMutableDictionary dictionary];
            for (NSString *line in [[NSString stringWithUTF8String:headers] componentsSeparatedByString:@"\n"]) {
                NSRange r = [line rangeOfString:@"\t"];
                if (r.location != NSNotFound && r.location > 0) h[[line substringToIndex:r.location]] = [line substringFromIndex:r.location + 1];
            }
            if (h.count > 0) opts[@"AVURLAssetHTTPHeaderFieldsKey"] = h;
        }
        AVURLAsset *asset = [AVURLAsset URLAssetWithURL:u options:opts];
        ZXPlayer *p = [ZXPlayer new];
        p.startMs = startMs;
        p.audioOnly = audioOnly != 0;
        p.item = [AVPlayerItem playerItemWithAsset:asset];
        if (!p.audioOnly) {
            NSDictionary *attrs = @{ (id)kCVPixelBufferPixelFormatTypeKey: @(kCVPixelFormatType_32BGRA) };
            p.output = [[AVPlayerItemVideoOutput alloc] initWithPixelBufferAttributes:attrs];
            [p.item addOutput:p.output];
        }
        p.player = [AVPlayer playerWithPlayerItem:p.item];
        p.player.automaticallyWaitsToMinimizeStalling = YES;
        __weak ZXPlayer *wp = p;
        p.endObs = [[NSNotificationCenter defaultCenter] addObserverForName:AVPlayerItemDidPlayToEndTimeNotification object:p.item queue:nil usingBlock:^(NSNotification *n) {
            ZXPlayer *sp = wp; if (sp) sp.ended = YES;
        }];
        p.failObs = [[NSNotificationCenter defaultCenter] addObserverForName:AVPlayerItemFailedToPlayToEndTimeNotification object:p.item queue:nil usingBlock:^(NSNotification *n) {
            ZXPlayer *sp = wp;
            if (sp) { sp.err = describeError(n.userInfo[AVPlayerItemFailedToPlayToEndTimeErrorKey]); sp.failed = YES; }
        }];
        [p.player play];
        return (__bridge_retained void *)p;
    }
}

// 0.4.11：已缓冲到的位置（ms，包含当前进度的那一段 loadedTimeRanges 的结尾）；不知道返回 -1。
ZX_API int64_t zx_buffered(void *h) {
    if (!h) return -1;
    @autoreleasepool {
        ZXPlayer *p = (__bridge ZXPlayer *)h;
        double pos = CMTimeGetSeconds(p.player.currentTime);
        if (!isfinite(pos)) pos = 0;
        double best = -1;
        for (NSValue *v in p.item.loadedTimeRanges) {
            CMTimeRange r = [v CMTimeRangeValue];
            double s = CMTimeGetSeconds(r.start), e = CMTimeGetSeconds(CMTimeRangeGetEnd(r));
            if (isfinite(s) && isfinite(e) && s <= pos + 0.5 && e >= pos && e > best) best = e;
        }
        return best >= 0 ? (int64_t)(best * 1000.0) : -1;
    }
}

ZX_API int zx_last_error(char *buf, int len) { if (!buf || len <= 0) return 0; snprintf(buf, (size_t)len, "%s", g_lastErr); return (int)strlen(buf); }

ZX_API int zx_error(void *h, char *buf, int len) {
    if (!h) return 0;
    @autoreleasepool {
        ZXPlayer *p = (__bridge ZXPlayer *)h;
        NSString *e = p.err;
        if (e.length == 0 && p.item.status == AVPlayerItemStatusFailed) e = describeError(p.item.error);
        if (e.length == 0 && p.player.status == AVPlayerStatusFailed) e = describeError(p.player.error);
        cpy(buf, len, [@"AVPlayer：" stringByAppendingString:e ?: @""]);
        return buf ? (int)strlen(buf) : 0;
    }
}

ZX_API int zx_info(void *h, char *buf, int len) { cpy(buf, len, @"avplayer"); return buf ? (int)strlen(buf) : 0; }

// out[0]=状态(0打开中 1播放 2暂停 3结束 4出错) out[1]=缓冲中 out[2]=出过首帧 out[3]=进度ms out[4]=时长ms(-1未知/直播) out[5..6]=视频宽高 out[7]=帧数
ZX_API void zx_status(void *h, int64_t *out) {
    if (!h || !out) return;
    @autoreleasepool {
        ZXPlayer *p = (__bridge ZXPlayer *)h;
        AVPlayerItem *it = p.item;
        int state = 0;
        if (p.failed || it.status == AVPlayerItemStatusFailed || p.player.status == AVPlayerStatusFailed) state = 4;
        else if (p.ended) state = 3;
        else if (it.status == AVPlayerItemStatusReadyToPlay) {
            if (!p.seeked) {
                p.seeked = YES;
                if (p.startMs > 0) [p.player seekToTime:CMTimeMake(p.startMs, 1000) toleranceBefore:kCMTimeZero toleranceAfter:CMTimeMake(2, 1)];
            }
            AVPlayerTimeControlStatus tc = p.player.timeControlStatus;
            state = (tc == AVPlayerTimeControlStatusPaused) ? 2 : 1;
        }
        AVPlayerTimeControlStatus tc = p.player.timeControlStatus;
        int buffering = (state == 0 || tc == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate) ? 1 : 0;
        if (p.audioOnly && tc == AVPlayerTimeControlStatusPlaying) p.firstFrame = YES;
        double pos = CMTimeGetSeconds(p.player.currentTime);
        CMTime d = it.duration;
        double dur = CMTIME_IS_NUMERIC(d) ? CMTimeGetSeconds(d) : -1;
        CGSize sz = it.presentationSize;
        out[0] = state;
        out[1] = buffering;
        out[2] = p.firstFrame ? 1 : 0;
        out[3] = isfinite(pos) && pos > 0 ? (int64_t)(pos * 1000.0) : 0;
        out[4] = isfinite(dur) && dur > 0 ? (int64_t)(dur * 1000.0) : -1;
        out[5] = (int64_t)sz.width;
        out[6] = (int64_t)sz.height;
        out[7] = p.frames;
    }
}

ZX_API int zx_frame(void *h, unsigned char *dst, int cap, int *wh) {
    if (!h || !dst || !wh) return 0;
    @autoreleasepool {
        ZXPlayer *p = (__bridge ZXPlayer *)h;
        AVPlayerItemVideoOutput *o = p.output;
        if (!o) return 0;
        CMTime t = [o itemTimeForHostTime:CACurrentMediaTime()];
        if (![o hasNewPixelBufferForItemTime:t]) return 0;
        CVPixelBufferRef pb = [o copyPixelBufferForItemTime:t itemTimeForDisplay:NULL];
        if (!pb) return 0;
        int ret = 0;
        if (CVPixelBufferLockBaseAddress(pb, kCVPixelBufferLock_ReadOnly) == kCVReturnSuccess) {
            size_t w = CVPixelBufferGetWidth(pb), hh = CVPixelBufferGetHeight(pb), stride = CVPixelBufferGetBytesPerRow(pb);
            const unsigned char *src = (const unsigned char *)CVPixelBufferGetBaseAddress(pb);
            if (w > 0 && hh > 0 && src) {
                if ((long long)w * (long long)hh * 4 > (long long)cap) { wh[0] = (int)w; wh[1] = (int)hh; ret = -1; }
                else {
                    for (size_t y = 0; y < hh; y++) memcpy(dst + y * w * 4, src + y * stride, w * 4);
                    wh[0] = (int)w; wh[1] = (int)hh;
                    p.frames++;
                    p.firstFrame = YES;
                    ret = 1;
                }
            }
            CVPixelBufferUnlockBaseAddress(pb, kCVPixelBufferLock_ReadOnly);
        }
        CVPixelBufferRelease(pb);
        return ret;
    }
}

ZX_API void zx_play(void *h) { if (h) { @autoreleasepool { [((__bridge ZXPlayer *)h).player play]; } } }
ZX_API void zx_pause(void *h) { if (h) { @autoreleasepool { [((__bridge ZXPlayer *)h).player pause]; } } }
ZX_API void zx_seek(void *h, int64_t ms) {
    if (!h) return;
    @autoreleasepool {
        ZXPlayer *p = (__bridge ZXPlayer *)h;
        p.ended = NO;
        [p.player seekToTime:CMTimeMake(ms, 1000) toleranceBefore:CMTimeMake(1, 2) toleranceAfter:CMTimeMake(1, 2)];
    }
}
ZX_API void zx_rate(void *h, double r) {
    if (!h) return;
    @autoreleasepool {
        ZXPlayer *p = (__bridge ZXPlayer *)h;
        if (@available(macOS 13.0, *)) p.player.defaultRate = (float)r;
        if (p.player.rate != 0) p.player.rate = (float)r;
    }
}
ZX_API void zx_volume(void *h, double v) { if (h) { @autoreleasepool { ((__bridge ZXPlayer *)h).player.volume = (float)v; } } }
ZX_API void zx_close(void *h) {
    if (!h) return;
    @autoreleasepool {
        ZXPlayer *p = (__bridge_transfer ZXPlayer *)h;
        if (p.endObs) [[NSNotificationCenter defaultCenter] removeObserver:p.endObs];
        if (p.failObs) [[NSNotificationCenter defaultCenter] removeObserver:p.failObs];
        [p.player pause];
        if (p.output) [p.item removeOutput:p.output];
        [p.player replaceCurrentItemWithPlayerItem:nil];
        p.player = nil; p.item = nil; p.output = nil;
    }
}
