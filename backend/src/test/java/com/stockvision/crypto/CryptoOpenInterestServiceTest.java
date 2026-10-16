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
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class CryptoOpenInterestServiceTest {
    private static final String BTC = "BTC-USDT-SWAP";
    private static final String ETH = "ETH-USDT-SWAP";
    private static final Instant NOW = Instant.parse("2026-10-10T15:00:00Z");
    private final ObjectMapper mapper = new ObjectMapper();
    private Instant time;
    private Clock clock;
    private OkxPublicClient client;
    private CryptoOpenInterestService service;
    @BeforeEach void setUp() {
        time = NOW;
        clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return time; }
        };
        client = mock(OkxPublicClient.class); service = new CryptoOpenInterestService(client, clock);
    }

    @Test void preservesFractionalContractCoinAndUsdUnitsExactlyFromOfficialFields() {
        when(client.get(anyString(), anyMap())).thenReturn(data(row(BTC)));
        CryptoOpenInterest value = service.getOpenInterest(BTC);
        assertEquals(new BigDecimal("3015359.79000001151"), value.contracts());
        assertEquals(new BigDecimal("30153.5979000001151"), value.coinVolume());
        assertEquals(new BigDecimal("2503351697.658123456789"), value.usdValue());
        assertEquals("BTC", value.coinSymbol()); assertEquals("OKX", value.source()); assertEquals(NOW.toString(), value.updatedAt());
        verify(client).get("/api/v5/public/open-interest", Map.of("instType", "SWAP", "instId", BTC));
    }
    @Test void missingNullAndEmptyAmountsRemainNullAndAreNotInferredFromOtherUnits() {
        ObjectNode row = row(BTC); row.remove("oi"); row.putNull("oiCcy"); row.put("oiUsd", "  ");
        when(client.get(anyString(), anyMap())).thenReturn(data(row));
        CryptoOpenInterest value = service.getOpenInterest(BTC);
        assertNull(value.contracts()); assertNull(value.coinVolume()); assertNull(value.usdValue());
    }
    @Test void legitimateZeroAndJsonNumbersArePreserved() {
        ObjectNode row = row(ETH).put("oi", "0").put("oiCcy", BigDecimal.ZERO).put("oiUsd", new BigDecimal("12.25"));
        when(client.get(anyString(), anyMap())).thenReturn(data(row));
        CryptoOpenInterest value = service.getOpenInterest(ETH);
        assertEquals(BigDecimal.ZERO, value.contracts()); assertEquals(BigDecimal.ZERO, value.coinVolume());
        assertEquals(new BigDecimal("12.25"), value.usdValue()); assertEquals("ETH", value.coinSymbol());
    }
    @ParameterizedTest @ValueSource(strings = {"BTC-USDT", "XAUT-USDT-SWAP", "BTC-USD-SWAP", "SOL-USDT-SWAP", "BTC-USDT-SWAP?instType=FUTURES", ""})
    void unsupportedSymbolFailsBeforeAnyUpstreamRequest(String symbol) {
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.getOpenInterest(symbol)).getStatusCode().value());
        verifyNoInteractions(client);
    }
    @Test void canonicalizesInstrumentLikeOtherPublicCryptoEndpoints() {
        when(client.get(anyString(), anyMap())).thenReturn(data(row(BTC)));
        assertEquals(BTC, service.getOpenInterest(" btc-usdt-swap ").instId());
        verify(client).get(anyString(), eq(Map.of("instType", "SWAP", "instId", BTC)));
    }
    @Test void mismatchedProductTypeSymbolAndAmbiguousOrMissingRowsAreNotCached() {
        List<JsonNode> invalid = List.of(data(row(ETH)), data(row(BTC).put("instType", "FUTURES")),
                mapper.createArrayNode(), mapper.createObjectNode(), mapper.createArrayNode().add(row(BTC)).add(row(ETH)));
        for (JsonNode response : invalid) {
            when(client.get(anyString(), anyMap())).thenReturn(response);
            assertEquals(502, assertThrows(ResponseStatusException.class, () -> service.getOpenInterest(BTC)).getStatusCode().value());
        }
        when(client.get(anyString(), anyMap())).thenReturn(data(row(BTC)));
        assertNotNull(service.getOpenInterest(BTC).contracts()); verify(client, times(invalid.size() + 1)).get(anyString(), anyMap());
    }
    @Test void rejectsNegativeMalformedAndWrongTypeAmountsInEachUnit() {
        for (String field : List.of("oi", "oiCcy", "oiUsd")) {
            for (String invalid : List.of("-0.001", "NaN", "Infinity", "not-a-number", "1E10000000", "1E-10000000", "9".repeat(81))) {
                when(client.get(anyString(), anyMap())).thenReturn(data(row(BTC).put(field, invalid)));
                assertEquals(502, assertThrows(ResponseStatusException.class, () -> service.getOpenInterest(BTC)).getStatusCode().value());
            }
            when(client.get(anyString(), anyMap())).thenReturn(data(row(BTC).put(field, true)));
            assertThrows(ResponseStatusException.class, () -> service.getOpenInterest(BTC));
        }
    }
    @Test void malformedMissingFutureAndStaleTimestampsCannotBecomeCurrentData() {
        List<ObjectNode> rows = new java.util.ArrayList<>();
        for (String value : List.of("", "0", "-1", "NaN", "1597026383085.1", "9223372036854775807",
                Long.toString(NOW.minusSeconds(121).toEpochMilli()), Long.toString(NOW.plusMillis(5001).toEpochMilli()))) rows.add(row(BTC).put("ts", value));
        rows.add(row(BTC).putNull("ts")); rows.add(row(BTC).put("ts", true));
        ObjectNode missing = row(BTC); missing.remove("ts"); rows.add(missing);
        for (ObjectNode invalid : rows) {
            when(client.get(anyString(), anyMap())).thenReturn(data(invalid));
            assertEquals(502, assertThrows(ResponseStatusException.class, () -> service.getOpenInterest(BTC)).getStatusCode().value());
        }
    }
    @Test void freshnessBoundariesAreInclusiveAndEpochMillisAreReturnedAsUtcIso() {
        when(client.get(anyString(), anyMap())).thenReturn(data(row(BTC).put("ts", NOW.minusSeconds(120).toEpochMilli())));
        assertEquals(NOW.minusSeconds(120).toString(), service.getOpenInterest(BTC).updatedAt());
        when(client.get(anyString(), anyMap())).thenReturn(data(row(ETH).put("ts", Long.toString(NOW.plusSeconds(5).toEpochMilli()))));
        assertEquals(NOW.plusSeconds(5).toString(), service.getOpenInterest(ETH).updatedAt());
    }
    @Test void successfulSnapshotIsCachedForTenSecondsPerInstrument() {
        when(client.get(anyString(), anyMap())).thenReturn(data(row(BTC)), data(row(ETH)), data(row(BTC).put("ts", NOW.plusSeconds(10).toEpochMilli())));
        CryptoOpenInterest first = service.getOpenInterest(BTC); time = NOW.plusSeconds(9);
        assertSame(first, service.getOpenInterest(BTC)); assertEquals(ETH, service.getOpenInterest(ETH).instId());
        time = NOW.plusSeconds(10); assertEquals(time.toString(), service.getOpenInterest(BTC).updatedAt());
        verify(client, times(3)).get(anyString(), anyMap());
    }
    @Test void cacheCannotServeDataThatBecomesStaleWithinItsTenSecondTtl() {
        when(client.get(anyString(), anyMap())).thenReturn(data(row(BTC).put("ts", NOW.minusSeconds(119).toEpochMilli())),
                data(row(BTC).put("ts", NOW.plusSeconds(2).toEpochMilli())));
        service.getOpenInterest(BTC); time = NOW.plusSeconds(2);
        assertEquals(time.toString(), service.getOpenInterest(BTC).updatedAt()); verify(client, times(2)).get(anyString(), anyMap());
    }
    @Test void upstreamFailuresAreNotCachedAndExpiredSuccessfulDataIsNotSilentlyReused() {
        when(client.get(anyString(), anyMap())).thenReturn(data(row(BTC)))
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "upstream failed"))
                .thenReturn(data(row(BTC).put("ts", NOW.plusSeconds(11).toEpochMilli())));
        service.getOpenInterest(BTC); time = NOW.plusSeconds(10);
        assertEquals(502, assertThrows(ResponseStatusException.class, () -> service.getOpenInterest(BTC)).getStatusCode().value());
        time = NOW.plusSeconds(11); assertEquals(time.toString(), service.getOpenInterest(BTC).updatedAt()); verify(client, times(3)).get(anyString(), anyMap());
    }
    @Test void anOlderTimestampCannotOverwriteTheLatestSuccessfulSnapshot() {
        when(client.get(anyString(), anyMap())).thenReturn(data(row(BTC)), data(row(BTC).put("ts", NOW.minusSeconds(1).toEpochMilli())),
                data(row(BTC).put("ts", NOW.plusSeconds(11).toEpochMilli())));
        service.getOpenInterest(BTC); time = NOW.plusSeconds(10);
        assertTrue(assertThrows(ResponseStatusException.class, () -> service.getOpenInterest(BTC)).getReason().contains("倒退"));
        time = NOW.plusSeconds(11); assertEquals(time.toString(), service.getOpenInterest(BTC).updatedAt());
    }
    @Test void sharedPublicClientUsesOnlyTheGetOpenInterestRouteAndNoAuthenticationHeaders() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://market.example.test");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(method(HttpMethod.GET)).andExpect(request -> {
            assertEquals("/api/v5/public/open-interest", request.getURI().getPath());
            var query = UriComponentsBuilder.fromUri(request.getURI()).build().getQueryParams();
            assertEquals("SWAP", query.getFirst("instType")); assertEquals(BTC, query.getFirst("instId"));
            for (String header : List.of("OK-ACCESS-KEY", "OK-ACCESS-SIGN", "OK-ACCESS-PASSPHRASE", "X-Paper-Account")) assertFalse(request.getHeaders().containsKey(header));
        }).andRespond(withSuccess(mapper.createObjectNode().put("code", "0").set("data", data(row(BTC))).toString(), MediaType.APPLICATION_JSON));
        CryptoOpenInterestService publicService = new CryptoOpenInterestService(new OkxPublicClient(builder.build()), clock);
        assertEquals(BTC, publicService.getOpenInterest(BTC).instId()); server.verify();
    }
    private ObjectNode row(String symbol) {
        return mapper.createObjectNode().put("instType", "SWAP").put("instId", symbol)
                .put("oi", "3015359.79000001151").put("oiCcy", "30153.5979000001151")
                .put("oiUsd", "2503351697.658123456789").put("ts", Long.toString(NOW.toEpochMilli()));
    }
    private ArrayNode data(ObjectNode row) { return mapper.createArrayNode().add(row); }
}
