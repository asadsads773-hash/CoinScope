package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

public final class AiGatewayPythonIntegrationSmoke {
    private static final String TOKEN = "fixture-service-token";

    private AiGatewayPythonIntegrationSmoke() {
    }

    public static void main(String[] args) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        AtomicInteger providerCalls = new AtomicInteger();
        HttpServer provider = provider(mapper, providerCalls);
        provider.start();
        Path state = Files.createTempDirectory("coinscope-ai-30-");
        int workerPort = freePort();
        Process worker = startWorker(state, provider.getAddress().getPort(), workerPort);
        try {
            waitForHealth(workerPort, worker);
            String origin = "http://127.0.0.1:" + provider.getAddress().getPort();
            String baseUrl = origin + "/v1";
            var dataSource = new DriverManagerDataSource(
                    "jdbc:h2:mem:ai-python-" + UUID.randomUUID()
                            + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            new AiCallSchema(jdbc).initialize();
            AiGatewayProperties properties = new AiGatewayProperties();
            properties.setMonthlyBudgetUsd(new BigDecimal("20.00"));
            properties.setDailyBudgetUsd(new BigDecimal("15.00"));
            properties.setMaxCallCostUsd(new BigDecimal("10.00"));
            properties.setMaxCallerCostUsd(new BigDecimal("10.00"));
            properties.setTimeoutMs(15000);
            properties.setGatewayToken(TOKEN);
            AiCallLedger ledger = new AiCallLedger(jdbc, new DataSourceTransactionManager(dataSource),
                    properties, Clock.systemUTC());
            AiWorkerClient client = new AiWorkerClient(
                    "http://127.0.0.1:" + workerPort, TOKEN, properties.getTimeoutMs(), mapper);
            AiGatewayService gateway = new AiGatewayService(
                    client, ledger, new AiInputRedactor(mapper), properties, mapper, Clock.systemUTC());

            ObjectNode profile = mapper.createObjectNode();
            profile.put("action", "save");
            profile.putObject("profile").put("name", "Local Python smoke")
                    .put("format", "responses").put("baseUrl", baseUrl)
                    .put("model", "fixture-model").put("apiKey", "fixture-key")
                    .put("inputUsdPerMillion", 1000).put("outputUsdPerMillion", 2000);
            JsonNode saved = client.save(profile);
            String profileId = saved.path("savedId").asText();
            String revision = saved.path("profiles").get(0).path("revision").asText();

            JsonNode test = gateway.test(mapper.createObjectNode()
                    .put("id", profileId).put("prompt", "连接测试"), "operator", "int-test-idempotency");
            JsonNode analyze = gateway.analyze(mapper.createObjectNode()
                    .put("id", profileId).put("question", "分析快照")
                    .set("context", mapper.createObjectNode().set("modules",
                            mapper.createObjectNode().set("ticker", mapper.createObjectNode().put("last", 123)))),
                    "operator", "int-analyze-idempotency");
            JsonNode monthly = gateway.completeInternal(mapper.createObjectNode()
                    .put("id", profileId).put("action", "MONTHLY_REVIEW")
                    .put("profileRevision", revision)
                    .put("instructions", "仅总结月度报告").put("text", "{\"month\":\"2026-12\"}")
                    .put("maxTokens", 1500).put("idempotencyKey", "int-monthly-idempotency"), TOKEN);

            JsonNode afterChange = client.save(mapper.createObjectNode().put("action", "save")
                    .set("profile", mapper.createObjectNode().put("id", profileId)
                            .put("name", "Local Python smoke").put("format", "responses")
                            .put("baseUrl", baseUrl).put("model", "fixture-model-v2")));
            String newRevision = afterChange.path("profiles").get(0).path("revision").asText();
            AiGatewayException stale = expect(() -> gateway.completeInternal(mapper.createObjectNode()
                    .put("id", profileId).put("action", "MONTHLY_REVIEW")
                    .put("profileRevision", revision)
                    .put("instructions", "旧月报").put("text", "old report")
                    .put("maxTokens", 1500).put("idempotencyKey", "int-monthly-old-config"), TOKEN));

            String reconcileId = UUID.randomUUID().toString();
            AiCallLedger.ReserveCommand command = new AiCallLedger.ReserveCommand(
                    reconcileId, "int-reconcile-idempotency", "TEST", "operator", profileId,
                    "fixture-model-v2", "responses", "a".repeat(64), "[已脱敏]", 0, 32, 256,
                    null, false, new BigDecimal("0.01000000"),
                    new AiCallLedger.Pricing(new BigDecimal("1000"), new BigDecimal("2000")),
                    newRevision, "b".repeat(64));
            ledger.reserve(command);
            ledger.markDispatched(reconcileId);
            JsonNode reconciled = gateway.reconcile(reconcileId);

            assertThat("SUCCEEDED".equals(test.path("status").asText()), "TEST did not succeed");
            assertThat("SUCCEEDED".equals(analyze.path("status").asText()), "ANALYZE did not succeed");
            assertThat("SUCCEEDED".equals(monthly.path("status").asText()), "MONTHLY_REVIEW did not succeed");
            assertThat(providerCalls.get() == 3, "expected exactly three provider calls");
            assertThat(stale.status() == HttpStatus.BAD_REQUEST
                            && "AI_PROFILE_REVISION_MISMATCH".equals(stale.code()),
                    "stale monthly revision was not rejected");
            assertThat(providerCalls.get() == 3, "stale revision called the provider");
            assertThat("AI_OUTCOME_UNKNOWN".equals(
                            reconciled.path("requests").get(0).path("status").asText()),
                    "reconcile did not preserve unknown outcome");

            ObjectNode report = mapper.createObjectNode();
            report.put("javaPythonIntegration", true);
            report.put("testStatus", test.path("status").asText());
            report.put("analyzeStatus", analyze.path("status").asText());
            report.put("monthlyStatus", monthly.path("status").asText());
            report.put("providerCalls", providerCalls.get());
            report.put("staleRevisionCode", stale.code());
            report.put("reconcileStatus", reconciled.path("requests").get(0).path("status").asText());
            var requestIds = report.putArray("requestIds");
            requestIds.add(test.path("requestId").asText());
            requestIds.add(analyze.path("requestId").asText());
            requestIds.add(monthly.path("requestId").asText());
            System.out.println(mapper.writeValueAsString(report));
        } finally {
            provider.stop(0);
            worker.destroy();
            if (!worker.waitFor(5, TimeUnit.SECONDS)) worker.destroyForcibly();
            deleteTree(state);
        }
    }

    private static HttpServer provider(ObjectMapper mapper, AtomicInteger calls) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/responses", exchange -> {
            calls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            ObjectNode response = mapper.createObjectNode();
            response.put("id", "provider-" + calls.get()).put("model", "fixture-model");
            response.putObject("usage").put("input_tokens", 100).put("output_tokens", 50)
                    .put("total_tokens", 150);
            response.putArray("output").addObject().put("type", "message")
                    .putArray("content").addObject().put("type", "output_text").put("text", "safe python reply");
            byte[] body = mapper.writeValueAsBytes(response);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        return server;
    }

    private static Process startWorker(Path state, int providerPort, int workerPort) throws IOException {
        List<String> command = new ArrayList<>();
        command.add(System.getenv().getOrDefault("PYTHON", "py"));
        if ("py".equals(command.get(0))) {
            command.add("-3.12");
        }
        command.addAll(List.of("-B", "quant/btc_monthly_review.py", "--state", state.toString(),
                "--secrets", state.toString(), "--proxy", "", "--port", String.valueOf(workerPort)));
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.INHERIT);
        builder.environment().put("COINSCOPE_AI_GATEWAY_TOKEN", TOKEN);
        builder.environment().put("COINSCOPE_LLM_PRIVATE_ORIGINS",
                "http://127.0.0.1:" + providerPort);
        return builder.start();
    }

    private static void waitForHealth(int port, Process worker) throws Exception {
        URI uri = URI.create("http://127.0.0.1:" + port + "/health");
        var client = java.net.http.HttpClient.newHttpClient();
        for (int attempt = 0; attempt < 100; attempt++) {
            if (!worker.isAlive()) throw new IllegalStateException("Python worker exited early");
            try {
                var response = client.send(java.net.http.HttpRequest.newBuilder(uri).GET().build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) return;
            } catch (IOException ignored) {
                // Worker is still starting.
            }
            Thread.sleep(100);
        }
        throw new IllegalStateException("Python worker did not become healthy");
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static AiGatewayException expect(Runnable call) {
        try {
            call.run();
        } catch (AiGatewayException error) {
            return error;
        }
        throw new AssertionError("expected AiGatewayException");
    }

    private static void assertThat(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void deleteTree(Path root) {
        try (var paths = Files.walk(root)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // Best-effort cleanup for the temporary integration directory.
                }
            });
        } catch (IOException ignored) {
            // Best-effort cleanup for the temporary integration directory.
        }
    }
}
