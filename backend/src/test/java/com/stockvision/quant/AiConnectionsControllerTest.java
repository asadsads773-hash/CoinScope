package com.stockvision.quant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AiConnectionsControllerTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void gatewayFailuresExposeTraceIdWithoutPrivateInput() throws Exception {
        AiGatewayService service = mock(AiGatewayService.class);
        when(service.test(any(), eq("operator"), eq("fixture-idempotency")))
                .thenThrow(new AiGatewayException(HttpStatus.TOO_MANY_REQUESTS, "BUDGET_EXHAUSTED",
                        "本月 AI 预算不足，请求未发送给模型供应商。", "request-fixture",
                        "BUDGET_REJECTED", true));
        var mvc = MockMvcBuilders.standaloneSetup(new AiConnectionsController(service)).build();
        var authentication = UsernamePasswordAuthenticationToken.authenticated(
                "operator", "not-used", List.of());
        mvc.perform(post("/api/system/llm/test")
                        .with(request -> {
                            request.setUserPrincipal(authentication);
                            return request;
                        })
                        .header("Idempotency-Key", "fixture-idempotency")
                        .contentType("application/json")
                        .content("{\"id\":\"profile-fixture\",\"prompt\":\"private text\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("BUDGET_EXHAUSTED"))
                .andExpect(jsonPath("$.requestId").value("request-fixture"))
                .andExpect(jsonPath("$.callStatus").value("BUDGET_REJECTED"))
                .andExpect(jsonPath("$.detail").value("本月 AI 预算不足，请求未发送给模型供应商。"))
                .andExpect(jsonPath("$.prompt").doesNotExist());
    }

    @Test
    void requestLookupReturnsNotFoundWithoutEchoingUnknownIdentifierAsData() throws Exception {
        AiGatewayService service = mock(AiGatewayService.class);
        var empty = mapper.createObjectNode();
        empty.putArray("requests");
        when(service.requests("missing-request", 1)).thenReturn(empty);
        var mvc = MockMvcBuilders.standaloneSetup(new AiConnectionsController(service)).build();
        mvc.perform(get("/api/system/llm/requests/missing-request"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("AI_REQUEST_NOT_FOUND"))
                .andExpect(jsonPath("$.requestId").value("missing-request"))
                .andExpect(header().string("Cache-Control", "no-store"));
    }
}
