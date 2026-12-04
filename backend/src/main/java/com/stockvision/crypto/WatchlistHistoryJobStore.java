package com.stockvision.crypto;

import com.stockvision.storage.MarketHistoryLifecycle;
import jakarta.annotation.PostConstruct;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Independent durable cursors; never modifies the paused bulk-import checkpoint. */
@Repository
public class WatchlistHistoryJobStore {
    public static final List<String> BARS = List.of("15m", "1H", "4H", "1D");
    private static final String BAR_FILTER = "j.bar IN ('" + String.join("','", BARS) + "')";
    private final JdbcTemplate jdbc;
    private final boolean enabled;
    private final Clock clock;
    private final MarketHistoryLifecycle lifecycle;
    private volatile Running running;

    @Autowired public WatchlistHistoryJobStore(JdbcTemplate jdbc, @Value("${coinscope.watchlist-history.enabled:true}") boolean enabled,
            MarketHistoryLifecycle lifecycle) {
        this(jdbc, enabled, lifecycle, Clock.systemUTC());
    }
    WatchlistHistoryJobStore(JdbcTemplate jdbc, boolean enabled, MarketHistoryLifecycle lifecycle, Clock clock) {
        this.jdbc = jdbc; this.enabled = enabled; this.lifecycle = lifecycle; this.clock = clock;
    }
    @PostConstruct public void initialize() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS market_watchlist_history_job (
              inst_id VARCHAR(40) NOT NULL, bar VARCHAR(8) NOT NULL,
              backfill_cursor BIGINT NULL, backfill_complete BOOLEAN NOT NULL DEFAULT FALSE,
              live_cursor BIGINT NULL, live_target BIGINT NOT NULL DEFAULT 0, live_head BIGINT NOT NULL DEFAULT 0,
              latest_open BIGINT NOT NULL DEFAULT 0, oldest_open BIGINT NULL,
              next_live_at BIGINT NOT NULL DEFAULT 0, retry_at BIGINT NOT NULL DEFAULT 0,
              last_attempt BIGINT NOT NULL DEFAULT 0, imported_pages BIGINT NOT NULL DEFAULT 0,
              imported_candles BIGINT NOT NULL DEFAULT 0, last_error VARCHAR(400) NULL,
              PRIMARY KEY (inst_id,bar))
            """);
    }
    public void ensureJobs(List<String> instIds) {
        List<String> selected = instIds.stream().distinct().toList();
        if (selected.isEmpty()) return;
        List<Object> arguments = new ArrayList<>(selected.size() * BARS.size() * 2);
        for (String instId : selected) for (String bar : BARS) {
            arguments.add(instId); arguments.add(bar);
        }
        String values = String.join(",", Collections.nCopies(selected.size() * BARS.size(), "(?,?)"));
        jdbc.update("INSERT IGNORE INTO market_watchlist_history_job(inst_id,bar) VALUES " + values, arguments.toArray());
    }
    public List<String> missingJobs(List<String> instIds) {
        if (instIds.isEmpty()) return List.of();
        String placeholders = String.join(",", Collections.nCopies(instIds.size(), "?"));
        var complete = new HashSet<>(jdbc.queryForList("""
            SELECT j.inst_id FROM market_watchlist_history_job j
            WHERE j.inst_id IN (%s) AND %s
            GROUP BY j.inst_id HAVING COUNT(*) = %d
            """.formatted(placeholders, BAR_FILTER, BARS.size()), String.class, instIds.toArray()));
        return instIds.stream().filter(id -> !complete.contains(id)).toList();
    }
    public Job nextJob(long now) {
        // Apply eligibility before LIMIT. Completed and delayed jobs must never hide due work.
        return readJobs("""
            SELECT j.* FROM market_watchlist_history_job j
            WHERE %s AND j.retry_at<=?
            AND (j.backfill_complete=FALSE OR j.live_cursor IS NOT NULL OR j.next_live_at<=?)
            AND EXISTS (SELECT 1 FROM market_watchlist_item w WHERE w.inst_id=j.inst_id AND w.active=TRUE)
            ORDER BY CASE WHEN j.live_cursor IS NOT NULL OR j.next_live_at<=? THEN 0 ELSE 1 END,
                j.last_attempt,j.inst_id,j.bar LIMIT 1
            """.formatted(BAR_FILTER), now, now, now).stream().findFirst().orElse(null);
    }
    public Job activeJob(String instId, String bar) {
        if (!BARS.contains(bar)) return null;
        return readJobs("""
            SELECT j.* FROM market_watchlist_history_job j
            WHERE j.inst_id=? AND j.bar=?
            AND EXISTS (SELECT 1 FROM market_watchlist_item w WHERE w.inst_id=j.inst_id AND w.active=TRUE)
            """, instId, bar).stream().findFirst().orElse(null);
    }
    private List<Job> readJobs(String sql, Object... arguments) {
        return jdbc.query(sql, (row, index) -> new Job(row.getString("inst_id"), row.getString("bar"),
                (Long) row.getObject("backfill_cursor"), row.getBoolean("backfill_complete"),
                (Long) row.getObject("live_cursor"), row.getLong("live_target"), row.getLong("live_head"),
                row.getLong("latest_open"), (Long) row.getObject("oldest_open"), row.getLong("next_live_at"),
                row.getLong("retry_at"), row.getLong("last_attempt"), row.getLong("imported_pages"),
                row.getLong("imported_candles"), row.getString("last_error")), arguments);
    }
    public boolean enabled() { return enabled; }
    public void running(Job job, long generation) { running = job == null ? null : new Running(job, generation); }
    public void failed(Job job) {
        jdbc.update("UPDATE market_watchlist_history_job SET last_attempt=?,retry_at=?,last_error=? WHERE inst_id=? AND bar=?",
                clock.millis(), clock.millis() + 60_000, "公开历史行情或历史数据库暂不可用，将从原断点重试。", job.instId(), job.bar());
    }
    public void saved(Job job, Long backfillCursor, boolean backfillComplete, Long liveCursor, long liveTarget,
                      long liveHead, long latestOpen, Long oldestOpen, long nextLiveAt, int written) {
        jdbc.update("""
            UPDATE market_watchlist_history_job SET backfill_cursor=?,backfill_complete=?,
              live_cursor=?,live_target=?,live_head=?,latest_open=?,oldest_open=?,next_live_at=?,
              retry_at=0,last_attempt=?,imported_pages=imported_pages+1,
              imported_candles=imported_candles+?,last_error=NULL WHERE inst_id=? AND bar=?
            """, backfillCursor, backfillComplete, liveCursor, liveTarget, liveHead, latestOpen, oldestOpen,
                nextLiveAt, clock.millis(), written, job.instId(), job.bar());
    }
    public History history(List<String> instIds) {
        if (instIds.isEmpty()) return new History("ALL_AVAILABLE", BARS, List.of(), enabled);
        // Only the enabled periods, without full candle-table counts.
        List<String> selected = instIds.stream().distinct().toList();
        String placeholders = String.join(",", Collections.nCopies(selected.size(), "?"));
        List<JobStatus> statuses = readJobs("""
            SELECT j.* FROM market_watchlist_history_job j
            WHERE j.inst_id IN (%s) AND %s
            AND EXISTS (SELECT 1 FROM market_watchlist_item w WHERE w.inst_id=j.inst_id AND w.active=TRUE)
            ORDER BY j.last_attempt,j.inst_id,j.bar
            """.formatted(placeholders, BAR_FILTER), selected.toArray()).stream().map(job -> {
            var active = running;
            boolean current = active != null && job.equals(active.job()) && active.generation() == lifecycle.generation(job.instId());
            String state = current ? "RUNNING" : job.lastError() != null ? "ERROR"
                    : job.importedPages() == 0 ? "QUEUED" : job.backfillComplete() ? "FOLLOWING" : "BACKFILL";
            return new JobStatus(job.instId(), job.bar(), state, job.backfillComplete(), job.importedPages(),
                    job.importedCandles(), iso(job.oldestOpen()), job.latestOpen() == 0 ? null : iso(job.latestOpen()),
                    job.lastError(), job.retryAt() == 0 ? null : iso(job.retryAt()));
        }).toList();
        return new History("ALL_AVAILABLE", BARS, statuses, enabled);
    }
    private static String iso(Long millis) { return millis == null ? null : Instant.ofEpochMilli(millis).toString(); }
    private record Running(Job job, long generation) { }
    public record History(String scope, List<String> bars, List<JobStatus> jobs, boolean enabled) { }
    public record JobStatus(String instId, String bar, String state, boolean backfillComplete, long importedPages,
            long importedCandles, String oldestTime, String latestTime, String lastError, String nextRetryAt) { }
    public record Job(String instId, String bar, Long backfillCursor, boolean backfillComplete, Long liveCursor,
            long liveTarget, long liveHead, long latestOpen, Long oldestOpen, long nextLiveAt, long retryAt,
            long lastAttempt, long importedPages, long importedCandles, String lastError) { }
}
