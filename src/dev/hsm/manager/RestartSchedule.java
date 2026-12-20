package dev.hsm.manager;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Persistent scheduled restart rule stored inside manager_settings.json. */
public record RestartSchedule(
        String id,
        String name,
        boolean enabled,
        String kind,
        String time,
        int intervalMinutes,
        String targetMode,
        List<String> serverIds,
        boolean onlyIfRunning,
        int staggerSeconds,
        int warnSeconds,
        String warnCommand,
        long lastRunAtMs) {

    public static final String KIND_DAILY = "daily";
    public static final String KIND_INTERVAL = "interval";
    public static final String TARGET_ALL_RUNNING = "all-running";
    public static final String TARGET_SELECTED = "selected";
    public static final String DEFAULT_WARN_CMD = "/say サーバーは {sec} 秒後に定期再起動します";
    private static final Pattern HHMM = Pattern.compile("^(\\d{1,2}):(\\d{2})$");

    public RestartSchedule {
        id = id == null ? "" : id.trim();
        name = (name == null || name.isBlank()) ? "定期再起動" : name.trim();
        if (name.length() > 60) {
            name = name.substring(0, 60).trim();
        }
        kind = KIND_INTERVAL.equalsIgnoreCase(kind) ? KIND_INTERVAL : KIND_DAILY;
        time = normalizeTime(time);
        intervalMinutes = Math.max(5, Math.min(10080, intervalMinutes));
        targetMode = TARGET_SELECTED.equalsIgnoreCase(targetMode) ? TARGET_SELECTED : TARGET_ALL_RUNNING;
        List<String> cleanIds = new ArrayList<>();
        if (serverIds != null) {
            for (String s : serverIds) {
                if (s != null) {
                    String t = s.trim();
                    if (!t.isEmpty() && !cleanIds.contains(t)) {
                        cleanIds.add(t);
                    }
                }
            }
        }
        serverIds = List.copyOf(cleanIds);
        staggerSeconds = Math.max(0, Math.min(600, staggerSeconds));
        warnSeconds = Math.max(0, Math.min(600, warnSeconds));
        warnCommand = warnCommand == null ? DEFAULT_WARN_CMD : warnCommand.replaceAll("\\p{Cntrl}", "").trim();
        lastRunAtMs = Math.max(0L, lastRunAtMs);
    }

    public static String normalizeTime(String raw) {
        if (raw == null) {
            return "04:00";
        }
        Matcher m = HHMM.matcher(raw.trim());
        if (!m.matches()) {
            return "04:00";
        }
        int h = Integer.parseInt(m.group(1));
        int min = Integer.parseInt(m.group(2));
        if (h < 0 || h > 23 || min < 0 || min > 59) {
            return "04:00";
        }
        return String.format("%02d:%02d", h, min);
    }

    public LocalTime parsedTime() {
        String[] p = time.split(":");
        return LocalTime.of(Integer.parseInt(p[0]), Integer.parseInt(p[1]));
    }

    public RestartSchedule withLastRunAtMs(long ts) {
        return new RestartSchedule(id, name, enabled, kind, time, intervalMinutes,
                targetMode, serverIds, onlyIfRunning, staggerSeconds, warnSeconds, warnCommand, ts);
    }

    public RestartSchedule withId(String newId) {
        return new RestartSchedule(newId, name, enabled, kind, time, intervalMinutes,
                targetMode, serverIds, onlyIfRunning, staggerSeconds, warnSeconds, warnCommand, lastRunAtMs);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", name);
        m.put("enabled", enabled);
        m.put("kind", kind);
        m.put("time", time);
        m.put("intervalMinutes", intervalMinutes);
        m.put("targetMode", targetMode);
        m.put("serverIds", new ArrayList<>(serverIds));
        m.put("onlyIfRunning", onlyIfRunning);
        m.put("staggerSeconds", staggerSeconds);
        m.put("warnSeconds", warnSeconds);
        m.put("warnCommand", warnCommand);
        m.put("lastRunAtMs", lastRunAtMs);
        return m;
    }

    public static RestartSchedule fromMap(Map<String, Object> m) {
        List<String> ids = new ArrayList<>();
        for (Object o : Json.list(m.get("serverIds"))) {
            if (o != null) {
                String t = String.valueOf(o).trim();
                if (!t.isEmpty()) {
                    ids.add(t);
                }
            }
        }
        long lastRun = 0L;
        Object lr = m.get("lastRunAtMs");
        if (lr instanceof Number n) {
            lastRun = n.longValue();
        } else if (lr instanceof String s) {
            try {
                lastRun = Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                lastRun = 0L;
            }
        }
        String warnCmd = m.containsKey("warnCommand")
                ? Json.str(m, "warnCommand", "")
                : DEFAULT_WARN_CMD;
        return new RestartSchedule(
                Json.str(m, "id", ""),
                Json.str(m, "name", "定期再起動"),
                Json.bool(m, "enabled", true),
                Json.str(m, "kind", KIND_DAILY),
                Json.str(m, "time", "04:00"),
                Json.num(m, "intervalMinutes", 360),
                Json.str(m, "targetMode", TARGET_ALL_RUNNING),
                ids,
                Json.bool(m, "onlyIfRunning", true),
                Json.num(m, "staggerSeconds", 0),
                Json.num(m, "warnSeconds", 60),
                warnCmd,
                lastRun);
    }

    /** Computes the next trigger wall-clock epoch millis given current time and base anchor. */
    public long computeNextRunAtMs(long nowMs, long anchorMs) {
        if (!enabled) {
            return 0L;
        }
        if (KIND_INTERVAL.equals(kind)) {
            long periodMs = intervalMinutes * 60_000L;
            long base = lastRunAtMs > 0 ? lastRunAtMs : anchorMs;
            if (base <= 0) {
                base = nowMs;
            }
            long next = base + periodMs;
            if (next <= nowMs) {
                long missed = (nowMs - next) / periodMs + 1;
                next += missed * periodMs;
            }
            return next;
        }
        ZoneId zone = ZoneId.systemDefault();
        LocalDateTime nowDt = LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone);
        LocalTime targetTime = parsedTime();
        LocalDate today = nowDt.toLocalDate();
        LocalDateTime candidate = LocalDateTime.of(today, targetTime);
        long candMs = candidate.atZone(zone).toInstant().toEpochMilli();
        boolean alreadyRanToday = false;
        if (lastRunAtMs > 0) {
            LocalDate lastDate = Instant.ofEpochMilli(lastRunAtMs).atZone(zone).toLocalDate();
            if (lastDate.equals(today)) {
                alreadyRanToday = true;
            }
        }
        if (candMs <= nowMs || alreadyRanToday) {
            candMs = LocalDateTime.of(today.plusDays(1), targetTime).atZone(zone).toInstant().toEpochMilli();
        }
        return candMs;
    }
}
