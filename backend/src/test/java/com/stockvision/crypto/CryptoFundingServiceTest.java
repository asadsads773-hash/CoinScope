package com.stockvision.crypto;

import static com.stockvision.storage.LifecycleTestSupport.activeLifecycle;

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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class CryptoFundingServiceTest {
    private static final String BTC = "BTC-USDT-SWAP", ETH = "ETH-USDT-SWAP";
    private static final Instant NOW = Instant.parse("2026-10-12T03:00:00Z");
    private final ObjectMapper mapper = new ObjectMapper();
    private Instant time;
    private OkxPublicClient client;
    private CryptoFundingObservationRepository repository;
    private CryptoFundingService service;

    @BeforeEach void setUp() {
        time = NOW;
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return time; }
        };
        client = mock(OkxPublicClient.class);
        repository = mock(CryptoFundingObservationRepository.class);
        when(repository.findFirstByInstIdOrderByObservedAtDesc(anyString())).thenReturn(Optional.empty());
        service = new CryptoFundingService(client, repository, activeLifecycle(), clock);
    }

    @Test void preservesSignedRatioAndSettlementTimesWithCredentialFreePublicRequest() {
        when(client.get(anyString(), anyMap())).thenReturn(data(row(BTC).put("fundingRate", "-0.000123456789")));
        FundingRate value = service.getRate(" btc-usdt-swap ");
        assertEquals(BTC, value.instId()); assertEquals(new BigDecimal("-0.000123456789"), value.fundingRate());
        assertEquals(new BigDecimal("0.0001"), value.settlementRate()); assertEquals("settled", value.settlementState());
        assertEquals(NOW.plusSeconds(3600).toString(), value.fundingTime());
        assertEquals(NOW.plusSeconds(7200).toString(), value.nextFundingTime());
        assertEquals(NOW.toString(), value.datetime()); assertFalse(value.stale()); assertNull(value.warning());
        verify(client).get("/api/v5/public/funding-rate", Map.of("instId", BTC));
        verify(repository).save(any(CryptoFundingObservation.class));
    }

    @Test void supportsActiveGoldAndEtfPerpetualsWithoutEnablingRemovedCurrencies() {
        for (String instrument : List.of("XAU-USDT-SWAP", "QQQ-USDT-SWAP")) {
            when(client.get(anyString(), anyMap())).thenReturn(data(row(instrument)));
            assertEquals(instrument, service.getRate(instrument).instId());
        }
    }

    @ParameterizedTest @ValueSource(strings = {"BTC-USDT", "SOL-USDT-SWAP", "BTC-XRP-SWAP", "BTC-USDT-SWAP?ccy=ETH", ""})
    void unsupportedInstrumentsFailBeforeNetworkOrStorage(String instrument) {
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.getRate(instrument)).getStatusCode().value());
        verifyNoInteractions(client); verify(repository, never()).save(any());
        verify(repository, never()).findFirstByInstIdOrderByObservedAtDesc(anyString());
    }

    @Test void wrongIdentityWrongTypeAmbiguousAndMissingRowsCannotBeSaved() {
        for (JsonNode invalid : List.of(data(row(ETH)), data(row(BTC).put("instType", "FUTURES")),
                data(row(BTC), row(ETH)), data(mapper.createArrayNode()), mapper.createObjectNode())) {
            when(client.get(anyString(), anyMap())).thenReturn(invalid);
            assertGateway();
        }
        when(client.get(anyString(), anyMap())).thenReturn(null); assertGateway();
        verify(repository, never()).save(any());
    }

    @Test void emptyProviderArrayRetainsNotFoundWhenNoSavedObservationExists() {
        when(client.get(anyString(), anyMap())).thenReturn(mapper.createArrayNode());
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> service.getRate(BTC)).getStatusCode().value());
        verify(repository, never()).save(any());
    }

    @Test void invalidRateAndSettlementNumbersAreProviderErrorsRatherThanSilentlyMissing() {
        for (String field : List.of("fundingRate", "settFundingRate", "minFundingRate", "maxFundingRate")) {
            for (String invalid : List.of("NaN", "Infinity", "1E10000000", "1E-10000000", "1.01")) {
                when(client.get(anyString(), anyMap())).thenReturn(data(row(BTC).put(field, invalid)));
                assertGateway();
            }
            when(client.get(anyString(), anyMap())).thenReturn(data(row(BTC).put(field, true))); assertGateway();
        }
        verify(repository, never()).save(any());
    }

    @Test void absentOptionalSettlementFieldsStayNullAndRealZeroRateStaysZero() {
        ObjectNode row = row(BTC).put("fundingRate", "0").put("settFundingRate", "").putNull("settState");
        row.remove("nextFundingTime"); row.remove("fundingTime");
        when(client.get(anyString(), anyMap())).thenReturn(data(row));
        FundingRate value = service.getRate(BTC);
        assertEquals(BigDecimal.ZERO, value.fundingRate()); assertNull(value.settlementRate());
        assertNull(value.settlementState()); assertNull(value.fundingTime()); assertNull(value.nextFundingTime());
    }

    @Test void malformedAndFutureObservationTimesCannotBecomeCurrentFunding() {
        for (String invalid : List.of("", "0", "-1", "1.5", "9223372036854775807", Long.toString(NOW.plusSeconds(6).toEpochMilli()))) {
            when(client.get(anyString(), anyMap())).thenReturn(data(row(BTC).put("ts", invalid))); assertGateway();
        }
        when(client.get(anyString(), anyMap())).thenReturn(data(row(BTC).putNull("ts"))); assertGateway();
        when(client.get(anyString(), anyMap())).thenReturn(data(row(BTC).put("ts", true))); assertGateway();
        verify(repository, never()).save(any());
    }

    @Test void malformedSettlementTimeUnknownStateAndNonincreasingScheduleAreRejected() {
        for (ObjectNode invalid : List.of(row(BTC).put("fundingTime", "1.5"), row(BTC).put("nextFundingTime", "0"),
                row(BTC).put("nextFundingTime", NOW.plusSeconds(3600).toEpochMilli()),
                row(BTC).put("settState", "unknown"), row(BTC).put("settState", true))) {
            when(client.get(anyString(), anyMap())).thenReturn(data(invalid)); assertGateway();
        }
        verify(repository, never()).save(any());
    }

    @Test void processingSettlementMayHaveJustPassedItsFundingTimeWithoutFixingAnyEightHourInterval() {
        ObjectNode row = row(BTC).put("settState", "processing").put("fundingTime", NOW.minusSeconds(2).toEpochMilli())
                .put("nextFundingTime", NOW.plusSeconds(3598).toEpochMilli());
        when(client.get(anyString(), anyMap())).thenReturn(data(row));
        assertEquals("processing", service.getRate(BTC).settlementState());
    }

    @Test void providerFundingCapsMustBeConsistentAndContainPredictedRate() {
        for (ObjectNode invalid : List.of(row(BTC).put("minFundingRate", "0.001"),
                row(BTC).put("maxFundingRate", "-0.001"),
                row(BTC).put("minFundingRate", "0.002").put("maxFundingRate", "0.001"))) {
            when(client.get(anyString(), anyMap())).thenReturn(data(invalid)); assertGateway();
        }
        verify(repository, never()).save(any());
    }

    @Test void oldProviderSnapshotIsExplicitlyStaleAndCanBeSavedWithoutLookingFresh() {
        when(client.get(anyString(), anyMap())).thenReturn(data(row(BTC).put("ts", NOW.minusSeconds(121).toEpochMilli())));
        FundingRate value = service.getRate(BTC);
        assertTrue(value.stale()); assertNotNull(value.warning()); verify(repository).save(any(CryptoFundingObservation.class));
    }

    @Test void providerFailureRetainsExplicitlyStaleSavedRateWithoutLeakingProviderError() {
        FundingRate saved = new FundingRate(BTC, new BigDecimal("-0.0005"), null, null, null, null,
                NOW.minusSeconds(3600).toString(), false, null);
        when(repository.findFirstByInstIdOrderByObservedAtDesc(BTC)).thenReturn(Optional.of(new CryptoFundingObservation(saved)));
        when(client.get(anyString(), anyMap())).thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "private upstream details"));
        FundingRate value = service.getRate(BTC);
        assertEquals(saved.fundingRate(), value.fundingRate()); assertEquals(saved.datetime(), value.datetime());
        assertTrue(value.stale()); assertFalse(value.warning().contains("private"));
        verify(repository, never()).save(any());
    }

    @Test void providerFailureWithoutSavedRateIsSanitizedAndNotCached() {
        when(client.get(anyString(), anyMap())).thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "private upstream details"))
                .thenReturn(data(row(BTC)));
        assertFalse(assertGateway().getReason().contains("private"));
        assertFalse(service.getRate(BTC).stale()); verify(client, times(2)).get(anyString(), anyMap());
    }

    @Test void cacheSeparatesInstrumentsAndRefreshesAfterThirtySeconds() {
        when(client.get(anyString(), anyMap())).thenReturn(data(row(BTC)), data(row(ETH)), data(row(BTC).put("ts", NOW.plusSeconds(30).toEpochMilli())));
        FundingRate first = service.getRate(BTC); time = NOW.plusSeconds(29);
        assertSame(first, service.getRate(BTC)); assertEquals(ETH, service.getRate(ETH).instId());
        time = NOW.plusSeconds(30); assertEquals(time.toString(), service.getRate(BTC).datetime());
        verify(client, times(3)).get(anyString(), anyMap());
    }

    @Test void freshnessIsRecheckedBeforeCacheExpiry() {
        when(client.get(anyString(), anyMap())).thenReturn(data(row(BTC).put("ts", NOW.minusSeconds(119).toEpochMilli())),
                data(row(BTC).put("ts", NOW.plusSeconds(2).toEpochMilli())));
        assertFalse(service.getRate(BTC).stale()); time = NOW.plusSeconds(2);
        assertEquals(time.toString(), service.getRate(BTC).datetime()); verify(client, times(2)).get(anyString(), anyMap());
    }

    @Test void olderProviderSnapshotCannotOverwriteSuccessfulObservationAfterCacheExpiry() {
        when(client.get(anyString(), anyMap())).thenReturn(data(row(BTC)), data(row(BTC).put("ts", NOW.minusSeconds(1).toEpochMilli())));
        service.getRate(BTC); time = NOW.plusSeconds(30); assertGateway();
        verify(repository, times(1)).save(any());
    }

    private ResponseStatusException assertGateway() {
        ResponseStatusException error = assertThrows(ResponseStatusException.class, () -> service.getRate(BTC));
        assertEquals(502, error.getStatusCode().value()); return error;
    }
    private ArrayNode data(JsonNode... rows) {
        ArrayNode data = mapper.createArrayNode(); for (JsonNode row : rows) data.add(row); return data;
    }
    private ObjectNode row(String instrument) {
        return mapper.createObjectNode().put("instId", instrument).put("instType", "SWAP")
                .put("fundingRate", "0.0002").put("settFundingRate", "0.0001").put("settState", "settled")
                .put("minFundingRate", "-0.00375").put("maxFundingRate", "0.00375")
                .put("fundingTime", NOW.plusSeconds(3600).toEpochMilli()).put("nextFundingTime", NOW.plusSeconds(7200).toEpochMilli())
                .put("ts", NOW.toEpochMilli());
    }
}
