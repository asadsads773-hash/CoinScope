package com.stockvision.crypto;

import com.stockvision.storage.MarketHistoryLifecycle;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class CryptoTickerSnapshotWriter {
    private static final String UPSERT_SQL = """
            INSERT INTO crypto_ticker_latest
                (inst_id, name, base_ccy, quote_ccy, exchange, ticker_time, `last`, open24h,
                 change24h, change_percent24h, high24h, low24h, volume24h, volume_ccy24h, turnover24h, source, saved_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP(6))
            ON DUPLICATE KEY UPDATE
                name = IF(VALUES(ticker_time) >= ticker_time, VALUES(name), name),
                base_ccy = IF(VALUES(ticker_time) >= ticker_time, VALUES(base_ccy), base_ccy),
                quote_ccy = IF(VALUES(ticker_time) >= ticker_time, VALUES(quote_ccy), quote_ccy),
                exchange = IF(VALUES(ticker_time) >= ticker_time, VALUES(exchange), exchange),
                `last` = IF(VALUES(ticker_time) >= ticker_time, VALUES(`last`), `last`),
                open24h = IF(VALUES(ticker_time) >= ticker_time, VALUES(open24h), open24h),
                change24h = IF(VALUES(ticker_time) >= ticker_time, VALUES(change24h), change24h),
                change_percent24h = IF(VALUES(ticker_time) >= ticker_time, VALUES(change_percent24h), change_percent24h),
                high24h = IF(VALUES(ticker_time) >= ticker_time, VALUES(high24h), high24h),
                low24h = IF(VALUES(ticker_time) >= ticker_time, VALUES(low24h), low24h),
                volume24h = IF(VALUES(ticker_time) >= ticker_time, VALUES(volume24h), volume24h),
                volume_ccy24h = IF(VALUES(ticker_time) >= ticker_time, VALUES(volume_ccy24h), volume_ccy24h),
                turnover24h = IF(VALUES(ticker_time) >= ticker_time, VALUES(turnover24h), turnover24h),
                source = IF(VALUES(ticker_time) >= ticker_time, VALUES(source), source),
                ticker_time = GREATEST(ticker_time, VALUES(ticker_time)), saved_at = CURRENT_TIMESTAMP(6)
            """;

    private final JdbcTemplate jdbcTemplate;
    private final MarketHistoryLifecycle lifecycle;

    public CryptoTickerSnapshotWriter(JdbcTemplate jdbcTemplate, MarketHistoryLifecycle lifecycle) {
        this.jdbcTemplate = jdbcTemplate;
        this.lifecycle = lifecycle;
    }

    @Transactional
    public void upsert(List<CryptoTicker> tickers, String source) {
        var valid = tickers.stream().filter(ticker -> ticker.datetime() != null && ticker.last() != null).toList();
        if (valid.isEmpty()) return;
        lifecycle.withLocks(valid.stream().map(CryptoTicker::instId).toList(), () -> {
            var writable = valid.stream().filter(t -> lifecycle.phase(t.instId()) == MarketHistoryLifecycle.Phase.ACTIVE).toList();
            if (!writable.isEmpty()) write(writable, source);
            return null;
        });
    }

    private void write(List<CryptoTicker> tickers, String source) {
        jdbcTemplate.batchUpdate(UPSERT_SQL, tickers, 32, (statement, ticker) -> {
            statement.setString(1, ticker.instId());
            statement.setString(2, ticker.name());
            statement.setString(3, ticker.baseCcy());
            statement.setString(4, ticker.quoteCcy());
            statement.setString(5, ticker.exchange());
            statement.setTimestamp(6, Timestamp.from(Instant.parse(ticker.datetime())));
            statement.setBigDecimal(7, ticker.last());
            statement.setBigDecimal(8, ticker.open24h());
            statement.setBigDecimal(9, ticker.change24h());
            statement.setBigDecimal(10, ticker.changePercent24h());
            statement.setBigDecimal(11, ticker.high24h());
            statement.setBigDecimal(12, ticker.low24h());
            statement.setString(13, ticker.volume24h());
            statement.setString(14, ticker.volumeCcy24h());
            statement.setString(15, ticker.turnover24h());
            statement.setString(16, source);
        });
    }
}
