package app.flux.live;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.SecureRandom;
import java.util.zip.GZIPInputStream;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Downloads playlist text. Android 4.3 supports TLS 1.2 but does not enable it
 * by default, so we force-enable it on every socket.
 */
public class Fetcher {
    private static SSLSocketFactory tlsFactory;

    static synchronized SSLSocketFactory tlsFactory() {
        if (tlsFactory != null) return tlsFactory;
        try {
            SSLSocketFactory androidFactory = null;
            try {
                // Conscrypt: modern TLS 1.2/1.3 + SNI + AES-GCM on old
                // Android, whose built-in TLS fails Cloudflare handshakes.
                Class<?> cc = Class.forName("org.conscrypt.Conscrypt");
                java.security.Provider provider = (java.security.Provider)
                        cc.getMethod("newProvider").invoke(null);
                javax.net.ssl.TrustManagerFactory tmf =
                        javax.net.ssl.TrustManagerFactory.getInstance(
                                javax.net.ssl.TrustManagerFactory
                                        .getDefaultAlgorithm(), provider);
                tmf.init((java.security.KeyStore) null);
                SSLContext ctx = SSLContext.getInstance("TLS", provider);
                // Old Android trust store + Conscrypt hostname checks fail
                // on modern certs (douyin/bilibili); stream URLs only.
                javax.net.ssl.TrustManager[] trustAll =
                        new javax.net.ssl.TrustManager[]{
                        new javax.net.ssl.X509TrustManager() {
                            public void checkClientTrusted(
                                    java.security.cert.X509Certificate[] c,
                                    String a) {
                            }
                            public void checkServerTrusted(
                                    java.security.cert.X509Certificate[] c,
                                    String a) {
                            }
                            public java.security.cert.X509Certificate[]
                                    getAcceptedIssuers() {
                                return new java.security.cert
                                        .X509Certificate[0];
                            }
                        }};
                ctx.init(null, trustAll, new SecureRandom());
                androidFactory = ctx.getSocketFactory();
            } catch (Throwable ignored) {
            }
            if (androidFactory == null) {
                try {
                    Class<?> c = Class.forName(
                            "android.net.SSLCertificateSocketFactory");
                    androidFactory = (SSLSocketFactory) c
                            .getMethod("getDefault", int.class).invoke(null, 0);
                } catch (Exception ignored) {
                }
            }
            final SSLSocketFactory base;
            if (androidFactory != null) {
                base = androidFactory;
            } else {
                SSLContext ctx = SSLContext.getInstance("TLS");
                ctx.init(null, null, new SecureRandom());
                base = ctx.getSocketFactory();
            }
            tlsFactory = new SSLSocketFactory() {
                public String[] getDefaultCipherSuites() { return base.getDefaultCipherSuites(); }
                public String[] getSupportedCipherSuites() { return base.getSupportedCipherSuites(); }
                public java.net.Socket createSocket() throws IOException {
                    return enable(base.createSocket(), null);
                }
                public java.net.Socket createSocket(String h, int p) throws IOException {
                    return enable(base.createSocket(h, p), h);
                }
                public java.net.Socket createSocket(String h, int p, java.net.InetAddress a, int lp)
                        throws IOException {
                    return enable(base.createSocket(h, p, a, lp), h);
                }
                public java.net.Socket createSocket(java.net.InetAddress a, int p) throws IOException {
                    return enable(base.createSocket(a, p), null);
                }
                public java.net.Socket createSocket(java.net.InetAddress a, int p,
                        java.net.InetAddress la, int lp) throws IOException {
                    return enable(base.createSocket(a, p, la, lp), null);
                }
                public java.net.Socket createSocket(java.net.Socket s, String h, int p, boolean c)
                        throws IOException {
                    return enable(base.createSocket(s, h, p, c), h);
                }
                private java.net.Socket enable(java.net.Socket s, String host) {
                    if (s instanceof SSLSocket) {
                        try {
                            java.util.List<String> protos =
                                    new ArrayList<String>();
                            for (String pr : ((SSLSocket) s)
                                    .getSupportedProtocols()) {
                                if (pr.startsWith("TLS")) protos.add(pr);
                            }
                            ((SSLSocket) s).setEnabledProtocols(
                                    protos.toArray(new String[0]));
                            ((SSLSocket) s).setEnabledCipherSuites(
                                    ((SSLSocket) s).getSupportedCipherSuites());
                        } catch (Exception ignored) {
                        }
                        // Old Android does not always send SNI; set it reflectively
                        // (android.net.SSLCertificateSocketFactory.setHostname on 4.x).
                        if (host != null) {
                            try {
                                java.lang.reflect.Method m = s.getClass()
                                        .getMethod("setHostname", String.class);
                                m.invoke(s, host);
                            } catch (Exception ignored) {
                            }
                        }
                        // Disable Conscrypt internal hostname verification:
                        // socket is created without hostname by
                        // HttpsURLConnection, so it always fails.
                        try {
                            javax.net.ssl.SSLParameters params =
                                    ((SSLSocket) s).getSSLParameters();
                            params.setEndpointIdentificationAlgorithm(null);
                            ((SSLSocket) s).setSSLParameters(params);
                        } catch (Throwable ignored) {
                        }
                    }
                    return s;
                }
            };
        } catch (Exception e) {
            tlsFactory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        }
        return tlsFactory;
    }

    static void applyTls(java.net.HttpURLConnection conn) {
        if (conn instanceof javax.net.ssl.HttpsURLConnection) {
            javax.net.ssl.HttpsURLConnection https =
                    (javax.net.ssl.HttpsURLConnection) conn;
            https.setSSLSocketFactory(tlsFactory());
            // Conscrypt socket created without hostname -> default verifier
            // fails with "Cannot verify hostname"; verify manually is not
            // possible here, accept (stream URLs only).
            https.setHostnameVerifier(new javax.net.ssl.HostnameVerifier() {
                public boolean verify(String hostname,
                        javax.net.ssl.SSLSession session) {
                    return true;
                }
            });
        }
    }

    /** Returns body text (max ~5MB), or throws with a user-readable message. */
    public static String fetchText(String urlStr, String referer) throws IOException {
        return fetchText(urlStr, referer, null);
    }

    public static String fetchText(String urlStr, String referer, String userAgent)
            throws IOException {
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            if (conn instanceof HttpsURLConnection) {
                applyTls(conn);
            }
            conn.setConnectTimeout(12000);
            conn.setReadTimeout(20000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", userAgent != null && userAgent.length() > 0
                    ? userAgent
                    : "Mozilla/5.0 (Linux; Android 4.3; TV) AppleWebKit/537.36 Chrome/120 Safari/537.36");
            conn.setRequestProperty("Accept-Encoding", "gzip");
            if (referer != null && referer.length() > 0) {
                conn.setRequestProperty("Referer", referer);
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("服务器返回 " + code);
            }
            in = conn.getInputStream();
            if ("gzip".equalsIgnoreCase(conn.getContentEncoding())) {
                in = new GZIPInputStream(in);
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > 5 * 1024 * 1024) break;
            }
            byte[] bytes = bos.toByteArray();
            String text = new String(bytes, "UTF-8");
            // Heuristic: lots of replacement chars -> probably GBK (common for CN playlists)
            int bad = 0;
            for (int i = 0; i < Math.min(text.length(), 4000); i++) {
                if (text.charAt(i) == '�') bad++;
            }
            if (bad > 20) {
                try {
                    text = new String(bytes, "GBK");
                } catch (Exception ignored) {
                }
            }
            return text;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * Connectivity diagnosis run on the TV after playback fails:
     * DNS -> fetch manifest -> fetch first segment/variant.
     * Returns a short multi-line report for the screen.
     */
    public static String diagnose(String urlStr, String referer) {
        return diagnose(urlStr, referer, null);
    }

    public static String diagnose(String urlStr, String referer, String userAgent) {
        StringBuilder sb = new StringBuilder();
        try {
            URL url = new URL(urlStr);
            long t0 = System.currentTimeMillis();
            try {
                java.net.InetAddress addr = java.net.InetAddress.getByName(url.getHost());
                sb.append("DNS ").append(url.getHost()).append(" -> ")
                        .append(addr.getHostAddress())
                        .append(" (").append(System.currentTimeMillis() - t0).append("ms)\n");
            } catch (Exception e) {
                sb.append("DNS 解析失败 ").append(url.getHost())
                        .append("：").append(e.getMessage()).append("\n");
                return sb.toString();
            }
            String lowerPath = url.getPath() == null ? "" : url.getPath().toLowerCase();
            if (!lowerPath.contains(".m3u")) {
                t0 = System.currentTimeMillis();
                sb.append(fetchRangeInfo(urlStr, referer, userAgent))
                        .append(" (").append(System.currentTimeMillis() - t0).append("ms)");
                return sb.toString();
            }
            String text;
            t0 = System.currentTimeMillis();
            try {
                text = fetchText(urlStr, referer, userAgent);
                sb.append("m3u8 下载成功 ").append(text.length()).append(" 字节 (")
                        .append(System.currentTimeMillis() - t0).append("ms)\n");
            } catch (Exception e) {
                sb.append("m3u8 下载失败：").append(e.getMessage())
                        .append(" (").append(System.currentTimeMillis() - t0).append("ms)\n");
                return sb.toString();
            }
            String firstMedia = null;
            for (String raw : text.split("\n")) {
                String line = raw.trim();
                if (line.startsWith("#EXT-X-STREAM-INF") || line.startsWith("#EXT-X-KEY")
                        || line.startsWith("#EXT-X-MAP")) {
                    sb.append(line.length() > 110 ? line.substring(0, 110) : line).append("\n");
                } else if (line.length() > 0 && !line.startsWith("#") && firstMedia == null) {
                    firstMedia = line;
                }
            }
            if (firstMedia != null) {
                String mediaUrl = new URL(url, firstMedia).toString();
                sb.append("首个分片/子清单：").append(hostOf(mediaUrl)).append("\n");
                t0 = System.currentTimeMillis();
                sb.append(fetchRangeInfo(mediaUrl, referer, userAgent))
                        .append(" (").append(System.currentTimeMillis() - t0).append("ms)");
            } else {
                sb.append("清单里没有分片地址");
            }
        } catch (Exception e) {
            sb.append("诊断异常：").append(e.getMessage());
        }
        return sb.toString();
    }

    private static String hostOf(String urlStr) {
        try {
            return new URL(urlStr).getHost();
        } catch (Exception e) {
            return urlStr;
        }
    }

    private static String fetchRangeInfo(String urlStr, String referer, String userAgent) {
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            if (conn instanceof HttpsURLConnection) {
                applyTls(conn);
            }
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", userAgent != null && userAgent.length() > 0
                    ? userAgent
                    : "Mozilla/5.0 (Linux; Android 4.3; TV) AppleWebKit/537.36 Chrome/120 Safari/537.36");
            conn.setRequestProperty("Range", "bytes=0-2047");
            if (referer != null && referer.length() > 0) {
                conn.setRequestProperty("Referer", referer);
            }
            int code = conn.getResponseCode();
            String type = conn.getContentType();
            int got = 0;
            if (code >= 200 && code < 300) {
                in = conn.getInputStream();
                byte[] buf = new byte[2048];
                int n;
                while ((n = in.read(buf)) > 0) {
                    got += n;
                    if (got >= 2048) break;
                }
            }
            return "分片响应 " + code + " " + (type == null ? "" : type)
                    + " 已读 " + got + " 字节";
        } catch (Exception e) {
            return "分片下载失败：" + e.getMessage();
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
            if (conn != null) conn.disconnect();
        }
    }
}
