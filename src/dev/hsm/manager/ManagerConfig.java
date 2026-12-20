package dev.hsm.manager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Optional local mod/build configuration loaded from manager_config.json and manager_settings.json. */
public record ManagerConfig(
        String appTitle,
        String sourceFolder,
        String modDir,
        String buildScript,
        String buildLabel,
        String serverNamePrefix,
        String sharedAssetsJar,
        List<String> sharedPacks,
        Map<String, String> profileJars,
        List<String> legacyRemoveJars,
        List<String> quickCommands,
        List<RestartSchedule> schedules) {

    public static final String DEFAULT_APP_TITLE = "Server Manager for Hytale";
    public static final int MAX_APP_TITLE_LEN = 60;
    public static final List<String> DEFAULT_QUICK_COMMANDS = List.of(
            "/auth login device", "/auth status", "/help", "/stop");

    public ManagerConfig(
            String appTitle,
            String sourceFolder,
            String modDir,
            String buildScript,
            String buildLabel,
            String serverNamePrefix,
            String sharedAssetsJar,
            List<String> sharedPacks,
            Map<String, String> profileJars,
            List<String> legacyRemoveJars,
            List<String> quickCommands) {
        this(appTitle, sourceFolder, modDir, buildScript, buildLabel, serverNamePrefix,
                sharedAssetsJar, sharedPacks, profileJars, legacyRemoveJars, quickCommands, List.of());
    }

    public ManagerConfig {
        schedules = schedules == null ? List.of() : List.copyOf(schedules);
    }

    public static ManagerConfig defaults() {
        return new ManagerConfig(
                DEFAULT_APP_TITLE,
                "",
                "",
                "build.ps1",
                "Mod ビルド",
                "",
                "",
                List.of(),
                Map.of(),
                List.of(),
                DEFAULT_QUICK_COMMANDS,
                List.of());
    }

    public static String normalizeAppTitle(String raw) {
        if (raw == null) {
            return DEFAULT_APP_TITLE;
        }
        String clean = raw.replaceAll("\\p{Cntrl}", "").trim();
        if (clean.isEmpty()) {
            return DEFAULT_APP_TITLE;
        }
        if (clean.length() > MAX_APP_TITLE_LEN) {
            clean = clean.substring(0, MAX_APP_TITLE_LEN).trim();
        }
        return clean.isEmpty() ? DEFAULT_APP_TITLE : clean;
    }

    public ManagerConfig withAppTitle(String newTitle) {
        return new ManagerConfig(
                normalizeAppTitle(newTitle),
                sourceFolder,
                modDir,
                buildScript,
                buildLabel,
                serverNamePrefix,
                sharedAssetsJar,
                sharedPacks,
                profileJars,
                legacyRemoveJars,
                quickCommands,
                schedules);
    }

    public ManagerConfig withSchedules(List<RestartSchedule> nextSchedules) {
        return new ManagerConfig(
                appTitle,
                sourceFolder,
                modDir,
                buildScript,
                buildLabel,
                serverNamePrefix,
                sharedAssetsJar,
                sharedPacks,
                profileJars,
                legacyRemoveJars,
                quickCommands,
                nextSchedules == null ? List.of() : List.copyOf(nextSchedules));
    }

    public static ManagerConfig load(Path file) {
        return load(file, null);
    }

    public static ManagerConfig load(Path file, Path settingsFile) {
        ManagerConfig def = defaults();
        ManagerConfig cfg = def;
        if (file != null && Files.isRegularFile(file)) {
            try {
                Object raw = Json.parse(Files.readString(file, StandardCharsets.UTF_8));
                Map<String, Object> m = Json.obj(raw);
                String appTitle = normalizeAppTitle(Json.str(m, "appTitle", def.appTitle()));
                String sourceFolder = Json.str(m, "sourceFolder", def.sourceFolder()).trim();
                String modDir = Json.str(m, "modDir", def.modDir()).trim();
                String buildScript = Json.str(m, "buildScript", def.buildScript()).trim();
                if (buildScript.isEmpty()) {
                    buildScript = def.buildScript();
                }
                String buildLabel = Json.str(m, "buildLabel", def.buildLabel()).trim();
                if (buildLabel.isEmpty()) {
                    buildLabel = def.buildLabel();
                }
                String serverNamePrefix = Json.str(m, "serverNamePrefix", def.serverNamePrefix());
                String sharedAssetsJar = Json.str(m, "sharedAssetsJar", def.sharedAssetsJar()).trim();
                List<String> sharedPacks = stringList(m, "sharedPacks", def.sharedPacks());
                Map<String, String> profileJars = stringMap(m, "profileJars");
                List<String> legacyRemoveJars = stringList(m, "legacyRemoveJars", def.legacyRemoveJars());
                List<String> quickCommands = stringList(m, "quickCommands", def.quickCommands());
                if (quickCommands.isEmpty()) {
                    quickCommands = DEFAULT_QUICK_COMMANDS;
                }
                cfg = new ManagerConfig(
                        appTitle,
                        sourceFolder,
                        modDir,
                        buildScript,
                        buildLabel,
                        serverNamePrefix,
                        sharedAssetsJar,
                        sharedPacks,
                        profileJars,
                        legacyRemoveJars,
                        quickCommands,
                        List.of());
            } catch (IOException | RuntimeException ex) {
                System.err.println("[Config] manager_config.json unreadable (" + ex.getMessage() + "); using defaults");
            }
        }
        if (settingsFile != null && Files.isRegularFile(settingsFile)) {
            try {
                Object raw = Json.parse(Files.readString(settingsFile, StandardCharsets.UTF_8));
                Map<String, Object> m = Json.obj(raw);
                if (m.containsKey("appTitle")) {
                    cfg = cfg.withAppTitle(Json.str(m, "appTitle", cfg.appTitle()));
                }
                if (m.containsKey("schedules")) {
                    List<RestartSchedule> list = new ArrayList<>();
                    for (Object o : Json.list(m.get("schedules"))) {
                        RestartSchedule s = RestartSchedule.fromMap(Json.obj(o));
                        if (!s.id().isEmpty()) {
                            list.add(s);
                        }
                    }
                    cfg = cfg.withSchedules(list);
                }
            } catch (IOException | RuntimeException ex) {
                System.err.println("[Config] manager_settings.json unreadable (" + ex.getMessage() + "); keeping current settings");
            }
        }
        return cfg;
    }

    public static String saveSettings(Path settingsFile, String appTitle) {
        return saveSettings(settingsFile, appTitle, null);
    }

    public static String saveSettings(Path settingsFile, String appTitle, List<RestartSchedule> schedules) {
        String clean = normalizeAppTitle(appTitle);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("appTitle", clean);
        List<Object> schedList = new ArrayList<>();
        if (schedules != null) {
            for (RestartSchedule s : schedules) {
                schedList.add(s.toMap());
            }
        }
        m.put("schedules", schedList);
        try {
            Path parent = settingsFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = settingsFile.resolveSibling(settingsFile.getFileName().toString() + ".tmp");
            Files.writeString(tmp, Json.pretty(m), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, settingsFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicEx) {
                Files.move(tmp, settingsFile, StandardCopyOption.REPLACE_EXISTING);
            }
            return clean;
        } catch (IOException ex) {
            throw new IllegalStateException("manager_settings.json write failed: " + ex.getMessage(), ex);
        }
    }

    public String profileJar(String profile) {
        if (profile == null || profile.isEmpty()) {
            return null;
        }
        String jar = profileJars.get(profile);
        return (jar == null || jar.isBlank()) ? null : jar.trim();
    }

    public Path resolveModDir(Path baseDir) {
        if (modDir == null || modDir.isBlank()) {
            return null;
        }
        Path p = Path.of(modDir);
        if (p.isAbsolute()) {
            return p.normalize();
        }
        Path resolved = baseDir.resolve(p).normalize();
        if (Files.isDirectory(resolved)) {
            return resolved;
        }
        Path parent = baseDir.getParent();
        if (parent != null) {
            Path sib = parent.resolve(p).normalize();
            if (Files.isDirectory(sib)) {
                return sib;
            }
        }
        return resolved;
    }

    public Path resolveBuildScript(Path baseDir) {
        Path md = resolveModDir(baseDir);
        if (md == null) {
            return null;
        }
        return md.resolve(buildScript).normalize();
    }

    public boolean buildAvailable(Path baseDir) {
        Path script = resolveBuildScript(baseDir);
        return script != null && Files.isRegularFile(script);
    }

    private static List<String> stringList(Map<String, Object> m, String key, List<String> def) {
        Object v = m.get(key);
        if (!(v instanceof List<?> l)) {
            return def;
        }
        List<String> out = new ArrayList<>();
        for (Object item : l) {
            if (item != null) {
                String t = String.valueOf(item).trim();
                if (!t.isEmpty()) {
                    out.add(t);
                }
            }
        }
        return List.copyOf(out);
    }

    private static Map<String, String> stringMap(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (!(v instanceof Map<?, ?> raw)) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : raw.entrySet()) {
            if (e.getKey() != null && e.getValue() != null) {
                String k = String.valueOf(e.getKey()).trim();
                String val = String.valueOf(e.getValue()).trim();
                if (!k.isEmpty() && !val.isEmpty()) {
                    out.put(k, val);
                }
            }
        }
        return Map.copyOf(out);
    }
}
