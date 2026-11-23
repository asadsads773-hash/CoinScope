package com.stockvision.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

class WatchlistDataPurgerTest {
    private static final String SPOT = "SOL-USDT", SWAP = "SOL-USDT-SWAP";
    private static final List<String> LEGACY_TABLES = List.of("crypto_candle_history", "crypto_ticker_latest",
            "crypto_funding_observation", "crypto_history_import_progress", "market_watchlist_history_job");
    private static final List<String> TRADING_TABLES = List.of("paper_order", "paper_position", "paper_fill");

    private JdbcTemplate jdbc;
    private MarketHistoryLifecycle lifecycle;
    private ObjectProvider<ClickHouseCandleClient> coldProvider;
    private WatchlistDataPurger purger;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        String name = "purge_" + UUID.randomUUID().toString().replace("-", "");
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + name + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
                + ";INIT=CREATE SCHEMA IF NOT EXISTS " + name + "\\;SET SCHEMA " + name);
        jdbc = new JdbcTemplate(source);
        lifecycle = new MarketHistoryLifecycle(jdbc, new DataSourceTransactionManager(source));
        lifecycle.initialize();
        jdbc.execute("CREATE TABLE market_watchlist_item (owner_id VARCHAR(36), inst_id VARCHAR(48), active BOOLEAN)");
        for (String table : LEGACY_TABLES) createWithTwoInstruments(table);
        for (String table : TRADING_TABLES) createWithTwoInstruments(table);
        coldProvider = mock(ObjectProvider.class);
        purger = new WatchlistDataPurger(jdbc, lifecycle, coldProvider);
    }

    @Test
    void removesOnlyRequestedInstrumentFromMarketTables() {
        request();

        purger.retryPending();

        assertThat(lifecycle.phase(SPOT)).isEqualTo(MarketHistoryLifecycle.Phase.RETIRED);
        assertThat(lifecycle.phase(SWAP)).isEqualTo(MarketHistoryLifecycle.Phase.ACTIVE);
        for (String table : LEGACY_TABLES) assertThat(rows(table)).containsExactly(SWAP);
        for (String table : TRADING_TABLES) assertThat(rows(table)).containsExactly(SPOT, SWAP);
    }

    @Test
    void emptyQueueDoesNotRetrospectivelyCleanUpOrphanedHistory() {
        purger.retryPending();

        verifyNoInteractions(coldProvider);
        for (String table : LEGACY_TABLES) assertThat(rows(table)).containsExactly(SPOT, SWAP);
    }

    @Test
    void checksForActiveWatcherBeforeDeletingEvenIfQueued() {
        request();
        jdbc.update("INSERT INTO market_watchlist_item VALUES ('someone-else',?,TRUE)", SPOT);

        purger.retryPending();

        assertThat(lifecycle.phase(SPOT)).isEqualTo(MarketHistoryLifecycle.Phase.PENDING);
        verifyNoInteractions(coldProvider);
        for (String table : LEGACY_TABLES) assertThat(rows(table)).containsExactly(SPOT, SWAP);
    }

    @Test
    void unavailableColdStorageLeavesPersistentRequestForLaterRetry() {
        request();
        tieredTables();

        purger.retryPending();

        assertThat(lifecycle.phase(SPOT)).isEqualTo(MarketHistoryLifecycle.Phase.PENDING);
        for (String table : LEGACY_TABLES) assertThat(rows(table)).containsExactly(SPOT, SWAP);

        ClickHouseCandleClient cold = mock(ClickHouseCandleClient.class);
        when(coldProvider.getIfAvailable()).thenReturn(cold);
        doThrow(new IllegalStateException("mutation failed")).doNothing().when(cold).deleteInstrument(19L, 37L);
        purger.retryPending();

        assertThat(lifecycle.phase(SPOT)).isEqualTo(MarketHistoryLifecycle.Phase.PENDING);
        for (String table : LEGACY_TABLES) assertThat(rows(table)).containsExactly(SPOT, SWAP);
        purger.retryPending();

        verify(cold, times(2)).deleteInstrument(19L, 37L);
        assertThat(lifecycle.phase(SPOT)).isEqualTo(MarketHistoryLifecycle.Phase.RETIRED);
        assertThat(jdbc.queryForList("SELECT instrument_id FROM market_candle_hot", Long.class)).containsExactly(20L);
        assertThat(jdbc.queryForList("SELECT instrument_id FROM market_candle_outbox", Long.class)).containsExactly(20L);
        assertThat(jdbc.queryForList("SELECT instrument_id FROM market_instrument ORDER BY instrument_id", Long.class)).containsExactly(19L, 20L);
        for (String table : LEGACY_TABLES) assertThat(rows(table)).containsExactly(SWAP);
    }

    @Test
    void sqlFailureRollsBackDeletesAndRetainsRequestAfterSuccessfulColdDeletion() {
        request();
        tieredTables();
        ClickHouseCandleClient cold = mock(ClickHouseCandleClient.class);
        when(coldProvider.getIfAvailable()).thenReturn(cold);
        jdbc.execute("DROP TABLE crypto_funding_observation");

        purger.retryPending();

        verify(cold).deleteInstrument(19L, 37L);
        assertThat(lifecycle.phase(SPOT)).isEqualTo(MarketHistoryLifecycle.Phase.PENDING);
        assertThat(rows("crypto_candle_history")).containsExactly(SPOT, SWAP);
        assertThat(jdbc.queryForList("SELECT instrument_id FROM market_candle_outbox ORDER BY instrument_id", Long.class)).containsExactly(19L, 20L);
        createWithTwoInstruments("crypto_funding_observation");

        purger.retryPending();

        assertThat(lifecycle.phase(SPOT)).isEqualTo(MarketHistoryLifecycle.Phase.RETIRED);
        for (String table : LEGACY_TABLES) assertThat(rows(table)).containsExactly(SWAP);
    }

    private void request() {
        lifecycle.withLock(SPOT, () -> {
            lifecycle.requestPurge(SPOT, 1000L);
            return null;
        });
    }

    private void tieredTables() {
        jdbc.execute("CREATE TABLE market_instrument (instrument_id BIGINT PRIMARY KEY, venue VARCHAR(8), external_code VARCHAR(48))");
        jdbc.update("INSERT INTO market_instrument VALUES (19,'OKX',?),(20,'OKX',?)", SPOT, SWAP);
        jdbc.execute("CREATE TABLE market_storage_sequence (id INT PRIMARY KEY, revision BIGINT)");
        jdbc.update("INSERT INTO market_storage_sequence VALUES (1,37)");
        for (String table : List.of("market_candle_hot", "market_candle_outbox")) {
            jdbc.execute("CREATE TABLE " + table + " (instrument_id BIGINT PRIMARY KEY)");
            jdbc.update("INSERT INTO " + table + " VALUES (19),(20)");
        }
    }

    private void createWithTwoInstruments(String table) {
        jdbc.execute("CREATE TABLE " + table + " (inst_id VARCHAR(48) PRIMARY KEY)");
        jdbc.update("INSERT INTO " + table + " VALUES (?),(?)", SPOT, SWAP);
    }

    private List<String> rows(String table) {
        return jdbc.queryForList("SELECT inst_id FROM " + table + " ORDER BY inst_id", String.class);
    }
}
