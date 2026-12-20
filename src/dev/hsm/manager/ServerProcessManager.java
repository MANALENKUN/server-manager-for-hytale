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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Starts/stops managed Hytale servers, detects external ones and keeps live status + logs. */
public final class ServerProcessManager {
    public enum State { OFFLINE, STARTING, ONLINE, AUTH_NEEDED, STOPPING, ERROR, EXTERNAL }

    public static final String BUILD_STREAM = "__build__";
    private static final Pattern ANSI = Pattern.compile("\u001B\\[[0-9;?]*[ -/]*[@-~]");
    private static final Pattern LEVEL = Pattern.compile("^\\[\\d{4}/\\d\\d/\\d\\d \\d\\d:\\d\\d:\\d\\d\\s+([A-Za-z]+)\\]");
    private static final Pattern TRACE = Pattern.compile("^(\\s+at |\\s*Caused by|[\\w.$]+(Exception|Error)\\b)");
    private static final Pattern AUTH_URL = Pattern.compile("https://oauth\\.accounts\\.hytale\\.com/oauth2/device/verify[^\\s\"'<>]*");
    private static final Pattern AUTH_OK = Pattern.compile(
            "(?i)authentication successful|successfully authenticated|session restored from stored credentials|successfully created game session|mode:\\s*oauth_|status:\\s*authenticated");
    private static final Pattern BIND = Pattern.compile("--bind\\s+(\\S+)");
    private static final String[] AUTH_FAIL = {
        "No server tokens configured", "HTTP 403", "invalid_grant", "serverAuthUnavailable"
    };

    /** Runtime state of one server. */
    private static final class Rt {
        final String id;
        final LogStream log = new LogStream(2000);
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

    private static final int CPU_CORES = Math.max(1, Runtime.getRuntime().availableProcessors());
    private static final com.sun.management.OperatingSystemMXBean OS_BEAN =
            ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean b ? b : null;
    private volatile double hostCpuPct;

    private final Path baseDir;
    private volatile ManagerConfig config;
    private final ServerRegistry registry;
    private final ServerProvisioner provisioner;
    private final Map<String, Rt> runtimes = new ConcurrentHashMap<>();
    private final Map<String, Boolean> mismatchCache = new ConcurrentHashMap<>();
    private final LogStream buildLog = new LogStream(2000);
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
    }

    public void setConfig(ManagerConfig config) {
        this.config = config;
    }

    public void startPolling() {
        pollOnce();
        scheduler.scheduleWithFixedDelay(this::pollOnce, 4, 4, TimeUnit.SECONDS);
        sampleCpu();
        scheduler.scheduleWithFixedDelay(this::sampleCpu, 2, 2, TimeUnit.SECONDS);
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

    // ---------------------------------------------------------------- status

    public Map<String, Object> status(ServerDef d) {
        Rt r = rt(d.id());
        Map<String, Object> m = d.toMap();
        boolean prov = provisioner.isProvisioned(d);
        State s = r.state;
        long now = System.currentTimeMillis();
        boolean running = r.managedAlive() || r.external;
        m.put("provisioned", prov);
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

    // ---------------------------------------------------------------- start / stop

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
        String java = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
        List<String> cmd = new ArrayList<>(List.of(
                java, "-Xms" + d.minRamMb() + "M", "-Xmx" + d.maxRamMb() + "M",
                "-jar", "HytaleServer.jar", "--assets", "Assets.zip", "--allow-op", "--bind", "[::]:" + d.port()));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true);
        r.log.add("INFO", "[Manager] 起動: " + String.join(" ", cmd.subList(1, cmd.size())));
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
        boolean stopped = r.stopRequested;
        boolean restart = r.restartAfterStop;
        synchronized (r) {
            r.proc = null;
            r.stdin = null;
            r.pid = 0;
            r.ramMb = 0;
            r.resetCpu();
            r.authUrl = null;
            r.booted = false;
            r.authNeeded = false;
        }
        if (!stopped && code == 8) {
            r.state = State.STARTING;
            r.log.add("INFO", "[Manager] 再起動要求 (終了コード 8) を検出。2秒後に再起動します");
            scheduler.schedule(() -> restartQuietly(d, r), 2, TimeUnit.SECONDS);
            return;
        }
        if (stopped || code == 0) {
            r.state = State.OFFLINE;
            r.log.add("INFO", "[Manager] サーバーが停止しました (終了コード " + code + ")");
        } else {
            r.state = State.ERROR;
            r.log.add("ERROR", "[Manager] サーバーが異常終了しました (終了コード " + code + ")");
        }
        r.stopRequested = false;
        if (restart) {
            r.restartAfterStop = false;
            scheduler.schedule(() -> restartQuietly(d, r), 1500, TimeUnit.MILLISECONDS);
        }
    }

    private void restartQuietly(ServerDef d, Rt r) {
        synchronized (r) {
            if (r.managedAlive() || r.external) {
                return;
            }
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
        if (r.external && !r.managedAlive()) {
            throw new ApiException(409, "外部で起動したサーバーは管理画面から停止できません。そのサーバーのコンソールで /stop を実行してください");
        }
        Process p = r.proc;
        if (p != null && p.isAlive()) {
            beginStop(r, p);
        }
        return status(d);
    }

    private void beginStop(Rt r, Process p) {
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
        if (r.managedAlive()) {
            r.restartAfterStop = true;
            beginStop(r, r.proc);
            return status(d);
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
            Process p = r.proc;
            if (p != null && p.isAlive()) {
                beginStop(r, p);
            }
        }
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
        if (!r.managedAlive()) {
            throw new ApiException(409, r.external
                    ? "外部で起動したサーバーにはコマンドを送れません (管理画面から起動すると送信できます)"
                    : "サーバーが起動していません");
        }
        r.log.add("CMD", "> " + cmd);
        String bare = cmd.startsWith("/") ? cmd.substring(1) : cmd;
        if (bare.equals("stop")) {
            r.stopRequested = true;
            r.state = State.STOPPING;
        }
        writeStdin(r, cmd);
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
            if (!Files.isRegularFile(pend)) {
                continue;
            }
            Path dst = mods.resolve(name);
            if (differs(pend, dst)) {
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
                Path dst = mods.resolve(name);
                try {
                    Files.deleteIfExists(dst);
                    Files.copy(pend, dst, StandardCopyOption.REPLACE_EXISTING);
                    r.log.add("INFO", "[Manager] 保留中の更新を適用: mods\\" + name);
                } catch (IOException ex) {
                    r.log.add("WARN", "[Manager] " + name + " を適用できませんでした (他のサーバーが使用中の可能性): " + ex.getMessage());
                }
            }
        }
        r.pending = computePending(d);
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
            for (ServerDef d : registry.all()) {
                rt(d.id()).pending = computePending(d);
            }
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
                r.pid = jp.pid();
                r.startedAtMs = ProcessHandle.of(jp.pid())
                        .flatMap(ph -> ph.info().startInstant()).map(Instant::toEpochMilli).orElse(System.currentTimeMillis());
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
