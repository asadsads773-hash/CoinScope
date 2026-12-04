package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockvision.common.ApiExceptionHandler;
import com.stockvision.crypto.Candle;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class QuantBreakoutEventsControllerTest {
    @Test void fetchesOnlyEventRetestWindowsAndRebuildsAfterTheNextClose() throws Exception {
        String symbol = "BTC-USDT-SWAP";
        long fourHours = 14_400_000L;
        long fifteenMinutes = 900_000L;
        long breakoutClose = Instant.parse("2026-11-28T12:00:00Z").toEpochMilli();
        long scanStart = breakoutClose - 100 * fourHours;
        long warmupStart = scanStart - 558 * fourHours;
        var history = mock(QuantTradingService.class);
        var quant = mock(QuantServiceClient.class);
        var clock = mock(Clock.class);
        var mapper = new ObjectMapper();
        var service = new QuantBreakoutEventsService(history, quant, mapper, clock);
        var mvc = MockMvcBuilders.standaloneSetup(new QuantBreakoutEventsController(service))
                .setControllerAdvice(new ApiExceptionHandler()).build();
        when(history.confirmedWindow(symbol, "4H", warmupStart, breakoutClose))
                .thenReturn(List.of(candle(breakoutClose - fourHours)));
        when(history.confirmedWindow(symbol, "15m", breakoutClose, breakoutClose + fifteenMinutes))
                .thenReturn(List.of(candle(breakoutClose)));
        when(quant.breakoutEvents(any())).thenAnswer(call -> {
            JsonNode payload = call.getArgument(0);
            long end = payload.path("end15m").asLong();
            assertEquals(scanStart, payload.path("scanStart").asLong());
            assertEquals(breakoutClose - fourHours, payload.path("candles4h").get(0).get(0).asLong());
            var response = mapper.createObjectNode();
            if (!payload.has("candles15m")) {
                var windows = response.putArray("windows");
                if (end > breakoutClose) windows.addObject().put("start", breakoutClose).put("end", end);
            } else {
                var data = payload.path("candles15m");
                assertEquals((end - breakoutClose) / fifteenMinutes, data.size());
                if (!data.isEmpty()) assertEquals(breakoutClose, data.get(0).get(0).asLong());
                response.putObject("counts");
                response.putArray("events").addObject().put("status", data.isEmpty() ? "pending" : "confirmed");
            }
            return response;
        });

        var request = get("/api/quant/breakout-events/btc-4h").param("bars", "100");
        when(clock.millis()).thenReturn(breakoutClose + 60_000L);
        mvc.perform(request).andExpect(status().isOk())
                .andExpect(jsonPath("$.instId").value(symbol)).andExpect(jsonPath("$.bars").value(100))
                .andExpect(jsonPath("$.events[0].status").value("pending"));
        mvc.perform(request).andExpect(status().isOk());
        verify(quant, times(2)).breakoutEvents(any());
        verify(history, never()).confirmedWindow(eq(symbol), eq("15m"), anyLong(), anyLong());

        when(clock.millis()).thenReturn(breakoutClose + fifteenMinutes + 60_000L);
        mvc.perform(request).andExpect(status().isOk())
                .andExpect(jsonPath("$.latest15mClose").value("2026-11-28T12:15:00Z"))
                .andExpect(jsonPath("$.events[0].status").value("confirmed"));
        verify(history).confirmedWindow(symbol, "15m", breakoutClose, breakoutClose + fifteenMinutes);
        mvc.perform(get("/api/quant/breakout-events/btc-4h").param("bars", "1201"))
                .andExpect(status().isBadRequest());
    }

    private static Candle candle(long when) {
        return new Candle(Instant.ofEpochMilli(when).toString(), BigDecimal.TEN, BigDecimal.TEN,
                BigDecimal.TEN, BigDecimal.TEN, "1", null, true);
    }
}
