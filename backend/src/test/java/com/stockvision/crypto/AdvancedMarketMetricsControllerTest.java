package com.stockvision.crypto;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import com.stockvision.common.ApiExceptionHandler;

class AdvancedMarketMetricsControllerTest {
    @Test void independentlyUnavailableMetricsHaveExplicitNullsAndNoPrivateAccountRequirements() throws Exception {
        var client = mock(CoinalyzePublicClient.class);
        when(client.getLiquidationsPage()).thenThrow(new IllegalStateException());
        when(client.getBitcoinReferencePage()).thenReturn(AdvancedMarketMetricsServiceTest.reference());
        var service = new AdvancedMarketMetricsService(client, Clock.fixed(Instant.parse("2026-10-14T12:00:00Z"), ZoneOffset.UTC));
        var mvc = MockMvcBuilders.standaloneSetup(new AdvancedMarketMetricsController(service)).setControllerAdvice(new ApiExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(new ObjectMapper())).build();
        mvc.perform(get("/api/crypto/ETH-USDT-SWAP/advanced-metrics")).andExpect(status().isOk())
                .andExpect(jsonPath("$.elr.status").value("REFERENCE")).andExpect(jsonPath("$.elr.asset").value("BTC"))
                .andExpect(jsonPath("$.elr.canonicalStatus").value("UNAVAILABLE")).andExpect(jsonPath("$.elr.value").value(.0936))
                .andExpect(jsonPath("$.elr.openInterestBtc").value(162239)).andExpect(jsonPath("$.elr.reserveBtc").value(1733337))
                .andExpect(jsonPath("$.globalLiquidations.status").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.globalLiquidations.totalUsd").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.globalLiquidations.complete").value(false))
                .andExpect(jsonPath("$.globalLiquidations.approximated").value(true))
                .andExpect(jsonPath("$.globalLiquidations.sourceUpdatedAt").value(org.hamcrest.Matchers.nullValue()));
    }
}
