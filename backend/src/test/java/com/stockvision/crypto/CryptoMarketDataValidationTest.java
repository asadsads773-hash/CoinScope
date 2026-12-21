package com.stockvision.crypto;


import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.storage.CandleHistoryReader;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CryptoMarketDataValidationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String INSTRUMENT = "BTC-USDT";
    private OkxPublicClient client;
    private CryptoCandleHistoryWriter candleWriter;
    private CryptoTickerSnapshotWriter tickerWriter;
    private CryptoMarketDataService service;

    @BeforeEach
    void setUp() {
        client = mock(OkxPublicClient.class);
        candleWriter = mock(CryptoCandleHistoryWriter.class);
        tickerWriter = mock(CryptoTickerSnapshotWriter.class);
        service = new CryptoMarketDataService(client, mock(CandleHistoryReader.class), candleWriter, tickerWriter);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidSingleTickers")
    void invalidSingleTickerCannotUpdateAnySnapshot(String description, JsonNode response) {
        when(client.get("/api/v5/market/ticker", Map.of("instId", INSTRUMENT))).thenReturn(response);

        assertThatThrownBy(() -> service.getTicker(INSTRUMENT))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        exception -> assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
        verifyNoInteractions(tickerWriter, candleWriter);
    }

    @ParameterizedTest
    @MethodSource("validSingleTickerInstruments")
    void validSingleTickerKeepsNormalizedSelectionAndPricePrecision(String instId) {
        ObjectNode response = validTicker().put("instId", instId).put("last", "10.000000000000000001");
        when(client.get("/api/v5/market/ticker", Map.of("instId", instId)))
                .thenReturn(JSON.createArrayNode().add(response));

        CryptoTicker ticker = service.getTicker(" " + instId.toLowerCase(java.util.Locale.ROOT) + " ");

        assertThat(ticker.instId()).isEqualTo(instId);
        assertThat(ticker.last()).isEqualByComparingTo("10.000000000000000001");
        verify(tickerWriter).upsert(List.of(ticker), "rest");
        verifyNoInteractions(candleWriter);
    }

    @Test
    void parsesValidZeroVolumeAndConfirmationWithoutLosingPricePrecision() {
        ArrayNode row = validRow();
        row.set(1, JSON.getNodeFactory().textNode("10.000000000000000001"));
        row.set(5, JSON.getNodeFactory().textNode("0"));
        row.set(6, JSON.getNodeFactory().textNode("0"));
        row.set(7, JSON.getNodeFactory().textNode("0"));
        row.set(8, JSON.getNodeFactory().textNode("0"));
        var candles = new TreeMap<String, Candle>();

        CryptoMarketDataService.addCandles(candles, JSON.createArrayNode().add(row));

        assertThat(candles).hasSize(1);
        Candle candle = candles.firstEntry().getValue();
        assertThat(candle.open()).isEqualByComparingTo("10.000000000000000001");
        assertThat(candle.volume()).isEqualTo("0");
        assertThat(candle.quoteVolume()).isEqualTo("0");
        assertThat(candle.confirmed()).isFalse();
    }

    @Test
    void genuinelyEmptyArrayRemainsAnEmptyPage() {
        var candles = new TreeMap<String, Candle>();

        CryptoMarketDataService.addCandles(candles, JSON.createArrayNode());

        assertThat(candles).isEmpty();
    }

    @Test
    void identicalTimestampDuplicatesAreKeptOnce() {
        var candles = new TreeMap<String, Candle>();
        ArrayNode row = validRow();

        CryptoMarketDataService.addCandles(candles, JSON.createArrayNode().add(row).add(row.deepCopy()));

        assertThat(candles).hasSize(1);
    }

    @Test
    void formingCandleIsPromotedWhenTheSameClosedRowArrives() {
        var candles = new TreeMap<String, Candle>();
        ArrayNode forming = validRow();
        forming.set(8, JSON.getNodeFactory().textNode("0"));
        ArrayNode closed = forming.deepCopy();
        closed.set(8, JSON.getNodeFactory().textNode("1"));

        CryptoMarketDataService.addCandles(candles, JSON.createArrayNode().add(forming).add(closed));

        assertThat(candles).hasSize(1);
        assertThat(candles.firstEntry().getValue().confirmed()).isTrue();
    }

    @Test
    void conflictingTimestampDuplicatesAbortTheWholePage() {
        var candles = new TreeMap<String, Candle>();
        ArrayNode first = validRow();
        ArrayNode conflict = first.deepCopy();
        conflict.set(4, JSON.getNodeFactory().textNode("10.5"));

        assertThatThrownBy(() -> CryptoMarketDataService.addCandles(candles,
                JSON.createArrayNode().add(first).add(conflict)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        exception -> assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
        assertThat(candles).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidRows")
    void malformedNonemptyPageFailsBeforePublishingAnyCandle(String description, JsonNode invalid) {
        var candles = new TreeMap<String, Candle>();
        ArrayNode page = JSON.createArrayNode().add(validRow()).add(invalid);

        assertThatThrownBy(() -> CryptoMarketDataService.addCandles(candles, page))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        exception -> assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
        assertThat(candles).isEmpty();
    }

    @Test
    void malformedImportPageCannotBeReportedAsHistoryEndOrWritten() {
        when(client.get(eq("/api/v5/market/history-candles"), anyMap()))
                .thenReturn(JSON.createArrayNode().add(JSON.createObjectNode()));

        assertThatThrownBy(() -> service.importHistoryPage(INSTRUMENT, "15m", null, 100))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        exception -> assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
        verifyNoInteractions(candleWriter);
    }

    @Test
    void validImportKeepsAscendingOutputAndTheOlderCursor() {
        ArrayNode latest = validRow();
        ArrayNode earlier = validRow();
        String olderTimestamp = Long.toString(Long.parseLong(latest.get(0).asText()) - 900_000);
        earlier.set(0, JSON.getNodeFactory().textNode(olderTimestamp));
        when(client.get(eq("/api/v5/market/history-candles"), anyMap()))
                .thenReturn(JSON.createArrayNode().add(latest).add(earlier));

        var page = service.importHistoryPage(INSTRUMENT, "15m", "previous-cursor", 2);

        assertThat(page.candles()).hasSize(2);
        assertThat(page.candles().getFirst().datetime()).isEqualTo(Instant.ofEpochMilli(Long.parseLong(olderTimestamp)).toString());
        assertThat(page.nextAfter()).isEqualTo(olderTimestamp);
        assertThat(page.hasMore()).isTrue();
        verify(candleWriter).upsert(eq(INSTRUMENT), eq("15m"), anyList());
    }

    @Test
    void trueEmptyImportPageKeepsItsNormalEndSemantics() {
        when(client.get(eq("/api/v5/market/history-candles"), anyMap())).thenReturn(JSON.createArrayNode());

        var page = service.importHistoryPage(INSTRUMENT, "15m", "previous-cursor", 100);

        assertThat(page.candles()).isEmpty();
        assertThat(page.nextAfter()).isNull();
        assertThat(page.hasMore()).isFalse();
    }

    @Test
    void retiredMinutePeriodCannotQueryHistoryOrWriteStreamCandles() {
        assertThatThrownBy(() -> service.getHistoryPage(INSTRUMENT, "1M", "1m", null, null, "database"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        exception -> assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> service.importHistoryPage(INSTRUMENT, "1m", null, 100))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        exception -> assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> service.validateStreamBatch(new CryptoMarketDataService.StreamBatch(List.of(),
                List.of(new CryptoMarketDataService.StreamCandle(INSTRUMENT, "1m", validRow())))))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        exception -> assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        verifyNoInteractions(client, candleWriter, tickerWriter);
    }

    @Test
    void nullArchiveBatchIsBadRequest() {
        assertThatThrownBy(() -> service.validateStreamBatch(null))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        exception -> assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        verifyNoInteractions(candleWriter, tickerWriter);
    }

    @Test
    void jsonNullArchiveBodyIsBadRequestAtTheHttpBoundary() throws Exception {
        CryptoMarketDataService mockedService = mock(CryptoMarketDataService.class);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new CryptoMarketController(mockedService,
                mock(CryptoHistoryImportService.class), mock(CryptoFundingService.class), mock(CryptoTurnoverService.class))).build();

        mvc.perform(post("/api/crypto/stream/archive").contentType(MediaType.APPLICATION_JSON).content("null"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(mockedService);
    }

    @Test
    void emptyArchiveBatchIsBadRequest() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new CryptoMarketController(service,
                mock(CryptoHistoryImportService.class), mock(CryptoFundingService.class), mock(CryptoTurnoverService.class))).build();
        mvc.perform(post("/api/crypto/stream/archive").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(client, candleWriter, tickerWriter);
    }

    @Test
    void validBrowserTickerBatchReturnsNoContentWithoutWritingPrices() throws Exception {
        ObjectNode ticker = validTicker();
        ticker.put("vol24h", "0".repeat(80) + "1");
        ticker.put("volCcy24h", "0".repeat(80) + "2");

        MockMvc mvc = MockMvcBuilders.standaloneSetup(new CryptoMarketController(service,
                mock(CryptoHistoryImportService.class), mock(CryptoFundingService.class), mock(CryptoTurnoverService.class))).build();
        String body = JSON.createObjectNode().set("tickers", JSON.createArrayNode().add(ticker)).toString();
        mvc.perform(post("/api/crypto/stream/archive").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isNoContent());
        verifyNoInteractions(client, candleWriter, tickerWriter);
    }

    @Test
    void archiveRejectsPrecisionOverflowBeforeExpandingScientificNotation() {
        ObjectNode ticker = validTicker();
        ticker.put("last", "1E+2147483647");

        assertThatThrownBy(() -> service.validateStreamBatch(new CryptoMarketDataService.StreamBatch(List.of(ticker), null)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        exception -> assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        verifyNoInteractions(tickerWriter);
    }

    @Test
    void archiveRejectsMetadataThatCannotFitPersistedColumns() {
        ObjectNode ticker = validTicker();
        ticker.put("baseCcy", "A".repeat(17));

        assertThatThrownBy(() -> service.validateStreamBatch(new CryptoMarketDataService.StreamBatch(List.of(ticker), null)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        exception -> assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        verifyNoInteractions(tickerWriter);
    }

    private static Stream<Arguments> invalidSingleTickers() {
        ObjectNode missingId = validTicker(); missingId.remove("instId");
        return Stream.of(
                Arguments.of("null response", (JsonNode) null),
                Arguments.of("object instead of array", validTicker()),
                Arguments.of("empty array", JSON.createArrayNode()),
                Arguments.of("multiple ticker rows", JSON.createArrayNode().add(validTicker()).add(validTicker())),
                Arguments.of("nonobject ticker row", JSON.createArrayNode().add("BTC-USDT")),
                Arguments.of("null ticker row", JSON.createArrayNode().addNull()),
                Arguments.of("missing instrument", JSON.createArrayNode().add(missingId)),
                Arguments.of("null instrument", JSON.createArrayNode().add(validTicker().putNull("instId"))),
                Arguments.of("numeric instrument", JSON.createArrayNode().add(validTicker().put("instId", 123))),
                Arguments.of("other spot instrument", JSON.createArrayNode().add(validTicker().put("instId", "ETH-USDT"))),
                Arguments.of("swap instead of spot", JSON.createArrayNode().add(validTicker().put("instId", "BTC-USDT-SWAP"))),
                Arguments.of("noncanonical lowercase instrument", JSON.createArrayNode().add(validTicker().put("instId", "btc-usdt"))),
                Arguments.of("instrument with whitespace", JSON.createArrayNode().add(validTicker().put("instId", " BTC-USDT "))));
    }

    private static Stream<String> validSingleTickerInstruments() { return Stream.of("BTC-USDT", "ETH-USDT-SWAP"); }

    private static Stream<Arguments> invalidRows() {
        return Stream.of(
                Arguments.of("object instead of candle row", JSON.createObjectNode()),
                Arguments.of("null candle row", JSON.getNodeFactory().nullNode()),
                Arguments.of("missing volume and confirmation fields", JSON.createArrayNode().add("123")),
                badField("nonnumeric timestamp", 0, "bad-time"),
                badField("zero timestamp", 0, "0"),
                badField("future timestamp", 0, Long.toString(Instant.now().plusSeconds(86_400).toEpochMilli())),
                badField("nonnumeric price", 1, "NaN"),
                badField("negative price", 1, "-1"),
                badField("zero price", 1, "0"),
                badField("integer precision overflow", 1, "1E+2147483647"),
                badField("too many fraction digits", 1, "10.0000000000000000001"),
                badField("high below open and close", 2, "9"),
                badField("low above open and close", 3, "11"),
                badField("negative volume", 5, "-1"),
                badField("nonnumeric volume", 5, "bad-volume"),
                badField("negative base-currency volume", 6, "-1"),
                badField("negative turnover", 7, "-1"),
                badField("nonnumeric turnover", 7, "bad-turnover"),
                badField("invalid confirmation", 8, "unknown"));
    }

    private static Arguments badField(String name, int index, String value) {
        ArrayNode row = validRow();
        row.set(index, JSON.getNodeFactory().textNode(value));
        return Arguments.of(name, row);
    }

    private static ArrayNode validRow() {
        return JSON.createArrayNode().add(Long.toString(Instant.now().toEpochMilli() - 900_000))
                .add("10").add("11").add("9").add("10").add("2").add("2").add("20").add("1");
    }

    private static ObjectNode validTicker() {
        return JSON.createObjectNode().put("instId", INSTRUMENT).put("ts", Long.toString(Instant.now().toEpochMilli()))
                .put("last", "10").put("open24h", "10").put("high24h", "11").put("low24h", "9")
                .put("vol24h", "2").put("volCcy24h", "20");
    }
}
