package dev.hsm.manager;

import java.io.IOException;
import java.net.DatagramSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Loads/saves servers.json and validates CRUD operations. */
public final class ServerRegistry {
    private static final Pattern FOLDER_OK = Pattern.compile("[A-Za-z0-9_.\\- ]{1,64}");
    private static final Pattern ID_OK = Pattern.compile("[a-z0-9][a-z0-9_\\-]{0,40}");
    private static final Pattern PROFILE_OK = Pattern.compile("[a-z0-9][a-z0-9_\\-]{0,31}");

    private final Path file;
    private final List<ServerDef> servers = new ArrayList<>();

    public ServerRegistry(Path file) {
        this.file = file;
        load();
    }

    private static List<ServerDef> defaults() {
        List<ServerDef> d = new ArrayList<>();
        d.add(new ServerDef("default-world", "DefaultWorld", "Default", "default", "DefaultWorld", 5520, 4096, 4096, "default", "#38BDF8"));
        d.add(new ServerDef("sub-world", "SubWorld", "SubWorld", "sub", "SubWorld", 5521, 3072, 3072, "custom", "#22C55E"));
        return d;
    }

    private synchronized void load() {
        servers.clear();
        if (Files.isRegularFile(file)) {
            try {
                Object root = Json.parse(Files.readString(file, StandardCharsets.UTF_8));
                Object arr = root instanceof Map<?, ?> ? Json.obj(root).get("servers") : root;
                for (Object o : Json.list(arr)) {
                    ServerDef d = ServerDef.fromMap(Json.obj(o));
                    if (!d.id().isEmpty()) {
                        servers.add(d);
                    }
                }
            } catch (IOException | RuntimeException ex) {
                System.err.println("[Registry] servers.json unreadable (" + ex.getMessage() + "); keeping a backup and using defaults");
                try {
                    Files.copy(file, file.resolveSibling("servers.json.broken"), StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException ignored) {
                    // best effort
                }
                servers.clear();
            }
        }
        if (servers.isEmpty()) {
            servers.addAll(defaults());
            save();
        }
    }

    private synchronized void save() {
        Map<String, Object> root = new LinkedHashMap<>();
        List<Object> arr = new ArrayList<>();
        for (ServerDef d : servers) {
            arr.add(d.toMap());
        }
        root.put("servers", arr);
        try {
            Path tmp = file.resolveSibling("servers.json.tmp");
            Files.writeString(tmp, Json.pretty(root), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicEx) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            throw new IllegalStateException("servers.json write failed: " + ex.getMessage(), ex);
        }
    }

    public synchronized List<ServerDef> all() {
        return new ArrayList<>(servers);
    }

    public synchronized ServerDef get(String id) {
        for (ServerDef d : servers) {
            if (d.id().equals(id)) {
                return d;
            }
        }
        return null;
    }

    public synchronized ServerDef add(Map<String, Object> input) {
        ServerDef d = ServerDef.fromMap(input);
        if (d.name().isEmpty()) {
            throw new IllegalArgumentException("サーバー名を入力してください");
        }
        if (d.category().isEmpty()) {
            d = withCategory(d, "その他");
        }
        String id = d.id();
        if (id.isEmpty()) {
            id = nextId(d.groupKey());
        }
        if (!ID_OK.matcher(id).matches()) {
            throw new IllegalArgumentException("IDは英小文字・数字・ハイフンのみ使用できます");
        }
        if (get(id) != null) {
            throw new IllegalArgumentException("同じIDのサーバーが既に存在します: " + id);
        }
        int port = d.port();
        if (input.get("port") == null) {
            port = nextFreePort();
        }
        String folder = d.folder().isEmpty() ? nextFolder(id) : d.folder();
        ServerDef nd = new ServerDef(id, d.name(), d.category(), d.groupKey(), folder, port,
                d.minRamMb(), d.maxRamMb(), d.profile(), d.accent(),
                d.javaPath(), d.jvmArgs(), d.serverArgs(), d.allowOp(),
                d.autoRestart(), d.autoRestartDelaySec(), d.autoRestartMaxRetries());
        validate(nd, null);
        servers.add(nd);
        save();
        return nd;
    }

    public synchronized ServerDef update(String id, Map<String, Object> input) {
        ServerDef old = get(id);
        if (old == null) {
            throw new IllegalArgumentException("サーバーが見つかりません: " + id);
        }
        Map<String, Object> merged = old.toMap();
        for (Map.Entry<String, Object> e : input.entrySet()) {
            merged.put(e.getKey(), e.getValue() == null ? "" : e.getValue());
        }
        merged.put("id", id);
        if (input.containsKey("category") && !input.containsKey("groupKey")) {
            merged.put("groupKey", ServerDef.groupKeyFor(Json.str(merged, "category", "").trim()));
        }
        ServerDef nd = ServerDef.fromMap(merged);
        validate(nd, old);
        servers.set(servers.indexOf(old), nd);
        save();
        return nd;
    }

    public synchronized ServerDef remove(String id) {
        ServerDef old = get(id);
        if (old == null) {
            throw new IllegalArgumentException("サーバーが見つかりません: " + id);
        }
        servers.remove(old);
        save();
        return old;
    }

    private static ServerDef withCategory(ServerDef d, String category) {
        return new ServerDef(d.id(), d.name(), category, ServerDef.groupKeyFor(category), d.folder(), d.port(),
                d.minRamMb(), d.maxRamMb(), d.profile(), d.accent(),
                d.javaPath(), d.jvmArgs(), d.serverArgs(), d.allowOp(),
                d.autoRestart(), d.autoRestartDelaySec(), d.autoRestartMaxRetries());
    }

    private void validate(ServerDef d, ServerDef old) {
        if (d.name().isEmpty()) {
            throw new IllegalArgumentException("サーバー名を入力してください");
        }
        if (!FOLDER_OK.matcher(d.folder()).matches() || d.folder().equals(".") || d.folder().equals("..")) {
            throw new IllegalArgumentException("フォルダ名が不正です (使用可: 文字・数字・_ - . 空白)");
        }
        if (d.port() < 1024 || d.port() > 65535) {
            throw new IllegalArgumentException("ポートは1024〜65535の範囲で指定してください");
        }
        if (d.minRamMb() < 512 || d.maxRamMb() < d.minRamMb() || d.maxRamMb() > 262144) {
            throw new IllegalArgumentException("RAM設定が不正です (最小 <= 最大, 512MB以上)");
        }
        if (!PROFILE_OK.matcher(d.profile()).matches()) {
            throw new IllegalArgumentException("プロファイルは英小文字・数字・ハイフン・アンダースコアのみ使用できます");
        }
        if (d.javaPath().length() > 400 || d.jvmArgs().length() > 2000 || d.serverArgs().length() > 2000) {
            throw new IllegalArgumentException("Javaパスまたは起動引数が長すぎます");
        }
        for (ServerDef o : servers) {
            if (o == old || o.id().equals(d.id()) && old != null) {
                continue;
            }
            if (o.port() == d.port()) {
                throw new IllegalArgumentException("ポート " + d.port() + " は " + o.name() + " が使用しています");
            }
            if (o.folder().equalsIgnoreCase(d.folder())) {
                throw new IllegalArgumentException("フォルダ " + d.folder() + " は " + o.name() + " が使用しています");
            }
        }
    }

    private String nextId(String groupKey) {
        String base = groupKey.startsWith("cat-") ? "srv" : groupKey;
        for (int n = 1; n < 1000; n++) {
            String c = base + "-" + n;
            if (get(c) == null) {
                return c;
            }
        }
        return base + "-" + System.currentTimeMillis();
    }

    private String nextFolder(String id) {
        String clean = id.replaceAll("[^A-Za-z0-9]", "_");
        String found = findFreeNumberedFolder(clean, 96, 1);
        return found != null ? found : "srv_" + clean;
    }

    private String findFreeNumberedFolder(String clean, int start, int end) {
        for (int n = start; n >= end; n--) {
            String c = n + "_" + clean;
            boolean used = false;
            for (ServerDef o : servers) {
                if (o.folder().startsWith(n + "_")) {
                    used = true;
                    break;
                }
            }
            if (!used) {
                return c;
            }
        }
        return null;
    }

    /** Smallest port >= 5520 that is neither registered nor currently bound on UDP. */
    public synchronized int nextFreePort() {
        for (int p = 5520; p < 5620; p++) {
            boolean used = false;
            for (ServerDef o : servers) {
                if (o.port() == p) {
                    used = true;
                    break;
                }
            }
            if (!used && udpFree(p)) {
                return p;
            }
        }
        return 5620;
    }

    private static boolean udpFree(int port) {
        try (DatagramSocket s = new DatagramSocket(port)) {
            return s != null;
        } catch (IOException ex) {
            return false;
        }
    }
}
