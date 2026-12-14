package app.flux.live;

import android.util.Base64;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;

/**
 * Re-signs Huya anti-code (wsSecret) the same way dart_simple_live does:
 * secretPrefix from fm, MD5(seqId|ctype|t), MD5(prefix_calcUid_stream_hash_wsTime).
 * Pasted Huya links expire in minutes; re-signing before play keeps them alive.
 */
public class HuyaSigner {
    private static volatile long timeOffsetMs;

    /** Sync with server clock; old TV clocks drift and break signatures. */
    public static void syncTime() {
        try {
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection)
                    new java.net.URL("http://mp.huya.com/").openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setInstanceFollowRedirects(false);
            long before = System.currentTimeMillis();
            conn.getResponseCode();
            long serverDate = conn.getDate();
            long after = System.currentTimeMillis();
            conn.disconnect();
            if (serverDate > 0) {
                timeOffsetMs = serverDate - (before + after) / 2;
            }
        } catch (Exception ignored) {
        }
    }

    private static long nowMs() {
        return System.currentTimeMillis() + timeOffsetMs;
    }
    public static final String[] HOSTS = {"hs", "tx", "al"};

    public static boolean isHuya(String url) {
        return url != null && url.contains(".huya.com/");
    }

    public static String hostOf(String url) {
        try {
            String h = new java.net.URL(url).getHost();
            int dot = h.indexOf('.');
            return dot > 0 ? h.substring(0, dot) : h;
        } catch (Exception e) {
            return "";
        }
    }

    public static String withHost(String url, String host) {
        return url.replaceFirst("://[a-z]+\\.hls\\.huya\\.com",
                "://" + host + ".hls.huya.com")
                .replaceFirst("://[a-z]+\\.flv\\.huya\\.com",
                        "://" + host + ".flv.huya.com");
    }

    public static String resign(String url) {
        try {
            int q = url.indexOf('?');
            if (q < 0) return url;
            String base = url.substring(0, q);
            Map<String, String> params = new HashMap<String, String>();
            for (String pair : url.substring(q + 1).split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    params.put(pair.substring(0, eq),
                            URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                }
            }
            String fm = params.get("fm");
            if (fm == null || fm.length() == 0) return url;
            String file = base.substring(base.lastIndexOf('/') + 1);
            int dot = file.lastIndexOf('.');
            String stream = dot > 0 ? file.substring(0, dot) : file;
            long uid = parseUid(stream);
            if (uid <= 0) return url;
            String ctype = params.containsKey("ctype") ? params.get("ctype") : "huya_live";
            String fs = params.containsKey("fs") ? params.get("fs") : "bgct";
            int platform = 0;
            try {
                platform = Integer.parseInt(params.get("t"));
            } catch (Exception ignored) {
            }
            String prefix = new String(Base64.decode(fm, Base64.DEFAULT), "UTF-8")
                    .split("_")[0];
            long seqId = uid + nowMs();
            String secretHash = md5(seqId + "|" + ctype + "|" + platform);
            long calcUid = rotl64(uid);
            String wsTime = Long.toHexString(nowMs() / 1000 + 3600);
            String wsSecret = md5(prefix + "_" + calcUid + "_" + stream + "_"
                    + secretHash + "_" + wsTime);
            StringBuilder sb = new StringBuilder(base).append('?');
            sb.append("wsSecret=").append(wsSecret);
            sb.append("&wsTime=").append(wsTime);
            sb.append("&seqid=").append(seqId);
            sb.append("&ctype=").append(ctype);
            sb.append("&ver=1");
            sb.append("&fs=").append(fs);
            sb.append("&fm=").append(URLEncoder.encode(fm, "UTF-8"));
            sb.append("&t=").append(platform);
            sb.append("&u=").append(calcUid);
            return sb.toString();
        } catch (Exception e) {
            return url;
        }
    }

    private static long parseUid(String stream) {
        // stream like 0-0-0-3684952466-10057-A-0-1, uid is the long numeric part
        long best = 0;
        for (String part : stream.split("-")) {
            try {
                long v = Long.parseLong(part);
                if (v > best) best = v;
            } catch (Exception ignored) {
            }
        }
        return best;
    }

    private static long rotl64(long t) {
        long low = t & 0xFFFFFFFFL;
        long rotated = ((low << 8) | (low >> 24)) & 0xFFFFFFFFL;
        return (t & ~0xFFFFFFFFL) | rotated;
    }

    private static String md5(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] digest = md.digest(s.getBytes("UTF-8"));
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }
}
