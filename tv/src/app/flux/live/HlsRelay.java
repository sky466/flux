package app.flux.live;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.HashMap;
import java.util.Map;

import javax.net.ssl.HttpsURLConnection;

/**
 * Local HLS relay: the app downloads playlist + segments itself with
 * HttpURLConnection and re-serves them on 127.0.0.1 for the player.
 * Bypasses old ijkplayer/FFmpeg HTTP quirks against some CDNs (Douyin).
 */
public class HlsRelay {
    public static final int PORT = 8422;
    private static final String UA =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) "
                    + "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 "
                    + "Mobile/15E148 Safari/604.1";

    private ServerSocket serverSocket;
    private volatile boolean running;
    private volatile String referer = "";
    private volatile String userAgent = UA;

    public synchronized boolean start() {
        if (running) return true;
        try {
            serverSocket = new ServerSocket(PORT, 50,
                    InetAddress.getByName("127.0.0.1"));
        } catch (Throwable e) {
            return false;
        }
        running = true;
        Thread t = new Thread(new Runnable() {
            public void run() {
                while (running) {
                    try {
                        final Socket socket = serverSocket.accept();
                        Thread worker = new Thread(new Runnable() {
                            public void run() { handle(socket); }
                        });
                        worker.setDaemon(true);
                        worker.start();
                    } catch (IOException e) {
                        if (running) {
                            try { Thread.sleep(200); } catch (Exception ignored) {}
                        }
                    }
                }
            }
        });
        t.setDaemon(true);
        t.start();
        return true;
    }

    public synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (Exception ignored) {}
            serverSocket = null;
        }
    }

    public void setReferer(String referer) {
        this.referer = referer == null ? "" : referer;
    }

    public void setUserAgent(String ua) {
        this.userAgent = ua == null || ua.length() == 0 ? UA : ua;
    }

    public String relayUrl(String upstream) {
        try {
            return "http://127.0.0.1:" + PORT + "/relay?url="
                    + URLEncoder.encode(upstream, "UTF-8");
        } catch (Exception e) {
            return upstream;
        }
    }

    private void handle(Socket socket) {
        try {
            socket.setSoTimeout(30000);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), "UTF-8"));
            String requestLine = reader.readLine();
            if (requestLine == null) return;
            String line;
            while ((line = reader.readLine()) != null && line.length() > 0) {
                // drain headers
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            Map<String, String> query = parseQuery(parts[1]);
            String upstream = query.get("url");
            OutputStream out = socket.getOutputStream();
            if (upstream == null || upstream.length() == 0) {
                writeResponse(out, 400, "text/plain", "missing url".getBytes("UTF-8"));
                return;
            }
            fetchAndServe(upstream, out);
            out.flush();
        } catch (Exception ignored) {
        } finally {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private void fetchAndServe(String upstream, OutputStream out) throws IOException {
        IOException lastError = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                if (fetchOnce(upstream, out)) return;
            } catch (IOException e) {
                lastError = e;
            }
            try { Thread.sleep(500); } catch (Exception ignored) {}
        }
        if (lastError != null) throw lastError;
        writeResponse(out, 502, "text/plain", "upstream error".getBytes("UTF-8"));
    }

    private boolean fetchOnce(String upstream, OutputStream out) throws IOException {
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            URL url = new URL(upstream);
            conn = (HttpURLConnection) url.openConnection();
            if (conn instanceof HttpsURLConnection) {
                Fetcher.applyTls(conn);
            }
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(20000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", userAgent);
            if (referer.length() > 0) conn.setRequestProperty("Referer", referer);
            int code = conn.getResponseCode();
            String type = conn.getContentType();
            if (code < 200 || code >= 300) {
                return false;
            }
            in = conn.getInputStream();
            boolean playlist = upstream.toLowerCase().contains(".m3u8")
                    || (type != null && type.contains("mpegurl"));
            if (playlist) {
                String text = readAllText(in);
                String finalUrl = conn.getURL().toString();
                String rewritten = rewritePlaylist(text, finalUrl);
                writeResponse(out, 200, "application/vnd.apple.mpegurl",
                        rewritten.getBytes("UTF-8"));
            } else {
                String head = "HTTP/1.1 200 OK\r\n"
                        + "Content-Type: " + (type != null ? type : "video/mp2t") + "\r\n"
                        + "Transfer-Encoding: chunked\r\n"
                        + "Cache-Control: no-store\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(head.getBytes("UTF-8"));
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write((Integer.toHexString(n) + "\r\n").getBytes("UTF-8"));
                    out.write(buf, 0, n);
                    out.write("\r\n".getBytes("UTF-8"));
                    out.flush();
                }
                out.write("0\r\n\r\n".getBytes("UTF-8"));
            }
            return true;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
            if (conn != null) conn.disconnect();
        }
    }

    public String rewritePlaylist(String text, String baseUrl) {
        StringBuilder sb = new StringBuilder();
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.length() == 0) {
                sb.append('\n');
            } else if (line.startsWith("#")) {
                sb.append(rewriteUriAttribute(line, baseUrl)).append('\n');
            } else {
                sb.append(relayUrl(resolve(baseUrl, line))).append('\n');
            }
        }
        return sb.toString();
    }

    private String rewriteUriAttribute(String line, String baseUrl) {
        int idx = line.indexOf("URI=\"");
        if (idx < 0) return line;
        int start = idx + 5;
        int end = line.indexOf('"', start);
        if (end < 0) return line;
        String uri = line.substring(start, end);
        return line.substring(0, start) + relayUrl(resolve(baseUrl, uri))
                + line.substring(end);
    }

    private String resolve(String baseUrl, String ref) {
        try {
            return new URL(new URL(baseUrl), ref).toString();
        } catch (Exception e) {
            return ref;
        }
    }

    private Map<String, String> parseQuery(String path) {
        Map<String, String> map = new HashMap<String, String>();
        int q = path.indexOf('?');
        if (q < 0) return map;
        for (String pair : path.substring(q + 1).split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) continue;
            try {
                map.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                        URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
            } catch (Exception ignored) {
            }
        }
        return map;
    }

    private String readAllText(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
            if (bos.size() > 4 * 1024 * 1024) break;
        }
        return bos.toString("UTF-8");
    }

    private byte[] readAllBytes(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
            if (bos.size() > limit) break;
        }
        return bos.toByteArray();
    }

    private void writeResponse(OutputStream out, int code, String type, byte[] body)
            throws IOException {
        String head = "HTTP/1.1 " + code + " OK\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes("UTF-8"));
        out.write(body);
    }
}
