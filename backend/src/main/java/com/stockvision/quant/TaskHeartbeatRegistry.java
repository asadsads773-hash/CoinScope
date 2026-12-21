package com.stockvision.quant;

import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.stereotype.Component;

@Component
public class TaskHeartbeatRegistry {
    static final String DEMO_STRATEGY = "strategy-demo";
    static final String REAL_STRATEGY = "strategy-real";

    public record Entry(Instant lastAttemptAt, Instant lastSuccessAt, boolean ok) {
    }

    private final Clock clock;
    private final ConcurrentMap<String, Entry> entries = new ConcurrentHashMap<>();

    public TaskHeartbeatRegistry() {
        this(Clock.systemUTC());
    }

    TaskHeartbeatRegistry(Clock clock) {
        this.clock = clock;
    }

    void run(String name, Runnable task) {
        try {
            task.run();
            success(name);
        } catch (RuntimeException failure) {
            failure(name);
            throw failure;
        }
    }

    void success(String name) {
        Instant now = clock.instant();
        entries.put(name, new Entry(now, now, true));
    }

    void failure(String name) {
        Instant now = clock.instant();
        Entry previous = entries.get(name);
        entries.put(name, new Entry(now, previous == null ? null : previous.lastSuccessAt(), false));
    }

    Entry entry(String name) {
        return entries.get(name);
    }
}
