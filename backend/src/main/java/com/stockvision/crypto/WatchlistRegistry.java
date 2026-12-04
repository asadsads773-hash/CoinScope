package com.stockvision.crypto;

import jakarta.annotation.PostConstruct;
import com.stockvision.storage.MarketHistoryLifecycle;
import com.stockvision.storage.MarketHistoryLifecycle.Phase;
import java.time.Clock;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** Browser-owned watchlists with permanent deletion tombstones and exact spot/swap identifiers. */
@Service
public class WatchlistRegistry {
    private static final int MAX_ITEMS = 32;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final CryptoMarketDataService market;
    private final WatchlistHistoryJobStore history;
    private final MarketHistoryLifecycle lifecycle;
    private final Clock clock;

    @Autowired
    public WatchlistRegistry(JdbcTemplate jdbc, PlatformTransactionManager manager,
            CryptoMarketDataService market, WatchlistHistoryJobStore history, MarketHistoryLifecycle lifecycle) {
        this(jdbc, new TransactionTemplate(manager), market, history, lifecycle, Clock.systemUTC());
    }

    WatchlistRegistry(JdbcTemplate jdbc, TransactionTemplate transactions, CryptoMarketDataService market,
            WatchlistHistoryJobStore history, MarketHistoryLifecycle lifecycle, Clock clock) {
        this.jdbc = jdbc; this.transactions = transactions; this.market = market; this.history = history;
        this.lifecycle = lifecycle; this.clock = clock;
    }

    @PostConstruct void initialize() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS market_watchlist_owner (
                owner_id VARCHAR(36) NOT NULL PRIMARY KEY,
                revision BIGINT NOT NULL DEFAULT 0
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS market_watchlist_item (
                owner_id VARCHAR(36) NOT NULL,
                inst_id VARCHAR(48) NOT NULL,
                active BOOLEAN NOT NULL DEFAULT TRUE,
                updated_at BIGINT NOT NULL,
                PRIMARY KEY (owner_id, inst_id),
                INDEX idx_market_watchlist_active (active, inst_id)
            ) ENGINE=InnoDB
            """);
    }

    public Snapshot snapshot(String rawOwner) {
        String owner = owner(rawOwner);
        return withHistory(Objects.requireNonNull(transactions.execute(status -> {
            lock(owner);
            return read(owner);
        })));
    }

    public List<String> instrumentIds(String rawOwner) {
        return active(owner(rawOwner));
    }

    /** Legacy local lists can seed missing rows, but cannot revive a server-side deletion. */
    public Snapshot migrate(String rawOwner, List<String> rawInstIds) {
        String owner = owner(rawOwner);
        List<String> ids = normalize(rawInstIds);
        return withHistory(Objects.requireNonNull(transactions.execute(status -> lifecycle.withLocks(ids, () -> {
            lock(owner);
            List<String> active = active(owner);
            for (String id : ids) {
                // Only an explicit add can re-enable storage after the last watcher removed it.
                if (lifecycle.phase(id) != Phase.ACTIVE) continue;
                // The PK includes inactive rows. INSERT IGNORE deliberately preserves their tombstones.
                Long present = jdbc.queryForObject("SELECT COUNT(*) FROM market_watchlist_item WHERE owner_id=? AND inst_id=?", Long.class, owner, id);
                if (present != null && present > 0) continue;
                if (active.size() >= MAX_ITEMS) throw full();
                jdbc.update("INSERT IGNORE INTO market_watchlist_item(owner_id,inst_id,active,updated_at) VALUES(?,?,TRUE,?)",
                        owner, id, clock.millis());
                active = active(owner);
            }
            increment(owner);
            return read(owner);
        }))));
    }

    public Snapshot add(String rawOwner, String rawInstId) {
        String owner = owner(rawOwner), instId = CryptoMarketDataService.validateInstId(rawInstId);
        // Provider failures cannot erase an existing item, and no network request holds a database lock.
        CryptoTicker ticker = market.getTicker(instId);
        if (ticker == null || !instId.equals(ticker.instId()))
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "交易所未返回所选品种的有效行情，原有自选保持保存。");
        return withHistory(Objects.requireNonNull(transactions.execute(status -> lifecycle.withLock(instId, () -> {
            lock(owner);
            Phase phase = lifecycle.phase(instId);
            if (phase == Phase.PENDING) throw new ResponseStatusException(HttpStatus.CONFLICT, "该品种的历史数据正在清理，请稍后再添加。");
            List<String> active = active(owner);
            if (!active.contains(instId) && active.size() >= MAX_ITEMS) throw full();
            jdbc.update("""
                INSERT INTO market_watchlist_item(owner_id,inst_id,active,updated_at) VALUES(?,?,TRUE,?)
                ON DUPLICATE KEY UPDATE active=TRUE,updated_at=VALUES(updated_at)
                """, owner, instId, clock.millis());
            if (phase == Phase.RETIRED) lifecycle.reactivate(instId);
            increment(owner);
            return read(owner);
        }))));
    }

    public Snapshot remove(String rawOwner, String rawInstId) {
        String owner = owner(rawOwner), instId = CryptoMarketDataService.validateInstId(rawInstId);
        return withHistory(Objects.requireNonNull(transactions.execute(status -> lifecycle.withLock(instId, () -> {
            lock(owner);
            boolean wasActive = jdbc.queryForList("SELECT active FROM market_watchlist_item WHERE owner_id=? AND inst_id=? FOR UPDATE",
                    Boolean.class, owner, instId).stream().anyMatch(Boolean.TRUE::equals);
            // An absent item also needs a tombstone: a delayed local migration must not resurrect it.
            jdbc.update("""
                INSERT INTO market_watchlist_item(owner_id,inst_id,active,updated_at) VALUES(?,?,FALSE,?)
                ON DUPLICATE KEY UPDATE active=FALSE,updated_at=VALUES(updated_at)
                """, owner, instId, clock.millis());
            if (wasActive && !lifecycle.hasActiveWatchers(instId)) {
                lifecycle.requestPurge(instId, clock.millis());
                jdbc.update("DELETE FROM market_watchlist_history_job WHERE inst_id=?", instId);
            }
            increment(owner);
            return read(owner);
        }))));
    }

    private void lock(String owner) {
        jdbc.update("INSERT IGNORE INTO market_watchlist_owner(owner_id,revision) VALUES(?,0)", owner);
        jdbc.queryForObject("SELECT revision FROM market_watchlist_owner WHERE owner_id=? FOR UPDATE", Long.class, owner);
    }

    private Core read(String owner) {
        Long revision = jdbc.queryForObject("SELECT revision FROM market_watchlist_owner WHERE owner_id=?", Long.class, owner);
        return new Core(List.copyOf(active(owner)), revision == null ? 0 : revision);
    }

    private List<String> active(String owner) {
        return jdbc.queryForList("SELECT inst_id FROM market_watchlist_item WHERE owner_id=? AND active=TRUE ORDER BY updated_at,inst_id",
                String.class, owner);
    }

    private void increment(String owner) {
        jdbc.update("UPDATE market_watchlist_owner SET revision=revision+1 WHERE owner_id=?", owner);
    }

    private Snapshot withHistory(Core core) {
        // The membership snapshot may already be stale. Recheck under the same gates as removal.
        var missing = history.missingJobs(core.instIds());
        if (!missing.isEmpty()) lifecycle.withLocks(missing, () -> {
            var eligible = missing.stream().filter(id -> lifecycle.phase(id) == Phase.ACTIVE && lifecycle.hasActiveWatchers(id)).toList();
            history.ensureJobs(eligible);
            return null;
        });
        return new Snapshot(core.instIds(), core.revision(), history.history(core.instIds()));
    }

    private static List<String> normalize(List<String> input) {
        if (input == null || input.size() > MAX_ITEMS)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "自选迁移需要至多 32 个品种的列表。");
        LinkedHashSet<String> result = new LinkedHashSet<>();
        input.forEach(id -> result.add(CryptoMarketDataService.validateInstId(id)));
        return List.copyOf(result);
    }

    private static String owner(String value) {
        try {
            String canonical = UUID.fromString(value).toString();
            if (!canonical.equalsIgnoreCase(value)) throw new IllegalArgumentException();
            return canonical;
        } catch (RuntimeException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "自选浏览器标识无效。");
        }
    }

    private static ResponseStatusException full() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "自选最多保存 32 个品种，请先移除不需要的品种。");
    }

    private record Core(List<String> instIds, long revision) { }
    public record Snapshot(List<String> instIds, long revision, Object history) { }
}
