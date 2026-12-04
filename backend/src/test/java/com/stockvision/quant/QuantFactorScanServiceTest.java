package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockvision.crypto.Candle;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class QuantFactorScanServiceTest {
    private static final long INTERVAL = 14_400_000L;
    private static final long END = Instant.parse("2026-12-03T00:00:00Z").toEpochMilli();
    private final ObjectMapper mapper = new ObjectMapper();
    private final QuantTradingService history = mock(QuantTradingService.class);
    private final QuantServiceClient quant = mock(QuantServiceClient.class);
    private final QuantFactorScanService service = new QuantFactorScanService(history, quant, mapper,
            Clock.fixed(Instant.parse("2026-12-03T04:00:10Z"), ZoneOffset.UTC));

    @Test void readsOneClosedWindowAndKeepsAvailableResultsWhenOneContractFails() throws Exception {
        long start = END - 300 * INTERVAL;
        var candle = new Candle(null, null, null, null, BigDecimal.TEN, null, null, true);
        when(history.confirmedWindow("BTC-USDT-SWAP", "4H", start, END)).thenReturn(Collections.nCopies(300, candle));
        when(history.confirmedWindow("ETH-USDT-SWAP", "4H", start, END))
                .thenThrow(new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "missing candles"));
        when(quant.factorScan(any())).thenAnswer(call -> {
            JsonNode snapshot = call.getArgument(0);
            assertEquals(END, snapshot.path("closedThrough").asLong());
            assertEquals(1, snapshot.path("series").size());
            assertEquals(300, snapshot.path("series").get(0).path("closes").size());
            var report = mapper.createObjectNode().put("inputSha256", "fixture");
            report.putArray("results").addObject().put("instId", "BTC-USDT-SWAP");
            return report;
        });
        JsonNode report = service.scan(mapper.readTree("""
                {"instIds":["BTC-USDT-SWAP","ETH-USDT-SWAP"],"bar":"4H","bars":300,"horizon":3}
                """));
        assertEquals("ETH-USDT-SWAP", report.path("unavailable").get(0).path("instId").asText());
        assertEquals("BTC-USDT-SWAP", report.path("results").get(0).path("instId").asText());
        assertEquals(10, report.path("snapshot").path("series").get(0).path("closes").get(0).asInt());
    }

    @Test void rejectsDuplicateContractBeforeReadingHistory() throws Exception {
        JsonNode input = mapper.readTree("""
                {"instIds":["BTC-USDT-SWAP","BTC-USDT-SWAP"],"bar":"4H","bars":300,"horizon":3}
                """);
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class, () -> service.scan(input)).getStatusCode());
        verifyNoInteractions(history, quant);
    }
}
