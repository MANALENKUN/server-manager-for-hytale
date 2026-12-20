package dev.hsm.manager;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
import java.lang.management.ManagementFactory;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Starts/stops managed Hytale servers, detects external ones, runs scheduled/crash restarts and keeps live status + logs. */
public final class ServerProcessManager {
    public enum State { OFFLINE, STARTING, ONLINE, AUTH_NEEDED, STOPPING, ERROR, EXTERNAL }

    public static final String BUILD_STREAM = "__build__";
    private static final long CRASH_WINDOW_MS = 600_000L;
    private static final Pattern ANSI = Pattern.compile("\u001B\\[[0-9;?]*[ -/]*[@-~]");
    private static final Pattern LEVEL = Pattern.compile("^\\[\\d{4}/\\d\\d/\\d\\d \\d\\d:\\d\\d:\\d\\d\\s+([A-Za-z]+)\\]");
    private static final Pattern TRACE = Pattern.compile("^(\\s+at |\\s*Caused by|[\\w.$]+(Exception|Error)\\b)");
    private static final Pattern AUTH_URL = Pattern.compile("https://oauth\\.accounts\\.hytale\\.com/oauth2/device/verify[^\\s\"'<>]*");
    private static final Pattern AUTH_OK = Pattern.compile(
            "(?i)authentication successful|successfully authenticated|session restored from stored credentials|successfully created game session|mode:\\s*oauth_|status:\\s*authenticated");
    private static final Pattern BIND = Pattern.compile("--bind(?:=|\\s+)(\\S+)");
    private static final String[] AUTH_FAIL = {
        "No server tokens configured", "HTTP 403", "invalid_grant", "serverAuthUnavailable"
    };

    /** Runtime state of one server. */
    private static final class Rt {
        final String id;
        final LogStream log = new LogStream(2000);
        final ArrayDeque<Long> crashTimes = new ArrayDeque<>();
        volatile State state = State.OFFLINE;
        volatile Process proc;
        volatile BufferedWriter stdin;
        volatile long pid;
        volatile long startedAtMs;
        volatile long ramMb;
        volatile double cpuPct;
        long cpuPrevPid;
        long cpuPrevNanos = -1;
        long cpuPrevAtNanos;
        volatile String authUrl;
        volatile boolean booted;
        volatile boolean authNeeded;
        volatile boolean stopRequested;
        volatile boolean restartAfterStop;
        volatile boolean external;
        volatile boolean tailRunning;
        volatile List<String> pending = List.of();
        long gen;
        ScheduledFuture<?> autoRestartFuture;
        volatile long autoRestartAtMs;
        volatile int crashStreak;

        Rt(String id) {
            this.id = id;
        }

        boolean managedAlive() {
            Process p = proc;
            return p != null && p.isAlive();
        }

        /** Forgets the CPU baseline so the next sample starts clean (PID change / process stop). */
        void resetCpu() {
            cpuPct = 0.0;
            cpuPrevPid = 0;
            cpuPrevNanos = -1;
            cpuPrevAtNanos = 0;
        }
    }

    /** Runtime tracking state for one RestartSchedule rule. */
    private static final class SchedRt {
        String signature = "";
        long nextRunAtMs;
        boolean warningSentInitial;
        boolean warningSent10s;
        long lastExecAtMs;
        String lastStatus = "";
    }

    private static final int CPU_CORES = Math.max(1, Runtime.getRuntime().availableProcessors());
    private static final com.sun.management.OperatingSystemMXBean OS_BEAN =
            ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean b ? b : null;
    private volatile double hostCpuPct;

    private final Path baseDir;
    private volatile ManagerConfig config;
    private final ServerRegistry registry;
    private final ServerProvisioner provisioner;
    private final Map<String, Rt> runtimes = new ConcurrentHashMap<>();
    private final Map<String, SchedRt> schedStates = new ConcurrentHashMap<>();
    private final Map<String, Boolean> mismatchCache = new ConcurrentHashMap<>();
    private final LogStream buildLog = new LogStream(2000);
    private final long managerStartedAtMs = System.currentTimeMillis();
    private volatile Consumer<List<RestartSchedule>> schedulePersistCallback;
    private volatile boolean buildRunning;
    private volatile int buildExit = Integer.MIN_VALUE;
    private volatile long buildStartedMs;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "manager-poller");
        t.setDaemon(true);
        return t;
    });

    public ServerProcessManager(Path baseDir, ManagerConfig config, ServerRegistry registry, ServerProvisioner provisioner) {
        this.baseDir = baseDir;
        this.config = config;
        this.registry = registry;
        this.provisioner = provisioner;
        syncSchedules(config.schedules());
    }

    public void setSchedulePersistCallback(Consumer<List<RestartSchedule>> callback) {
        this.schedulePersistCallback = callback;
    }

    public void setConfig(ManagerConfig config) {
        this.config = config;
        syncSchedules(config.schedules());
    }

    public void startPolling() {
        pollOnce();
        scheduler.scheduleWithFixedDelay(this::pollOnce, 4, 4, TimeUnit.SECONDS);
        sampleCpu();
        scheduler.scheduleWithFixedDelay(this::sampleCpu, 2, 2, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(this::tickSchedules, 1, 1, TimeUnit.SECONDS);
    }

    private Rt rt(String id) {
        return runtimes.computeIfAbsent(id, Rt::new);
    }

    public LogStream stream(String id) {
        if (BUILD_STREAM.equals(id)) {
            return buildLog;
        }
        if (registry.get(id) == null) {
            throw new ApiException(404, "サーバーが見つかりません: " + id);
        }
        return rt(id).log;
    }

    private ServerDef def(String id) {
        ServerDef d = registry.get(id);
        if (d == null) {
            throw new ApiException(404, "サーバーが見つかりません: " + id);
        }
        return d;
    }

    // ---------------------------------------------------------------- command helpers & java detection

    /** Splits a shell-style argument string into tokens, respecting single/double quotes. */
    public static List<String> splitArgs(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        StringBuilder cur = new StringBuilder();
        boolean inToken = false;
        char quote = 0;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (quote != 0) {
                if (c == '\\' && quote == '"' && i + 1 < raw.length()) {
                    char next = raw.charAt(i + 1);
                    if (next == '"' || next == '\\') {
                        cur.append(next);
                        i++;
                        continue;
                    }
                }
                if (c == quote) {
                    quote = 0;
                } else {
                    cur.append(c);
                }
                continue;
            }
            if (c == '"' || c == '\'') {
                quote = c;
                inToken = true;
            } else if (Character.isWhitespace(c)) {
                if (inToken) {
                    out.add(cur.toString());
                    cur.setLength(0);
                    inToken = false;
                }
            } else {
                cur.append(c);
                inToken = true;
            }
        }
        if (inToken) {
            out.add(cur.toString());
        }
        return out;
    }

    public static String defaultJavaExecutable() {
        return Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
    }

    public static String resolveJavaExecutable(String configuredJavaPath, boolean validateExists) throws IOException {
        String raw = configuredJavaPath == null ? "" : configuredJavaPath.trim();
        if (raw.isEmpty()) {
            String def = defaultJavaExecutable();
            if (validateExists && !Files.isRegularFile(Path.of(def))) {
                throw new IOException("既定の Java 実行ファイルが見つかりません: " + def);
            }
            return def;
        }
        Path p = Path.of(raw);
        if (Files.isDirectory(p)) {
            Path bin = p.resolve("bin").resolve("java.exe");
            if (Files.isRegularFile(bin)) {
                p = bin;
            }
        }
        if (validateExists && !Files.isRegularFile(p)) {
            throw new IOException("指定された Java が見つかりません: " + p);
        }
        return p.toString();
    }

    private static boolean hasFlag(List<String> args, String flag) {
        String eq = flag + "=";
        for (String a : args) {
            if (a.equals(flag) || a.startsWith(eq)) {
                return true;
            }
        }
        return false;
    }

    public static List<String> buildLaunchCommand(ServerDef d, String javaExe) {
        List<String> cmd = new ArrayList<>();
        cmd.add(javaExe);
        cmd.add("-Xms" + d.minRamMb() + "M");
        cmd.add("-Xmx" + d.maxRamMb() + "M");
        cmd.addAll(splitArgs(d.jvmArgs()));
        cmd.add("-jar");
        cmd.add("HytaleServer.jar");
        List<String> extra = splitArgs(d.serverArgs());
        if (!hasFlag(extra, "--assets")) {
            cmd.add("--assets");
            cmd.add("Assets.zip");
        }
        if (d.allowOp() && !hasFlag(extra, "--allow-op")) {
            cmd.add("--allow-op");
        }
        if (!hasFlag(extra, "--bind")) {
            cmd.add("--bind");
            cmd.add("[::]:" + d.port());
        }
        cmd.addAll(extra);
        return cmd;
    }

    public static String formatCommandForBat(List<String> cmd) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cmd.size(); i++) {
            if (i > 0) {
                sb.append(' ');
            }
            String a = cmd.get(i);
            boolean needQuote = a.isEmpty() || a.indexOf(' ') >= 0 || a.indexOf('\t') >= 0 || a.indexOf('"') >= 0;
            if (!needQuote) {
                sb.append(a);
            } else {
                sb.append('"').append(a.replace("\"", "\\\"")).append('"');
            }
        }
        return sb.toString();
    }

    public static String previewCommand(ServerDef d) {
        String java;
        try {
            java = resolveJavaExecutable(d.javaPath(), false);
        } catch (IOException ex) {
            java = d.javaPath().isBlank() ? defaultJavaExecutable() : d.javaPath();
        }
        return formatCommandForBat(buildLaunchCommand(d, java));
    }

    public Map<String, Object> detectJavaRuntimes() {
        List<Path> candidates = new ArrayList<>();
        String defJava = defaultJavaExecutable();
        candidates.add(Path.of(defJava));

        String javaHome = System.getenv("JAVA_HOME");
        if (javaHome != null && !javaHome.isBlank()) {
            candidates.add(Path.of(javaHome.trim(), "bin", "java.exe"));
        }

        List<Path> roots = new ArrayList<>();
        for (String env : List.of("ProgramFiles", "ProgramFiles(x86)")) {
            String v = System.getenv(env);
            if (v != null && !v.isBlank()) {
                roots.add(Path.of(v));
            }
        }
        String localApp = System.getenv("LOCALAPPDATA");
        if (localApp != null && !localApp.isBlank()) {
            roots.add(Path.of(localApp, "Programs"));
        }
        List<String> vendors = List.of("Eclipse Adoptium", "Java", "Microsoft", "Zulu", "Amazon Corretto", "BellSoft", "Semeru", "Temurin");
        for (Path root : roots) {
            for (String vendor : vendors) {
                Path vDir = root.resolve(vendor);
                if (!Files.isDirectory(vDir)) {
                    continue;
                }
                candidates.add(vDir.resolve("bin").resolve("java.exe"));
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(vDir)) {
                    for (Path sub : ds) {
                        if (Files.isDirectory(sub)) {
                            candidates.add(sub.resolve("bin").resolve("java.exe"));
                        }
                    }
                } catch (IOException ignored) {
                    // ignore unreadable vendor folder
                }
            }
        }

        String pathEnv = System.getenv("PATH");
        if (pathEnv != null) {
            for (String entry : pathEnv.split(java.io.File.pathSeparator)) {
                if (!entry.isBlank()) {
                    try {
                        candidates.add(Path.of(entry.trim(), "java.exe"));
                    } catch (RuntimeException ignored) {
                        // ignore invalid PATH entry
                    }
                }
            }
        }

        Set<String> seen = new LinkedHashSet<>();
        List<Object> list = new ArrayList<>();
        String defNorm = normalizePathKey(Path.of(defJava));
        for (Path c : candidates) {
            try {
                Path norm = c.toAbsolutePath().normalize();
                if (!Files.isRegularFile(norm)) {
                    continue;
                }
                String key = normalizePathKey(norm);
                if (!seen.add(key)) {
                    continue;
                }
                Map<String, Object> item = describeJava(norm, key.equals(defNorm));
                list.add(item);
            } catch (RuntimeException ignored) {
                // ignore malformed path
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("defaultJavaPath", defJava);
        out.put("runtimes", list);
        return out;
    }

    private static String normalizePathKey(Path p) {
        try {
            return p.toRealPath().toString().toLowerCase(Locale.ROOT);
        } catch (IOException ex) {
            return p.toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT);
        }
    }

    private static Map<String, Object> describeJava(Path javaExe, boolean isDefault) {
        String version = "";
        String vendor = "";
        Path bin = javaExe.getParent();
        Path home = bin != null ? bin.getParent() : null;
        if (home != null) {
            Path rel = home.resolve("release");
            if (Files.isRegularFile(rel)) {
                try {
                    for (String line : Files.readAllLines(rel, StandardCharsets.UTF_8)) {
                        if (line.startsWith("JAVA_VERSION=")) {
                            version = unquote(line.substring("JAVA_VERSION=".length()));
                        } else if (line.startsWith("IMPLEMENTOR=")) {
                            vendor = unquote(line.substring("IMPLEMENTOR=".length()));
                        }
                    }
                } catch (IOException ignored) {
                    // ignore
                }
            }
        }
        StringBuilder label = new StringBuilder();
        if (!version.isEmpty()) {
            label.append("Java ").append(version);
        } else if (home != null) {
            label.append(home.getFileName().toString());
        } else {
            label.append(javaExe.getFileName().toString());
        }
        if (!vendor.isEmpty()) {
            label.append(" (").append(vendor).append(")");
        }
        if (isDefault) {
            label.append(" [マネージャー実行中]");
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", javaExe.toString());
        m.put("version", version);
        m.put("vendor", vendor);
        m.put("isDefault", isDefault);
        m.put("label", label.toString());
        return m;
    }

    private static String unquote(String s) {
        String t = s.trim();
        if (t.length() >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
            return t.substring(1, t.length() - 1);
        }
        return t;
    }

    // ---------------------------------------------------------------- status

    public Map<String, Object> status(ServerDef d) {
        Rt r = rt(d.id());
        Map<String, Object> m = d.toMap();
        boolean prov = provisioner.isProvisioned(d);
        State s = r.state;
        long now = System.currentTimeMillis();
        boolean running = r.managedAlive() || r.external;
        boolean autoPending = !running && r.autoRestartAtMs > now && r.autoRestartFuture != null && !r.autoRestartFuture.isDone();
        m.put("provisioned", prov);
        m.put("hasConfig", provisioner.hasConfig(d));
        m.put("state", s.name());
        m.put("managed", r.managedAlive());
        m.put("external", r.external);
        m.put("pid", running ? r.pid : 0);
        m.put("ramMb", running ? r.ramMb : 0);
        m.put("cpuPct", running ? r.cpuPct : 0.0);
        m.put("uptimeSec", running && r.startedAtMs > 0 ? Math.max(0, (now - r.startedAtMs) / 1000) : 0);
        m.put("authUrl", r.authUrl);
        m.put("authNeeded", r.authNeeded || s == State.AUTH_NEEDED);
        m.put("pending", r.pending);
        m.put("folderPath", provisioner.serverDir(d).toString());
        m.put("commandPreview", previewCommand(d));
        m.put("autoRestartPending", autoPending);
        m.put("autoRestartAtMs", autoPending ? r.autoRestartAtMs : 0L);
        m.put("crashStreak", r.crashStreak);
        return m;
    }

    public Map<String, Object> fullStatus() {
        List<Object> list = new ArrayList<>();
        int up = 0;
        double fleetCpu = 0.0;
        List<ServerDef> defs = registry.all();
        for (ServerDef d : defs) {
            Map<String, Object> m = status(d);
            String st = Json.str(m, "state", "");
            if (st.equals("ONLINE") || st.equals("EXTERNAL") || st.equals("AUTH_NEEDED")) {
                up++;
            }
            if (m.get("cpuPct") instanceof Double c) {
                fleetCpu += c;
            }
            list.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("servers", list);
        out.put("running", up);
        out.put("total", defs.size());
        out.put("cpuCores", CPU_CORES);
        out.put("hostCpuPct", hostCpuPct);
        out.put("fleetCpuPct", round1(Math.min(100.0, fleetCpu)));
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("running", buildRunning);
        b.put("exitCode", buildExit == Integer.MIN_VALUE ? null : buildExit);
        b.put("startedAt", buildStartedMs);
        out.put("build", b);
        Path modDir = config.resolveModDir(baseDir);
        Path buildDir = buildDir();
        out.put("appTitle", config.appTitle());
        out.put("buildAvailable", config.buildAvailable(baseDir));
        out.put("buildLabel", config.buildLabel());
        out.put("quickCommands", config.quickCommands());
        out.put("baseDir", baseDir.toString());
        out.put("modDir", modDir != null ? modDir.toString() : "");
        out.put("modBuildDir", buildDir != null ? buildDir.toString() : "");
        out.put("defaultJavaPath", defaultJavaExecutable());
        out.put("schedules", scheduleStatusList());
        out.put("nextPort", registry.nextFreePort());
        out.put("now", System.currentTimeMillis());
        return out;
    }

    public boolean anyManagedRunning() {
        for (Rt r : runtimes.values()) {
            if (r.managedAlive()) {
                return true;
            }
        }
        return false;
    }

    public boolean isRunningAny(String id) {
        Rt r = rt(id);
        return r.managedAlive() || r.external;
    }

    // ---------------------------------------------------------------- server config.json

    public Map<String, Object> readServerConfig(String id) {
        ServerDef d = def(id);
        Path cfgPath = provisioner.configFile(d);
        boolean exists = Files.isRegularFile(cfgPath);
        String rawJson;
        String parseError = null;
        Map<String, Object> map = null;
        if (exists) {
            try {
                rawJson = Files.readString(cfgPath, StandardCharsets.UTF_8);
                Object parsed = Json.parse(rawJson);
                if (parsed instanceof Map<?, ?>) {
                    map = Json.obj(parsed);
                    rawJson = Json.pretty(map);
                } else {
                    parseError = "config.json のルートが JSON オブジェクトではありません";
                }
            } catch (IOException ex) {
                throw new ApiException(500, "config.json の読み込みに失敗: " + ex.getMessage());
            } catch (RuntimeException ex) {
                try {
                    rawJson = Files.readString(cfgPath, StandardCharsets.UTF_8);
                } catch (IOException io) {
                    rawJson = "";
                }
                parseError = ex.getMessage();
            }
        } else {
            map = provisioner.defaultConfigMap(d);
            rawJson = Json.pretty(map);
        }

        Map<String, Object> fields = extractConfigFields(map != null ? map : provisioner.defaultConfigMap(d));
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("serverId", d.id());
        res.put("exists", exists);
        res.put("running", isRunningAny(id));
        res.put("path", cfgPath.toString());
        res.put("parseError", parseError);
        res.put("fields", fields);
        res.put("rawJson", rawJson);
        return res;
    }

    private static Map<String, Object> extractConfigFields(Map<String, Object> map) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("ServerName", Json.str(map, "ServerName", ""));
        fields.put("MOTD", Json.str(map, "MOTD", ""));
        fields.put("Password", Json.str(map, "Password", ""));
        fields.put("MaxPlayers", Json.num(map, "MaxPlayers", 20));
        fields.put("MaxViewRadius", Json.num(map, "MaxViewRadius", 16));
        Map<String, Object> defaults = Json.obj(map.get("Defaults"));
        fields.put("World", Json.str(defaults, "World", "default"));
        fields.put("GameMode", Json.str(defaults, "GameMode", "Adventure"));
        fields.put("HardcoreMode", Json.str(defaults, "HardcoreMode", "None"));
        fields.put("RequireJoinPermission", Json.bool(map, "RequireJoinPermission", false));
        fields.put("DisplayTmpTagsInStrings", Json.bool(map, "DisplayTmpTagsInStrings", false));
        Object fbRaw = map.get("FallbackServer");
        boolean fbEnabled = fbRaw instanceof Map<?, ?>;
        Map<String, Object> fb = fbEnabled ? Json.obj(fbRaw) : Map.of();
        fields.put("FallbackEnabled", fbEnabled);
        fields.put("FallbackHost", Json.str(fb, "Host", "127.0.0.1"));
        fields.put("FallbackPort", Json.num(fb, "Port", 5520));
        return fields;
    }

    public Map<String, Object> writeServerConfig(String id, Map<String, Object> input) {
        ServerDef d = def(id);
        Path cfgPath = provisioner.configFile(d);
        Map<String, Object> root;
        if (input.get("rawJson") instanceof String rawJson) {
            Object parsed;
            try {
                parsed = Json.parse(rawJson);
            } catch (RuntimeException ex) {
                throw new ApiException(400, "JSON構文エラー: " + ex.getMessage());
            }
            if (!(parsed instanceof Map<?, ?>)) {
                throw new ApiException(400, "config.json のルートは JSON オブジェクト ({...}) である必要があります");
            }
            root = Json.obj(parsed);
        } else if (input.get("fields") instanceof Map<?, ?> rawFields) {
            Map<String, Object> fields = Json.obj(rawFields);
            if (Files.isRegularFile(cfgPath)) {
                try {
                    Object parsed = Json.parse(Files.readString(cfgPath, StandardCharsets.UTF_8));
                    if (!(parsed instanceof Map<?, ?>)) {
                        throw new ApiException(400, "既存の config.json がオブジェクト形式ではないため「JSON直接編集」から修正してください");
                    }
                    root = Json.obj(parsed);
                } catch (IOException ex) {
                    throw new ApiException(500, "既存 config.json の読み込みに失敗: " + ex.getMessage());
                } catch (RuntimeException ex) {
                    throw new ApiException(400, "既存 config.json に構文エラーがあるため「JSON直接編集」から修正してください: " + ex.getMessage());
                }
            } else {
                root = provisioner.defaultConfigMap(d);
            }
            applyConfigFields(root, fields);
        } else {
            throw new ApiException(400, "fields または rawJson を指定してください");
        }

        try {
            Path parent = cfgPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = cfgPath.resolveSibling("config.json.tmp");
            Files.writeString(tmp, Json.pretty(root), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, cfgPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicEx) {
                Files.move(tmp, cfgPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            throw new ApiException(500, "config.json の保存に失敗: " + ex.getMessage());
        }

        Map<String, Object> res = readServerConfig(id);
        res.put("saved", true);
        res.put("restartRequired", isRunningAny(id));
        return res;
    }

    private static void applyConfigFields(Map<String, Object> root, Map<String, Object> fields) {
        if (fields.containsKey("ServerName")) {
            root.put("ServerName", Json.str(fields, "ServerName", ""));
        }
        if (fields.containsKey("MOTD")) {
            root.put("MOTD", Json.str(fields, "MOTD", ""));
        }
        if (fields.containsKey("Password")) {
            root.put("Password", Json.str(fields, "Password", ""));
        }
        if (fields.containsKey("MaxPlayers")) {
            int maxP = Json.num(fields, "MaxPlayers", 20);
            if (maxP < 1 || maxP > 10000) {
                throw new ApiException(400, "MaxPlayers は 1〜10000 の範囲で指定してください");
            }
            root.put("MaxPlayers", maxP);
        }
        if (fields.containsKey("MaxViewRadius")) {
            int radius = Json.num(fields, "MaxViewRadius", 16);
            if (radius < 1 || radius > 128) {
                throw new ApiException(400, "MaxViewRadius は 1〜128 の範囲で指定してください");
            }
            root.put("MaxViewRadius", radius);
        }
        if (fields.containsKey("RequireJoinPermission")) {
            root.put("RequireJoinPermission", Json.bool(fields, "RequireJoinPermission", false));
        }
        if (fields.containsKey("DisplayTmpTagsInStrings")) {
            root.put("DisplayTmpTagsInStrings", Json.bool(fields, "DisplayTmpTagsInStrings", false));
        }
        Map<String, Object> defaults = root.get("Defaults") instanceof Map<?, ?>
                ? Json.obj(root.get("Defaults"))
                : new LinkedHashMap<>();
        if (fields.containsKey("World")) {
            String w = Json.str(fields, "World", "default").trim();
            defaults.put("World", w.isEmpty() ? "default" : w);
        }
        if (fields.containsKey("GameMode")) {
            String gm = Json.str(fields, "GameMode", "Adventure").trim();
            defaults.put("GameMode", gm.isEmpty() ? "Adventure" : gm);
        }
        if (fields.containsKey("HardcoreMode")) {
            String hc = Json.str(fields, "HardcoreMode", "None").trim();
            defaults.put("HardcoreMode", hc.isEmpty() ? "None" : hc);
        }
        root.put("Defaults", defaults);

        if (fields.containsKey("FallbackEnabled")) {
            boolean fbEnabled = Json.bool(fields, "FallbackEnabled", false);
            if (fbEnabled) {
                Map<String, Object> fb = root.get("FallbackServer") instanceof Map<?, ?>
                        ? Json.obj(root.get("FallbackServer"))
                        : new LinkedHashMap<>();
                String host = Json.str(fields, "FallbackHost", "127.0.0.1").trim();
                int port = Json.num(fields, "FallbackPort", 5520);
                if (host.isEmpty()) {
                    throw new ApiException(400, "FallbackServer の Host を入力してください");
                }
                if (port < 1 || port > 65535) {
                    throw new ApiException(400, "FallbackServer の Port は 1〜65535 の範囲で指定してください");
                }
                fb.put("Host", host);
                fb.put("Port", port);
                root.put("FallbackServer", fb);
            } else {
                root.remove("FallbackServer");
            }
        }
    }

    // ---------------------------------------------------------------- start / stop / crash auto-restart

    private static void cancelAutoRestartLocked(Rt r) {
        if (r.autoRestartFuture != null) {
            r.autoRestartFuture.cancel(false);
            r.autoRestartFuture = null;
        }
        r.autoRestartAtMs = 0L;
    }

    public Map<String, Object> cancelAutoRestart(String id) {
        ServerDef d = def(id);
        Rt r = rt(id);
        synchronized (r) {
            r.gen++;
            boolean had = r.autoRestartAtMs > 0 || (r.autoRestartFuture != null && !r.autoRestartFuture.isDone());
            cancelAutoRestartLocked(r);
            if (had) {
                r.log.add("INFO", "[Manager] 自動再起動の待機をキャンセルしました");
            }
        }
        return status(d);
    }

    public Map<String, Object> start(String id) {
        ServerDef d = def(id);
        Rt r = rt(id);
        synchronized (r) {
            if (r.managedAlive()) {
                throw new ApiException(409, "既に起動しています");
            }
            if (r.external) {
                throw new ApiException(409, "外部で起動中のサーバーです (管理下では起動できません)");
            }
            if (!provisioner.isProvisioned(d)) {
                throw new ApiException(409, "未セットアップです。先に「セットアップ」を実行してください");
            }
            r.gen++;
            cancelAutoRestartLocked(r);
            try {
                startLocked(d, r);
            } catch (IOException ex) {
                r.state = State.ERROR;
                r.log.add("ERROR", "[Manager] 起動に失敗: " + ex.getMessage());
                throw new ApiException(500, "起動に失敗: " + ex.getMessage());
            }
        }
        return status(d);
    }

    private void startLocked(ServerDef d, Rt r) throws IOException {
        Path dir = provisioner.serverDir(d);
        applyPending(d, r);
        String java = resolveJavaExecutable(d.javaPath(), true);
        List<String> cmd = buildLaunchCommand(d, java);
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true);
        r.log.add("INFO", "[Manager] 起動 (" + Path.of(java).getFileName() + "): " + formatCommandForBat(cmd.subList(1, cmd.size())));
        Process p = pb.start();
        r.proc = p;
        r.stdin = new BufferedWriter(new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8));
        r.pid = p.pid();
        r.startedAtMs = System.currentTimeMillis();
        r.state = State.STARTING;
        r.booted = false;
        r.authNeeded = false;
        r.authUrl = null;
        r.stopRequested = false;
        r.restartAfterStop = false;
        Thread t = new Thread(() -> pump(d, r, p), "server-" + d.id());
        t.setDaemon(true);
        t.start();
    }

    private void pump(ServerDef d, Rt r, Process p) {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                ingest(r, line, true);
            }
        } catch (IOException ex) {
            r.log.add("WARN", "[Manager] ログ読み取り終了: " + ex.getMessage());
        }
        int code;
        try {
            code = p.waitFor();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            code = -1;
        }
        onExit(d, r, code);
    }

    private void onExit(ServerDef d, Rt r, int code) {
        boolean stopped;
        boolean restart;
        long exitGen;
        synchronized (r) {
            stopped = r.stopRequested;
            restart = r.restartAfterStop;
            r.stopRequested = false;
            r.restartAfterStop = false;
            r.proc = null;
            r.stdin = null;
            r.pid = 0;
            r.ramMb = 0;
            r.resetCpu();
            r.authUrl = null;
            r.booted = false;
            r.authNeeded = false;
            exitGen = r.gen;
        }

        if (!stopped && code == 8) {
            r.state = State.STARTING;
            r.log.add("INFO", "[Manager] 再起動要求 (終了コード 8) を検出。2秒後に再起動します");
            scheduler.schedule(() -> restartQuietly(d.id(), exitGen), 2, TimeUnit.SECONDS);
            return;
        }
        if (restart) {
            r.state = State.STARTING;
            r.log.add("INFO", "[Manager] 再起動を続行します (終了コード " + code + ")");
            scheduler.schedule(() -> restartQuietly(d.id(), exitGen), 1500, TimeUnit.MILLISECONDS);
            return;
        }
        if (stopped || code == 0) {
            synchronized (r) {
                r.crashTimes.clear();
                r.crashStreak = 0;
            }
            r.state = State.OFFLINE;
            r.log.add("INFO", "[Manager] サーバーが停止しました (終了コード " + code + ")");
            return;
        }

        r.state = State.ERROR;
        ServerDef latest = registry.get(d.id());
        if (latest != null && latest.autoRestart()) {
            long now = System.currentTimeMillis();
            int streak;
            int maxRetries = latest.autoRestartMaxRetries();
            synchronized (r) {
                while (!r.crashTimes.isEmpty() && now - r.crashTimes.peekFirst() > CRASH_WINDOW_MS) {
                    r.crashTimes.removeFirst();
                }
                r.crashTimes.addLast(now);
                r.crashStreak = r.crashTimes.size();
                streak = r.crashStreak;
            }
            if (maxRetries > 0 && streak > maxRetries) {
                r.log.add("ERROR", "[Manager] 異常終了 (終了コード " + code + ")。直近10分間に " + maxRetries
                        + " 回を超えて連続クラッシュしたため自動再起動を停止しました");
                return;
            }
            int delaySec = latest.autoRestartDelaySec();
            synchronized (r) {
                if (r.gen != exitGen) {
                    return;
                }
                cancelAutoRestartLocked(r);
                r.autoRestartAtMs = now + delaySec * 1000L;
                r.autoRestartFuture = scheduler.schedule(() -> restartQuietly(d.id(), exitGen), delaySec, TimeUnit.SECONDS);
            }
            String limitSuffix = maxRetries > 0 ? (" / 上限 " + maxRetries + " 回") : "";
            r.log.add("WARN", "[Manager] 異常終了 (終了コード " + code + ")。" + delaySec
                    + "秒後に自動再起動します (直近クラッシュ " + streak + " 回目" + limitSuffix + ")");
            return;
        }

        r.log.add("ERROR", "[Manager] サーバーが異常終了しました (終了コード " + code + ")");
    }

    private void restartQuietly(String id, long expectedGen) {
        ServerDef d = registry.get(id);
        if (d == null) {
            return;
        }
        Rt r = rt(id);
        synchronized (r) {
            if (r.gen != expectedGen) {
                return;
            }
            r.autoRestartAtMs = 0L;
            r.autoRestartFuture = null;
            if (r.managedAlive() || r.external || !provisioner.isProvisioned(d)) {
                return;
            }
            r.gen++;
            try {
                startLocked(d, r);
            } catch (IOException ex) {
                r.state = State.ERROR;
                r.log.add("ERROR", "[Manager] 再起動に失敗: " + ex.getMessage());
            }
        }
    }

    public Map<String, Object> stop(String id) {
        ServerDef d = def(id);
        Rt r = rt(id);
        synchronized (r) {
            r.gen++;
            cancelAutoRestartLocked(r);
            r.restartAfterStop = false;
            if (r.external && !r.managedAlive()) {
                throw new ApiException(409, "外部で起動したサーバーは管理画面から停止できません。そのサーバーのコンソールで /stop を実行してください");
            }
            Process p = r.proc;
            if (p != null && p.isAlive()) {
                beginStopLocked(r, p);
            } else if (r.state == State.STARTING || r.state == State.STOPPING) {
                r.state = State.OFFLINE;
            }
        }
        return status(d);
    }

    private void beginStopLocked(Rt r, Process p) {
        if (r.stopRequested) {
            return;
        }
        r.stopRequested = true;
        r.state = State.STOPPING;
        r.log.add("INFO", "[Manager] 停止要求を送信します (/stop)");
        writeStdin(r, "/stop");
        Thread t = new Thread(() -> {
            try {
                if (!p.waitFor(12, TimeUnit.SECONDS)) {
                    writeStdin(r, "stop");
                    if (!p.waitFor(35, TimeUnit.SECONDS)) {
                        r.log.add("WARN", "[Manager] 応答がないためプロセスを終了します");
                        p.destroy();
                        if (!p.waitFor(10, TimeUnit.SECONDS)) {
                            p.destroyForcibly();
                        }
                    }
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }, "stop-watchdog-" + r.id);
        t.setDaemon(true);
        t.start();
    }

    public Map<String, Object> restart(String id) {
        ServerDef d = def(id);
        Rt r = rt(id);
        synchronized (r) {
            if (r.managedAlive()) {
                r.gen++;
                cancelAutoRestartLocked(r);
                r.restartAfterStop = true;
                beginStopLocked(r, r.proc);
                return status(d);
            }
        }
        return start(id);
    }

    public Map<String, Object> dismissAuth(String id) {
        ServerDef d = def(id);
        Rt r = rt(id);
        synchronized (r) {
            r.authNeeded = false;
            r.authUrl = null;
            if (r.managedAlive() && r.state == State.AUTH_NEEDED) {
                r.state = r.booted ? State.ONLINE : State.STARTING;
            }
        }
        return status(d);
    }

    public void startAll() {
        for (ServerDef d : registry.all()) {
            Rt r = rt(d.id());
            if (!r.managedAlive() && !r.external && provisioner.isProvisioned(d)) {
                try {
                    start(d.id());
                } catch (ApiException ex) {
                    r.log.add("WARN", "[Manager] " + ex.getMessage());
                }
            }
        }
    }

    public void stopAll() {
        for (Rt r : runtimes.values()) {
            synchronized (r) {
                r.gen++;
                cancelAutoRestartLocked(r);
                r.restartAfterStop = false;
                Process p = r.proc;
                if (p != null && p.isAlive()) {
                    beginStopLocked(r, p);
                }
            }
        }
    }

    public Map<String, Object> restartAll(List<String> targetIds, int staggerSeconds, boolean pendingOnly) {
        Set<String> filter = (targetIds == null || targetIds.isEmpty()) ? null : new LinkedHashSet<>(targetIds);
        List<ServerDef> targets = new ArrayList<>();
        for (ServerDef d : registry.all()) {
            if (filter != null && !filter.contains(d.id())) {
                continue;
            }
            Rt r = rt(d.id());
            if (!r.managedAlive()) {
                continue;
            }
            if (pendingOnly && computePending(d).isEmpty()) {
                continue;
            }
            targets.add(d);
        }
        int stagger = Math.max(0, Math.min(600, staggerSeconds));
        List<String> queuedIds = new ArrayList<>();
        for (int i = 0; i < targets.size(); i++) {
            ServerDef d = targets.get(i);
            queuedIds.add(d.id());
            int delay = i * stagger;
            if (delay <= 0) {
                try {
                    restart(d.id());
                } catch (ApiException ex) {
                    rt(d.id()).log.add("WARN", "[Manager] " + ex.getMessage());
                }
            } else {
                rt(d.id()).log.add("INFO", "[Manager] 一括順次再起動を予約しました (" + delay + "秒後)");
                scheduler.schedule(() -> {
                    try {
                        if (rt(d.id()).managedAlive()) {
                            restart(d.id());
                        }
                    } catch (ApiException ex) {
                        rt(d.id()).log.add("WARN", "[Manager] " + ex.getMessage());
                    }
                }, delay, TimeUnit.SECONDS);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", queuedIds.size());
        out.put("serverIds", queuedIds);
        out.put("staggerSeconds", stagger);
        return out;
    }

    /** Stops every manager-spawned server and waits for them. External servers are never touched. */
    public void stopAllAndWait(long timeoutMs) {
        stopAll();
        long end = System.currentTimeMillis() + timeoutMs;
        while (anyManagedRunning() && System.currentTimeMillis() < end) {
            try {
                Thread.sleep(250);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    public void sendCommand(String id, String text) {
        def(id);
        Rt r = rt(id);
        String cmd = text == null ? "" : text.strip();
        if (cmd.isEmpty()) {
            throw new ApiException(400, "コマンドが空です");
        }
        synchronized (r) {
            if (!r.managedAlive()) {
                throw new ApiException(409, r.external
                        ? "外部で起動したサーバーにはコマンドを送れません (管理画面から起動すると送信できます)"
                        : "サーバーが起動していません");
            }
            r.log.add("CMD", "> " + cmd);
            String bare = cmd.startsWith("/") ? cmd.substring(1) : cmd;
            if (bare.equalsIgnoreCase("stop")) {
                r.gen++;
                cancelAutoRestartLocked(r);
                r.restartAfterStop = false;
                r.stopRequested = true;
                r.state = State.STOPPING;
            }
            writeStdin(r, cmd);
        }
    }

    private void writeStdin(Rt r, String line) {
        BufferedWriter w = r.stdin;
        if (w == null) {
            return;
        }
        synchronized (w) {
            try {
                w.write(line);
                w.write("\n");
                w.flush();
            } catch (IOException ex) {
                r.log.add("WARN", "[Manager] コマンド送信に失敗: " + ex.getMessage());
            }
        }
    }

    // ---------------------------------------------------------------- scheduled restarts

    private static String scheduleSignature(RestartSchedule s) {
        return String.join("|", s.id(), String.valueOf(s.enabled()), s.kind(), s.time(),
                String.valueOf(s.intervalMinutes()));
    }

    private void syncSchedules(List<RestartSchedule> list) {
        long now = System.currentTimeMillis();
        Set<String> keep = new LinkedHashSet<>();
        for (RestartSchedule s : list) {
            keep.add(s.id());
            SchedRt st = schedStates.computeIfAbsent(s.id(), k -> new SchedRt());
            String sig = scheduleSignature(s);
            if (!sig.equals(st.signature)) {
                st.signature = sig;
                st.warningSentInitial = false;
                st.warningSent10s = false;
                st.nextRunAtMs = s.enabled() ? s.computeNextRunAtMs(now, managerStartedAtMs) : 0L;
            } else if (s.enabled() && st.nextRunAtMs <= 0L) {
                st.nextRunAtMs = s.computeNextRunAtMs(now, managerStartedAtMs);
            } else if (!s.enabled()) {
                st.nextRunAtMs = 0L;
                st.warningSentInitial = false;
                st.warningSent10s = false;
            }
        }
        schedStates.keySet().retainAll(keep);
    }

    public List<Object> scheduleStatusList() {
        long now = System.currentTimeMillis();
        List<Object> out = new ArrayList<>();
        for (RestartSchedule s : config.schedules()) {
            SchedRt st = schedStates.get(s.id());
            Map<String, Object> m = s.toMap();
            long nextAt = (s.enabled() && st != null) ? st.nextRunAtMs : 0L;
            long warnRemSec = 0L;
            boolean warningActive = false;
            if (s.enabled() && nextAt > now && s.warnSeconds() > 0 && st != null
                    && (st.warningSentInitial || now >= nextAt - s.warnSeconds() * 1000L)) {
                warningActive = true;
                warnRemSec = Math.max(1L, (nextAt - now + 999L) / 1000L);
            }
            m.put("nextRunAtMs", nextAt);
            m.put("warningActive", warningActive);
            m.put("countdownSec", warnRemSec);
            m.put("lastExecAtMs", st != null ? st.lastExecAtMs : s.lastRunAtMs());
            m.put("lastStatus", st != null ? st.lastStatus : "");
            out.add(m);
        }
        return out;
    }

    private void tickSchedules() {
        try {
            List<RestartSchedule> list = config.schedules();
            if (list.isEmpty()) {
                return;
            }
            long now = System.currentTimeMillis();
            boolean changed = false;
            List<RestartSchedule> updatedList = new ArrayList<>(list.size());
            for (RestartSchedule s : list) {
                if (!s.enabled()) {
                    updatedList.add(s);
                    continue;
                }
                SchedRt st = schedStates.computeIfAbsent(s.id(), k -> new SchedRt());
                if (st.nextRunAtMs <= 0L) {
                    st.nextRunAtMs = s.computeNextRunAtMs(now, managerStartedAtMs);
                }
                long remMs = st.nextRunAtMs - now;
                long warnLeadMs = s.warnSeconds() * 1000L;
                if (warnLeadMs > 0 && remMs > 0 && remMs <= warnLeadMs) {
                    if (!st.warningSentInitial) {
                        st.warningSentInitial = true;
                        int sec = (int) Math.max(1L, (remMs + 500L) / 1000L);
                        sendScheduleWarning(s, sec);
                        st.lastStatus = "事前通知送信 (" + sec + "秒前)";
                    }
                    if (s.warnSeconds() >= 25 && !st.warningSent10s && remMs <= 10_500L) {
                        st.warningSent10s = true;
                        int sec = (int) Math.max(1L, (remMs + 500L) / 1000L);
                        sendScheduleWarning(s, sec);
                    }
                }
                if (remMs <= 0) {
                    executeSchedule(s, st, now);
                    RestartSchedule nextDef = s.withLastRunAtMs(now);
                    st.warningSentInitial = false;
                    st.warningSent10s = false;
                    st.nextRunAtMs = nextDef.computeNextRunAtMs(now + 1000L, now);
                    updatedList.add(nextDef);
                    changed = true;
                } else {
                    updatedList.add(s);
                }
            }
            if (changed) {
                this.config = this.config.withSchedules(updatedList);
                Consumer<List<RestartSchedule>> cb = schedulePersistCallback;
                if (cb != null) {
                    cb.accept(updatedList);
                }
            }
        } catch (RuntimeException ex) {
            System.err.println("[Scheduler] " + ex);
        }
    }

    private List<ServerDef> resolveScheduleTargets(RestartSchedule s, boolean includeStoppedIfConfigured) {
        List<ServerDef> targets = new ArrayList<>();
        boolean selected = RestartSchedule.TARGET_SELECTED.equals(s.targetMode());
        Set<String> idSet = selected ? new LinkedHashSet<>(s.serverIds()) : Set.of();
        for (ServerDef d : registry.all()) {
            if (selected && !idSet.contains(d.id())) {
                continue;
            }
            Rt r = rt(d.id());
            if (r.managedAlive()) {
                targets.add(d);
            } else if (selected && includeStoppedIfConfigured && !s.onlyIfRunning()
                    && !r.external && provisioner.isProvisioned(d)) {
                targets.add(d);
            }
        }
        return targets;
    }

    private void sendScheduleWarning(RestartSchedule s, int sec) {
        String tpl = s.warnCommand();
        List<ServerDef> running = resolveScheduleTargets(s, false);
        for (ServerDef d : running) {
            Rt r = rt(d.id());
            r.log.add("INFO", "[Manager] スケジュール「" + s.name() + "」: " + sec + "秒後に再起動します");
            if (!tpl.isBlank()) {
                String cmd = tpl.replace("{sec}", String.valueOf(sec)).replace("{name}", s.name());
                synchronized (r) {
                    if (r.managedAlive()) {
                        writeStdin(r, cmd);
                    }
                }
            }
        }
    }

    private void executeSchedule(RestartSchedule s, SchedRt st, long now) {
        List<ServerDef> targets = resolveScheduleTargets(s, true);
        st.lastExecAtMs = now;
        if (targets.isEmpty()) {
            st.lastStatus = "スキップ (稼働中サーバーなし)";
            return;
        }
        int stagger = s.staggerSeconds();
        for (int i = 0; i < targets.size(); i++) {
            ServerDef d = targets.get(i);
            int delay = i * stagger;
            if (delay <= 0) {
                triggerScheduleTarget(d, s.name());
            } else {
                rt(d.id()).log.add("INFO", "[Manager] スケジュール「" + s.name() + "」を " + delay + "秒後に順次実行します");
                scheduler.schedule(() -> triggerScheduleTarget(d, s.name()), delay, TimeUnit.SECONDS);
            }
        }
        st.lastStatus = "実行済み (" + targets.size() + "台)";
    }

    private void triggerScheduleTarget(ServerDef d, String schedName) {
        Rt r = rt(d.id());
        try {
            if (r.managedAlive()) {
                r.log.add("INFO", "[Manager] スケジュール「" + schedName + "」により再起動します");
                restart(d.id());
            } else if (!r.external && provisioner.isProvisioned(d)) {
                r.log.add("INFO", "[Manager] スケジュール「" + schedName + "」により起動します");
                start(d.id());
            }
        } catch (ApiException ex) {
            r.log.add("WARN", "[Manager] スケジュール実行失敗: " + ex.getMessage());
        }
    }

    public Map<String, Object> runScheduleNow(String scheduleId) {
        RestartSchedule found = null;
        int idx = -1;
        List<RestartSchedule> list = new ArrayList<>(config.schedules());
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id().equals(scheduleId)) {
                found = list.get(i);
                idx = i;
                break;
            }
        }
        if (found == null) {
            throw new ApiException(404, "スケジュールが見つかりません: " + scheduleId);
        }
        long now = System.currentTimeMillis();
        SchedRt st = schedStates.computeIfAbsent(found.id(), k -> new SchedRt());
        executeSchedule(found, st, now);
        RestartSchedule updated = found.withLastRunAtMs(now);
        list.set(idx, updated);
        st.warningSentInitial = false;
        st.warningSent10s = false;
        st.nextRunAtMs = updated.enabled() ? updated.computeNextRunAtMs(now + 1000L, now) : 0L;
        this.config = this.config.withSchedules(list);
        Consumer<List<RestartSchedule>> cb = schedulePersistCallback;
        if (cb != null) {
            cb.accept(list);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("status", st.lastStatus);
        res.put("schedules", scheduleStatusList());
        return res;
    }

    public Map<String, Object> cancelScheduleCountdown(String scheduleId) {
        RestartSchedule found = null;
        for (RestartSchedule s : config.schedules()) {
            if (s.id().equals(scheduleId)) {
                found = s;
                break;
            }
        }
        if (found == null) {
            throw new ApiException(404, "スケジュールが見つかりません: " + scheduleId);
        }
        SchedRt st = schedStates.computeIfAbsent(found.id(), k -> new SchedRt());
        long now = System.currentTimeMillis();
        long base = Math.max(now, st.nextRunAtMs) + 60_000L;
        st.warningSentInitial = false;
        st.warningSent10s = false;
        st.nextRunAtMs = found.enabled() ? found.computeNextRunAtMs(base, now) : 0L;
        st.lastStatus = "今回の定期再起動をスキップしました";
        for (ServerDef d : resolveScheduleTargets(found, false)) {
            rt(d.id()).log.add("INFO", "[Manager] スケジュール「" + found.name() + "」の今回分がキャンセルされました");
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("schedules", scheduleStatusList());
        return res;
    }

    // ---------------------------------------------------------------- pending jars

    private List<String> pluginJarNames(ServerDef d) {
        List<String> names = new ArrayList<>();
        if (!config.sharedAssetsJar().isBlank()) {
            names.add(config.sharedAssetsJar());
        }
        String profileJar = config.profileJar(d.profile());
        if (profileJar != null) {
            names.add(profileJar);
        }
        return names;
    }

    private Path buildDir() {
        Path modDir = config.resolveModDir(baseDir);
        return modDir == null ? null : modDir.resolve("build");
    }

    private List<String> computePending(ServerDef d) {
        List<String> out = new ArrayList<>();
        Path bd = buildDir();
        if (bd == null || !provisioner.isProvisioned(d)) {
            return out;
        }
        Path mods = provisioner.serverDir(d).resolve("mods");
        for (String name : pluginJarNames(d)) {
            Path pend = bd.resolve(name + ".pending");
            Path dst = mods.resolve(name);
            if (Files.isRegularFile(pend)) {
                if (differs(pend, dst)) {
                    out.add(name);
                }
            } else if (!Files.isRegularFile(dst) && Files.isRegularFile(bd.resolve(name))) {
                out.add(name);
            }
        }
        return out;
    }

    private boolean differs(Path a, Path b) {
        try {
            if (!Files.isRegularFile(b)) {
                return true;
            }
            String key = a + "|" + Files.size(a) + "|" + Files.getLastModifiedTime(a).toMillis()
                    + "|" + b + "|" + Files.size(b) + "|" + Files.getLastModifiedTime(b).toMillis();
            Boolean c = mismatchCache.get(key);
            if (c != null) {
                return c;
            }
            boolean diff = Files.mismatch(a, b) != -1L;
            if (mismatchCache.size() > 200) {
                mismatchCache.clear();
            }
            mismatchCache.put(key, diff);
            return diff;
        } catch (IOException ex) {
            return false;
        }
    }

    private void applyPending(ServerDef d, Rt r) {
        Path mods = provisioner.serverDir(d).resolve("mods");
        try {
            Files.createDirectories(mods);
        } catch (IOException ex) {
            return;
        }
        for (String legacy : config.legacyRemoveJars()) {
            Path legacyPath = mods.resolve(legacy);
            try {
                if (Files.deleteIfExists(legacyPath)) {
                    r.log.add("INFO", "[Manager] 旧JARを削除: mods\\" + legacy);
                }
            } catch (IOException ex) {
                r.log.add("WARN", "[Manager] 旧JARを削除できませんでした: " + ex.getMessage());
            }
        }
        Path bd = buildDir();
        if (bd != null) {
            for (String name : computePending(d)) {
                Path pend = bd.resolve(name + ".pending");
                Path src = Files.isRegularFile(pend) ? pend : bd.resolve(name);
                if (!Files.isRegularFile(src)) {
                    continue;
                }
                Path dst = mods.resolve(name);
                try {
                    Files.deleteIfExists(dst);
                    Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                    r.log.add("INFO", "[Manager] 保留中の更新を適用: mods\\" + name);
                } catch (IOException ex) {
                    r.log.add("WARN", "[Manager] " + name + " を適用できませんでした (他のサーバーが使用中の可能性): " + ex.getMessage());
                }
            }
        }
        r.pending = computePending(d);
    }

    private void refreshAllPending() {
        for (ServerDef d : registry.all()) {
            rt(d.id()).pending = computePending(d);
        }
    }

    // ---------------------------------------------------------------- log ingestion

    private void ingest(Rt r, String raw, boolean affectState) {
        String line = ANSI.matcher(raw).replaceAll("");
        if (line.isBlank()) {
            return;
        }
        r.log.add(levelOf(line), line);
        Matcher um = AUTH_URL.matcher(line);
        if (um.find()) {
            r.authUrl = um.group().replaceAll("[.,;)\\]]+$", "");
            r.authNeeded = true;
            if (affectState && r.state != State.STOPPING) {
                r.state = State.AUTH_NEEDED;
            }
        }
        for (String p : AUTH_FAIL) {
            if (line.contains(p)) {
                r.authNeeded = true;
                if (affectState && (r.state == State.STARTING || r.state == State.ONLINE)) {
                    r.state = State.AUTH_NEEDED;
                }
                break;
            }
        }
        if (AUTH_OK.matcher(line).find()) {
            r.authNeeded = false;
            r.authUrl = null;
            if (affectState && r.state == State.AUTH_NEEDED) {
                r.state = r.booted ? State.ONLINE : State.STARTING;
            }
        }
        if (line.contains("Hytale Server Booted!")) {
            r.booted = true;
            if (affectState && (r.state == State.STARTING || r.state == State.AUTH_NEEDED)) {
                r.state = r.authNeeded ? State.AUTH_NEEDED : State.ONLINE;
            }
        }
    }

    private static String levelOf(String line) {
        Matcher m = LEVEL.matcher(line);
        if (m.find()) {
            return switch (m.group(1).toUpperCase()) {
                case "WARN", "WARNING" -> "WARN";
                case "ERROR", "SEVERE" -> "ERROR";
                case "FINE", "FINER", "FINEST", "DEBUG", "TRACE" -> "DEBUG";
                default -> "INFO";
            };
        }
        return TRACE.matcher(line).find() ? "ERROR" : "INFO";
    }

    // ---------------------------------------------------------------- polling (external scan, RAM, pending)

    private void pollOnce() {
        try {
            Map<Long, JavaProc> procs = queryJava();
            scanExternal(procs);
            applyRam(procs);
            refreshAllPending();
        } catch (RuntimeException ex) {
            System.err.println("[Poller] " + ex);
        }
    }

    /** One java.exe / javaw.exe process as reported by WMI (the JDK cannot read command lines here). */
    private record JavaProc(long pid, long ramMb, String commandLine) { }

    private static final String CIM_SCRIPT = String.join("; ",
        "[Console]::OutputEncoding = [Text.Encoding]::UTF8",
        "Get-CimInstance Win32_Process -Filter \"Name='java.exe' OR Name='javaw.exe'\" | ForEach-Object { \"$($_.ProcessId)`t$($_.WorkingSetSize)`t$($_.CommandLine)\" }");

    private Map<Long, JavaProc> queryJava() {
        Map<Long, JavaProc> out = new HashMap<>();
        long self = ProcessHandle.current().pid();
        boolean other = ProcessHandle.allProcesses().anyMatch(ph -> ph.pid() != self
                && ph.info().command().map(c -> c.toLowerCase().contains("java")).orElse(false));
        if (!other) {
            return out;
        }
        try {
            String enc = java.util.Base64.getEncoder().encodeToString(CIM_SCRIPT.getBytes(StandardCharsets.UTF_16LE));
            Process p = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-EncodedCommand", enc)
                    .redirectErrorStream(true).start();
            p.getOutputStream().close();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    String[] f = line.split("\t", 3);
                    if (f.length < 2 || !f[0].matches("\\d+")) {
                        continue;
                    }
                    long ws = f[1].matches("\\d+") ? Long.parseLong(f[1]) / (1024 * 1024) : 0;
                    out.put(Long.parseLong(f[0]), new JavaProc(Long.parseLong(f[0]), ws, f.length > 2 ? f[2] : ""));
                }
            }
            if (!p.waitFor(15, TimeUnit.SECONDS)) {
                p.destroyForcibly();
            }
        } catch (IOException ex) {
            return out;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        return out;
    }

    static int parsePort(String commandLine) {
        Matcher m = BIND.matcher(commandLine);
        if (!m.find()) {
            return 5520;
        }
        String v = m.group(1);
        int idx = v.lastIndexOf(':');
        try {
            return Integer.parseInt(v.substring(idx + 1).replaceAll("[^0-9]", ""));
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    private void scanExternal(Map<Long, JavaProc> procs) {
        Map<Integer, JavaProc> found = new HashMap<>();
        for (JavaProc jp : procs.values()) {
            if (jp.commandLine().contains("HytaleServer.jar")) {
                found.putIfAbsent(parsePort(jp.commandLine()), jp);
            }
        }
        for (ServerDef d : registry.all()) {
            Rt r = rt(d.id());
            if (r.managedAlive()) {
                continue;
            }
            JavaProc jp = found.get(d.port());
            if (jp != null) {
                boolean changedPid = r.pid != jp.pid();
                if (!r.external || changedPid) {
                    r.pid = jp.pid();
                    r.startedAtMs = ProcessHandle.of(jp.pid())
                            .flatMap(ph -> ph.info().startInstant()).map(Instant::toEpochMilli).orElse(System.currentTimeMillis());
                }
                if (!r.external) {
                    r.external = true;
                    r.state = State.EXTERNAL;
                    r.log.clear();
                    r.log.add("INFO", "[Manager] 外部で起動中のサーバーを検出しました (PID " + jp.pid() + ")。最新のログファイルを表示します");
                    startTail(d, r);
                }
            } else if (r.external) {
                r.external = false;
                r.pid = 0;
                r.ramMb = 0;
                r.resetCpu();
                r.authUrl = null;
                r.authNeeded = false;
                r.state = State.OFFLINE;
                r.log.add("INFO", "[Manager] 外部サーバーが終了しました");
            }
        }
    }

    private static double round1(double v) {
        return Double.isFinite(v) ? Math.round(v * 10.0) / 10.0 : 0.0;
    }

    /** Cheap native CPU sampling (GetProcessTimes via ProcessHandle); no child processes are spawned. */
    private void sampleCpu() {
        try {
            if (OS_BEAN != null) {
                double load = OS_BEAN.getCpuLoad();
                hostCpuPct = Double.isFinite(load) && load >= 0 ? round1(Math.min(100.0, load * 100.0)) : 0.0;
            }
            for (Rt r : runtimes.values()) {
                long pid = r.pid;
                if (pid <= 0 || !(r.managedAlive() || r.external)) {
                    r.resetCpu();
                    continue;
                }
                long cpuNanos = ProcessHandle.of(pid).flatMap(ph -> ph.info().totalCpuDuration())
                        .map(Duration::toNanos).orElse(-1L);
                long at = System.nanoTime();
                if (cpuNanos < 0) {
                    r.resetCpu();
                    continue;
                }
                if (r.cpuPrevPid != pid || r.cpuPrevNanos < 0 || cpuNanos < r.cpuPrevNanos) {
                    r.cpuPct = 0.0;
                } else {
                    long wall = at - r.cpuPrevAtNanos;
                    if (wall < 500_000_000L) {
                        continue;
                    }
                    double pct = (double) (cpuNanos - r.cpuPrevNanos) / ((double) wall * CPU_CORES) * 100.0;
                    r.cpuPct = round1(Math.max(0.0, Math.min(100.0, pct)));
                }
                r.cpuPrevPid = pid;
                r.cpuPrevNanos = cpuNanos;
                r.cpuPrevAtNanos = at;
            }
        } catch (RuntimeException ex) {
            System.err.println("[CpuSampler] " + ex);
        }
    }

    private void applyRam(Map<Long, JavaProc> procs) {
        for (Rt r : runtimes.values()) {
            if (r.pid > 0) {
                JavaProc jp = procs.get(r.pid);
                if (jp != null) {
                    r.ramMb = jp.ramMb();
                }
            }
        }
    }

    // ---------------------------------------------------------------- external log tail

    private void startTail(ServerDef d, Rt r) {
        if (r.tailRunning) {
            return;
        }
        r.tailRunning = true;
        Thread t = new Thread(() -> {
            try {
                tailLoop(d, r);
            } finally {
                r.tailRunning = false;
            }
        }, "tail-" + d.id());
        t.setDaemon(true);
        t.start();
    }

    private void tailLoop(ServerDef d, Rt r) {
        Path logs = provisioner.serverDir(d).resolve("logs");
        Path file = null;
        long pos = 0;
        StringBuilder partial = new StringBuilder();
        while (r.external) {
            try {
                Path latest = newestLog(logs);
                if (latest != null) {
                    long len = Files.size(latest);
                    if (!latest.equals(file)) {
                        if (file != null) {
                            r.log.add("INFO", "[Manager] 新しいログファイルに切り替え: " + latest.getFileName());
                        }
                        file = latest;
                        long start = Math.max(0, len - 160 * 1024L);
                        String chunk = readRange(latest, start, len);
                        if (start > 0) {
                            int nl = chunk.indexOf('\n');
                            chunk = nl >= 0 ? chunk.substring(nl + 1) : "";
                        }
                        feedTail(r, chunk, partial, 400);
                        pos = len;
                    } else if (len < pos) {
                        pos = 0;
                    } else if (len > pos) {
                        feedTail(r, readRange(latest, pos, len), partial, Integer.MAX_VALUE);
                        pos = len;
                    }
                }
            } catch (IOException ex) {
                // log rotated or locked: retry on next tick
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void feedTail(Rt r, String chunk, StringBuilder partial, int maxLines) {
        partial.append(chunk);
        String all = partial.toString();
        int lastNl = all.lastIndexOf('\n');
        if (lastNl < 0) {
            return;
        }
        String complete = all.substring(0, lastNl);
        partial.setLength(0);
        partial.append(all.substring(lastNl + 1));
        String[] lines = complete.split("\r?\n");
        int from = Math.max(0, lines.length - maxLines);
        for (int i = from; i < lines.length; i++) {
            ingest(r, lines[i], false);
        }
    }

    private static String readRange(Path f, long from, long to) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(f.toFile(), "r")) {
            int n = (int) Math.min(to - from, 8L * 1024 * 1024);
            byte[] buf = new byte[n];
            raf.seek(from);
            raf.readFully(buf);
            return new String(buf, StandardCharsets.UTF_8);
        }
    }

    private static Path newestLog(Path logs) throws IOException {
        if (!Files.isDirectory(logs)) {
            return null;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(logs, "*.log")) {
            Path best = null;
            long bestT = -1;
            for (Path p : ds) {
                long t = Files.getLastModifiedTime(p).toMillis();
                if (t > bestT) {
                    bestT = t;
                    best = p;
                }
            }
            return best;
        }
    }

    // ---------------------------------------------------------------- history logs

    public List<Object> logFiles(String id) {
        ServerDef d = def(id);
        List<Object> out = new ArrayList<>();
        Path logs = provisioner.serverDir(d).resolve("logs");
        if (!Files.isDirectory(logs)) {
            return out;
        }
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(logs, "*.log")) {
            for (Path p : ds) {
                files.add(p);
            }
        } catch (IOException ex) {
            return out;
        }
        files.sort(Comparator.comparingLong((Path p) -> {
            try {
                return Files.getLastModifiedTime(p).toMillis();
            } catch (IOException ex) {
                return 0L;
            }
        }).reversed());
        for (Path p : files) {
            try {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", p.getFileName().toString());
                m.put("size", Files.size(p));
                m.put("modified", Files.getLastModifiedTime(p).toMillis());
                out.add(m);
            } catch (IOException ex) {
                // skip unreadable entries
            }
        }
        return out;
    }

    public Map<String, Object> readLogFile(String id, String name) {
        ServerDef d = def(id);
        if (name == null || !name.endsWith(".log") || name.contains("/") || name.contains("\\") || name.contains("..")) {
            throw new ApiException(400, "不正なファイル名です");
        }
        Path f = provisioner.serverDir(d).resolve("logs").resolve(name);
        if (!Files.isRegularFile(f)) {
            throw new ApiException(404, "ログファイルが見つかりません");
        }
        try {
            long len = Files.size(f);
            long max = 2L * 1024 * 1024;
            long start = Math.max(0, len - max);
            String text = readRange(f, start, len);
            if (start > 0) {
                int nl = text.indexOf('\n');
                text = nl >= 0 ? text.substring(nl + 1) : text;
            }
            List<Object> lines = new ArrayList<>();
            for (String ln : text.split("\r?\n")) {
                String clean = ANSI.matcher(ln).replaceAll("");
                if (!clean.isBlank()) {
                    Map<String, Object> e = new LinkedHashMap<>();
                    e.put("level", levelOf(clean));
                    e.put("text", clean);
                    lines.add(e);
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("name", name);
            out.put("size", len);
            out.put("truncated", start > 0);
            out.put("lines", lines);
            return out;
        } catch (IOException ex) {
            throw new ApiException(500, "読み込みに失敗: " + ex.getMessage());
        }
    }

    // ---------------------------------------------------------------- build runner

    public Map<String, Object> startBuild() {
        Path moddir = config.resolveModDir(baseDir);
        Path script = config.resolveBuildScript(baseDir);
        if (moddir == null || script == null || !Files.isRegularFile(script)) {
            throw new ApiException(404, "ビルドスクリプトが見つかりません (manager_config.json を確認してください)");
        }
        synchronized (this) {
            if (buildRunning) {
                throw new ApiException(409, "ビルドが既に実行中です");
            }
            buildRunning = true;
            buildExit = Integer.MIN_VALUE;
            buildStartedMs = System.currentTimeMillis();
        }
        buildLog.clear();
        buildLog.add("INFO", "[Manager] " + config.buildLabel() + " を開始します: " + script);
        Thread t = new Thread(() -> {
            int code = -1;
            try {
                ProcessBuilder pb = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive",
                        "-ExecutionPolicy", "Bypass", "-File", script.toString())
                        .directory(moddir.toFile()).redirectErrorStream(true);
                Process p = pb.start();
                p.getOutputStream().close();
                String enc = System.getProperty("native.encoding", Charset.defaultCharset().name());
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), Charset.forName(enc)))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        String clean = ANSI.matcher(line).replaceAll("");
                        if (!clean.isBlank()) {
                            String lower = clean.toLowerCase();
                            String lv = lower.contains("error") || lower.contains("failed") ? "ERROR"
                                    : lower.contains("warn") || lower.contains("deferred") ? "WARN" : "INFO";
                            buildLog.add(lv, clean);
                        }
                    }
                }
                code = p.waitFor();
            } catch (IOException ex) {
                buildLog.add("ERROR", "[Manager] ビルド起動に失敗: " + ex.getMessage());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            buildExit = code;
            buildRunning = false;
            buildLog.add(code == 0 ? "INFO" : "ERROR", "[Manager] ビルド終了 (終了コード " + code + ")");
            if (code == 0) {
                refreshAllPending();
            }
        }, "build-runner");
        t.setDaemon(true);
        t.start();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("started", true);
        return m;
    }

    // ---------------------------------------------------------------- utilities

    public void openFolder(String id) {
        ServerDef d = def(id);
        Path dir = provisioner.serverDir(d);
        if (!Files.isDirectory(dir)) {
            throw new ApiException(404, "フォルダがまだ存在しません (セットアップ前)");
        }
        try {
            new ProcessBuilder("explorer.exe", dir.toString()).start();
        } catch (IOException ex) {
            throw new ApiException(500, "エクスプローラーを開けませんでした: " + ex.getMessage());
        }
    }
}
