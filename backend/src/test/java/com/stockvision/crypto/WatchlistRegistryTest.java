package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static com.stockvision.storage.LifecycleTestSupport.activeLifecycle;

import com.stockvision.storage.MarketHistoryLifecycle;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

class WatchlistRegistryTest {
    private static final String OWNER = "5a598188-4fe7-419f-96c9-86e51db0e2a1";
    private JdbcTemplate jdbc;
    private PlatformTransactionManager manager;
    private CryptoMarketDataService market;
    private WatchlistHistoryJobStore history;
    private WatchlistRegistry registry;
    private MarketHistoryLifecycle lifecycle;

    @BeforeEach void setup() {
        jdbc = mock(JdbcTemplate.class); manager = mock(PlatformTransactionManager.class);
        market = mock(CryptoMarketDataService.class); history = mock(WatchlistHistoryJobStore.class);
        lifecycle = activeLifecycle();
        when(lifecycle.hasActiveWatchers("BTC-USDT")).thenReturn(true);
        when(lifecycle.hasActiveWatchers("ETH-USDT-SWAP")).thenReturn(true);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(jdbc.queryForObject(startsWith("SELECT revision"), eq(Long.class), eq(OWNER))).thenReturn(7L);
        when(jdbc.queryForObject(startsWith("SELECT COUNT"), eq(Long.class), eq(OWNER), anyString())).thenReturn(0L);
        when(jdbc.queryForList(anyString(), eq(String.class), eq(OWNER))).thenReturn(List.of("BTC-USDT"));
        lenient().when(history.missingJobs(anyList())).thenAnswer(invocation -> invocation.getArgument(0));
        registry = new WatchlistRegistry(jdbc, new TransactionTemplate(manager), market, history, lifecycle,
                Clock.fixed(Instant.parse("2026-10-14T12:30:00Z"), ZoneOffset.UTC));
    }

    @Test void watchlistSnapshotWithAllPeriodsAlreadyCreatedSkipsHistoryWritesAndLifecycleLocks() {
        when(history.missingJobs(List.of("BTC-USDT"))).thenReturn(List.of());
        assertEquals(List.of("BTC-USDT"), registry.snapshot(OWNER).instIds());
        verify(history, never()).ensureJobs(anyList());
        verifyNoInteractions(lifecycle);
    }

    @Test void providerFailureBeforeExplicitAddCannotAlterMembershipOrCreateHistoryTasks() {
        when(market.getTicker("ETH-USDT-SWAP")).thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "temporary"));
        assertEquals(502, assertThrows(ResponseStatusException.class, () -> registry.add(OWNER, "ETH-USDT-SWAP")).getStatusCode().value());
        verifyNoInteractions(jdbc, manager, history);
    }

    @Test void explicitAddRequiresExactTickerAndIsTheOnlyOperationThatReactivatesTombstones() {
        CryptoTicker ticker = mock(CryptoTicker.class); when(ticker.instId()).thenReturn("ETH-USDT-SWAP");
        when(market.getTicker("ETH-USDT-SWAP")).thenReturn(ticker);
        when(jdbc.queryForList(anyString(), eq(String.class), eq(OWNER)))
                .thenReturn(List.of("BTC-USDT"), List.of("BTC-USDT", "ETH-USDT-SWAP"));
        WatchlistRegistry.Snapshot result = registry.add(OWNER, " eth-usdt-swap ");
        assertEquals(List.of("BTC-USDT", "ETH-USDT-SWAP"), result.instIds());
        verify(jdbc).update(argThat(sql -> sql.contains("ON DUPLICATE KEY UPDATE active=TRUE")),
                eq(OWNER), eq("ETH-USDT-SWAP"), anyLong());
        verify(history).ensureJobs(result.instIds());
    }

    @Test void mismatchedProviderTickerCannotWriteRequestedProduct() {
        CryptoTicker ticker = mock(CryptoTicker.class); when(ticker.instId()).thenReturn("BTC-USDT-SWAP");
        when(market.getTicker("ETH-USDT-SWAP")).thenReturn(ticker);
        assertEquals(502, assertThrows(ResponseStatusException.class, () -> registry.add(OWNER, "ETH-USDT-SWAP")).getStatusCode().value());
        verifyNoInteractions(jdbc, manager, history);
    }

    @Test void migrationNeverRevivesExistingInactiveRowsAndDoesNotNeedUpstreamAvailability() {
        // Existing rows include tombstones; migration may only insert genuinely missing rows.
        when(jdbc.queryForObject(startsWith("SELECT COUNT"), eq(Long.class), eq(OWNER), eq("ETH-USDT-SWAP"))).thenReturn(1L);
        WatchlistRegistry.Snapshot result = registry.migrate(OWNER, List.of("ETH-USDT-SWAP"));
        assertEquals(List.of("BTC-USDT"), result.instIds());
        verify(jdbc, never()).update(startsWith("INSERT IGNORE INTO market_watchlist_item"), any(Object[].class));
        verify(jdbc, never()).update(contains("active=TRUE"), any(Object[].class));
        verifyNoInteractions(market);
        verify(history).ensureJobs(List.of("BTC-USDT"));
    }

    @Test void migrationInsertsOnlyMissingExactIdentifiersAndCommitsBeforeHistoryTasks() {
        registry.migrate(OWNER, List.of(" eth-usdt-swap ", "ETH-USDT-SWAP"));
        verify(jdbc).update(startsWith("INSERT IGNORE INTO market_watchlist_item"), eq(OWNER), eq("ETH-USDT-SWAP"), anyLong());
        verify(jdbc).update("UPDATE market_watchlist_owner SET revision=revision+1 WHERE owner_id=?", OWNER);
        var order = inOrder(manager, history);
        order.verify(manager).commit(any()); order.verify(history).ensureJobs(List.of("BTC-USDT"));
        verifyNoInteractions(market);
    }

    @Test void deletingEvenAnAbsentItemCreatesExactTombstoneWithoutDroppingHistoryOrOtherMarket() {
        registry.remove(OWNER, " btc-usdt-swap ");
        verify(jdbc).update(argThat(sql -> sql.contains("VALUES(?,?,FALSE,?)") && sql.contains("active=FALSE")),
                eq(OWNER), eq("BTC-USDT-SWAP"), anyLong());
        verify(jdbc, never()).update(contains("DELETE"), any(Object[].class));
        verify(lifecycle, never()).requestPurge(anyString(), anyLong());
        verifyNoInteractions(market); verify(history).ensureJobs(List.of("BTC-USDT"));
    }

    @Test void removingLastActiveOwnerQueuesOnlyTheExactMarketAndCancelsItsJobs() {
        when(jdbc.queryForList(startsWith("SELECT active"), eq(Boolean.class), eq(OWNER), eq("BTC-USDT-SWAP")))
                .thenReturn(List.of(true));
        registry.remove(OWNER, "BTC-USDT-SWAP");
        verify(lifecycle).requestPurge(eq("BTC-USDT-SWAP"), anyLong());
        verify(jdbc).update("DELETE FROM market_watchlist_history_job WHERE inst_id=?", "BTC-USDT-SWAP");
        verify(lifecycle, never()).requestPurge(eq("BTC-USDT"), anyLong());
        verify(history).ensureJobs(List.of("BTC-USDT"));
    }

    @Test void remainingOwnerKeepsSharedHistoryAndTask() {
        when(jdbc.queryForList(startsWith("SELECT active"), eq(Boolean.class), eq(OWNER), eq("ETH-USDT-SWAP")))
                .thenReturn(List.of(true));
        registry.remove(OWNER, "ETH-USDT-SWAP");
        verify(lifecycle, never()).requestPurge(anyString(), anyLong());
        verify(jdbc, never()).update(startsWith("DELETE FROM market_watchlist_history_job"), anyString());
    }

    @Test void cleanupInProgressBlocksReaddingAndRetiredHistoryRequiresExplicitAdd() {
        var ticker = mock(CryptoTicker.class);
        when(ticker.instId()).thenReturn("ETH-USDT-SWAP");
        when(market.getTicker("ETH-USDT-SWAP")).thenReturn(ticker);
        when(lifecycle.phase("ETH-USDT-SWAP")).thenReturn(MarketHistoryLifecycle.Phase.PENDING);
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> registry.add(OWNER, "ETH-USDT-SWAP")).getStatusCode().value());
        when(lifecycle.phase("ETH-USDT-SWAP")).thenReturn(MarketHistoryLifecycle.Phase.RETIRED);
        registry.migrate(OWNER, List.of("ETH-USDT-SWAP"));
        verify(jdbc, never()).update(startsWith("INSERT IGNORE INTO market_watchlist_item"), any(Object[].class));
        verify(lifecycle, never()).reactivate(anyString());
        registry.add(OWNER, "ETH-USDT-SWAP");
        verify(lifecycle).reactivate("ETH-USDT-SWAP");
    }

    @Test void fullWatchlistMigrationCannotSilentlyReplaceExistingSavedItems() {
        List<String> full = IntStream.range(0, 32).mapToObj(index -> "C" + index + "-USDT").toList();
        when(jdbc.queryForList(anyString(), eq(String.class), eq(OWNER))).thenReturn(full);
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> registry.migrate(OWNER, List.of("ETH-USDT"))).getStatusCode().value());
        verify(manager).rollback(any()); verify(history, never()).ensureJobs(anyList());
        verify(jdbc, never()).update(startsWith("INSERT IGNORE INTO market_watchlist_item"), any(Object[].class));
    }

    @Test void invalidOwnerRemovedProductsAndOverLimitImportsFailBeforeDatabaseOrNetwork() {
        assertThrows(ResponseStatusException.class, () -> registry.snapshot("1-2-3-4-5"));
        for (String id : List.of("SOL-USDT", "XRP-USDT-SWAP", "BTC-USDT?x=1"))
            assertThrows(ResponseStatusException.class, () -> registry.migrate(OWNER, List.of(id)));
        assertThrows(ResponseStatusException.class, () -> registry.migrate(OWNER, java.util.Collections.nCopies(33, "BTC-USDT")));
        verifyNoInteractions(jdbc, manager, market, history);
    }
}
