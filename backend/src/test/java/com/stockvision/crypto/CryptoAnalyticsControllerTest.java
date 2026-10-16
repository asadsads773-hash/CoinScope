package com.stockvision.crypto;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockvision.common.ApiExceptionHandler;
import java.math.BigDecimal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class CryptoAnalyticsControllerTest {
    private CryptoAnalyticsService service;
    private MockMvc mvc;
    @BeforeEach void setUp() {
        service = mock(CryptoAnalyticsService.class);
        ObjectMapper mapper = Jackson2ObjectMapperBuilder.json().serializationInclusion(JsonInclude.Include.NON_NULL).build();
        mvc = MockMvcBuilders.standaloneSetup(new CryptoAnalyticsController(service)).setControllerAdvice(new ApiExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
    }
    @Test void publicEndpointsNeedNoAccountAndRetainUnitsAndNullMetadataDespiteGlobalNonNullSetting() throws Exception {
        String id = "BTC-USDT-SWAP", at = "2026-10-10T15:00:00Z";
        when(service.getLongShortRatio(id)).thenReturn(new CryptoAnalyticsService.LongShortRatio(id, "BTC", BigDecimal.ONE, "5m", at, "OKX"));
        when(service.getBasis(id)).thenReturn(new CryptoAnalyticsService.Basis(id, "BTC-USDT", BigDecimal.TEN, new BigDecimal("9"), new BigDecimal("-1"), new BigDecimal("-10"), at, "OKX"));
        when(service.getOrderBookImbalance(id)).thenReturn(new CryptoAnalyticsService.OrderBookImbalance(id, 20, BigDecimal.ZERO, BigDecimal.ZERO, null, at, "OKX"));
        when(service.getVolume(id)).thenReturn(new CryptoAnalyticsService.Volume(id, "BTC", BigDecimal.ONE, null, null, "USDT", false, true, "等待分钟数据", null, null, at, "OKX"));
        mvc.perform(get("/api/crypto/" + id + "/long-short-ratio")).andExpect(status().isOk()).andExpect(jsonPath("$.ratio").value(1))
                .andExpect(jsonPath("$.coinSymbol").value("BTC")).andExpect(jsonPath("$.period").value("5m"));
        mvc.perform(get("/api/crypto/" + id + "/basis")).andExpect(status().isOk()).andExpect(jsonPath("$.basis").value(-1))
                .andExpect(jsonPath("$.basisPercent").value(-10)).andExpect(jsonPath("$.spotInstId").value("BTC-USDT"));
        mvc.perform(get("/api/crypto/" + id + "/order-book-imbalance")).andExpect(status().isOk()).andExpect(jsonPath("$.depth").value(20))
                .andExpect(jsonPath("$.imbalance").value(org.hamcrest.Matchers.nullValue()));
        mvc.perform(get("/api/crypto/" + id + "/volume")).andExpect(status().isOk()).andExpect(jsonPath("$.contracts24h").value(1))
                .andExpect(jsonPath("$.coinVolume24h").value(org.hamcrest.Matchers.nullValue())).andExpect(jsonPath("$.turnover24h").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.turnoverWindowStart").value(org.hamcrest.Matchers.nullValue())).andExpect(jsonPath("$.turnoverWindowEnd").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.quoteCcy").value("USDT")).andExpect(jsonPath("$.turnoverComplete").value(false)).andExpect(jsonPath("$.turnoverStale").value(true));
    }
    @Test void unsupportedSpotAndIndependentPublicOutageHaveReadableProblemDetails() throws Exception {
        when(service.getLongShortRatio("BTC-USDT")).thenThrow(new ResponseStatusException(HttpStatus.BAD_REQUEST, "公开指标仅支持永续合约。"));
        mvc.perform(get("/api/crypto/BTC-USDT/long-short-ratio")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail").value("公开指标仅支持永续合约。"));
        when(service.getBasis("ETH-USDT-SWAP")).thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "OKX 公开行情暂不可用。"));
        mvc.perform(get("/api/crypto/ETH-USDT-SWAP/basis")).andExpect(status().isBadGateway()).andExpect(jsonPath("$.detail").value("OKX 公开行情暂不可用。"));
    }
}
