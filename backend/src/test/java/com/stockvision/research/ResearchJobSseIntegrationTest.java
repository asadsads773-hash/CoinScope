package com.stockvision.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.auth.AuthController;
import com.stockvision.auth.AuthDataConfiguration;
import com.stockvision.auth.AuthSecurityConfiguration;
import com.stockvision.auth.AuthStore;
import com.stockvision.auth.TradingAuthorization;
import com.stockvision.common.ApiExceptionHandler;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;

@SpringBootTest(classes = ResearchJobSseIntegrationTest.TestApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.datasource.url=jdbc:h2:mem:research-sse;MODE=MySQL;DB_CLOSE_DELAY=-1",
                "spring.datasource.username=sa", "spring.datasource.password=",
                "spring.datasource.hikari.connection-init-sql=SELECT 1",
                "coinscope.auth.datasource.url=jdbc:h2:mem:research-sse-shared;MODE=MySQL;DB_CLOSE_DELAY=-1",
                "coinscope.auth.datasource.username=sa", "coinscope.auth.datasource.password=",
                "spring.jpa.hibernate.ddl-auto=none",
                "coinscope.auth.bootstrap-username=admin", "coinscope.auth.bootstrap-password=test-password-12345",
                "coinscope.auth.guest-password=test-password-12345",
                "coinscope.research.jobs-enabled=true", "coinscope.research.api-url=http://127.0.0.1:18130",
                "coinscope.research.event-poll-ms=100", "coinscope.research.event-heartbeat-ms=1000",
                "coinscope.research.event-stream-timeout-ms=10000"
        })
class ResearchJobSseIntegrationTest {
    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import({AuthDataConfiguration.class, AuthSecurityConfiguration.class, AuthStore.class, AuthController.class,
            TradingAuthorization.class, ApiExceptionHandler.class, ResearchConfiguration.class,
            ResearchJobController.class, ResearchJobEventStreamer.class})
    static class TestApplication {
        @Bean ResearchJobService researchJobService() { return mock(ResearchJobService.class); }
        @Bean ResearchScheduleState researchScheduleState() { return new ResearchScheduleState(); }
    }

    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;
    @Autowired ResearchJobService jobs;

    @BeforeEach
    void resetJobs() {
        reset(jobs);
    }

    @Test
    void streamsPersistedEventsAndResumesFromAfterSequence() throws Exception {
        when(jobs.streamContext(any(), eq("job-sse"))).thenAnswer(invocation -> mapper.createObjectNode()
                .put("jobId", "job-sse").put("status", "RUNNING").put("terminal", false));
        when(jobs.events(any(), eq("job-sse"), anyLong(), anyInt())).thenAnswer(invocation -> {
            long after = invocation.getArgument(2);
            ObjectNode batch = mapper.createObjectNode().put("jobId", "job-sse");
            var events = batch.putArray("events");
            if (after < 2) {
                events.addObject().put("sequence", 1).put("type", "job_queued").put("progress", 0)
                        .put("status", "QUEUED").put("terminal", false);
                events.addObject().put("sequence", 2).put("type", "attempt_started").put("progress", 10)
                        .put("status", "RUNNING").put("terminal", false);
                batch.put("jobStatus", "RUNNING").put("terminal", false).put("lastSequence", 2);
            } else {
                events.addObject().put("sequence", 3).put("type", "succeeded").put("progress", 100)
                        .put("status", "SUCCEEDED").put("terminal", true);
                batch.put("jobStatus", "SUCCEEDED").put("terminal", true).put("lastSequence", 3);
            }
            return batch;
        });

        CookieManager cookies = new CookieManager();
        HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).connectTimeout(Duration.ofSeconds(3)).build();
        String base = "http://127.0.0.1:" + port;
        String csrf = login(http, base);

        HttpRequest first = HttpRequest.newBuilder(URI.create(base + "/api/quant/research/jobs/job-sse/events?after=0"))
                .header("Accept", MediaType.TEXT_EVENT_STREAM_VALUE).timeout(Duration.ofSeconds(20)).GET().build();
        HttpResponse<Stream<String>> streamed = http.send(first, HttpResponse.BodyHandlers.ofLines());
        assertEquals(200, streamed.statusCode());
        List<String> dataIds = new ArrayList<>();
        streamed.body().forEach(line -> {
            if (line.startsWith("id:")) dataIds.add(line.substring(3).trim());
        });
        assertEquals(List.of("1", "2", "3"), dataIds);

        HttpRequest resumed = HttpRequest.newBuilder(URI.create(base + "/api/quant/research/jobs/job-sse/events"))
                .header("Accept", MediaType.TEXT_EVENT_STREAM_VALUE).header("Last-Event-ID", "2")
                .timeout(Duration.ofSeconds(20)).GET().build();
        HttpResponse<Stream<String>> again = http.send(resumed, HttpResponse.BodyHandlers.ofLines());
        assertEquals(200, again.statusCode());
        List<String> resumedIds = new ArrayList<>();
        again.body().forEach(line -> {
            if (line.startsWith("id:")) resumedIds.add(line.substring(3).trim());
        });
        assertEquals(List.of("3"), resumedIds);
    }

    @Test
    void terminalTaskReplaysEveryFullPageBeforeTheEmptyTailClosesTheStream() throws Exception {
        when(jobs.detail(any(), eq("job-full-pages"))).thenThrow(
                new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "终态结果暂时不可用"));
        when(jobs.streamContext(any(), eq("job-full-pages"))).thenAnswer(invocation -> mapper.createObjectNode()
                .put("jobId", "job-full-pages").put("status", "SUCCEEDED").put("terminal", true));
        when(jobs.events(any(), eq("job-full-pages"), anyLong(), anyInt())).thenAnswer(invocation -> {
            long after = invocation.getArgument(2);
            ObjectNode batch = mapper.createObjectNode().put("jobId", "job-full-pages")
                    .put("jobStatus", "SUCCEEDED").put("terminal", true);
            var events = batch.putArray("events");
            if (after < 3) {
                long sequence = after + 1;
                events.addObject().put("sequence", sequence)
                        .put("type", sequence == 3 ? "succeeded" : "attempt_started")
                        .put("progress", sequence == 3 ? 100 : sequence * 10)
                        .put("status", sequence == 3 ? "SUCCEEDED" : "RUNNING")
                        .put("terminal", sequence == 3);
                batch.put("lastSequence", sequence).put("nextAfter", sequence)
                        .put("pageSize", 1).put("hasMore", true);
            } else {
                batch.put("lastSequence", after).put("nextAfter", after)
                        .put("pageSize", 0).put("hasMore", false);
            }
            return batch;
        });

        List<String> ids = streamIds("job-full-pages", null);

        assertEquals(List.of("1", "2", "3"), ids);
    }

    @Test
    void terminalEmptyBatchClosesWithoutInventingEventsOrFailure() throws Exception {
        when(jobs.streamContext(any(), eq("job-empty"))).thenAnswer(invocation -> mapper.createObjectNode()
                .put("jobId", "job-empty").put("status", "FAILED").put("terminal", true));
        when(jobs.events(any(), eq("job-empty"), anyLong(), anyInt())).thenAnswer(invocation -> mapper.createObjectNode()
                .put("jobId", "job-empty").put("jobStatus", "FAILED").put("terminal", true)
                .put("lastSequence", 0).put("nextAfter", 0).put("pageSize", 0).put("hasMore", false)
                .set("events", mapper.createArrayNode()));

        List<String> lines = streamLines("job-empty", null);

        assertTrue(lines.stream().noneMatch(line -> line.startsWith("id:")));
        assertTrue(lines.stream().noneMatch(line -> line.equals("event:error")));
    }

    @Test
    void outOfOrderPagesFailClosedInsteadOfSkippingAhead() throws Exception {
        when(jobs.streamContext(any(), eq("job-ooo"))).thenAnswer(invocation -> mapper.createObjectNode()
                .put("jobId", "job-ooo").put("status", "RUNNING").put("terminal", false));
        when(jobs.events(any(), eq("job-ooo"), anyLong(), anyInt())).thenAnswer(invocation -> {
            ObjectNode batch = mapper.createObjectNode().put("jobId", "job-ooo")
                    .put("jobStatus", "RUNNING").put("terminal", false)
                    .put("lastSequence", 2).put("pageSize", 2).put("hasMore", false);
            var events = batch.putArray("events");
            events.addObject().put("sequence", 2).put("type", "attempt_started").put("progress", 10);
            events.addObject().put("sequence", 1).put("type", "job_queued").put("progress", 0);
            return batch;
        });

        List<String> lines = streamLines("job-ooo", null);

        assertTrue(lines.stream().noneMatch(line -> line.startsWith("id:")), "no out-of-order event may be delivered");
        assertTrue(lines.stream().anyMatch(line -> line.trim().equals("event:error")));
        assertTrue(lines.stream().anyMatch(line -> line.contains("EVENT_ORDER_INVALID")));
    }

    private List<String> streamIds(String jobId, String lastEventId) throws Exception {
        List<String> lines = streamLines(jobId, lastEventId);
        return lines.stream().filter(line -> line.startsWith("id:")).map(line -> line.substring(3).trim()).toList();
    }

    private List<String> streamLines(String jobId, String lastEventId) throws Exception {
        CookieManager cookies = new CookieManager();
        HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).connectTimeout(Duration.ofSeconds(3)).build();
        String base = "http://127.0.0.1:" + port;
        login(http, base);
        var request = HttpRequest.newBuilder(URI.create(base + "/api/quant/research/jobs/" + jobId + "/events"))
                .header("Accept", MediaType.TEXT_EVENT_STREAM_VALUE).timeout(Duration.ofSeconds(20)).GET();
        if (lastEventId != null) request.header("Last-Event-ID", lastEventId);
        HttpResponse<Stream<String>> streamed = http.send(request.build(), HttpResponse.BodyHandlers.ofLines());
        assertEquals(200, streamed.statusCode());
        List<String> lines = new ArrayList<>();
        streamed.body().forEach(lines::add);
        return lines;
    }

    private String login(HttpClient http, String base) throws Exception {
        HttpResponse<String> anonymous = http.send(HttpRequest.newBuilder(URI.create(base + "/api/auth/session")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, anonymous.statusCode());
        JsonNode session = mapper.readTree(anonymous.body());
        String csrf = session.path("csrfToken").asText();
        String body = mapper.writeValueAsString(Map.of("username", "admin", "password", "test-password-12345"));
        HttpResponse<String> login = http.send(HttpRequest.newBuilder(URI.create(base + "/api/auth/login"))
                .header("Content-Type", "application/json").header("X-CSRF-TOKEN", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, login.statusCode(), login.body());
        assertTrue(login.body().contains("\"username\":\"admin\""), login.body());
        return csrf;
    }
}
