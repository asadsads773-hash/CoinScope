package com.stockvision.storage;

import com.stockvision.crypto.Candle;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.web.server.ResponseStatusException;

@Repository
@ConditionalOnProperty(name = "coinscope.storage.enabled", havingValue = "true")
public class TieredCandleStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final TransactionTemplate catalogTransaction;
    private final int hotDays;
    private final ClickHouseCandleClient cold;
    private final Map<String, Long> instruments = new ConcurrentHashMap<>();
    private final Map<String, Integer> intervals = new ConcurrentHashMap<>();
    private static final String PLACEHOLDERS = "?,?,?,?,?,?,?,?,?,?,?,?,?,?";
    private static final String UPDATE_FIELDS = "open_price=VALUES(open_price),high_price=VALUES(high_price),low_price=VALUES(low_price),"
            + "close_price=VALUES(close_price),volume=VALUES(volume),quote_volume=VALUES(quote_volume),state=VALUES(state),"
            + "source=VALUES(source),received_at=VALUES(received_at),version=VALUES(version)";
    public TieredCandleStore(JdbcTemplate jdbc, TransactionTemplate transaction, MarketStorageSchema schema, ClickHouseCandleClient cold,
            @Value("${coinscope.storage.hot-days:2}") int hotDays) {
        this.jdbc = jdbc; this.transaction = transaction; this.cold = cold;
        this.hotDays=hotDays;
        this.catalogTransaction=new TransactionTemplate(transaction.getTransactionManager());
        this.catalogTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    public long instrument(String code) {
        return instruments.computeIfAbsent(code, key -> catalogTransaction.execute(status -> {
            String[] assets = key.split("-");
            jdbc.update("INSERT IGNORE INTO market_instrument (venue,external_code,market_type,base_asset,quote_asset) VALUES ('OKX',?,?,?,?)",
                    key, key.endsWith("-SWAP") ? "SWAP" : "SPOT", assets[0], assets[1]);
            return jdbc.queryForObject("SELECT instrument_id FROM market_instrument WHERE venue='OKX' AND external_code=?", Long.class, key);
        }));
    }
    public int interval(String bar) {
        return intervals.computeIfAbsent(bar, key -> {
            var ids = jdbc.queryForList("SELECT interval_id FROM market_interval WHERE code=?", Integer.class, key);
            if (ids.isEmpty()) throw new IllegalArgumentException("Unsupported storage interval: " + key);
            return ids.get(0);
        });
    }
    public List<Candle> read(String code, String bar, Long before, int limit) {
        return read(code, bar, before, limit, false);
    }
    List<Candle> read(String code, String bar, Long before, int limit, boolean serverOnly) {
        long id = instrument(code); int interval = interval(bar);
        var hot = jdbc.query("SELECT " + StoredCandle.COLUMNS + " FROM market_candle_hot WHERE instrument_id=? AND interval_id=? AND price_basis=0"
                + (before == null ? "" : " AND open_time<?") + " ORDER BY open_time DESC LIMIT " + limit,
                StoredCandle::fromSql, before == null ? new Object[]{id, interval} : new Object[]{id, interval, before});
        Long minimum = hot.size() == limit ? hot.get(hot.size() - 1).openTime() : null;
        var merged = new TreeMap<Long, StoredCandle>(Comparator.reverseOrder());
        try {
            cold.read(id, interval, before, limit, minimum).forEach(row -> merged.put(row.openTime(), row));
        } catch (RuntimeException ex) {
            // Return complete recent hot pages; never silently claim a partial cold page is complete.
            if (hot.size() < limit) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "历史数据库暂不可用，请稍后重试。", ex);
        }
        hot.forEach(row -> merged.merge(row.openTime(), row, (a,b) -> a.version() > b.version() ? a : b));
        return merged.values().stream().filter(row -> !serverOnly || row.source() == 1)
                .limit(limit).map(StoredCandle::toCandle).toList();
    }
    public long coverage(String code, String bar, long start, long end) {
        long id = existingInstrument(code);
        if (id == 0) return 0;
        int interval = interval(bar);
        Set<Long> times = new HashSet<>(jdbc.queryForList("SELECT DISTINCT open_time FROM market_candle_hot"
                + " WHERE instrument_id=? AND interval_id=? AND price_basis=0 AND state=2"
                + " AND open_time>=? AND open_time<?", Long.class, id, interval, start, end));
        times.addAll(cold.confirmedTimes(id, interval, start, end));
        return times.size();
    }
    long existingInstrument(String code) {
        Long cached = instruments.get(code);
        if (cached != null) return cached;
        var ids = jdbc.queryForList("SELECT instrument_id FROM market_instrument"
                + " WHERE venue='OKX' AND external_code=?", Long.class, code);
        return ids.isEmpty() ? 0 : ids.getFirst();
    }
    public void write(String code, String bar, List<Candle> values, int source) {
        if (values.isEmpty()) return;
        long id = instrument(code); int period = interval(bar);
        // Stable lock ordering also removes duplicate timestamps within a page.
        var incoming = new TreeMap<Long, Candle>();
        values.forEach(candle -> incoming.put(Instant.parse(candle.datetime()).toEpochMilli(), candle));
        transaction.executeWithoutResult(status -> {
            List<StoredCandle> seeds = incoming.entrySet().stream().map(e -> stored(id, period, e.getKey(), e.getValue(), source, 0)).toList();
            jdbc.batchUpdate("INSERT IGNORE INTO market_candle_hot (" + StoredCandle.COLUMNS + ") VALUES (" + PLACEHOLDERS + ")",
                    seeds.stream().map(StoredCandle::arguments).toList());
            String times = incoming.keySet().stream().map(Object::toString).collect(Collectors.joining(","));
            var current = jdbc.query("SELECT " + StoredCandle.COLUMNS + " FROM market_candle_hot WHERE instrument_id=? AND interval_id=? AND price_basis=0 AND open_time IN ("
                    + times + ") ORDER BY open_time FOR UPDATE", StoredCandle::fromSql, id, period);
            // A purged candle can reappear in a backfill or delayed push. Restore its cold revision
            // before applying confirmation/volume guards; retention must not reset the version.
            var missing = current.stream().filter(row -> row.version()==0
                    && row.openTime()<Instant.now().minusSeconds(hotDays*86400L).toEpochMilli()).toList();
            Map<String,StoredCandle> baselines=missing.isEmpty()?Map.of():cold.verify(missing);
            if (!baselines.isEmpty()) jdbc.batchUpdate("INSERT INTO market_candle_hot (" + StoredCandle.COLUMNS + ") VALUES (" + PLACEHOLDERS + ") ON DUPLICATE KEY UPDATE " + UPDATE_FIELDS,
                    baselines.values().stream().map(StoredCandle::arguments).toList());
            var changed = new ArrayList<StoredCandle>();
            for (StoredCandle original : current) {
                StoredCandle previous=baselines.getOrDefault(original.key(),original);
                StoredCandle next = stored(id, period, previous.openTime(), incoming.get(previous.openTime()), source, 0);
                if (previous.version() == 0 || accept(previous, next)) {
                    next = new StoredCandle(id, period, 0, next.openTime(), next.open(), next.high(), next.low(), next.close(),
                            next.volume() == null ? previous.volume() : next.volume(), next.quoteVolume() == null ? previous.quoteVolume() : next.quoteVolume(),
                            next.state() == 0 ? previous.state() : next.state(), source, next.receivedAt(), 0);
                    if (previous.version() == 0 || !next.samePayload(previous)
                            || next.state()==2 && source==1 && previous.source()!=1) changed.add(next);
                }
            }
            if (changed.isEmpty()) return;
            // Allocated in the same transaction, after row locks; each shard has its own durable counter.
            jdbc.update("UPDATE market_storage_sequence SET revision=revision+? WHERE id=1", changed.size());
            long last = jdbc.queryForObject("SELECT revision FROM market_storage_sequence WHERE id=1", Long.class);
            var revised = new ArrayList<StoredCandle>();
            for (int i = 0; i < changed.size(); i++) {
                StoredCandle n = changed.get(i);
                revised.add(new StoredCandle(id,period,0,n.openTime(),n.open(),n.high(),n.low(),n.close(),n.volume(),n.quoteVolume(),n.state(),source,n.receivedAt(),last-changed.size()+i+1));
            }
            jdbc.batchUpdate("INSERT INTO market_candle_hot (" + StoredCandle.COLUMNS + ") VALUES (" + PLACEHOLDERS + ") ON DUPLICATE KEY UPDATE " + UPDATE_FIELDS,
                    revised.stream().map(StoredCandle::arguments).toList());
            var archived = revised.stream().filter(row -> row.state() != 1).map(StoredCandle::arguments).toList();
            if (!archived.isEmpty()) jdbc.batchUpdate("INSERT INTO market_candle_outbox (" + StoredCandle.COLUMNS + ") VALUES (" + PLACEHOLDERS + ") ON DUPLICATE KEY UPDATE " + UPDATE_FIELDS,
                    archived);
        });
    }
    private static boolean accept(StoredCandle previous, StoredCandle next) {
        if (previous.state() == 2 && next.state() != 2) return false;
        if (previous.state() == 2 && previous.source() == 1 && next.source() == 2) return false;
        if (next.state() == 2 && next.source() == 1) return true; // REST can correct final volume downward.
        if (next.state() > previous.state()) return true;
        return next.volume() != null && (previous.volume() == null || next.volume().compareTo(previous.volume()) >= 0);
    }
    private static StoredCandle stored(long id, int bar, long time, Candle candle, int source, long version) {
        return new StoredCandle(id,bar,0,time,candle.open(),candle.high(),candle.low(),candle.close(),
                number(candle.volume()),number(candle.quoteVolume()),candle.confirmed()==null?0:candle.confirmed()?2:1,source,Instant.now().toEpochMilli(),version);
    }
    private static BigDecimal number(String value) { return value == null || value.isBlank() ? null : new BigDecimal(value); }
}
