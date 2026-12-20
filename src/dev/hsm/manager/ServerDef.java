package dev.hsm.manager;

import java.util.LinkedHashMap;
import java.util.Map;

/** Static configuration of one managed server (what is stored in servers.json). */
public record ServerDef(
        String id,
        String name,
        String category,
        String groupKey,
        String folder,
        int port,
        int minRamMb,
        int maxRamMb,
        String profile,
        String accent,
        String javaPath,
        String jvmArgs,
        String serverArgs,
        boolean allowOp,
        boolean autoRestart,
        int autoRestartDelaySec,
        int autoRestartMaxRetries) {

    public ServerDef(
            String id,
            String name,
            String category,
            String groupKey,
            String folder,
            int port,
            int minRamMb,
            int maxRamMb,
            String profile,
            String accent) {
        this(id, name, category, groupKey, folder, port, minRamMb, maxRamMb, profile, accent,
                "", "", "", true, false, 5, 3);
    }

    public ServerDef {
        id = clean(id);
        name = clean(name);
        category = clean(category);
        groupKey = clean(groupKey);
        folder = clean(folder);
        profile = clean(profile);
        accent = clean(accent);
        javaPath = stripCtrl(javaPath);
        jvmArgs = stripCtrl(jvmArgs);
        serverArgs = stripCtrl(serverArgs);
        autoRestartDelaySec = Math.max(1, Math.min(300, autoRestartDelaySec));
        autoRestartMaxRetries = Math.max(0, Math.min(20, autoRestartMaxRetries));
    }

    private static String clean(String v) {
        return v == null ? "" : v.trim();
    }

    private static String stripCtrl(String v) {
        return v == null ? "" : v.replaceAll("\\p{Cntrl}", "").trim();
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", name);
        m.put("category", category);
        m.put("groupKey", groupKey);
        m.put("folder", folder);
        m.put("port", port);
        m.put("minRamMb", minRamMb);
        m.put("maxRamMb", maxRamMb);
        m.put("profile", profile);
        m.put("accent", accent);
        m.put("javaPath", javaPath);
        m.put("jvmArgs", jvmArgs);
        m.put("serverArgs", serverArgs);
        m.put("allowOp", allowOp);
        m.put("autoRestart", autoRestart);
        m.put("autoRestartDelaySec", autoRestartDelaySec);
        m.put("autoRestartMaxRetries", autoRestartMaxRetries);
        return m;
    }

    public static ServerDef fromMap(Map<String, Object> m) {
        String category = Json.str(m, "category", "その他").trim();
        String group = Json.str(m, "groupKey", "").trim();
        if (group.isEmpty()) {
            group = groupKeyFor(category);
        }
        String profile = Json.str(m, "profile", "custom").trim();
        int max = Json.num(m, "maxRamMb", 3072);
        int min = Json.num(m, "minRamMb", max);
        return new ServerDef(
                Json.str(m, "id", "").trim(),
                Json.str(m, "name", "").trim(),
                category,
                group,
                Json.str(m, "folder", "").trim(),
                Json.num(m, "port", 5520),
                min,
                max,
                profile,
                Json.str(m, "accent", defaultAccent(profile)).trim(),
                Json.str(m, "javaPath", "").trim(),
                Json.str(m, "jvmArgs", "").trim(),
                Json.str(m, "serverArgs", "").trim(),
                Json.bool(m, "allowOp", true),
                Json.bool(m, "autoRestart", false),
                Json.num(m, "autoRestartDelaySec", 5),
                Json.num(m, "autoRestartMaxRetries", 3));
    }

    public static String groupKeyFor(String category) {
        return switch (category) {
            case "Default" -> "default";
            case "SubWorld" -> "sub";
            case "Lobby" -> "lobby";
            default -> "cat-" + Integer.toHexString(category.hashCode());
        };
    }

    public static String defaultAccent(String profile) {
        return switch (profile) {
            case "default", "lobby" -> "#38BDF8";
            case "survival" -> "#22C55E";
            case "arena" -> "#F59E0B";
            default -> "#94A3B8";
        };
    }
}
