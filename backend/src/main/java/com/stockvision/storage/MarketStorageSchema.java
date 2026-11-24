package com.stockvision.storage;

import jakarta.annotation.PostConstruct;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Versioned additive migration. Legacy history and import checkpoints are never deleted. */
@Component
@ConditionalOnProperty(name = "coinscope.storage.enabled", havingValue = "true")
public class MarketStorageSchema {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    public MarketStorageSchema(JdbcTemplate jdbc, TransactionTemplate transaction) {
        this.jdbc = jdbc; this.transaction = transaction;
    }
    @PostConstruct
    public void initialize() throws Exception {
        String sql = new ClassPathResource("storage/mysql.sql").getContentAsString(StandardCharsets.UTF_8);
        LocalDate start = LocalDate.now(ZoneOffset.UTC).minusDays(2);
        var partitions = new ArrayList<String>();
        partitions.add("PARTITION p_legacy VALUES LESS THAN (" + millis(start) + ")");
        for (int i = 0; i < 17; i++) partitions.add(partition(start.plusDays(i)));
        partitions.add("PARTITION p_future VALUES LESS THAN MAXVALUE");
        sql = sql.replace("__PARTITIONS__", String.join(",\n", partitions));
        for (String statement : sql.replaceAll("(?m)^--.*$", "").split(";")) {
            if (!statement.isBlank()) jdbc.execute(statement);
        }
        seedIntervals();
        migrateLegacy();
    }
    private void seedIntervals() {
        // Keep legacy IDs (including retired 1m/5m) stable for existing SQL/ClickHouse rows.
        String[] codes = {"1m", "3m", "5m", "15m", "30m", "1H", "2H", "4H", "6H", "12H", "1D", "2D", "3D", "1W", "1M", "3M",
                "6Hutc", "12Hutc", "1Dutc", "2Dutc", "3Dutc", "1Wutc", "1Mutc", "3Mutc"};
        Integer[] seconds = {60, 180, 300, 900, 1800, 3600, 7200, 14400, 21600, 43200, 86400, 172800, 259200, 604800, null, null,
                21600, 43200, 86400, 172800, 259200, 604800, null, null};
        for (int i = 0; i < codes.length; i++) jdbc.update("INSERT IGNORE INTO market_interval VALUES (?, ?, ?, ?, ?)",
                i + 1, codes[i], seconds[i], seconds[i] == null ? (codes[i].startsWith("3") ? 3 : 1) : null,
                i < 8 || codes[i].endsWith("utc") ? "UTC" : "Asia/Shanghai");
    }
    private void migrateLegacy() {
        if (jdbc.queryForObject("SELECT COUNT(*) FROM market_storage_migration WHERE name='legacy_candles_v2'", Long.class) != 0) return;
        boolean exists = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='crypto_candle_history'", Long.class) != 0;
        transaction.executeWithoutResult(status -> {
            if (exists) {
                jdbc.update("""
                    INSERT IGNORE INTO market_instrument (venue, external_code, market_type, base_asset, quote_asset)
                    SELECT DISTINCT 'OKX', inst_id, IF(inst_id LIKE '%-SWAP','SWAP','SPOT'),
                        SUBSTRING_INDEX(inst_id,'-',1), SUBSTRING_INDEX(SUBSTRING_INDEX(inst_id,'-',2),'-',-1)
                    FROM crypto_candle_history ORDER BY inst_id
                    """);
                String select = """
                    SELECT i.instrument_id, b.interval_id, 0, CAST(ROUND(UNIX_TIMESTAMP(c.candle_time)*1000) AS SIGNED),
                        c.`open`, c.high, c.low, c.`close`, CAST(NULLIF(c.volume,'') AS DECIMAL(36,18)),
                        CAST(NULLIF(c.quote_volume,'') AS DECIMAL(36,18)),
                        IF(c.confirmed IS NULL,0,IF(c.confirmed=1,2,1)), 0, NULL, 1
                    FROM crypto_candle_history c
                    JOIN market_instrument i ON i.venue='OKX' AND i.external_code=BINARY c.inst_id
                    JOIN market_interval b ON b.code=BINARY c.bar
                    """;
                jdbc.update("INSERT IGNORE INTO market_candle_hot (" + StoredCandle.COLUMNS + ") " + select);
                long expected = jdbc.queryForObject("SELECT COUNT(*) FROM crypto_candle_history", Long.class);
                long actual = jdbc.queryForObject("SELECT COUNT(*) FROM market_candle_hot", Long.class);
                long mismatched = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM crypto_candle_history c
                    JOIN market_instrument i ON i.venue='OKX' AND i.external_code=BINARY c.inst_id
                    JOIN market_interval b ON b.code=BINARY c.bar
                    JOIN market_candle_hot h ON h.instrument_id=i.instrument_id AND h.interval_id=b.interval_id
                      AND h.price_basis=0 AND h.open_time=CAST(ROUND(UNIX_TIMESTAMP(c.candle_time)*1000) AS SIGNED)
                    WHERE NOT(h.open_price <=> c.`open`) OR NOT(h.high_price <=> c.high)
                       OR NOT(h.low_price <=> c.low) OR NOT(h.close_price <=> c.`close`)
                       OR NOT(h.volume <=> CAST(NULLIF(c.volume,'') AS DECIMAL(36,18)))
                       OR NOT(h.quote_volume <=> CAST(NULLIF(c.quote_volume,'') AS DECIMAL(36,18)))
                       OR h.state<>IF(c.confirmed IS NULL,0,IF(c.confirmed=1,2,1))
                    """, Long.class);
                if (expected != actual || mismatched != 0) throw new IllegalStateException("Legacy candle migration count/payload mismatch; old table preserved.");
                jdbc.update("INSERT IGNORE INTO market_candle_outbox (" + StoredCandle.COLUMNS + ") SELECT " + StoredCandle.COLUMNS + " FROM market_candle_hot WHERE state<>1");
                jdbc.update("INSERT INTO market_storage_migration VALUES ('legacy_candles_v2',UTC_TIMESTAMP(3),?)", expected);
            } else jdbc.update("INSERT INTO market_storage_migration VALUES ('legacy_candles_v2',UTC_TIMESTAMP(3),0)");
        });
    }
    public void extendPartitions() {
        // Only split p_future. Existing history partitions and data are never dropped here.
        LocalDate end = LocalDate.now(ZoneOffset.UTC).plusDays(14);
        Long lastBound = jdbc.queryForObject("""
            SELECT MAX(CAST(partition_description AS SIGNED)) FROM information_schema.partitions
            WHERE table_schema=DATABASE() AND table_name='market_candle_hot' AND partition_name<>'p_future'
            """, Long.class);
        LocalDate next = java.time.Instant.ofEpochMilli(lastBound).atOffset(ZoneOffset.UTC).toLocalDate();
        var parts = new ArrayList<String>();
        while (!next.isAfter(end)) { parts.add(partition(next)); next = next.plusDays(1); }
        if (!parts.isEmpty()) {
            parts.add("PARTITION p_future VALUES LESS THAN MAXVALUE");
            jdbc.execute("ALTER TABLE market_candle_hot REORGANIZE PARTITION p_future INTO (" + String.join(",", parts) + ")");
        }
    }
    private static String partition(LocalDate day) {
        return "PARTITION p" + day.toString().replace("-", "") + " VALUES LESS THAN (" + millis(day.plusDays(1)) + ")";
    }
    private static long millis(LocalDate day) { return day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(); }
}
