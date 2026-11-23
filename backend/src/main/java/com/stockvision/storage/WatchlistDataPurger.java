package com.stockvision.storage;

import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Retries only durable cleanup requests created by an actual last-owner removal. */
@Component
@EnableScheduling
public class WatchlistDataPurger {
    private static final Logger LOG = LoggerFactory.getLogger(WatchlistDataPurger.class);
    private final JdbcTemplate jdbc;
    private final MarketHistoryLifecycle lifecycle;
    private final ObjectProvider<ClickHouseCandleClient> coldClient;

    public WatchlistDataPurger(JdbcTemplate jdbc, MarketHistoryLifecycle lifecycle,
            ObjectProvider<ClickHouseCandleClient> coldClient) {
        this.jdbc = jdbc;
        this.lifecycle = lifecycle;
        this.coldClient = coldClient;
    }

    @Scheduled(fixedDelayString = "${coinscope.watchlist-history.purge-delay-ms:15000}", scheduler = "marketStorageScheduler")
    public void retryPending() {
        for (String instId : lifecycle.pendingPurges()) {
            try {
                lifecycle.withLock(MarketHistoryLifecycle.ARCHIVE_LOCK, () -> lifecycle.withLock(instId, () -> {
                    purge(instId);
                    return null;
                }));
            } catch (RuntimeException ex) {
                LOG.warn("Watchlist market purge for {} will retry: {}", instId, ex.getMessage());
            }
        }
    }

    private void purge(String instId) {
        // A stale scheduler result is not permission to delete, even on another backend instance.
        if (lifecycle.phase(instId) != MarketHistoryLifecycle.Phase.PENDING || lifecycle.hasActiveWatchers(instId)) {
            return;
        }
        ClickHouseCandleClient cold = coldClient.getIfAvailable();
        List<Long> storedIds = cold != null || catalogExists()
                ? jdbc.queryForList("SELECT instrument_id FROM market_instrument WHERE venue='OKX' AND external_code=?",
                        Long.class, instId)
                : List.of();
        if (!storedIds.isEmpty()) {
            // A DB previously used with tiered storage can still have a cold copy if the
            // feature flag is currently off. Wait for it to come back rather than lose the request.
            if (cold == null) throw new IllegalStateException("Tiered storage must be available to confirm cleanup");
            long instrumentId = storedIds.getFirst();
            // A timed-out mutation can still run on the server. It must never match candles
            // with revisions allocated after this instrument is explicitly re-added.
            long throughVersion = Objects.requireNonNull(jdbc.queryForObject(
                    "SELECT revision FROM market_storage_sequence WHERE id=1", Long.class));
            cold.deleteInstrument(instrumentId, throughVersion);
            jdbc.update("DELETE FROM market_candle_outbox WHERE instrument_id=?", instrumentId);
            jdbc.update("DELETE FROM market_candle_hot WHERE instrument_id=?", instrumentId);
        }
        jdbc.update("DELETE FROM crypto_candle_history WHERE inst_id=?", instId);
        jdbc.update("DELETE FROM crypto_ticker_latest WHERE inst_id=?", instId);
        jdbc.update("DELETE FROM crypto_funding_observation WHERE inst_id=?", instId);
        jdbc.update("DELETE FROM crypto_history_import_progress WHERE inst_id=?", instId);
        jdbc.update("DELETE FROM market_watchlist_history_job WHERE inst_id=?", instId);
        // MySQL deletes and RETIRED commit together. If this commit fails after the cold
        // mutation succeeds, PENDING survives and retrying the cold delete is a no-op.
        lifecycle.finishPurge(instId);
    }

    private boolean catalogExists() {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM information_schema.tables
            WHERE table_schema=DATABASE() AND table_name='market_instrument')
            """, Boolean.class));
    }
}
