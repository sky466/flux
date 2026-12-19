package app.flux.live;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Map;

/**
 * Tiny LAN HTTP server. Phone opens http://<tv-ip>:8421/ and pushes a link.
 * Pure Java (no Android APIs) so it can be unit-tested on a desktop JVM.
 */
public class PushServer {
    public interface Callback {
        /** A single stream URL (or playlist URL) pushed from the phone. */
        void onPushUrl(String url, String name, String referer);
        /** Raw playlist text pasted on the phone. */
        void onPushPlaylistText(String text);
        void onImportText(String text);
        void onStopPlayback();
        String statusText();
        /** JSON array of saved channels: [{"name":..,"url":..}] */
        String listJson();
        void onRename(int index, String name);
        void onDelete(int index);
        void onPlayIndex(int index);
        String backupText();
        void onRestore(String text);
        void onApk(byte[] data);
        void onBatchDelete(String indicesCsv);
        void onBatchMove(String indicesCsv, String group);
        void onEdit(int index, String name, String url, String group);
        void onMove(int index, int toIndex);
        void onUploadVideo(java.io.File file, String name);
        void onPlayUploaded();
        String parseJson(String text);
        void onUploadProgress(int percent, long doneBytes, long totalBytes);
        byte[] screenshot();
        void startHealthCheck();
        String healthJson();
        String storageJson();
        String airplayLogText();
        void clearAirplayLog();
        String libraryLogText();
        void clearLibraryLog();
        String addLibraryServer(int mode, String name, String host, String share,
                                String user, String pass);
        String updateLibraryServer(String id, int mode, String name, String host,
                                   String share, String user, String pass);
        String libraryServersJson();
    }

    public static final int PORT = 8421;
    public static String VERSION = "";

    private final Callback callback;
    private ServerSocket serverSocket;
    private Thread thread;
    private volatile boolean running;
    private final java.util.concurrent.Semaphore connSlots =
            new java.util.concurrent.Semaphore(64);

    public PushServer(Callback callback) {
        this.callback = callback;
    }

    public synchronized boolean start() {
        if (running) return true;
        try {
            serverSocket = new ServerSocket(PORT);
            serverSocket.setReuseAddress(true);
        } catch (Throwable e) {
            return false;
        }
        running = true;
        thread = new Thread(new Runnable() {
            public void run() {
                while (running) {
                    try {
                        final Socket s = serverSocket.accept();
                        if (!connSlots.tryAcquire()) {
                            try { s.close(); } catch (Exception ignored) {}
                            continue;
                        }
                        Thread worker = new Thread(new Runnable() {
                            public void run() {
                                try {
                                    s.setSoTimeout(15000);
                                    handle(s.getInputStream(), s.getOutputStream());
                                } catch (Exception ignored) {
                                } finally {
                                    try { s.close(); } catch (IOException ignored) {}
                                    connSlots.release();
                                }
                            }
                        });
                        worker.setDaemon(true);
                        worker.start();
                    } catch (Exception e) {
                        if (!running) break;
                    }
                }
            }
        }, "push-server");
        thread.setDaemon(true);
        thread.start();
        return true;
    }

    public synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (IOException ignored) {}
            serverSocket = null;
        }
    }

    /** Package-private so tests can drive it with in-memory streams. */
    void handle(InputStream in, OutputStream out) throws IOException {
        String header = readHeader(in);
        if (header == null) return;
        String[] headerLines = header.split("\r\n|\n");
        if (headerLines.length == 0) return;
        String[] parts = headerLines[0].split(" ");
        if (parts.length < 2) return;
        String method = parts[0];
        String path = parts[1];
        String query = "";
        int q = path.indexOf('?');
        if (q >= 0) {
            query = path.substring(q + 1);
            path = path.substring(0, q);
        }

        long contentLength = 0;
        for (int i = 1; i < headerLines.length; i++) {
            int colon = headerLines[i].indexOf(':');
            if (colon > 0) {
                String k = headerLines[i].substring(0, colon).trim().toLowerCase();
                String v = headerLines[i].substring(colon + 1).trim();
                if (k.equals("content-length")) {
                    try { contentLength = Long.parseLong(v); } catch (Exception ignored) {}
                }
            }
        }
        String body = "";
        byte[] rawBody = new byte[0];
        java.io.File uploadFile = null;
        long uploadSize = 0;
        if (contentLength > 0 && path.equals("/uploadvideo")) {
            // Stream to disk in chunks; whole-file byte[] OOMs the TV.
            uploadFile = java.io.File.createTempFile("upload", ".mp4");
            java.io.FileOutputStream fos = new java.io.FileOutputStream(uploadFile);
            byte[] chunk = new byte[65536];
            long remaining = Math.min(contentLength, 2L * 1024 * 1024 * 1024);
            long total = Math.min(contentLength, 2L * 1024 * 1024 * 1024);
            int lastPercent = -1;
            callback.onUploadProgress(0, 0, total);
            while (remaining > 0) {
                int n = in.read(chunk, 0, (int) Math.min(chunk.length, remaining));
                if (n < 0) break;
                fos.write(chunk, 0, n);
                uploadSize += n;
                remaining -= n;
                int percent = total > 0 ? (int) (uploadSize * 100 / total) : 0;
                if (percent != lastPercent) {
                    lastPercent = percent;
                    callback.onUploadProgress(percent, uploadSize, total);
                }
            }
            fos.close();
            if (uploadSize < total) {
                uploadFile.delete();
                uploadFile = null;
                uploadSize = 0;
            } else {
                callback.onUploadProgress(100, uploadSize, total);
            }
        } else if (contentLength > 0) {
            int cap = 64 * 1024 * 1024;
            if (contentLength > cap) contentLength = cap;
            byte[] buf = new byte[(int) contentLength];
            int read = 0;
            while (read < contentLength) {
                int n = in.read(buf, read, (int) contentLength - read);
                if (n < 0) break;
                read += n;
            }
            rawBody = new byte[read];
            System.arraycopy(buf, 0, rawBody, 0, read);
            if (!path.equals("/uploadapk")) {
                body = new String(rawBody, "UTF-8");
            }
        }

        if (method.equals("GET") && (path.equals("/") || path.equals("/index.html"))) {
            writeResponse(out, "text/html; charset=utf-8", PAGE.replace("__VERSION__", VERSION));
        } else if (method.equals("GET") && path.equals("/list")) {
            writeResponse(out, "application/json; charset=utf-8", callback.listJson());
        } else if (method.equals("GET") && path.equals("/backup")) {
            writeResponse(out, "text/plain; charset=utf-8", callback.backupText());
        } else if (method.equals("GET") && path.equals("/screenshot")) {
            byte[] png = callback.screenshot();
            if (png == null) {
                writeResponse(out, "text/plain; charset=utf-8", "截图失败");
            } else {
                String head = "HTTP/1.1 200 OK\r\nContent-Type: image/png\r\n"
                        + "Content-Length: " + png.length + "\r\n"
                        + "Cache-Control: no-store\r\nConnection: close\r\n\r\n";
                out.write(head.getBytes("UTF-8"));
                out.write(png);
            }
        } else if (method.equals("GET") && path.equals("/airplaylog")) {
            writeResponse(out, "text/plain; charset=utf-8", callback.airplayLogText());
        } else if (method.equals("GET") && path.equals("/libraryservers")) {
            writeResponse(out, "application/json; charset=utf-8",
                    callback.libraryServersJson());
        } else if (method.equals("GET") && path.equals("/librarylog")) {
            writeResponse(out, "text/plain; charset=utf-8", callback.libraryLogText());
        } else if (method.equals("GET") && path.equals("/storage")) {
            writeResponse(out, "application/json; charset=utf-8", callback.storageJson());
        } else if (method.equals("GET") && path.equals("/health")) {
            writeResponse(out, "application/json; charset=utf-8", callback.healthJson());
        } else if (method.equals("GET") && path.equals("/status")) {
            writeResponse(out, "application/json; charset=utf-8",
                    "{\"ok\":true,\"status\":\"" + jsonEsc(callback.statusText()) + "\"}");
        } else if (method.equals("POST")) {
            Map<String, String> form = parseForm(body);
            if (path.equals("/play")) {
                String url = trim(form.get("url"));
                String name = trim(form.get("name"));
                String referer = trim(form.get("referer"));
                if (url.length() == 0) {
                    writeResponse(out, "application/json; charset=utf-8",
                            "{\"ok\":false,\"msg\":\"链接是空的\"}");
                    return;
                }
                // Pasted multi-line text goes the playlist route
                if (url.contains("\n") || url.contains("#EXTINF")) {
                    callback.onPushPlaylistText(url);
                } else {
                    callback.onPushUrl(url, name, referer);
                }
                writeResponse(out, "application/json; charset=utf-8",
                        "{\"ok\":true,\"msg\":\"已发送到电视\"}");
            } else if (path.equals("/clearairplaylog")) {
                callback.clearAirplayLog();
                writeResponse(out, "application/json; charset=utf-8", "{\"ok\":true}");
            } else if (path.equals("/addserver")) {
                int mode = "1".equals(trim(form.get("mode"))) ? 1 : 0;
                String msg = callback.addLibraryServer(mode, trim(form.get("name")),
                        trim(form.get("host")), trim(form.get("share")),
                        trim(form.get("user")), form.get("pass") == null ? "" : form.get("pass"));
                writeResponse(out, "application/json; charset=utf-8",
                        "{\"ok\":" + (msg == null) + ",\"msg\":\""
                                + jsonEsc(msg == null ? "已添加到影音库服务器" : msg) + "\"}");
            } else if (path.equals("/editserver")) {
                int mode = "1".equals(trim(form.get("mode"))) ? 1 : 0;
                String msg = callback.updateLibraryServer(trim(form.get("id")), mode,
                        trim(form.get("name")), trim(form.get("host")),
                        trim(form.get("share")), trim(form.get("user")),
                        form.get("pass") == null ? "" : form.get("pass"));
                writeResponse(out, "application/json; charset=utf-8",
                        "{\"ok\":" + (msg == null) + ",\"msg\":\""
                                + jsonEsc(msg == null ? "已保存修改" : msg) + "\"}");
            } else if (path.equals("/clearlibrarylog")) {
                callback.clearLibraryLog();
                writeResponse(out, "application/json; charset=utf-8", "{\"ok\":true}");
            } else if (path.equals("/import")) {
                callback.onImportText(trim(form.get("text")));
                writeResponse(out, "application/json; charset=utf-8",
                        "{\"ok\":true,\"msg\":\"已导入\"}");
            } else if (path.equals("/rename")) {
                callback.onRename(parseIndex(form.get("index")), trim(form.get("name")));
                writeResponse(out, "application/json; charset=utf-8",
                        "{\"ok\":true,\"msg\":\"已改名\"}");
            } else if (path.equals("/delete")) {
                callback.onDelete(parseIndex(form.get("index")));
                writeResponse(out, "application/json; charset=utf-8",
                        "{\"ok\":true,\"msg\":\"已删除\"}");
            } else if (path.equals("/playindex")) {
                callback.onPlayIndex(parseIndex(form.get("index")));
                writeResponse(out, "application/json; charset=utf-8",
                        "{\"ok\":true,\"msg\":\"已发送到电视\"}");
            } else if (path.equals("/restore")) {
                callback.onRestore(body.startsWith("text=") ? trim(form.get("text")) : body);
                writeResponse(out, "application/json; charset=utf-8",
                        "{\"ok\":true,\"msg\":\"已恢复备份\"}");
            } else if (path.equals("/uploadapk")) {
                if (rawBody.length < 1000) {
                    writeResponse(out, "application/json; charset=utf-8",
                            "{\"ok\":false,\"msg\":\"安装包太小或没收到\"}");
                    return;
                }
                callback.onApk(rawBody);
                writeResponse(out, "application/json; charset=utf-8",
                        "{\"ok\":true,\"msg\":\"已发送到电视，看电视确认安装\"}");
            } else if (path.equals("/batchdelete")) {
                callback.onBatchDelete(trim(form.get("indices")));
                writeResponse(out, "application/json; charset=utf-8",
                        "{\"ok\":true,\"msg\":\"已批量删除\"}");
            } else if (path.equals("/edit")) {
                callback.onEdit(parseIndex(form.get("index")), trim(form.get("name")),
                        trim(form.get("url")), trim(form.get("group")));
                writeResponse(out, "application/json; charset=utf-8",
                        "{\"ok\":true,\"msg\":\"已保存\"}");
            } else if (path.equals("/batchmove")) {
                callback.onBatchMove(trim(form.get("indices")), trim(form.get("group")));
                writeResponse(out, "application/json; charset=utf-8",
                        "{\"ok\":true,\"msg\":\"已移动到分组\"}");
            } else if (path.equals("/move")) {
                callback.onMove(parseIndex(form.get("index")),
                        parseIndex(form.get("to")));
                writeResponse(out, "application/json; charset=utf-8",
                        "{\"ok\":true,\"msg\":\"已排序\"}");
            } else if (path.equals("/healthcheck")) {
                callback.startHealthCheck();
                writeResponse(out, "application/json; charset=utf-8",
                        "{\"ok\":true,\"msg\":\"开始检测\"}");
            } else if (path.equals("/uploadvideo")) {
                if (uploadFile == null || uploadSize < 1000) {
                    if (uploadFile != null) uploadFile.delete();
                    writeResponse(out, "application/json; charset=utf-8",
                            "{\"ok\":false,\"msg\":\"视频太小或没收到\"}");
                    return;
                }
                callback.onUploadVideo(uploadFile, trim(parseForm(query).get("name")));
                writeResponse(out, "application/json; charset=utf-8",
                        "{\"ok\":true,\"msg\":\"已发送到电视播放\"}");
            } else if (path.equals("/playuploaded")) {
                callback.onPlayUploaded();
                writeResponse(out, "application/json; charset=utf-8",
                        "{\"ok\":true,\"msg\":\"已发送到电视播放\"}");
            } else if (path.equals("/parse")) {
                writeResponse(out, "application/json; charset=utf-8",
                        callback.parseJson(trim(form.get("text"))));
            } else if (path.equals("/stop")) {
                callback.onStopPlayback();
                writeResponse(out, "application/json; charset=utf-8",
                        "{\"ok\":true,\"msg\":\"已停止播放\"}");
            } else {
                writeResponse(out, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"未知请求\"}");
            }
        } else {
            writeResponse(out, "text/plain; charset=utf-8", "not found");
        }
        out.flush();
    }


    private String readHeader(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int matched = 0;
        int b;
        while ((b = in.read()) >= 0) {
            bos.write(b);
            if (bos.size() > 65536) break;
            // detect \r\n\r\n or \n\n
            if ((matched == 0 && b == '\r') || (matched == 1 && b == '\n')
                    || (matched == 2 && b == '\r')) {
                matched++;
            } else if (matched == 3 && b == '\n') {
                break;
            } else if (b == '\n' && bos.size() >= 2) {
                byte[] bytes = bos.toByteArray();
                if (bytes[bytes.length - 2] == '\n') break;
                matched = 0;
            } else {
                matched = (b == '\r') ? 1 : 0;
            }
        }
        if (bos.size() == 0) return null;
        return bos.toString("UTF-8");
    }

    private void writeResponse(OutputStream out, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes("UTF-8");
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes("UTF-8"));
        out.write(bytes);
    }

    static Map<String, String> parseForm(String body) {
        Map<String, String> map = new HashMap<String, String>();
        if (body == null || body.length() == 0) return map;
        String[] pairs = body.split("&");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq < 0) continue;
            try {
                String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                map.put(k, v);
            } catch (Exception ignored) {
            }
        }
        return map;
    }

    private static int parseIndex(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return -1; }
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static String jsonEsc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
    }

    private static final String PAGE =
        "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
        + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
        + "<meta name=\"theme-color\" id=\"themeColor\" content=\"#0f0f12\">"
        + "<title>Flux 推送 v__VERSION__</title><style>"
        + "*{box-sizing:border-box}body{font-family:-apple-system,sans-serif;background:#0f0f12;color:#f2f2f5;margin:0;padding:20px 16px 40px;max-width:560px;margin:0 auto}"
        + "h1{font-size:24px;margin:4px 0 2px}.sub{color:#8e8e96;font-size:13px;margin-bottom:16px}"
        + ".tabs{display:flex;gap:6px;background:#1c1c21;border-radius:12px;padding:5px;margin-bottom:16px}"
        + ".tabs button{flex:1;margin:0;padding:11px;border-radius:9px;background:transparent;color:#aeaeb6;font-size:16px}"
        + ".tabs button.on{background:#2f6fed;color:#fff}"
        + ".item{background:#222}.card{background:#1c1c21;border-radius:16px;padding:16px;margin-bottom:14px}"
        + ".card h2{font-size:16px;margin:0 0 4px}.card p{color:#8e8e96;font-size:13px;margin:0 0 12px;line-height:1.5}"
        + "textarea,input{width:100%;background:#26262d;color:#fff;border:1px solid #34343d;border-radius:12px;padding:13px;font-size:16px;outline:none}"
        + "textarea{height:96px;resize:none}input[type=file]{padding:11px;font-size:14px;color:#aeaeb6}"
        + "button{width:100%;padding:14px;margin-top:12px;border:0;border-radius:12px;background:#2f6fed;color:#fff;font-size:17px}"
        + "button.stop{background:#2c2c34;color:#e6e6eb}.row{display:flex;gap:10px}.row button{flex:1}"
        + ".tip{color:#8e8e96;font-size:13px;line-height:1.6}"
        + "#msg{position:fixed;top:14px;left:16px;right:16px;z-index:99;background:#173d22;color:#9fe8ae;padding:13px 16px;border-radius:12px;text-align:center;display:none;font-size:15px}"
        + "#parseResult{margin-top:12px}#uploadProgress{margin-top:10px;color:#9fe8ae;min-height:20px;font-size:14px}"
        + "body.light{background:#f2f4f7!important;color:#1a1a1a!important}body.light .card{background:#fff!important;color:#1a1a1a}body.light input,body.light textarea,body.light select{background:#fff!important;color:#1a1a1a!important;border-color:#ccc}body.light button{background:#e3e8ef!important;color:#1a1a1a!important}body.light .tab{background:#e3e8ef!important;color:#1a1a1a!important}body.light .tab.on{background:#1565c0!important;color:#fff!important}body.light h1,body.light h2,body.light p,body.light .tip{color:#555!important}body.light #status{color:#555!important}body.light #themeBtn{background:none!important}body.light .tabs{background:#dde3ea!important}body.light .item,body.light .row,body.light .hist{background:#f0f3f7!important;color:#1a1a1a!important}body.light div{border-color:#ddd!important}body.light label{color:#1a1a1a!important}body.light .sub{color:#555!important}body.light button{background:#1565c0!important;color:#fff!important}body.light button.stop{background:#e3e8ef!important;color:#1a1a1a!important}body.light .tabs button{background:transparent!important;color:#555!important}body.light .tabs button.on{background:#1565c0!important;color:#fff!important}body.light #themeBtn{background:none!important;color:#1a1a1a!important}h1{display:flex;justify-content:space-between;align-items:center}</style></head><body>"
        + "<h1><span style=\"white-space:nowrap\">Flux 推送 <span style=\"font-size:14px;color:#8e8e96\">v__VERSION__</span></span><button id=themeBtn onclick=\"toggleTheme()\" style=\"background:none;border:none;font-size:22px;width:auto;margin:0;padding:4px;flex:none\">☀️</button></h1>"
        + "<div class=sub id=\"status\">正在连接电视…</div>"
        + "<div class=tabs>"
        + "<button id=tab-push class=on onclick=\"showTab('push')\">推送</button>"
        + "<button id=tab-library class=stop onclick=\"showTab('library')\">影音</button>"
        + "<button id=tab-links class=stop onclick=\"showTab('links')\">链接</button>"
        + "<button id=tab-manage class=stop onclick=\"showTab('manage')\">管理</button>"
        + "<button id=tab-tools class=stop onclick=\"showTab('tools')\">工具</button></div>"
        + "<div id=sec-push>"
        + "<div class=card><h2>解析直播</h2><p>抖音 · 虎牙 · B站</p>"
        + "<textarea id=parseText placeholder=\"分享口令或直播间链接\"></textarea>"
        + "<button onclick=\"pasteParse()\">粘贴并解析</button>"
        + "<div id=parseResult></div></div>"
        + "<div class=card><h2>推送链接</h2><p>m3u8 直链、m3u 频道表或整份频道表文本</p>"
        + "<textarea id=\"url\"></textarea>"
        + "<div class=row><button class=stop onclick=\"pasteText()\">粘贴</button>"
        + "<button onclick=\"send()\">播放</button></div></div>"
        + "</div><div id=sec-library style=\"display:none\">"
        + "<div class=card><h2>添加影音库服务器</h2><p>填完添加到电视影音库的服务器列表，点卡片即可连接</p>"
        + "<div class=row><button id=srvTabSmb onclick=\"srvMode(0)\">SMB</button>"
        + "<button id=srvTabDav class=stop onclick=\"srvMode(1)\">WebDAV</button></div>"
        + "<input id=srvName placeholder=\"名称（如 客厅 NAS）\" style=\"margin-top:12px\">"
        + "<input id=srvHost placeholder=\"地址（如 192.168.1.2）\" style=\"margin-top:10px\">"
        + "<input id=srvShare placeholder=\"共享文件夹名（可空，不填进去再选）\" style=\"margin-top:10px\">"
        + "<input id=srvUser placeholder=\"用户名\" autocomplete=off style=\"margin-top:10px\">"
        + "<input id=srvPass type=password placeholder=\"密码\" autocomplete=off style=\"margin-top:10px\">"
        + "<div class=row><button id=srvSubmit onclick=\"addServer()\">添加</button>"
        + "<button id=srvSave class=stop onclick=\"saveServer()\" style=\"opacity:.45\">保存</button></div>"
        + "<button id=srvCancel class=stop onclick=\"cancelEdit()\" style=\"display:none\">取消编辑</button></div>"
        + "<div class=card><h2>影音库服务器</h2><div id=srvList></div></div>"
        + "</div><div id=sec-manage style=\"display:none\">"
        + "<div class=card><h2>安装包</h2>"
        + "<input type=file id=apkFile accept='.apk'>"
        + "<button class=stop onclick=\"uploadApk()\">上传到电视安装</button></div>"
        + "<div class=card><h2>导入链接</h2><p>每行一条：名字 链接，名字可空</p>"
        + "<textarea id=\"importText\" placeholder=\"CCTV1 http://example.com/1.m3u8\"></textarea>"
        + "<div class=row><button class=stop onclick=\"pasteImport()\">粘贴</button>"
        + "<button class=stop onclick=\"clearImport()\">清空</button></div>"
        + "<button onclick=\"importText()\">导入到电视</button></div>"
        + "<div class=card><h2>备份</h2>"
        + "<div class=row><button class=stop onclick=\"location.href='/backup'\">导出备份</button>"
        + "<button class=stop onclick=\"restoreBackup()\">从导入框恢复</button></div>"
        + "<input type=file id=backupFile accept='.txt,.m3u,text/plain' style=\"margin-top:12px\">"
        + "<button class=stop onclick=\"importBackupFile()\">导入备份文件</button></div>"
        + "<div class=card><h2>上传视频</h2><p>可多选，排队上传，最大 2GB</p>"
        + "<input type=file id=videoFile accept='video/*' multiple>"
        + "<div class=row><button onclick=\"uploadVideo()\">上传</button>"
        + "<button class=stop onclick=\"playUploaded()\">播放</button></div>"
        + "<div id=uploadProgress></div></div>"
        + "</div><div id=sec-tools style=\"display:none\">"
        + "<div class=card><h2>工具</h2>"
        + "<div class=row><button class=stop onclick=\"healthCheck()\">测速全部链接</button>"
        + "<button class=stop onclick=\"takeShot()\">电视截图</button></div>"
        + "<div id=shotBox style=\"margin-top:12px\"></div>"
        + "<div class=tip id=health style=\"margin-top:12px\"></div>"
        + "<div class=tip id=storage></div>"
        + "<div class=tip>Flux 电视版 v__VERSION__（直播+影音库）</div></div>"
        + "<div class=card><h2>AirPlay 日志</h2>"
        + "<div class=row><button class=stop onclick=\"loadAirplayLog()\">查看日志</button>"
        + "<button class=stop onclick=\"copyAirplayLog()\">一键复制</button></div>"
        + "<button class=stop onclick=\"clearAirplayLog()\" style=\"margin-top:8px\">清除日志</button>"
        + "<textarea id=airplayLog readonly style=\"display:none;width:100%;height:300px;margin-top:12px;box-sizing:border-box\"></textarea></div>"
        + "<div class=card><h2>影音库日志</h2>"
        + "<div class=row><button class=stop onclick=\"loadLibraryLog()\">查看日志</button>"
        + "<button class=stop onclick=\"copyLibraryLog()\">一键复制</button></div>"
        + "<button class=stop onclick=\"clearLibraryLog()\" style=\"margin-top:8px\">清除日志</button>"
        + "<textarea id=libraryLog readonly style=\"display:none;width:100%;height:300px;margin-top:12px;box-sizing:border-box\"></textarea></div>"
        + "</div><div id=sec-links style=\"display:none\">"
        + "<div class=card><h2>推送历史</h2>"
        + "<button class=stop onclick=\"clearHistory()\" style=\"margin:0 0 12px\">一键清除</button>"
        + "<div id=history></div></div>"
        + "<div class=card><h2>保存的链接</h2>"
        + "<input id=search placeholder=\"搜索名字/分组\" oninput=\"renderList()\">"
        + "<div id=groupChips style=\"margin:12px 0 2px\"></div>"
        + "<div class=row><button class=stop onclick=\"selectAll()\">全选</button>"
        + "<button class=stop onclick=\"batchDelete()\">批量删除</button></div>"
        + "<div class=row><button class=stop onclick=\"batchMove()\">移动分组</button>"
        + "<button class=stop onclick=\"exportSelected()\">导出选中</button></div>"
        + "<div id=\"saved\" style=\"margin-top:12px\"></div></div>"
        + "</div>"
        + "<div id=\"msg\"></div>"
        + "<p class=tip style=\"text-align:center\">手机和电视要在同一个 WiFi 下</p>"
        + "<script>function applyThemeColor(l){var m=document.getElementById('themeColor');if(m)m.setAttribute('content',l?'#f2f4f7':'#0f0f12')}"
        + "function toggleTheme(){var l=document.body.classList.toggle('light');localStorage.setItem('fluxTheme',l?'light':'dark');document.getElementById('themeBtn').textContent=l?'🌙':'☀️';applyThemeColor(l)}"
        + "if(localStorage.getItem('fluxTheme')==='light'){document.body.classList.add('light');document.getElementById('themeBtn').textContent='🌙';applyThemeColor(true)}"
        + "function post(path,data,cb){var x=new XMLHttpRequest();x.open('POST',path,true);"
        + "x.setRequestHeader('Content-Type','application/x-www-form-urlencoded');"
        + "x.onreadystatechange=function(){if(x.readyState==4){try{cb(JSON.parse(x.responseText))}"
        + "catch(e){cb({ok:false,msg:'电视没响应'})}}};"
        + "var s=[];for(var k in data)s.push(k+'='+encodeURIComponent(data[k]));x.send(s.join('&'));}"
        + "function pasteInto(id){var el=document.getElementById(id);"
        + "el.focus();el.select();"
        + "if(navigator.clipboard&&navigator.clipboard.readText){"
        + "navigator.clipboard.readText().then(function(t){el.value=t;},"
        + "function(){el.focus();document.execCommand('paste');});}"
        + "else{document.execCommand('paste');}}"
        + "function pasteText(){pasteInto('url');"
        + "(document.getElementById('name')||{value:''}).value='';"
        + "(document.getElementById('referer')||{value:''}).value='';}"
        + "function clearAll(){document.getElementById('url').value='';"
        + "(document.getElementById('name')||{value:''}).value='';"
        + "(document.getElementById('referer')||{value:''}).value='';"
        + "document.getElementById('msg').textContent='';}"
        + "function pasteImport(){pasteInto('importText');}"
        + "function clearImport(){document.getElementById('importText').value='';}"
        + "function importBackupFile(){var f=document.getElementById('backupFile').files[0];"
        + "if(!f){document.getElementById('msg').textContent='先选备份文件';return;}"
        + "var reader=new FileReader();"
        + "reader.onload=function(){var x=new XMLHttpRequest();"
        + "x.open('POST','/restore',true);"
        + "x.setRequestHeader('Content-Type','text/plain;charset=utf-8');"
        + "x.onreadystatechange=function(){if(x.readyState==4){"
        + "try{var r=JSON.parse(x.responseText);"
        + "document.getElementById('msg').textContent=r.msg;}"
        + "catch(e){document.getElementById('msg').textContent='电视没响应';}"
        + "loadSaved();}};x.send(reader.result);};"
        + "reader.readAsText(f);}"
        + "function uploadApk(){var f=document.getElementById('apkFile').files[0];"
        + "if(!f){document.getElementById('msg').textContent='先选安装包';return;}"
        + "document.getElementById('msg').textContent='上传中…';"
        + "var x=new XMLHttpRequest();x.open('POST','/uploadapk',true);"
        + "x.onreadystatechange=function(){if(x.readyState==4){"
        + "try{var r=JSON.parse(x.responseText);"
        + "document.getElementById('msg').textContent=r.msg;}"
        + "catch(e){document.getElementById('msg').textContent='电视没响应';}}};"
        + "x.send(f);}"
        + "function importText(){var t=document.getElementById('importText').value;"
        + "if(!t.trim()){document.getElementById('msg').textContent='导入文本是空的';return;}"
        + "post('/import',{text:t},function(r){"
        + "document.getElementById('msg').textContent=r.msg;"
        + "document.getElementById('msg').style.color=r.ok?'#8f8':'#f88';"
        + "refresh();loadList();});}"
        + "function restoreBackup(){var t=document.getElementById('importText').value;"
        + "if(!t.trim()){document.getElementById('msg').textContent='把备份文本粘贴到导入框';return;}"
        + "post('/restore',{text:t},function(r){"
        + "document.getElementById('msg').textContent=r.msg;refresh();loadList();});}"
        + "function saveHistory(url,name){try{var h=JSON.parse(localStorage.getItem('pushHistory')||'[]');"
+"h.unshift({url:url,name:name,time:Date.now()});h=h.slice(0,20);"
+"localStorage.setItem('pushHistory',JSON.stringify(h));renderHistory();}catch(e){}}"
+"function clearHistory(){localStorage.removeItem('pushHistory');renderHistory();msg('推送历史已清除');}function renderHistory(){var h=[];try{h=JSON.parse(localStorage.getItem('pushHistory')||'[]');}catch(e){}"
+"var html='';for(var i=0;i<h.length;i++){html+='<div class=item style=\"border-radius:10px;padding:10px;margin-bottom:8px\">'"
+"+'<div>'+esc(h[i].name||h[i].url)+'</div><div class=tip style=\"word-break:break-all\">'+esc(h[i].url)+'</div>'"
+"+'<div style=\"display:flex;gap:8px\"><button style=\"margin-top:8px\" onclick=\"repush('+i+')\">重推</button>'"
+"+'<button class=stop style=\"margin-top:8px\" onclick=\"delHistory('+i+')\">删除</button></div></div>';}"
+"document.getElementById('history').innerHTML=html||'<div class=tip>还没有推送记录</div>';}"
+"function repush(i){var h=JSON.parse(localStorage.getItem('pushHistory')||'[]');"
+"post('/play',{url:h[i].url,name:h[i].name||'',referer:''},function(r){"
+"document.getElementById('msg').textContent=r.msg;refresh();loadList();});}"
+"function delHistory(i){var h=JSON.parse(localStorage.getItem('pushHistory')||'[]');"
+"h.splice(i,1);localStorage.setItem('pushHistory',JSON.stringify(h));renderHistory();}"
+"function send(){saveHistory(document.getElementById('url').value,(document.getElementById('name')||{value:''}).value);"
        + "post('/play',{url:document.getElementById('url').value,"
        + "name:(document.getElementById('name')||{value:''}).value,referer:(document.getElementById('referer')||{value:''}).value},"
        + "function(r){document.getElementById('msg').textContent=r.msg;"
        + "document.getElementById('msg').style.color=r.ok?'#8f8':'#f88';refresh();loadList();});}"
        + "function stopPlay(){post('/stop',{},function(r){"
        + "document.getElementById('msg').textContent=r.msg;refresh();});}"
        + "function refresh(){var x=new XMLHttpRequest();x.open('GET','/status',true);"
        + "x.onreadystatechange=function(){if(x.readyState==4&&x.status==200){"
        + "try{document.getElementById('status').textContent="
        + "'电视状态：'+JSON.parse(x.responseText).status}catch(e){}}};x.send();}"
        + "function esc(s){return s.replace(/&/g,'&amp;').replace(/</g,'&lt;')}"
        + "var allLinks=[];var healthMs={};var groupFilter='__all';"
        + "function loadList(){var x=new XMLHttpRequest();x.open('GET','/list',true);"
        + "x.onreadystatechange=function(){if(x.readyState==4&&x.status==200){"
        + "try{allLinks=JSON.parse(x.responseText);renderList();}catch(e){}}};x.send();}"
        + "function renderChips(){var gs={'__all':1};for(var i=0;i<allLinks.length;i++)gs[allLinks[i].group||'全部']=1;"
+"var h='';for(var g in gs){var label=g=='__all'?'全部':g;"
+"h+='<button class='+(groupFilter==g?'':'stop')+' style=\"width:auto;padding:8px 14px;margin:0 6px 6px 0;font-size:15px\" onclick=\"setGroup(\\''+g.replace(/'/g,'')+'\\')\">'+esc(label)+'</button>';}"
+"document.getElementById('groupChips').innerHTML=h;}"
+"function setGroup(g){groupFilter=g;renderList();}"
+"function renderList(){renderChips();var q=document.getElementById('search').value.toLowerCase();"
        + "var h='';var shown=0;"
        + "for(var i=0;i<allLinks.length;i++){var a=allLinks[i];"
        + "if(groupFilter!='__all'&&(a.group||'全部')!=groupFilter)continue;if(q&&(a.name+' '+a.group).toLowerCase().indexOf(q)<0)continue;"
        + "shown++;if(shown>300){h+='<div class=tip>只显示前300条，用搜索缩小范围</div>';break;}"
        + "h+='<div class=item style=\"border-radius:10px;padding:12px;margin-bottom:10px\" oncontextmenu=\"editIdx('+i+');return false\" ontouchstart=\"lpStart('+i+')\" ontouchend=\"lpEnd()\">'"
        + "+'<label style=\"margin:0;font-size:17px\">"
        + "<input type=checkbox class=sel value='+i+' style=\"width:auto\"> '+(i+1)+'. '+esc(a.name)"
        + "+(a.group?' ['+esc(a.group)+']':'')+(a.dead?' (失效)':'')"
        + "+(healthMs[i]!==undefined?' '+healthMs[i]+'ms':'')+'</label>'"
        + "+'<div class=tip style=\"word-break:break-all\">'+esc(a.url)+'</div>'"
        + "+'<div style=\"display:flex;gap:8px\">'"
        + "+'<button style=\"margin-top:10px\" onclick=\"playIdx('+i+')\">播放</button>'"
        + "+'<button class=stop style=\"margin-top:10px\" onclick=\"copyIdx('+i+')\">复制</button>'"
        + "+'<button class=stop style=\"margin-top:10px\" onclick=\"toggleEdit('+i+')\">编辑</button>'"


        + "+'<button class=stop style=\"margin-top:10px\" onclick=\"delIdx('+i+')\">删除</button>'"
        + "+'</div>'"
        + "+'<div id=editBox'+i+' style=\"display:none;margin-top:10px\">'"
        + "+'<input id=editName'+i+' placeholder=\"名字\" value=\"'+escAttr(a.name)+'\">'"
        + "+'<input id=editUrl'+i+' placeholder=\"链接\" value=\"'+escAttr(a.url)+'\" style=\"margin-top:8px\">'"
        + "+'<input id=editGroup'+i+' placeholder=\"分组（留空=全部）\" value=\"'+escAttr(a.group||'')+'\" style=\"margin-top:8px\">'"
        + "+'<div style=\"display:flex;gap:8px\"><button style=\"margin-top:10px\" onclick=\"saveEdit('+i+')\">保存</button>'"
        + "+'<button class=stop style=\"margin-top:10px\" onclick=\"toggleEdit('+i+')\">取消</button></div></div></div>';}"
        + "if(!shown)h='<div class=tip>没有链接</div>';"
        + "document.getElementById('saved').innerHTML=h;}"
        + "function selected(){var r=[];var c=document.querySelectorAll('.sel:checked');"
        + "for(var i=0;i<c.length;i++)r.push(c[i].value);return r;}"
        + "function selectAll(){var c=document.querySelectorAll('.sel');"
        + "for(var i=0;i<c.length;i++)c[i].checked=true;}"
        + "function batchDelete(){var s=selected();if(!s.length){alert('先勾选');return;}"
        + "if(!confirm('删除选中的 '+s.length+' 条？'))return;"
        + "post('/batchdelete',{indices:s.join(',')},function(r){loadList();});}"
        + "function batchMove(){var s=selected();if(!s.length){alert('先勾选');return;}"
        + "var g=prompt('移动到分组（留空=全部）');if(g===null)return;"
        + "post('/batchmove',{indices:s.join(','),group:g},function(r){loadList();});}"
        + "function exportSelected(){var s=selected();if(!s.length){alert('先勾选');return;}"
        + "var t='#EXTM3U\\n';for(var j=0;j<s.length;j++){var a=allLinks[s[j]];"
        + "t+='#EXTINF:-1 group-title=\"'+(a.group||'全部')+'\",'+a.name+'\\n'+a.url+'\\n';}"
        + "var b=new Blob([t],{type:'text/plain'});var a2=document.createElement('a');"
        + "a2.href=URL.createObjectURL(b);a2.download='selected.m3u';a2.click();}"
        + "function copyIdx(i){var t=allLinks[i].url;if(navigator.clipboard&&navigator.clipboard.writeText){navigator.clipboard.writeText(t);document.getElementById('msg').textContent='已复制';}else{prompt('复制链接',t);}}"
        + "function escAttr(s){return esc(s||'').replace(/\"/g,'&quot;');}"
        + "function toggleEdit(i){var b=document.getElementById('editBox'+i);"
        + "b.style.display=b.style.display=='none'?'block':'none';}"
        + "function saveEdit(i){var n=document.getElementById('editName'+i).value.trim();"
        + "var u=document.getElementById('editUrl'+i).value.trim();"
        + "var g=document.getElementById('editGroup'+i).value.trim();"
        + "if(!u){document.getElementById('msg').textContent='链接不能为空';return;}"
        + "post('/edit',{index:i,name:n,url:u,group:g},function(r){"
        + "document.getElementById('msg').textContent='已保存';loadList();});}"
        + "function editIdx(i){toggleEdit(i);}"
        + "var lpTimer=null;function lpStart(i){lpTimer=setTimeout(function(){editIdx(i);},600);}function lpEnd(){clearTimeout(lpTimer);}"
        + "function moveIdx(i,d){var to=i+d;if(to<0||to>=allLinks.length)return;"
        + "post('/move',{index:i,to:to},function(r){loadList();});}"
        + "function uploadVideo(){var files=document.getElementById('videoFile').files;"
        + "if(!files.length){document.getElementById('msg').textContent='先选视频';return;}"
        + "uploadQueue(Array.prototype.slice.call(files),0);}"
        + "function uploadQueue(files,idx){if(idx>=files.length){"
        + "document.getElementById('uploadProgress').textContent='全部上传完成';loadList();return;}"
        + "var f=files[idx];var t0=Date.now();"
        + "document.getElementById('uploadProgress').textContent='上传 '+(idx+1)+'/'+files.length+' '+f.name+' 0%';"
        + "var x=new XMLHttpRequest();"
        + "x.open('POST','/uploadvideo?name='+encodeURIComponent(f.name),true);"
        + "x.upload.onprogress=function(e){if(e.lengthComputable){"
        + "var p=Math.round(e.loaded*100/e.total);"
        + "var sec=(Date.now()-t0)/1000;var mb=sec>0?(e.loaded/1048576/sec).toFixed(1):0;"
        + "document.getElementById('uploadProgress').textContent='上传 '+(idx+1)+'/'+files.length"
        + "+' '+f.name+' '+p+'% '+mb+' MB/s';}};"
        + "x.onreadystatechange=function(){if(x.readyState==4){uploadQueue(files,idx+1);}};"
        + "x.send(f);}"
        + "function playUploaded(){post('/playuploaded',{},function(r){"
+"document.getElementById('uploadProgress').textContent=r.msg;refresh();});}"
+"function showTab(t){var secs=['push','library','links','manage','tools'];"
+"for(var i=0;i<secs.length;i++){var on=secs[i]==t;"
+"document.getElementById('sec-'+secs[i]).style.display=on?'block':'none';"
+"document.getElementById('tab-'+secs[i]).className=on?'on':'stop';}"

+"if(t=='library'){loadServers();}"
+"}"
+"function pasteParse(){var el=document.getElementById('parseText');el.value='';"
+"function go(){if(el.value.trim()){parseLive(1);}else{el.focus();"
+"document.getElementById('msg').textContent='已清空，粘贴后自动解析';"
+"el.oninput=function(){if(el.value.trim()){el.oninput=null;parseLive(1);}};}}"
+"if(navigator.clipboard&&navigator.clipboard.readText){"
+"navigator.clipboard.readText().then(function(t){el.value=t;go();},"
+"function(){el.focus();document.execCommand('paste');setTimeout(go,300);});}"
+"else{el.focus();document.execCommand('paste');setTimeout(go,300);}}"
+"function parseLive(save){var box=document.getElementById('parseResult');"
+"box.innerHTML='正在解析…';var t=document.getElementById('parseText').value;"
+"if(!t.trim()){box.textContent='先粘贴分享口令或链接';return;}"
+"saveHistory(t,'');"
+"post('/parse',{text:t},function(r){"
+"if(!r.ok){box.textContent=r.msg;return;}"
+"window._parsed=r;"
+"var streams=r.streams&&r.streams.length?r.streams:[{quality:'原画',url:r.url}];"
+"window._streams=streams;"
+"var h='<div>'+esc(r.platform)+' '+esc(r.title)+'（'+streams.length+'条）</div>';"
+"for(var i=0;i<streams.length;i++){"
+"h+='<div class=item style=\"border-radius:10px;padding:10px;margin-top:8px\">'"
+"+'<div>'+esc(streams[i].quality)+'</div>'"
+"+'<div class=tip style=\"word-break:break-all\">'+esc(streams[i].url)+'</div>'"
+"+'<div style=\"display:flex;gap:8px\">"
+"<button onclick=\"playStream('+i+')\">播放</button>"
+"<button class=stop onclick=\"saveStream('+i+')\">保存</button>"
+"<button class=stop onclick=\"copyStream('+i+')\">复制</button></div></div>';}"
+"box.innerHTML=h;});}"
+"function playStream(i){post('/play',{url:window._streams[i].url,"
+"name:window._parsed.title||window._parsed.platform,referer:window._parsed.referer||''},"
+"function(r){refresh();loadList();});}"
+"function saveStream(i){post('/import',{text:(window._parsed.title||window._parsed.platform)"
+"+' '+(window._parsed.source||window._streams[i].url)},function(r){loadList();"
+"document.getElementById('msg').textContent='已保存';});}"
+"function copyStream(i){var t=document.createElement('textarea');"
+"t.value=window._streams[i].url;document.body.appendChild(t);t.select();"
+"document.execCommand('copy');document.body.removeChild(t);}"
+"function takeShot(){var box=document.getElementById('shotBox');"
+"box.innerHTML='正在截图…';var img=new Image();"
+"img.style.cssText='width:100%;border-radius:12px';"
+"img.onload=function(){box.innerHTML='';box.appendChild(img);"
+"var row=document.createElement('div');row.className='row';"
+"var save=document.createElement('button');save.textContent='保存截图';"
+"save.onclick=function(){var a=document.createElement('a');"
+"a.href=img.src;a.download='flux-tv.png';a.click();};"
+"var copy=document.createElement('button');copy.className='stop';"
+"copy.textContent='复制截图';"
+"copy.onclick=function(){msg('正在复制…');fetch(img.src).then(function(r){return r.blob();})"
+".then(function(b){return navigator.clipboard.write("
+"[new ClipboardItem({'image/png':b})]);})"
+".then(function(){msg('截图已复制');})"
+".catch(function(){msg('当前浏览器不支持复制图片，长按图片保存');});};"
+"row.appendChild(save);row.appendChild(copy);box.appendChild(row);};"
+"img.onerror=function(){box.innerHTML='截图失败';};"
+"img.src='/screenshot?t='+Date.now();}"
+"function healthCheck(){post('/healthcheck',{},function(r){pollHealth();});}"
        + "function pollHealth(){var x=new XMLHttpRequest();x.open('GET','/health',true);"
        + "x.onreadystatechange=function(){if(x.readyState==4&&x.status==200){"
        + "try{var h=JSON.parse(x.responseText);healthMs=h.ms;"
        + "document.getElementById('health').textContent="
        + "'检测 '+h.done+'/'+h.total+'，活 '+h.alive+'，失效 '+h.dead;"
        + "renderList();if(h.running)setTimeout(pollHealth,2000);}catch(e){}}};x.send();}"
        + "function playIdx(i){post('/playindex',{index:i},function(r){"
        + "document.getElementById('msg').textContent=r.msg;refresh();});}"
        + "function renameIdx(i){var n=prompt('新名字');if(n===null||!n.trim())return;"
        + "post('/rename',{index:i,name:n},function(r){loadList();});}"
        + "function delIdx(i){if(!confirm('删除这条链接？'))return;"
        + "post('/delete',{index:i},function(r){loadList();refresh();});}"
        + "refresh();loadList();renderHistory();"
+"(function(){var m=document.getElementById('msg');document.body.insertBefore(m,document.body.firstChild);"
+"new MutationObserver(function(){if(m.textContent){m.style.display='block';"
+"clearTimeout(window._msgT);window._msgT=setTimeout(function(){"
+"m.style.display='none';m.textContent='';},3000);}})"
+".observe(m,{childList:true,characterData:true,subtree:true});})();loadStorage();setInterval(refresh,5000);"
+"function loadAirplayLog(){document.getElementById('airplayLog').style.display='block';"
+"var x=new XMLHttpRequest();x.open('GET','/airplaylog',true);"
+"x.onload=function(){document.getElementById('airplayLog').value=x.responseText;};"
+"x.send();}"
+"function copyAirplayLog(){var t=document.getElementById('airplayLog');"
+"if(!t.value){loadAirplayLog();}"
+"t.focus();t.select();t.setSelectionRange(0,t.value.length);"
+"var done=false;try{done=document.execCommand('copy');}catch(e){}"
+"document.getElementById('msg').textContent=done?'日志已复制':'已全选，长按文本复制';}"
+"function clearAirplayLog(){if(!confirm('确定清除 AirPlay 日志？'))return;"
+"var x=new XMLHttpRequest();x.open('POST','/clearairplaylog',true);"
+"x.onload=function(){loadAirplayLog();"
+"document.getElementById('msg').textContent='日志已清除';};x.send();}"
+"function loadLibraryLog(){document.getElementById('libraryLog').style.display='block';"
+"var x=new XMLHttpRequest();x.open('GET','/librarylog',true);"
+"x.onload=function(){document.getElementById('libraryLog').value=x.responseText;};"
+"x.send();}"
+"function copyLibraryLog(){var t=document.getElementById('libraryLog');"
+"if(!t.value){loadLibraryLog();}"
+"t.focus();t.select();t.setSelectionRange(0,t.value.length);"
+"var done=false;try{done=document.execCommand('copy');}catch(e){}"
+"document.getElementById('msg').textContent=done?'日志已复制':'已全选，长按文本复制';}"
+"function clearLibraryLog(){if(!confirm('确定清除影音库日志？'))return;"
+"var x=new XMLHttpRequest();x.open('POST','/clearlibrarylog',true);"
+"x.onload=function(){loadLibraryLog();"
+"document.getElementById('msg').textContent='日志已清除';};x.send();}"
+"var _srvMode=0;"
+"function srvMode(m){_srvMode=m;"
+"document.getElementById('srvTabSmb').className=m==0?'':'stop';"
+"document.getElementById('srvTabDav').className=m==1?'':'stop';"
+"document.getElementById('srvShare').style.display=m==0?'block':'none';"
+"document.getElementById('srvHost').placeholder=m==0?'地址（如 192.168.1.2）':'地址（如 http://192.168.1.8:8080/dav）';}"
+"var _editId='';var _servers=[];"
+"function addServer(){var host=document.getElementById('srvHost').value.trim();"
+"if(!host){document.getElementById('msg').textContent='请填写地址';return;}"
+"post('/addserver',srvData(host),function(r){"
+"document.getElementById('msg').textContent=r.msg;"
+"if(r.ok){cancelEdit();loadServers();}});}"
+"function srvData(host){return {mode:_srvMode,"
+"name:document.getElementById('srvName').value.trim(),host:host,"
+"share:document.getElementById('srvShare').value.trim(),"
+"user:document.getElementById('srvUser').value.trim(),"
+"pass:document.getElementById('srvPass').value};}"
+"function saveServer(){if(!_editId){"
+"document.getElementById('msg').textContent='先在下面列表点一条服务器的编辑';return;}"
+"var host=document.getElementById('srvHost').value.trim();"
+"if(!host){document.getElementById('msg').textContent='请填写地址';return;}"
+"var data=srvData(host);data.id=_editId;"
+"post('/editserver',data,function(r){"
+"document.getElementById('msg').textContent=r.msg;"
+"if(r.ok){cancelEdit();loadServers();}});}"
+"function editServer(i){var s=_servers[i];if(!s)return;_editId=s.id||'';"
+"srvMode(s.mode);document.getElementById('srvName').value=s.name||'';"
+"document.getElementById('srvHost').value=s.host||'';"
+"document.getElementById('srvShare').value=s.share||'';"
+"document.getElementById('srvUser').value=s.user||'';"
+"document.getElementById('srvPass').value='';"
+"document.getElementById('srvPass').placeholder='密码（留空不改）';"
+"document.getElementById('srvSave').style.opacity='1';"
+"document.getElementById('srvCancel').style.display='block';"
+"window.scrollTo(0,0);}"
+"function cancelEdit(){_editId='';"
+"document.getElementById('srvSave').style.opacity='.45';"
+"document.getElementById('srvCancel').style.display='none';"
+"document.getElementById('srvPass').placeholder='密码';"
+"['srvName','srvHost','srvShare','srvUser','srvPass'].forEach(function(id){"
+"document.getElementById(id).value='';});}"
+"function loadServers(){var x=new XMLHttpRequest();x.open('GET','/libraryservers',true);"
+"x.onload=function(){try{var list=JSON.parse(x.responseText);_servers=list;var h='';"
+"if(!list.length)h='<div class=tip>还没有服务器</div>';"
+"for(var i=0;i<list.length;i++){var s=list[i];"
+"h+='<div class=item style=\"padding:11px 13px;border-radius:11px;margin-bottom:8px\">'"
+"+'<b>'+esc(s.name||s.host)+'</b> <span class=tip>'+(s.mode==0?'SMB':'WebDAV')+' · '"
+"+esc(s.host)+(s.share?' / '+esc(s.share):'')+(s.user?' · '+esc(s.user):'')+'</span>'"
+"+'<button class=stop style=\"width:auto;padding:7px 16px;margin:0;float:right;font-size:14px\" onclick=\"editServer('+i+')\">编辑</button></div>';}"
+"document.getElementById('srvList').innerHTML=h;}catch(e){}};x.send();}"
+"loadServers();"
+"setInterval(function(){if(document.getElementById('sec-tools').style.display=='none')return;"
+"if(document.getElementById('airplayLog').style.display!='none')loadAirplayLog();"
+"if(document.getElementById('libraryLog').style.display!='none')loadLibraryLog();},3000);"
+"function loadStorage(){var x=new XMLHttpRequest();x.open('GET','/storage',true);"
+"x.onreadystatechange=function(){if(x.readyState==4&&x.status==200){try{"
+"var s=JSON.parse(x.responseText);"
+"document.getElementById('storage').textContent='电视存储：可用 '"
+"+(s.free/1073741824).toFixed(1)+' GB / 共 '+(s.total/1073741824).toFixed(1)+' GB';"
+"}catch(e){}}};x.send();}"
        + "</script></body></html>";
}
