package com.stockvision.storage;

import jakarta.annotation.PostConstruct;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Durable fence shared by watchlist membership, cached market writes and history cleanup. */
@Repository
public class MarketHistoryLifecycle {
    // A reserved key outside the exchange instrument namespace. Serializes cold inserts with deletions.
    public static final String ARCHIVE_LOCK = "#archive";
    public enum Phase { ACTIVE, PENDING, RETIRED }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public MarketHistoryLifecycle(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(manager);
    }

    @PostConstruct
    void initialize() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS market_history_lifecycle (
                inst_id VARCHAR(48) NOT NULL PRIMARY KEY,
                phase VARCHAR(12) NOT NULL DEFAULT 'ACTIVE',
                generation BIGINT NOT NULL DEFAULT 0,
                purge_requested_at BIGINT NULL,
                INDEX idx_history_lifecycle_purge (phase, purge_requested_at)
            ) ENGINE=InnoDB
            """);
    }

    public <T> T withLock(String instId, Supplier<T> action) {
        return transactions.execute(status -> {
            lock(instId);
            return action.get();
        });
    }

    public <T> T withLocks(List<String> instIds, Supplier<T> action) {
        return transactions.execute(status -> {
            instIds.stream().distinct().sorted().forEach(this::lock);
            return action.get();
        });
    }

    public boolean whenActive(String instId, Runnable write) {
        return Boolean.TRUE.equals(withLock(instId, () -> {
            if (phase(instId) != Phase.ACTIVE) return false;
            write.run();
            return true;
        }));
    }

    public Phase phase(String instId) {
        var values = jdbc.queryForList("SELECT phase FROM market_history_lifecycle WHERE inst_id=?", String.class, instId);
        return values.isEmpty() ? Phase.ACTIVE : Phase.valueOf(values.getFirst());
    }

    public long generation(String instId) {
        var values = jdbc.queryForList("SELECT generation FROM market_history_lifecycle WHERE inst_id=?", Long.class, instId);
        return values.isEmpty() ? 0 : values.getFirst();
    }

    public boolean hasActiveWatchers(String instId) {
        // A locking/current read must not use an older REPEATABLE READ snapshot from the caller.
        return !jdbc.queryForList("SELECT 1 FROM market_watchlist_item WHERE active=TRUE AND inst_id=? LIMIT 1 FOR UPDATE",
                Integer.class, instId).isEmpty();
    }

    public void requestPurge(String instId, long now) {
        jdbc.update("""
            UPDATE market_history_lifecycle SET phase='PENDING',generation=generation+1,purge_requested_at=?
            WHERE inst_id=? AND phase='ACTIVE'
            """, now, instId);
    }

    public List<String> pendingPurges() {
        return jdbc.queryForList("""
            SELECT inst_id FROM market_history_lifecycle WHERE phase='PENDING'
            ORDER BY purge_requested_at,inst_id LIMIT 8
            """, String.class);
    }

    public void finishPurge(String instId) {
        jdbc.update("UPDATE market_history_lifecycle SET phase='RETIRED',purge_requested_at=NULL WHERE inst_id=? AND phase='PENDING'", instId);
    }

    public void reactivate(String instId) {
        jdbc.update("UPDATE market_history_lifecycle SET phase='ACTIVE' WHERE inst_id=? AND phase='RETIRED'", instId);
    }

    private void lock(String instId) {
        // Take the exclusive row lock on the duplicate path too; do not upgrade two shared locks.
        jdbc.update("INSERT INTO market_history_lifecycle(inst_id) VALUES (?) ON DUPLICATE KEY UPDATE inst_id=VALUES(inst_id)", instId);
        Objects.requireNonNull(jdbc.queryForObject("SELECT generation FROM market_history_lifecycle WHERE inst_id=? FOR UPDATE", Long.class, instId));
    }
}
