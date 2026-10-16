package com.stockvision.crypto;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockvision.common.ApiExceptionHandler;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class CryptoOrderFlowControllerTest {
    private CryptoOrderFlowService service;
    private MockMvc mvc;

    @BeforeEach void setUp() {
        service = mock(CryptoOrderFlowService.class);
        ObjectMapper mapper = Jackson2ObjectMapperBuilder.json().serializationInclusion(JsonInclude.Include.NON_NULL).build();
        mvc = MockMvcBuilders.standaloneSetup(new CryptoOrderFlowController(service)).setControllerAdvice(new ApiExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
    }

    @Test void publicEndpointPreservesWindowCoinUnitsPointCvdAndNullWarnings() throws Exception {
        String id = "BTC-USDT-SWAP", start = "2026-10-12T05:55:00Z", end = "2026-10-12T06:00:00Z";
        var point = new CryptoOrderFlowService.Point(start, new BigDecimal("2.5"), new BigDecimal("4"), new BigDecimal("-1.5"), new BigDecimal("-1.5"));
        when(service.getOrderFlow(id)).thenReturn(new CryptoOrderFlowService.OrderFlow(id, "BTC", "CONTRACTS", "5m", "BTC", "OKX",
                "OKX 当前永续合约", end, start, end, point.buyVolume(), point.sellVolume(), point.delta(), point.cvd(), List.of(point), null));
        mvc.perform(get("/api/crypto/" + id + "/order-flow")).andExpect(status().isOk())
                .andExpect(jsonPath("$.marketType").value("CONTRACTS")).andExpect(jsonPath("$.unit").value("BTC"))
                .andExpect(jsonPath("$.scope").value("OKX 当前永续合约")).andExpect(jsonPath("$.period").value("5m"))
                .andExpect(jsonPath("$.windowStart").value(start)).andExpect(jsonPath("$.windowEnd").value(end))
                .andExpect(jsonPath("$.buyVolume").value(2.5)).andExpect(jsonPath("$.sellVolume").value(4))
                .andExpect(jsonPath("$.delta").value(-1.5)).andExpect(jsonPath("$.cvd").value(-1.5))
                .andExpect(jsonPath("$.points[0].timestamp").value(start)).andExpect(jsonPath("$.points[0].cvd").value(-1.5))
                .andExpect(jsonPath("$.warning").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test void badInstrumentAndTemporaryOutageReturnReadableProblemDetails() throws Exception {
        when(service.getOrderFlow("SOL-USDT")).thenThrow(new ResponseStatusException(HttpStatus.BAD_REQUEST, "主动成交量仅支持 BTC、ETH。"));
        mvc.perform(get("/api/crypto/SOL-USDT/order-flow")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("主动成交量仅支持 BTC、ETH。"));
        when(service.getOrderFlow("ETH-USDT")).thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "OKX 主动成交量暂不可用。"));
        mvc.perform(get("/api/crypto/ETH-USDT/order-flow")).andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.detail").value("OKX 主动成交量暂不可用。"));
    }
}
