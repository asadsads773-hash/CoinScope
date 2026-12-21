package com.stockvision.quant;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class QuantCapitalEfficiencyControllerTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void routesDemoAndRealSeparatelyAndForwardsTheRequestedRange() throws Exception {
        QuantCapitalEfficiencyService demo = mock(QuantCapitalEfficiencyService.class);
        QuantCapitalEfficiencyService real = mock(QuantCapitalEfficiencyService.class);
        when(demo.report(null, null)).thenReturn(mapper.createObjectNode()
                .put("environment", "DEMO").put("scope", "ACCOUNT_CAPITAL_EFFICIENCY"));
        when(real.report("2026-12-18T00:00:00Z", "2026-12-18T01:00:00Z"))
                .thenReturn(mapper.createObjectNode()
                        .put("environment", "REAL").put("scope", "ACCOUNT_CAPITAL_EFFICIENCY"));
        var mvc = MockMvcBuilders.standaloneSetup(
                new QuantCapitalEfficiencyController(demo, real)).build();

        mvc.perform(get("/api/quant/live/capital-efficiency"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.environment").value("DEMO"))
                .andExpect(jsonPath("$.scope").value("ACCOUNT_CAPITAL_EFFICIENCY"));
        verify(demo).report(null, null);

        mvc.perform(get("/api/quant/real/capital-efficiency")
                        .param("from", "2026-12-18T00:00:00Z")
                        .param("to", "2026-12-18T01:00:00Z"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.environment").value("REAL"));
        verify(real).report("2026-12-18T00:00:00Z", "2026-12-18T01:00:00Z");
    }
}
