package com.stockvision.crypto;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.stockvision.storage.CandleHistoryReader;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CryptoTurnoverServiceTest {
    private static final String INST = "QQQ-USDT-SWAP";
    private static final Instant END = Instant.parse("2026-10-09T04:30:00Z");
    private final ObjectMapper mapper = new ObjectMapper();
    private final OkxPublicClient client = mock(OkxPublicClient.class);
    private final CandleHistoryReader reader = mock(CandleHistoryReader.class);
    private final CryptoCandleHistoryWriter writer = mock(CryptoCandleHistoryWriter.class);
    private final CryptoTurnoverService service = new CryptoTurnoverService(client, reader, writer,
            Clock.fixed(END.plusSeconds(30), ZoneOffset.UTC));

    @Test void sumsExactly96ClosedCandlesAndNeverStoresOpenOne() {
        when(client.get(anyString(), anyMap())).thenReturn(rows(false));
        var result = service.getTurnover(INST);
        assertEquals(new BigDecimal("192"), result.turnover24h());
        assertEquals(END.minusSeconds(86400).toString(), result.windowStart());
        assertEquals(END.toString(), result.windowEnd());
        assertEquals(96, result.candleCount());
        assertTrue(result.complete());
        assertFalse(result.stale());
        assertSame(result, service.getTurnover(INST));
        verify(reader).readDescending(INST, "15m", END.toEpochMilli(), 96);
        verify(client).get("/api/v5/market/candles", Map.of("instId", INST, "bar", "15m", "limit", "97"));
        verify(writer).upsert(eq(INST), eq("15m"), argThat(candles -> candles.size() == 96 &&
                candles.stream().allMatch(candle -> candle.confirmed() && Instant.parse(candle.datetime()).isBefore(END))));
    }

    @Test void aGapCannotBeHiddenByExtraOrUnconfirmedCandles() {
        when(client.get(anyString(), anyMap())).thenReturn(rows(true));
        var result = service.getTurnover(INST);
        assertEquals(95, result.candleCount());
        assertFalse(result.complete());
        assertNull(result.turnover24h());
    }

    private ArrayNode rows(boolean gap) {
        ArrayNode rows = mapper.createArrayNode();
        for (int i = 0; i <= 96; i++) {
            rows.add(mapper.createArrayNode().add(Long.toString(END.minusSeconds(i * 900L).toEpochMilli()))
                    .add("1").add("1").add("1").add("1").add("1").add("1")
                    .add(i == 0 ? "999" : "2").add(i == 0 || gap && i == 15 ? "0" : "1"));
        }
        return rows;
    }
}
