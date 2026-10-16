package com.stockvision.paper;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class PaperTradingControllerTest {
    private PaperTradingService service;
    private MockMvc mvc;
    @BeforeEach void setUp() {
        service = mock(PaperTradingService.class);
        mvc = MockMvcBuilders.standaloneSetup(new PaperTradingController(service)).build();
    }
    @Test void stateRequiresAccountHeader() throws Exception {
        mvc.perform(get("/api/paper-trading/state")).andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }
    @Test void orderRequiresAccountHeader() throws Exception {
        mvc.perform(post("/api/paper-trading/orders").contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }
    @Test void accountHeaderIsPassedToService() throws Exception {
        String account = "15e48b50-e833-49c2-9168-87a355e72c17";
        mvc.perform(get("/api/paper-trading/state").header("X-Paper-Account", account)).andExpect(status().isOk());
        verify(service).state(account);
    }
}
