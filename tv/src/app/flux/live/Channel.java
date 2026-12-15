package app.flux.live;

public class Channel {
    public String name;
    public String url;
    public String group;
    public String referer;
    public String userAgent;
    public boolean favorite;
    public boolean dead;
    public long lastPlayed;
    public long position;
    public String cover;

    public Channel(String name, String url) {
        this.name = name == null ? "" : name.trim();
        this.url = url == null ? "" : url.trim();
        this.group = "";
        this.referer = "";
        this.userAgent = "";
        this.cover = "";
    }

    public String serialize() {
        return esc(name) + "\t" + esc(url) + "\t" + esc(group) + "\t"
                + esc(referer) + "\t" + esc(userAgent)
                + "\t" + (favorite ? "1" : "0")
                + "\t" + (dead ? "1" : "0")
                + "\t" + lastPlayed + "\t" + position + "\t" + esc(cover);
    }

    public static Channel deserialize(String line) {
        String[] p = line.split("\t", -1);
        if (p.length < 2) return null;
        Channel c = new Channel(unesc(p[0]), unesc(p[1]));
        if (p.length > 2) c.group = unesc(p[2]);
        if (p.length > 3) c.referer = unesc(p[3]);
        if (p.length > 4) c.userAgent = unesc(p[4]);
        if (p.length > 5) c.favorite = "1".equals(p[5]);
        if (p.length > 6) c.dead = "1".equals(p[6]);
        if (p.length > 7) {
            try { c.lastPlayed = Long.parseLong(p[7]); } catch (Exception ignored) {}
        }
        if (p.length > 8) {
            try { c.position = Long.parseLong(p[8]); } catch (Exception ignored) {}
        }
        if (p.length > 9) c.cover = unesc(p[9]);
        if (c.url.length() == 0) return null;
        if (c.name.length() == 0) c.name = c.url;
        return c;
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\t", "\\t")
                .replace("\n", "\\n").replace("\r", "\\r");
    }

    private static String unesc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                if (n == 't') sb.append('\t');
                else if (n == 'n') sb.append('\n');
                else if (n == 'r') sb.append('\r');
                else sb.append(n);
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }
}
