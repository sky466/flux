package app.flux.live;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parses M3U playlists, TVBox-style "name,url" txt lists and bare URL lists. Pure Java. */
public class M3uParser {
    private static final Pattern ATTR = Pattern.compile("([\\w-]+)=\"([^\"]*)\"");

    public static boolean looksLikePlaylist(String content) {
        if (content == null) return false;
        String head = content.length() > 65536 ? content.substring(0, 65536) : content;
        // A single HLS stream manifest (its segments also use #EXTINF, so check this first)
        if (head.contains("#EXT-X-TARGETDURATION") || head.contains("#EXT-X-STREAM-INF")
                || head.contains("#EXT-X-MEDIA-SEQUENCE")) return false;
        if (head.contains("#EXTINF")) return true;
        // txt style: several name,url lines
        int urlLines = 0;
        String[] lines = head.split("\n");
        for (int i = 0; i < lines.length && i < 50; i++) {
            if (lines[i].contains("http://") || lines[i].contains("https://")
                    || lines[i].contains("rtmp://")) urlLines++;
        }
        return urlLines >= 2;
    }

    public static List<Channel> parse(String content) {
        List<Channel> out = new ArrayList<Channel>();
        if (content == null) return out;
        String[] lines = content.split("\r\n|\r|\n");
        String pendingName = null;
        String pendingGroup = "";
        String pendingReferer = "";
        String pendingUa = "";
        for (String raw : lines) {
            String line = raw.trim();
            if (line.length() == 0) continue;
            if (line.startsWith("#EXTINF")) {
                pendingName = "";
                pendingGroup = "";
                pendingReferer = "";
                pendingUa = "";
                Matcher m = ATTR.matcher(line);
                while (m.find()) {
                    String k = m.group(1).toLowerCase();
                    String v = m.group(2);
                    if (k.equals("tvg-name") && pendingName.length() == 0) pendingName = v;
                    else if (k.equals("group-title")) pendingGroup = v;
                }
                int comma = line.lastIndexOf(',');
                if (comma >= 0 && comma + 1 < line.length()) {
                    String n = line.substring(comma + 1).trim();
                    if (n.length() > 0) pendingName = n;
                }
            } else if (line.startsWith("#EXTVLCOPT:")) {
                String opt = line.substring("#EXTVLCOPT:".length()).trim();
                if (opt.startsWith("http-referrer=")) pendingReferer = opt.substring(14).trim();
                else if (opt.startsWith("http-user-agent=")) pendingUa = opt.substring(16).trim();
            } else if (line.startsWith("#")) {
                continue;
            } else if (isUrl(line)) {
                Channel c = new Channel(pendingName, line);
                c.group = pendingGroup;
                c.referer = pendingReferer;
                c.userAgent = pendingUa;
                if (c.name.length() == 0) c.name = nameFromUrl(line, out.size() + 1);
                out.add(c);
                pendingName = null;
                pendingGroup = "";
                pendingReferer = "";
                pendingUa = "";
            } else {
                // TVBox txt format: name,url  (url may contain commas in query)
                int idx = indexOfUrl(line);
                if (idx > 0) {
                    String name = line.substring(0, idx).replaceAll("[,|#\\s]+$", "").trim();
                    String url = line.substring(idx).trim();
                    // strip trailing #genre# style markers
                    if (url.contains("#genre#")) continue;
                    Channel c = new Channel(name, url);
                    if (c.name.length() == 0) c.name = nameFromUrl(url, out.size() + 1);
                    out.add(c);
                }
            }
        }
        return out;
    }

    public static boolean isUrl(String s) {
        if (s == null) return false;
        String l = s.toLowerCase();
        return l.startsWith("http://") || l.startsWith("https://")
                || l.startsWith("rtmp://") || l.startsWith("rtsp://")
                || l.startsWith("udp://") || l.startsWith("rtp://");
    }

    private static int indexOfUrl(String line) {
        String[] schemes = {"http://", "https://", "rtmp://", "rtsp://"};
        int best = -1;
        for (String sc : schemes) {
            int i = line.toLowerCase().indexOf(sc);
            if (i > 0 && (best < 0 || i < best)) best = i;
        }
        return best;
    }

    public static String nameFromUrl(String url, int index) {
        try {
            String u = url;
            int q = u.indexOf('?');
            if (q > 0) u = u.substring(0, q);
            int slash = u.lastIndexOf('/');
            String tail = slash >= 0 ? u.substring(slash + 1) : u;
            if (tail.length() > 0 && tail.length() <= 40) return tail;
        } catch (Exception ignored) {
        }
        return "频道 " + index;
    }
}
