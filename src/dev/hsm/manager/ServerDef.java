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
        String accent) {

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
                Json.str(m, "accent", defaultAccent(profile)).trim());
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
