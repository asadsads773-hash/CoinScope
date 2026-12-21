package com.stockvision.quant;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class QuantEquitySnapshotControllerTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final QuantEquitySnapshotService demo = mock(QuantEquitySnapshotService.class);
    private final QuantEquitySnapshotService real = mock(QuantEquitySnapshotService.class);
    private final MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new QuantEquitySnapshotController(demo, real)).build();

    @Test
    void forwardsTheRequestedRangeToTheSelectedEnvironmentOnly() throws Exception {
        when(demo.history("2026-12-01T00:00:00Z", "2026-12-08T00:00:00Z"))
                .thenReturn(mapper.createObjectNode().put("environment", "DEMO").put("enabled", true));
        when(real.history(null, null))
                .thenReturn(mapper.createObjectNode().put("environment", "REAL").put("enabled", false));

        mvc.perform(get("/api/quant/live/equity-history")
                        .param("from", "2026-12-01T00:00:00Z")
                        .param("to", "2026-12-08T00:00:00Z"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.environment").value("DEMO"))
                .andExpect(jsonPath("$.enabled").value(true));
        mvc.perform(get("/api/quant/real/equity-history"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.environment").value("REAL"))
                .andExpect(jsonPath("$.enabled").value(false));

        verify(demo).history("2026-12-01T00:00:00Z", "2026-12-08T00:00:00Z");
        verify(real).history(null, null);
        verifyNoMoreInteractions(demo, real);
    }
}
