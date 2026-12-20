package dev.hsm.manager;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** Thread-safe ring buffer of log lines with live subscribers (used for SSE). */
public final class LogStream {
    private final int capacity;
    private final ArrayDeque<LogEntry> ring = new ArrayDeque<>();
    private final CopyOnWriteArrayList<Consumer<LogEntry>> listeners = new CopyOnWriteArrayList<>();
    private long seq = 0;

    public LogStream(int capacity) {
        this.capacity = capacity;
    }

    public LogEntry add(String level, String text) {
        LogEntry e;
        synchronized (this) {
            e = new LogEntry(++seq, System.currentTimeMillis(), level, text);
            ring.addLast(e);
            while (ring.size() > capacity) {
                ring.removeFirst();
            }
        }
        for (Consumer<LogEntry> l : listeners) {
            try {
                l.accept(e);
            } catch (RuntimeException ex) {
                // a failing subscriber must never break the producer
            }
        }
        return e;
    }

    public synchronized List<LogEntry> since(long afterSeq) {
        List<LogEntry> out = new ArrayList<>();
        for (LogEntry e : ring) {
            if (e.seq() > afterSeq) {
                out.add(e);
            }
        }
        return out;
    }

    public synchronized void clear() {
        ring.clear();
    }

    public void subscribe(Consumer<LogEntry> l) {
        listeners.add(l);
    }

    public void unsubscribe(Consumer<LogEntry> l) {
        listeners.remove(l);
    }
}
