package com.stockvision.crypto;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.stockvision.common.ApiExceptionHandler;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class CandleOutlookControllerTest {
    private CandleOutlookService service;
    private MockMvc mvc;
    @BeforeEach void setUp() {
        service = mock(CandleOutlookService.class);
        mvc = MockMvcBuilders.standaloneSetup(new CandleOutlookController(service))
                .setControllerAdvice(new ApiExceptionHandler()).build();
    }
    @Test void defaultDailySelectionDelegatesWithoutAnyCurrentTickerOrAccountHeader() throws Exception {
        when(service.getOutlook("BTC-USDT", "1D", null)).thenReturn(new CandleOutlook("BTC-USDT", "1D", "INSUFFICIENT_DATA", "NEUTRAL", "数据不足",
                "没有已收盘历史。", "无法计算均线。", null, null, null, null, 0, "2026-10-10T00:00:00Z", "历史不足。", "OKX_PUBLIC",
                "2026-10-10T00:00:00Z", null, null, List.of()));
        mvc.perform(get("/api/crypto/BTC-USDT/candle-outlook")).andExpect(status().isOk())
                .andExpect(jsonPath("$.timeframe").value("1D")).andExpect(jsonPath("$.status").value("INSUFFICIENT_DATA"))
                .andExpect(jsonPath("$.tradePlan").value(org.hamcrest.Matchers.nullValue()));
        verify(service).getOutlook("BTC-USDT", "1D", null);
    }
    @Test void fourHourResponseSerializesConditionalPlanAndSignalTimes() throws Exception {
        var candles = new ArrayList<Candle>();
        Instant start = Instant.parse("2026-10-01T00:00:00Z");
        for (int index = 0; index < 21; index++) {
            candles.add(new Candle(start.plusSeconds(index * 14_400L).toString(), new BigDecimal("100"),
                    new BigDecimal(index == 20 ? "116" : "110"), new BigDecimal("90"),
                    new BigDecimal(index == 20 ? "115" : "100"), "1", "1", true));
        }
        var plan = FourHourTradePlanCalculator.calculate("4H", "READY", true, candles);
        when(service.getOutlook("BTC-USDT-SWAP", "4H", null)).thenReturn(new CandleOutlook("BTC-USDT-SWAP", "4H", "READY", "BULLISH", "看涨",
                "已收盘研判。", "均线说明。", null, plan.referencePrice(), plan.candleCloseTime(), plan.candleCloseTime(), 200,
                "2026-10-05T00:00:00Z", null, "OKX_PUBLIC", "2026-10-05T00:00:00Z", start.toString(),
                candles.getLast().datetime(), candles, plan));
        mvc.perform(get("/api/crypto/BTC-USDT-SWAP/candle-outlook").param("bar", "4H"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.tradePlan.timeframe").value("4H"))
                .andExpect(jsonPath("$.tradePlan.status").value("READY"))
                .andExpect(jsonPath("$.tradePlan.referencePrice").value(115))
                .andExpect(jsonPath("$.tradePlan.support").value(90)).andExpect(jsonPath("$.tradePlan.resistance").value(110))
                .andExpect(jsonPath("$.tradePlan.candleCloseTime").value(start.plusSeconds(21 * 14_400).toString()))
                .andExpect(jsonPath("$.tradePlan.validUntil").value(start.plusSeconds(22 * 14_400).toString()))
                .andExpect(jsonPath("$.tradePlan.setups.length()").value(4))
                .andExpect(jsonPath("$.tradePlan.setups[2].id").value("RESISTANCE_BREAKOUT_LONG"))
                .andExpect(jsonPath("$.tradePlan.setups[2].status").value("CONFIRMED"))
                .andExpect(jsonPath("$.tradePlan.setups[2].rewardRisk").value(2));
    }
    @Test void selectedHistoricalPeriodAndZonedCutoffArePassedThroughAndErrorsStayExplicit() throws Exception {
        when(service.getOutlook("ETH-USDT-SWAP", "15m", "2026-10-09T10:30:00+08:00"))
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_REQUEST, "分析时间无效。"));
        mvc.perform(get("/api/crypto/ETH-USDT-SWAP/candle-outlook").param("bar", "15m").param("asOf", "2026-10-09T10:30:00+08:00"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail").value("分析时间无效。"));
    }
    @Test void selectedAnalysisIsGetOnly() throws Exception {
        mvc.perform(post("/api/crypto/BTC-USDT/candle-outlook").contentType("application/json").content("{}"))
                .andExpect(status().isMethodNotAllowed()); verifyNoInteractions(service);
    }
}
