package com.stockvision.research;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Durable close-bucket ledger for the Java scheduler. Pending, unknown, submitted, reused, skipped
 * and failed buckets survive restarts so a missed close remains traceable.
 */
@Component
public class ResearchScheduleState {
    static final String PENDING = "PENDING";
    static final String PENDING_UNKNOWN = "PENDING_UNKNOWN";
    static final String SUBMITTED = "SUBMITTED";
    static final String REUSED = "REUSED";
    static final String SKIPPED = "SKIPPED";
    static final String FAILED = "FAILED";

    private static final List<String> RETRYABLE = List.of(PENDING, PENDING_UNKNOWN);
    private static final long PERIOD_MS = ResearchJobService.FOUR_HOURS_MS;

    private final JdbcTemplate jdbc;
    private final ConcurrentMap<String, Bucket> memory = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Long> memoryCursors = new ConcurrentHashMap<>();

    /** Memory-only constructor retained for narrow slice tests. Production uses the JDBC constructor. */
    public ResearchScheduleState() {
        this.jdbc = null;
    }

    @Autowired
    public ResearchScheduleState(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        initialize();
    }

    void initialize() {
        if (jdbc == null) return;
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS quant_research_schedule_bucket (
                    market VARCHAR(32) NOT NULL,
                    timeframe VARCHAR(8) NOT NULL,
                    close_at_ms BIGINT NOT NULL,
                    algorithm_version VARCHAR(64) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    reason VARCHAR(300) NULL,
                    job_id VARCHAR(128) NULL,
                    attempt_count INT NOT NULL,
                    last_attempt_at_ms BIGINT NULL,
                    updated_at_ms BIGINT NOT NULL,
                    PRIMARY KEY (market, timeframe, close_at_ms, algorithm_version)
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS quant_research_schedule_cursor (
                    market VARCHAR(32) NOT NULL,
                    timeframe VARCHAR(8) NOT NULL,
                    algorithm_version VARCHAR(64) NOT NULL,
                    last_scanned_close_at_ms BIGINT NOT NULL,
                    updated_at_ms BIGINT NOT NULL,
                    PRIMARY KEY (market, timeframe, algorithm_version)
                )
                """);
    }

    synchronized List<Bucket> beginWindow(String instId, Instant latestClosedAt, int maxCatchUpBuckets,
            int maxAttempts, Instant now) {
        long latest = aligned(latestClosedAt);
        int limit = Math.max(1, maxCatchUpBuckets);
        TreeMap<Long, Bucket> due = new TreeMap<>();
        for (Bucket bucket : rows(instId)) {
            if (bucket.closedAt().toEpochMilli() > latest || !RETRYABLE.contains(bucket.status())) continue;
            if (bucket.attempts() >= maxAttempts) {
                save(bucket.with(FAILED, "RETRY_LIMIT", bucket.jobId(), bucket.attempts(),
                        bucket.lastAttemptAt(), now));
            } else {
                due.put(bucket.closedAt().toEpochMilli(), bucket);
            }
        }
        Long cursor = cursor(instId);
        long start = cursor == null ? latest : cursor + PERIOD_MS;
        if (start <= latest) {
            long total = (latest - start) / PERIOD_MS + 1;
            long allowed = Math.min(total, limit);
            long firstAllowed = latest - (allowed - 1) * PERIOD_MS;
            for (long closedAt = start; closedAt < firstAllowed; closedAt += PERIOD_MS) {
                skipIfOpen(instId, closedAt, "BACKFILL_LIMIT", now);
            }
            for (long closedAt = Math.max(start, firstAllowed); closedAt <= latest; closedAt += PERIOD_MS) {
                Bucket bucket = load(instId, closedAt);
                if (bucket == null) {
                    bucket = save(new Bucket(instId, ResearchJobService.BAR, Instant.ofEpochMilli(closedAt),
                            ResearchJobService.ALGORITHM_VERSION, PENDING, "DISCOVERED", null, 0, null, now));
                }
                if (RETRYABLE.contains(bucket.status())) due.put(closedAt, bucket);
            }
            saveCursor(instId, latest, now);
        }
        return new ArrayList<>(due.values());
    }

    synchronized void markClosed(Instant latestClosedAt, int maxCatchUpBuckets, String reason, Instant now) {
        long latest = aligned(latestClosedAt);
        int limit = Math.max(1, maxCatchUpBuckets);
        for (String instId : ResearchMarkets.ALL) {
            Long cursor = cursor(instId);
            long start = cursor == null ? latest : cursor + PERIOD_MS;
            if (start > latest) continue;
            long total = (latest - start) / PERIOD_MS + 1;
            long allowed = Math.min(total, limit);
            long firstAllowed = latest - (allowed - 1) * PERIOD_MS;
            for (long closedAt = start; closedAt < firstAllowed; closedAt += PERIOD_MS) {
                skipIfMissing(instId, closedAt, "BACKFILL_LIMIT", now);
            }
            for (long closedAt = Math.max(start, firstAllowed); closedAt <= latest; closedAt += PERIOD_MS) {
                skipIfMissing(instId, closedAt, reason, now);
            }
            saveCursor(instId, latest, now);
        }
    }

    synchronized Bucket attempt(String instId, Instant closedAt, Instant now) {
        Bucket existing = load(instId, closedAt.toEpochMilli());
        Bucket next = existing == null
                ? new Bucket(instId, ResearchJobService.BAR, closedAt, ResearchJobService.ALGORITHM_VERSION,
                        PENDING, "ATTEMPTING", null, 1, now, now)
                : existing.with(PENDING, "ATTEMPTING", existing.jobId(), existing.attempts() + 1, now, now);
        return save(next);
    }

    synchronized void submitted(String instId, Instant closedAt, String action, Instant now, String jobId) {
        Bucket existing = requireBucket(instId, closedAt, now);
        save(existing.with(action, null, jobId, existing.attempts(), existing.lastAttemptAt(), now));
    }

    synchronized void pending(String instId, Instant closedAt, String status, String reason, Instant now) {
        Bucket existing = requireBucket(instId, closedAt, now);
        save(existing.with(status, reason, existing.jobId(), existing.attempts(), existing.lastAttemptAt(), now));
    }

    synchronized void skipped(String instId, Instant closedAt, String reason, Instant now) {
        Bucket existing = requireBucket(instId, closedAt, now);
        save(existing.with(SKIPPED, reason, null, existing.attempts(), existing.lastAttemptAt(), now));
    }

    synchronized void failed(String instId, Instant closedAt, String reason, Instant now) {
        Bucket existing = requireBucket(instId, closedAt, now);
        save(existing.with(FAILED, reason, existing.jobId(), existing.attempts(), existing.lastAttemptAt(), now));
    }

    synchronized ObjectNode snapshot(ObjectMapper mapper, Map<String, Boolean> enabled, int maxCatchUpBuckets) {
        ObjectNode result = mapper.createObjectNode();
        result.put("taskType", ResearchJobService.JOB_TYPE).put("bar", ResearchJobService.BAR)
                .put("maxCatchUpBuckets", maxCatchUpBuckets);
        ArrayNode list = result.putArray("markets");
        int totalPending = 0;
        int totalSkipped = 0;
        Instant lastGapAt = null;
        for (String instId : ResearchMarkets.ALL) {
            List<Bucket> rows = rows(instId);
            List<Bucket> pending = rows.stream().filter(row -> RETRYABLE.contains(row.status())).toList();
            List<Bucket> skipped = rows.stream().filter(row -> SKIPPED.equals(row.status())).toList();
            totalPending += pending.size();
            totalSkipped += skipped.size();
            Instant gap = pending.stream().map(Bucket::closedAt).max(Comparator.naturalOrder()).orElse(null);
            if (gap != null && (lastGapAt == null || gap.isAfter(lastGapAt))) lastGapAt = gap;

            ObjectNode entry = list.addObject();
            entry.put("instId", instId).put("code", ResearchMarkets.code(instId)).put("bar", ResearchJobService.BAR)
                    .put("enabled", enabled.getOrDefault(instId, true))
                    .put("pendingCount", pending.size()).put("skippedCount", skipped.size())
                    .put("closingGapCount", pending.size());
            putInstant(entry, "lastClosedAt", rows.stream().map(Bucket::closedAt)
                    .max(Comparator.naturalOrder()).orElse(null));
            Long scanned = cursor(instId);
            putInstant(entry, "lastScannedCloseAt", scanned == null ? null : Instant.ofEpochMilli(scanned));
            putInstant(entry, "lastAttemptAt", rows.stream().map(Bucket::lastAttemptAt).filter(java.util.Objects::nonNull)
                    .max(Comparator.naturalOrder()).orElse(null));

            Bucket latestSuccess = rows.stream().filter(row -> SUBMITTED.equals(row.status()) || REUSED.equals(row.status()))
                    .max(Comparator.comparing(Bucket::updatedAt)).orElse(null);
            Bucket latestSkip = skipped.stream().max(Comparator.comparing(Bucket::updatedAt)).orElse(null);
            Bucket latestFailure = rows.stream().filter(row -> FAILED.equals(row.status())
                            || RETRYABLE.contains(row.status()))
                    .max(Comparator.comparing(Bucket::updatedAt)).orElse(null);
            putInstant(entry, "lastSuccessAt", latestSuccess == null ? null : latestSuccess.updatedAt());
            putInstant(entry, "lastSkipAt", latestSkip == null ? null : latestSkip.updatedAt());
            putNullableText(entry, "lastJobId", latestSuccess == null ? null : latestSuccess.jobId());
            putNullableText(entry, "lastError", latestFailure == null ? null : latestFailure.reason());
            putNullableText(entry, "lastSkipReason", latestSkip == null ? null : latestSkip.reason());
            putInstant(entry, "lastGapAt", gap);
            addBuckets(mapper, entry, "pendingBuckets", pending);
            addBuckets(mapper, entry, "skippedBuckets", skipped);
        }
        result.put("pendingCount", totalPending).put("skippedCount", totalSkipped).put("closingGapCount", totalPending);
        putInstant(result, "lastGapAt", lastGapAt);
        putInstant(result, "lastScannedCloseAt", ResearchMarkets.ALL.stream().map(this::cursor)
                .filter(java.util.Objects::nonNull).map(Instant::ofEpochMilli)
                .max(Comparator.naturalOrder()).orElse(null));

        ObjectNode legacy = ((ArrayNode) result.path("markets")).get(0).deepCopy();
        result.put("instId", ResearchMarkets.BTC);
        for (String field : List.of("lastClosedAt", "lastAttemptAt", "lastSuccessAt", "lastJobId",
                "lastError", "lastSkipAt", "lastSkipReason")) {
            if (legacy.has(field)) result.set(field, legacy.get(field));
        }
        return result;
    }

    synchronized List<Bucket> rows(String instId) {
        if (jdbc == null) {
            return memory.values().stream().filter(row -> row.instId().equals(instId))
                    .sorted(Comparator.comparing(Bucket::closedAt)).toList();
        }
        return jdbc.query("""
                SELECT market, timeframe, close_at_ms, algorithm_version, status, reason, job_id,
                       attempt_count, last_attempt_at_ms, updated_at_ms
                FROM quant_research_schedule_bucket
                WHERE market = ?
                ORDER BY close_at_ms
                """, (row, index) -> bucketRow(row), instId);
    }

    private Bucket requireBucket(String instId, Instant closedAt, Instant now) {
        Bucket existing = load(instId, closedAt.toEpochMilli());
        return existing != null ? existing : new Bucket(instId, ResearchJobService.BAR, closedAt,
                ResearchJobService.ALGORITHM_VERSION, PENDING, "DISCOVERED", null, 0, null, now);
    }

    private void skipIfOpen(String instId, long closedAt, String reason, Instant now) {
        Bucket existing = load(instId, closedAt);
        if (existing != null && terminal(existing.status())) return;
        save(new Bucket(instId, ResearchJobService.BAR, Instant.ofEpochMilli(closedAt),
                ResearchJobService.ALGORITHM_VERSION, SKIPPED, reason, null, 0, null, now));
    }

    private void skipIfMissing(String instId, long closedAt, String reason, Instant now) {
        if (load(instId, closedAt) != null) return;
        save(new Bucket(instId, ResearchJobService.BAR, Instant.ofEpochMilli(closedAt),
                ResearchJobService.ALGORITHM_VERSION, SKIPPED, reason, null, 0, null, now));
    }

    private Bucket load(String instId, long closedAt) {
        if (jdbc == null) return memory.get(key(instId, ResearchJobService.BAR, closedAt,
                ResearchJobService.ALGORITHM_VERSION));
        List<Bucket> rows = jdbc.query("""
                SELECT market, timeframe, close_at_ms, algorithm_version, status, reason, job_id,
                       attempt_count, last_attempt_at_ms, updated_at_ms
                FROM quant_research_schedule_bucket
                WHERE market = ? AND timeframe = ? AND close_at_ms = ? AND algorithm_version = ?
                """, (row, index) -> bucketRow(row), instId, ResearchJobService.BAR, closedAt,
                ResearchJobService.ALGORITHM_VERSION);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private static Bucket bucketRow(java.sql.ResultSet row) throws java.sql.SQLException {
        long lastAttempt = row.getLong("last_attempt_at_ms");
        boolean noAttempt = row.wasNull();
        return new Bucket(row.getString("market"), row.getString("timeframe"),
                Instant.ofEpochMilli(row.getLong("close_at_ms")), row.getString("algorithm_version"),
                row.getString("status"), row.getString("reason"), row.getString("job_id"),
                row.getInt("attempt_count"), noAttempt ? null : Instant.ofEpochMilli(lastAttempt),
                Instant.ofEpochMilli(row.getLong("updated_at_ms")));
    }

    private Bucket save(Bucket bucket) {
        if (jdbc == null) {
            memory.put(key(bucket.instId(), bucket.bar(), bucket.closedAt().toEpochMilli(),
                    bucket.algorithmVersion()), bucket);
            return bucket;
        }
        Object lastAttempt = bucket.lastAttemptAt() == null ? null : bucket.lastAttemptAt().toEpochMilli();
        int changed = jdbc.update("""
                UPDATE quant_research_schedule_bucket
                SET status = ?, reason = ?, job_id = ?, attempt_count = ?, last_attempt_at_ms = ?, updated_at_ms = ?
                WHERE market = ? AND timeframe = ? AND close_at_ms = ? AND algorithm_version = ?
                """, bucket.status(), bucket.reason(), bucket.jobId(), bucket.attempts(), lastAttempt,
                bucket.updatedAt().toEpochMilli(), bucket.instId(), bucket.bar(),
                bucket.closedAt().toEpochMilli(), bucket.algorithmVersion());
        if (changed == 0) {
            try {
                jdbc.update("""
                        INSERT INTO quant_research_schedule_bucket
                            (market, timeframe, close_at_ms, algorithm_version, status, reason, job_id,
                             attempt_count, last_attempt_at_ms, updated_at_ms)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, bucket.instId(), bucket.bar(), bucket.closedAt().toEpochMilli(),
                        bucket.algorithmVersion(), bucket.status(), bucket.reason(), bucket.jobId(),
                        bucket.attempts(), lastAttempt, bucket.updatedAt().toEpochMilli());
            } catch (DuplicateKeyException race) {
                jdbc.update("""
                        UPDATE quant_research_schedule_bucket
                        SET status = ?, reason = ?, job_id = ?, attempt_count = ?, last_attempt_at_ms = ?,
                            updated_at_ms = ?
                        WHERE market = ? AND timeframe = ? AND close_at_ms = ? AND algorithm_version = ?
                        """, bucket.status(), bucket.reason(), bucket.jobId(), bucket.attempts(), lastAttempt,
                        bucket.updatedAt().toEpochMilli(), bucket.instId(), bucket.bar(),
                        bucket.closedAt().toEpochMilli(), bucket.algorithmVersion());
            }
        }
        return bucket;
    }

    private Long cursor(String instId) {
        if (jdbc == null) return memoryCursors.get(instId);
        List<Long> rows = jdbc.query("""
                SELECT last_scanned_close_at_ms FROM quant_research_schedule_cursor
                WHERE market = ? AND timeframe = ? AND algorithm_version = ?
                """, (row, index) -> row.getLong(1), instId, ResearchJobService.BAR,
                ResearchJobService.ALGORITHM_VERSION);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private void saveCursor(String instId, long closedAt, Instant now) {
        if (jdbc == null) {
            memoryCursors.put(instId, closedAt);
            return;
        }
        int changed = jdbc.update("""
                UPDATE quant_research_schedule_cursor SET last_scanned_close_at_ms = ?, updated_at_ms = ?
                WHERE market = ? AND timeframe = ? AND algorithm_version = ?
                """, closedAt, now.toEpochMilli(), instId, ResearchJobService.BAR,
                ResearchJobService.ALGORITHM_VERSION);
        if (changed == 0) {
            try {
                jdbc.update("""
                        INSERT INTO quant_research_schedule_cursor
                            (market, timeframe, algorithm_version, last_scanned_close_at_ms, updated_at_ms)
                        VALUES (?, ?, ?, ?, ?)
                        """, instId, ResearchJobService.BAR, ResearchJobService.ALGORITHM_VERSION,
                        closedAt, now.toEpochMilli());
            } catch (DuplicateKeyException race) {
                jdbc.update("""
                        UPDATE quant_research_schedule_cursor SET last_scanned_close_at_ms = ?, updated_at_ms = ?
                        WHERE market = ? AND timeframe = ? AND algorithm_version = ?
                        """, closedAt, now.toEpochMilli(), instId, ResearchJobService.BAR,
                        ResearchJobService.ALGORITHM_VERSION);
            }
        }
    }

    private static boolean terminal(String status) {
        return List.of(SUBMITTED, REUSED, SKIPPED, FAILED).contains(status);
    }

    private static long aligned(Instant value) {
        if (value == null || Math.floorMod(value.toEpochMilli(), PERIOD_MS) != 0) {
            throw new IllegalArgumentException("收盘时间必须对齐 4H 周期。");
        }
        return value.toEpochMilli();
    }

    private static String key(String instId, String bar, long closeAt, String algorithmVersion) {
        return instId + "|" + bar + "|" + closeAt + "|" + algorithmVersion;
    }

    private static void addBuckets(ObjectMapper mapper, ObjectNode target, String field, List<Bucket> rows) {
        ArrayNode array = target.putArray(field);
        rows.stream().sorted(Comparator.comparing(Bucket::closedAt).reversed()).limit(10).forEach(row -> {
            ObjectNode item = array.addObject();
            item.put("instId", row.instId()).put("bar", row.bar()).put("status", row.status())
                    .put("attempts", row.attempts());
            putInstant(item, "closedAt", row.closedAt());
            putInstant(item, "lastAttemptAt", row.lastAttemptAt());
            putInstant(item, "updatedAt", row.updatedAt());
            putNullableText(item, "reason", row.reason());
            putNullableText(item, "jobId", row.jobId());
        });
    }

    private static void putInstant(ObjectNode target, String field, Instant value) {
        if (value == null) target.putNull(field); else target.put(field, value.toString());
    }

    private static void putNullableText(ObjectNode target, String field, String value) {
        if (value == null || value.isBlank()) target.putNull(field); else target.put(field, value);
    }

    public record Bucket(String instId, String bar, Instant closedAt, String algorithmVersion, String status,
            String reason, String jobId, int attempts, Instant lastAttemptAt, Instant updatedAt) {
        Bucket with(String nextStatus, String nextReason, String nextJobId, int nextAttempts,
                Instant nextAttemptAt, Instant nextUpdatedAt) {
            return new Bucket(instId, bar, closedAt, algorithmVersion, nextStatus, nextReason, nextJobId,
                    nextAttempts, nextAttemptAt, nextUpdatedAt);
        }
    }
}
