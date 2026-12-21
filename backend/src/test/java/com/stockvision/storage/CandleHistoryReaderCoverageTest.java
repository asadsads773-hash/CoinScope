package com.stockvision.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.stockvision.crypto.CryptoCandleHistoryRepository;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

class CandleHistoryReaderCoverageTest {
    @Test
    void legacyCoverageCountsOnlyConfirmedCandlesInHalfOpenRange() {
        CryptoCandleHistoryRepository legacy = mock(CryptoCandleHistoryRepository.class);
        MarketHistoryLifecycle lifecycle = mock(MarketHistoryLifecycle.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<TieredCandleStore> tiered = mock(ObjectProvider.class);
        when(lifecycle.phase("BTC-USDT")).thenReturn(MarketHistoryLifecycle.Phase.ACTIVE);
        when(legacy.countByInstIdAndBarAndConfirmedTrueAndCandleTimeGreaterThanEqualAndCandleTimeLessThan(
                "BTC-USDT", "15m", Instant.ofEpochMilli(120_000L), Instant.ofEpochMilli(360_000L)))
                .thenReturn(16L);

        var reader = new CandleHistoryReader(legacy, tiered, lifecycle);

        assertThat(reader.coverage("BTC-USDT", "15m", 120_000L, 360_000L)).isEqualTo(16L);
        verify(legacy).countByInstIdAndBarAndConfirmedTrueAndCandleTimeGreaterThanEqualAndCandleTimeLessThan(
                "BTC-USDT", "15m", Instant.ofEpochMilli(120_000L), Instant.ofEpochMilli(360_000L));
    }

    @Test
    void inactiveOrEmptyRangeReturnsZeroWithoutQueryingStorage() {
        CryptoCandleHistoryRepository legacy = mock(CryptoCandleHistoryRepository.class);
        MarketHistoryLifecycle lifecycle = mock(MarketHistoryLifecycle.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<TieredCandleStore> tiered = mock(ObjectProvider.class);
        when(lifecycle.phase("BTC-USDT")).thenReturn(MarketHistoryLifecycle.Phase.PENDING);
        var reader = new CandleHistoryReader(legacy, tiered, lifecycle);

        assertThat(reader.coverage("BTC-USDT", "15m", 120_000L, 360_000L)).isZero();
        assertThat(reader.coverage("BTC-USDT", "15m", 360_000L, 360_000L)).isZero();
        verify(legacy, never()).countByInstIdAndBarAndConfirmedTrueAndCandleTimeGreaterThanEqualAndCandleTimeLessThan(
                any(), any(), any(), any());
    }
}
