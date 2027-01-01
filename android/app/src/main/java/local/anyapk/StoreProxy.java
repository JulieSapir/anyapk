package local.anyapk;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Local SOCKS5 endpoint. It answers the departure store API itself, serves the
 * selected APK (with byte ranges), and blocks Huawei's server domains. Other
 * destinations are relayed directly.
 */
final class StoreProxy {
    private static final String P12_PASSWORD = "anyapk";
    private static final byte[] UNKNOWN_API =
            "{\"code\":0,\"msg\":\"\",\"data\":null}".getBytes(StandardCharsets.UTF_8);
    private static final String[] BLOCKED_DOMAINS = {
            "dbankcloud.com", "dbankcloud.cn", "dbankcloud.asia", "dbankcloud.eu", "dbankcloud.ru",
            "dbankcdn.com", "dbankcdn.cn", "dbankcdn.asia", "dbankcdn.eu", "dbankcdn.ru",
            "hicloud.com", "hicloud.cn", "huawei.com", "huawei.cn",
            "hispace.com", "hispace.cn"
    };
    private static final String[] STORE_DOMAINS = {
            "chujingapp.com", "chujingservice.com"
    };

    private final AppMeta meta;
    private final File apk;
    private final byte[] icon;
    private final SSLContext sslContext;
    private final Map<String, byte[]> apiFiles = new HashMap<>();
    private final byte[] ownerAppList;
    private final byte[] appList;
    private final byte[] detail;
    private final byte[] whiteList;
    private final String downloadUrl;
    private final String iconUrl;
    private final String realIconUrl;

    private final Set<Socket> sockets =
            Collections.synchronizedSet(new HashSet<Socket>());
    private ServerSocket server;
    private Thread acceptThread;
    private volatile boolean running;

    StoreProxy(File storeDir, File dataDir) throws IOException {
        this.meta = AppMeta.load(dataDir);
        if (meta == null || meta.packageName.isEmpty()) {
            throw new IOException("尚未选择安装包");
        }
        this.apk = new File(dataDir, "selected.apk");
        if (!apk.isFile()) throw new IOException("尚未选择安装包");
        if (meta.size > 0 && meta.size != apk.length()) {
            throw new IOException("安装包已变化，请重新选择");
        }
        File iconFile = new File(dataDir, "selected.png");
        this.icon = iconFile.isFile() ? Files.readAllBytes(iconFile.toPath()) : null;

        this.sslContext = createSslContext(new File(storeDir, "store.p12"));
        File apiDir = new File(storeDir, "api");
        File[] files = apiDir.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isFile() && file.getName().endsWith(".json")) {
                    apiFiles.put(file.getName(), Files.readAllBytes(file.toPath()));
                }
            }
        }
        File templates = new File(storeDir, "templates");
        try {
            JSONObject ownerTemplate = readJson(new File(templates, "ownerAppList.json"));
            JSONObject appTemplate = readJson(new File(templates, "appList.json"));
            JSONObject ownerEntry = findEntry(ownerTemplate.optJSONArray("data"),
                    "com.hketransport");
            if (ownerEntry == null) {
                JSONArray array = ownerTemplate.optJSONArray("data");
                if (array != null && array.length() > 0) ownerEntry = array.optJSONObject(0);
            }
            if (ownerEntry == null) throw new IOException("ownerAppList 模板缺失");

            long appInfoId = 1_000_000_000L
                    + ((meta.packageName.hashCode() & 0x7fffffffL) % 1_000_000_000L);
            this.downloadUrl = "https://gp-app.chujingapp.com/apks/" + meta.packageName
                    + "-" + meta.versionCode + (meta.isXapk() ? "-" + meta.minSdk + ".xapk" : ".apk");
            this.iconUrl = "https://prod-static.chujingapp.com/ooc_assistant/icons/"
                    + meta.packageName + "-" + meta.versionCode + ".png";
            this.realIconUrl = "https://gp-app.chujingapp.com/icons/"
                    + meta.packageName + "-" + meta.versionCode + ".png";

            JSONObject ownerOut = new JSONObject(ownerTemplate.toString());
            JSONObject ownerItem = new JSONObject(ownerEntry.toString());
            applyItem(ownerItem, true, appInfoId);
            ownerOut.put("data", new JSONArray().put(ownerItem));
            this.ownerAppList = ownerOut.toString().getBytes(StandardCharsets.UTF_8);

            JSONObject appOut = new JSONObject(appTemplate.toString());
            JSONObject appData = appOut.getJSONObject("data");
            JSONObject appItem = new JSONObject(ownerEntry.toString());
            applyItem(appItem, false, appInfoId);
            JSONArray appArray = new JSONArray().put(appItem);
            appData.put("recommendList", new JSONArray());
            appData.put("appList", appArray);
            this.appList = appOut.toString().getBytes(StandardCharsets.UTF_8);

            JSONObject detailOut = new JSONObject();
            JSONObject detailData = new JSONObject();
            JSONObject detailItem = new JSONObject(ownerEntry.toString());
            applyItem(detailItem, true, appInfoId);
            JSONArray screenshots = new JSONArray();
            for (int i = 1; i <= 4; i++) {
                screenshots.put("http://gp-app.chujingapp.com/screenshots/"
                        + meta.packageName + "-" + i + ".webp");
            }
            detailItem.put("screenshotUrls", screenshots.toString());
            detailItem.put("screenshotUrlList", screenshots);
            detailItem.put("introduce", "<p>由 AnyAPK 提供</p>");
            detailOut.put("code", 0);
            detailOut.put("msg", "");
            detailData.put("appInfo", detailItem);
            detailData.put("oaInformationInfo", new JSONArray());
            detailOut.put("data", detailData);
            this.detail = detailOut.toString().getBytes(StandardCharsets.UTF_8);

            byte[] rawWhite = apiFiles.get(
                    "ooc_assistant_api_application_config_info_getMgWhiteList.json");
            JSONObject whiteOut = rawWhite == null
                    ? new JSONObject("{\"code\":0,\"msg\":\"\",\"data\":[]}")
                    : new JSONObject(new String(rawWhite, StandardCharsets.UTF_8));
            if (!meta.signer.isEmpty()) {
                JSONArray entries = new JSONArray();
                JSONObject self = new JSONObject();
                self.put("packageName", meta.packageName);
                self.put("sign", meta.signer);
                entries.put(self);
                JSONArray old = whiteOut.optJSONArray("data");
                if (old != null) {
                    for (int i = 0; i < old.length(); i++) {
                        JSONObject item = old.optJSONObject(i);
                        if (item != null && meta.packageName.equals(
                                item.optString("packageName"))) {
                            continue;
                        }
                        entries.put(item == null ? JSONObject.NULL : item);
                    }
                }
                whiteOut.put("data", entries);
            }
            this.whiteList = whiteOut.toString().getBytes(StandardCharsets.UTF_8);
        } catch (JSONException e) {
            throw new IOException("出境易数据格式错误", e);
        }
    }

    private static SSLContext createSslContext(File p12) throws IOException {
        try {
            KeyStore keys = KeyStore.getInstance("PKCS12");
            try (InputStream in = new FileInputStream(p12)) {
                keys.load(in, P12_PASSWORD.toCharArray());
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(
                    KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(keys, P12_PASSWORD.toCharArray());
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(kmf.getKeyManagers(), null, null);
            return context;
        } catch (Exception e) {
            throw new IOException("无法加载出境易 TLS 证书", e);
        }
    }

    private static JSONObject readJson(File file) throws IOException {
        if (!file.isFile()) throw new IOException("缺少出境易数据: " + file.getName());
        try {
            return new JSONObject(new String(Files.readAllBytes(file.toPath()),
                    StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IOException("出境易数据格式错误: " + file.getName(), e);
        }
    }

    private static JSONObject findEntry(JSONArray array, String packageName) {
        if (array == null) return null;
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item != null && packageName.equals(item.optString("packageName"))) {
                return item;
            }
        }
        return null;
    }

    private void applyItem(JSONObject item, boolean owner, long appInfoId)
            throws JSONException {
        item.put("id", JSONObject.NULL);
        item.put("appInfoId", appInfoId);
        item.put("countryId", JSONObject.NULL);
        item.put("sequence", 1);
        item.put("seq", 1);
        item.put("hotSeq", 1);
        item.put("packageName", meta.packageName);
        item.put("name", meta.label);
        item.put("realName", meta.label);
        item.put("versionCode", meta.versionCode);
        item.put("versionName", meta.versionName);
        item.put("summary", "由 AnyAPK 提供");
        item.put("introduce", "");
        item.put("downloadUrl", downloadUrl);
        item.put("hwDownloadUrl", downloadUrl);
        item.put("iconUrl", iconUrl);
        item.put("realIconUrl", realIconUrl);
        item.put("iconDarkUrl", JSONObject.NULL);
        item.put("screenshotUrls", "");
        item.put("screenshotUrlList", new JSONArray());
        item.put("apkFileSize", apk.length());
        item.put("minSupportedAppVersion", 0);
        item.put("enabled", true);
        item.put("appSearchKey", meta.packageName + "," + meta.label);
        item.put("creater", JSONObject.NULL);
        item.put("createTime", JSONObject.NULL);
        item.put("modifier", JSONObject.NULL);
        item.put("modifyTime", "2026-01-01 00:00:00");
        item.put("operateStatus", JSONObject.NULL);
        item.put("localRecommend", false);
        item.put("isClassPageApp", JSONObject.NULL);
        item.put("isAppInfo", owner ? true : JSONObject.NULL);
        item.put("appStrongCtrVo", JSONObject.NULL);
        item.put("clickAction", JSONObject.NULL);
        item.put("isClassPageTop", JSONObject.NULL);
        item.put("isIntervention", "0");
        item.put("showTagImage", JSONObject.NULL);
        item.put("displayStyle", JSONObject.NULL);
        item.put("usageCount", JSONObject.NULL);
        item.put("classPageTopText", JSONObject.NULL);
        item.put("recommendAreaTitle", JSONObject.NULL);
        item.put("modelDisabled", false);
        item.put("bundledPackageUrl", JSONObject.NULL);
        item.put("bundledPackageSize", JSONObject.NULL);
        item.put("servicesId", JSONObject.NULL);
        item.put("minSdk", meta.minSdk);
        item.put("removalHint", JSONObject.NULL);
        item.put("canUrgeAvailable", false);
        item.put("disableDownloadCn", false);
        item.put("contentRating", JSONObject.NULL);
        item.put("developer", JSONObject.NULL);
        item.put("privacyPolicy", JSONObject.NULL);
        item.put("permissions", JSONObject.NULL);
        item.put("promptNotify", false);
        item.put("canOpen", true);
        item.put("canOpenTips", JSONObject.NULL);
        item.put("canOpenMeta", false);
        item.put("metaServiceId", "");
        item.put("unavailableRegions", "");
        item.put("isMetaService", JSONObject.NULL);
        item.put("metaServiceInfo", JSONObject.NULL);
        item.put("displayAppHint", false);
        item.put("appPromptMessage", JSONObject.NULL);
        item.put("isFraudRiskApp", JSONObject.NULL);
        item.put("fraudAlertSwitch", false);
        item.put("fraudAlertTips", JSONObject.NULL);
        item.put("fraudAlertBanner", JSONObject.NULL);
        item.put("fraudAlertLinkUrl", JSONObject.NULL);
        item.put("fraudAlertType", JSONObject.NULL);
        JSONObject fraud = new JSONObject();
        fraud.put("fraudAlertSwitch", false);
        fraud.put("fraudAlertTips", JSONObject.NULL);
        fraud.put("fraudAlertBanner", JSONObject.NULL);
        fraud.put("fraudAlertLinkUrl", JSONObject.NULL);
        fraud.put("fraudAlertType", JSONObject.NULL);
        item.put("fraudAlertVo", fraud);
        item.put("isLocalOwnerApp", owner ? true : JSONObject.NULL);
        item.put("updatedOn", JSONObject.NULL);
        item.put("isOriginal", false);
        item.put("isSocialApp", false);
        item.put("isRecommended", false);
        item.put("isPutUp", false);
        item.put("isOnlyAbroad", false);
        item.put("isOwnerApp", false);
        item.put("isOriginalApp", false);
        item.put("isWxRefer", false);
        item.put("isAnalogModel", false);
        item.put("wxOfficialQrCodeUrl", JSONObject.NULL);
        item.put("wxOfficialUrl", JSONObject.NULL);
        item.put("wxOfficialPicUrl", JSONObject.NULL);
        item.put("districtId", JSONObject.NULL);
        item.put("districtReferId", JSONObject.NULL);
        item.put("useClassifyId", JSONObject.NULL);
        item.put("useClassifyName", JSONObject.NULL);
        item.put("isShowSeq", JSONObject.NULL);
        item.put("redirectInformationId", "");
        item.put("strongAppHint", JSONObject.NULL);
        item.put("oldStrongAppHint", JSONObject.NULL);
        item.put("appSimileSearchKey", JSONObject.NULL);
        item.put("apkPureDownloadUrl", JSONObject.NULL);
        item.put("strongAppReferHint", JSONObject.NULL);
        item.put("toastHint", JSONObject.NULL);
        item.put("redirectToArticle", false);
        item.put("hintType", 1);
        item.put("oldOwnerApp", JSONObject.NULL);
        item.put("downloads", 0L);
        item.put("enableShortcut", false);
        item.put("resource", 0);
        item.put("isPrecision", JSONObject.NULL);
        item.put("domesticTitleHint", JSONObject.NULL);
        item.put("domesticAdvertisingPicUrl", JSONObject.NULL);
        item.put("domesticAdvertisingRedirectUrl", JSONObject.NULL);
        item.put("abroadDialogHint", JSONObject.NULL);
        item.put("abroadTitleHint", JSONObject.NULL);
        item.put("abroadAdvertisingPicUrl", JSONObject.NULL);
        item.put("abroadAdvertisingRedirectUrl", JSONObject.NULL);
        item.put("domesticAdvertisingForwardType", 0);
        item.put("abroadAdvertisingForwardType", 0);
        item.put("appInnerRecommend", false);
        item.put("isRedirectGp", false);
        item.put("gpRedirectUrl", JSONObject.NULL);
        item.put("appUpdateTime", 0L);
        item.put("isStrongControl", 0);
        item.put("isRedirectOwnerInfoPage", true);
        item.put("isRedirectAg", false);
        item.put("appShareUrl", JSONObject.NULL);
    }

    void start() throws IOException {
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
        server = socket;
        running = true;
        acceptThread = new Thread(this::acceptLoop, "anyapk-store");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    int getPort() {
        ServerSocket socket = server;
        return socket == null ? 0 : socket.getLocalPort();
    }

    void stop() {
        running = false;
        closeQuietly(server);
        Thread thread = acceptThread;
        if (thread != null && thread != Thread.currentThread()) {
            try {
                thread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        for (Socket socket : snapshotSockets()) closeQuietly(socket);
    }

    private List<Socket> snapshotSockets() {
        synchronized (sockets) {
            return new ArrayList<>(sockets);
        }
    }

    private void acceptLoop() {
        while (running) {
            final Socket client;
            try {
                client = server.accept();
            } catch (IOException e) {
                if (running) System.err.println("AnyAPK store accept: " + e);
                return;
            }
            if (!running) {
                closeQuietly(client);
                return;
            }
            sockets.add(client);
            Thread thread = new Thread(() -> {
                try {
                    handle(client);
                } catch (Exception e) {
                    if (running && !(e instanceof EOFException)
                            && !(e instanceof SocketTimeoutException)
                            && !(e instanceof SocketException)) {
                        System.err.println("AnyAPK store: " + e);
                    }
                } finally {
                    sockets.remove(client);
                    closeQuietly(client);
                }
            }, "anyapk-store-conn");
            thread.setDaemon(true);
            thread.start();
        }
    }

    private void handle(Socket client) throws IOException {
        if (!running) return;
        client.setSoTimeout(20000);
        InputStream in = client.getInputStream();
        OutputStream out = new BufferedOutputStream(client.getOutputStream());

        if (in.read() != 5) return;
        int methodCount = in.read();
        if (methodCount < 0) return;
        byte[] methods = readN(in, methodCount);
        boolean noAuth = false;
        for (byte method : methods) {
            if (method == 0) {
                noAuth = true;
                break;
            }
        }
        if (!noAuth) {
            out.write(new byte[]{5, (byte) 0xff});
            out.flush();
            return;
        }
        out.write(new byte[]{5, 0});
        out.flush();

        if (in.read() != 5) return;
        int command = in.read();
        in.read();
        int addressType = in.read();
        Destination destination = readDestination(in, addressType);
        if (command != 1) {
            sendSocksFailure(out, 7);
            return;
        }
        String host = destination.host == null ? "" : normalizeHost(destination.host);
        if (!host.isEmpty() && isBlocked(host)) {
            sendSocksFailure(out, 2);
            return;
        }
        if (!host.isEmpty() && isStore(host)) {
            sendSocksSuccess(out);
            if (!running) return;
            serveStore(client, host, destination.port);
            return;
        }

        Socket remote = null;
        try {
            remote = connectDirect(destination);
            if (!running) return;
            sockets.add(remote);
            sendSocksSuccess(out);
            client.setSoTimeout(0);
            relay(client, remote);
        } catch (IOException e) {
            try {
                sendSocksFailure(out, 5);
            } catch (IOException ignored) {
            }
        } finally {
            if (remote != null) sockets.remove(remote);
            closeQuietly(remote);
        }
    }

    private void serveStore(Socket client, String host, int port) throws IOException {
        if (port == 80) {
            handleHttp(client, host);
            return;
        }
        SSLSocket ssl = (SSLSocket) sslContext.getSocketFactory()
                .createSocket(client, host, port, true);
        ssl.setUseClientMode(false);
        ssl.setSoTimeout(60000);
        ssl.startHandshake();
        handleHttp(ssl, host);
        ssl.close();
    }

    private void handleHttp(Socket socket, String host) throws IOException {
        InputStream in = new BufferedInputStream(socket.getInputStream());
        OutputStream out = new BufferedOutputStream(socket.getOutputStream());
        String requestLine = readLine(in);
        if (requestLine == null || requestLine.isEmpty()) return;
        String[] parts = requestLine.split(" ");
        if (parts.length < 2) {
            sendStatus(out, 400, "Bad Request", "bad request", false);
            return;
        }
        String method = parts[0].toUpperCase(Locale.ROOT);
        String path = pathOf(parts[1]);
        Map<String, String> headers = new LinkedHashMap<>();
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            String old = headers.get(name);
            headers.put(name, old == null ? value : old + ", " + value);
        }
        if ("100-continue".equalsIgnoreCase(headers.get("expect"))) {
            out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
        }
        String transfer = headers.get("transfer-encoding");
        if (transfer != null && transfer.toLowerCase(Locale.ROOT).contains("chunked")) {
            consumeChunked(in);
        } else {
            String length = headers.get("content-length");
            if (length != null) {
                try {
                    consume(in, Long.parseLong(length.trim()));
                } catch (NumberFormatException ignored) {
                }
            }
        }

        boolean head = "HEAD".equals(method);
        if (!"GET".equals(method) && !"HEAD".equals(method) && !"POST".equals(method)) {
            sendStatus(out, 405, "Method Not Allowed", "method not allowed", head);
            return;
        }
        if (path.startsWith("/apks/")) {
            if (!head && !"GET".equals(method)) {
                sendStatus(out, 405, "Method Not Allowed", "method not allowed", head);
                return;
            }
            serveApk(out, headers, head);
            return;
        }
        if (path.startsWith("/ooc_assistant/icons/")
                || ("gp-app.chujingapp.com".equals(host)
                && (path.startsWith("/icons/") || path.startsWith("/screenshots/")))) {
            if (!head && !"GET".equals(method)) {
                sendStatus(out, 405, "Method Not Allowed", "method not allowed", head);
                return;
            }
            serveIcon(out, head);
            return;
        }
        if (host.equals("analysis.chujingapp.com")) {
            sendBytes(out, 200, "OK", "application/json; charset=UTF-8", UNKNOWN_API, head);
            return;
        }
        if (host.equals("prod.chujingapp.com")
                && (path.startsWith("/ooc_assistant/api/")
                || path.startsWith("/ooc_assistant/system/"))) {
            byte[] body = path.equals("/ooc_assistant/api/app/ownerAppList") ? ownerAppList
                    : path.equals("/ooc_assistant/api/app/appListAndClassifyBySearchKey") ? appList
                    : path.equals("/ooc_assistant/api/app/appContainInformationInfo") ? detail
                    : path.equals("/ooc_assistant/api/application/config/info/getMgWhiteList")
                    ? whiteList : apiBody(path);
            sendBytes(out, 200, "OK", "application/json; charset=UTF-8", body, head);
            return;
        }
        sendStatus(out, 404, "Not Found", "not found", head);
    }

    private byte[] apiBody(String path) {
        String name = fixtureName(path);
        byte[] body = apiFiles.get(name);
        return body == null ? UNKNOWN_API : body;
    }

    private void serveIcon(OutputStream out, boolean head) throws IOException {
        if (icon == null) {
            sendStatus(out, 404, "Not Found", "not found", head);
            return;
        }
        sendBytes(out, 200, "OK", "image/png", icon, head);
    }

    private void serveApk(OutputStream out, Map<String, String> headers, boolean head)
            throws IOException {
        long total = apk.length();
        long start = 0;
        long end = total - 1;
        int status = 200;
        String range = headers.get("range");
        if (range != null) {
            if (!range.regionMatches(true, 0, "bytes=", 0, 6) || range.indexOf(',') >= 0) {
                sendRangeError(out, total, head);
                return;
            }
            String spec = range.substring(6).trim();
            int dash = spec.indexOf('-');
            if (dash < 0) {
                sendRangeError(out, total, head);
                return;
            }
            String left = spec.substring(0, dash).trim();
            String right = spec.substring(dash + 1).trim();
            try {
                if (left.isEmpty()) {
                    long suffix = Long.parseLong(right);
                    if (suffix <= 0 || total == 0) {
                        sendRangeError(out, total, head);
                        return;
                    }
                    start = Math.max(0, total - suffix);
                } else {
                    start = Long.parseLong(left);
                    if (start < 0 || start >= total) {
                        sendRangeError(out, total, head);
                        return;
                    }
                    if (!right.isEmpty()) {
                        end = Long.parseLong(right);
                        if (end < start) {
                            sendRangeError(out, total, head);
                            return;
                        }
                        if (end >= total) end = total - 1;
                    }
                }
            } catch (NumberFormatException e) {
                sendRangeError(out, total, head);
                return;
            }
            status = 206;
        }
        long length = end - start + 1;
        StringBuilder response = new StringBuilder();
        response.append(status == 206 ? "HTTP/1.1 206 Partial Content" : "HTTP/1.1 200 OK")
                .append("\r\n");
        response.append("Content-Type: ").append(meta.isXapk()
                ? "application/octet-stream" : "application/vnd.android.package-archive").append("\r\n");
        response.append("Content-Length: ").append(length).append("\r\n");
        if (status == 206) {
            response.append("Content-Range: bytes ").append(start).append("-")
                    .append(end).append("/").append(total).append("\r\n");
        }
        response.append("Accept-Ranges: bytes\r\n");
        response.append("Connection: close\r\n\r\n");
        out.write(response.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (!head && length > 0) {
            try (RandomAccessFile file = new RandomAccessFile(apk, "r")) {
                file.seek(start);
                byte[] buffer = new byte[64 * 1024];
                long remaining = length;
                while (remaining > 0) {
                    int count = file.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                    if (count < 0) break;
                    out.write(buffer, 0, count);
                    remaining -= count;
                }
            }
        }
        out.flush();
    }

    private void sendRangeError(OutputStream out, long total, boolean head) throws IOException {
        String headText = "HTTP/1.1 416 Range Not Satisfiable\r\n"
                + "Content-Range: bytes */" + total + "\r\n"
                + "Content-Length: 0\r\nConnection: close\r\n\r\n";
        out.write(headText.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private static void sendBytes(OutputStream out, int status, String reason, String type,
            byte[] body, boolean head) throws IOException {
        String header = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.ISO_8859_1));
        if (!head) out.write(body);
        out.flush();
    }

    private static void sendStatus(OutputStream out, int status, String reason, String message,
            boolean head) throws IOException {
        byte[] body = message.getBytes(StandardCharsets.UTF_8);
        String header = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: text/plain; charset=UTF-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.ISO_8859_1));
        if (!head) out.write(body);
        out.flush();
    }

    private static String pathOf(String target) {
        String path = target;
        if (path.startsWith("http://") || path.startsWith("https://")) {
            try {
                URI uri = new URI(path);
                path = uri.getRawPath();
            } catch (Exception ignored) {
            }
        }
        int query = path.indexOf('?');
        if (query >= 0) path = path.substring(0, query);
        if (path.isEmpty()) path = "/";
        while (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }

    private static String fixtureName(String path) {
        StringBuilder name = new StringBuilder();
        String raw = path.startsWith("/") ? path.substring(1) : path;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-') {
                name.append(c);
            } else {
                name.append('_');
            }
        }
        return name + ".json";
    }

    private void relay(Socket client, Socket remote) {
        Thread upward = new Thread(() -> copyDirection(client, remote), "anyapk-store-up");
        upward.setDaemon(true);
        upward.start();
        try {
            copyDirection(remote, client);
        } finally {
            closeQuietly(client);
            closeQuietly(remote);
        }
        try {
            upward.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void copyDirection(Socket from, Socket to) {
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            byte[] buffer = new byte[32 * 1024];
            int count;
            while ((count = in.read(buffer)) >= 0) {
                if (count > 0) out.write(buffer, 0, count);
            }
            try {
                to.shutdownOutput();
            } catch (IOException ignored) {
            }
        } catch (IOException e) {
            closeQuietly(from);
            closeQuietly(to);
        }
    }

    private Socket connectDirect(Destination destination) throws IOException {
        Socket socket = new Socket();
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(15000);
        InetSocketAddress address = destination.ip == null
                ? new InetSocketAddress(destination.host, destination.port)
                : new InetSocketAddress(InetAddress.getByAddress(destination.ip),
                destination.port);
        socket.connect(address, 15000);
        socket.setSoTimeout(0);
        return socket;
    }

    private static Destination readDestination(InputStream in, int addressType)
            throws IOException {
        if (addressType == 1) {
            return new Destination(null, readN(in, 4), readPort(in));
        }
        if (addressType == 4) {
            return new Destination(null, readN(in, 16), readPort(in));
        }
        if (addressType == 3) {
            int length = in.read();
            if (length < 0 || length == 0) throw new EOFException();
            String host = new String(readN(in, length), StandardCharsets.UTF_8);
            return new Destination(host, null, readPort(in));
        }
        throw new IOException("不支持的 SOCKS5 地址类型");
    }

    private static int readPort(InputStream in) throws IOException {
        int high = in.read();
        int low = in.read();
        if (high < 0 || low < 0) throw new EOFException();
        return (high << 8) | low;
    }

    private static byte[] readN(InputStream in, int count) throws IOException {
        byte[] bytes = new byte[count];
        int offset = 0;
        while (offset < count) {
            int read = in.read(bytes, offset, count - offset);
            if (read < 0) throw new EOFException();
            offset += read;
        }
        return bytes;
    }

    private static void consume(InputStream in, long count) throws IOException {
        byte[] buffer = new byte[8192];
        long remaining = count;
        while (remaining > 0) {
            int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (read < 0) throw new EOFException();
            remaining -= read;
        }
    }

    private static void consumeChunked(InputStream in) throws IOException {
        while (true) {
            String line = readLine(in);
            if (line == null) throw new EOFException();
            int semicolon = line.indexOf(';');
            if (semicolon >= 0) line = line.substring(0, semicolon);
            long size;
            try {
                size = Long.parseLong(line.trim(), 16);
            } catch (NumberFormatException e) {
                throw new IOException("无效的分块请求");
            }
            if (size == 0) {
                while ((line = readLine(in)) != null && !line.isEmpty()) {
                }
                return;
            }
            consume(in, size);
            readLine(in);
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int value;
        while ((value = in.read()) >= 0) {
            if (value == '\n') {
                byte[] bytes = line.toByteArray();
                int length = bytes.length;
                if (length > 0 && bytes[length - 1] == '\r') length--;
                return new String(bytes, 0, length, StandardCharsets.ISO_8859_1);
            }
            if (line.size() >= 65536) throw new IOException("HTTP 头部过长");
            line.write(value);
        }
        return null;
    }

    private static boolean isBlocked(String host) {
        for (String suffix : BLOCKED_DOMAINS) {
            if (host.equals(suffix) || host.endsWith("." + suffix)) return true;
        }
        return false;
    }

    private static boolean isStore(String host) {
        for (String suffix : STORE_DOMAINS) {
            if (host.equals(suffix) || host.endsWith("." + suffix)) return true;
        }
        return false;
    }

    private static String normalizeHost(String host) {
        String normalized = host.toLowerCase(Locale.ROOT);
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private static void sendSocksSuccess(OutputStream out) throws IOException {
        out.write(new byte[]{5, 0, 0, 1, 0, 0, 0, 0, 0, 0});
        out.flush();
    }

    private static void sendSocksFailure(OutputStream out, int code) throws IOException {
        out.write(new byte[]{5, (byte) code, 0, 1, 0, 0, 0, 0, 0, 0});
        out.flush();
    }

    private static void closeQuietly(ServerSocket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private static void closeQuietly(Socket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private static final class Destination {
        final String host;
        final byte[] ip;
        final int port;

        Destination(String host, byte[] ip, int port) {
            this.host = host;
            this.ip = ip;
            this.port = port;
        }
    }
}
