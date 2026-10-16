package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class AdvancedMarketMetricsServiceTest {
    private static final Instant NOW = Instant.parse("2026-10-14T12:00:00Z");
    private Instant time;
    private CoinalyzePublicClient client;
    private AdvancedMarketMetricsService service;

    @BeforeEach void setUp() {
        time = NOW; client = mock(CoinalyzePublicClient.class);
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return time; }
        };
        service = new AdvancedMarketMetricsService(client, clock);
        when(client.getLiquidationsPage()).thenReturn(liquidations("112.5m", "66.0m", "46.4m"));
        when(client.getBitcoinReferencePage()).thenReturn(reference());
    }

    @Test void freeAllCoinsAggregatePreservesRoundedValuesCoverageAndObservedNotSourceTime() {
        var metrics = service.getMetrics(" eth-usdt-swap ");
        assertEquals("ETH-USDT-SWAP", metrics.instId()); assertEquals("ETH", metrics.coinSymbol());
        var value = metrics.globalLiquidations();
        assertEquals("READY", value.status()); assertDecimal("112500000", value.totalUsd());
        assertDecimal("66000000", value.longUsd()); assertDecimal("46400000", value.shortUsd());
        assertEquals("USD", value.unit()); assertEquals("24h", value.period());
        assertFalse(value.complete()); assertTrue(value.approximated());
        assertEquals("COINALYZE_PUBLIC", value.source()); assertEquals(CoinalyzePublicClient.SOURCE_URL, value.sourceUrl());
        assertEquals(NOW.toString(), value.observedAt()); assertNull(value.sourceUpdatedAt());
        assertTrue(value.warning().contains("不能视为无遗漏")); assertTrue(value.scope().contains("全部币种"));
    }

    @Test void bitcoinReferenceOnEthPageNeverClaimsCanonicalEthOrAccountLeverage() {
        var value = service.getMetrics("ETH-USDT").elr();
        assertEquals("REFERENCE", value.status()); assertEquals("UNAVAILABLE", value.canonicalStatus());
        assertEquals("BTC", value.asset()); assertDecimal("0.09360", value.value());
        assertDecimal("162239", value.openInterestBtc()); assertDecimal("1733337", value.reserveBtc());
        assertEquals("2026-10-12", value.dataDate()); assertEquals("2026-10-13T00:00:00Z", value.asOf());
        assertEquals("2026-10-14T06:33:00Z", value.buildAt()); assertEquals(value.buildAt(), value.sourceUpdatedAt());
        assertEquals(NOW.toString(), value.observedAt()); assertTrue(value.venueCoverage().contains("5 个"));
        assertTrue(value.reserveCoverage().contains("69 家")); assertTrue(value.warning().contains("不代表 ETH ELR"));
    }

    @Test void parserReadsAllContractColumnAndExpandsOnlyPublishedKMBPrecision() {
        var thousands = AdvancedMarketMetricsService.parse(liquidations("300.0k", "100.0k", "200.0k"));
        assertDecimal("300000", thousands.total());
        var billions = AdvancedMarketMetricsService.parse(liquidations("1.5B", "0.5b", "1.0b"));
        // A leading zero is required for unambiguous published decimal amounts.
        assertDecimal("1500000000", billions.total());
        assertThrows(IllegalArgumentException.class, () -> AdvancedMarketMetricsService.parse(liquidations("1.5B", ".5b", "1.0b")));
    }

    @Test void scriptsAndStylesCannotInjectFalseDisplayedTotals() {
        String page = "<script>Liquidations Statistics: Liquidations 24H $999.9b</script><style>Long Liqs. 24H $999.9b</style>"
                + liquidations("3.0b", "1.0b", "2.0b");
        assertDecimal("3000000000", AdvancedMarketMetricsService.parse(page).total());
    }

    @Test void totalRoundingToleranceIsBasedOnTheThreeDisplayResolutions() {
        assertDecimal("112500000", AdvancedMarketMetricsService.parse(liquidations("112.5m", "66.0m", "46.4m")).total());
        assertThrows(IllegalArgumentException.class, () -> AdvancedMarketMetricsService.parse(liquidations("112.5m", "60.0m", "40.0m")));
        assertThrows(IllegalArgumentException.class, () -> AdvancedMarketMetricsService.parse(liquidations("100", "49", "48")));
    }

    @Test void incompleteWrongCategoryNegativeAndMissingCurrencyPagesNeverProduceFabricatedTotals() {
        for (String invalid : new String[]{"<h1>All coins</h1> Loading", liquidations("1m", "0.5m", "0.5m").replace("All coins", "Bitcoin"),
                "<nav>All coins</nav>" + liquidations("1m", "0.5m", "0.5m").replace("<h1>All coins</h1>", "<h1>Bitcoin</h1>"),
                liquidations("1m", "0.5m", "0.5m").replace("Contract Type All:", "Contract Type Perpetual:"),
                liquidations("-1m", "0.5m", "0.5m"), liquidations("1m", "0.5m", "0.5m").replace("$1m", "1m"),
                liquidations("NaN", "0.5m", "0.5m")}) {
            assertThrows(IllegalArgumentException.class, () -> AdvancedMarketMetricsService.parse(invalid));
        }
    }

    @Test void referenceMustAuditInputsHeadlineDatesAndFinitePositiveSamePeriodNumbers() {
        for (String invalid : new String[]{reference().replace("0.09360", "0.90000"),
                reference().replace("1733337", "0").replace("1,733,337", "0"),
                reference().replace("Oct-12 2026 there were", "Oct-11 2026 there were"),
                reference().replace("on the 5 core venues against", "on the 4 core venues against"),
                reference().replace("BTC of open bets", "USD of open bets"),
                reference().replace("our address map holds 69 entities", "Unknown reserves")}) {
            assertThrows(RuntimeException.class, () -> AdvancedMarketMetricsService.parseReference(invalid, NOW));
        }
    }

    @Test void futureClosedDayFutureBuildAndOldBuildCannotBecomeLiveReferences() {
        for (String invalid : new String[]{reference().replace("Oct-12 2026", "Oct-14 2026"),
                reference().replace("Oct-14 2026 06:33Z", "Oct-15 2026 06:33Z"),
                reference().replace("Oct-12 2026", "Oct-08 2026").replace("Oct-14 2026 06:33Z", "Oct-10 2026 06:33Z")}) {
            assertThrows(RuntimeException.class, () -> AdvancedMarketMetricsService.parseReference(invalid, NOW));
        }
    }

    @Test void oneAggregateCacheAndReferenceCacheServeAllFourInstrumentsWithoutExtraSourceReads() {
        service.getMetrics("BTC-USDT"); time = NOW.plusSeconds(59);
        service.getMetrics("ETH-USDT"); service.getMetrics("BTC-USDT-SWAP"); service.getMetrics("ETH-USDT-SWAP");
        verify(client).getLiquidationsPage(); verify(client).getBitcoinReferencePage();
        time = NOW.plusSeconds(60); service.getMetrics("BTC-USDT");
        verify(client, times(2)).getLiquidationsPage(); verify(client).getBitcoinReferencePage();
    }

    @Test void failuresAreIndependentAndMissingValuesStayNullRatherThanZero() {
        when(client.getBitcoinReferencePage()).thenThrow(new IllegalStateException("private transport secret"));
        var metrics = service.getMetrics("BTC-USDT");
        assertEquals("UNAVAILABLE", metrics.elr().status()); assertNull(metrics.elr().value());
        assertNull(metrics.elr().openInterestBtc()); assertNull(metrics.elr().observedAt());
        assertFalse(metrics.elr().reason().contains("private")); assertEquals("READY", metrics.globalLiquidations().status());
        service.getMetrics("ETH-USDT"); verify(client).getBitcoinReferencePage();
    }

    @Test void freshActualAggregateIsMarkedStaleAfterFailureAndWithheldAfterFiveMinutes() {
        when(client.getLiquidationsPage()).thenReturn(liquidations("1m", "0.5m", "0.5m")).thenThrow(new IllegalStateException());
        service.getMetrics("BTC-USDT"); time = NOW.plusSeconds(60);
        var stale = service.getMetrics("BTC-USDT").globalLiquidations();
        assertEquals("STALE", stale.status()); assertDecimal("1000000", stale.totalUsd()); assertEquals(NOW.toString(), stale.observedAt());
        time = NOW.plusSeconds(89); service.getMetrics("ETH-USDT"); verify(client, times(2)).getLiquidationsPage();
        time = NOW.plusSeconds(301);
        var missing = service.getMetrics("BTC-USDT").globalLiquidations();
        assertEquals("UNAVAILABLE", missing.status()); assertNull(missing.totalUsd()); assertNull(missing.observedAt());
    }

    @Test void oldReferenceFailureKeepsOriginalDatesBrieflyAndThenWithholdsValues() {
        when(client.getBitcoinReferencePage()).thenReturn(reference()).thenThrow(new IllegalStateException());
        service.getMetrics("BTC-USDT"); time = NOW.plusSeconds(600);
        var stale = service.getMetrics("BTC-USDT").elr(); assertEquals("STALE", stale.status());
        assertEquals(NOW.toString(), stale.observedAt()); assertEquals("2026-10-12", stale.dataDate());
        time = NOW.plusSeconds(1801);
        var missing = service.getMetrics("BTC-USDT").elr(); assertEquals("UNAVAILABLE", missing.status()); assertNull(missing.value());
    }

    @ParameterizedTest @ValueSource(strings = {"SOL-USDT", "XRP-USDT-SWAP", "BTC-USD-SWAP", "", "BTC-USDT?query=x"})
    void unsupportedInstrumentsCannotFetchPublicSources(String instrument) {
        var error = assertThrows(ResponseStatusException.class, () -> service.getMetrics(instrument));
        assertEquals(400, error.getStatusCode().value()); verifyNoInteractions(client);
    }

    static String liquidations(String total, String longs, String shorts) {
        return "<h1>All coins</h1><h2>Liquidations Statistics:</h2><div>Contract Type All: Perpetual: Future:</div>"
                + "<div>Liquidations 24H</div><div>$" + total + "</div><div>$8k</div><div>$2k</div>"
                + "<div>Long Liqs. 24H</div><div>$" + longs + "</div><div>$7k</div><div>$1k</div>"
                + "<div>Short Liqs. 24H</div><div>$" + shorts + "</div><div>$1k</div><div>$1k</div>"
                + "<div>Liqudations per Exchange (24 Hours)</div>";
    }
    static String reference() {
        return "<h1>How much is bet against what sits on exchanges · leverage ratio</h1>"
                + "<p>0.09360 bets per coin on exchanges · core venues, the same 5 all the way: Binance USD-M, Bybit, OKX, Bitfinex, Kraken on Oct-12 2026, the last day in this build, measured and published by askthetape.com.</p>"
                + "<p>On Oct-12 2026 there were 162,239 BTC of open bets on the 5 core venues against 1,733,337 BTC sitting on the exchanges our map covers: 0.09360 bets per coin.</p>"
                + "<p>our address map holds 69 entities</p>"
                + "<p>The numbers above come from the last build, Oct-14 2026 06:33Z.</p>";
    }
    private void assertDecimal(String expected, BigDecimal value) { assertEquals(0, new BigDecimal(expected).compareTo(value)); }
}
