package com.stockvision.quant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockvision.auth.AuthPrincipal;
import com.stockvision.auth.TradingAuthorization;
import com.stockvision.common.ApiExceptionHandler;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class QuantResearchBacktestControllerTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final AuthPrincipal operator = new AuthPrincipal("operator", "account-1");
    private QuantResearchJobService service;
    private TradingAuthorization authorization;
    private MockMvc mvc;
    private Authentication authentication;

    @BeforeEach
    void setUp() {
        service = mock(QuantResearchJobService.class);
        authorization = mock(TradingAuthorization.class);
        authentication = UsernamePasswordAuthenticationToken.authenticated(operator, null, List.of());
        when(authorization.canTrade(authentication)).thenReturn(true);
        mvc = MockMvcBuilders.standaloneSetup(new QuantResearchBacktestController(service, authorization))
                .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    @Test
    void submitAcceptsBacktestEnvelopeAndRejectsMalformedJson() throws Exception {
        when(service.submit(eq(operator), any())).thenReturn(mapper.readTree("""
                {"jobId":"job-1","taskType":"BACKTEST","status":"QUEUED","progress":0,
                 "inputDigest":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","events":[]}
                """));
        mvc.perform(post("/api/quant/research/backtests").principal(authentication)
                        .contentType("application/json").content("""
                                {"taskType":"BACKTEST","idempotencyKey":"key-1","input":{"templateId":"double-ma"}}
                                """))
                .andExpect(status().isAccepted())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.jobId").value("job-1"))
                .andExpect(jsonPath("$.taskType").value("BACKTEST"));
        mvc.perform(post("/api/quant/research/backtests").principal(authentication)
                        .contentType("application/json").content("{broken"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("研究任务请求 JSON 格式无效。"));
    }

    @Test
    void guestCannotListOrSubmit() throws Exception {
        when(authorization.canTrade((Authentication) null)).thenReturn(false);
        mvc.perform(get("/api/quant/research/backtests")).andExpect(status().isForbidden());
        mvc.perform(post("/api/quant/research/backtests").contentType("application/json").content("{}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void listSupportsTaskTypeAndLegacyJobTypeAlias() throws Exception {
        when(service.list(operator, "BACKTEST", null, 25))
                .thenReturn(mapper.readTree("{\"jobs\":[]}"));
        mvc.perform(get("/api/quant/research/backtests").principal(authentication)
                        .param("jobType", "BACKTEST").param("limit", "25"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobs").isArray());
        verify(service).list(operator, "BACKTEST", null, 25);
    }

    @Test
    void eventsStreamAndExportUseDownloadHeaders() throws Exception {
        when(service.sseEventStream(operator, "job-1", 2)).thenReturn(
                "id: 3\nevent: completed\ndata: {\"jobId\":\"job-1\",\"terminal\":true}\n\n");
        mvc.perform(get("/api/quant/research/backtests/job-1/events").principal(authentication).param("after", "2"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "text/event-stream;charset=UTF-8"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("event: completed")));

        byte[] csv = "rowType,rowIndex\njob,0\n".getBytes(StandardCharsets.UTF_8);
        when(service.export(operator, "job-1", "csv")).thenReturn(
                new QuantResearchJobService.ExportFile("coinscope-backtest-job-1.csv", "text/csv; charset=UTF-8", csv));
        mvc.perform(get("/api/quant/research/backtests/job-1/export").principal(authentication).param("format", "csv"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition",
                        org.hamcrest.Matchers.containsString("attachment")))
                .andExpect(content().bytes(csv));
    }

    @Test
    void typeToggleAndCancelRoutesDelegate() throws Exception {
        when(service.setTypeEnabled(operator, "BACKTEST", false))
                .thenReturn(mapper.readTree("{\"jobsEnabled\":true,\"scheduleEnabled\":false,\"types\":[]}"));
        when(service.cancel(operator, "job-1"))
                .thenReturn(mapper.readTree("{\"jobId\":\"job-1\",\"status\":\"CANCELLED\"}"));
        mvc.perform(post("/api/quant/research/backtests/types/BACKTEST/disable").principal(authentication))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobsEnabled").value(true));
        mvc.perform(post("/api/quant/research/backtests/job-1/cancel").principal(authentication))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
    }

    @Test
    void publicInstrumentRouteDelegatesWithoutAccountAccess() throws Exception {
        when(service.instrument("BTC-USDT"))
                .thenReturn(mapper.readTree("{\"instId\":\"BTC-USDT\",\"marketType\":\"SPOT\",\"tickSz\":\"0.1\"}"));
        mvc.perform(get("/api/quant/research/backtests/instruments/BTC-USDT").principal(authentication))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.marketType").value("SPOT"))
                .andExpect(jsonPath("$.tickSz").value("0.1"));
        verify(service).instrument("BTC-USDT");
    }
}
