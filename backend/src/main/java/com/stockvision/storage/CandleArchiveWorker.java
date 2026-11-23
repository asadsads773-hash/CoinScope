package com.stockvision.storage;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** At least once delivery. Read-back verification precedes deletion of the exact hot revision. */
@Component
@EnableScheduling
@ConditionalOnProperty(name = "coinscope.storage.enabled", havingValue = "true")
public class CandleArchiveWorker {
    private static final Logger LOG = LoggerFactory.getLogger(CandleArchiveWorker.class);
    private final JdbcTemplate jdbc;
    private final MarketHistoryLifecycle lifecycle;
    private final ClickHouseCandleClient cold;
    private final MarketStorageSchema schema;
    private final int batchSize, hotDays;
    private volatile String lastSuccess, lastError;
    private volatile long delivered;
    private volatile long nextAttempt;
    private int failures;
    public CandleArchiveWorker(JdbcTemplate jdbc, MarketHistoryLifecycle lifecycle, ClickHouseCandleClient cold,
            MarketStorageSchema schema, @Value("${coinscope.storage.archive-batch-size:1000}") int batchSize,
            @Value("${coinscope.storage.hot-days:2}") int hotDays) {
        if (batchSize < 1 || batchSize > 5000 || hotDays < 1) throw new IllegalArgumentException("Invalid candle storage settings");
        this.jdbc=jdbc; this.lifecycle=lifecycle; this.cold=cold; this.schema=schema; this.batchSize=batchSize; this.hotDays=hotDays;
    }
    @Scheduled(fixedDelayString = "${coinscope.storage.archive-delay-ms:1000}", scheduler = "marketStorageScheduler")
    public void archive() {
        if (System.currentTimeMillis()<nextAttempt) return;
        try {
            // A purge cannot race a previously read outbox batch into the cold store, even
            // when archiving and cleanup run on different backends sharing these databases.
            int sent = lifecycle.withLock(MarketHistoryLifecycle.ARCHIVE_LOCK, this::archiveBatch);
            if (sent > 0) {
                delivered += sent;
                lastSuccess = Instant.now().toString();
            }
            lastError=null; failures=0; nextAttempt=0;
        } catch (RuntimeException ex) {
            Throwable cause=ex;
            while (cause.getCause()!=null) cause=cause.getCause();
            if (lastError == null) LOG.warn("Candle archive paused: {}; pending payloads remain in MySQL", cause.getMessage());
            lastError="历史归档暂不可用，待写数据保留在 MySQL，后台将自动重试。";
            failures=Math.min(6,failures+1);
            nextAttempt=System.currentTimeMillis()+Math.min(60000L,1000L*(1L<<failures));
        }
    }
    private int archiveBatch() {
        List<StoredCandle> pending = jdbc.query("SELECT " + StoredCandle.COLUMNS
                + " FROM market_candle_outbox ORDER BY queued_at LIMIT " + batchSize, StoredCandle::fromSql);
        long boundary = Instant.now().minusSeconds(hotDays * 86400L).toEpochMilli();
        if (pending.isEmpty()) {
            // Previously archived recent rows become eligible for hot eviction later.
            jdbc.update("INSERT IGNORE INTO market_candle_outbox (" + StoredCandle.COLUMNS + ") SELECT "
                    + StoredCandle.COLUMNS + " FROM market_candle_hot WHERE open_time<? AND state<>1 LIMIT " + batchSize, boundary);
            return 0;
        }
        cold.insert(pending);
        Map<String, StoredCandle> verified = cold.verify(pending);
        for (StoredCandle row : pending) {
            StoredCandle saved = verified.get(row.key());
            if (saved == null || saved.version() < row.version()
                    || saved.version() == row.version() && (!saved.samePayload(row) || saved.source()!=row.source()
                        || !java.util.Objects.equals(saved.receivedAt(),row.receivedAt()))) {
                throw new IllegalStateException("Archive verification failed for " + row.key() + "; MySQL payload retained");
            }
        }
        String expired=keys(pending.stream().filter(row -> row.openTime()<boundary).toList());
        if (!expired.isEmpty()) jdbc.update("DELETE FROM market_candle_hot WHERE state<>1 AND (instrument_id,interval_id,price_basis,open_time,version) IN ("+expired+")");
        jdbc.update("DELETE FROM market_candle_outbox WHERE (instrument_id,interval_id,price_basis,open_time,version) IN ("+keys(pending)+")");
        return pending.size();
    }
    private static String keys(List<StoredCandle> rows) {
        return rows.stream().map(row -> "("+row.instrumentId()+","+row.intervalId()+","+row.priceBasis()+","+row.openTime()+","+row.version()+")")
                .collect(Collectors.joining(","));
    }
    @Scheduled(initialDelay = 60000, fixedDelay = 3600000, scheduler = "marketStorageScheduler")
    public void maintainPartitions() {
        try {
            schema.extendPartitions();
            // Dropping an empty partition requires a maintenance write barrier: a backfill can
            // insert between an emptiness check and DDL. Keep empty partitions until that barrier exists.
        } catch (RuntimeException ex) { LOG.warn("Candle partition maintenance deferred: {}", ex.getClass().getSimpleName()); }
    }
    public Map<String,Object> status(boolean exactCounts) {
        var result=new LinkedHashMap<String,Object>();
        result.put("mode","mysql-clickhouse"); result.put("hotDays",hotDays);
        result.put("pending",!jdbc.queryForList("SELECT 1 FROM market_candle_outbox LIMIT 1").isEmpty());
        result.put("deliveredThisRun",delivered); result.put("lastSuccess",lastSuccess); result.put("warning",lastError);
        result.put("retryAt",nextAttempt==0?null:Instant.ofEpochMilli(nextAttempt).toString());
        result.put("migration",jdbc.queryForList("SELECT name,completed_at,row_count FROM market_storage_migration"));
        if (exactCounts) {
            result.put("hotRows",jdbc.queryForObject("SELECT COUNT(*) FROM market_candle_hot",Long.class));
            result.put("pendingRows",jdbc.queryForObject("SELECT COUNT(*) FROM market_candle_outbox",Long.class));
            try { result.put("coldRows",cold.count()); }
            catch (RuntimeException ex) { result.put("warning","ClickHouse 暂不可用，无法统计历史条数。"); }
        }
        return result;
    }
}
