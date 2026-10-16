package com.stockvision.crypto;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.stockvision.common.ApiExceptionHandler;
import com.stockvision.crypto.CryptoOptionsMetrics.OptionReference;
import java.math.BigDecimal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class CryptoOptionsControllerTest {
    private CryptoOptionsService service;
    private MockMvc mvc;
    @BeforeEach void setUp() {
        service = mock(CryptoOptionsService.class);
        mvc = MockMvcBuilders.standaloneSetup(new CryptoOptionsController(service)).setControllerAdvice(new ApiExceptionHandler()).build();
    }
    @Test void publicEndpointPreservesUnknownOiAndRawIvFractionWithoutAccountOrCredentials() throws Exception {
        OptionReference call = new OptionReference("BTC-USD-261012-80000-C", new BigDecimal("0.38"), null, null, null, null, null, "2026-10-11T01:00:00Z");
        when(service.getMetrics("BTC-USDT-SWAP")).thenReturn(new CryptoOptionsMetrics("BTC-USDT-SWAP", "BTC", "BTC-USD", null, null, null, 2,
                "2026-10-11T01:00:00Z", "OKX", "2026-10-12T08:00:00Z", new BigDecimal("80000"), new BigDecimal("80300"), call, null, "OI 暂不可用。"));
        mvc.perform(get("/api/crypto/BTC-USDT-SWAP/options-metrics")).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalContracts").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.call.markIv").value(0.38)).andExpect(jsonPath("$.call.bidIv").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.instFamily").value("BTC-USD")).andExpect(jsonPath("$.source").value("OKX"));
    }
    @Test void unsupportedAndUpstreamFailuresRemainSeparatePublicApiErrors() throws Exception {
        when(service.getMetrics("BTC-USDT")).thenThrow(new ResponseStatusException(HttpStatus.BAD_REQUEST, "仅支持 BTC、ETH 永续对应期权。"));
        when(service.getMetrics("ETH-USDT-SWAP")).thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "OKX 期权指标暂不可用。"));
        mvc.perform(get("/api/crypto/BTC-USDT/options-metrics")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/crypto/ETH-USDT-SWAP/options-metrics")).andExpect(status().isBadGateway()).andExpect(jsonPath("$.detail").value("OKX 期权指标暂不可用。"));
    }
}
