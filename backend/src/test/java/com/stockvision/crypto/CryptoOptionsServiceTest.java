package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class CryptoOptionsServiceTest {
    private static final String BTC = "BTC-USDT-SWAP", FAMILY = "BTC-USD";
    private static final Instant NOW = Instant.parse("2026-10-11T01:00:00Z");
    private static final String CALL = "BTC-USD-261012-80000-C", PUT = "BTC-USD-261012-80000-P";
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, JsonNode> responses = new HashMap<>();
    private Clock clock;
    private Instant time;
    private OkxPublicClient client;
    private CryptoOptionsService service;
    @BeforeEach void setUp() {
        time = NOW;
        clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return time; }
        };
        responses.put("/api/v5/public/instruments", data(instrument(CALL, 80_000, 86_400), instrument(PUT, 80_000, 86_400)));
        responses.put("/api/v5/public/open-interest", data(interest(CALL, "12.25", "0.1225", "9800.12"), interest(PUT, "25.5", "0.255", "20400.24")));
        responses.put("/api/v5/public/opt-summary", data(summary(CALL, "0.38"), summary(PUT, "0.39")));
        responses.put("/api/v5/market/index-tickers", data(mapper.createObjectNode().put("instId", FAMILY).put("idxPx", "80321.75").put("ts", NOW.toEpochMilli())));
        client = mock(OkxPublicClient.class);
        when(client.get(anyString(), anyMap())).thenAnswer(call -> responses.get(call.getArgument(0)));
        service = new CryptoOptionsService(client, clock);
    }

    @Test void sumsOnlyLiveNonexpiredFamilyWithExactOfficialUnitsAndDoesNotAverageIv() {
        ((ArrayNode) responses.get("/api/v5/public/instruments")).add(instrument("BTC-USD-261010-80000-C", 80_000, -1));
        ((ArrayNode) responses.get("/api/v5/public/open-interest")).add(interest("BTC-USD-261010-80000-C", "9999", "99.99", "9999999"));
        CryptoOptionsMetrics value = service.getMetrics(" btc-usdt-swap ");
        assertEquals(new BigDecimal("37.75"), value.totalContracts());
        assertEquals(new BigDecimal("0.3775"), value.totalCoinVolume());
        assertEquals(new BigDecimal("30200.36"), value.totalUsdValue());
        assertEquals(2, value.totalInstrumentCount()); assertEquals(FAMILY, value.instFamily());
        assertEquals(new BigDecimal("0.38"), value.call().markIv());
        assertEquals(new BigDecimal("0.39"), value.put().markIv());
        assertEquals(new BigDecimal("80321.75"), value.underlyingPrice());
        assertEquals(NOW.plusSeconds(86_400).toString(), value.referenceExpiry());
        assertEquals(CALL, value.call().instId()); assertEquals(PUT, value.put().instId());
        assertEquals(new BigDecimal("12.25"), value.call().contracts()); assertNull(value.warning());
        verify(client).get("/api/v5/public/open-interest", Map.of("instType", "OPTION", "instFamily", FAMILY));
        verify(client).get("/api/v5/public/opt-summary", Map.of("instFamily", FAMILY));
        verify(client).get("/api/v5/market/index-tickers", Map.of("instId", FAMILY));
    }

    @Test void closestExpiryWinsOverMoreAtmLaterExpiryAndClosestStrikeHasDeterministicTie() {
        String nearCall = "BTC-USD-261012-82000-C", nearPut = "BTC-USD-261012-82000-P", later = "BTC-USD-261013-81000-C";
        ((ArrayNode) responses.get("/api/v5/public/instruments")).add(instrument(nearCall, 82_000, 86_400)).add(instrument(nearPut, 82_000, 86_400)).add(instrument(later, 81_000, 172_800));
        ((ArrayNode) responses.get("/api/v5/public/open-interest")).add(interest(nearCall, "1", "0.01", "810")).add(interest(nearPut, "1", "0.01", "810")).add(interest(later, "1", "0.01", "810"));
        ((ArrayNode) responses.get("/api/v5/public/opt-summary")).add(summary(nearCall, "0.50")).add(summary(nearPut, "0.51")).add(summary(later, "0.62"));
        ((ObjectNode) responses.get("/api/v5/market/index-tickers").get(0)).put("idxPx", "81001");
        CryptoOptionsMetrics value = service.getMetrics(BTC);
        assertEquals(new BigDecimal("82000"), value.referenceStrike()); assertEquals(nearCall, value.call().instId());
        time = time.plusSeconds(31);
        ((ObjectNode) responses.get("/api/v5/market/index-tickers").get(0)).put("idxPx", "81000");
        value = service.getMetrics(BTC);
        assertEquals(new BigDecimal("80000"), value.referenceStrike()); assertEquals(CALL, value.call().instId());
    }

    @Test void missingActiveOiRowDoesNotMisrepresentPartialSumAsAllFamilyOi() {
        responses.put("/api/v5/public/open-interest", data(interest(CALL, "1", "0.01", "810")));
        CryptoOptionsMetrics value = service.getMetrics(BTC);
        assertNull(value.totalContracts()); assertNull(value.totalCoinVolume()); assertNull(value.totalUsdValue());
        assertNotNull(value.call().markIv()); assertNull(value.put().contracts()); assertNotNull(value.warning());
    }

    @Test void missingNumericUnitHasNoFakeZeroOrInferenceAndOtherCompleteUnitsRemainValid() {
        ((ObjectNode) responses.get("/api/v5/public/open-interest").get(0)).put("oiUsd", "");
        CryptoOptionsMetrics value = service.getMetrics(BTC);
        assertNull(value.totalUsdValue()); assertEquals(new BigDecimal("37.75"), value.totalContracts());
        assertEquals(new BigDecimal("0.3775"), value.totalCoinVolume()); assertNull(value.call().usdValue());
        assertNotNull(value.warning());
    }

    @Test void zeroOiIsLegitimateAndIvGreaterThanOneRemainsRawFraction() {
        responses.put("/api/v5/public/open-interest", data(interest(CALL, "0", "0", "0"), interest(PUT, "0", "0", "0")));
        ((ObjectNode) responses.get("/api/v5/public/opt-summary").get(0)).put("markVol", "1.52").put("bidVol", "");
        CryptoOptionsMetrics value = service.getMetrics(BTC);
        assertEquals(BigDecimal.ZERO, value.totalContracts()); assertEquals(BigDecimal.ZERO, value.totalUsdValue());
        assertEquals(new BigDecimal("1.52"), value.call().markIv()); assertNull(value.call().bidIv());
    }

    @Test void publicOiFailureRetainsActualIvWithoutFallbackInterest() {
        when(client.get(eq("/api/v5/public/open-interest"), anyMap())).thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY));
        CryptoOptionsMetrics value = service.getMetrics(BTC);
        assertNull(value.totalContracts()); assertNull(value.totalCoinVolume()); assertNull(value.totalUsdValue());
        assertEquals(new BigDecimal("0.38"), value.call().markIv()); assertNull(value.call().contracts()); assertNotNull(value.warning());
    }

    @Test void summaryFailureRetainsActualOiWithNamedReferencesAndNullIv() {
        responses.put("/api/v5/public/opt-summary", mapper.createObjectNode());
        CryptoOptionsMetrics value = service.getMetrics(BTC);
        assertEquals(new BigDecimal("37.75"), value.totalContracts()); assertNull(value.call().markIv());
        assertEquals(CALL, value.call().instId()); assertNotNull(value.warning());
    }

    @Test void missingIndexDoesNotGuessAtmStrikeButKeepsRealOi() {
        responses.put("/api/v5/market/index-tickers", data(mapper.createObjectNode().put("instId", "ETH-USD").put("idxPx", "80000").put("ts", NOW.toEpochMilli())));
        CryptoOptionsMetrics value = service.getMetrics(BTC);
        assertNull(value.underlyingPrice()); assertNull(value.referenceStrike()); assertNull(value.call()); assertNull(value.put());
        assertEquals(new BigDecimal("37.75"), value.totalContracts()); assertNotNull(value.warning());
    }

    @Test void staleOrMalformedOiNullsEntireUnitAggregateWhileIvStaysIndependent() {
        ((ObjectNode) responses.get("/api/v5/public/open-interest").get(1)).put("ts", NOW.minusSeconds(121).toEpochMilli());
        CryptoOptionsMetrics value = service.getMetrics(BTC);
        assertNull(value.totalContracts()); assertNotNull(value.call().markIv()); assertNull(value.call().contracts());
        time = NOW.plusSeconds(31);
        ((ObjectNode) responses.get("/api/v5/public/open-interest").get(1)).put("ts", NOW.toEpochMilli()).put("oi", "NaN");
        value = service.getMetrics(BTC);
        assertNull(value.totalContracts()); assertNotNull(value.call().markIv()); assertNotNull(value.warning());
    }

    @Test void staleIvHasNoFakeZeroAndRealOiStillAvailable() {
        ((ObjectNode) responses.get("/api/v5/public/opt-summary").get(0)).put("ts", NOW.plusSeconds(6).toEpochMilli());
        ((ObjectNode) responses.get("/api/v5/public/opt-summary").get(1)).put("markVol", "-0.5");
        CryptoOptionsMetrics value = service.getMetrics(BTC);
        assertNull(value.call().markIv()); assertNull(value.put().markIv()); assertNotNull(value.totalContracts()); assertNotNull(value.warning());
    }

    @Test void extremeNumericRepresentationsCannotBecomeOiOrIvButIndependentMetricsRemainAvailable() {
        ((ObjectNode) responses.get("/api/v5/public/open-interest").get(0)).put("oi", "1E10000000");
        ((ObjectNode) responses.get("/api/v5/public/opt-summary").get(0)).put("markVol", "1E-10000000");
        CryptoOptionsMetrics value = service.getMetrics(BTC);
        assertNull(value.totalContracts()); assertNull(value.call().markIv());
        assertEquals(new BigDecimal("0.39"), value.put().markIv()); assertNotNull(value.warning());
    }

    @Test void allActualMeasurementsUnavailableFailsInsteadOfSuccessfulEmptySnapshot() {
        responses.put("/api/v5/public/open-interest", mapper.createArrayNode());
        responses.put("/api/v5/public/opt-summary", mapper.createArrayNode());
        assertEquals(502, assertThrows(ResponseStatusException.class, () -> service.getMetrics(BTC)).getStatusCode().value());
    }

    @Test void duplicateOrCrossFamilyOiRowsAreRejectedAndNeverDoubleCounted() {
        ((ArrayNode) responses.get("/api/v5/public/open-interest")).add(interest(CALL, "12.25", "0.1225", "9800.12"));
        assertNull(service.getMetrics(BTC).totalContracts());
        time = NOW.plusSeconds(31);
        responses.put("/api/v5/public/open-interest", data(interest("ETH-USD-261012-3000-C", "1", "0.01", "30")));
        assertNull(service.getMetrics(BTC).totalContracts());
    }

    @Test void metadataMismatchAndDuplicateOrNoUnexpiredInstrumentsFailBeforeMarketCalculations() {
        ((ObjectNode) responses.get("/api/v5/public/instruments").get(0)).put("instFamily", "ETH-USD");
        assertEquals(502, assertThrows(ResponseStatusException.class, () -> service.getMetrics(BTC)).getStatusCode().value());
        verify(client, never()).get(eq("/api/v5/public/open-interest"), anyMap());
    }

    @Test void cacheDoesNotKeepSnapshotPastFreshnessEvenWithinThirtySecondTtl() {
        time = NOW.plusSeconds(110);
        service.getMetrics(BTC);
        time = NOW.plusSeconds(121);
        assertEquals(502, assertThrows(ResponseStatusException.class, () -> service.getMetrics(BTC)).getStatusCode().value());
        verify(client, times(2)).get(eq("/api/v5/public/open-interest"), anyMap());
        verify(client, times(1)).get(eq("/api/v5/public/instruments"), anyMap());
    }

    @Test void expirationInvalidatesBothMetadataAndTotalsWithinNormalTtl() {
        String laterCall = "BTC-USD-261013-80000-C", laterPut = "BTC-USD-261013-80000-P";
        responses.put("/api/v5/public/instruments", data(instrument(CALL, 80_000, 5), instrument(PUT, 80_000, 5), instrument(laterCall, 80_000, 86_400), instrument(laterPut, 80_000, 86_400)));
        ((ArrayNode) responses.get("/api/v5/public/open-interest")).add(interest(laterCall, "100", "1", "80000")).add(interest(laterPut, "200", "2", "160000"));
        ((ArrayNode) responses.get("/api/v5/public/opt-summary")).add(summary(laterCall, "0.55")).add(summary(laterPut, "0.56"));
        assertEquals(new BigDecimal("337.75"), service.getMetrics(BTC).totalContracts());
        time = NOW.plusSeconds(5);
        CryptoOptionsMetrics value = service.getMetrics(BTC);
        assertEquals(new BigDecimal("300"), value.totalContracts()); assertEquals(2, value.totalInstrumentCount());
        assertEquals(laterCall, value.call().instId());
        verify(client, times(2)).get(eq("/api/v5/public/instruments"), anyMap());
    }

    @Test void unsupportedInstrumentNeverReachesPublicClient() {
        for (String invalid : new String[] {"BTC-USDT", "BTC-USD-SWAP", "SOL-USDT-SWAP", "", null}) {
            assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.getMetrics(invalid)).getStatusCode().value());
        }
        verifyNoInteractions(client);
    }

    @Test void ethereumUsesItsOwnUsdOptionFamilyAndCoinUnitsWithoutSharingBitcoinCache() throws Exception {
        for (Map.Entry<String, JsonNode> entry : responses.entrySet()) {
            entry.setValue(mapper.readTree(entry.getValue().toString().replace("BTC", "ETH")));
        }
        CryptoOptionsMetrics value = service.getMetrics("ETH-USDT-SWAP");
        assertEquals("ETH", value.coinSymbol()); assertEquals("ETH-USD", value.instFamily());
        assertTrue(value.call().instId().startsWith("ETH-USD-"));
        assertEquals(new BigDecimal("0.3775"), value.totalCoinVolume());
        verify(client).get("/api/v5/public/open-interest", Map.of("instType", "OPTION", "instFamily", "ETH-USD"));
        verify(client).get("/api/v5/market/index-tickers", Map.of("instId", "ETH-USD"));
    }

    @Test void snapshotTimestampIsOldestActualSourceAndThirtySecondCacheMakesNoNewPublicCalls() {
        ((ObjectNode) responses.get("/api/v5/market/index-tickers").get(0)).put("ts", NOW.minusSeconds(30).toEpochMilli());
        ((ObjectNode) responses.get("/api/v5/public/opt-summary").get(0)).put("ts", NOW.minusSeconds(20).toEpochMilli());
        CryptoOptionsMetrics value = service.getMetrics(BTC);
        assertEquals(NOW.minusSeconds(30).toString(), value.updatedAt());
        assertEquals(NOW.minusSeconds(20).toString(), value.call().updatedAt());
        time = NOW.plusSeconds(29);
        assertSame(value, service.getMetrics(BTC));
        verify(client, times(1)).get(eq("/api/v5/public/open-interest"), anyMap());
    }

    @Test void settlementWhilePublicReadsAreInFlightReloadsMetadataBeforeResponding() {
        String laterCall = "BTC-USD-261013-80000-C", laterPut = "BTC-USD-261013-80000-P";
        responses.put("/api/v5/public/instruments", data(instrument(CALL, 80_000, 5), instrument(PUT, 80_000, 5), instrument(laterCall, 80_000, 86_400), instrument(laterPut, 80_000, 86_400)));
        ((ArrayNode) responses.get("/api/v5/public/open-interest")).add(interest(laterCall, "100", "1", "80000")).add(interest(laterPut, "200", "2", "160000"));
        ((ArrayNode) responses.get("/api/v5/public/opt-summary")).add(summary(laterCall, "0.55")).add(summary(laterPut, "0.56"));
        when(client.get(eq("/api/v5/public/opt-summary"), anyMap())).thenAnswer(invocation -> {
            time = NOW.plusSeconds(5);
            return responses.get("/api/v5/public/opt-summary");
        });
        CryptoOptionsMetrics value = service.getMetrics(BTC);
        assertEquals(new BigDecimal("300"), value.totalContracts()); assertEquals(laterCall, value.call().instId());
        verify(client, times(2)).get(eq("/api/v5/public/instruments"), anyMap());
    }

    private ArrayNode data(JsonNode... values) { ArrayNode rows = mapper.createArrayNode(); for (JsonNode row : values) rows.add(row); return rows; }
    private ObjectNode instrument(String id, int strike, int seconds) {
        return mapper.createObjectNode().put("instId", id).put("instType", "OPTION").put("instFamily", FAMILY).put("state", "live")
                .put("optType", id.endsWith("-C") ? "C" : "P").put("stk", Integer.toString(strike)).put("expTime", NOW.plusSeconds(seconds).toEpochMilli());
    }
    private ObjectNode interest(String id, String contracts, String coins, String dollars) {
        return mapper.createObjectNode().put("instId", id).put("instType", "OPTION").put("oi", contracts).put("oiCcy", coins).put("oiUsd", dollars).put("ts", NOW.toEpochMilli());
    }
    private ObjectNode summary(String id, String iv) {
        return mapper.createObjectNode().put("instId", id).put("instType", "OPTION").put("uly", FAMILY).put("markVol", iv).put("bidVol", "0.37").put("askVol", "0.40").put("ts", NOW.toEpochMilli());
    }
}
