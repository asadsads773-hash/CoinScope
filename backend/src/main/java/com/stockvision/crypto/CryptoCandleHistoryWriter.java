package com.stockvision.crypto;

import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import com.stockvision.storage.MarketHistoryLifecycle;
import com.stockvision.storage.TieredCandleStore;
import org.springframework.beans.factory.ObjectProvider;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class CryptoCandleHistoryWriter {
    private final JdbcTemplate jdbcTemplate;
    private final TieredCandleStore tiered;
    private final MarketHistoryLifecycle lifecycle;

    // A reconnect or delayed browser must not replace a newer live candle with
    // an earlier update of the same bucket. Trade volume accumulates per bucket.
    private static final String LIVE_UPSERT_SQL = """
            INSERT INTO crypto_candle_history
                (id, inst_id, bar, candle_time, `open`, high, low, `close`, volume, quote_volume, confirmed)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE
                `open` = IF((CAST(VALUES(volume) AS DECIMAL(36,18)) >= CAST(COALESCE(volume,'0') AS DECIMAL(36,18)) AND (COALESCE(confirmed,0) = 0 OR VALUES(confirmed) = 1)), VALUES(`open`), `open`),
                high = IF((CAST(VALUES(volume) AS DECIMAL(36,18)) >= CAST(COALESCE(volume,'0') AS DECIMAL(36,18)) AND (COALESCE(confirmed,0) = 0 OR VALUES(confirmed) = 1)), VALUES(high), high),
                low = IF((CAST(VALUES(volume) AS DECIMAL(36,18)) >= CAST(COALESCE(volume,'0') AS DECIMAL(36,18)) AND (COALESCE(confirmed,0) = 0 OR VALUES(confirmed) = 1)), VALUES(low), low),
                `close` = IF((CAST(VALUES(volume) AS DECIMAL(36,18)) >= CAST(COALESCE(volume,'0') AS DECIMAL(36,18)) AND (COALESCE(confirmed,0) = 0 OR VALUES(confirmed) = 1)), VALUES(`close`), `close`),
                quote_volume = IF((CAST(VALUES(volume) AS DECIMAL(36,18)) >= CAST(COALESCE(volume,'0') AS DECIMAL(36,18)) AND (COALESCE(confirmed,0) = 0 OR VALUES(confirmed) = 1)), COALESCE(VALUES(quote_volume), quote_volume), quote_volume),
                volume = IF((CAST(VALUES(volume) AS DECIMAL(36,18)) >= CAST(COALESCE(volume,'0') AS DECIMAL(36,18)) AND (COALESCE(confirmed,0) = 0 OR VALUES(confirmed) = 1)), VALUES(volume), volume),
                confirmed = IF(COALESCE(confirmed, 0) = 1, 1, IF(CAST(VALUES(volume) AS DECIMAL(36,18)) >= CAST(COALESCE(volume,'0') AS DECIMAL(36,18)), COALESCE(VALUES(confirmed), confirmed), confirmed))
            """;

    public CryptoCandleHistoryWriter(JdbcTemplate jdbcTemplate, ObjectProvider<TieredCandleStore> tiered, MarketHistoryLifecycle lifecycle) {
        this.jdbcTemplate = jdbcTemplate;
        this.tiered = tiered.getIfAvailable();
        this.lifecycle = lifecycle;
    }

    @Transactional
    public void upsert(String instId, String bar, List<Candle> candles) {
        persist(instId, bar, candles, 1);
    }

    @Transactional
    public void upsertLive(String instId, String bar, List<Candle> candles) {
        persist(instId, bar, candles, 2);
    }

    private void persist(String instId, String bar, List<Candle> candles, int source) {
        if (candles.isEmpty()) return;
        lifecycle.whenActive(instId, () -> {
            if (tiered != null) tiered.write(instId, bar, candles, source);
            else write(LIVE_UPSERT_SQL, instId, bar, candles);
        });
    }

    private void write(String sql, String instId, String bar, List<Candle> candles) {
        if (candles.isEmpty()) return;
        jdbcTemplate.batchUpdate(sql, candles, 100, (statement, candle) -> {
            Instant candleTime = Instant.parse(candle.datetime());
            statement.setString(1, instId + "|" + bar + "|" + candleTime.toEpochMilli());
            statement.setString(2, instId);
            statement.setString(3, bar);
            statement.setTimestamp(4, Timestamp.from(candleTime));
            statement.setBigDecimal(5, candle.open());
            statement.setBigDecimal(6, candle.high());
            statement.setBigDecimal(7, candle.low());
            statement.setBigDecimal(8, candle.close());
            statement.setString(9, candle.volume());
            statement.setString(10, candle.quoteVolume());
            if (candle.confirmed() == null) statement.setNull(11, Types.BOOLEAN);
            else statement.setBoolean(11, candle.confirmed());
        });
    }
}
