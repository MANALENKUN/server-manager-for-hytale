package dev.hsm.manager;

import java.util.LinkedHashMap;
import java.util.Map;

/** One captured console line. */
public record LogEntry(long seq, long ts, String level, String text) {
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("seq", seq);
        m.put("ts", ts);
        m.put("level", level);
        m.put("text", text);
        return m;
    }
}
