package com.stockvision.crypto;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockvision.auth.AuthPrincipal;
import com.stockvision.auth.TradingAuthorization;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class PriceBehaviorResearchControllerTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void submitsAndTogglesOnlyForOperator() throws Exception {
        PriceBehaviorResearchService service = mock(PriceBehaviorResearchService.class);
        TradingAuthorization authorization = mock(TradingAuthorization.class);
        PriceBehaviorResearchController controller = new PriceBehaviorResearchController(service, authorization);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var principal = new AuthPrincipal("operator", "account-1");
        var authentication = new UsernamePasswordAuthenticationToken(principal, null);

        when(authorization.canTrade(any(Authentication.class))).thenReturn(false);
        mvc.perform(post("/api/quant/research/price-behavior/tasks")
                        .principal(authentication)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(service);

        when(authorization.canTrade(any(Authentication.class))).thenReturn(true);
        when(service.submit(eq(principal), any())).thenReturn(mapper.createObjectNode()
                .put("taskId", "pb-test").put("status", "SUCCEEDED"));
        when(service.setTypeEnabled(eq(principal), eq(false))).thenReturn(mapper.createObjectNode()
                .put("taskType", "PRICE_BEHAVIOR").put("enabled", false));

        mvc.perform(post("/api/quant/research/price-behavior/tasks")
                        .principal(authentication)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"instIds\":[\"BTC-USDT-SWAP\"],\"idempotencyKey\":\"test-key\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.taskId").value("pb-test"));
        mvc.perform(post("/api/quant/research/price-behavior/types/PRICE_BEHAVIOR/disable")
                        .principal(authentication))
                .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false));
        mvc.perform(get("/api/quant/research/price-behavior/status"))
                .andExpect(status().isOk());

        when(service.listTasks(eq(principal), eq(20), eq("lookup-key"))).thenReturn(mapper.createObjectNode()
                .put("total", 1).set("items", mapper.createArrayNode().add(
                        mapper.createObjectNode().put("taskId", "pb-test"))));
        when(service.taskEvents(eq(principal), eq("pb-test"), eq(2))).thenReturn(mapper.createObjectNode()
                .put("taskId", "pb-test").set("items", mapper.createArrayNode()));
        mvc.perform(get("/api/quant/research/price-behavior/tasks")
                        .principal(authentication).param("idempotencyKey", "lookup-key"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        mvc.perform(get("/api/quant/research/price-behavior/tasks/pb-test/events")
                        .principal(authentication).param("after", "2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.taskId").value("pb-test"));
    }
}
