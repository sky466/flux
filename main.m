// m3u8播放器 iOS — port of the TV (Android) m3u8 player for iPhone.
// Native AVPlayer playback (m3u8/mp4/mov), saved links, groups, search,
// favorites, recent, import/export (same backup format as the TV app),
// Huya room resolving + anti-code re-signing, same-name backup switching,
// link health check. TrollStore IPA, iOS 14+.
#import <UIKit/UIKit.h>
#import <AVFoundation/AVFoundation.h>
#import <AVKit/AVKit.h>
#import <MediaPlayer/MediaPlayer.h>
#import <CommonCrypto/CommonDigest.h>
#import <UniformTypeIdentifiers/UniformTypeIdentifiers.h>

static NSString * const kDesktopUA =
    @"Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
     "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

// ------------------------------------------------------------------ utils
static void TapHaptic(void) {
    NSUserDefaults *d = [NSUserDefaults standardUserDefaults];
    if ([d objectForKey:@"haptics"] && ![d boolForKey:@"haptics"]) return;
    UIImpactFeedbackGenerator *gen = [[UIImpactFeedbackGenerator alloc]
        initWithStyle:UIImpactFeedbackStyleLight];
    [gen impactOccurred];
}
static NSString *Trim(NSString *s) {
    return s ? [s stringByTrimmingCharactersInSet:
                [NSCharacterSet whitespaceAndNewlineCharacterSet]] : @"";
}
static NSString *MD5Hex(NSString *s) {
    const char *c = [s UTF8String];
    unsigned char d[CC_MD5_DIGEST_LENGTH];
    CC_MD5(c, (CC_LONG)strlen(c), d);
    NSMutableString *out = [NSMutableString stringWithCapacity:32];
    for (int i = 0; i < CC_MD5_DIGEST_LENGTH; i++) [out appendFormat:@"%02x", d[i]];
    return out;
}

// ------------------------------------------------------------------ Huya
@interface Huya : NSObject
+ (BOOL)isHuyaStream:(NSString *)url;
+ (BOOL)isRoomUrl:(NSString *)url;
+ (NSString *)resign:(NSString *)url;
+ (NSString *)withHost:(NSString *)url host:(NSString *)host;
+ (void)resolveRoom:(NSString *)url
         completion:(void (^)(NSString *streamUrl, NSString *title, NSString *error))done;
@end

@implementation Huya
+ (BOOL)isHuyaStream:(NSString *)url {
    return url && [url containsString:@".huya.com/"];
}
+ (NSString *)roomIdOf:(NSString *)url {
    if (!url || [url containsString:@".hls.huya.com"] ||
        [url containsString:@".flv.huya.com"] || [url containsString:@"douyin"])
        return nil;
    NSRegularExpression *re = [NSRegularExpression
        regularExpressionWithPattern:@"(?:m\\.|www\\.)?huya\\.com/([A-Za-z0-9_]+)"
                             options:0 error:nil];
    NSTextCheckingResult *m = [re firstMatchInString:url options:0
                                               range:NSMakeRange(0, url.length)];
    return m ? [url substringWithRange:[m rangeAtIndex:1]] : nil;
}
+ (BOOL)isRoomUrl:(NSString *)url { return [self roomIdOf:url] != nil; }

+ (long long)parseUid:(NSString *)stream {
    long long best = 0;
    for (NSString *part in [stream componentsSeparatedByString:@"-"]) {
        long long v = [part longLongValue];
        // only pure-numeric parts count
        if (v > best && [[NSString stringWithFormat:@"%lld", v] isEqualToString:part])
            best = v;
    }
    return best;
}
+ (long long)rotlUid:(long long)t {
    unsigned int low = (unsigned int)(t & 0xFFFFFFFFLL);
    unsigned int rotated = (low << 8) | (low >> 24);
    return (t & ~0xFFFFFFFFLL) | rotated;
}
// Same algorithm as the TV app / dart_simple_live.
+ (NSString *)resign:(NSString *)url {
    @try {
        NSRange q = [url rangeOfString:@"?"];
        if (q.location == NSNotFound) return url;
        NSString *base = [url substringToIndex:q.location];
        NSMutableDictionary *params = [NSMutableDictionary dictionary];
        for (NSString *pair in [[url substringFromIndex:q.location + 1]
                                componentsSeparatedByString:@"&"]) {
            NSRange eq = [pair rangeOfString:@"="];
            if (eq.location != NSNotFound && eq.location > 0) {
                params[[pair substringToIndex:eq.location]] =
                    [[pair substringFromIndex:eq.location + 1]
                        stringByRemovingPercentEncoding] ?: @"";
            }
        }
        NSString *fm = params[@"fm"];
        if (!fm.length) return url;
        NSString *file = [base lastPathComponent];
        NSString *stream = [file stringByDeletingPathExtension];
        long long uid = [self parseUid:stream];
        if (uid <= 0) return url;
        NSString *ctype = params[@"ctype"] ?: @"huya_live";
        NSString *fs = params[@"fs"] ?: @"bgct";
        long long platform = [params[@"t"] longLongValue];
        NSData *fmData = [[NSData alloc] initWithBase64EncodedString:fm options:0];
        if (!fmData) return url;
        NSString *fmDecoded = [[NSString alloc] initWithData:fmData
                                                    encoding:NSUTF8StringEncoding];
        NSString *prefix = [[fmDecoded componentsSeparatedByString:@"_"] firstObject];
        if (!prefix.length) return url;
        long long nowMs = (long long)([[NSDate date] timeIntervalSince1970] * 1000);
        long long seqId = uid + nowMs;
        NSString *secretHash = MD5Hex([NSString stringWithFormat:@"%lld|%@|%lld",
                                       seqId, ctype, platform]);
        long long calcUid = [self rotlUid:uid];
        NSString *wsTime = [NSString stringWithFormat:@"%llx", nowMs / 1000 + 3600];
        NSString *wsSecret = MD5Hex([NSString stringWithFormat:@"%@_%lld_%@_%@_%@",
                                     prefix, calcUid, stream, secretHash, wsTime]);
        NSMutableCharacterSet *allowed = [NSMutableCharacterSet alphanumericCharacterSet];
        [allowed addCharactersInString:@"-._~"];
        NSString *fmEnc = [fm stringByAddingPercentEncodingWithAllowedCharacters:allowed];
        return [NSString stringWithFormat:
                @"%@?wsSecret=%@&wsTime=%@&seqid=%lld&ctype=%@&ver=1&fs=%@&fm=%@&t=%lld&u=%lld",
                base, wsSecret, wsTime, seqId, ctype, fs, fmEnc, platform, calcUid];
    } @catch (NSException *e) {
        return url;
    }
}
+ (NSString *)withHost:(NSString *)url host:(NSString *)host {
    NSRegularExpression *re = [NSRegularExpression
        regularExpressionWithPattern:@"://[a-z]+\\.hls\\.huya\\.com"
                             options:0 error:nil];
    return [re stringByReplacingMatchesInString:url options:0
        range:NSMakeRange(0, url.length)
        withTemplate:[NSString stringWithFormat:@"://%@.hls.huya.com", host]];
}
+ (void)resolveRoom:(NSString *)url
         completion:(void (^)(NSString *, NSString *, NSString *))done {
    NSString *roomId = [self roomIdOf:url];
    if (!roomId) { done(nil, nil, @"不是直播间链接"); return; }
    NSString *api = [NSString stringWithFormat:
        @"https://mp.huya.com/cache.php?m=Live&do=profileRoom&roomid=%@", roomId];
    NSMutableURLRequest *req = [NSMutableURLRequest requestWithURL:[NSURL URLWithString:api]];
    [req setValue:kDesktopUA forHTTPHeaderField:@"User-Agent"];
    [req setValue:@"https://m.huya.com/" forHTTPHeaderField:@"Referer"];
    req.timeoutInterval = 15;
    [[[NSURLSession sharedSession] dataTaskWithRequest:req
        completionHandler:^(NSData *data, NSURLResponse *resp, NSError *err) {
        NSString *stream = nil, *title = nil, *error = nil;
        @try {
            if (err || !data) { error = @"网络请求失败"; }
            else {
                NSDictionary *root = [NSJSONSerialization JSONObjectWithData:data
                                                                     options:0 error:nil];
                if ([root[@"status"] intValue] != 200) {
                    error = root[@"message"] ?: @"主播不存在";
                } else {
                    NSDictionary *d = root[@"data"];
                    if (![d[@"liveStatus"] isEqualToString:@"ON"]) {
                        error = @"主播未开播";
                    } else {
                        title = d[@"profileInfo"][@"nick"];
                        NSArray *lines = d[@"stream"][@"baseSteamInfoList"];
                        NSDictionary *best = nil;
                        for (NSString *p in @[@"TX", @"HS", @"AL", @"BD", @"HW"]) {
                            for (NSDictionary *item in lines) {
                                if ([item[@"sCdnType"] isEqualToString:p]) { best = item; break; }
                            }
                            if (best) break;
                        }
                        if (!best) best = lines.firstObject;
                        NSString *hls = best[@"sHlsUrl"], *name = best[@"sStreamName"];
                        NSString *anti = best[@"sHlsAntiCode"];
                        if (!hls.length || !name.length) error = @"线路数据不完整";
                        else {
                            stream = [NSString stringWithFormat:@"%@/%@.m3u8%@",
                                      hls, name, anti.length ?
                                      [@"?" stringByAppendingString:anti] : @""];
                            stream = [Huya resign:stream];
                        }
                    }
                }
            }
        } @catch (NSException *e) { error = @"解析失败"; }
        dispatch_async(dispatch_get_main_queue(), ^{ done(stream, title, error); });
    }] resume];
}
@end

// ------------------------------------------------------------------ resolver
// Room-link resolving for Douyin / Huya / Douyu / Bilibili / Kuaishou /
// YY / Xiaohongshu, modelled on the feature set of LiveStreamFetcher:
// share-text extraction, short-link expansion, per-platform local APIs,
// multiple qualities. Streams: [{quality, url, format}]
@interface Resolver : NSObject
+ (NSString *)extractUrlFromText:(NSString *)text;
+ (NSString *)platformOf:(NSString *)url;      // nil = not a room link
+ (BOOL)isRoomUrl:(NSString *)url;
+ (void)resolve:(NSString *)input
     completion:(void (^)(NSDictionary *result, NSString *error))done;
@end

@implementation Resolver
+ (NSString *)extractUrlFromText:(NSString *)text {
    if (!text.length) return nil;
    NSRegularExpression *re = [NSRegularExpression
        regularExpressionWithPattern:@"https?://[^\\s\"'<>，。；、）】]+"
                             options:0 error:nil];
    NSTextCheckingResult *m = [re firstMatchInString:text options:0
                                               range:NSMakeRange(0, text.length)];
    return m ? [text substringWithRange:m.range] : nil;
}
+ (NSString *)platformOf:(NSString *)url {
    if (!url.length) return nil;
    NSString *u = url.lowercaseString;
    if ([u containsString:@".m3u8"] || [u containsString:@".flv"] ||
        [u containsString:@".mp4"]) return nil;   // direct stream
    if ([u containsString:@"douyin.com"] ||
        [u containsString:@"amemv.com"]) return @"抖音";
    if ([u containsString:@"huya.com"]) return @"虎牙";
    if ([u containsString:@"douyu.com"]) return @"斗鱼";
    if ([u containsString:@"bilibili.com"] || [u containsString:@"b23.tv"])
        return @"哔哩哔哩";
    if ([u containsString:@"kuaishou.com"] || [u containsString:@"gifshow.com"])
        return @"快手";
    if ([u containsString:@"yy.com"]) return @"YY直播";
    if ([u containsString:@"xiaohongshu.com"] || [u containsString:@"xhslink.com"])
        return @"小红书";
    if ([u containsString:@"channels.weixin.qq.com"]) return @"视频号";
    return nil;
}
+ (BOOL)isRoomUrl:(NSString *)url { return [self platformOf:url] != nil; }

+ (NSURLSession *)session {
    static NSURLSession *s;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        NSURLSessionConfiguration *cfg =
            [NSURLSessionConfiguration defaultSessionConfiguration];
        cfg.timeoutIntervalForRequest = 15;
        cfg.HTTPCookieStorage = [NSHTTPCookieStorage sharedHTTPCookieStorage];
        s = [NSURLSession sessionWithConfiguration:cfg];
    });
    return s;
}
// completion(data, finalUrl, error)
+ (void)request:(NSString *)url method:(NSString *)method
           body:(NSData *)body headers:(NSDictionary *)headers
     completion:(void (^)(NSData *, NSString *, NSError *))done {
    NSMutableURLRequest *req =
        [NSMutableURLRequest requestWithURL:[NSURL URLWithString:url]];
    req.HTTPMethod = method ?: @"GET";
    req.HTTPBody = body;
    [req setValue:kDesktopUA forHTTPHeaderField:@"User-Agent"];
    for (NSString *k in headers) [req setValue:headers[k] forHTTPHeaderField:k];
    [[[self session] dataTaskWithRequest:req
        completionHandler:^(NSData *data, NSURLResponse *resp, NSError *err) {
            done(data, resp.URL.absoluteString ?: url, err);
        }] resume];
}
+ (id)json:(NSData *)data {
    if (!data) return nil;
    return [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
}
+ (NSString *)regex:(NSString *)pattern in:(NSString *)text group:(NSInteger)g {
    if (!text) return nil;
    NSRegularExpression *re = [NSRegularExpression
        regularExpressionWithPattern:pattern options:0 error:nil];
    NSTextCheckingResult *m = [re firstMatchInString:text options:0
                                               range:NSMakeRange(0, text.length)];
    return (m && m.numberOfRanges > (NSUInteger)g) ?
        [text substringWithRange:[m rangeAtIndex:g]] : nil;
}
// Scan arbitrary text/JSON for stream urls.
+ (NSArray *)scanStreams:(NSString *)text {
    if (!text.length) return @[];
    NSString *clean = text;
    // JSON-escaped urls: \/ \u0026 (&) \u002F (/) \u003D (=) &amp;
    // Truncating at \u0026 drops the sign params and the CDN returns 403.
    NSDictionary *escapes = @{@"\\/": @"/", @"\\u0026": @"&",
                              @"\\u002F": @"/", @"\\u003D": @"=",
                              @"&amp;": @"&"};
    for (NSString *k in escapes)
        clean = [clean stringByReplacingOccurrencesOfString:k
                                                 withString:escapes[k]];
    NSRegularExpression *re = [NSRegularExpression
        regularExpressionWithPattern:
            @"https?://[^\\s\"'<>\\\\]+(?:\\.m3u8|\\.flv|\\.mp4)[^\\s\"'<>\\\\]*"
                             options:0 error:nil];
    NSMutableArray *out = [NSMutableArray array];
    NSMutableSet *seen = [NSMutableSet set];
    for (NSTextCheckingResult *m in [re matchesInString:clean options:0
                                                  range:NSMakeRange(0, clean.length)]) {
        NSString *u = [clean substringWithRange:m.range];
        if ([seen containsObject:u]) continue;
        [seen addObject:u];
        NSString *fmt = [u containsString:@".m3u8"] ? @"m3u8" :
                        [u containsString:@".flv"] ? @"flv" : @"mp4";
        [out addObject:@{@"quality": [fmt uppercaseString],
                         @"url": u, @"format": fmt}];
    }
    return out;
}
+ (NSDictionary *)result:(NSString *)platform title:(NSString *)title
                 streams:(NSArray *)streams referer:(NSString *)referer {
    // iOS cannot play FLV, do not list those streams at all.
    NSMutableArray *playable = [NSMutableArray array];
    for (NSDictionary *st in streams ?: @[])
        if (![st[@"format"] isEqualToString:@"flv"]) [playable addObject:st];
    return @{@"platform": platform ?: @"", @"title": title ?: @"",
             @"streams": playable, @"referer": referer ?: @""};
}

+ (void)resolve:(NSString *)input
     completion:(void (^)(NSDictionary *, NSString *))done {
    NSString *url = [self extractUrlFromText:input] ?: Trim(input);
    void (^finish)(NSDictionary *, NSString *) = ^(NSDictionary *r, NSString *e) {
        dispatch_async(dispatch_get_main_queue(), ^{ done(r, e); });
    };
    if (!url.length) { finish(nil, @"没有链接"); return; }
    // Expand short links first (v.douyin.com / xhslink / b23.tv ...)
    [self request:url method:@"GET" body:nil headers:nil
       completion:^(NSData *data, NSString *finalUrl, NSError *err) {
        NSString *target = finalUrl.length ? finalUrl : url;
        NSString *platform = [self platformOf:target] ?: [self platformOf:url];
        if (!platform) { finish(nil, @"无法识别该链接所属平台"); return; }
        if ([platform isEqualToString:@"抖音"])
            [self resolveDouyin:target data:data finish:finish];
        else if ([platform isEqualToString:@"虎牙"])
            [self resolveHuya:target finish:finish];
        else if ([platform isEqualToString:@"斗鱼"])
            [self resolveDouyu:target finish:finish];
        else if ([platform isEqualToString:@"哔哩哔哩"])
            [self resolveBilibili:target finish:finish];
        else if ([platform isEqualToString:@"快手"])
            [self resolveKuaishou:target finish:finish];
        else if ([platform isEqualToString:@"YY直播"])
            [self resolveYY:target finish:finish];
        else if ([platform isEqualToString:@"小红书"])
            [self resolveXiaohongshu:target data:data finish:finish];
        else
            finish(nil, @"视频号暂不支持直接解析");
    }];
}

+ (void)resolveHuya:(NSString *)url
             finish:(void (^)(NSDictionary *, NSString *))finish {
    [Huya resolveRoom:url completion:^(NSString *stream, NSString *title,
                                       NSString *error) {
        if (!stream.length) { finish(nil, error ?: @"虎牙解析失败"); return; }
        NSMutableArray *streams = [NSMutableArray array];
        for (NSString *host in @[@"tx", @"hs", @"al"]) {
            NSString *line = [Huya resign:[Huya withHost:stream host:host]];
            [streams addObject:@{
                @"quality": [NSString stringWithFormat:@"原画·%@线路", host],
                @"url": line, @"format": @"m3u8"}];
        }
        finish([self result:@"虎牙" title:title streams:streams
                    referer:@"https://www.huya.com/"], nil);
    }];
}

+ (NSArray *)douyinStreamsFromPage:(NSString *)text {
    NSArray *raw = [self scanStreams:text];
    NSDictionary *names = @{@"or4": @"原画", @"uhd": @"蓝光",
                            @"hd": @"超清", @"md": @"高清",
                            @"sd": @"标清", @"ld": @"流畅"};
    NSDictionary *rank = @{@"or4": @6, @"uhd": @5, @"hd": @4,
                           @"md": @3, @"sd": @2, @"ld": @1};
    NSMutableArray *out = [NSMutableArray array];
    NSMutableDictionary *lineCount = [NSMutableDictionary dictionary];
    for (NSDictionary *st in raw) {
        NSString *u = st[@"url"];
        NSString *suffix = [self regex:@"_(or4|uhd|hd|md|sd|ld)(?:/|\\.)"
                                    in:u group:1];
        NSString *quality = suffix ? (names[suffix] ?: @"原画") : @"原画";
        NSString *host = [NSURL URLWithString:u].host ?: @"";
        NSString *lineKey = [NSString stringWithFormat:@"%@-%@",
                             quality, st[@"format"]];
        NSInteger line = [lineCount[lineKey] integerValue] + 1;
        lineCount[lineKey] = @(line);
        [out addObject:@{
            @"quality": [NSString stringWithFormat:@"%@·线路%ld",
                         quality, (long)line],
            @"url": u, @"format": st[@"format"],
            @"rank": rank[suffix] ?: @6, @"host": host}];
    }
    [out sortUsingComparator:^NSComparisonResult(NSDictionary *a,
                                                 NSDictionary *b) {
        NSComparisonResult byRank = [b[@"rank"] compare:a[@"rank"]];
        if (byRank != NSOrderedSame) return byRank;
        BOOL aHls = [a[@"format"] isEqualToString:@"m3u8"];
        BOOL bHls = [b[@"format"] isEqualToString:@"m3u8"];
        if (aHls != bHls) return aHls ? NSOrderedAscending
                                       : NSOrderedDescending;
        return [a[@"quality"] compare:b[@"quality"]];
    }];
    return out;
}
+ (void)resolveDouyin:(NSString *)url data:(NSData *)pageData
               finish:(void (^)(NSDictionary *, NSString *))finish {
    // Short links land on webcast.amemv.com reflow page whose HTML
    // embeds every quality/CDN stream url directly.
    if ([url containsString:@"amemv.com"] || [url containsString:@"reflow"]) {
        NSString *text = [[NSString alloc] initWithData:pageData
                                               encoding:NSUTF8StringEncoding];
        NSArray *streams = [self douyinStreamsFromPage:text];
        if (streams.count) {
            NSString *title = [self regex:
                @"nickname\\\\?\"\\\\?:\\\\?\"([^\"\\\\]+)"
                                       in:text group:1];
            finish([self result:@"抖音" title:title streams:streams
                        referer:@""], nil);
            return;
        }
    }
    NSString *rid = [self regex:@"live\\.douyin\\.com/([A-Za-z0-9_]+)"
                             in:url group:1]
                 ?: [self regex:@"douyin\\.com/(?:follow/)?live/(\\d+)"
                             in:url group:1]
                 ?: [self regex:@"[?&]web_rid=([A-Za-z0-9_]+)" in:url group:1];
    if (!rid.length) { finish(nil, @"无法从链接获取抖音直播间ID"); return; }
    // 1) ttwid cookie
    [self request:@"https://live.douyin.com/" method:@"GET" body:nil
          headers:nil completion:^(NSData *d, NSString *f, NSError *e) {
        NSString *api = [NSString stringWithFormat:
            @"https://live.douyin.com/webcast/room/web/enter/?aid=6383"
             "&app_name=douyin_web&live_id=1&device_platform=web"
             "&language=zh-CN&browser_language=zh-CN&browser_platform=Win32"
             "&browser_name=Chrome&browser_version=120.0.0.0"
             "&web_rid=%@&room_id_str=&enter_source=&is_need_double_stream=false"
             "&cookie_enabled=true&screen_width=1920&screen_height=1080",
            rid];
        [self request:api method:@"GET" body:nil
              headers:@{@"Referer": [NSString stringWithFormat:
                                     @"https://live.douyin.com/%@", rid]}
           completion:^(NSData *data, NSString *finalUrl, NSError *err) {
            NSDictionary *root = [self json:data];
            NSDictionary *room = [[root[@"data"][@"data"] firstObject]
                                  isKindOfClass:[NSDictionary class]] ?
                                  [root[@"data"][@"data"] firstObject] : nil;
            if (!room) {
                finish(nil, @"抖音接口无房间信息（可能未开播或被反爬）");
                return;
            }
            if ([room[@"status"] intValue] != 2) {
                finish(nil, @"直播间当前未在直播"); return;
            }
            NSDictionary *streamUrl = room[@"stream_url"];
            NSDictionary *hlsMap = streamUrl[@"hls_pull_url_map"];
            NSDictionary *names = @{@"FULL_HD1": @"原画", @"HD1": @"超清",
                                    @"SD1": @"高清", @"SD2": @"流畅"};
            NSMutableArray *streams = [NSMutableArray array];
            for (NSString *key in @[@"FULL_HD1", @"HD1", @"SD1", @"SD2"]) {
                NSString *u = hlsMap[key];
                if (u.length)
                    [streams addObject:@{@"quality": names[key],
                                         @"url": u, @"format": @"m3u8"}];
            }
            if (!streams.count && [streamUrl[@"hls_pull_url"] length])
                [streams addObject:@{@"quality": @"原画",
                                     @"url": streamUrl[@"hls_pull_url"],
                                     @"format": @"m3u8"}];
            NSDictionary *flvMap = streamUrl[@"flv_pull_url_map"];
            for (NSString *key in @[@"FULL_HD1", @"HD1", @"SD1", @"SD2"]) {
                NSString *u = flvMap[key];
                if (u.length)
                    [streams addObject:@{
                        @"quality": [names[key]
                            stringByAppendingString:@" FLV"],
                        @"url": u, @"format": @"flv"}];
            }
            if (!streams.count) { finish(nil, @"未解析到抖音直播流"); return; }
            NSString *title = room[@"owner"][@"nickname"] ?: room[@"title"];
            finish([self result:@"抖音" title:title streams:streams
                        referer:@""], nil);
        }];
    }];
}

+ (void)resolveBilibili:(NSString *)url
                 finish:(void (^)(NSDictionary *, NSString *))finish {
    NSString *rid = [self regex:@"live\\.bilibili\\.com/(\\d+)" in:url group:1]
                 ?: [self regex:@"[?&]room_id=(\\d+)" in:url group:1];
    if (!rid.length) { finish(nil, @"无法从链接提取B站直播间ID"); return; }
    NSString *infoApi = [NSString stringWithFormat:
        @"https://api.live.bilibili.com/room/v1/Room/get_info?room_id=%@", rid];
    [self request:infoApi method:@"GET" body:nil
          headers:@{@"Referer": @"https://live.bilibili.com/"}
       completion:^(NSData *data, NSString *f, NSError *e) {
        NSDictionary *info = [self json:data][@"data"];
        if (![info isKindOfClass:[NSDictionary class]]) {
            finish(nil, @"B站接口返回异常"); return;
        }
        if ([info[@"live_status"] intValue] != 1) {
            finish(nil, @"直播间当前未在直播"); return;
        }
        NSString *realId = [NSString stringWithFormat:@"%@",
                            info[@"room_id"] ?: rid];
        NSString *title = info[@"title"];
        NSString *playApi = [NSString stringWithFormat:
            @"https://api.live.bilibili.com/xlive/web-room/v2/index/"
             "getRoomPlayInfo?room_id=%@&protocol=0,1&format=0,1,2"
             "&codec=0,1&qn=10000&platform=web&ptype=8", realId];
        [self request:playApi method:@"GET" body:nil
              headers:@{@"Referer": @"https://live.bilibili.com/"}
           completion:^(NSData *d2, NSString *f2, NSError *e2) {
            NSDictionary *root = [self json:d2];
            NSArray *streamArr =
                root[@"data"][@"playurl_info"][@"playurl"][@"stream"];
            NSDictionary *qnNames = @{@10000: @"原画", @400: @"蓝光",
                                      @250: @"超清", @150: @"高清",
                                      @80: @"流畅"};
            NSMutableArray *streams = [NSMutableArray array];
            NSMutableSet *seenUrls = [NSMutableSet set];
            for (NSDictionary *st in streamArr) {
                BOOL isHls = [st[@"protocol_name"]
                              isEqualToString:@"http_hls"];
                for (NSDictionary *fmt in st[@"format"]) {
                    for (NSDictionary *codec in fmt[@"codec"]) {
                        NSNumber *qn = codec[@"current_qn"];
                        NSString *qName = qnNames[qn] ?: @"原画";
                        NSInteger line = 0;
                        for (NSDictionary *urlInfo in codec[@"url_info"]) {
                            line++;
                            NSString *u = [NSString stringWithFormat:
                                @"%@%@%@", urlInfo[@"host"],
                                codec[@"base_url"], urlInfo[@"extra"]];
                            if ([seenUrls containsObject:u]) continue;
                            [seenUrls addObject:u];
                            NSString *label = [NSString stringWithFormat:
                                @"%@·%@·%@·线路%ld", qName,
                                fmt[@"format_name"], codec[@"codec_name"],
                                (long)line];
                            [streams addObject:@{
                                @"quality": label, @"url": u,
                                @"format": isHls ? @"m3u8" : @"flv"}];
                        }
                    }
                }
            }
            // playable HLS first, then FLV
            [streams sortUsingComparator:
                ^NSComparisonResult(NSDictionary *a, NSDictionary *b) {
                    BOOL aHls = [a[@"format"] isEqualToString:@"m3u8"];
                    BOOL bHls = [b[@"format"] isEqualToString:@"m3u8"];
                    if (aHls != bHls)
                        return aHls ? NSOrderedAscending
                                     : NSOrderedDescending;
                    return [a[@"quality"] compare:b[@"quality"]];
                }];
            if (!streams.count) {
                finish(nil, @"未从B站接口解析到直播流"); return;
            }
            finish([self result:@"哔哩哔哩" title:title streams:streams
                        referer:@"https://live.bilibili.com/"], nil);
        }];
    }];
}

+ (void)resolveDouyu:(NSString *)url
              finish:(void (^)(NSDictionary *, NSString *))finish {
    NSString *rid = [self regex:@"douyu\\.com/(\\d+)" in:url group:1];
    if (!rid.length) { finish(nil, @"无法从链接提取斗鱼直播间ID"); return; }
    NSString *did = MD5Hex([NSString stringWithFormat:@"%f",
                            [[NSDate date] timeIntervalSince1970]]);
    NSString *encApi = [NSString stringWithFormat:
        @"https://www.douyu.com/wgapi/livenc/liveweb/websec/"
         "getEncryption?did=%@", did];
    [self request:encApi method:@"GET" body:nil
          headers:@{@"Referer": @"https://www.douyu.com/"}
       completion:^(NSData *data, NSString *f, NSError *e) {
        NSDictionary *enc = [self json:data][@"data"];
        if (![enc isKindOfClass:[NSDictionary class]]) {
            finish(nil, @"斗鱼加密参数获取失败（可能被风控）"); return;
        }
        NSString *key = enc[@"key"], *sign = enc[@"rand_str"];
        NSInteger encTime = [enc[@"enc_time"] integerValue];
        for (NSInteger i = 0; i < encTime; i++)
            sign = MD5Hex([sign stringByAppendingString:key]);
        long long tt = (long long)[[NSDate date] timeIntervalSince1970];
        NSString *auth = MD5Hex([NSString stringWithFormat:@"%@%@%@%lld",
                                 sign, key, rid, tt]);
        NSString *body = [NSString stringWithFormat:
            @"v=22032022&did=%@&tt=%lld&sign=%@"
             "&cdn=&ver=Douyu_new&rate=-1&hevc=1&fa=0&ive=0",
            did, tt, auth];
        NSString *api = [NSString stringWithFormat:
            @"https://www.douyu.com/lapi/live/getH5PlayV1/%@", rid];
        [self request:api method:@"POST"
                 body:[body dataUsingEncoding:NSUTF8StringEncoding]
              headers:@{@"Content-Type": @"application/x-www-form-urlencoded",
                        @"Referer": [NSString stringWithFormat:
                                     @"https://www.douyu.com/%@", rid]}
           completion:^(NSData *d2, NSString *f2, NSError *e2) {
            NSDictionary *root = [self json:d2];
            NSDictionary *d = root[@"data"];
            if (![d isKindOfClass:[NSDictionary class]]) {
                finish(nil, @"斗鱼接口返回异常（未开播或被风控）"); return;
            }
            NSMutableArray *streams = [NSMutableArray array];
            NSString *hls = d[@"hls_url"];
            if (hls.length)
                [streams addObject:@{@"quality": @"原画", @"url": hls,
                                     @"format": @"m3u8"}];
            NSString *rtmpUrl = d[@"rtmp_url"], *rtmpLive = d[@"rtmp_live"];
            if (rtmpUrl.length && rtmpLive.length) {
                NSString *flv = [NSString stringWithFormat:@"%@/%@",
                                 rtmpUrl, rtmpLive];
                // Douyu serves the same path as HLS when .flv -> .m3u8
                NSString *derived = [flv stringByReplacingOccurrencesOfString:
                                     @".flv" withString:@".m3u8"];
                if (![derived isEqualToString:flv] && !streams.count)
                    [streams addObject:@{@"quality": @"原画",
                                         @"url": derived,
                                         @"format": @"m3u8"}];
                [streams addObject:@{@"quality": @"原画 FLV", @"url": flv,
                                     @"format": @"flv"}];
            }
            if (!streams.count) {
                NSString *text = [[NSString alloc] initWithData:d2
                    encoding:NSUTF8StringEncoding];
                [streams addObjectsFromArray:[self scanStreams:text]];
            }
            if (!streams.count) {
                finish(nil, @"斗鱼未解析到直播流"); return;
            }
            finish([self result:@"斗鱼" title:@"" streams:streams
                        referer:@"https://www.douyu.com/"], nil);
        }];
    }];
}

+ (void)resolveKuaishou:(NSString *)url
                 finish:(void (^)(NSDictionary *, NSString *))finish {
    NSString *rid = [self regex:@"live\\.kuaishou\\.com/u/([A-Za-z0-9_-]+)"
                             in:url group:1]
                 ?: [self regex:@"[?&]principalId=([A-Za-z0-9_-]+)"
                             in:url group:1];
    if (!rid.length) { finish(nil, @"无法从链接提取快手直播间ID"); return; }
    [self request:@"https://live.kuaishou.com/" method:@"GET" body:nil
          headers:nil completion:^(NSData *d, NSString *f, NSError *e) {
        NSString *api = [NSString stringWithFormat:
            @"https://live.kuaishou.com/live_api/liveroom/livedetail"
             "?principalId=%@", rid];
        [self request:api method:@"GET" body:nil
              headers:@{@"Referer": [NSString stringWithFormat:
                                     @"https://live.kuaishou.com/u/%@", rid]}
           completion:^(NSData *d2, NSString *f2, NSError *e2) {
            NSDictionary *root = [self json:d2];
            NSDictionary *data = root[@"data"];
            NSMutableArray *streams = [NSMutableArray array];
            NSString *title = data[@"author"][@"name"];
            for (NSDictionary *play in data[@"liveStream"][@"playUrls"]) {
                for (NSDictionary *rep in
                     play[@"adaptationSet"][@"representation"]) {
                    NSString *u = rep[@"url"];
                    if (!u.length) continue;
                    NSString *fmt = [u containsString:@".m3u8"] ?
                                    @"m3u8" : @"flv";
                    [streams addObject:@{
                        @"quality": rep[@"qualityType"] ?: @"原画",
                        @"url": u, @"format": fmt}];
                }
                NSString *hls = play[@"hlsUrl"] ?: play[@"hls_url"];
                if (hls.length)
                    [streams insertObject:@{@"quality": @"原画",
                                            @"url": hls,
                                            @"format": @"m3u8"} atIndex:0];
            }
            if (!streams.count) {
                NSString *text = [[NSString alloc] initWithData:d2
                    encoding:NSUTF8StringEncoding];
                [streams addObjectsFromArray:[self scanStreams:text]];
            }
            if (!streams.count) {
                finish(nil, @"快手未解析到直播流（未开播或需要登录）");
                return;
            }
            finish([self result:@"快手" title:title streams:streams
                        referer:@"https://live.kuaishou.com/"], nil);
        }];
    }];
}

+ (void)resolveYY:(NSString *)url
           finish:(void (^)(NSDictionary *, NSString *))finish {
    NSString *sid = [self regex:@"yy\\.com/(\\d+)" in:url group:1]
                 ?: [self regex:@"[?&]sid=(\\d+)" in:url group:1];
    NSString *ssid = [self regex:@"[?&]ssid=(\\d+)" in:url group:1] ?: sid;
    if (!sid.length) { finish(nil, @"无法从链接提取YY直播间ID"); return; }
    NSDictionary *payload = @{
        @"sid": @([sid longLongValue]), @"ssid": @([ssid longLongValue]),
        @"uid": @0, @"appid": @0,
        @"seq": @((long long)([[NSDate date] timeIntervalSince1970] * 1000)),
        @"client_type": @108, @"client_ver": @"5.14.13",
        @"stream_sys": @1, @"channel": @([sid longLongValue]),
        @"code": @2, @"rate": @0};
    NSData *body = [NSJSONSerialization dataWithJSONObject:payload
                                                   options:0 error:nil];
    [self request:@"https://stream-manager.yy.com/v3/channel/streams"
           method:@"POST" body:body
          headers:@{@"Content-Type": @"application/json",
                    @"Referer": @"https://www.yy.com/"}
       completion:^(NSData *data, NSString *f, NSError *e) {
        NSString *text = [[NSString alloc] initWithData:data
                                               encoding:NSUTF8StringEncoding];
        NSArray *streams = [self scanStreams:text];
        if (!streams.count) {
            finish(nil, @"YY解析失败（直播间未开始或已结束）"); return;
        }
        finish([self result:@"YY直播" title:@"" streams:streams
                    referer:@"https://www.yy.com/"], nil);
    }];
}

+ (void)resolveXiaohongshu:(NSString *)url data:(NSData *)pageData
                    finish:(void (^)(NSDictionary *, NSString *))finish {
    NSString *text = [[NSString alloc] initWithData:pageData
                                           encoding:NSUTF8StringEncoding];
    NSArray *streams = [self scanStreams:text];
    if (!streams.count) {
        finish(nil, @"小红书页面未包含直播数据"); return;
    }
    NSString *title = [self regex:@"<title[^>]*>(.*?)</title>"
                               in:text group:1];
    finish([self result:@"小红书" title:title streams:streams
                referer:@"https://www.xiaohongshu.com/"], nil);
}
@end

// ------------------------------------------------------------------ store
// Channel dict keys: name,url,group,referer,ua,fav,dead,lastPlayed
@interface Store : NSObject
@property (nonatomic, strong) NSMutableArray<NSMutableDictionary *> *channels;
@property (nonatomic, strong) NSMutableArray<NSString *> *groups; // first = default group
+ (instancetype)shared;
- (void)save;
- (NSString *)defaultGroup;
- (int)importText:(NSString *)text intoGroup:(NSString *)group;
- (NSString *)backupText;
@end

@implementation Store
+ (instancetype)shared {
    static Store *s; static dispatch_once_t once;
    dispatch_once(&once, ^{ s = [Store new]; [s load]; });
    return s;
}
- (NSString *)filePath {
    NSString *docs = NSSearchPathForDirectoriesInDomains(
        NSDocumentDirectory, NSUserDomainMask, YES).firstObject;
    return [docs stringByAppendingPathComponent:@"channels.json"];
}
- (void)load {
    self.channels = [NSMutableArray array];
    self.groups = [NSMutableArray arrayWithObject:@"我的链接"];
    NSData *data = [NSData dataWithContentsOfFile:[self filePath]];
    if (!data) return;
    NSDictionary *root = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
    if (![root isKindOfClass:[NSDictionary class]]) return;
    for (NSDictionary *c in root[@"channels"]) {
        if ([c isKindOfClass:[NSDictionary class]] && [c[@"url"] length])
            [self.channels addObject:[c mutableCopy]];
    }
    NSArray *g = root[@"groups"];
    if ([g isKindOfClass:[NSArray class]] && g.count) {
        NSMutableArray *clean = [NSMutableArray array];
        for (id name in g)
            if ([name isKindOfClass:[NSString class]] &&
                [name length] && ![clean containsObject:name])
                [clean addObject:name];
        if (clean.count) self.groups = clean;
    }
}
- (void)save {
    NSDictionary *root = @{@"channels": self.channels, @"groups": self.groups};
    NSData *data = [NSJSONSerialization dataWithJSONObject:root options:0 error:nil];
    [data writeToFile:[self filePath] atomically:YES];
}
- (NSString *)defaultGroup { return self.groups.firstObject ?: @"我的链接"; }

- (void)upsertName:(NSString *)name url:(NSString *)url group:(NSString *)group {
    url = Trim(url); name = Trim(name);
    if (!url.length) return;
    if (!name.length) name = [NSURL URLWithString:url].host ?: url;
    if (group.length && ![self.groups containsObject:group] &&
        ![@[@"全部", @"最近", @"收藏"] containsObject:group])
        [self.groups addObject:group];   // imported group appears immediately
    for (NSMutableDictionary *c in self.channels) {
        if ([c[@"url"] isEqualToString:url]) {   // same URL overwrites, like TV app
            c[@"name"] = name;
            if (group.length) c[@"group"] = group;
            c[@"dead"] = @NO;
            return;
        }
    }
    [self.channels addObject:[@{
        @"name": name, @"url": url,
        @"group": group.length ? group : [self defaultGroup],
        @"referer": @"", @"ua": @"", @"fav": @NO, @"dead": @NO,
        @"lastPlayed": @0 } mutableCopy]];
}
// Parses: "名字 链接" / "名字,链接" / "名字|链接" / bare URL / m3u #EXTINF.
- (int)importText:(NSString *)text intoGroup:(NSString *)group {
    int count = 0;
    NSString *pendingName = nil;
    NSString *pendingGroup = nil;
    NSString *genreGroup = nil;
    for (NSString *raw in [text componentsSeparatedByCharactersInSet:
                           [NSCharacterSet newlineCharacterSet]]) {
        NSString *line = Trim(raw);
        if (!line.length) continue;
        if ([line hasPrefix:@"#EXTINF"]) {
            NSRange comma = [line rangeOfString:@"," options:NSBackwardsSearch];
            pendingName = comma.location != NSNotFound ?
                Trim([line substringFromIndex:comma.location + 1]) : nil;
            // group-title="分组名" (TV app v1.1 export format)
            NSRegularExpression *re = [NSRegularExpression
                regularExpressionWithPattern:@"group-title=\"([^\"]*)\""
                                     options:0 error:nil];
            NSTextCheckingResult *m = [re firstMatchInString:line options:0
                range:NSMakeRange(0, line.length)];
            pendingGroup = m ? Trim([line substringWithRange:[m rangeAtIndex:1]])
                             : nil;
            continue;
        }
        if ([line hasPrefix:@"#EXTGRP:"]) {
            genreGroup = Trim([line substringFromIndex:8]);
            continue;
        }
        if ([line hasPrefix:@"#"]) continue;
        if ([line containsString:@"#genre#"]) {   // 分组,#genre# section header
            genreGroup = Trim([[line componentsSeparatedByString:@","] firstObject]);
            continue;
        }
        NSRange http = [line rangeOfString:@"http"];
        if (http.location == NSNotFound) { pendingName = nil; continue; }
        NSString *url = Trim([line substringFromIndex:http.location]);
        // url ends at first whitespace
        NSRange sp = [url rangeOfCharacterFromSet:
                      [NSCharacterSet whitespaceCharacterSet]];
        if (sp.location != NSNotFound) url = [url substringToIndex:sp.location];
        NSString *name = pendingName;
        if (!name.length && http.location > 0) {
            name = Trim([[line substringToIndex:http.location]
                         stringByTrimmingCharactersInSet:
                         [NSCharacterSet characterSetWithCharactersInString:@" ,|"]]);
        }
        NSString *itemGroup = pendingGroup.length ? pendingGroup :
                              genreGroup.length ? genreGroup : group;
        [self upsertName:name ?: @"" url:url group:itemGroup];
        count++;
        pendingName = nil;
        pendingGroup = nil;
    }
    if (count) [self save];
    return count;
}
- (NSString *)backupText {
    // Standard M3U with group-title, same format as TV app v1.1 export,
    // so backups round-trip between TV and iPhone with groups intact.
    NSMutableString *sb = [NSMutableString stringWithString:@"#EXTM3U\n"];
    for (NSDictionary *c in self.channels) {
        NSString *g = [c[@"group"] length] ? c[@"group"] : [self defaultGroup];
        [sb appendFormat:@"#EXTINF:-1 group-title=\"%@\",%@\n%@\n",
         g, c[@"name"], c[@"url"]];
    }
    return sb;
}
@end

// ------------------------------------------------------------------ player
@interface PlayerVC : AVPlayerViewController <UIGestureRecognizerDelegate>
@property (nonatomic, strong) NSArray<NSMutableDictionary *> *candidates;
@property (nonatomic, assign) NSInteger index;
@property (nonatomic, copy) void (^onPlayed)(NSMutableDictionary *channel);
- (instancetype)initWithCandidates:(NSArray<NSMutableDictionary *> *)candidates
                             index:(NSInteger)index;
@end

@implementation PlayerVC {
    UILabel *_hud;
    MPVolumeView *_volumeView;
    NSInteger _panMode;
    float _panStartBrightness;
    float _panStartVolume;
    double _panStartTime;
    AVPlayerItem *_item;
    NSTimer *_timeout;
    NSTimer *_sleepTimer;
    NSString *_currentUrl;
    NSInteger _stallCount;
    NSInteger _huyaHostIdx;
    BOOL _settled;
    NSDate *_startedAt;
}
- (instancetype)initWithCandidates:(NSArray<NSMutableDictionary *> *)candidates
                             index:(NSInteger)index {
    if ((self = [super init])) {
        _candidates = candidates;
        _index = index;
        self.allowsPictureInPicturePlayback = YES;
        if ([self respondsToSelector:@selector(setCanStartPictureInPictureAutomaticallyFromInline:)])
            [self setValue:@YES forKey:@"canStartPictureInPictureAutomaticallyFromInline"];
    }
    return self;
}
- (void)viewDidLoad {
    [super viewDidLoad];
    [[AVAudioSession sharedInstance] setCategory:AVAudioSessionCategoryPlayback
                                           error:nil];
    [[AVAudioSession sharedInstance] setActive:YES error:nil];
    [self applyVideoGravity];
    [self addLongPressSettings];
    [self addPanGestures];
    [self loadCandidate];
}
- (void)applyVideoGravity {
    NSInteger mode = [[NSUserDefaults standardUserDefaults]
                      integerForKey:@"videoGravity"];
    self.videoGravity = mode == 1 ? AVLayerVideoGravityResizeAspectFill :
                        mode == 2 ? AVLayerVideoGravityResize :
                                    AVLayerVideoGravityResizeAspect;
}
- (void)addPanGestures {
    UIPanGestureRecognizer *pan = [[UIPanGestureRecognizer alloc]
        initWithTarget:self action:@selector(panned:)];
    pan.delegate = self;
    [self.view addGestureRecognizer:pan];
    _hud = [UILabel new];
    _hud.font = [UIFont systemFontOfSize:15 weight:UIFontWeightMedium];
    _hud.textColor = [UIColor whiteColor];
    _hud.backgroundColor = [UIColor colorWithWhite:0 alpha:0.55];
    _hud.textAlignment = NSTextAlignmentCenter;
    _hud.layer.cornerRadius = 8;
    _hud.layer.masksToBounds = YES;
    _hud.alpha = 0;
    _hud.translatesAutoresizingMaskIntoConstraints = NO;
    [self.contentOverlayView addSubview:_hud];
    [NSLayoutConstraint activateConstraints:@[
        [_hud.centerXAnchor
            constraintEqualToAnchor:self.contentOverlayView.centerXAnchor],
        [_hud.centerYAnchor
            constraintEqualToAnchor:self.contentOverlayView.centerYAnchor],
        [_hud.widthAnchor constraintGreaterThanOrEqualToConstant:120],
        [_hud.heightAnchor constraintEqualToConstant:36],
    ]];
}
- (BOOL)gestureRecognizer:(UIGestureRecognizer *)g
    shouldRecognizeSimultaneouslyWithGestureRecognizer:
        (UIGestureRecognizer *)other {
    return YES;
}
- (void)showHud:(NSString *)text {
    _hud.text = text;
    _hud.alpha = 1;
}
- (void)hideHud {
    [UIView animateWithDuration:0.3 animations:^{ self->_hud.alpha = 0; }];
}
- (float)systemVolume {
    for (UIView *v in _volumeView.subviews)
        if ([v isKindOfClass:[UISlider class]])
            return [(UISlider *)v value];
    return 0.5;
}
- (void)setSystemVolume:(float)value {
    for (UIView *v in _volumeView.subviews)
        if ([v isKindOfClass:[UISlider class]])
            [(UISlider *)v setValue:value animated:NO];
}
- (void)panned:(UIPanGestureRecognizer *)g {
    CGPoint t = [g translationInView:self.view];
    CGPoint loc = [g locationInView:self.view];
    if (g.state == UIGestureRecognizerStateBegan) {
        _panMode = 0;
        _panStartBrightness = [UIScreen mainScreen].brightness;
        if (!_volumeView) {
            _volumeView = [[MPVolumeView alloc]
                initWithFrame:CGRectMake(-100, -100, 10, 10)];
            [self.view addSubview:_volumeView];
        }
        _panStartVolume = [self systemVolume];
        _panStartTime = CMTimeGetSeconds(self.player.currentTime);
        return;
    }
    if (g.state == UIGestureRecognizerStateChanged) {
        if (!_panMode) {
            if (fabs(t.x) > 24 && fabs(t.x) > fabs(t.y)) _panMode = 1;
            else if (fabs(t.y) > 24) _panMode = loc.x < self.view.bounds.size.width / 2 ? 2 : 3;
            else return;
        }
        if (_panMode == 1) {
            double delta = t.x / self.view.bounds.size.width * 120;
            [self showHud:[NSString stringWithFormat:@"%@%ds",
                           delta >= 0 ? @"+" : @"", (int)delta]];
        } else if (_panMode == 2) {
            float b = _panStartBrightness -
                      t.y / self.view.bounds.size.height;
            b = MAX(0.05, MIN(1.0, b));
            [UIScreen mainScreen].brightness = b;
            [self showHud:[NSString stringWithFormat:@"亮度 %d%%",
                           (int)(b * 100)]];
        } else {
            float v = _panStartVolume -
                      t.y / self.view.bounds.size.height;
            v = MAX(0, MIN(1.0, v));
            [self setSystemVolume:v];
            [self showHud:[NSString stringWithFormat:@"音量 %d%%",
                           (int)(v * 100)]];
        }
        return;
    }
    if (g.state == UIGestureRecognizerStateEnded ||
        g.state == UIGestureRecognizerStateCancelled) {
        if (_panMode == 1 && self.player.currentItem) {
            double delta = t.x / self.view.bounds.size.width * 120;
            double target = MAX(0, _panStartTime + delta);
            [self.player seekToTime:CMTimeMakeWithSeconds(target, 600)
                    toleranceBefore:kCMTimeZero
                     toleranceAfter:kCMTimeZero];
        }
        _panMode = 0;
        [self hideHud];
    }
}
- (void)addLongPressSettings {
    for (UIView *v in @[self.contentOverlayView, self.view]) {
        UILongPressGestureRecognizer *lp = [[UILongPressGestureRecognizer alloc]
            initWithTarget:self action:@selector(longPressed:)];
        lp.minimumPressDuration = 0.6;
        lp.cancelsTouchesInView = NO;
        [v addGestureRecognizer:lp];
    }
}
- (void)longPressed:(UILongPressGestureRecognizer *)g {
    if (g.state == UIGestureRecognizerStateBegan)
        [self showSettings];
}
- (void)showSettings {
    NSMutableDictionary *ch = [self channel];
    UIAlertController *sheet = [UIAlertController
        alertControllerWithTitle:ch[@"name"] message:nil
                  preferredStyle:UIAlertControllerStyleActionSheet];
    __weak typeof(self) weak = self;
    [sheet addAction:[UIAlertAction actionWithTitle:@"播放信息"
        style:UIAlertActionStyleDefault handler:^(UIAlertAction *a) {
            [weak showInfo];
        }]];
    NSInteger gravity = [[NSUserDefaults standardUserDefaults]
                         integerForKey:@"videoGravity"];
    NSArray *gravityNames = @[@"画面：适应", @"画面：铺满", @"画面：拉伸"];
    for (NSInteger i = 0; i < 3; i++) {
        NSString *title = i == gravity ?
            [gravityNames[i] stringByAppendingString:@" ✓"] : gravityNames[i];
        [sheet addAction:[UIAlertAction actionWithTitle:title
            style:UIAlertActionStyleDefault handler:^(UIAlertAction *a) {
                [[NSUserDefaults standardUserDefaults] setInteger:i
                                                           forKey:@"videoGravity"];
                [weak applyVideoGravity];
            }]];
    }
    [sheet addAction:[UIAlertAction actionWithTitle:@"播放速度"
        style:UIAlertActionStyleDefault handler:^(UIAlertAction *a) {
            [weak showSpeed];
        }]];
    [sheet addAction:[UIAlertAction actionWithTitle:@"码率上限（卡顿时调低）"
        style:UIAlertActionStyleDefault handler:^(UIAlertAction *a) {
            [weak showBitrateCap];
        }]];
    [sheet addAction:[UIAlertAction actionWithTitle:@"定时关闭"
        style:UIAlertActionStyleDefault handler:^(UIAlertAction *a) {
            [weak showSleepTimer];
        }]];
    [sheet addAction:[UIAlertAction actionWithTitle:@"复制链接"
        style:UIAlertActionStyleDefault handler:^(UIAlertAction *a) {
            [UIPasteboard generalPasteboard].string = ch[@"url"];
        }]];
    [sheet addAction:[UIAlertAction actionWithTitle:@"关闭播放"
        style:UIAlertActionStyleDestructive handler:^(UIAlertAction *a) {
            [weak dismissViewControllerAnimated:YES completion:nil];
        }]];
    [sheet addAction:[UIAlertAction actionWithTitle:@"取消"
        style:UIAlertActionStyleCancel handler:nil]];
    sheet.popoverPresentationController.sourceView = self.view;
    sheet.popoverPresentationController.sourceRect =
        CGRectMake(self.view.bounds.size.width - 60, 80, 1, 1);
    [self presentViewController:sheet animated:YES completion:nil];
}
- (void)showInfo {
    NSMutableDictionary *ch = [self channel];
    CGSize size = _item ? _item.presentationSize : CGSizeZero;
    double bitrate = 0;
    AVPlayerItemAccessLogEvent *event =
        _item.accessLog.events.lastObject;
    if (event) bitrate = event.indicatedBitrate;
    double played = -[_startedAt timeIntervalSinceNow];
    NSString *msg = [NSString stringWithFormat:
        @"分组：%@\n分辨率：%.0f x %.0f\n码率：%.2f Mbps\n已播：%d:%02d\n链接：%@",
        ch[@"group"], size.width, size.height, bitrate / 1000000.0,
        (int)played / 60, (int)played % 60, ch[@"url"]];
    UIAlertController *alert = [UIAlertController
        alertControllerWithTitle:@"播放信息" message:msg
                  preferredStyle:UIAlertControllerStyleAlert];
    [alert addAction:[UIAlertAction actionWithTitle:@"好"
        style:UIAlertActionStyleDefault handler:nil]];
    [self presentViewController:alert animated:YES completion:nil];
}
- (void)showSpeed {
    UIAlertController *sheet = [UIAlertController
        alertControllerWithTitle:@"播放速度" message:nil
                  preferredStyle:UIAlertControllerStyleActionSheet];
    __weak typeof(self) weak = self;
    for (NSNumber *rate in @[@0.5, @0.75, @1.0, @1.25, @1.5, @2.0]) {
        [sheet addAction:[UIAlertAction
            actionWithTitle:[NSString stringWithFormat:@"%@x", rate]
                      style:UIAlertActionStyleDefault
                    handler:^(UIAlertAction *a) {
                [[NSUserDefaults standardUserDefaults]
                    setFloat:rate.floatValue forKey:@"playRate"];
                if (weak.player) weak.player.rate = rate.floatValue;
            }]];
    }
    [sheet addAction:[UIAlertAction actionWithTitle:@"取消"
        style:UIAlertActionStyleCancel handler:nil]];
    sheet.popoverPresentationController.sourceView = self.view;
    sheet.popoverPresentationController.sourceRect =
        CGRectMake(self.view.bounds.size.width - 60, 80, 1, 1);
    [self presentViewController:sheet animated:YES completion:nil];
}
- (void)showBitrateCap {
    UIAlertController *sheet = [UIAlertController
        alertControllerWithTitle:@"码率上限" message:@"卡顿时选低一档"
                  preferredStyle:UIAlertControllerStyleActionSheet];
    __weak typeof(self) weak = self;
    NSArray *options = @[@[@"自动（推荐）", @0],
                         @[@"流畅 2 Mbps", @2000000],
                         @[@"高清 5 Mbps", @5000000],
                         @[@"超清 10 Mbps", @10000000]];
    double current = [[NSUserDefaults standardUserDefaults]
                      doubleForKey:@"peakBitRate"];
    for (NSArray *opt in options) {
        NSString *title = [opt[1] doubleValue] == current ?
            [opt[0] stringByAppendingString:@" ✓"] : opt[0];
        [sheet addAction:[UIAlertAction actionWithTitle:title
            style:UIAlertActionStyleDefault handler:^(UIAlertAction *a) {
                [[NSUserDefaults standardUserDefaults]
                    setDouble:[opt[1] doubleValue] forKey:@"peakBitRate"];
                if (weak.player.currentItem)
                    weak.player.currentItem.preferredPeakBitRate =
                        [opt[1] doubleValue];
            }]];
    }
    [sheet addAction:[UIAlertAction actionWithTitle:@"取消"
        style:UIAlertActionStyleCancel handler:nil]];
    sheet.popoverPresentationController.sourceView = self.view;
    sheet.popoverPresentationController.sourceRect =
        CGRectMake(self.view.bounds.size.width - 60, 80, 1, 1);
    [self presentViewController:sheet animated:YES completion:nil];
}
- (void)showSleepTimer {
    UIAlertController *sheet = [UIAlertController
        alertControllerWithTitle:@"定时关闭" message:nil
                  preferredStyle:UIAlertControllerStyleActionSheet];
    __weak typeof(self) weak = self;
    for (NSNumber *mins in @[@30, @60, @90, @120]) {
        [sheet addAction:[UIAlertAction
            actionWithTitle:[NSString stringWithFormat:@"%@ 分钟后", mins]
                      style:UIAlertActionStyleDefault
                    handler:^(UIAlertAction *a) {
                [weak armSleepTimer:mins.doubleValue * 60];
            }]];
    }
    [sheet addAction:[UIAlertAction actionWithTitle:@"取消定时"
        style:UIAlertActionStyleDestructive handler:^(UIAlertAction *a) {
            [weak armSleepTimer:0];
        }]];
    [sheet addAction:[UIAlertAction actionWithTitle:@"取消"
        style:UIAlertActionStyleCancel handler:nil]];
    sheet.popoverPresentationController.sourceView = self.view;
    sheet.popoverPresentationController.sourceRect =
        CGRectMake(self.view.bounds.size.width - 60, 80, 1, 1);
    [self presentViewController:sheet animated:YES completion:nil];
}
- (void)armSleepTimer:(NSTimeInterval)seconds {
    [_sleepTimer invalidate];
    _sleepTimer = nil;
    if (seconds <= 0) return;
    __weak typeof(self) weak = self;
    _sleepTimer = [NSTimer scheduledTimerWithTimeInterval:seconds repeats:NO
        block:^(NSTimer *t) {
            [weak dismissViewControllerAnimated:YES completion:nil];
        }];
}
- (void)viewWillDisappear:(BOOL)animated {
    [super viewWillDisappear:animated];
    if (self.isBeingDismissed) {
        [_timeout invalidate];
        [_sleepTimer invalidate];
        [self detachItem];
        [self.player pause];
    }
}
- (void)detachItem {
    if (_item) {
        [_item removeObserver:self forKeyPath:@"status"];
        [[NSNotificationCenter defaultCenter] removeObserver:self
            name:AVPlayerItemFailedToPlayToEndTimeNotification object:_item];
        [[NSNotificationCenter defaultCenter] removeObserver:self
            name:AVPlayerItemPlaybackStalledNotification object:_item];
        _item = nil;
    }
}
- (NSMutableDictionary *)channel { return self.candidates[self.index]; }

- (void)loadCandidate {
    _settled = NO;
    _stallCount = 0;
    _huyaHostIdx = 0;
    _startedAt = [NSDate date];
    NSMutableDictionary *ch = [self channel];
    NSString *url = ch[@"url"];
    if ([Huya isRoomUrl:url]) {
        __weak typeof(self) weak = self;
        [Huya resolveRoom:url completion:^(NSString *stream, NSString *title,
                                           NSString *error) {
            if (!weak) return;
            if (stream.length) [weak playUrl:stream channel:ch];
            else [weak failWith:error ?: @"解析失败"];
        }];
        [self armTimeout:25];
        return;
    }
    if ([Huya isHuyaStream:url]) url = [Huya resign:url];
    [self playUrl:url channel:ch];
    [self armTimeout:25];
}
- (void)armTimeout:(NSTimeInterval)seconds {
    [_timeout invalidate];
    __weak typeof(self) weak = self;
    _timeout = [NSTimer scheduledTimerWithTimeInterval:seconds repeats:NO
        block:^(NSTimer *t) { [weak failWith:@"连接超时"]; }];
}
- (void)playUrl:(NSString *)urlString channel:(NSMutableDictionary *)ch {
    _currentUrl = urlString;
    NSURL *url = [NSURL URLWithString:urlString];
    if (!url) { [self failWith:@"链接无效"]; return; }
    NSMutableDictionary *headers = [NSMutableDictionary dictionary];
    NSString *referer = ch[@"referer"];
    if (!referer.length && [Huya isHuyaStream:urlString])
        referer = @"https://www.huya.com/";
    // Douyin CDN rejects external Referer; send none unless user set one.
    if (referer.length) headers[@"Referer"] = referer;
    NSString *ua = ch[@"ua"];
    if (!ua.length && [Huya isHuyaStream:urlString]) ua = kDesktopUA;
    if (ua.length) headers[@"User-Agent"] = ua;
    AVURLAsset *asset = [AVURLAsset URLAssetWithURL:url
        options:headers.count ? @{@"AVURLAssetHTTPHeaderFieldsKey": headers} : nil];
    [self detachItem];
    _item = [AVPlayerItem playerItemWithAsset:asset];
    // iPhone adaptation: deeper forward buffer + stall minimisation,
    // resolution capped at the screen, optional peak-bitrate cap.
    // Huya HLS is single-bitrate; a deep buffer is what smooths it out.
    _item.preferredForwardBufferDuration =
        [Huya isHuyaStream:urlString] ? 30 : 10;
    _item.canUseNetworkResourcesForLiveStreamingWhilePaused = YES;
    CGSize screen = [UIScreen mainScreen].nativeBounds.size;
    _item.preferredMaximumResolution = screen;
    double peak = [[NSUserDefaults standardUserDefaults]
                   doubleForKey:@"peakBitRate"];
    _item.preferredPeakBitRate = peak;   // 0 = adaptive auto
    [[NSNotificationCenter defaultCenter] addObserver:self
        selector:@selector(itemStalled:)
            name:AVPlayerItemPlaybackStalledNotification object:_item];
    [_item addObserver:self forKeyPath:@"status" options:0 context:nil];
    [[NSNotificationCenter defaultCenter] addObserver:self
        selector:@selector(itemFailed:)
            name:AVPlayerItemFailedToPlayToEndTimeNotification object:_item];
    if (!self.player) {
        self.player = [AVPlayer playerWithPlayerItem:_item];
        self.player.automaticallyWaitsToMinimizeStalling = YES;
    } else [self.player replaceCurrentItemWithPlayerItem:_item];
    [self.player play];
}
- (void)itemStalled:(NSNotification *)n {
    dispatch_async(dispatch_get_main_queue(), ^{
        self->_stallCount++;
        // Repeated Huya stalls: rotate CDN host tx -> hs -> al, re-sign, reload.
        if ([Huya isHuyaStream:self->_currentUrl] &&
            self->_stallCount >= 2 && self->_huyaHostIdx < 2) {
            self->_huyaHostIdx++;
            self->_stallCount = 0;
            NSString *host = @[@"tx", @"hs", @"al"][self->_huyaHostIdx];
            NSString *next = [Huya resign:[Huya withHost:self->_currentUrl
                                                     host:host]];
            [self playUrl:next channel:[self channel]];
            return;
        }
        if (self.player.rate == 0 && !self->_settled) return;
        [self.player play];
        float rate = [[NSUserDefaults standardUserDefaults]
                      floatForKey:@"playRate"];
        if (rate > 0 && rate != 1.0) self.player.rate = rate;
    });
}
- (void)itemFailed:(NSNotification *)n {
    [self failWith:@"播放中断"];
}
- (void)observeValueForKeyPath:(NSString *)keyPath ofObject:(id)object
                        change:(NSDictionary *)change context:(void *)context {
    if (object != _item) return;
    dispatch_async(dispatch_get_main_queue(), ^{
        if (self->_item.status == AVPlayerItemStatusReadyToPlay) {
            [self->_timeout invalidate];
            self->_settled = YES;
            self->_stallCount = 0;
            NSMutableDictionary *ch = [self channel];
            ch[@"dead"] = @NO;
            ch[@"lastPlayed"] = @((long long)([[NSDate date] timeIntervalSince1970] * 1000));
            [[Store shared] save];
            if (self.onPlayed) self.onPlayed(ch);
            [self.player play];
            float rate = [[NSUserDefaults standardUserDefaults]
                          floatForKey:@"playRate"];
            if (rate > 0 && rate != 1.0) self.player.rate = rate;
        } else if (self->_item.status == AVPlayerItemStatusFailed) {
            NSString *msg = self->_item.error.localizedDescription ?: @"播放失败";
            [self failWith:msg];
        }
    });
}
- (void)failWith:(NSString *)message {
    if (_settled && self.index + 1 >= (NSInteger)self.candidates.count) {
        // was playing, then failed with no backup left: surface it
    }
    [_timeout invalidate];
    if (self.index + 1 < (NSInteger)self.candidates.count) {
        self.index++;               // same-name backup link, like TV app
        [self loadCandidate];
        return;
    }
    NSMutableDictionary *ch = [self channel];
    if ([[Store shared].channels containsObject:ch]) {
        ch[@"dead"] = @YES;
        [[Store shared] save];
    }
    if (self.onPlayed) self.onPlayed(ch);
    __weak typeof(self) weak = self;
    UIAlertController *alert = [UIAlertController
        alertControllerWithTitle:@"播放失败"
                         message:[NSString stringWithFormat:@"%@\n%@",
                                  ch[@"name"], message]
                  preferredStyle:UIAlertControllerStyleAlert];
    [alert addAction:[UIAlertAction actionWithTitle:@"重试"
        style:UIAlertActionStyleDefault handler:^(UIAlertAction *a) {
            weak.index = 0;
            [weak loadCandidate];
        }]];
    [alert addAction:[UIAlertAction actionWithTitle:@"关闭"
        style:UIAlertActionStyleCancel handler:^(UIAlertAction *a) {
            [weak dismissViewControllerAnimated:YES completion:nil];
        }]];
    [self presentViewController:alert animated:YES completion:nil];
}
@end

@interface HistoryVC : UITableViewController
@property (nonatomic, copy) void (^onPick)(NSString *input);
@end
@interface ResolveVC : UIViewController <UITableViewDataSource,
                                         UITableViewDelegate>
@property (nonatomic, copy) NSString *group;
@property (nonatomic, copy) void (^onPlay)(NSDictionary *stream,
                                           NSDictionary *result);
- (void)fillAndResolve:(NSString *)input;
@end

// ------------------------------------------------------------------ list
@interface SettingsMenuVC : UIViewController <UITableViewDataSource, UITableViewDelegate, UIGestureRecognizerDelegate>
- (instancetype)initWithItems:(NSArray *)items;
@end
@interface ListVC : UIViewController <UITableViewDataSource, UITableViewDelegate,
                                      UISearchBarDelegate,
                                      UIDocumentPickerDelegate,
                                      UIPopoverPresentationControllerDelegate>
+ (UIUserInterfaceStyle)appearanceStyle;
@end

@implementation SettingsMenuVC {
    NSArray *_items;
    BOOL _showVersion;
    UITableView *_table;
}
- (instancetype)initWithItems:(NSArray *)items {
    if ((self = [super init])) {
        _items = items;
        self.modalPresentationStyle = UIModalPresentationOverFullScreen;
        self.modalTransitionStyle = UIModalTransitionStyleCrossDissolve;
    }
    return self;
}
- (void)viewDidLoad {
    [super viewDidLoad];
    self.view.backgroundColor = [UIColor colorWithWhite:0 alpha:0.18];
    UITapGestureRecognizer *tap = [[UITapGestureRecognizer alloc]
        initWithTarget:self action:@selector(backgroundTapped:)];
    tap.delegate = self;
    [self.view addGestureRecognizer:tap];
    _table = [[UITableView alloc] initWithFrame:CGRectZero
                                          style:UITableViewStylePlain];
    _table.dataSource = self;
    _table.delegate = self;
    _table.rowHeight = 48;
    _table.scrollEnabled = NO;
    _table.separatorStyle = UITableViewCellSeparatorStyleSingleLine;
    _table.separatorInset = UIEdgeInsetsMake(0, 54, 0, 0);
    _table.backgroundColor = [UIColor systemBackgroundColor];
    _table.layer.cornerRadius = 14;
    _table.layer.masksToBounds = YES;
    _table.translatesAutoresizingMaskIntoConstraints = NO;
    [self.view addSubview:_table];
    UILayoutGuide *safe = self.view.safeAreaLayoutGuide;
    [NSLayoutConstraint activateConstraints:@[
        [_table.topAnchor constraintEqualToAnchor:safe.topAnchor constant:6],
        [_table.trailingAnchor constraintEqualToAnchor:safe.trailingAnchor
                                              constant:-12],
        [_table.widthAnchor constraintEqualToConstant:212],
        [_table.heightAnchor
            constraintEqualToConstant:_items.count * 48],
    ]];
}
- (BOOL)gestureRecognizer:(UIGestureRecognizer *)g
       shouldReceiveTouch:(UITouch *)touch {
    return touch.view == self.view;
}
- (void)backgroundTapped:(UITapGestureRecognizer *)g {
    [self dismissViewControllerAnimated:YES completion:nil];
}
- (NSInteger)tableView:(UITableView *)t numberOfRowsInSection:(NSInteger)s {
    return _items.count;
}
- (UITableViewCell *)tableView:(UITableView *)t
         cellForRowAtIndexPath:(NSIndexPath *)ip {
    static NSString *cid = @"setting";
    UITableViewCell *cell = [t dequeueReusableCellWithIdentifier:cid];
    UIImageView *iconView;
    UILabel *titleLabel, *versionLabel;
    if (!cell) {
        cell = [[UITableViewCell alloc]
                initWithStyle:UITableViewCellStyleDefault
              reuseIdentifier:cid];
        cell.backgroundColor = [UIColor systemBackgroundColor];
        iconView = [UIImageView new]; iconView.tag = 1;
        iconView.tintColor = [UIColor systemBlueColor];
        iconView.contentMode = UIViewContentModeScaleAspectFit;
        titleLabel = [UILabel new]; titleLabel.tag = 2;
        titleLabel.font = [UIFont systemFontOfSize:16];
        versionLabel = [UILabel new]; versionLabel.tag = 3;
        versionLabel.font = [UIFont systemFontOfSize:14];
        versionLabel.textColor = [UIColor secondaryLabelColor];
        for (UIView *v in @[iconView, titleLabel, versionLabel]) {
            v.translatesAutoresizingMaskIntoConstraints = NO;
            [cell.contentView addSubview:v];
        }
        [NSLayoutConstraint activateConstraints:@[
            [iconView.leadingAnchor
                constraintEqualToAnchor:cell.contentView.leadingAnchor
                               constant:20],
            [iconView.centerYAnchor
                constraintEqualToAnchor:cell.contentView.centerYAnchor],
            [iconView.widthAnchor constraintEqualToConstant:22],
            [iconView.heightAnchor constraintEqualToConstant:22],
            [titleLabel.leadingAnchor
                constraintEqualToAnchor:cell.contentView.leadingAnchor
                               constant:54],
            [titleLabel.centerYAnchor
                constraintEqualToAnchor:cell.contentView.centerYAnchor],
            [versionLabel.leadingAnchor
                constraintEqualToAnchor:titleLabel.trailingAnchor
                               constant:8],
            [versionLabel.centerYAnchor
                constraintEqualToAnchor:cell.contentView.centerYAnchor],
        ]];
    } else {
        iconView = [cell.contentView viewWithTag:1];
        titleLabel = [cell.contentView viewWithTag:2];
        versionLabel = [cell.contentView viewWithTag:3];
    }
    NSDictionary *item = _items[ip.row];
    iconView.image = [UIImage systemImageNamed:item[@"icon"]];
    titleLabel.text = item[@"title"];
    versionLabel.text =
        [item[@"about"] boolValue] && _showVersion ? @"1.1" : @"";
    versionLabel.hidden = versionLabel.text.length == 0;
    if (item[@"switch"]) {
        UISwitch *sw = [UISwitch new];
        NSUserDefaults *d = [NSUserDefaults standardUserDefaults];
        sw.on = ![d objectForKey:item[@"switch"]] ||
                [d boolForKey:item[@"switch"]];
        [sw addTarget:self action:@selector(switchChanged:)
     forControlEvents:UIControlEventValueChanged];
        cell.accessoryView = sw;
    } else {
        cell.accessoryView = nil;
    }
    return cell;
}
- (void)switchChanged:(UISwitch *)sw {
    [[NSUserDefaults standardUserDefaults] setBool:sw.on forKey:@"haptics"];
    if (sw.on) TapHaptic();
}
- (void)tableView:(UITableView *)t didSelectRowAtIndexPath:(NSIndexPath *)ip {
    [t deselectRowAtIndexPath:ip animated:YES];
    NSDictionary *item = _items[ip.row];
    if (item[@"switch"]) {
        UITableViewCell *cell = [t cellForRowAtIndexPath:ip];
        UISwitch *sw = (UISwitch *)cell.accessoryView;
        [sw setOn:!sw.on animated:YES];
        [self switchChanged:sw];
        return;
    }
    if ([item[@"about"] boolValue]) {
        _showVersion = !_showVersion;
        [t reloadRowsAtIndexPaths:@[ip]
                 withRowAnimation:UITableViewRowAnimationNone];
        return;
    }
    void (^handler)(void) = item[@"handler"];
    [self dismissViewControllerAnimated:YES completion:^{
        if (handler) handler();
    }];
}
@end

@implementation ListVC {
    UITableView *_table;
    UIScrollView *_chips;
    UISearchBar *_search;
    NSLayoutConstraint *_searchHeight;
    BOOL _searchShown;
    NSString *_filter;              // 全部 / 最近 / 收藏 / group name
    NSArray<NSMutableDictionary *> *_visible;
    UIButton *_dragChip;
    CGFloat _dragOffsetX;
    CGFloat _dragStartCenterX;
}
- (void)viewDidLoad {
    [super viewDidLoad];
    self.view.backgroundColor = [UIColor systemBackgroundColor];
    _filter = @"最近";          // default open recent, like TV v4.0
    if (![self hasRecent]) _filter = @"全部";

    [self updateNavButtons];

    _chips = [UIScrollView new];
    _chips.showsHorizontalScrollIndicator = NO;
    _search = [UISearchBar new];
    _search.delegate = self;
    _search.searchBarStyle = UISearchBarStyleMinimal;
    _search.searchTextField.textColor = [UIColor labelColor];
    _search.searchTextField.font = [UIFont systemFontOfSize:16];
    _search.searchTextField.backgroundColor =
        [UIColor secondarySystemBackgroundColor];
    _search.searchTextField.attributedPlaceholder =
        [[NSAttributedString alloc] initWithString:@"搜索名字"
            attributes:@{NSForegroundColorAttributeName:
                         [UIColor secondaryLabelColor]}];
    _table = [[UITableView alloc] initWithFrame:CGRectZero
                                          style:UITableViewStylePlain];
    _table.dataSource = self;
    _table.delegate = self;
    _table.rowHeight = 56;
    _search.hidden = YES;
    for (UIView *v in @[_chips, _search, _table]) {
        v.translatesAutoresizingMaskIntoConstraints = NO;
        [self.view addSubview:v];
    }
    UILayoutGuide *safe = self.view.safeAreaLayoutGuide;
    [NSLayoutConstraint activateConstraints:@[
        [_chips.topAnchor constraintEqualToAnchor:safe.topAnchor],
        [_chips.leadingAnchor constraintEqualToAnchor:safe.leadingAnchor],
        [_chips.trailingAnchor constraintEqualToAnchor:safe.trailingAnchor],
        [_chips.heightAnchor constraintEqualToConstant:46],
        [_search.topAnchor constraintEqualToAnchor:_chips.bottomAnchor],
        [_search.leadingAnchor constraintEqualToAnchor:safe.leadingAnchor],
        [_search.trailingAnchor constraintEqualToAnchor:safe.trailingAnchor],
        [_table.topAnchor constraintEqualToAnchor:_search.bottomAnchor],
        (_searchHeight = [_search.heightAnchor
            constraintEqualToConstant:0]),
        [_table.leadingAnchor constraintEqualToAnchor:safe.leadingAnchor],
        [_table.trailingAnchor constraintEqualToAnchor:safe.trailingAnchor],
        [_table.bottomAnchor constraintEqualToAnchor:safe.bottomAnchor],
    ]];
    [self applyAppearance];
    [self refresh];
}
- (void)updateNavButtons {
    UIButton *gearButton = [UIButton buttonWithType:UIButtonTypeSystem];
    [gearButton setImage:[UIImage systemImageNamed:@"gearshape"]
                forState:UIControlStateNormal];
    [gearButton addTarget:self action:@selector(showSettings:)
         forControlEvents:UIControlEventTouchUpInside];
    UIBarButtonItem *gear = [[UIBarButtonItem alloc]
        initWithCustomView:gearButton];
    NSInteger mode = [[NSUserDefaults standardUserDefaults]
                      integerForKey:@"appearance"];
    BOOL dark = mode == 2 ||
        (mode == 0 && self.traitCollection.userInterfaceStyle ==
                      UIUserInterfaceStyleDark);
    UIBarButtonItem *appearance = [[UIBarButtonItem alloc]
        initWithImage:[UIImage systemImageNamed:dark ? @"moon.fill" : @"sun.max.fill"]
                style:UIBarButtonItemStylePlain
               target:self action:@selector(toggleAppearance)];
    // gear first (rightmost), sun/moon beside it
    self.navigationItem.rightBarButtonItems = @[gear, appearance];
    self.navigationItem.leftBarButtonItem = _table.editing ?
        [[UIBarButtonItem alloc] initWithTitle:@"完成"
            style:UIBarButtonItemStyleDone
           target:self action:@selector(toggleEdit)] :
        [[UIBarButtonItem alloc]
            initWithImage:[UIImage systemImageNamed:@"magnifyingglass"]
                    style:UIBarButtonItemStylePlain
                   target:self action:@selector(toggleSearch)];
}
- (void)traitCollectionDidChange:(UITraitCollection *)previous {
    [super traitCollectionDidChange:previous];
    [self updateNavButtons];
}
- (void)toggleSearch {
    _searchShown = !_searchShown;
    _search.hidden = !_searchShown;
    _searchHeight.constant = _searchShown ? 52 : 0;
    [UIView animateWithDuration:0.25 animations:^{
        [self.view layoutIfNeeded];
    }];
    if (_searchShown) {
        [_search becomeFirstResponder];
    } else {
        _search.text = @"";
        [_search resignFirstResponder];
        [self refresh];
    }
}
- (void)toggleAppearance {
    NSInteger mode = [[NSUserDefaults standardUserDefaults]
                      integerForKey:@"appearance"];
    BOOL dark = mode == 2 ||
        (mode == 0 && self.traitCollection.userInterfaceStyle ==
                      UIUserInterfaceStyleDark);
    [[NSUserDefaults standardUserDefaults] setInteger:dark ? 1 : 2
                                               forKey:@"appearance"];
    [self applyAppearance];
    [self updateNavButtons];
    [self refresh];
}
- (UIContextMenuConfiguration *)tableView:(UITableView *)t
    contextMenuConfigurationForRowAtIndexPath:(NSIndexPath *)ip
                                        point:(CGPoint)point {
    if (_table.editing || ip.row >= (NSInteger)_visible.count) return nil;
    NSMutableDictionary *ch = _visible[ip.row];
    __weak typeof(self) weak = self;
    return [UIContextMenuConfiguration
        configurationWithIdentifier:nil
                    previewProvider:nil
                     actionProvider:^UIMenu *(NSArray *suggested) {
        UIAction *move = [UIAction
            actionWithTitle:@"移动"
                      image:[UIImage systemImageNamed:
                             @"arrow.up.arrow.down"]
                 identifier:nil
                    handler:^(__kindof UIAction *a) {
                        [weak enterMoveMode];
                    }];
        UIAction *rename = [UIAction
            actionWithTitle:@"修改"
                      image:[UIImage systemImageNamed:@"pencil"]
                 identifier:nil
                    handler:^(__kindof UIAction *a) {
                        [weak editChannel:ch];
                    }];
        NSMutableArray *groupActions = [NSMutableArray array];
        UIAction *noGroup = [UIAction
            actionWithTitle:@"全部" image:nil identifier:nil
                    handler:^(__kindof UIAction *a) {
                        ch[@"group"] = @"";
                        [[Store shared] save];
                        [weak refresh];
                    }];
        if (![ch[@"group"] length]) noGroup.state = UIMenuElementStateOn;
        [groupActions addObject:noGroup];
        for (NSString *group in [Store shared].groups) {
            UIAction *ga = [UIAction
                actionWithTitle:group image:nil identifier:nil
                        handler:^(__kindof UIAction *a) {
                            ch[@"group"] = group;
                            [[Store shared] save];
                            [weak refresh];
                        }];
            if ([ch[@"group"] isEqualToString:group])
                ga.state = UIMenuElementStateOn;
            [groupActions addObject:ga];
        }
        UIMenu *moveToGroup = [UIMenu
            menuWithTitle:@"移动到分组"
                    image:[UIImage systemImageNamed:@"folder"]
               identifier:nil
                  options:0
                 children:groupActions];
        UIAction *copy = [UIAction
            actionWithTitle:@"复制链接"
                      image:[UIImage systemImageNamed:@"link"]
                 identifier:nil
                    handler:^(__kindof UIAction *a) {
                        [UIPasteboard generalPasteboard].string = ch[@"url"];
                        [weak toast:@"已复制"];
                    }];
        UIAction *del = [UIAction
            actionWithTitle:@"删除"
                      image:[UIImage systemImageNamed:@"trash"]
                 identifier:nil
                    handler:^(__kindof UIAction *a) {
                        [[Store shared].channels removeObject:ch];
                        [[Store shared] save];
                        [weak refresh];
                    }];
        del.attributes = UIMenuElementAttributesDestructive;
        return [UIMenu menuWithTitle:@"" children:@[move, moveToGroup,
                                                           rename, copy, del]];
    }];
}
- (void)enterMoveMode {
    [_table setEditing:YES animated:YES];
    [self updateNavButtons];
}
- (BOOL)hasRecent {
    for (NSDictionary *c in [Store shared].channels)
        if ([c[@"lastPlayed"] longLongValue] > 0) return YES;
    return NO;
}
- (NSString *)currentFilter { return _filter; }
- (void)setCurrentFilter:(NSString *)f { _filter = f; }
+ (UIUserInterfaceStyle)appearanceStyle {
    NSInteger mode = [[NSUserDefaults standardUserDefaults]
                      integerForKey:@"appearance"];
    return mode == 1 ? UIUserInterfaceStyleLight :
           mode == 2 ? UIUserInterfaceStyleDark :
                       UIUserInterfaceStyleUnspecified;
}
- (void)applyAppearance {
    UIUserInterfaceStyle style = [ListVC appearanceStyle];
    self.overrideUserInterfaceStyle = style;
    self.navigationController.overrideUserInterfaceStyle = style;
    self.tabBarController.overrideUserInterfaceStyle = style;
    self.view.window.overrideUserInterfaceStyle = style;
}

// ---- filtering / chips
- (NSArray<NSString *> *)chipTitles {
    NSMutableArray *titles = [NSMutableArray arrayWithObjects:
                              @"全部", @"最近", nil];
    [titles addObjectsFromArray:[Store shared].groups];
    return titles;
}
- (void)refresh {
    Store *store = [Store shared];
    NSString *q = Trim(_search.text).lowercaseString;
    NSMutableArray *list = [NSMutableArray array];
    for (NSMutableDictionary *c in store.channels) {
        BOOL inFilter = [_filter isEqualToString:@"全部"] ||
            ([_filter isEqualToString:@"最近"] &&
             [c[@"lastPlayed"] longLongValue] > 0) ||
            [c[@"group"] isEqualToString:_filter];
        if (!inFilter) continue;
        if (q.length && ![[(NSString *)c[@"name"] lowercaseString] containsString:q] &&
            ![[(NSString *)c[@"url"] lowercaseString] containsString:q]) continue;
        [list addObject:c];
    }
    if ([_filter isEqualToString:@"最近"]) {
        [list sortUsingComparator:^NSComparisonResult(NSDictionary *a, NSDictionary *b) {
            return [b[@"lastPlayed"] compare:a[@"lastPlayed"]];
        }];
    }
    _visible = list;
    [self rebuildChips];
    [_table reloadData];
}
- (void)rebuildChips {
    for (UIView *v in _chips.subviews) [v removeFromSuperview];
    CGFloat x = 12;
    for (NSString *title in [self chipTitles]) {
        UIButton *b = [UIButton buttonWithType:UIButtonTypeSystem];
        [b setTitle:title forState:UIControlStateNormal];
        b.titleLabel.font = [UIFont systemFontOfSize:15 weight:UIFontWeightMedium];
        BOOL selected = [title isEqualToString:_filter];
        b.backgroundColor = selected ? [UIColor systemBlueColor] :
                                       [UIColor secondarySystemBackgroundColor];
        [b setTitleColor:selected ? [UIColor whiteColor] : [UIColor labelColor]
                forState:UIControlStateNormal];
        b.layer.cornerRadius = 16;
        [b sizeToFit];
        CGRect f = b.frame;
        f.origin = CGPointMake(x, 7);
        f.size.width += 28; f.size.height = 32;
        b.frame = f;
        [b addTarget:self action:@selector(chipTapped:)
            forControlEvents:UIControlEventTouchUpInside];
        if ([[Store shared].groups containsObject:title]) {
            UILongPressGestureRecognizer *lp = [[UILongPressGestureRecognizer alloc]
                initWithTarget:self action:@selector(chipDragged:)];
            lp.minimumPressDuration = 0.4;
            [b addGestureRecognizer:lp];
            __weak typeof(self) weak = self;
            UIAction *rename = [UIAction
                actionWithTitle:@"重命名分组"
                          image:[UIImage systemImageNamed:@"pencil"]
                     identifier:nil
                        handler:^(__kindof UIAction *a) {
                            [weak renameGroup:title];
                        }];
            UIAction *del = [UIAction
                actionWithTitle:@"删除分组"
                          image:[UIImage systemImageNamed:@"trash"]
                     identifier:nil
                        handler:^(__kindof UIAction *a) {
                            [weak deleteGroup:title];
                        }];
            del.attributes = UIMenuElementAttributesDestructive;
            b.menu = [UIMenu menuWithTitle:@"" children:@[rename, del]];
        } else if ([title isEqualToString:@"全部"]) {
            __weak typeof(self) weak = self;
            UIAction *add = [UIAction
                actionWithTitle:@"新建分组"
                          image:[UIImage systemImageNamed:@"plus"]
                     identifier:nil
                        handler:^(__kindof UIAction *a) {
                            [weak newGroup];
                        }];
            b.menu = [UIMenu menuWithTitle:@"" children:@[add]];
        }
        [_chips addSubview:b];
        x += f.size.width + 8;
    }
    _chips.contentSize = CGSizeMake(x + 4, 46);
}
- (void)chipTapped:(UIButton *)b {
    TapHaptic();
    _filter = [b titleForState:UIControlStateNormal];
    [self refresh];
}
- (void)chipDragged:(UILongPressGestureRecognizer *)g {
    UIButton *b = (UIButton *)g.view;
    CGPoint loc = [g locationInView:_chips];
    switch (g.state) {
        case UIGestureRecognizerStateBegan:
            _dragChip = b;
            _dragStartCenterX = b.center.x;
            _dragOffsetX = b.center.x - loc.x;
            _chips.scrollEnabled = NO;
            [_chips bringSubviewToFront:b];
            b.alpha = 0.9;
            b.transform = CGAffineTransformMakeScale(1.12, 1.12);
            break;
        case UIGestureRecognizerStateChanged:
            if (_dragChip == b) {
                CGPoint c = b.center;
                c.x = loc.x + _dragOffsetX;
                b.center = c;
            }
            break;
        case UIGestureRecognizerStateEnded:
        case UIGestureRecognizerStateCancelled: {
            b.alpha = 1.0;
            b.transform = CGAffineTransformIdentity;
            _chips.scrollEnabled = YES;
            _dragChip = nil;
            if (fabs(b.center.x - _dragStartCenterX) < 10) {
                // held without dragging: system context menu handles it
                [self refresh];
                break;
            }
            NSMutableArray *userChips = [NSMutableArray array];
            for (UIView *v in _chips.subviews) {
                if (![v isKindOfClass:[UIButton class]]) continue;
                NSString *t = [(UIButton *)v titleForState:UIControlStateNormal];
                if ([[Store shared].groups containsObject:t])
                    [userChips addObject:v];
            }
            [userChips sortUsingComparator:
                ^NSComparisonResult(UIButton *a, UIButton *c) {
                    return a.center.x < c.center.x ? NSOrderedAscending :
                           a.center.x > c.center.x ? NSOrderedDescending :
                                                     NSOrderedSame;
                }];
            NSMutableArray *order = [NSMutableArray array];
            for (UIButton *chip in userChips)
                [order addObject:[chip titleForState:UIControlStateNormal]];
            if (order.count == [Store shared].groups.count) {
                [Store shared].groups = order;
                [[Store shared] save];
            }
            [self refresh];
            break;
        }
        default: break;
    }
}
- (void)renameGroup:(NSString *)oldName {
    UIAlertController *alert = [UIAlertController
        alertControllerWithTitle:@"重命名分组" message:nil
                  preferredStyle:UIAlertControllerStyleAlert];
    [alert addTextFieldWithConfigurationHandler:^(UITextField *tf) {
        tf.text = oldName;
    }];
    __weak typeof(self) weak = self;
    [alert addAction:[UIAlertAction actionWithTitle:@"确定"
        style:UIAlertActionStyleDefault handler:^(UIAlertAction *a) {
            NSString *name = Trim(alert.textFields.firstObject.text);
            if (!name.length || [name isEqualToString:oldName]) return;
            Store *store = [Store shared];
            if ([store.groups containsObject:name] ||
                [@[@"全部", @"最近", @"收藏"] containsObject:name]) {
                [weak toast:@"分组名已存在"]; return;
            }
            NSUInteger i = [store.groups indexOfObject:oldName];
            if (i != NSNotFound) store.groups[i] = name;
            for (NSMutableDictionary *c in store.channels)
                if ([c[@"group"] isEqualToString:oldName]) c[@"group"] = name;
            if ([[weak currentFilter] isEqualToString:oldName]) [weak setCurrentFilter:name];
            [store save];
            [weak refresh];
        }]];
    [alert addAction:[UIAlertAction actionWithTitle:@"取消"
        style:UIAlertActionStyleCancel handler:nil]];
    [self presentViewController:alert animated:YES completion:nil];
}
- (void)deleteGroup:(NSString *)name {
    Store *store = [Store shared];
    BOOL isDefault = [name isEqualToString:[store defaultGroup]];
    NSString *msg = @"只删除分组，里面的链接会保留，移到默认分组。";
    UIAlertController *alert = [UIAlertController
        alertControllerWithTitle:[NSString stringWithFormat:@"删除「%@」？", name]
                         message:msg
                  preferredStyle:UIAlertControllerStyleAlert];
    __weak typeof(self) weak = self;
    [alert addAction:[UIAlertAction actionWithTitle:@"删除"
        style:UIAlertActionStyleDestructive handler:^(UIAlertAction *a) {
            [store.groups removeObject:name];
            if (!store.groups.count)
                [store.groups addObject:@"我的链接"];
            NSString *fallback = [store defaultGroup];
            for (NSMutableDictionary *c in store.channels)
                if ([c[@"group"] isEqualToString:name])
                    c[@"group"] = fallback;
            (void)isDefault;
            if ([[weak currentFilter] isEqualToString:name]) [weak setCurrentFilter:@"全部"];
            [store save];
            [weak refresh];
        }]];
    [alert addAction:[UIAlertAction actionWithTitle:@"取消"
        style:UIAlertActionStyleCancel handler:nil]];
    [self presentViewController:alert animated:YES completion:nil];
}
- (void)newGroup {
    UIAlertController *alert = [UIAlertController
        alertControllerWithTitle:@"新建分组" message:nil
                  preferredStyle:UIAlertControllerStyleAlert];
    [alert addTextFieldWithConfigurationHandler:^(UITextField *tf) {
        tf.placeholder = @"分组名";
    }];
    __weak typeof(self) weak = self;
    [alert addAction:[UIAlertAction actionWithTitle:@"确定"
        style:UIAlertActionStyleDefault handler:^(UIAlertAction *a) {
            NSString *name = Trim(alert.textFields.firstObject.text);
            if (!name.length) return;
            Store *store = [Store shared];
            if ([store.groups containsObject:name] ||
                [@[@"全部", @"最近", @"收藏"] containsObject:name]) {
                [weak toast:@"分组名已存在"]; return;
            }
            [store.groups addObject:name];
            [store save];
            [weak setCurrentFilter:name];
            [weak refresh];
        }]];
    [alert addAction:[UIAlertAction actionWithTitle:@"取消"
        style:UIAlertActionStyleCancel handler:nil]];
    [self presentViewController:alert animated:YES completion:nil];
}

// ---- table
- (NSInteger)tableView:(UITableView *)t numberOfRowsInSection:(NSInteger)s {
    return _visible.count;
}
- (UITableViewCell *)tableView:(UITableView *)t
         cellForRowAtIndexPath:(NSIndexPath *)ip {
    static NSString *cid = @"cell";
    UITableViewCell *cell = [t dequeueReusableCellWithIdentifier:cid];
    if (!cell) cell = [[UITableViewCell alloc]
                       initWithStyle:UITableViewCellStyleSubtitle
                     reuseIdentifier:cid];
    NSDictionary *c = _visible[ip.row];
    BOOL dead = [c[@"dead"] boolValue];
    cell.textLabel.text = c[@"name"];
    cell.textLabel.textColor = dead ? [UIColor tertiaryLabelColor] :
                                      [UIColor labelColor];
    NSString *host = [NSURL URLWithString:c[@"url"]].host ?: c[@"url"];
    NSString *groupPart = [c[@"group"] length] ?
        [NSString stringWithFormat:@"%@ · ", c[@"group"]] : @"";
    cell.detailTextLabel.text = [NSString stringWithFormat:@"%@%@%@",
        dead ? @"失效 · " : @"", groupPart, host];
    cell.detailTextLabel.textColor = [UIColor secondaryLabelColor];
    cell.accessoryType = UITableViewCellAccessoryDisclosureIndicator;
    return cell;
}
- (void)tableView:(UITableView *)t didSelectRowAtIndexPath:(NSIndexPath *)ip {
    [t deselectRowAtIndexPath:ip animated:YES];
    TapHaptic();
    [self playChannel:_visible[ip.row]];
}
- (UITableViewCellEditingStyle)tableView:(UITableView *)t
           editingStyleForRowAtIndexPath:(NSIndexPath *)ip {
    return UITableViewCellEditingStyleNone;   // move handles only
}
- (BOOL)tableView:(UITableView *)t
    shouldIndentWhileEditingRowAtIndexPath:(NSIndexPath *)ip {
    return NO;
}
- (BOOL)tableView:(UITableView *)t canMoveRowAtIndexPath:(NSIndexPath *)ip {
    return YES;
}
- (void)tableView:(UITableView *)t moveRowAtIndexPath:(NSIndexPath *)from
      toIndexPath:(NSIndexPath *)to {
    Store *store = [Store shared];
    NSMutableDictionary *ch = _visible[from.row];
    NSMutableDictionary *target = _visible[to.row];
    [store.channels removeObject:ch];
    NSUInteger idx = [store.channels indexOfObject:target];
    if (to.row > from.row) idx++;
    if (idx > store.channels.count) idx = store.channels.count;
    [store.channels insertObject:ch atIndex:idx];
    [store save];
    [self refresh];
}
- (UISwipeActionsConfiguration *)tableView:(UITableView *)t
    trailingSwipeActionsConfigurationForRowAtIndexPath:(NSIndexPath *)ip {
    NSMutableDictionary *ch = _visible[ip.row];
    __weak typeof(self) weak = self;
    UIContextualAction *del = [UIContextualAction
        contextualActionWithStyle:UIContextualActionStyleDestructive
                            title:@"删除"
                          handler:^(UIContextualAction *a, UIView *v,
                                    void (^done)(BOOL)) {
            [[Store shared].channels removeObject:ch];
            [[Store shared] save];
            [weak refresh];
            done(YES);
        }];
    UIContextualAction *edit = [UIContextualAction
        contextualActionWithStyle:UIContextualActionStyleNormal
                            title:@"编辑"
                          handler:^(UIContextualAction *a, UIView *v,
                                    void (^done)(BOOL)) {
            [weak editChannel:ch];
            done(YES);
        }];
    edit.backgroundColor = [UIColor systemBlueColor];
    return [UISwipeActionsConfiguration
            configurationWithActions:@[del, edit]];
}
- (UISwipeActionsConfiguration *)tableView:(UITableView *)t
    leadingSwipeActionsConfigurationForRowAtIndexPath:(NSIndexPath *)ip {
    NSMutableDictionary *ch = _visible[ip.row];
    __weak typeof(self) weak = self;
    UIContextualAction *copy = [UIContextualAction
        contextualActionWithStyle:UIContextualActionStyleNormal
                            title:@"复制链接"
                          handler:^(UIContextualAction *a, UIView *v,
                                    void (^done)(BOOL)) {
            [UIPasteboard generalPasteboard].string = ch[@"url"];
            [weak toast:@"已复制"];
            done(YES);
        }];
    copy.backgroundColor = [UIColor systemTealColor];
    UIContextualAction *dup = [UIContextualAction
        contextualActionWithStyle:UIContextualActionStyleNormal
                            title:@"复制一条"
                          handler:^(UIContextualAction *a, UIView *v,
                                    void (^done)(BOOL)) {
            Store *store = [Store shared];
            NSUInteger i = [store.channels indexOfObject:ch];
            [store.channels insertObject:[ch mutableCopy]
                                 atIndex:i == NSNotFound ?
                                         store.channels.count : i + 1];
            [store save];
            [weak refresh];
            done(YES);
        }];
    dup.backgroundColor = [UIColor systemIndigoColor];
    UIContextualAction *pin = [UIContextualAction
        contextualActionWithStyle:UIContextualActionStyleNormal
                            title:@"置顶"
                          handler:^(UIContextualAction *a, UIView *v,
                                    void (^done)(BOOL)) {
            Store *store = [Store shared];
            [store.channels removeObject:ch];
            [store.channels insertObject:ch atIndex:0];
            [store save];
            [weak refresh];
            done(YES);
        }];
    pin.backgroundColor = [UIColor systemOrangeColor];
    UIContextualAction *move = [UIContextualAction
        contextualActionWithStyle:UIContextualActionStyleNormal
                            title:@"移动分组"
                          handler:^(UIContextualAction *a, UIView *v,
                                    void (^done)(BOOL)) {
            [weak moveChannelToGroup:ch];
            done(YES);
        }];
    move.backgroundColor = [UIColor systemGreenColor];
    return [UISwipeActionsConfiguration
            configurationWithActions:@[copy, dup, pin, move]];
}
- (void)moveChannelToGroup:(NSMutableDictionary *)ch {
    UIAlertController *sheet = [UIAlertController
        alertControllerWithTitle:@"移动到分组" message:ch[@"name"]
                  preferredStyle:UIAlertControllerStyleActionSheet];
    __weak typeof(self) weak = self;
    for (NSString *g in [[Store shared].groups copy]) {
        [sheet addAction:[UIAlertAction actionWithTitle:g
            style:UIAlertActionStyleDefault handler:^(UIAlertAction *a) {
                ch[@"group"] = g;
                [[Store shared] save];
                [weak refresh];
            }]];
    }
    [sheet addAction:[UIAlertAction actionWithTitle:@"取消"
        style:UIAlertActionStyleCancel handler:nil]];
    sheet.popoverPresentationController.sourceView = self.view;
    sheet.popoverPresentationController.sourceRect =
        CGRectMake(self.view.bounds.size.width / 2,
                   self.view.bounds.size.height / 2, 1, 1);
    [self presentViewController:sheet animated:YES completion:nil];
}
- (void)toggleEdit {
    [_table setEditing:!_table.editing animated:YES];
    [self updateNavButtons];
}
- (void)searchBar:(UISearchBar *)bar textDidChange:(NSString *)text {
    [self refresh];
}
- (void)searchBarSearchButtonClicked:(UISearchBar *)bar {
    [bar resignFirstResponder];
}

// ---- playback
- (void)playChannel:(NSMutableDictionary *)ch {
    if ([Resolver isRoomUrl:ch[@"url"]]) {
        [self resolveAndPlay:ch];
        return;
    }
    NSString *url = [ch[@"url"] lowercaseString];
    NSString *path = [[NSURL URLWithString:ch[@"url"]].path lowercaseString];
    for (NSString *ext in @[@".flv", @".rtmp", @".rtsp", @".mkv", @".avi"]) {
        if ([path hasSuffix:ext] ||
            ([ext isEqualToString:@".rtmp"] && [url hasPrefix:@"rtmp://"]) ||
            ([ext isEqualToString:@".rtsp"] && [url hasPrefix:@"rtsp://"])) {
            [self toast:@"iOS 不支持 flv/rtmp/rtsp/mkv，请用 m3u8 链接"];
            return;
        }
    }
    // same-name links are backups, tried in order on failure
    NSMutableArray *candidates = [NSMutableArray arrayWithObject:ch];
    for (NSMutableDictionary *c in [Store shared].channels)
        if (c != ch && [c[@"name"] isEqualToString:ch[@"name"]])
            [candidates addObject:c];
    PlayerVC *player = [[PlayerVC alloc] initWithCandidates:candidates index:0];
    __weak typeof(self) weak = self;
    player.onPlayed = ^(NSMutableDictionary *played) { [weak refresh]; };
    [self presentViewController:player animated:YES completion:nil];
}


- (void)resolveAndPlay:(NSMutableDictionary *)ch {
    UIAlertController *loading = [UIAlertController
        alertControllerWithTitle:@"正在解析直播间…"
                         message:[Resolver platformOf:ch[@"url"]]
                  preferredStyle:UIAlertControllerStyleAlert];
    [self presentViewController:loading animated:YES completion:nil];
    __weak typeof(self) weak = self;
    [Resolver resolve:ch[@"url"] completion:^(NSDictionary *result,
                                              NSString *error) {
        [loading dismissViewControllerAnimated:YES completion:^{
            if (error || !result) {
                ch[@"dead"] = @YES;
                [[Store shared] save];
                [weak refresh];
                [weak toast:error ?: @"解析失败"];
                return;
            }
            NSMutableArray *playable = [NSMutableArray array];
            for (NSDictionary *st in result[@"streams"])
                if (![st[@"format"] isEqualToString:@"flv"])
                    [playable addObject:st];
            if (!playable.count) {
                [weak toast:@"只有 FLV 流，iOS 无法播放"];
                return;
            }
            if ([result[@"title"] length] &&
                ([ch[@"name"] isEqualToString:ch[@"url"]] ||
                 [ch[@"name"] hasSuffix:@"直播间"]))
                ch[@"name"] = result[@"title"];
            ch[@"dead"] = @NO;
            ch[@"lastPlayed"] = @((long long)
                ([[NSDate date] timeIntervalSince1970] * 1000));
            [[Store shared] save];
            [weak refresh];
            if (playable.count == 1) {
                [weak playResolved:playable.firstObject
                           channel:ch result:result];
                return;
            }
            UIAlertController *sheet = [UIAlertController
                alertControllerWithTitle:@"选择清晰度"
                                 message:result[@"title"]
                          preferredStyle:UIAlertControllerStyleActionSheet];
            for (NSDictionary *st in playable) {
                [sheet addAction:[UIAlertAction
                    actionWithTitle:st[@"quality"]
                              style:UIAlertActionStyleDefault
                            handler:^(UIAlertAction *a) {
                        [weak playResolved:st channel:ch result:result];
                    }]];
            }
            [sheet addAction:[UIAlertAction actionWithTitle:@"取消"
                style:UIAlertActionStyleCancel handler:nil]];
            sheet.popoverPresentationController.sourceView = weak.view;
            sheet.popoverPresentationController.sourceRect =
                CGRectMake(weak.view.bounds.size.width / 2,
                           weak.view.bounds.size.height / 2, 1, 1);
            [weak presentViewController:sheet animated:YES completion:nil];
        }];
    }];
}
- (void)playResolved:(NSDictionary *)stream
             channel:(NSMutableDictionary *)ch
              result:(NSDictionary *)result {
    NSMutableDictionary *temp = [@{
        @"name": [result[@"title"] length] ? result[@"title"] : ch[@"name"],
        @"url": stream[@"url"], @"group": ch[@"group"] ?: @"",
        @"referer": result[@"referer"] ?: @"", @"ua": @"",
        @"fav": @NO, @"dead": @NO, @"lastPlayed": @0} mutableCopy];
    PlayerVC *player = [[PlayerVC alloc]
        initWithCandidates:@[temp] index:0];
    __weak typeof(self) weak = self;
    player.onPlayed = ^(NSMutableDictionary *played) { [weak refresh]; };
    [self presentViewController:player animated:YES completion:nil];
}

// ---- add / edit / import
- (NSString *)currentGroupForNew {
    if ([[Store shared].groups containsObject:_filter]) return _filter;
    return [[Store shared] defaultGroup];
}
- (void)editChannel:(NSMutableDictionary *)ch {   // nil = add new
    UIAlertController *alert = [UIAlertController
        alertControllerWithTitle:ch ? @"编辑链接" : @"添加链接"
                         message:nil
                  preferredStyle:UIAlertControllerStyleAlert];
    [alert addTextFieldWithConfigurationHandler:^(UITextField *tf) {
        tf.placeholder = @"名字";
        tf.text = ch ? ch[@"name"] : @"";
    }];
    [alert addTextFieldWithConfigurationHandler:^(UITextField *tf) {
        tf.placeholder = @"链接";
        tf.text = ch ? ch[@"url"] : @"";
        tf.keyboardType = UIKeyboardTypeURL;
        tf.autocapitalizationType = UITextAutocapitalizationTypeNone;
    }];
    [alert addTextFieldWithConfigurationHandler:^(UITextField *tf) {
        tf.placeholder = @"Referer";
        tf.text = ch ? ch[@"referer"] : @"";
        tf.keyboardType = UIKeyboardTypeURL;
        tf.autocapitalizationType = UITextAutocapitalizationTypeNone;
    }];
    [alert addTextFieldWithConfigurationHandler:^(UITextField *tf) {
        tf.placeholder = @"分组";
        tf.text = ch ? ch[@"group"] : [self currentGroupForNew];
    }];
    __weak typeof(self) weak = self;
    [alert addAction:[UIAlertAction actionWithTitle:@"保存"
        style:UIAlertActionStyleDefault handler:^(UIAlertAction *a) {
            NSString *name = Trim(alert.textFields[0].text);
            NSString *url = Trim(alert.textFields[1].text);
            url = [Resolver extractUrlFromText:url] ?: url;
            NSString *referer = Trim(alert.textFields[2].text);
            NSString *group = Trim(alert.textFields[3].text);
            if (!url.length) return;
            Store *store = [Store shared];
            if (group.length && ![store.groups containsObject:group] &&
                ![@[@"全部", @"最近", @"收藏"] containsObject:group])
                [store.groups addObject:group];
            if (ch) {
                ch[@"name"] = name.length ? name : url;
                ch[@"url"] = url;
                ch[@"referer"] = referer;
                ch[@"group"] = group;
                ch[@"dead"] = @NO;
            } else {
                [store importText:[NSString stringWithFormat:@"%@ %@",
                                   name, url]
                        intoGroup:group.length ? group :
                                  [weak currentGroupForNew]];
                for (NSMutableDictionary *c in store.channels)
                    if ([c[@"url"] isEqualToString:url]) c[@"referer"] = referer;
            }
            [store save];
            [weak refresh];
        }]];
    [alert addAction:[UIAlertAction actionWithTitle:@"取消"
        style:UIAlertActionStyleCancel handler:nil]];
    [self presentViewController:alert animated:YES completion:nil];
}
- (void)showSettings:(UIButton *)sender {
    SettingsMenuVC *vc = [[SettingsMenuVC alloc]
        initWithItems:[self settingsItems]];
    vc.overrideUserInterfaceStyle = [ListVC appearanceStyle];
    [self presentViewController:vc animated:YES completion:nil];
}
- (NSArray *)settingsItems {
    __weak typeof(self) weak = self;
    NSDictionary *add = @{@"title": @"添加链接", @"icon": @"plus", @"handler": ^{
                    [weak editChannel:nil];
                }};
    NSDictionary *paste = @{@"title": @"剪贴板导入", @"icon": @"doc.on.clipboard", @"handler": ^{
                    NSString *text = [UIPasteboard generalPasteboard].string;
                    NSString *shareUrl = [Resolver extractUrlFromText:text];
                    int n;
                    if (shareUrl && [Resolver isRoomUrl:shareUrl]) {
                        NSString *name = [NSString stringWithFormat:
                            @"%@直播间", [Resolver platformOf:shareUrl]];
                        n = [[Store shared] importText:
                             [NSString stringWithFormat:@"%@ %@", name, shareUrl]
                             intoGroup:[weak currentGroupForNew]];
                    } else {
                        n = text.length ?
                            [[Store shared] importText:text
                                             intoGroup:[weak currentGroupForNew]] : 0;
                    }
                    [weak refresh];
                    [weak toast:n ? [NSString stringWithFormat:@"已导入 %d 条", n] :
                                    @"剪贴板里没有链接"];
                }};
    NSDictionary *importBackup = @{@"title": @"导入备份", @"icon": @"square.and.arrow.down", @"handler": ^{
                    UIDocumentPickerViewController *picker =
                        [[UIDocumentPickerViewController alloc]
                            initForOpeningContentTypes:@[UTTypePlainText, UTTypeData]
                                                asCopy:YES];
                    picker.delegate = weak;
                    [weak presentViewController:picker animated:YES
                                     completion:nil];
                }};
    NSDictionary *exportBackup = @{@"title": @"导出备份", @"icon": @"square.and.arrow.up", @"handler": ^{
                    NSString *path = [NSTemporaryDirectory()
                        stringByAppendingPathComponent:@"m3u8备份.m3u"];
                    [[[Store shared] backupText] writeToFile:path atomically:YES
                        encoding:NSUTF8StringEncoding error:nil];
                    UIActivityViewController *share =
                        [[UIActivityViewController alloc]
                        initWithActivityItems:@[[NSURL fileURLWithPath:path]]
                        applicationActivities:nil];
                    share.popoverPresentationController.barButtonItem =
                        weak.navigationItem.rightBarButtonItems.firstObject;
                    [weak presentViewController:share animated:YES
                                     completion:nil];
                }};
    NSDictionary *haptics = @{@"title": @"震动反馈",
                              @"icon": @"iphone.radiowaves.left.and.right",
                              @"switch": @"haptics"};
    NSDictionary *about = @{@"title": @"关于", @"icon": @"info.circle",
                            @"about": @YES};
    return @[add, paste, exportBackup, importBackup, haptics, about];
}
- (void)documentPicker:(UIDocumentPickerViewController *)controller
    didPickDocumentsAtURLs:(NSArray<NSURL *> *)urls {
    NSURL *url = urls.firstObject;
    if (!url) return;
    BOOL scoped = [url startAccessingSecurityScopedResource];
    NSString *text = [NSString stringWithContentsOfURL:url
                                              encoding:NSUTF8StringEncoding
                                                 error:nil];
    if (!text) text = [NSString stringWithContentsOfURL:url
                                               encoding:0x80000632 /*GBK*/
                                                  error:nil];
    if (scoped) [url stopAccessingSecurityScopedResource];
    int n = text.length ?
        [[Store shared] importText:text intoGroup:[self currentGroupForNew]] : 0;
    [self refresh];
    [self toast:n ? [NSString stringWithFormat:@"已导入 %d 条", n] :
                    @"文件里没有识别到链接"];
}

- (void)toast:(NSString *)msg {
    UIAlertController *alert = [UIAlertController
        alertControllerWithTitle:nil message:msg
                  preferredStyle:UIAlertControllerStyleAlert];
    [self presentViewController:alert animated:YES completion:^{
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW,
                                     (int64_t)(1.2 * NSEC_PER_SEC)),
                       dispatch_get_main_queue(), ^{
            [alert dismissViewControllerAnimated:YES completion:nil];
        });
    }];
}
@end

// ------------------------------------------------------------------ resolve UI


@implementation ResolveVC {
    UITextView *_input;
    UITableView *_table;
    NSArray *_streams;
    NSDictionary *_result;
    NSString *_lastInput;
    UIActivityIndicatorView *_spinner;
    BOOL _resolving;
}
- (void)viewDidLoad {
    [super viewDidLoad];
    self.navigationItem.rightBarButtonItem = [[UIBarButtonItem alloc]
        initWithImage:[UIImage systemImageNamed:@"clock.arrow.circlepath"]
                style:UIBarButtonItemStylePlain target:self
               action:@selector(openHistory)];
    self.view.backgroundColor = [UIColor systemBackgroundColor];
    _input = [UITextView new];
    _input.font = [UIFont systemFontOfSize:15];
    _input.layer.borderWidth = 0.5;
    _input.layer.borderColor = [UIColor separatorColor].CGColor;
    _input.layer.cornerRadius = 8;
    UILabel *hint = [UILabel new];
    hint.text = @"粘贴直播间链接（分享口令 / 短链 / 完整链接均可）\n"
                 "支持：抖音 虎牙 斗鱼 哔哩哔哩 快手 YY 小红书";
    hint.font = [UIFont systemFontOfSize:13];
    hint.textColor = [UIColor secondaryLabelColor];
    hint.numberOfLines = 0;
    UIStackView *buttons = [UIStackView new];
    buttons.axis = UILayoutConstraintAxisHorizontal;
    buttons.distribution = UIStackViewDistributionFillEqually;
    buttons.spacing = 10;
    for (NSString *title in @[@"粘贴", @"解析"]) {
        UIButton *b = [UIButton buttonWithType:UIButtonTypeSystem];
        [b setTitle:title forState:UIControlStateNormal];
        b.titleLabel.font = [UIFont systemFontOfSize:16
                                              weight:UIFontWeightMedium];
        b.backgroundColor = [title isEqualToString:@"解析"] ?
            [UIColor systemBlueColor] :
            [UIColor secondarySystemBackgroundColor];
        [b setTitleColor:[title isEqualToString:@"解析"] ?
            [UIColor whiteColor] : [UIColor labelColor]
                forState:UIControlStateNormal];
        b.layer.cornerRadius = 10;
        [b addTarget:self action:@selector(buttonTapped:)
            forControlEvents:UIControlEventTouchUpInside];
        [buttons addArrangedSubview:b];
    }
    _table = [[UITableView alloc] initWithFrame:CGRectZero
                                          style:UITableViewStylePlain];
    _table.dataSource = self;
    _table.delegate = self;
    _table.rowHeight = 60;
    for (UIView *v in @[_input, hint, buttons, _table]) {
        v.translatesAutoresizingMaskIntoConstraints = NO;
        [self.view addSubview:v];
    }
    UILayoutGuide *safe = self.view.safeAreaLayoutGuide;
    [NSLayoutConstraint activateConstraints:@[
        [_input.topAnchor constraintEqualToAnchor:safe.topAnchor constant:12],
        [_input.leadingAnchor constraintEqualToAnchor:safe.leadingAnchor constant:12],
        [_input.trailingAnchor constraintEqualToAnchor:safe.trailingAnchor constant:-12],
        [_input.heightAnchor constraintEqualToConstant:84],
        [hint.topAnchor constraintEqualToAnchor:_input.bottomAnchor constant:8],
        [hint.leadingAnchor constraintEqualToAnchor:safe.leadingAnchor constant:12],
        [hint.trailingAnchor constraintEqualToAnchor:safe.trailingAnchor constant:-12],
        [buttons.topAnchor constraintEqualToAnchor:hint.bottomAnchor constant:10],
        [buttons.leadingAnchor constraintEqualToAnchor:safe.leadingAnchor constant:12],
        [buttons.trailingAnchor constraintEqualToAnchor:safe.trailingAnchor constant:-12],
        [buttons.heightAnchor constraintEqualToConstant:44],
        [_table.topAnchor constraintEqualToAnchor:buttons.bottomAnchor constant:10],
        [_table.leadingAnchor constraintEqualToAnchor:safe.leadingAnchor],
        [_table.trailingAnchor constraintEqualToAnchor:safe.trailingAnchor],
        [_table.bottomAnchor constraintEqualToAnchor:safe.bottomAnchor],
    ]];
}
- (void)saveHistory:(NSString *)input result:(NSDictionary *)result {
    NSUserDefaults *d = [NSUserDefaults standardUserDefaults];
    NSMutableArray *history =
        [[d arrayForKey:@"resolveHistory"] mutableCopy]
        ?: [NSMutableArray array];
    for (NSInteger i = (NSInteger)history.count - 1; i >= 0; i--) {
        if ([history[i][@"input"] isEqualToString:input])
            [history removeObjectAtIndex:i];
    }
    [history insertObject:@{
        @"input": input,
        @"platform": result[@"platform"] ?: @"",
        @"title": result[@"title"] ?: @"",
        @"count": @([result[@"streams"] count]),
        @"time": @([[NSDate date] timeIntervalSince1970])} atIndex:0];
    while (history.count > 100) [history removeLastObject];
    [d setObject:history forKey:@"resolveHistory"];
}
- (void)openHistory {
    HistoryVC *vc = [HistoryVC new];
    __weak typeof(self) weak = self;
    vc.onPick = ^(NSString *input) {
        [weak dismissViewControllerAnimated:YES completion:^{
            [weak fillAndResolve:input];
        }];
    };
    UINavigationController *nav = [[UINavigationController alloc]
        initWithRootViewController:vc];
    nav.overrideUserInterfaceStyle = [ListVC appearanceStyle];
    vc.overrideUserInterfaceStyle = [ListVC appearanceStyle];
    [self presentViewController:nav animated:YES completion:nil];
}
- (void)viewWillAppear:(BOOL)animated {
    [super viewWillAppear:animated];
    NSString *clip = [UIPasteboard generalPasteboard].string;
    if (!clip.length || [clip isEqualToString:_lastInput] ||
        [clip isEqualToString:_input.text]) return;
    NSString *url = [Resolver extractUrlFromText:clip];
    if (url && [Resolver isRoomUrl:url]) {
        _input.text = clip;
        [self doResolve];
    }
}
- (void)fillAndResolve:(NSString *)input {
    _input.text = input;
    [self doResolve];
}
- (void)setResult:(NSDictionary *)result {
    _result = result;
    _streams = result[@"streams"];
    [_table reloadData];
}
- (NSDictionary *)currentResult { return _result; }
- (void)buttonTapped:(UIButton *)b {
    TapHaptic();
    NSString *title = [b titleForState:UIControlStateNormal];
    if ([title isEqualToString:@"粘贴"]) {
        _input.text = [UIPasteboard generalPasteboard].string ?: @"";
    } else if ([title isEqualToString:@"解析"]) {
        [self doResolve];
    }
}
- (void)doResolve {
    if (_resolving) return;
    [_input resignFirstResponder];
    NSString *input = Trim(_input.text);
    if (!input.length) { [self toast:@"先粘贴直播间链接"]; return; }
    _resolving = YES;
    _lastInput = input;
    if (!_spinner) {
        _spinner = [[UIActivityIndicatorView alloc]
            initWithActivityIndicatorStyle:
                UIActivityIndicatorViewStyleMedium];
        _spinner.hidesWhenStopped = YES;
        _spinner.translatesAutoresizingMaskIntoConstraints = NO;
        [self.view addSubview:_spinner];
        [NSLayoutConstraint activateConstraints:@[
            [_spinner.centerXAnchor
                constraintEqualToAnchor:self.view.centerXAnchor],
            [_spinner.centerYAnchor
                constraintEqualToAnchor:self.view.centerYAnchor],
        ]];
    }
    [_spinner startAnimating];
    __weak typeof(self) weak = self;
    [Resolver resolve:input completion:^(NSDictionary *result,
                                         NSString *error) {
        [weak finishResolving];
        if (error || !result) {
            [weak toast:error ?: @"解析失败"];
            return;
        }
        [weak setResult:result];
        [weak saveHistory:input result:result];
    }];
}
- (void)finishResolving {
    _resolving = NO;
    [_spinner stopAnimating];
}
- (NSInteger)tableView:(UITableView *)t numberOfRowsInSection:(NSInteger)s {
    return _streams.count;
}
- (UITableViewCell *)tableView:(UITableView *)t
         cellForRowAtIndexPath:(NSIndexPath *)ip {
    static NSString *cid = @"stream";
    UITableViewCell *cell = [t dequeueReusableCellWithIdentifier:cid];
    if (!cell) cell = [[UITableViewCell alloc]
                       initWithStyle:UITableViewCellStyleSubtitle
                     reuseIdentifier:cid];
    NSDictionary *st = _streams[ip.row];
    cell.textLabel.text = [NSString stringWithFormat:@"%@ · %@",
                           st[@"quality"],
                           [st[@"format"] uppercaseString]];
    cell.detailTextLabel.text = st[@"url"];
    cell.detailTextLabel.lineBreakMode = NSLineBreakByTruncatingMiddle;
    return cell;
}
- (void)tableView:(UITableView *)t didSelectRowAtIndexPath:(NSIndexPath *)ip {
    [t deselectRowAtIndexPath:ip animated:YES];
    TapHaptic();
    [self playStream:_streams[ip.row] result:_result];
}
- (UIContextMenuConfiguration *)tableView:(UITableView *)t
    contextMenuConfigurationForRowAtIndexPath:(NSIndexPath *)ip
                                        point:(CGPoint)point {
    NSDictionary *st = _streams[ip.row];
    __weak typeof(self) weak = self;
    return [UIContextMenuConfiguration
        configurationWithIdentifier:nil
                    previewProvider:nil
                     actionProvider:^UIMenu *(NSArray *suggested) {
        UIAction *play = [UIAction
            actionWithTitle:@"播放"
                      image:[UIImage systemImageNamed:@"play.fill"]
                 identifier:nil
                    handler:^(__kindof UIAction *a) {
                        [weak playStream:st result:[weak currentResult]];
                    }];
        UIAction *save = [UIAction
            actionWithTitle:@"保存到我的链接"
                      image:[UIImage systemImageNamed:@"plus.circle"]
                 identifier:nil
                    handler:^(__kindof UIAction *a) {
                        [weak saveCurrentRoom];
                    }];
        UIAction *copy = [UIAction
            actionWithTitle:@"复制流地址"
                      image:[UIImage systemImageNamed:@"link"]
                 identifier:nil
                    handler:^(__kindof UIAction *a) {
                        [UIPasteboard generalPasteboard].string = st[@"url"];
                        [weak toast:@"已复制"];
                    }];
        return [UIMenu menuWithTitle:@"" children:@[play, save, copy]];
    }];
}
- (void)saveCurrentRoom {
    // Save the room link, not the stream url: stream urls expire,
    // room links re-resolve fresh on every play.
    NSDictionary *res = _result;
    NSString *name = [res[@"title"] length] ? res[@"title"] :
        [NSString stringWithFormat:@"%@直播间", res[@"platform"]];
    NSString *url = [Resolver extractUrlFromText:_lastInput] ?: _lastInput;
    [[Store shared] importText:
        [NSString stringWithFormat:@"%@ %@", name, url]
        intoGroup:self.group ?: [[Store shared] defaultGroup]];
    [self toast:@"已保存"];
}
- (void)playStream:(NSDictionary *)stream result:(NSDictionary *)result {
    if ([stream[@"format"] isEqualToString:@"flv"]) {
        // AVPlayer cannot play FLV; try the same path as HLS.
        NSString *u = stream[@"url"];
        NSMutableArray *tries = [NSMutableArray array];
        NSString *a = [u stringByReplacingOccurrencesOfString:@".flv"
                                                   withString:@".m3u8"];
        NSString *b = [u stringByReplacingOccurrencesOfString:@".flv"
                                                   withString:@"/index.m3u8"];
        for (NSString *candidate in @[a, b]) {
            if ([candidate isEqualToString:u]) continue;
            NSMutableDictionary *copy = [stream mutableCopy];
            copy[@"url"] = candidate;
            copy[@"format"] = @"m3u8";
            [tries addObject:copy];
        }
        if (tries.count) {
            [self playStream:tries[0] result:result];
            return;
        }
        [self toast:@"iOS 系统播放器不支持 FLV，请选 m3u8 线路"];
        return;
    }
    if (self.onPlay) { self.onPlay(stream, result); return; }
    NSMutableDictionary *temp = [@{
        @"name": [result[@"title"] length] ? result[@"title"] : @"直播",
        @"url": stream[@"url"], @"group": @"",
        @"referer": result[@"referer"] ?: @"", @"ua": @"",
        @"fav": @NO, @"dead": @NO, @"lastPlayed": @0} mutableCopy];
    PlayerVC *player = [[PlayerVC alloc]
        initWithCandidates:@[temp] index:0];
    [self presentViewController:player animated:YES completion:nil];
}
- (void)toast:(NSString *)msg {
    UIAlertController *alert = [UIAlertController
        alertControllerWithTitle:nil message:msg
                  preferredStyle:UIAlertControllerStyleAlert];
    [self presentViewController:alert animated:YES completion:^{
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW,
                                     (int64_t)(1.4 * NSEC_PER_SEC)),
                       dispatch_get_main_queue(), ^{
            [alert dismissViewControllerAnimated:YES completion:nil];
        });
    }];
}
@end

@implementation HistoryVC {
    NSMutableArray *_items;
}
- (instancetype)init {
    return [super initWithStyle:UITableViewStyleInsetGrouped];
}
- (void)viewDidLoad {
    [super viewDidLoad];
    self.title = @"历史记录";
    self.navigationItem.leftBarButtonItem = [[UIBarButtonItem alloc]
        initWithTitle:@"完成" style:UIBarButtonItemStylePlain
               target:self action:@selector(close)];
    UIBarButtonItem *clear = [[UIBarButtonItem alloc]
        initWithTitle:@"清空" style:UIBarButtonItemStylePlain
               target:self action:@selector(clearAll)];
    clear.tintColor = [UIColor systemRedColor];
    self.navigationItem.rightBarButtonItem = clear;
    self.tableView.rowHeight = 64;
    _items = [[[NSUserDefaults standardUserDefaults]
               arrayForKey:@"resolveHistory"] mutableCopy]
             ?: [NSMutableArray array];
}
- (void)close {
    [self dismissViewControllerAnimated:YES completion:nil];
}
- (void)clearAll {
    [_items removeAllObjects];
    [[NSUserDefaults standardUserDefaults]
        removeObjectForKey:@"resolveHistory"];
    [self.tableView reloadData];
}
- (NSInteger)tableView:(UITableView *)t numberOfRowsInSection:(NSInteger)s {
    return _items.count;
}
- (UITableViewCell *)tableView:(UITableView *)t
         cellForRowAtIndexPath:(NSIndexPath *)ip {
    static NSString *cid = @"history";
    UITableViewCell *cell = [t dequeueReusableCellWithIdentifier:cid];
    UILabel *badge, *titleLabel, *dateLabel, *countLabel;
    if (!cell) {
        cell = [[UITableViewCell alloc]
                initWithStyle:UITableViewCellStyleDefault
              reuseIdentifier:cid];
        cell.accessoryType = UITableViewCellAccessoryDisclosureIndicator;
        badge = [UILabel new]; badge.tag = 1;
        badge.font = [UIFont systemFontOfSize:13 weight:UIFontWeightMedium];
        badge.textColor = [UIColor whiteColor];
        badge.textAlignment = NSTextAlignmentCenter;
        badge.backgroundColor = [UIColor colorWithRed:0.13 green:0.32
                                                   blue:0.55 alpha:1];
        badge.layer.cornerRadius = 11;
        badge.layer.masksToBounds = YES;
        titleLabel = [UILabel new]; titleLabel.tag = 2;
        titleLabel.font = [UIFont systemFontOfSize:17];
        dateLabel = [UILabel new]; dateLabel.tag = 3;
        dateLabel.font = [UIFont systemFontOfSize:13];
        dateLabel.textColor = [UIColor secondaryLabelColor];
        countLabel = [UILabel new]; countLabel.tag = 4;
        countLabel.font = [UIFont systemFontOfSize:14];
        countLabel.textColor = [UIColor secondaryLabelColor];
        countLabel.textAlignment = NSTextAlignmentRight;
        for (UIView *v in @[badge, titleLabel, dateLabel, countLabel]) {
            v.translatesAutoresizingMaskIntoConstraints = NO;
            [cell.contentView addSubview:v];
        }
        UILayoutGuide *g = cell.contentView.layoutMarginsGuide;
        [NSLayoutConstraint activateConstraints:@[
            [badge.leadingAnchor constraintEqualToAnchor:g.leadingAnchor],
            [badge.centerYAnchor
                constraintEqualToAnchor:cell.contentView.centerYAnchor],
            [badge.heightAnchor constraintEqualToConstant:22],
            [badge.widthAnchor constraintGreaterThanOrEqualToConstant:44],
            [titleLabel.leadingAnchor
                constraintEqualToAnchor:badge.trailingAnchor constant:10],
            [titleLabel.topAnchor
                constraintEqualToAnchor:cell.contentView.topAnchor
                               constant:10],
            [titleLabel.trailingAnchor
                constraintLessThanOrEqualToAnchor:countLabel.leadingAnchor
                                         constant:-8],
            [dateLabel.leadingAnchor
                constraintEqualToAnchor:titleLabel.leadingAnchor],
            [dateLabel.topAnchor
                constraintEqualToAnchor:titleLabel.bottomAnchor constant:3],
            [countLabel.trailingAnchor
                constraintEqualToAnchor:g.trailingAnchor],
            [countLabel.centerYAnchor
                constraintEqualToAnchor:cell.contentView.centerYAnchor],
            [countLabel.widthAnchor constraintEqualToConstant:64],
        ]];
    } else {
        badge = [cell.contentView viewWithTag:1];
        titleLabel = [cell.contentView viewWithTag:2];
        dateLabel = [cell.contentView viewWithTag:3];
        countLabel = [cell.contentView viewWithTag:4];
    }
    NSDictionary *item = _items[ip.row];
    badge.text = [NSString stringWithFormat:@"  %@  ", item[@"platform"]];
    titleLabel.text = [item[@"title"] length] ? item[@"title"] :
        [NSString stringWithFormat:@"%@直播间", item[@"platform"]];
    NSDate *date = [NSDate dateWithTimeIntervalSince1970:
                    [item[@"time"] doubleValue]];
    NSDateFormatter *fmt = [NSDateFormatter new];
    fmt.dateFormat = @"yyyy年MM月dd日 HH:mm";
    dateLabel.text = [fmt stringFromDate:date];
    countLabel.text = [item[@"count"] integerValue] > 0 ?
        [NSString stringWithFormat:@"%ld 条流",
         (long)[item[@"count"] integerValue]] : @"";
    return cell;
}
- (void)tableView:(UITableView *)t didSelectRowAtIndexPath:(NSIndexPath *)ip {
    [t deselectRowAtIndexPath:ip animated:YES];
    if (self.onPick) self.onPick(_items[ip.row][@"input"]);
}
- (void)tableView:(UITableView *)t
    commitEditingStyle:(UITableViewCellEditingStyle)style
     forRowAtIndexPath:(NSIndexPath *)ip {
    if (style != UITableViewCellEditingStyleDelete) return;
    [_items removeObjectAtIndex:ip.row];
    [[NSUserDefaults standardUserDefaults] setObject:_items
                                              forKey:@"resolveHistory"];
    [t deleteRowsAtIndexPaths:@[ip]
             withRowAnimation:UITableViewRowAnimationAutomatic];
}
@end

// ------------------------------------------------------------------ app
@interface AppDelegate : UIResponder <UIApplicationDelegate>
@property (nonatomic, strong) UIWindow *window;
@end
@implementation AppDelegate {
    UITabBarController *_tabs;
    ResolveVC *_resolveVC;
}
- (BOOL)application:(UIApplication *)app
    didFinishLaunchingWithOptions:(NSDictionary *)options {
    self.window = [[UIWindow alloc] initWithFrame:[UIScreen mainScreen].bounds];
    ResolveVC *resolveVC = [ResolveVC new];
    UINavigationController *resolveNav = [[UINavigationController alloc]
        initWithRootViewController:resolveVC];
    resolveNav.tabBarItem = [[UITabBarItem alloc]
        initWithTitle:nil
                image:[UIImage systemImageNamed:@"link.circle"]
           selectedImage:[UIImage systemImageNamed:@"link.circle.fill"]];
    resolveNav.tabBarItem.title = @"";
    resolveNav.tabBarItem.imageInsets = UIEdgeInsetsMake(6, 0, -6, 0);
    UINavigationController *nav = [[UINavigationController alloc]
        initWithRootViewController:[ListVC new]];
    nav.navigationBar.prefersLargeTitles = NO;
    nav.tabBarItem = [[UITabBarItem alloc]
        initWithTitle:nil
                image:[UIImage systemImageNamed:@"play.rectangle"]
           selectedImage:[UIImage systemImageNamed:@"play.rectangle.fill"]];
    nav.tabBarItem.title = @"";
    nav.tabBarItem.imageInsets = UIEdgeInsetsMake(6, 0, -6, 0);
    UITabBarController *tabs = [UITabBarController new];
    tabs.viewControllers = @[resolveNav, nav];
    tabs.selectedIndex = 1;
    for (UIViewController *vc in tabs.viewControllers)
        vc.tabBarItem.title = @"";
    self.window.rootViewController = tabs;
    [self.window makeKeyAndVisible];
    _tabs = tabs;
    _resolveVC = resolveVC;
    NSURL *url = options[UIApplicationLaunchOptionsURLKey];
    if (url) [self handleUrl:url];
    return YES;
}
- (BOOL)application:(UIApplication *)app openURL:(NSURL *)url
            options:(NSDictionary *)options {
    return [self handleUrl:url];
}
- (BOOL)handleUrl:(NSURL *)url {
    if (![url.scheme isEqualToString:@"flux"]) return NO;
    NSURLComponents *c = [NSURLComponents componentsWithURL:url
                                    resolvingAgainstBaseURL:NO];
    NSString *text = nil;
    for (NSURLQueryItem *item in c.queryItems)
        if ([item.name isEqualToString:@"text"]) text = item.value;
    if (!text.length) return NO;
    _tabs.selectedIndex = 0;
    [_resolveVC fillAndResolve:text];
    return YES;
}
@end

int main(int argc, char *argv[]) {
    @autoreleasepool {
        return UIApplicationMain(argc, argv, nil,
                                 NSStringFromClass([AppDelegate class]));
    }
}
