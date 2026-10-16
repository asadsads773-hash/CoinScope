package com.stockvision.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** One bounded page per turn; full history and outage catch-up both survive restarts. */
@Service
public class WatchlistHistorySyncService {
    private static final int PAGE_SIZE = 100;
    private final WatchlistHistoryJobStore store;
    private final OkxPublicClient client;
    private final CryptoCandleHistoryWriter writer;
    private final Clock clock;
    private final AtomicBoolean running = new AtomicBoolean();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "watchlist-history-sync"); thread.setDaemon(true); return thread;
    });

    @Autowired public WatchlistHistorySyncService(WatchlistHistoryJobStore store, OkxPublicClient client,
            CryptoCandleHistoryWriter writer) { this(store, client, writer, Clock.systemUTC()); }
    WatchlistHistorySyncService(WatchlistHistoryJobStore store, OkxPublicClient client,
            CryptoCandleHistoryWriter writer, Clock clock) {
        this.store = store; this.client = client; this.writer = writer; this.clock = clock;
    }
    @Scheduled(initialDelay = 2000, fixedDelayString = "${coinscope.watchlist-history.page-delay-ms:500}")
    public void tick() {
        if (!store.enabled() || !running.compareAndSet(false, true)) return;
        try { executor.execute(this::runOnePage); }
        catch (RuntimeException exception) { running.set(false); }
    }
    private void runOnePage() {
        WatchlistHistoryJobStore.Job selected = null;
        try {
            long now = clock.millis();
            List<WatchlistHistoryJobStore.Job> jobs = store.activeJobs().stream().filter(job -> job.retryAt() <= now).toList();
            selected = jobs.stream().filter(job -> job.liveCursor() != null || job.nextLiveAt() <= now).findFirst()
                    .orElseGet(() -> jobs.stream().filter(job -> !job.backfillComplete()).findFirst().orElse(null));
            if (selected == null) return;
            store.running(selected);
            sync(selected);
        } catch (RuntimeException exception) {
            if (selected != null) store.failed(selected);
        } finally { store.running(null); running.set(false); }
    }
    @PreDestroy public void close() { executor.shutdownNow(); }
    void sync(WatchlistHistoryJobStore.Job job) {
        long now = clock.millis(), interval = interval(job.bar());
        boolean live = job.liveCursor() != null || job.nextLiveAt() <= now;
        Long cursor = live ? job.liveCursor() : job.backfillCursor();
        Map<String, String> query = new HashMap<>(Map.of("instId", job.instId(), "bar", job.bar(), "limit", "100"));
        if (cursor != null) query.put("after", cursor.toString());
        JsonNode rows = client.get("/api/v5/market/history-candles", query);
        if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("History worker stopped");
        if (rows == null || !rows.isArray() || rows.size() > PAGE_SIZE) throw new IllegalArgumentException("Invalid history page");
        TreeMap<String, Candle> parsed = new TreeMap<>();
        Map<String, JsonNode> seen = new HashMap<>();
        for (JsonNode row : rows) {
            String timestamp = row.path(0).asText();
            JsonNode previous = seen.putIfAbsent(timestamp, row);
            if (previous != null && !previous.equals(row)) throw new IllegalArgumentException("Conflicting candle timestamps");
        }
        CryptoMarketDataService.addCandles(parsed, rows);
        List<Candle> candles = new ArrayList<>();
        long oldest = Long.MAX_VALUE, newest = 0;
        for (Candle candle : parsed.values()) {
            long open = Instant.parse(candle.datetime()).toEpochMilli();
            if (cursor != null && open >= cursor) throw new IllegalArgumentException("History cursor did not advance");
            oldest = Math.min(oldest, open);
            long phase = "1D".equals(job.bar()) ? 28_800_000 : 0;
            if (Math.floorMod(open + phase, interval) != 0) throw new IllegalArgumentException("Unaligned candle");
            if (!Boolean.TRUE.equals(candle.confirmed()) || open + interval > now) continue;
            // A catch-up only adds newer records; older backfill owns the other direction.
            if (live && job.latestOpen() != 0 && open <= job.latestOpen()) continue;
            candles.add(candle); newest = Math.max(newest, open);
        }
        candles.sort(Comparator.comparing(Candle::datetime));
        if (!candles.isEmpty()) writer.upsert(job.instId(), job.bar(), candles);
        // No cursor or counters advance until the database write above succeeds.
        Long backfill = job.backfillCursor(), follow = job.liveCursor(), earliest = job.oldestOpen();
        boolean complete = job.backfillComplete();
        long latest = job.latestOpen(), target = job.liveTarget(), head = job.liveHead(), next = job.nextLiveAt();
        if (!candles.isEmpty()) {
            long first = Instant.parse(candles.getFirst().datetime()).toEpochMilli();
            earliest = earliest == null ? first : Math.min(earliest, first);
        }
        boolean end = rows.size() < PAGE_SIZE;
        if (live) {
            if (job.liveCursor() == null) { target = job.latestOpen(); head = Math.max(latest, newest); }
            if (target > 0 && !end && oldest > target) {
                follow = oldest;
            } else {
                follow = null; latest = Math.max(head, newest); target = 0; head = 0;
                long phase = "1D".equals(job.bar()) ? 28_800_000 : 0;
                next = Math.floorDiv(now + phase, interval) * interval - phase + interval + 15_000;
            }
            // The first newest page is also the first full-history page, avoiding a duplicate request.
            if (job.backfillCursor() == null && job.importedPages() == 0) {
                backfill = oldest == Long.MAX_VALUE ? null : oldest;
                complete = end;
            }
        } else {
            backfill = oldest == Long.MAX_VALUE ? backfill : oldest;
            complete = end;
        }
        store.saved(job, backfill, complete, follow, target, head, latest, earliest, next, candles.size());
    }
    static long interval(String bar) {
        return switch (bar) { case "1m" -> 60_000; case "5m" -> 300_000; case "15m" -> 900_000;
            case "1H" -> 3_600_000; case "4H" -> 14_400_000; case "1D" -> 86_400_000;
            default -> throw new IllegalArgumentException("Unsupported watchlist period"); };
    }
}
