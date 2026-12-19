package app.flux.live;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Enumeration;
import java.util.UUID;

/**
 * Minimal DLNA MediaRenderer: SSDP discovery + UPnP AVTransport control.
 * Phone apps (video apps, gallery) can cast a stream URL to the TV.
 */
public class DlnaReceiver {
    public interface Callback {
        void onCast(String url, String title);
        void onCastPlay();
        void onCastPause();
        void onCastStop();
        void onCastVolume(int percent);
        String castStatus();
    }

    public static final int HTTP_PORT = 8423;
    private static final String SSDP_ADDR = "239.255.255.250";
    private static final int SSDP_PORT = 1900;

    private final Callback callback;
    private final String uuid = UUID.randomUUID().toString();
    private volatile boolean running;
    private final java.util.concurrent.Semaphore connSlots =
            new java.util.concurrent.Semaphore(64);
    private ServerSocket httpServer;
    private MulticastSocket ssdpSocket;

    public DlnaReceiver(Callback callback) {
        this.callback = callback;
    }

    public synchronized boolean start() {
        if (running) return true;
        try {
            httpServer = new ServerSocket(HTTP_PORT);
            httpServer.setReuseAddress(true);
        } catch (Throwable e) {
            return false;
        }
        running = true;
        Thread http = new Thread(new Runnable() {
            public void run() { httpLoop(); }
        }, "dlna-http");
        http.setDaemon(true);
        http.start();
        Thread ssdp = new Thread(new Runnable() {
            public void run() { ssdpLoop(); }
        }, "dlna-ssdp");
        ssdp.setDaemon(true);
        ssdp.start();
        return true;
    }

    public synchronized void stop() {
        running = false;
        try { if (httpServer != null) httpServer.close(); } catch (Exception ignored) {}
        try { if (ssdpSocket != null) ssdpSocket.close(); } catch (Exception ignored) {}
    }

    // ------------------------------------------------------------ SSDP

    private void ssdpLoop() {
        try {
            ssdpSocket = new MulticastSocket(SSDP_PORT);
            ssdpSocket.setReuseAddress(true);
            InetAddress group = InetAddress.getByName(SSDP_ADDR);
            joinOnInterfaces(group);
            announce(group, "ssdp:alive");
            byte[] buf = new byte[4096];
            while (running) {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                try {
                    ssdpSocket.receive(packet);
                } catch (Exception e) {
                    if (!running) break;
                    continue;
                }
                String msg = new String(packet.getData(), 0, packet.getLength(), "UTF-8");
                if (msg.startsWith("M-SEARCH")) {
                    String lower = msg.toLowerCase();
                    if (lower.contains("mediarenderer") || lower.contains("avtransport")
                            || lower.contains("ssdp:all") || lower.contains("upnp:rootdevice")) {
                        respondSearch(packet.getAddress(), packet.getPort());
                    }
                }
            }
        } catch (Throwable ignored) {
            // DLNA is best-effort; push page still works without it.
        }
    }

    private void joinOnInterfaces(InetAddress group) {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            boolean joined = false;
            while (ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                try {
                    if (ni.isUp() && !ni.isLoopback() && ni.supportsMulticast()) {
                        ssdpSocket.joinGroup(new java.net.InetSocketAddress(group, SSDP_PORT), ni);
                        joined = true;
                    }
                } catch (Exception ignored) {
                }
            }
            if (!joined) ssdpSocket.joinGroup(group);
        } catch (Exception ignored) {
        }
    }

    private String location() {
        String ip = localIp();
        return "http://" + (ip == null ? "127.0.0.1" : ip) + ":" + HTTP_PORT
                + "/description.xml";
    }

    private void announce(InetAddress group, String nts) {
        String[] types = {
                "upnp:rootdevice",
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "urn:schemas-upnp-org:service:AVTransport:1",
                "urn:schemas-upnp-org:service:RenderingControl:1",
                "urn:schemas-upnp-org:service:ConnectionManager:1",
        };
        for (String type : types) {
            String msg = "NOTIFY * HTTP/1.1\r\n"
                    + "HOST: " + SSDP_ADDR + ":" + SSDP_PORT + "\r\n"
                    + "CACHE-CONTROL: max-age=1800\r\n"
                    + "LOCATION: " + location() + "\r\n"
                    + "NT: " + type + "\r\n"
                    + "NTS: " + nts + "\r\n"
                    + "SERVER: Linux/3.4 UPnP/1.0 m3u8player/2.4\r\n"
                    + "USN: uuid:" + uuid + "::" + type + "\r\n\r\n";
            sendUdp(msg, group, SSDP_PORT);
        }
    }

    private void respondSearch(InetAddress addr, int port) {
        String[] types = {
                "upnp:rootdevice",
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "urn:schemas-upnp-org:service:AVTransport:1",
        };
        for (String type : types) {
            String msg = "HTTP/1.1 200 OK\r\n"
                    + "CACHE-CONTROL: max-age=1800\r\n"
                    + "DATE: " + new java.util.Date().toString() + "\r\n"
                    + "EXT:\r\n"
                    + "LOCATION: " + location() + "\r\n"
                    + "SERVER: Linux/3.4 UPnP/1.0 m3u8player/2.4\r\n"
                    + "ST: " + type + "\r\n"
                    + "USN: uuid:" + uuid + "::" + type + "\r\n\r\n";
            sendUdp(msg, addr, port);
        }
    }

    private void sendUdp(String msg, InetAddress addr, int port) {
        try {
            byte[] data = msg.getBytes("UTF-8");
            ssdpSocket.send(new DatagramPacket(data, data.length, addr, port));
        } catch (Exception ignored) {
        }
    }

    static String localIp() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!a.isLoopbackAddress()
                            && a.getHostAddress().indexOf(':') < 0) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    // ------------------------------------------------------------ HTTP/SOAP

    private void httpLoop() {
        while (running) {
            try {
                final Socket socket = httpServer.accept();
                if (!connSlots.tryAcquire()) {
                    try { socket.close(); } catch (Exception ignored) {}
                    continue;
                }
                Thread worker = new Thread(new Runnable() {
                    public void run() {
                        try { handleHttp(socket); }
                        finally { connSlots.release(); }
                    }
                });
                worker.setDaemon(true);
                worker.start();
            } catch (Exception e) {
                if (!running) break;
            }
        }
    }

    private void handleHttp(Socket socket) {
        try {
            socket.setSoTimeout(15000);
            InputStream in = socket.getInputStream();
            // 头部逐字节读，避免 BufferedReader 预读吞掉 body 字节
            String requestLine = readAsciiLine(in);
            if (requestLine == null) return;
            int contentLength = 0;
            String line;
            while ((line = readAsciiLine(in)) != null && line.length() > 0) {
                int colon = line.indexOf(':');
                if (colon > 0 && line.substring(0, colon).trim()
                        .equalsIgnoreCase("content-length")) {
                    try {
                        contentLength = Integer.parseInt(line.substring(colon + 1).trim());
                    } catch (Exception ignored) {
                    }
                }
            }
            StringBuilder body = new StringBuilder();
            if (contentLength > 0) {
                // Content-Length 是字节数：按字节读再 UTF-8 解码，
                // 否则中文标题会多等字符直到超时
                byte[] buf = new byte[Math.min(contentLength, 1024 * 1024)];
                int read = 0;
                while (read < buf.length) {
                    int n = in.read(buf, read, buf.length - read);
                    if (n < 0) break;
                    read += n;
                }
                body.append(new String(buf, 0, read, "UTF-8"));
            }
            String[] parts = requestLine.split(" ");
            String path = parts.length > 1 ? parts[1] : "/";
            OutputStream out = socket.getOutputStream();
            if (path.contains("description.xml")) {
                writeXml(out, descriptionXml());
            } else if (path.contains("AVTransport") || path.contains("RenderingControl")
                    || path.contains("ConnectionManager")) {
                writeXml(out, handleSoap(body.toString()));
            } else if (path.contains("scpd")) {
                writeXml(out, scpdXml());
            } else {
                writeXml(out, descriptionXml());
            }
            out.flush();
        } catch (Exception e) {
            // ignore malformed requests
        } finally {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private static String readAsciiLine(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        int c;
        boolean any = false;
        while ((c = in.read()) >= 0) {
            any = true;
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 8192) break;
        }
        return any ? sb.toString() : null;
    }

    private void writeXml(OutputStream out, String xml) throws Exception {
        byte[] data = xml.getBytes("UTF-8");
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/xml; charset=\"utf-8\"\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes("UTF-8"));
        out.write(data);
    }

    private String handleSoap(String body) {
        String action = "";
        String[] actions = {"SetAVTransportURI", "SetNextAVTransportURI", "Play",
                "Pause", "Stop", "Seek", "GetTransportInfo", "GetPositionInfo",
                "GetMediaInfo", "GetVolume", "SetVolume", "GetProtocolInfo",
                "GetCurrentConnectionIDs", "GetCurrentConnectionInfo"};
        for (String a : actions) {
            if (body.contains(a)) {
                action = a;
                break;
            }
        }
        String service = body.contains("RenderingControl")
                ? "RenderingControl" : "AVTransport";
        String inner = "";
        try {
            if (action.equals("SetAVTransportURI")
                    || action.equals("SetNextAVTransportURI")) {
                String uri = xmlValue(body, "CurrentURI");
                if (uri.length() == 0) uri = xmlValue(body, "NextURI");
                String meta = xmlValue(body, "CurrentURIMetaData");
                String title = xmlValue(unescapeXml(meta), "dc:title");
                if (uri.length() > 0) callback.onCast(unescapeXml(uri), title);
            } else if (action.equals("Play")) {
                callback.onCastPlay();
            } else if (action.equals("Pause")) {
                callback.onCastPause();
            } else if (action.equals("Stop")) {
                callback.onCastStop();
            } else if (action.equals("SetVolume")) {
                String v = xmlValue(body, "DesiredVolume");
                try {
                    callback.onCastVolume(Integer.parseInt(v.trim()));
                } catch (Exception ignored) {
                }
            } else if (action.equals("GetTransportInfo")) {
                inner = "<CurrentTransportState>" + callback.castStatus()
                        + "</CurrentTransportState>"
                        + "<CurrentTransportStatus>OK</CurrentTransportStatus>"
                        + "<CurrentSpeed>1</CurrentSpeed>";
            } else if (action.equals("GetPositionInfo")) {
                inner = "<Track>1</Track><TrackDuration>00:00:00</TrackDuration>"
                        + "<TrackMetaData></TrackMetaData><TrackURI></TrackURI>"
                        + "<RelTime>00:00:00</RelTime><AbsTime>00:00:00</AbsTime>"
                        + "<RelCount>0</RelCount><AbsCount>0</AbsCount>";
            } else if (action.equals("GetMediaInfo")) {
                inner = "<NrTracks>1</NrTracks><MediaDuration>00:00:00</MediaDuration>"
                        + "<CurrentURI></CurrentURI><CurrentURIMetaData></CurrentURIMetaData>"
                        + "<NextURI></NextURI><NextURIMetaData></NextURIMetaData>"
                        + "<PlayMedium>NETWORK</PlayMedium><RecordMedium>NOT_IMPLEMENTED</RecordMedium>"
                        + "<WriteStatus>NOT_IMPLEMENTED</WriteStatus>";
            } else if (action.equals("GetVolume")) {
                inner = "<CurrentVolume>50</CurrentVolume>";
            } else if (action.equals("GetProtocolInfo")) {
                inner = "<Source></Source><Sink>http-get:*:video/*:*,http-get:*:audio/*:*,"
                        + "http-get:*:application/vnd.apple.mpegurl:*</Sink>";
            } else if (action.equals("GetCurrentConnectionIDs")) {
                inner = "<ConnectionIDs>0</ConnectionIDs>";
            }
        } catch (Exception ignored) {
        }
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><u:" + action + "Response xmlns:u=\"urn:schemas-upnp-org:service:"
                + service + ":1\">" + inner + "</u:" + action + "Response>"
                + "</s:Body></s:Envelope>";
    }

    private String xmlValue(String xml, String tag) {
        if (xml == null) return "";
        int start = xml.indexOf("<" + tag);
        if (start < 0) return "";
        int gt = xml.indexOf('>', start);
        int end = xml.indexOf("</" + tag + ">", gt);
        if (gt < 0 || end < 0) return "";
        return xml.substring(gt + 1, end).trim();
    }

    private String unescapeXml(String s) {
        if (s == null) return "";
        return s.replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    private String descriptionXml() {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<root xmlns=\"urn:schemas-upnp-org:device-1-0\">"
                + "<specVersion><major>1</major><minor>0</minor></specVersion>"
                + "<device>"
                + "<deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>"
                + "<friendlyName>m3u8播放器</friendlyName>"
                + "<manufacturer>Flux</manufacturer>"
                + "<modelName>m3u8播放器</modelName>"
                + "<UDN>uuid:" + uuid + "</UDN>"
                + "<serviceList>"
                + serviceXml("AVTransport")
                + serviceXml("RenderingControl")
                + serviceXml("ConnectionManager")
                + "</serviceList></device></root>";
    }

    private String serviceXml(String name) {
        return "<service>"
                + "<serviceType>urn:schemas-upnp-org:service:" + name + ":1</serviceType>"
                + "<serviceId>urn:upnp-org:serviceId:" + name + "</serviceId>"
                + "<SCPDURL>/" + name + "/scpd.xml</SCPDURL>"
                + "<controlURL>/" + name + "/control</controlURL>"
                + "<eventSubURL>/" + name + "/event</eventSubURL>"
                + "</service>";
    }

    private String scpdXml() {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">"
                + "<specVersion><major>1</major><minor>0</minor></specVersion>"
                + "<actionList></actionList></scpd>";
    }
}
