package dev.hsm.manager;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import javax.net.ssl.SSLContext;

/** Entry point: local HTTP + optional TLS/auth-gated remote HTTP(S) REST + SSE API, static web UI, Edge app window and tray icon. */
public final class ServerManagerMain implements TrayController.Actions {
    private static final String[] EDGE_PATHS = {
        "C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe",
        "C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe"
    };
    private static final List<String> PROXY_HEADERS = List.of(
            "X-Forwarded-For", "X-Forwarded-Host", "X-Forwarded-Proto",
            "X-Real-IP", "CF-Connecting-IP", "True-Client-IP", "Forwarded", "Via");

    private final Path home;
    private final Path webDir;
    private final Path baseDir;
    private final Path settingsFile;
    private final int port;
    private final boolean noBrowser;
    private final Object settingsLock = new Object();
    private final Object remoteLock = new Object();
    private volatile ManagerConfig config;
    private final ServerRegistry registry;
    private final ServerProvisioner provisioner;
    private final ServerProcessManager manager;
    private final RemoteAuthService remoteAuth;
    private final TlsCertManager tlsCert;
    private final TrayController tray = new TrayController();
    private final CopyOnWriteArrayList<BlockingQueue<String>> eventClients = new CopyOnWriteArrayList<>();
    private final AtomicInteger appClients = new AtomicInteger();
    private HttpServer http;
    private HttpServer remoteHttp;
    private volatile boolean remoteHttps;
    private volatile String remoteLastError = "";
    private volatile boolean topmost;

    private ServerManagerMain(Path home, int port, boolean noBrowser) {
        this.home = home;
        this.webDir = home.resolve("web");
        this.baseDir = home.getParent();
        this.settingsFile = home.resolve("manager_settings.json");
        this.port = port;
        this.noBrowser = noBrowser;
        this.config = ManagerConfig.load(home.resolve("manager_config.json"), settingsFile);
        this.registry = new ServerRegistry(home.resolve("servers.json"));
        this.provisioner = new ServerProvisioner(baseDir, config, registry);
        this.manager = new ServerProcessManager(baseDir, config, registry, provisioner);
        this.manager.setSchedulePersistCallback(this::persistSchedulesFromEngine);
        this.remoteAuth = new RemoteAuthService(home.resolve("remote_auth.json"));
        this.tlsCert = new TlsCertManager(home);
    }

    private String currentWindowTitle() {
        return config.appTitle();
    }

    private void persistSchedulesFromEngine(List<RestartSchedule> updated) {
        synchronized (settingsLock) {
            this.config = this.config.withSchedules(updated);
            ManagerConfig.saveSettings(settingsFile, this.config.appTitle(), this.config.schedules());
        }
        broadcast("status", Json.stringify(manager.fullStatus()));
    }

    public static void main(String[] args) throws Exception {
        int port = 18760;
        boolean noBrowser = false;
        boolean noTray = false;
        Path home = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--no-browser" -> noBrowser = true;
                case "--no-tray" -> noTray = true;
                case "--home" -> home = Path.of(args[++i]).toAbsolutePath().normalize();
                default -> System.err.println("unknown option: " + args[i]);
            }
        }
        if (home == null) {
            home = detectHome();
        }
        ServerManagerMain app = new ServerManagerMain(home, port, noBrowser);
        app.run(noTray || noBrowser);
    }

    private static Path detectHome() throws Exception {
        Path loc = Path.of(ServerManagerMain.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path dir = Files.isDirectory(loc) ? loc : loc.getParent();
        for (Path c = dir; c != null; c = c.getParent()) {
            if (Files.isDirectory(c.resolve("web"))) {
                return c.toAbsolutePath().normalize();
            }
        }
        return Path.of("").toAbsolutePath().normalize();
    }

    // ------------------------------------------------------------------ lifecycle

    private void run(boolean skipTray) throws Exception {
        try {
            http = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0);
        } catch (BindException ex) {
            if (alreadyRunning()) {
                System.out.println("Server Manager is already running on port " + port);
                if (!noBrowser) {
                    launchEdge("compact");
                }
                return;
            }
            throw ex;
        }
        http.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        http.createContext("/api/", ex -> handleApi(ex, false));
        http.createContext("/", ex -> handleStatic(ex, false));
        manager.startPolling();
        http.start();
        System.out.println("Server Manager for Hytale listening on http://127.0.0.1:" + port + "/ (home " + home + ")");

        try {
            reloadRemoteServer(false);
        } catch (Exception ex) {
            remoteLastError = ex.getMessage();
            System.err.println("[Remote] Failed to start remote listener: " + ex.getMessage());
        }

        if (!skipTray) {
            tray.install(this, currentWindowTitle());
        }
        if (!noBrowser) {
            launchEdge("compact");
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            tray.remove();
            stopRemoteServer();
            if (http != null) {
                http.stop(0);
            }
        }, "manager-shutdown"));
        Thread.currentThread().join();
    }

    private void stopRemoteServer() {
        synchronized (remoteLock) {
            if (remoteHttp != null) {
                remoteHttp.stop(0);
                remoteHttp = null;
            }
            remoteHttps = false;
        }
    }

    private void reloadRemoteServer(boolean forceRegenCert) {
        synchronized (remoteLock) {
            stopRemoteServer();
            remoteLastError = "";
            RemoteAuthService.RemoteConfig rc = remoteAuth.config();
            if (!rc.enabled()) {
                return;
            }
            try {
                InetAddress addr = InetAddress.getByName(rc.bindAddress());
                boolean useTls = RemoteAuthService.TLS_SELF_SIGNED.equals(rc.tlsMode());
                HttpServer srv;
                if (useTls) {
                    SSLContext ssl = tlsCert.ensureAndLoad(rc.keystorePass(), forceRegenCert);
                    HttpsServer hs = HttpsServer.create(new InetSocketAddress(addr, rc.port()), 0);
                    hs.setHttpsConfigurator(new HttpsConfigurator(ssl));
                    srv = hs;
                } else {
                    srv = HttpServer.create(new InetSocketAddress(addr, rc.port()), 0);
                }
                srv.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
                srv.createContext("/api/", ex -> handleApi(ex, true));
                srv.createContext("/", ex -> handleStatic(ex, true));
                srv.start();
                this.remoteHttp = srv;
                this.remoteHttps = useTls;
                System.out.println("Remote endpoint listening on " + (useTls ? "https" : "http") + "://" + rc.bindAddress() + ":" + rc.port() + "/");
            } catch (IOException ex) {
                remoteLastError = ex.getMessage();
                throw new ApiException(409, "リモートサーバーの起動に失敗しました (ポート " + rc.port() + "): " + ex.getMessage());
            }
        }
    }

    private boolean alreadyRunning() {
        try {
            HttpClient c = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
            HttpResponse<String> r = c.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/status"))
                    .timeout(Duration.ofSeconds(3)).build(), HttpResponse.BodyHandlers.ofString());
            return r.statusCode() == 200 && r.body().contains("\"servers\"");
        } catch (IOException ex) {
            return false;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void shutdown(boolean stopServers) {
        Thread t = new Thread(() -> {
            if (stopServers) {
                manager.stopAllAndWait(60_000);
            }
            tray.remove();
            stopRemoteServer();
            http.stop(0);
            System.exit(0);
        }, "manager-quit");
        t.start();
    }

    // ------------------------------------------------------------------ tray actions

    @Override
    public void showCompact() {
        showMode("compact");
    }

    @Override
    public void showPanel() {
        showMode("panel");
    }

    private void showMode(String mode) {
        if (appClients.get() > 0) {
            broadcast("mode", "{\"mode\":\"" + mode + "\"}");
        } else {
            launchEdge(mode);
        }
    }

    @Override
    public void openInBrowser() {
        openUrl("http://127.0.0.1:" + port + "/?mode=panel");
    }

    @Override
    public void quit(boolean stopServers) {
        shutdown(stopServers);
    }

    @Override
    public boolean hasManagedRunning() {
        return manager.anyManagedRunning();
    }

    private void launchEdge(String mode) {
        String edge = null;
        for (String p : EDGE_PATHS) {
            if (Files.isRegularFile(Path.of(p))) {
                edge = p;
                break;
            }
        }
        String url = "http://127.0.0.1:" + port + "/?mode=" + mode + "&app=1";
        if (edge == null) {
            openUrl(url);
            return;
        }
        boolean compact = mode.equals("compact");
        try {
            new ProcessBuilder(edge, "--app=" + url, "--user-data-dir=" + home.resolve("edge_profile"),
                    "--window-size=" + (compact ? "500,148" : "1180,740"),
                    "--no-first-run", "--no-default-browser-check").start();
        } catch (IOException ex) {
            System.err.println("Edge launch failed: " + ex.getMessage());
        }
    }

    private static void openUrl(String url) {
        try {
            new ProcessBuilder("rundll32.exe", "url.dll,FileProtocolHandler", url).start();
        } catch (IOException ex) {
            throw new ApiException(500, "ブラウザを開けませんでした: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------ HTTP & Auth helpers

    private static Map<String, String> query(HttpExchange ex) {
        Map<String, String> q = new LinkedHashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw != null) {
            for (String kv : raw.split("&")) {
                int i = kv.indexOf('=');
                String k = i < 0 ? kv : kv.substring(0, i);
                String v = i < 0 ? "" : kv.substring(i + 1);
                q.put(URLDecoder.decode(k, StandardCharsets.UTF_8), URLDecoder.decode(v, StandardCharsets.UTF_8));
            }
        }
        return q;
    }

    private static void addSecurityHeaders(HttpExchange ex) {
        Headers h = ex.getResponseHeaders();
        h.set("X-Content-Type-Options", "nosniff");
        h.set("X-Frame-Options", "DENY");
        h.set("Referrer-Policy", "same-origin");
    }

    private static void sendBytes(HttpExchange ex, int status, String type, byte[] body) throws IOException {
        addSecurityHeaders(ex);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        } else {
            ex.close();
        }
    }

    private static void sendJson(HttpExchange ex, int status, Object o) throws IOException {
        sendBytes(ex, status, "application/json; charset=utf-8", Json.stringify(o).getBytes(StandardCharsets.UTF_8));
    }

    private static void sendRedirect(HttpExchange ex, String location) throws IOException {
        addSecurityHeaders(ex);
        ex.getResponseHeaders().set("Location", location);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(302, -1);
        ex.close();
    }

    private static Map<String, Object> body(HttpExchange ex) throws IOException {
        byte[] raw = ex.getRequestBody().readAllBytes();
        if (raw.length == 0) {
            return new LinkedHashMap<>();
        }
        try {
            return Json.obj(Json.parse(new String(raw, StandardCharsets.UTF_8)));
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "JSONを解析できません: " + e.getMessage());
        }
    }

    private static boolean hasProxyHeaders(HttpExchange ex) {
        Headers h = ex.getRequestHeaders();
        for (String name : PROXY_HEADERS) {
            String val = h.getFirst(name);
            if (val != null && !val.isBlank()) {
                return true;
            }
        }
        return false;
    }

    private boolean localDirectOk(HttpExchange ex) {
        if (hasProxyHeaders(ex)) {
            return false;
        }
        String h = ex.getRequestHeaders().getFirst("Host");
        if (h == null) {
            return false;
        }
        return h.equals("127.0.0.1:" + port) || h.equals("localhost:" + port);
    }

    private static boolean remoteHostOk(HttpExchange ex) {
        String h = ex.getRequestHeaders().getFirst("Host");
        if (h == null || h.isBlank()) {
            return false;
        }
        for (int i = 0; i < h.length(); i++) {
            char c = h.charAt(i);
            if (c <= ' ' || c == '/' || c == '\\' || c == '@') {
                return false;
            }
        }
        return true;
    }

    private boolean isRemoteSecureRequest(HttpExchange ex) {
        if (remoteHttps) {
            return true;
        }
        InetAddress peer = ex.getRemoteAddress() != null ? ex.getRemoteAddress().getAddress() : null;
        if (peer != null && peer.isLoopbackAddress()) {
            String proto = ex.getRequestHeaders().getFirst("X-Forwarded-Proto");
            if ("https".equalsIgnoreCase(proto)) {
                return true;
            }
            String hostOnly = RemoteAuthService.hostNameOnly(ex.getRequestHeaders().getFirst("Host"));
            return "localhost".equals(hostOnly) || "127.0.0.1".equals(hostOnly);
        }
        return false;
    }

    private static String requestOrigin(HttpExchange ex, boolean isSecure) {
        String host = ex.getRequestHeaders().getFirst("Host");
        if (host == null || host.isBlank()) {
            return "";
        }
        return (isSecure ? "https://" : "http://") + host.trim();
    }

    private static String clientIp(HttpExchange ex, boolean isRemote) {
        InetAddress addr = ex.getRemoteAddress() != null ? ex.getRemoteAddress().getAddress() : null;
        String directIp = addr != null ? addr.getHostAddress() : "unknown";
        if (isRemote && addr != null && addr.isLoopbackAddress()) {
            String cf = ex.getRequestHeaders().getFirst("CF-Connecting-IP");
            if (cf != null && !cf.isBlank()) {
                return cf.trim();
            }
            String xff = ex.getRequestHeaders().getFirst("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                int comma = xff.indexOf(',');
                return (comma >= 0 ? xff.substring(0, comma) : xff).trim();
            }
        }
        return directIp;
    }

    private static Map<String, String> parseCookies(HttpExchange ex) {
        Map<String, String> map = new LinkedHashMap<>();
        List<String> headers = ex.getRequestHeaders().get("Cookie");
        if (headers == null) {
            return map;
        }
        for (String h : headers) {
            for (String part : h.split(";")) {
                int eq = part.indexOf('=');
                if (eq > 0) {
                    String k = part.substring(0, eq).trim();
                    String v = part.substring(eq + 1).trim();
                    map.put(k, v);
                }
            }
        }
        return map;
    }

    private RemoteAuthService.SessionInfo remoteSession(HttpExchange ex, boolean isSecure) {
        Map<String, String> cookies = parseCookies(ex);
        String sid = isSecure ? cookies.get("__Host-hsm_sid") : cookies.get("hsm_sid");
        if (sid == null) {
            sid = cookies.get(isSecure ? "hsm_sid" : "__Host-hsm_sid");
        }
        return remoteAuth.validateSession(sid);
    }

    private static void setSessionCookie(HttpExchange ex, String sid, boolean isSecure) {
        String name = isSecure ? "__Host-hsm_sid" : "hsm_sid";
        String val = name + "=" + sid + "; Path=/; HttpOnly; SameSite=Lax" + (isSecure ? "; Secure" : "");
        ex.getResponseHeaders().add("Set-Cookie", val);
    }

    private static void clearSessionCookie(HttpExchange ex, boolean isSecure) {
        ex.getResponseHeaders().add("Set-Cookie", "__Host-hsm_sid=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax" + (isSecure ? "; Secure" : ""));
        ex.getResponseHeaders().add("Set-Cookie", "hsm_sid=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax");
    }

    private static boolean originMatchesHost(HttpExchange ex, String origin, boolean isSecure) {
        String expected = requestOrigin(ex, isSecure);
        if (origin.equalsIgnoreCase(expected)) {
            return true;
        }
        // Allow http://localhost or https://host without explicit default port
        String normOrigin = stripDefaultPort(origin);
        String normExp = stripDefaultPort(expected);
        return normOrigin.equalsIgnoreCase(normExp);
    }

    private static String stripDefaultPort(String o) {
        if (o.startsWith("https://") && o.endsWith(":443")) {
            return o.substring(0, o.length() - 4);
        }
        if (o.startsWith("http://") && o.endsWith(":80")) {
            return o.substring(0, o.length() - 3);
        }
        return o;
    }

    private void broadcast(String event, String json) {
        String msg = "event: " + event + "\ndata: " + json + "\n\n";
        for (BlockingQueue<String> q : eventClients) {
            q.offer(msg);
        }
    }

    // ------------------------------------------------------------------ static files

    private void handleStatic(HttpExchange ex, boolean isRemote) throws IOException {
        try {
            if (isRemote) {
                if (!remoteHostOk(ex)) {
                    sendBytes(ex, 403, "text/plain; charset=utf-8", "forbidden".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                boolean isSecure = isRemoteSecureRequest(ex);
                RemoteAuthService.SessionInfo sess = remoteSession(ex, isSecure);
                String p = ex.getRequestURI().getPath();
                if (p == null || p.isEmpty()) {
                    p = "/";
                }
                if (p.equals("/auth") || p.equals("/auth.html")) {
                    p = "/auth.html";
                } else if (p.equals("/")) {
                    if (sess == null) {
                        sendRedirect(ex, "/auth");
                        return;
                    }
                    p = "/index.html";
                } else if (sess == null && !p.equals("/auth.css") && !p.equals("/auth.js")) {
                    sendBytes(ex, 401, "text/plain; charset=utf-8", "authentication required".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                serveWebFile(ex, p);
                return;
            }

            if (!localDirectOk(ex)) {
                sendBytes(ex, 403, "text/plain; charset=utf-8", "forbidden".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String p = ex.getRequestURI().getPath();
            if (p.equals("/") || p.isEmpty()) {
                p = "/index.html";
            } else if (p.equals("/auth")) {
                p = "/auth.html";
            }
            serveWebFile(ex, p);
        } finally {
            ex.close();
        }
    }

    private void serveWebFile(HttpExchange ex, String path) throws IOException {
        Path f = webDir.resolve(path.substring(1)).normalize();
        if (!f.startsWith(webDir) || !Files.isRegularFile(f)) {
            sendBytes(ex, 404, "text/plain; charset=utf-8", "not found".getBytes(StandardCharsets.UTF_8));
            return;
        }
        sendBytes(ex, 200, mime(f.getFileName().toString()), Files.readAllBytes(f));
    }

    private static String mime(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".html")) {
            return "text/html; charset=utf-8";
        }
        if (n.endsWith(".css")) {
            return "text/css; charset=utf-8";
        }
        if (n.endsWith(".js")) {
            return "text/javascript; charset=utf-8";
        }
        if (n.endsWith(".svg")) {
            return "image/svg+xml";
        }
        if (n.endsWith(".png")) {
            return "image/png";
        }
        if (n.endsWith(".json")) {
            return "application/json; charset=utf-8";
        }
        return "application/octet-stream";
    }

    // ------------------------------------------------------------------ API

    private void handleApi(HttpExchange ex, boolean isRemote) throws IOException {
        try {
            if (isRemote) {
                if (!remoteHostOk(ex)) {
                    sendJson(ex, 403, Map.of("error", "forbidden host"));
                    return;
                }
            } else if (!localDirectOk(ex)) {
                sendJson(ex, 403, Map.of("error", "forbidden host"));
                return;
            }

            String method = ex.getRequestMethod();
            String path = ex.getRequestURI().getPath();
            boolean isSecure = isRemote ? isRemoteSecureRequest(ex) : true;

            if (!method.equals("GET") && !method.equals("HEAD")) {
                String origin = ex.getRequestHeaders().getFirst("Origin");
                if (origin != null) {
                    if (isRemote) {
                        if (!originMatchesHost(ex, origin, isSecure)) {
                            sendJson(ex, 403, Map.of("error", "forbidden origin"));
                            return;
                        }
                    } else if (!origin.equals("http://127.0.0.1:" + port) && !origin.equals("http://localhost:" + port)) {
                        sendJson(ex, 403, Map.of("error", "forbidden origin"));
                        return;
                    }
                }
            }

            if (isRemote) {
                if (path.startsWith("/api/local/")) {
                    sendJson(ex, 403, Map.of("error", "この操作は現地パソコンからのみ実行できます"));
                    return;
                }
                if (handleRemoteAuthPublicApi(ex, method, path, isSecure, true)) {
                    return;
                }
                RemoteAuthService.SessionInfo sess = remoteSession(ex, isSecure);
                if (sess == null) {
                    sendJson(ex, 401, Map.of("error", "認証が必要です", "authRequired", true));
                    return;
                }
                if (path.equals("/api/remote/session") && method.equals("GET")) {
                    Map<String, Object> sr = new LinkedHashMap<>();
                    sr.put("remote", true);
                    sr.put("deviceId", sess.deviceId());
                    sr.put("deviceName", sess.deviceName());
                    sr.put("kind", sess.kind());
                    sr.put("expiresAtMs", sess.expiresAtMs());
                    sendJson(ex, 200, sr);
                    return;
                }
                if (isForbiddenFromRemote(path)) {
                    sendJson(ex, 403, Map.of("error", "この操作は現地パソコンからのみ実行できます"));
                    return;
                }
                route(ex, method, path, sess);
                return;
            }

            // Local direct endpoints
            if (path.startsWith("/api/local/remote/")) {
                handleLocalRemoteAdmin(ex, method, path);
                return;
            }
            if (handleRemoteAuthPublicApi(ex, method, path, true, false)) {
                return;
            }
            route(ex, method, path, null);
        } catch (ApiException e) {
            sendJson(ex, e.status(), Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            sendJson(ex, 400, Map.of("error", String.valueOf(e.getMessage())));
        } catch (IllegalStateException e) {
            sendJson(ex, 500, Map.of("error", String.valueOf(e.getMessage())));
        } catch (IOException e) {
            if (e.getMessage() != null && (e.getMessage().contains("Broken pipe") || e.getMessage().contains("closed")
                    || e.getMessage().contains("abort") || e.getMessage().contains("reset"))) {
                return;
            }
            throw e;
        } finally {
            ex.close();
        }
    }

    private static boolean isForbiddenFromRemote(String path) {
        return path.equals("/api/quit")
                || path.startsWith("/api/window/")
                || path.equals("/api/open-url")
                || (path.startsWith("/api/servers/") && path.endsWith("/open-folder"));
    }

    private boolean handleRemoteAuthPublicApi(HttpExchange ex, String method, String path, boolean isSecure, boolean isRemote) throws IOException {
        if (!path.startsWith("/api/remote/")) {
            return false;
        }
        String ip = clientIp(ex, isRemote);
        String host = ex.getRequestHeaders().getFirst("Host");
        String origin = requestOrigin(ex, isSecure);
        switch (path) {
            case "/api/remote/info" -> {
                if (method.equals("GET")) {
                    sendJson(ex, 200, remoteAuth.remotePublicInfo(host, isSecure));
                    return true;
                }
            }
            case "/api/remote/logout" -> {
                if (method.equals("POST")) {
                    RemoteAuthService.SessionInfo sess = remoteSession(ex, isSecure);
                    if (sess != null) {
                        remoteAuth.logoutSession(sess.sid());
                    }
                    clearSessionCookie(ex, isSecure);
                    sendJson(ex, 200, Map.of("ok", true));
                    return true;
                }
            }
            case "/api/remote/register/check" -> {
                if (method.equals("POST")) {
                    Map<String, Object> b = body(ex);
                    sendJson(ex, 200, remoteAuth.verifyPairingPreview(ip, Json.str(b, "code", "")));
                    return true;
                }
            }
            case "/api/remote/register/options" -> {
                if (method.equals("POST")) {
                    Map<String, Object> b = body(ex);
                    Map<String, Object> opts = remoteAuth.beginPasskeyRegistration(
                            ip, Json.str(b, "code", ""), Json.str(b, "deviceName", ""), host, origin, isSecure);
                    sendJson(ex, 200, opts);
                    return true;
                }
            }
            case "/api/remote/register/verify" -> {
                if (method.equals("POST")) {
                    Map<String, Object> b = body(ex);
                    RemoteAuthService.SessionInfo sess = remoteAuth.finishPasskeyRegistration(ip, Json.str(b, "code", ""), b);
                    setSessionCookie(ex, sess.sid(), isSecure);
                    sendJson(ex, 200, Map.of("ok", true, "deviceId", sess.deviceId(), "deviceName", sess.deviceName(), "kind", sess.kind()));
                    return true;
                }
            }
            case "/api/remote/register/passcode" -> {
                if (method.equals("POST")) {
                    Map<String, Object> b = body(ex);
                    RemoteAuthService.SessionInfo sess = remoteAuth.registerPasscodeDevice(
                            ip, Json.str(b, "code", ""), Json.str(b, "deviceName", ""), Json.str(b, "passcode", ""));
                    setSessionCookie(ex, sess.sid(), isSecure);
                    sendJson(ex, 200, Map.of("ok", true, "deviceId", sess.deviceId(), "deviceName", sess.deviceName(), "kind", sess.kind()));
                    return true;
                }
            }
            case "/api/remote/login/options" -> {
                if (method.equals("POST")) {
                    sendJson(ex, 200, remoteAuth.beginPasskeyLogin(ip, host, origin, isSecure));
                    return true;
                }
            }
            case "/api/remote/login/verify" -> {
                if (method.equals("POST")) {
                    RemoteAuthService.SessionInfo sess = remoteAuth.finishPasskeyLogin(ip, body(ex));
                    setSessionCookie(ex, sess.sid(), isSecure);
                    sendJson(ex, 200, Map.of("ok", true, "deviceId", sess.deviceId(), "deviceName", sess.deviceName(), "kind", sess.kind()));
                    return true;
                }
            }
            case "/api/remote/login/passcode" -> {
                if (method.equals("POST")) {
                    Map<String, Object> b = body(ex);
                    RemoteAuthService.SessionInfo sess = remoteAuth.loginWithPasscode(
                            ip, Json.str(b, "deviceName", ""), Json.str(b, "passcode", ""));
                    setSessionCookie(ex, sess.sid(), isSecure);
                    sendJson(ex, 200, Map.of("ok", true, "deviceId", sess.deviceId(), "deviceName", sess.deviceName(), "kind", sess.kind()));
                    return true;
                }
            }
            default -> { }
        }
        return false;
    }

    private void handleLocalRemoteAdmin(HttpExchange ex, String method, String path) throws IOException {
        if (path.equals("/api/local/remote/status") && method.equals("GET")) {
            Map<String, Object> st = remoteAuth.localStatus(remoteHttp != null, tlsCert);
            st.put("lastError", remoteLastError);
            sendJson(ex, 200, st);
            return;
        }
        if (path.equals("/api/local/remote/config") && method.equals("POST")) {
            remoteAuth.updateConfig(body(ex), port);
            reloadRemoteServer(false);
            Map<String, Object> st = remoteAuth.localStatus(remoteHttp != null, tlsCert);
            st.put("lastError", remoteLastError);
            sendJson(ex, 200, st);
            return;
        }
        if (path.equals("/api/local/remote/pairing")) {
            if (method.equals("POST")) {
                Map<String, Object> b = body(ex);
                Map<String, Object> p = remoteAuth.issuePairingCode(Json.str(b, "hint", ""), Json.num(b, "ttlSec", 180));
                sendJson(ex, 200, p);
                return;
            }
            if (method.equals("DELETE")) {
                remoteAuth.cancelPairingCode();
                sendJson(ex, 200, remoteAuth.pairingPublicMap());
                return;
            }
        }
        if (path.equals("/api/local/remote/revoke-all") && method.equals("POST")) {
            remoteAuth.revokeAllSessions();
            sendJson(ex, 200, remoteAuth.localStatus(remoteHttp != null, tlsCert));
            return;
        }
        if (path.equals("/api/local/remote/regen-cert") && method.equals("POST")) {
            if (remoteHttp != null && RemoteAuthService.TLS_SELF_SIGNED.equals(remoteAuth.config().tlsMode())) {
                reloadRemoteServer(true);
            } else {
                tlsCert.ensureAndLoad(remoteAuth.config().keystorePass(), true);
            }
            Map<String, Object> st = remoteAuth.localStatus(remoteHttp != null, tlsCert);
            st.put("lastError", remoteLastError);
            sendJson(ex, 200, st);
            return;
        }
        if (path.equals("/api/local/remote/cert") && method.equals("GET")) {
            if (!Files.isRegularFile(tlsCert.cerFile())) {
                tlsCert.ensureAndLoad(remoteAuth.config().keystorePass(), false);
            }
            byte[] cer = Files.readAllBytes(tlsCert.cerFile());
            addSecurityHeaders(ex);
            ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"hytale-server-manager-local.cer\"");
            sendBytes(ex, 200, "application/pkix-cert", cer);
            return;
        }
        if (path.startsWith("/api/local/remote/devices/") && method.equals("DELETE")) {
            String devId = URLDecoder.decode(path.substring("/api/local/remote/devices/".length()), StandardCharsets.UTF_8);
            remoteAuth.removeDevice(devId);
            sendJson(ex, 200, remoteAuth.localStatus(remoteHttp != null, tlsCert));
            return;
        }
        throw new ApiException(404, "unknown local remote endpoint");
    }

    private void route(HttpExchange ex, String method, String path, RemoteAuthService.SessionInfo remoteSession) throws IOException {
        Map<String, String> q = query(ex);
        boolean get = method.equals("GET");
        switch (path) {
            case "/api/status" -> {
                Map<String, Object> st = manager.fullStatus();
                st.put("remote", remoteSession != null);
                if (remoteSession != null) {
                    st.put("remoteDevice", Map.of(
                            "id", remoteSession.deviceId(),
                            "name", remoteSession.deviceName(),
                            "kind", remoteSession.kind()));
                }
                sendJson(ex, 200, st);
                return;
            }
            case "/api/java-runtimes" -> {
                if (get) {
                    sendJson(ex, 200, manager.detectJavaRuntimes());
                    return;
                }
            }
            case "/api/preview-command" -> {
                if (method.equals("POST")) {
                    Map<String, Object> b = body(ex);
                    ServerDef d = ServerDef.fromMap(b);
                    String rawJava = d.javaPath();
                    boolean javaValid = true;
                    String resolvedJava = ServerProcessManager.defaultJavaExecutable();
                    try {
                        resolvedJava = ServerProcessManager.resolveJavaExecutable(rawJava, true);
                    } catch (IOException | RuntimeException e) {
                        javaValid = false;
                        try {
                            resolvedJava = ServerProcessManager.resolveJavaExecutable(rawJava, false);
                        } catch (IOException ignored) {
                            resolvedJava = rawJava;
                        }
                    }
                    Map<String, Object> res = new LinkedHashMap<>();
                    res.put("command", ServerProcessManager.previewCommand(d));
                    res.put("resolvedJavaPath", resolvedJava);
                    res.put("javaValid", javaValid);
                    sendJson(ex, 200, res);
                    return;
                }
            }
            case "/api/settings" -> {
                if (get) {
                    Map<String, Object> res = new LinkedHashMap<>();
                    res.put("appTitle", currentWindowTitle());
                    res.put("defaultAppTitle", ManagerConfig.DEFAULT_APP_TITLE);
                    sendJson(ex, 200, res);
                    return;
                }
                if (method.equals("POST")) {
                    Map<String, Object> b = body(ex);
                    String raw = b.containsKey("appTitle") ? Json.str(b, "appTitle", "") : currentWindowTitle();
                    String stripped = raw == null ? "" : raw.replaceAll("\\p{Cntrl}", "").trim();
                    if (stripped.length() > ManagerConfig.MAX_APP_TITLE_LEN) {
                        throw new ApiException(400, "タイトルは" + ManagerConfig.MAX_APP_TITLE_LEN + "文字以内で入力してください");
                    }
                    String saved;
                    synchronized (settingsLock) {
                        saved = ManagerConfig.saveSettings(settingsFile, stripped, this.config.schedules());
                        this.config = this.config.withAppTitle(saved);
                        provisioner.setConfig(this.config);
                        manager.setConfig(this.config);
                    }
                    tray.updateTitle(saved);
                    broadcast("status", Json.stringify(manager.fullStatus()));
                    Map<String, Object> res = new LinkedHashMap<>();
                    res.put("ok", true);
                    res.put("appTitle", saved);
                    res.put("defaultAppTitle", ManagerConfig.DEFAULT_APP_TITLE);
                    sendJson(ex, 200, res);
                    return;
                }
            }
            case "/api/schedules" -> {
                if (get) {
                    sendJson(ex, 200, Map.of("schedules", manager.scheduleStatusList()));
                    return;
                }
                if (method.equals("POST")) {
                    Map<String, Object> b = body(ex);
                    RestartSchedule created = addSchedule(b);
                    Map<String, Object> res = new LinkedHashMap<>();
                    res.put("schedule", created.toMap());
                    res.put("schedules", manager.scheduleStatusList());
                    sendJson(ex, 200, res);
                    return;
                }
            }
            case "/api/events" -> {
                if (get) {
                    events(ex, remoteSession == null && "1".equals(q.get("app")));
                    return;
                }
            }
            case "/api/logs" -> {
                long since = parseLong(q.get("since"), 0);
                List<Object> out = new ArrayList<>();
                for (LogEntry e : manager.stream(q.getOrDefault("id", "")).since(since)) {
                    out.add(e.toMap());
                }
                sendJson(ex, 200, Map.of("entries", out));
                return;
            }
            case "/api/logs/stream" -> {
                logStream(ex, q);
                return;
            }
            case "/api/logs/stream-multi" -> {
                logStreamMulti(ex, q);
                return;
            }
            case "/api/logs/files" -> {
                sendJson(ex, 200, Map.of("files", manager.logFiles(q.getOrDefault("id", ""))));
                return;
            }
            case "/api/logs/file" -> {
                sendJson(ex, 200, manager.readLogFile(q.getOrDefault("id", ""), q.get("name")));
                return;
            }
            case "/api/build" -> {
                if (method.equals("POST")) {
                    sendJson(ex, 200, manager.startBuild());
                    return;
                }
            }
            case "/api/start-all" -> {
                manager.startAll();
                sendJson(ex, 200, manager.fullStatus());
                return;
            }
            case "/api/stop-all" -> {
                manager.stopAll();
                sendJson(ex, 200, manager.fullStatus());
                return;
            }
            case "/api/restart-all" -> {
                if (method.equals("POST")) {
                    Map<String, Object> b = body(ex);
                    List<String> ids = new ArrayList<>();
                    for (Object o : Json.list(b.get("ids"))) {
                        if (o != null) {
                            String t = String.valueOf(o).trim();
                            if (!t.isEmpty()) {
                                ids.add(t);
                            }
                        }
                    }
                    int stagger = Json.num(b, "staggerSeconds", 0);
                    boolean pendingOnly = Json.bool(b, "pendingOnly", false);
                    Map<String, Object> r = manager.restartAll(ids, stagger, pendingOnly);
                    Map<String, Object> res = new LinkedHashMap<>(manager.fullStatus());
                    res.put("restartResult", r);
                    sendJson(ex, 200, res);
                    return;
                }
            }
            case "/api/window/topmost" -> {
                Map<String, Object> b = body(ex);
                topmost = Json.bool(b, "on", !topmost);
                WindowTools.setTopmost(currentWindowTitle(), topmost);
                sendJson(ex, 200, Map.of("topmost", topmost));
                return;
            }
            case "/api/window/resize" -> {
                Map<String, Object> b = body(ex);
                int w = Math.max(300, Math.min(3000, Json.num(b, "w", 500)));
                int h = Math.max(100, Math.min(2000, Json.num(b, "h", 148)));
                WindowTools.resizeInner(currentWindowTitle(), w, h);
                sendJson(ex, 200, Map.of("ok", true));
                return;
            }
            case "/api/open-url" -> {
                String url = Json.str(body(ex), "url", "");
                if (!url.startsWith("https://") && !url.startsWith("http://127.0.0.1")) {
                    throw new ApiException(400, "https のURLのみ開けます");
                }
                openUrl(url);
                sendJson(ex, 200, Map.of("ok", true));
                return;
            }
            case "/api/ui/mode" -> {
                String mode = Json.str(body(ex), "mode", "panel");
                showMode(mode.equals("compact") ? "compact" : "panel");
                sendJson(ex, 200, Map.of("ok", true));
                return;
            }
            case "/api/quit" -> {
                boolean stop = Json.bool(body(ex), "stopAll", false);
                sendJson(ex, 200, Map.of("ok", true));
                shutdown(stop);
                return;
            }
            case "/api/servers" -> {
                if (get) {
                    List<Object> out = new ArrayList<>();
                    for (ServerDef d : registry.all()) {
                        out.add(manager.status(d));
                    }
                    sendJson(ex, 200, Map.of("servers", out));
                    return;
                }
                if (method.equals("POST")) {
                    Map<String, Object> b = body(ex);
                    ServerDef d = registry.add(b);
                    Map<String, Object> res = new LinkedHashMap<>();
                    if (Json.bool(b, "provision", false)) {
                        try {
                            res.put("provision", provisioner.provision(d));
                        } catch (IOException e) {
                            res.put("provisionError", e.getMessage());
                        }
                    }
                    res.put("server", manager.status(d));
                    sendJson(ex, 200, res);
                    return;
                }
            }
            default -> { }
        }
        if (path.startsWith("/api/schedules/")) {
            String[] parts = path.substring("/api/schedules/".length()).split("/");
            String schedId = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
            if (parts.length == 1) {
                if (method.equals("PUT")) {
                    RestartSchedule updated = updateSchedule(schedId, body(ex));
                    Map<String, Object> res = new LinkedHashMap<>();
                    res.put("schedule", updated.toMap());
                    res.put("schedules", manager.scheduleStatusList());
                    sendJson(ex, 200, res);
                    return;
                }
                if (method.equals("DELETE")) {
                    removeSchedule(schedId);
                    sendJson(ex, 200, Map.of("removed", schedId, "schedules", manager.scheduleStatusList()));
                    return;
                }
            } else if (parts.length == 2 && method.equals("POST")) {
                switch (parts[1]) {
                    case "run" -> sendJson(ex, 200, manager.runScheduleNow(schedId));
                    case "cancel" -> sendJson(ex, 200, manager.cancelScheduleCountdown(schedId));
                    default -> throw new ApiException(404, "unknown schedule action");
                }
                return;
            }
        }
        if (path.startsWith("/api/servers/")) {
            String[] parts = path.substring("/api/servers/".length()).split("/");
            String id = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
            if (parts.length == 1) {
                if (method.equals("PUT")) {
                    if (manager.isRunningAny(id)) {
                        Map<String, Object> b = body(ex);
                        ServerDef old = registry.get(id);
                        if (old != null && (b.containsKey("folder") && !Json.str(b, "folder", "").equals(old.folder())
                                || b.containsKey("port") && Json.num(b, "port", old.port()) != old.port())) {
                            throw new ApiException(409, "稼働中のサーバーのフォルダ/ポートは変更できません");
                        }
                        sendJson(ex, 200, manager.status(registry.update(id, b)));
                    } else {
                        sendJson(ex, 200, manager.status(registry.update(id, body(ex))));
                    }
                    return;
                }
                if (method.equals("DELETE")) {
                    if (manager.isRunningAny(id)) {
                        throw new ApiException(409, "稼働中のサーバーは削除できません。先に停止してください");
                    }
                    ServerDef d = registry.remove(id);
                    sendJson(ex, 200, Map.of("removed", d.id(), "note", "設定のみ削除しました (フォルダ/ワールドは残ります)"));
                    return;
                }
                if (get) {
                    ServerDef d = registry.get(id);
                    if (d == null) {
                        throw new ApiException(404, "サーバーが見つかりません");
                    }
                    sendJson(ex, 200, manager.status(d));
                    return;
                }
            } else if (parts.length == 2) {
                if (parts[1].equals("config")) {
                    if (get) {
                        sendJson(ex, 200, manager.readServerConfig(id));
                        return;
                    }
                    if (method.equals("PUT") || method.equals("POST")) {
                        sendJson(ex, 200, manager.writeServerConfig(id, body(ex)));
                        return;
                    }
                }
                if (method.equals("POST")) {
                    switch (parts[1]) {
                        case "start" -> sendJson(ex, 200, manager.start(id));
                        case "stop" -> sendJson(ex, 200, manager.stop(id));
                        case "restart" -> sendJson(ex, 200, manager.restart(id));
                        case "cancel-auto-restart" -> sendJson(ex, 200, manager.cancelAutoRestart(id));
                        case "auth-dismiss" -> sendJson(ex, 200, manager.dismissAuth(id));
                        case "command" -> {
                            manager.sendCommand(id, Json.str(body(ex), "command", ""));
                            sendJson(ex, 200, Map.of("ok", true));
                        }
                        case "open-folder" -> {
                            manager.openFolder(id);
                            sendJson(ex, 200, Map.of("ok", true));
                        }
                        case "provision" -> {
                            ServerDef d = registry.get(id);
                            if (d == null) {
                                throw new ApiException(404, "サーバーが見つかりません");
                            }
                            if (manager.isRunningAny(id)) {
                                throw new ApiException(409, "稼働中のサーバーはセットアップできません");
                            }
                            try {
                                Map<String, Object> r = provisioner.provision(d);
                                r.put("server", manager.status(d));
                                sendJson(ex, 200, r);
                            } catch (IOException e) {
                                throw new ApiException(500, "セットアップに失敗: " + e.getMessage());
                            }
                        }
                        default -> throw new ApiException(404, "unknown action");
                    }
                    return;
                }
            }
        }
        throw new ApiException(404, "not found: " + method + " " + path);
    }

    private RestartSchedule addSchedule(Map<String, Object> input) {
        synchronized (settingsLock) {
            List<RestartSchedule> list = new ArrayList<>(this.config.schedules());
            RestartSchedule parsed = RestartSchedule.fromMap(input);
            String id = parsed.id();
            if (id.isEmpty()) {
                id = nextScheduleId(list);
            }
            for (RestartSchedule existing : list) {
                if (existing.id().equals(id)) {
                    throw new ApiException(400, "同じIDのスケジュールが既に存在します: " + id);
                }
            }
            RestartSchedule created = parsed.withId(id);
            list.add(created);
            saveSchedulesLocked(list);
            return created;
        }
    }

    private RestartSchedule updateSchedule(String schedId, Map<String, Object> input) {
        synchronized (settingsLock) {
            List<RestartSchedule> list = new ArrayList<>(this.config.schedules());
            int idx = -1;
            RestartSchedule old = null;
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).id().equals(schedId)) {
                    old = list.get(i);
                    idx = i;
                    break;
                }
            }
            if (old == null) {
                throw new ApiException(404, "スケジュールが見つかりません: " + schedId);
            }
            Map<String, Object> merged = old.toMap();
            for (Map.Entry<String, Object> e : input.entrySet()) {
                merged.put(e.getKey(), e.getValue());
            }
            merged.put("id", schedId);
            RestartSchedule updated = RestartSchedule.fromMap(merged);
            list.set(idx, updated);
            saveSchedulesLocked(list);
            return updated;
        }
    }

    private void removeSchedule(String schedId) {
        synchronized (settingsLock) {
            List<RestartSchedule> list = new ArrayList<>(this.config.schedules());
            boolean removed = list.removeIf(s -> s.id().equals(schedId));
            if (!removed) {
                throw new ApiException(404, "スケジュールが見つかりません: " + schedId);
            }
            saveSchedulesLocked(list);
        }
    }

    private void saveSchedulesLocked(List<RestartSchedule> list) {
        ManagerConfig.saveSettings(settingsFile, this.config.appTitle(), list);
        this.config = this.config.withSchedules(list);
        provisioner.setConfig(this.config);
        manager.setConfig(this.config);
        broadcast("status", Json.stringify(manager.fullStatus()));
    }

    private static String nextScheduleId(List<RestartSchedule> existing) {
        for (int n = 1; n < 1000; n++) {
            String candidate = "sched-" + n;
            boolean used = false;
            for (RestartSchedule s : existing) {
                if (s.id().equals(candidate)) {
                    used = true;
                    break;
                }
            }
            if (!used) {
                return candidate;
            }
        }
        return "sched-" + System.currentTimeMillis();
    }

    private static long parseLong(String s, long def) {
        try {
            return s == null ? def : Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    // ------------------------------------------------------------------ SSE

    private static void startSse(HttpExchange ex) throws IOException {
        addSecurityHeaders(ex);
        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.getResponseHeaders().set("X-Accel-Buffering", "no");
        ex.sendResponseHeaders(200, 0);
    }

    private void logStream(HttpExchange ex, Map<String, String> q) throws IOException {
        LogStream ls = manager.stream(q.getOrDefault("id", ""));
        long since = parseLong(q.get("since"), 0);
        String lastId = ex.getRequestHeaders().getFirst("Last-Event-ID");
        if (lastId != null) {
            since = Math.max(since, parseLong(lastId, 0));
        }
        BlockingQueue<LogEntry> queue = new LinkedBlockingQueue<>(10_000);
        Consumer<LogEntry> listener = queue::offer;
        ls.subscribe(listener);
        try {
            startSse(ex);
            OutputStream os = ex.getResponseBody();
            long last = since;
            for (LogEntry e : ls.since(since)) {
                writeEntry(os, e);
                last = e.seq();
            }
            os.flush();
            while (true) {
                LogEntry e = queue.poll(15, TimeUnit.SECONDS);
                if (e == null) {
                    os.write(": ping\n\n".getBytes(StandardCharsets.UTF_8));
                } else if (e.seq() > last) {
                    writeEntry(os, e);
                    last = e.seq();
                }
                os.flush();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            // client disconnected
        } finally {
            ls.unsubscribe(listener);
        }
    }

    private static void writeEntry(OutputStream os, LogEntry e) throws IOException {
        String s = "id: " + e.seq() + "\ndata: " + Json.stringify(e.toMap()) + "\n\n";
        os.write(s.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeTaggedEntry(OutputStream os, String serverId, LogEntry e) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("serverId", serverId);
        m.putAll(e.toMap());
        String s = "data: " + Json.stringify(m) + "\n\n";
        os.write(s.getBytes(StandardCharsets.UTF_8));
    }

    private void logStreamMulti(HttpExchange ex, Map<String, String> q) throws IOException {
        String rawIds = q.getOrDefault("ids", "");
        LinkedHashSet<String> idSet = new LinkedHashSet<>();
        for (String token : rawIds.split(",")) {
            String trimmed = token.trim();
            if (!trimmed.isEmpty()) {
                idSet.add(trimmed);
                if (idSet.size() >= 12) {
                    break;
                }
            }
        }
        if (idSet.isEmpty()) {
            throw new ApiException(400, "ids parameter is required");
        }

        record TaggedLog(String serverId, LogEntry entry) {
        }

        BlockingQueue<TaggedLog> queue = new LinkedBlockingQueue<>(20_000);
        Map<String, LogStream> streams = new LinkedHashMap<>();
        Map<String, Consumer<LogEntry>> subs = new LinkedHashMap<>();
        for (String id : idSet) {
            LogStream ls = manager.stream(id);
            Consumer<LogEntry> listener = e -> queue.offer(new TaggedLog(id, e));
            streams.put(id, ls);
            subs.put(id, listener);
            ls.subscribe(listener);
        }

        try {
            startSse(ex);
            OutputStream os = ex.getResponseBody();
            Map<String, Long> lastSeq = new HashMap<>();
            for (Map.Entry<String, LogStream> se : streams.entrySet()) {
                String id = se.getKey();
                List<LogEntry> snapshot = se.getValue().since(0);
                int start = Math.max(0, snapshot.size() - 300);
                long last = 0L;
                for (int i = start; i < snapshot.size(); i++) {
                    LogEntry e = snapshot.get(i);
                    writeTaggedEntry(os, id, e);
                    last = e.seq();
                }
                lastSeq.put(id, last);
            }
            os.flush();
            while (true) {
                TaggedLog item = queue.poll(20, TimeUnit.SECONDS);
                if (item == null) {
                    os.write(": keepalive\n\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                } else {
                    long prev = lastSeq.getOrDefault(item.serverId(), 0L);
                    if (item.entry().seq() > prev) {
                        writeTaggedEntry(os, item.serverId(), item.entry());
                        lastSeq.put(item.serverId(), item.entry().seq());
                        os.flush();
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            // client disconnected
        } finally {
            for (Map.Entry<String, Consumer<LogEntry>> sub : subs.entrySet()) {
                LogStream ls = streams.get(sub.getKey());
                if (ls != null) {
                    ls.unsubscribe(sub.getValue());
                }
            }
        }
    }

    private void events(HttpExchange ex, boolean app) throws IOException {
        BlockingQueue<String> queue = new LinkedBlockingQueue<>(100);
        eventClients.add(queue);
        if (app) {
            appClients.incrementAndGet();
        }
        try {
            startSse(ex);
            OutputStream os = ex.getResponseBody();
            os.write(": connected\n\n".getBytes(StandardCharsets.UTF_8));
            os.flush();
            while (true) {
                String m = queue.poll(15, TimeUnit.SECONDS);
                os.write((m == null ? ": ping\n\n" : m).getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            // client disconnected
        } finally {
            eventClients.remove(queue);
            if (app) {
                appClients.decrementAndGet();
            }
        }
    }
}
