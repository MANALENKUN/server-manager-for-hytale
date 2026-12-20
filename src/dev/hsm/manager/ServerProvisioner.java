package dev.hsm.manager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** One-click creation of a new server folder (hardlinks heavy files, never copies auth.enc). */
public final class ServerProvisioner {
    private final Path baseDir;
    private volatile ManagerConfig config;
    private final ServerRegistry registry;

    public ServerProvisioner(Path baseDir, ManagerConfig config, ServerRegistry registry) {
        this.baseDir = baseDir;
        this.config = config;
        this.registry = registry;
    }

    public void setConfig(ManagerConfig config) {
        this.config = config;
    }

    public Path serverDir(ServerDef d) {
        return baseDir.resolve(d.folder());
    }

    public Path configFile(ServerDef d) {
        return serverDir(d).resolve("config.json");
    }

    public boolean hasConfig(ServerDef d) {
        return Files.isRegularFile(configFile(d));
    }

    public boolean isProvisioned(ServerDef d) {
        return Files.isRegularFile(serverDir(d).resolve("HytaleServer.jar"));
    }

    public Map<String, Object> provision(ServerDef d) throws IOException {
        Path src = resolveSourceServer(d);
        Path dst = serverDir(d);
        List<String> actions = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (src == null || !Files.isDirectory(src)) {
            throw new IOException("セットアップ元のサーバーフォルダが見つかりません (manager_config.json の sourceFolder を設定するか、既存サーバーを配置してください)");
        }
        if (dst.normalize().equals(src.normalize())) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("provisioned", isProvisioned(d));
            r.put("actions", actions);
            r.put("warnings", warnings);
            return r;
        }
        Path dstMods = dst.resolve("mods");
        Files.createDirectories(dstMods);
        Files.createDirectories(dst.resolve("logs"));

        linkOrCopy(src.resolve("HytaleServer.jar"), dst.resolve("HytaleServer.jar"), actions, warnings);
        linkOrCopy(src.resolve("Assets.zip"), dst.resolve("Assets.zip"), actions, warnings);

        for (String legacy : config.legacyRemoveJars()) {
            Path legacyPath = dstMods.resolve(legacy);
            try {
                if (Files.deleteIfExists(legacyPath)) {
                    actions.add(legacy + " (旧JAR削除)");
                }
            } catch (IOException ex) {
                warnings.add(legacy + " の削除に失敗: " + ex.getMessage());
            }
        }

        boolean hasCustomModLayout = !config.sharedAssetsJar().isBlank()
                || !config.sharedPacks().isEmpty()
                || !config.profileJars().isEmpty();

        if (hasCustomModLayout) {
            if (!config.sharedAssetsJar().isBlank()) {
                linkOrCopy(src.resolve("mods").resolve(config.sharedAssetsJar()),
                        dstMods.resolve(config.sharedAssetsJar()), actions, warnings);
            }
            for (String pack : config.sharedPacks()) {
                linkOrCopy(src.resolve("mods").resolve(pack), dstMods.resolve(pack), actions, warnings);
            }
            String pluginJar = config.profileJar(d.profile());
            if (pluginJar != null) {
                copyIfMissing(findPluginSource(src, pluginJar), dstMods.resolve(pluginJar), actions, warnings);
            }
        } else {
            copySourceMods(src.resolve("mods"), dstMods, actions, warnings);
        }

        copyIfMissing(src.resolve("permissions.json"), dst.resolve("permissions.json"), actions, warnings);

        Path cfg = dst.resolve("config.json");
        if (!Files.exists(cfg)) {
            Files.writeString(cfg, Json.pretty(defaultConfigMap(d)), StandardCharsets.UTF_8);
            actions.add("config.json を作成");
        }
        Path bat = dst.resolve("start.bat");
        if (!Files.exists(bat)) {
            Files.writeString(bat, buildStartBat(d), StandardCharsets.US_ASCII);
            actions.add("start.bat を作成");
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("provisioned", isProvisioned(d));
        r.put("actions", actions);
        r.put("warnings", warnings);
        r.put("note", "auth.enc はコピーしません。起動後に /auth login device で認証してください。");
        return r;
    }

    private Path resolveSourceServer(ServerDef target) {
        if (!config.sourceFolder().isBlank()) {
            return baseDir.resolve(config.sourceFolder());
        }
        for (ServerDef candidate : registry.all()) {
            if (candidate.id().equals(target.id())) {
                continue;
            }
            Path dir = baseDir.resolve(candidate.folder());
            if (Files.isRegularFile(dir.resolve("HytaleServer.jar"))) {
                return dir;
            }
        }
        return null;
    }

    private void copySourceMods(Path srcMods, Path dstMods, List<String> actions, List<String> warnings) {
        if (!Files.isDirectory(srcMods)) {
            return;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(srcMods)) {
            for (Path entry : ds) {
                if (!Files.isRegularFile(entry)) {
                    continue;
                }
                String name = entry.getFileName().toString();
                String lower = name.toLowerCase(Locale.ROOT);
                if (!lower.endsWith(".jar") && !lower.endsWith(".zip")) {
                    continue;
                }
                if (config.legacyRemoveJars().contains(name)) {
                    continue;
                }
                copyIfMissing(entry, dstMods.resolve(name), actions, warnings);
            }
        } catch (IOException ex) {
            warnings.add("mods/ の読み取りに失敗: " + ex.getMessage());
        }
    }

    /** Prefer already deployed plugin jar from source server, then other registered servers, then mod build output. */
    private Path findPluginSource(Path src, String jarName) {
        Path direct = src.resolve("mods").resolve(jarName);
        if (Files.isRegularFile(direct)) {
            return direct;
        }
        for (ServerDef o : registry.all()) {
            Path alt = baseDir.resolve(o.folder()).resolve("mods").resolve(jarName);
            if (Files.isRegularFile(alt)) {
                return alt;
            }
        }
        Path modDir = config.resolveModDir(baseDir);
        if (modDir != null) {
            Path built = modDir.resolve("build").resolve(jarName);
            if (Files.isRegularFile(built)) {
                return built;
            }
        }
        return direct;
    }

    private void linkOrCopy(Path from, Path to, List<String> actions, List<String> warnings) {
        if (Files.exists(to)) {
            return;
        }
        if (!Files.isRegularFile(from)) {
            warnings.add("ソースがありません: " + from.getFileName());
            return;
        }
        try {
            Files.createLink(to, from);
            actions.add(to.getFileName() + " (ハードリンク)");
        } catch (IOException | UnsupportedOperationException | SecurityException ex) {
            try {
                Files.copy(from, to, StandardCopyOption.COPY_ATTRIBUTES);
                actions.add(to.getFileName() + " (コピー)");
            } catch (IOException ex2) {
                warnings.add(to.getFileName() + " の作成に失敗: " + ex2.getMessage());
            }
        }
    }

    private void copyIfMissing(Path from, Path to, List<String> actions, List<String> warnings) {
        if (Files.exists(to)) {
            return;
        }
        if (!Files.isRegularFile(from)) {
            warnings.add("ソースがありません: " + from.getFileName());
            return;
        }
        try {
            Files.copy(from, to);
            actions.add(to.getFileName() + " (コピー)");
        } catch (IOException ex) {
            warnings.add(to.getFileName() + " のコピーに失敗: " + ex.getMessage());
        }
    }

    public Map<String, Object> defaultConfigMap(ServerDef d) {
        boolean lobby = "lobby".equals(d.profile());
        String prefix = config.serverNamePrefix();
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("Version", 4);
        c.put("ServerName", prefix + d.name() + " (" + d.port() + ")");
        c.put("MOTD", prefix + d.name());
        c.put("Password", "");
        c.put("MaxPlayers", lobby ? 100 : 20);
        c.put("MaxViewRadius", lobby ? 32 : 16);
        if (!lobby) {
            Map<String, Object> fb = new LinkedHashMap<>();
            fb.put("Host", "127.0.0.1");
            fb.put("Port", 5520);
            c.put("FallbackServer", fb);
        }
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put("World", "default");
        defaults.put("GameMode", "Adventure");
        defaults.put("HardcoreMode", "None");
        defaults.put("CrashRecovery", new LinkedHashMap<String, Object>());
        c.put("Defaults", defaults);
        c.put("ConnectionTimeouts", new LinkedHashMap<String, Object>());
        c.put("RateLimit", new LinkedHashMap<String, Object>());
        Map<String, Object> modules = new LinkedHashMap<>();
        Map<String, Object> path = new LinkedHashMap<>();
        path.put("Modules", new LinkedHashMap<String, Object>());
        Map<String, Object> tele = new LinkedHashMap<>();
        tele.put("Modules", new LinkedHashMap<String, Object>());
        modules.put("PathPlugin", path);
        modules.put("Telemetry", tele);
        c.put("Modules", modules);
        c.put("LogLevels", new LinkedHashMap<String, Object>());
        c.put("Mods", new LinkedHashMap<String, Object>());
        c.put("RequireJoinPermission", false);
        c.put("DisplayTmpTagsInStrings", false);
        c.put("PlayerStorage", typeMap("Hytale"));
        c.put("UniverseResourceStorage", typeMap("Hytale"));
        Map<String, Object> ban = typeMap("Disk");
        ban.put("Path", "bans.json");
        c.put("BanStorage", ban);
        Map<String, Object> auth = typeMap("Encrypted");
        auth.put("Path", "auth.enc");
        c.put("AuthCredentialStore", auth);
        for (String k : List.of("Update", "Backup", "Scheduler", "WorkPool", "WorldMap")) {
            c.put(k, new LinkedHashMap<String, Object>());
        }
        return c;
    }

    private static Map<String, Object> typeMap(String type) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("Type", type);
        return m;
    }

    private String buildStartBat(ServerDef d) {
        String assetsJar = config.sharedAssetsJar();
        String plugin = config.profileJar(d.profile());
        Path modDir = config.resolveModDir(baseDir);
        String key = d.profile().replaceAll("[^A-Za-z0-9]", "_").toUpperCase(Locale.ROOT);
        if (key.isEmpty() || "CUSTOM".equals(key)) {
            key = "SERVER";
        }
        StringBuilder b = new StringBuilder();
        b.append("@echo off\r\n");
        b.append("cd /d \"%~dp0\"\r\n");
        b.append("title Hytale ").append(d.folder()).append(" (UDP ").append(d.port()).append(")\r\n");
        if (modDir != null && (!assetsJar.isBlank() || plugin != null)) {
            b.append("set \"MOD_BUILD=").append(modDir.resolve("build")).append("\"\r\n");
            if (!assetsJar.isBlank()) {
                b.append("set \"MOD_ASSETS_JAR=%MOD_BUILD%\\").append(assetsJar).append("\"\r\n");
                b.append("set \"MOD_ASSETS_PENDING=%MOD_BUILD%\\").append(assetsJar).append(".pending\"\r\n");
            }
            if (plugin != null) {
                b.append("set \"MOD_PLUGIN_PENDING=%MOD_BUILD%\\").append(plugin).append(".pending\"\r\n");
            }
        }
        b.append(":LOOP\r\n");
        for (String legacy : config.legacyRemoveJars()) {
            b.append("if exist \"mods\\").append(legacy).append("\" (\r\n");
            b.append("    echo [").append(key).append("] Removing legacy mods\\").append(legacy).append("...\r\n");
            b.append("    del /F /Q \"mods\\").append(legacy).append("\" >nul 2>nul\r\n");
            b.append(")\r\n");
        }
        if (modDir != null && !assetsJar.isBlank()) {
            b.append("if exist \"%MOD_ASSETS_PENDING%\" (\r\n");
            b.append("    if exist \"%MOD_ASSETS_JAR%\" (\r\n");
            b.append("        echo [").append(key).append("] Applying pending Assets JAR...\r\n");
            b.append("        del /F /Q \"mods\\").append(assetsJar).append("\" >nul 2>nul\r\n");
            b.append("        copy /Y \"%MOD_ASSETS_JAR%\" \"mods\\").append(assetsJar).append("\" >nul\r\n");
            b.append("    )\r\n");
            b.append(")\r\n");
        }
        if (modDir != null && plugin != null) {
            b.append("if exist \"%MOD_PLUGIN_PENDING%\" (\r\n");
            b.append("    echo [").append(key).append("] Applying pending plugin JAR...\r\n");
            b.append("    copy /Y \"%MOD_PLUGIN_PENDING%\" \"mods\\").append(plugin).append("\" >nul\r\n");
            b.append(")\r\n");
        }
        b.append("echo [").append(key).append("] Starting HytaleServer on UDP ").append(d.port()).append("...\r\n");
        List<String> cmd = ServerProcessManager.buildLaunchCommand(d, d.javaPath().isBlank() ? "java" : d.javaPath());
        b.append(ServerProcessManager.formatCommandForBat(cmd)).append("\r\n");
        b.append("if \"%ERRORLEVEL%\"==\"8\" (\r\n");
        b.append("    echo [").append(key).append("] Restart requested - rebooting in 2 seconds...\r\n");
        b.append("    timeout /t 2 /nobreak >nul\r\n");
        b.append("    goto LOOP\r\n");
        b.append(")\r\n");
        b.append("pause\r\n");
        return b.toString();
    }
}
