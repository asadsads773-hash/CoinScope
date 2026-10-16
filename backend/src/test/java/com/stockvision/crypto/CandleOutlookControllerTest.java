package com.stockvision.crypto;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.stockvision.common.ApiExceptionHandler;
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
                .andExpect(jsonPath("$.timeframe").value("1D")).andExpect(jsonPath("$.status").value("INSUFFICIENT_DATA"));
        verify(service).getOutlook("BTC-USDT", "1D", null);
    }
    @Test void selectedHistoricalPeriodAndZonedCutoffArePassedThroughAndErrorsStayExplicit() throws Exception {
        when(service.getOutlook("ETH-USDT-SWAP", "5m", "2026-10-09T10:30:00+08:00"))
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_REQUEST, "分析时间无效。"));
        mvc.perform(get("/api/crypto/ETH-USDT-SWAP/candle-outlook").param("bar", "5m").param("asOf", "2026-10-09T10:30:00+08:00"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail").value("分析时间无效。"));
    }
    @Test void selectedAnalysisIsGetOnly() throws Exception {
        mvc.perform(post("/api/crypto/BTC-USDT/candle-outlook").contentType("application/json").content("{}"))
                .andExpect(status().isMethodNotAllowed()); verifyNoInteractions(service);
    }
}
