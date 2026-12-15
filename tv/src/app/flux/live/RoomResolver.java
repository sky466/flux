package app.flux.live;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

/**
 * Resolves Huya live room links (huya.com/<room>)
 * to a fresh stream URL at play time, so saved room links never expire.
 */
public class RoomResolver {
    public static class Result {
        public String url;
        public String title;
        public String error;
        public String platform;
        public java.util.List<String[]> streams; // {quality,url}
        public String referer;
        public String cover;
        public long ayyuid;
        public long topSid;
        public long subSid;
    }

    private static final Pattern HUYA_ROOM = Pattern.compile(
            "(?:m\\.|www\\.)?huya\\.com/([A-Za-z0-9_]+)");
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    public static String extractUrl(String text) {
        if (text == null) return null;
        Matcher m = Pattern.compile("https?://[^\\s\"'<>，。；、）】]+")
                .matcher(text);
        return m.find() ? m.group() : null;
    }

    public static String platformOf(String url) {
        if (url == null) return null;
        String u = url.toLowerCase();
        if (u.contains(".m3u8") || u.contains(".flv") || u.contains(".mp4")) return null;
        if (u.contains("douyin.com") || u.contains("amemv.com")) return "抖音";
        if (u.contains("huya.com")) return "虎牙";
        if (u.contains("douyu.com")) return "斗鱼";
        if (u.contains("bilibili.com") || u.contains("b23.tv")) return "哔哩哔哩";
        if (u.contains("kuaishou.com") || u.contains("gifshow.com")) return "快手";
        if (u.contains("yy.com")) return "YY直播";
        if (u.contains("xiaohongshu.com") || u.contains("xhslink.com")) return "小红书";
        return null;
    }

    public static boolean isRoomUrl(String url) {
        if (url == null) return false;
        if (url.contains(".hls.huya.com") || url.contains(".flv.huya.com")) return false;
        return platformOf(url) != null;
    }

    /** Blocking network call; run on a background thread. */
    public static Result resolve(String input) {
        Result r = new Result();
        try {
            String url = extractUrl(input);
            if (url == null) url = input == null ? "" : input.trim();
            if (url.length() == 0) {
                r.error = "没有链接";
                return r;
            }
            // Expand short links, keep page body for scan-based platforms.
            String[] expanded = expand(url);
            String target = expanded[0];
            String page = expanded[1];
            String platform = platformOf(target);
            if (platform == null) platform = platformOf(url);
            if (platform == null) {
                r.error = "无法识别该链接所属平台";
                return r;
            }
            r.platform = platform;
            Result out;
            if ("虎牙".equals(platform)) {
                Matcher m = HUYA_ROOM.matcher(target);
                out = m.find() ? resolveHuya(m.group(1)) : err("无法提取虎牙房间号");
                out.referer = "https://www.huya.com/";
            } else if ("抖音".equals(platform)) {
                out = resolveDouyin(target, page);
            } else if ("哔哩哔哩".equals(platform)) {
                out = resolveBilibili(target, page);
            } else if ("斗鱼".equals(platform)) {
                out = resolveDouyu(target);
            } else if ("快手".equals(platform)) {
                out = resolveKuaishou(target);
            } else if ("YY直播".equals(platform)) {
                out = resolveYY(target);
            } else {
                out = scanResult(page, "https://www.xiaohongshu.com/",
                        "小红书页面未包含直播数据");
            }
            out.platform = platform;
            return out;
        } catch (Exception e) {
            r.error = "解析失败：" + e.getMessage();
        }
        return r;
    }

    private static Result err(String msg) {
        Result r = new Result();
        r.error = msg;
        return r;
    }

    private static String regex(String pattern, String text) {
        if (text == null) return null;
        Matcher m = Pattern.compile(pattern).matcher(text);
        return m.find() ? m.group(1) : null;
    }

    static String lastExpandError = "";

    /** Expand short links. Douyin hosts go over http: old Android +
     *  Conscrypt fails hostname verification on their https certs,
     *  while iOS (IPA Flux) has modern TLS and no such issue. */
    private static String[] expand(String url) {
        lastExpandError = "";
        String current = url;
        for (int hop = 0; hop < 6; hop++) {
            if (current.contains("douyin.com") || current.contains("amemv.com")) {
                current = current.replaceFirst("^https://", "http://");
            }
            try {
                if (current.startsWith("https://")) {
                    String loc = rawHttpsLocation(current);
                    if (loc != null) {
                        current = new URL(new URL(current), loc).toString();
                        continue;
                    }
                }
                HttpURLConnection conn = open(current, null, null);
                conn.setInstanceFollowRedirects(false);
                int code = conn.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (loc == null) break;
                    current = new URL(new URL(current), loc).toString();
                    continue;
                }
                InputStream in = code >= 200 && code < 300
                        ? conn.getInputStream() : conn.getErrorStream();
                String body = "";
                if (in != null) {
                    ByteArrayOutputStream buf = new ByteArrayOutputStream();
                    byte[] chunk = new byte[16384];
                    int n;
                    while ((n = in.read(chunk)) > 0
                            && buf.size() < 512 * 1024) {
                        buf.write(chunk, 0, n);
                    }
                    in.close();
                    body = buf.toString("UTF-8");
                }
                conn.disconnect();
                lastExpandError = "HTTP " + code + " 页面" + body.length() + "字";
                return new String[]{current, body};
            } catch (Exception e) {
                lastExpandError = e.getClass().getSimpleName()
                        + ": " + e.getMessage();
                return new String[]{current, ""};
            }
        }
        return new String[]{current, ""};
    }

    /** Manual TLS request with hostname set before connect, so
     *  Conscrypt SNI/hostname verification passes on old Android. */
    private static String rawHttpsLocation(String url) {
        try {
            URL u = new URL(url);
            String host = u.getHost();
            int port = u.getPort() > 0 ? u.getPort() : 443;
            javax.net.ssl.SSLSocketFactory factory = Fetcher.tlsFactory();
            java.net.Socket socket = factory.createSocket();
            try {
                socket.getClass().getMethod("setHostname", String.class)
                        .invoke(socket, host);
            } catch (Throwable ignored) {
            }
            try {
                javax.net.ssl.SSLParameters params =
                        ((javax.net.ssl.SSLSocket) socket).getSSLParameters();
                params.setEndpointIdentificationAlgorithm(null);
                ((javax.net.ssl.SSLSocket) socket).setSSLParameters(params);
            } catch (Throwable ignored) {
            }
            socket.connect(new java.net.InetSocketAddress(host, port), 10000);
            socket.setSoTimeout(15000);
            String path = u.getPath().length() == 0 ? "/" : u.getPath();
            if (u.getQuery() != null) path += "?" + u.getQuery();
            String req = "GET " + path + " HTTP/1.1\r\nHost: " + host
                    + "\r\nUser-Agent: " + UA
                    + "\r\nAccept-Encoding: identity"
                    + "\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(req.getBytes("UTF-8"));
            socket.getOutputStream().flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) > 0 && buf.size() < 65536) {
                buf.write(chunk, 0, n);
                if (buf.toString("UTF-8").contains("\r\n\r\n")) break;
            }
            socket.close();
            String head = buf.toString("UTF-8");
            for (String line : head.split("\r\n")) {
                if (line.toLowerCase().startsWith("location:")) {
                    return line.substring(9).trim();
                }
            }
            lastExpandError = head.length() > 80
                    ? head.substring(0, 80) : head;
            return null;
        } catch (Exception e) {
            lastExpandError = e.getClass().getSimpleName()
                    + ": " + e.getMessage();
            return null;
        }
    }

    private static String rawHttpsGet(String url, String referer) {
        try {
            URL u = new URL(url);
            String host = u.getHost();
            java.net.Socket socket = Fetcher.tlsFactory().createSocket();
            try {
                socket.getClass().getMethod("setHostname", String.class)
                        .invoke(socket, host);
            } catch (Throwable ignored) {
            }
            socket.connect(new java.net.InetSocketAddress(host, 443), 6000);
            socket.setSoTimeout(10000);
            String path = u.getPath().length() == 0 ? "/" : u.getPath();
            if (u.getQuery() != null) path += "?" + u.getQuery();
            String req = "GET " + path + " HTTP/1.1\r\nHost: " + host
                    + "\r\nUser-Agent: " + UA
                    + (referer != null ? "\r\nReferer: " + referer : "")
                    + "\r\nAccept-Encoding: identity"
                    + "\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(req.getBytes("UTF-8"));
            socket.getOutputStream().flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int n;
            while ((n = in.read(chunk)) > 0 && buf.size() < 4194304) {
                buf.write(chunk, 0, n);
            }
            socket.close();
            byte[] raw = buf.toByteArray();
            int split = -1;
            for (int i = 0; i + 3 < raw.length; i++) {
                if (raw[i] == 13 && raw[i + 1] == 10
                        && raw[i + 2] == 13 && raw[i + 3] == 10) {
                    split = i;
                    break;
                }
            }
            if (split < 0) return null;
            String head = new String(raw, 0, split, "UTF-8").toLowerCase();
            int bodyStart = split + 4;
            if (head.contains("transfer-encoding: chunked")) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                int pos = bodyStart;
                while (pos < raw.length) {
                    int eol = -1;
                    for (int i = pos; i + 1 < raw.length; i++) {
                        if (raw[i] == 13 && raw[i + 1] == 10) {
                            eol = i;
                            break;
                        }
                    }
                    if (eol < 0) break;
                    String sizeLine = new String(raw, pos, eol - pos, "UTF-8")
                            .trim();
                    int semi = sizeLine.indexOf(';');
                    if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
                    int size;
                    try {
                        size = Integer.parseInt(sizeLine.trim(), 16);
                    } catch (Exception e) {
                        break;
                    }
                    if (size == 0) break;
                    int start = eol + 2;
                    out.write(raw, start,
                            Math.min(size, raw.length - start));
                    pos = start + size + 2;
                }
                return decodeBody(out.toByteArray());
            }
            return decodeBody(java.util.Arrays.copyOfRange(
                    raw, bodyStart, raw.length));
        } catch (Exception e) {
            return null;
        }
    }

    private static java.util.List<String> scanStreams(String text) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        if (text == null) return out;
        String clean = text.replace("\\/", "/").replace("\\u0026", "&")
                .replace("\\u002F", "/").replace("\\u003D", "=")
                .replace("&amp;", "&");
        Matcher m = Pattern.compile(
                "https?://[^\\s\"'<>\\\\]+(?:\\.m3u8|\\.flv|\\.mp4)[^\\s\"'<>\\\\]*")
                .matcher(clean);
        java.util.Set<String> seen = new java.util.HashSet<String>();
        java.util.List<String> flv = new java.util.ArrayList<String>();
        while (m.find()) {
            String u = m.group();
            if (!seen.add(u)) continue;
            if (u.contains(".flv")) flv.add(u);
            else out.add(u);
        }
        out.addAll(flv);
        return out;
    }

    private static Result scanResult(String page, String referer, String failMsg) {
        java.util.List<String> streams = scanStreams(page);
        if (streams.isEmpty()) return err(failMsg);
        Result r = new Result();
        r.url = streams.get(0);
        r.referer = referer;
        String title = regex("<title[^>]*>(.*?)</title>", page);
        r.title = title;
        return r;
    }

    static java.util.List<String[]> labelStreams(java.util.List<String> urls) {
        String[][] names = {{"_or4", "原画"}, {"_uhd", "蓝光"},
                {"_hd", "超清"}, {"_md", "高清"}, {"_sd", "标清"},
                {"_ld", "流畅"}};
        java.util.List<String[]> out = new java.util.ArrayList<String[]>();
        java.util.Map<String, Integer> counts =
                new java.util.HashMap<String, Integer>();
        for (String[] pair : names) {
            for (String u : urls) {
                if (!u.contains(pair[0])) continue;
                String fmt = u.contains(".m3u8") ? "M3U8"
                        : u.contains(".flv") ? "FLV" : "MP4";
                String key = pair[1] + fmt;
                Integer c = counts.get(key);
                int line = c == null ? 1 : c + 1;
                counts.put(key, line);
                out.add(new String[]{pair[1] + "·线路" + line + "·" + fmt, u});
            }
        }
        if (out.isEmpty()) {
            int i = 1;
            for (String u : urls) {
                out.add(new String[]{"线路" + (i++), u});
            }
        }
        return out;
    }

    private static Result resolveDouyin(String url, String page) throws Exception {
        if (url.contains("amemv.com") || url.contains("reflow")
                || (page != null && page.contains("douyincdn"))) {
            Result r = scanResult(page, "", "抖音页面未包含直播流");
            if (r.url != null) {
                r.streams = labelStreams(scanStreams(page));
                r.title = regex("nickname\\\\?\"\\\\?:\\\\?\"([^\"\\\\]+)", page);
                // Prefer highest quality suffix.
                for (String q : new String[]{"_or4", "_uhd", "_hd", "_md"}) {
                    for (String u : scanStreams(page)) {
                        if (u.contains(q) && u.contains(".m3u8")) {
                            r.url = u;
                            return r;
                        }
                    }
                }
                return r;
            }
        }
        String rid = regex("live\\.douyin\\.com/([A-Za-z0-9_]+)", url);
        if (rid == null) rid = regex("douyin\\.com/(?:follow/)?live/(\\d+)", url);
        if (rid == null) rid = regex("[?&]web_rid=([A-Za-z0-9_]+)", url);
        if (rid == null && page != null) {
            rid = regex("web_rid[\"\\:=]+([A-Za-z0-9_]+)", page);
            if (rid == null) rid = regex("live\\.douyin\\.com/([A-Za-z0-9_]+)", page);
            if (rid == null) {
                Result scanned = scanResult(page, "", "");
                if (scanned.url != null) return scanned;
            }
        }
        if (rid == null) return err("无法从链接获取抖音直播间ID（" + lastExpandError + "）");
        String cookie = fetchCookie("https://live.douyin.com/");
        String api = "https://live.douyin.com/webcast/room/web/enter/?aid=6383"
                + "&app_name=douyin_web&live_id=1&device_platform=web"
                + "&language=zh-CN&browser_language=zh-CN&browser_platform=Win32"
                + "&browser_name=Chrome&browser_version=120.0.0.0"
                + "&web_rid=" + rid
                + "&room_id_str=&enter_source=&is_need_double_stream=false"
                + "&cookie_enabled=true&screen_width=1920&screen_height=1080";
        JSONObject root = new JSONObject(httpGet(api,
                "https://live.douyin.com/" + rid, cookie));
        JSONObject data = root.optJSONObject("data");
        JSONArray arr = data == null ? null : data.optJSONArray("data");
        JSONObject room = arr == null || arr.length() == 0
                ? null : arr.optJSONObject(0);
        if (room == null) return err("抖音接口无房间信息（可能未开播或被反爬）");
        if (room.optInt("status") != 2) return err("直播间当前未在直播");
        JSONObject streamUrl = room.optJSONObject("stream_url");
        if (streamUrl == null) return err("未解析到抖音直播流");
        JSONObject hlsMap = streamUrl.optJSONObject("hls_pull_url_map");
        String best = null;
        if (hlsMap != null) {
            for (String k : new String[]{"FULL_HD1", "HD1", "SD1", "SD2"}) {
                String u = hlsMap.optString(k);
                if (u.length() > 0) { best = u; break; }
            }
        }
        if (best == null) best = streamUrl.optString("hls_pull_url");
        if (best == null || best.length() == 0) return err("未解析到抖音直播流");
        Result r = new Result();
        r.url = best;
        JSONObject owner = room.optJSONObject("owner");
        r.title = owner == null ? room.optString("title")
                : owner.optString("nickname");
        return r;
    }

    private static String fetchCookie(String url) {
        try {
            HttpURLConnection conn = open(url, null, null);
            conn.setInstanceFollowRedirects(false);
            conn.getResponseCode();
            StringBuilder sb = new StringBuilder();
            for (java.util.Map.Entry<String, java.util.List<String>> e
                    : conn.getHeaderFields().entrySet()) {
                if (e.getKey() != null
                        && e.getKey().equalsIgnoreCase("Set-Cookie")) {
                    for (String v : e.getValue()) {
                        if (sb.length() > 0) sb.append("; ");
                        sb.append(v.split(";")[0]);
                    }
                }
            }
            conn.disconnect();
            return sb.length() > 0 ? sb.toString() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static Result resolveBilibili(String url, String page) throws Exception {
        String rid = regex("live\\.bilibili\\.com/(\\d+)", url);
        if (rid == null) rid = regex("[?&]room_id=(\\d+)", url);
        if (rid == null) return resolveBilibiliVideo(url, page);
        JSONObject info = new JSONObject(httpGet(
                "https://api.live.bilibili.com/room/v1/Room/get_info?room_id=" + rid,
                "https://live.bilibili.com/")).optJSONObject("data");
        if (info == null) return err("B站接口返回异常");
        if (info.optInt("live_status") != 1) return err("直播间当前未在直播");
        String realId = info.optString("room_id", rid);
        String playApi = "https://api.live.bilibili.com/xlive/web-room/v2/index/"
                + "getRoomPlayInfo?room_id=" + realId
                + "&protocol=0,1&format=0,1,2&codec=0,1&qn=10000"
                + "&platform=web&ptype=8";
        String body = httpGet(playApi, "https://live.bilibili.com/");
        java.util.List<String> streams = scanStreams(body);
        // scanStreams cannot join host+base_url+extra; parse properly.
        JSONObject root = new JSONObject(body);
        JSONObject d = root.optJSONObject("data");
        JSONObject pi = d == null ? null : d.optJSONObject("playurl_info");
        JSONObject pu = pi == null ? null : pi.optJSONObject("playurl");
        JSONArray streamArr = pu == null ? null : pu.optJSONArray("stream");
        String best = null;
        if (streamArr != null) {
            for (int i = 0; i < streamArr.length() && best == null; i++) {
                JSONObject st = streamArr.optJSONObject(i);
                if (st == null || !"http_hls".equals(st.optString("protocol_name"))) continue;
                JSONArray fmts = st.optJSONArray("format");
                if (fmts == null) continue;
                for (int j = 0; j < fmts.length() && best == null; j++) {
                    JSONArray codecs = fmts.optJSONObject(j) == null ? null
                            : fmts.optJSONObject(j).optJSONArray("codec");
                    if (codecs == null) continue;
                    for (int k = 0; k < codecs.length() && best == null; k++) {
                        JSONObject codec = codecs.optJSONObject(k);
                        JSONArray infos = codec == null ? null
                                : codec.optJSONArray("url_info");
                        if (infos == null || infos.length() == 0) continue;
                        JSONObject ui = infos.optJSONObject(0);
                        best = ui.optString("host") + codec.optString("base_url")
                                + ui.optString("extra");
                    }
                }
            }
        }
        if (best == null && !streams.isEmpty()) best = streams.get(0);
        if (best == null) return err("未从B站接口解析到直播流");
        Result r = new Result();
        r.url = best;
        r.title = info.optString("title");
        r.cover = info.optString("cover");
        if (r.cover.length() == 0) r.cover = info.optString("user_cover");
        if (r.cover.length() == 0) r.cover = info.optString("keyframe");
        r.referer = "https://live.bilibili.com/";
        return r;
    }

    private static Result resolveBilibiliVideo(String url, String expandedPage) throws Exception {
        String bvid = regex("(BV[0-9A-Za-z]{10})", url);
        String avid = regex("(?:video/av|/av)(\\d+)", url);
        String page = expandedPage;
        if (bvid == null && avid == null) {
            if (page == null) page = httpGet(url, "https://www.bilibili.com/");
            if (page != null) {
                bvid = regex("(BV[0-9A-Za-z]{10})", page);
                java.util.List<String> found = scanStreams(page);
                if (!found.isEmpty()) {
                    Result r = new Result();
                    r.url = found.get(0);
                    r.referer = "https://www.bilibili.com/";
                    r.streams = labelStreams(found);
                    return r;
                }
            }
        }
        if (bvid == null && avid == null) {
            return err("无法从链接提取B站视频ID（" + lastExpandError + "）");
        }
        String idParam = bvid != null ? "bvid=" + bvid : "aid=" + avid;
        JSONObject view = new JSONObject(httpGet(
                "https://api.bilibili.com/x/web-interface/view?" + idParam,
                "https://www.bilibili.com/"));
        JSONObject data = view.optJSONObject("data");
        if (data == null) {
            return err("B站视频接口异常：" + view.optString("message"));
        }
        long cid = data.optLong("cid");
        String play = httpGet("https://api.bilibili.com/x/player/playurl?"
                + idParam + "&cid=" + cid + "&qn=64&fnval=1",
                "https://www.bilibili.com/");
        JSONObject playRoot = new JSONObject(play);
        JSONObject playData = playRoot.optJSONObject("data");
        JSONArray durl = playData == null ? null : playData.optJSONArray("durl");
        if (durl == null || durl.length() == 0) {
            return err("未解析到B站视频流：" + playRoot.optString("message"));
        }
        Result r = new Result();
        r.url = durl.optJSONObject(0).optString("url")
                .replaceFirst("^https://", "http://");
        r.title = data.optString("title");
        r.referer = "https://www.bilibili.com/";
        java.util.List<String> all = new java.util.ArrayList<String>();
        JSONArray backup = durl.optJSONObject(0).optJSONArray("backup_url");
        if (backup != null) {
            for (int i = 0; i < backup.length(); i++) {
                all.add(backup.optString(i).replaceFirst("^https://", "http://"));
            }
        }
        all.add(r.url);
        r.url = all.get(0);
        r.streams = labelStreams(all);
        return r;
    }

    private static String md5(String s) throws Exception {
        java.security.MessageDigest md =
                java.security.MessageDigest.getInstance("MD5");
        byte[] digest = md.digest(s.getBytes("UTF-8"));
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private static Result resolveDouyu(String url) throws Exception {
        String rid = regex("douyu\\.com/(\\d+)", url);
        if (rid == null) return err("无法从链接提取斗鱼直播间ID");
        String did = md5(String.valueOf(System.currentTimeMillis() / 1000.0));
        JSONObject enc = new JSONObject(httpGet(
                "https://www.douyu.com/wgapi/livenc/liveweb/websec/"
                        + "getEncryption?did=" + did,
                "https://www.douyu.com/")).optJSONObject("data");
        if (enc == null) return err("斗鱼加密参数获取失败（可能被风控）");
        String key = enc.optString("key");
        String sign = enc.optString("rand_str");
        int encTime = enc.optInt("enc_time");
        for (int i = 0; i < encTime; i++) sign = md5(sign + key);
        long tt = System.currentTimeMillis() / 1000;
        String auth = md5(sign + key + rid + tt);
        String body = "v=22032022&did=" + did + "&tt=" + tt + "&sign=" + auth
                + "&cdn=&ver=Douyu_new&rate=-1&hevc=1&fa=0&ive=0";
        String resp = httpPost("https://www.douyu.com/lapi/live/getH5PlayV1/" + rid,
                body, "https://www.douyu.com/" + rid);
        JSONObject d = new JSONObject(resp).optJSONObject("data");
        if (d == null) return err("斗鱼接口返回异常（未开播或被风控）");
        String best = d.optString("hls_url");
        if (best.length() == 0) {
            String flv = d.optString("rtmp_url") + "/" + d.optString("rtmp_live");
            if (flv.contains(".flv")) best = flv.replace(".flv", ".m3u8");
        }
        if (best.length() == 0) {
            java.util.List<String> streams = scanStreams(resp);
            if (!streams.isEmpty()) best = streams.get(0);
        }
        if (best.length() == 0) return err("斗鱼未解析到直播流");
        Result r = new Result();
        r.url = best;
        r.referer = "https://www.douyu.com/";
        return r;
    }

    private static Result resolveKuaishou(String url) throws Exception {
        String rid = regex("live\\.kuaishou\\.com/u/([A-Za-z0-9_-]+)", url);
        if (rid == null) rid = regex("[?&]principalId=([A-Za-z0-9_-]+)", url);
        if (rid == null) return err("无法从链接提取快手直播间ID");
        String cookie = fetchCookie("https://live.kuaishou.com/");
        String api = "https://live.kuaishou.com/live_api/liveroom/livedetail"
                + "?principalId=" + rid;
        String resp = httpGet(api, "https://live.kuaishou.com/u/" + rid, cookie);
        JSONObject root = new JSONObject(resp);
        JSONObject data = root.optJSONObject("data");
        String best = null;
        String title = null;
        if (data != null) {
            JSONObject author = data.optJSONObject("author");
            if (author != null) title = author.optString("name");
            JSONObject liveStream = data.optJSONObject("liveStream");
            JSONArray playUrls = liveStream == null ? null
                    : liveStream.optJSONArray("playUrls");
            if (playUrls != null) {
                for (int i = 0; i < playUrls.length() && best == null; i++) {
                    JSONObject play = playUrls.optJSONObject(i);
                    if (play == null) continue;
                    best = play.optString("hlsUrl");
                    if (best.length() == 0) best = play.optString("hls_url");
                    if (best.length() == 0) best = null;
                }
            }
        }
        if (best == null) {
            java.util.List<String> streams = scanStreams(resp);
            if (!streams.isEmpty()) best = streams.get(0);
        }
        if (best == null) return err("快手未解析到直播流（未开播或需要登录）");
        Result r = new Result();
        r.url = best;
        r.title = title;
        r.referer = "https://live.kuaishou.com/";
        return r;
    }

    private static Result resolveYY(String url) throws Exception {
        String sid = regex("yy\\.com/(\\d+)", url);
        if (sid == null) sid = regex("[?&]sid=(\\d+)", url);
        String ssid = regex("[?&]ssid=(\\d+)", url);
        if (ssid == null) ssid = sid;
        if (sid == null) return err("无法从链接提取YY直播间ID");
        JSONObject payload = new JSONObject();
        payload.put("sid", Long.parseLong(sid));
        payload.put("ssid", Long.parseLong(ssid));
        payload.put("uid", 0);
        payload.put("appid", 0);
        payload.put("seq", System.currentTimeMillis());
        payload.put("client_type", 108);
        payload.put("client_ver", "5.14.13");
        payload.put("stream_sys", 1);
        payload.put("channel", Long.parseLong(sid));
        payload.put("code", 2);
        payload.put("rate", 0);
        String resp = httpPostJson(
                "https://stream-manager.yy.com/v3/channel/streams",
                payload.toString(), "https://www.yy.com/");
        java.util.List<String> streams = scanStreams(resp);
        if (streams.isEmpty()) return err("YY解析失败（直播间未开始或已结束）");
        Result r = new Result();
        r.url = streams.get(0);
        r.referer = "https://www.yy.com/";
        return r;
    }

    private static String httpPost(String url, String body, String referer)
            throws Exception {
        HttpURLConnection conn = open(url, referer, null);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type",
                "application/x-www-form-urlencoded");
        conn.setDoOutput(true);
        conn.getOutputStream().write(body.getBytes("UTF-8"));
        return readBody(conn);
    }

    private static String httpPostJson(String url, String body, String referer)
            throws Exception {
        HttpURLConnection conn = open(url, referer, null);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        conn.getOutputStream().write(body.getBytes("UTF-8"));
        return readBody(conn);
    }

    private static String readBody(HttpURLConnection conn) throws Exception {
        try {
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            if (in == null) return "";
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            in.close();
            return buf.toString("UTF-8");
        } finally {
            conn.disconnect();
        }
    }

    private static Result resolveHuya(String roomId) throws Exception {
        Result r = new Result();
        String api = "http://mp.huya.com/cache.php?m=Live&do=profileRoom&roomid="
                + roomId;
        JSONObject root = new JSONObject(httpGet(api, "https://m.huya.com/"));
        if (root.optInt("status") != 200) {
            r.error = root.optString("message", "主播不存在");
            return r;
        }
        JSONObject data = root.optJSONObject("data");
        if (data == null) {
            r.error = "房间数据为空";
            return r;
        }
        if (!"ON".equals(data.optString("liveStatus"))) {
            r.error = "主播未开播";
            return r;
        }
        JSONObject profile = data.optJSONObject("profileInfo");
        if (profile != null) r.title = profile.optString("nick");
        JSONObject stream = data.optJSONObject("stream");
        JSONArray lines = stream == null ? null
                : stream.optJSONArray("baseSteamInfoList");
        if (lines == null || lines.length() == 0) {
            r.error = "没有可用线路";
            return r;
        }
        // Prefer hs/tx lines, they are the most permissive.
        JSONObject best = null;
        String[] pref = {"HS", "TX", "AL", "BD", "HW"};
        for (String p : pref) {
            for (int i = 0; i < lines.length(); i++) {
                JSONObject item = lines.optJSONObject(i);
                if (item != null && p.equals(item.optString("sCdnType"))) {
                    best = item;
                    break;
                }
            }
            if (best != null) break;
        }
        if (best == null) best = lines.optJSONObject(0);
        String hlsUrl = best.optString("sHlsUrl");
        String streamName = best.optString("sStreamName");
        String anti = best.optString("sHlsAntiCode");
        if (hlsUrl.length() == 0 || streamName.length() == 0) {
            r.error = "线路数据不完整";
            return r;
        }
        JSONObject profileInfo = data.optJSONObject("profileInfo");
        r.ayyuid = profileInfo == null ? best.optLong("lPresenterUid")
                : profileInfo.optLong("yyid");
        r.topSid = best.optLong("lChannelId");
        r.subSid = best.optLong("lSubChannelId");
        r.url = hlsUrl + "/" + streamName + ".m3u8"
                + (anti.length() > 0 ? "?" + anti : "");
        r.url = HuyaSigner.resign(r.url);
        return r;
    }

    private static String httpGet(String url, String referer, String cookie)
            throws Exception {
        if (url.startsWith("https://")) {
            String body = rawHttpsGet(url, referer);
            if (body != null) return body;
        }
        HttpURLConnection conn = open(url, referer, cookie);
        try {
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            if (in == null) return "";
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            in.close();
            return decodeBody(buf.toByteArray());
        } finally {
            conn.disconnect();
        }
    }

    private static String decodeBody(byte[] bytes) throws Exception {
        if (bytes.length > 2 && (bytes[0] & 0xff) == 0x1f
                && (bytes[1] & 0xff) == 0x8b) {
            java.util.zip.GZIPInputStream gz = new java.util.zip.GZIPInputStream(
                    new java.io.ByteArrayInputStream(bytes));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int n;
            while ((n = gz.read(chunk)) > 0) out.write(chunk, 0, n);
            return out.toString("UTF-8");
        }
        return new String(bytes, "UTF-8");
    }

    private static String httpGet(String url, String referer) throws Exception {
        return httpGet(url, referer, null);
    }

    private static HttpURLConnection open(String url, String referer, String cookie)
            throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        Fetcher.applyTls(conn);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(15000);
        conn.setRequestProperty("User-Agent", UA);
        conn.setRequestProperty("Accept-Encoding", "identity");
        conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
        if (referer != null) conn.setRequestProperty("Referer", referer);
        if (cookie != null) conn.setRequestProperty("Cookie", cookie);
        return conn;
    }
}
