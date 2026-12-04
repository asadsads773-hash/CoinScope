package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.stockvision.storage.MarketHistoryLifecycle;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

class WatchlistHistoryJobStoreTest {
    private JdbcTemplate jdbc;
    private MarketHistoryLifecycle lifecycle;
    private WatchlistHistoryJobStore store;

    @BeforeEach void setup() {
        jdbc = mock(JdbcTemplate.class);
        lifecycle = mock(MarketHistoryLifecycle.class);
        store = new WatchlistHistoryJobStore(jdbc, true, lifecycle,
                Clock.fixed(Instant.parse("2026-10-14T12:00:00Z"), ZoneOffset.UTC));
    }

    @Test void emptyWatchlistDoesNotReadOrWriteJobs() {
        store.ensureJobs(List.of());
        var history = store.history(List.of());
        assertTrue(history.enabled());
        assertEquals("ALL_AVAILABLE", history.scope());
        assertEquals(List.of("15m", "1H", "4H", "1D"), history.bars());
        assertTrue(history.jobs().isEmpty());
        verifyNoInteractions(jdbc);
    }

    @Test void fullWatchlistCreatesAllEnabledPeriodsWithOneStatementAndBoundValues() {
        List<String> ids = IntStream.range(0, 32).mapToObj(i -> "C" + i + "-USDT").toList();
        store.ensureJobs(ids);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(sql.capture(), args.capture());
        assertTrue(sql.getValue().startsWith("INSERT IGNORE"));
        assertFalse(sql.getValue().contains("UPDATE"));
        assertEquals(256, args.getValue().length);
        Set<String> actual = new HashSet<>();
        for (int i = 0; i < args.getValue().length; i += 2)
            actual.add(args.getValue()[i] + "|" + args.getValue()[i + 1]);
        Set<String> expected = new HashSet<>();
        ids.forEach(id -> WatchlistHistoryJobStore.BARS.forEach(bar -> expected.add(id + "|" + bar)));
        assertEquals(expected, actual);
        assertTrue(ids.stream().noneMatch(sql.getValue()::contains), "Identifiers stay out of SQL text");
        verifyNoMoreInteractions(jdbc);
    }

    @Test void repeatedIdentifiersCannotMultiplyHistoryTaskWrites() {
        store.ensureJobs(List.of("BTC-USDT", "BTC-USDT", "BTC-USDT-SWAP"));
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(anyString(), args.capture());
        assertEquals(16, args.getValue().length);
    }

    @Test void legacyMinuteTaskDoesNotResume() {
        assertNull(store.activeJob("BTC-USDT", "1m"));
        assertNull(store.activeJob("BTC-USDT", "5m"));
        verifyNoInteractions(jdbc);
    }

    @Test void findsDueWorkBeyondTheOldBatchAndKeepsLiveBeforeBackfill() {
        var database = new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2).generateUniqueName(true).build();
        try {
            var realJdbc = new JdbcTemplate(database);
            var realStore = new WatchlistHistoryJobStore(realJdbc, true, lifecycle, Clock.systemUTC());
            realStore.initialize();
            realJdbc.execute("CREATE TABLE market_watchlist_item (inst_id VARCHAR(40), active BOOLEAN)");
            var completed = IntStream.range(0, 800).mapToObj(i -> new Object[]{"DONE" + i, true}).toList();
            realJdbc.batchUpdate("INSERT INTO market_watchlist_item VALUES (?,?)", completed);
            realJdbc.batchUpdate("""
                    INSERT INTO market_watchlist_history_job(inst_id,bar,backfill_complete,next_live_at)
                    VALUES (?,'4H',?,2000)
                    """, completed);
            realJdbc.update("INSERT INTO market_watchlist_item VALUES ('BACKFILL',TRUE),('LIVE',TRUE),('RETRY',TRUE),('INACTIVE',FALSE)");
            realJdbc.update("""
                    INSERT INTO market_watchlist_history_job(inst_id,bar,backfill_complete,next_live_at,last_attempt,retry_at)
                    VALUES ('BACKFILL','4H',FALSE,2000,1,0),('LIVE','4H',TRUE,900,2,0),
                           ('RETRY','4H',TRUE,500,0,1100),('INACTIVE','4H',TRUE,100,0,0),('LIVE','1m',FALSE,0,0,0)
                    """);
            assertEquals("LIVE", realStore.nextJob(1000).instId());
            assertEquals("4H", realStore.nextJob(1000).bar());
            realJdbc.update("UPDATE market_watchlist_history_job SET next_live_at=2000 WHERE inst_id='LIVE'");
            assertEquals("BACKFILL", realStore.nextJob(1000).instId());
            realJdbc.update("UPDATE market_watchlist_history_job SET backfill_complete=TRUE WHERE inst_id='BACKFILL'");
            assertNull(realStore.nextJob(1000));
            assertEquals(List.of("LIVE", "MISSING"), realStore.missingJobs(List.of("LIVE", "MISSING")));
            realJdbc.update("INSERT INTO market_watchlist_history_job(inst_id,bar) VALUES ('LIVE','15m'),('LIVE','1H'),('LIVE','1D')");
            assertEquals(List.of("MISSING"), realStore.missingJobs(List.of("LIVE", "MISSING")));
        } finally {
            database.shutdown();
        }
    }

    @SuppressWarnings("unchecked")
    @Test void selectedHistoryRemainsVisibleWhenOtherUsersFillGlobalWorkerWindow() {
        List<WatchlistHistoryJobStore.Job> globalWindow = new ArrayList<>();
        for (int i = 0; i < 128; i++) for (String bar : WatchlistHistoryJobStore.BARS)
            globalWindow.add(job("C" + i + "-USDT", bar));
        when(jdbc.query(anyString(), any(RowMapper.class))).thenReturn(globalWindow);
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of(job("QQQ-USDT-SWAP", "1D")));
        var history = store.history(List.of("QQQ-USDT-SWAP", "QQQ-USDT-SWAP"));
        assertEquals(1, history.jobs().size());
        assertEquals("QQQ-USDT-SWAP", history.jobs().getFirst().instId());
        assertEquals("FOLLOWING", history.jobs().getFirst().state());
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).query(sql.capture(), any(RowMapper.class), args.capture());
        assertTrue(sql.getValue().contains("inst_id IN (?)"));
        assertTrue(sql.getValue().contains("w.active=TRUE"));
        assertFalse(sql.getValue().contains("LIMIT 768"));
        assertFalse(sql.getValue().contains("QQQ-USDT-SWAP"));
        assertArrayEquals(new Object[]{"QQQ-USDT-SWAP"}, args.getValue());
        verify(jdbc, never()).query(anyString(), any(RowMapper.class));
    }

    @SuppressWarnings("unchecked")
    @Test void selectedHistoryPreservesFailureDetailsAndRunningState() {
        var failed = new WatchlistHistoryJobStore.Job("ETH-USDT-SWAP", "15m", null, false, null,
                0, 0, 0, null, 0, 123000, 0, 0, 0, "retry");
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of(failed));
        assertEquals("ERROR", store.history(List.of(failed.instId())).jobs().getFirst().state());
        assertEquals("retry", store.history(List.of(failed.instId())).jobs().getFirst().lastError());
        store.running(failed, 0);
        assertEquals("RUNNING", store.history(List.of(failed.instId())).jobs().getFirst().state());
        when(lifecycle.generation(failed.instId())).thenReturn(1L);
        assertEquals("ERROR", store.history(List.of(failed.instId())).jobs().getFirst().state());
    }

    private WatchlistHistoryJobStore.Job job(String id, String bar) {
        return new WatchlistHistoryJobStore.Job(id, bar, 1000L, true, null, 0, 0,
                2000, 1000L, 3000, 0, 0, 3, 224, null);
    }
}
