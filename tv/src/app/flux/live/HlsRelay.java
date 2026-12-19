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
    private final java.util.concurrent.Semaphore connSlots =
            new java.util.concurrent.Semaphore(64);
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
                        if (!connSlots.tryAcquire()) {
                            try { socket.close(); } catch (Exception ignored) {}
                            continue;
                        }
                        Thread worker = new Thread(new Runnable() {
                            public void run() {
                                try { handle(socket); }
                                finally { connSlots.release(); }
                            }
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

    private void fetchAndServe(String upstream, final OutputStream out) throws IOException {
        IOException lastError = null;
        final boolean[] wrote = new boolean[1];
        OutputStream counting = new java.io.FilterOutputStream(out) {
            public void write(int b) throws IOException { wrote[0] = true; out.write(b); }
            public void write(byte[] b, int off, int len) throws IOException {
                wrote[0] = true; out.write(b, off, len);
            }
        };
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                if (fetchOnce(upstream, counting)) return;
            } catch (IOException e) {
                lastError = e;
                if (wrote[0]) throw e;
            }
            try { Thread.sleep(500); } catch (Exception ignored) {}
        }
        if (lastError != null) throw lastError;
        writeResponse(out, 502, "text/plain", "upstream error".getBytes("UTF-8"));
    }

    private boolean fetchOnce(String upstream, OutputStream out) throws IOException {
        if (upstream.toLowerCase().startsWith("https://")) {
            return fetchOnceTls(upstream, out);
        }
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

    /** https 上游走手写 TLS（老电视系统 TLS 验主机名/证书链会失败） */
    private boolean fetchOnceTls(String upstream, OutputStream out) throws IOException {
        return fetchOnceTls(upstream, out, 0);
    }

    private boolean fetchOnceTls(String upstream, OutputStream out, int depth)
            throws IOException {
        try {
            URL url = new URL(upstream);
            String host = url.getHost();
            int port = url.getPort() > 0 ? url.getPort() : 443;
            String path = url.getPath().length() == 0 ? "/" : url.getPath();
            if (url.getQuery() != null) path += "?" + url.getQuery();
            String req = "GET " + path + " HTTP/1.1\r\nHost: " + host
                    + "\r\nUser-Agent: " + userAgent
                    + (referer.length() > 0 ? "\r\nReferer: " + referer : "")
                    + "\r\nAccept-Encoding: identity"
                    + "\r\nConnection: close\r\n\r\n";
            byte[] raw = TlsHttp.request(host, port, req.getBytes("UTF-8"),
                    32 * 1024 * 1024);
            int split = -1;
            for (int i = 0; i + 3 < raw.length; i++) {
                if (raw[i] == 13 && raw[i + 1] == 10
                        && raw[i + 2] == 13 && raw[i + 3] == 10) { split = i; break; }
            }
            if (split < 0) return false;
            String head = new String(raw, 0, split, "UTF-8");
            String headLower = head.toLowerCase();
            if (headLower.startsWith("http/1.1 3")
                    || headLower.startsWith("http/1.0 3")) {
                if (depth >= 3) return false;
                String loc = null;
                for (String line : head.split("\\r\\n")) {
                    if (line.toLowerCase().startsWith("location:")) {
                        loc = line.substring(9).trim();
                    }
                }
                if (loc == null) return false;
                return fetchOnceTls(resolve(upstream, loc), out, depth + 1);
            }
            if (!headLower.startsWith("http/1.1 2")
                    && !headLower.startsWith("http/1.0 2")) return false;
            byte[] body = java.util.Arrays.copyOfRange(raw, split + 4, raw.length);
            if (headLower.contains("transfer-encoding: chunked")) {
                body = dechunk(body);
            }
            boolean playlist = upstream.toLowerCase().contains(".m3u8")
                    || headLower.contains("mpegurl");
            if (playlist) {
                String text = new String(body, "UTF-8");
                String rewritten = rewritePlaylist(text, upstream);
                writeResponse(out, 200, "application/vnd.apple.mpegurl",
                        rewritten.getBytes("UTF-8"));
            } else {
                writeResponse(out, 200, "video/mp2t", body);
            }
            return true;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(String.valueOf(e.getMessage()));
        }
    }

    private static byte[] dechunk(byte[] raw) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int pos = 0;
        while (pos < raw.length) {
            int eol = -1;
            for (int i = pos; i + 1 < raw.length; i++) {
                if (raw[i] == 13 && raw[i + 1] == 10) { eol = i; break; }
            }
            if (eol < 0) break;
            String sizeLine = new String(raw, pos, eol - pos).trim();
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
            int size;
            try { size = Integer.parseInt(sizeLine.trim(), 16); }
            catch (Exception e) { break; }
            if (size == 0) break;
            int start = eol + 2;
            out.write(raw, start, Math.min(size, raw.length - start));
            pos = start + size + 2;
        }
        return out.toByteArray();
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
