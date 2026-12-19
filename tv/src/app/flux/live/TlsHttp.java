package app.flux.live;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * 手写 TLS 传输（SSLEngine）：老电视（海信 4.4 等）的 Conscrypt
 * 对 SSLSocket 强制验主机名且无法关闭，b23.tv 等域名直接被拒。
 * SSLEngine 不带主机名创建则不触发主机名验证；证书全信任，
 * 只用于拉直播/视频流地址。SNI 通过 SSLParameters 尽量带上。
 */
public class TlsHttp {

    /** 发送原始 HTTP 请求字节，返回原始响应字节（读到关闭或上限）。 */
    public static byte[] request(String host, int port, byte[] req,
            int maxBytes) throws Exception {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), 10000);
        socket.setSoTimeout(15000);
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{new X509TrustManager() {
                public void checkClientTrusted(X509Certificate[] c, String a) {}
                public void checkServerTrusted(X509Certificate[] c, String a) {}
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            }}, new SecureRandom());
            SSLEngine engine = ctx.createSSLEngine(host, port);
            engine.setUseClientMode(true);
            try {
                javax.net.ssl.SSLParameters params = engine.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("");
                engine.setSSLParameters(params);
            } catch (Throwable ignored) {
            }
            engine.beginHandshake();

            java.io.InputStream in = socket.getInputStream();
            java.io.OutputStream out = socket.getOutputStream();
            ByteBuffer netIn = ByteBuffer.allocate(65536);
            ByteBuffer netOut = ByteBuffer.allocate(65536);
            ByteBuffer appIn = ByteBuffer.allocate(65536);
            ByteBuffer appOut = ByteBuffer.wrap(req);
            ByteArrayOutputStream response = new ByteArrayOutputStream();
            boolean sent = false;
            byte[] tmp = new byte[16384];

            while (true) {
                SSLEngineResult.HandshakeStatus hs = engine.getHandshakeStatus();
                if (hs == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                    Runnable task;
                    while ((task = engine.getDelegatedTask()) != null) task.run();
                    continue;
                }
                if (hs == SSLEngineResult.HandshakeStatus.NEED_WRAP
                        || (hs == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
                        && !sent)) {
                    netOut.clear();
                    SSLEngineResult r = engine.wrap(
                            hs == SSLEngineResult.HandshakeStatus.NEED_WRAP
                                    ? ByteBuffer.allocate(0) : appOut, netOut);
                    if (hs != SSLEngineResult.HandshakeStatus.NEED_WRAP) sent = true;
                    netOut.flip();
                    while (netOut.hasRemaining()) {
                        int n = netOut.remaining();
                        netOut.get(tmp, 0, Math.min(n, tmp.length));
                        out.write(tmp, 0, Math.min(n, tmp.length));
                    }
                    out.flush();
                    if (r.getStatus() == SSLEngineResult.Status.CLOSED) break;
                    continue;
                }
                // NEED_UNWRAP or reading response
                int read;
                try {
                    read = in.read(tmp);
                } catch (java.net.SocketTimeoutException e) {
                    if (response.size() > 0) return response.toByteArray();
                    throw e;
                }
                if (read < 0) break;
                netIn.put(tmp, 0, read);
                netIn.flip();
                while (netIn.hasRemaining()) {
                    appIn.clear();
                    SSLEngineResult r = engine.unwrap(netIn, appIn);
                    appIn.flip();
                    if (appIn.hasRemaining()) {
                        byte[] data = new byte[appIn.remaining()];
                        appIn.get(data);
                        response.write(data);
                        if (response.size() >= maxBytes) return response.toByteArray();
                    }
                    if (r.getStatus() == SSLEngineResult.Status.BUFFER_UNDERFLOW) break;
                    if (r.getStatus() == SSLEngineResult.Status.CLOSED) {
                        return response.toByteArray();
                    }
                    if (r.getHandshakeStatus()
                            == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                        Runnable task;
                        while ((task = engine.getDelegatedTask()) != null) task.run();
                    }
                    if (r.bytesConsumed() == 0 && r.bytesProduced() == 0) break;
                }
                netIn.compact();
            }
            return response.toByteArray();
        } finally {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }
}
