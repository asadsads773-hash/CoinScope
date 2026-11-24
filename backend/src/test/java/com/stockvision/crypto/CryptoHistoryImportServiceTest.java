package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.stockvision.storage.MarketHistoryLifecycle;
import com.stockvision.storage.MarketHistoryLifecycle.Phase;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CryptoHistoryImportServiceTest {
    private static final String BTC = "BTC-USDT", ETH = "ETH-USDT";
    private final CryptoMarketDataService market = mock(CryptoMarketDataService.class);
    private final CryptoCandleHistoryWriter writer = mock(CryptoCandleHistoryWriter.class);
    private final CryptoHistoryImportProgressRepository progress = mock(CryptoHistoryImportProgressRepository.class);
    private final MarketHistoryLifecycle lifecycle = mock(MarketHistoryLifecycle.class);
    private final AtomicReference<Phase> btcPhase = new AtomicReference<>(Phase.ACTIVE);
    private final AtomicLong btcGeneration = new AtomicLong();
    private final ConcurrentHashMap<String, CryptoHistoryImportProgress> persisted = new ConcurrentHashMap<>();
    private final ThreadLocal<String> locked = new ThreadLocal<>();
    private CryptoHistoryImportService service;

    @BeforeEach void initialize() {
        when(lifecycle.phase(BTC)).thenAnswer(invocation -> btcPhase.get());
        when(lifecycle.generation(BTC)).thenAnswer(invocation -> btcGeneration.get());
        when(lifecycle.phase(ETH)).thenReturn(Phase.RETIRED);
        when(lifecycle.withLock(anyString(), any())).thenAnswer(invocation -> {
            locked.set(invocation.getArgument(0));
            try { return ((Supplier<?>) invocation.getArgument(1)).get(); }
            finally { locked.remove(); }
        });
        when(progress.findAllByInstId(anyString())).thenAnswer(invocation -> persisted.values().stream()
                .filter(item -> item.getInstId().equals(invocation.getArgument(0))).toList());
        when(progress.findById(anyString())).thenAnswer(invocation -> Optional.ofNullable(persisted.get(invocation.getArgument(0))));
        when(progress.save(any(CryptoHistoryImportProgress.class))).thenAnswer(invocation -> {
            CryptoHistoryImportProgress item = invocation.getArgument(0);
            assertEquals(item.getInstId(), locked.get());
            persisted.put(item.getId(), item);
            return item;
        });
        service = new CryptoHistoryImportService(market, progress, writer, lifecycle);
    }

    @AfterEach void close() { service.shutdown(); }

    @Test void readingPausedStatusNeverStartsAnImportAndDoesNotCountRemovedProgress() {
        var btc = new CryptoHistoryImportProgress(BTC, "3m");
        btc.advance("123", 20, false);
        persisted.put(btc.getId(), btc);
        var eth = new CryptoHistoryImportProgress(ETH, "3m");
        eth.advance("123", 90, true);
        persisted.put(eth.getId(), eth);
        var retiredPeriod = new CryptoHistoryImportProgress(BTC, "1m");
        retiredPeriod.advance("123", 60, true);
        persisted.put(retiredPeriod.getId(), retiredPeriod);
        var status = service.getStatus();
        assertEquals("PAUSED", status.state());
        assertEquals(1, status.importedPages());
        assertEquals(20, status.importedCandles());
        assertEquals(0, status.completedBars());
        verifyNoInteractions(market, writer);
    }

    @Test void removedAndReaddedDuringFetchCannotRestoreOldCandlesOrCheckpoint() throws InterruptedException {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(market.fetchImportPage(eq(BTC), anyString(), isNull(), anyInt())).thenAnswer(invocation -> {
            assertNull(locked.get(), "Upstream fetch should not hold a MySQL lock");
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return page();
        });
        assertEquals("RUNNING", service.start().state());
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        btcPhase.set(Phase.PENDING);
        btcGeneration.incrementAndGet();
        btcPhase.set(Phase.ACTIVE);
        release.countDown();
        var status = awaitTerminal();
        assertEquals("PARTIAL", status.state());
        assertEquals(0, status.completedBars());
        assertEquals(0, status.importedPages());
        verifyNoInteractions(writer);
        verify(progress, never()).save(any());
        verify(market, times(1)).fetchImportPage(anyString(), anyString(), nullable(String.class), anyInt());
    }

    @Test void explicitImportSkipsRetiredInstrumentsWithoutMakingRequestsOrRecreatingProgress() {
        btcPhase.set(Phase.RETIRED);
        var status = service.start();
        assertEquals("PARTIAL", status.state());
        assertEquals(0, status.completedBars());
        verifyNoInteractions(market, writer, progress);
    }

    @Test void archiveFailureDoesNotSaveBulkCheckpoint() throws InterruptedException {
        when(market.fetchImportPage(eq(BTC), eq("3m"), isNull(), anyInt())).thenReturn(page());
        doAnswer(invocation -> {
            assertEquals(BTC, locked.get());
            throw new IllegalStateException("storage offline");
        }).when(writer).upsert(eq(BTC), eq("3m"), anyList());
        service.start();
        var status = awaitTerminal();
        assertEquals("FAILED", status.state());
        assertEquals(0, status.importedPages());
        verify(progress, never()).save(any());
    }

    private CryptoHistoryImportStatus awaitTerminal() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            var status = service.getStatus();
            if (!"RUNNING".equals(status.state())) return status;
            Thread.sleep(10);
        }
        return fail("bulk import did not settle");
    }

    private static CryptoMarketDataService.HistoryImportPage page() {
        var candle = new Candle("2026-10-01T00:00:00Z", BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, "1", "1", true);
        return new CryptoMarketDataService.HistoryImportPage(List.of(candle), "1790812800000", false);
    }
}
