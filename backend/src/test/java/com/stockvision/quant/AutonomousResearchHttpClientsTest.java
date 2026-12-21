package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AutonomousResearchHttpClientsTest {
    private HttpServer server;
    private ObjectMapper mapper;
    private AutonomousResearchProperties properties;
    private AutonomousResearchHttpClients clients;
    private final AtomicReference<String> responseBody = new AtomicReference<>();
    private final AtomicReference<String> authorization = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        mapper = new ObjectMapper();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/validate", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.getRequestBody().readAllBytes();
            byte[] body = responseBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/context", exchange -> {
            byte[] body = responseBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        properties = new AutonomousResearchProperties();
        properties.setValidatorUrl(base + "/validate");
        properties.setValidatorToken("validator-token");
        properties.setContextUrl(base + "/context");
        properties.setContextToken("context-token");
        clients = new AutonomousResearchHttpClients(properties, mapper);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void acceptsPythonValidatorStatusShapeWithoutRequiringProviderSpecificFields() throws IOException {
        ObjectNode proposal = mapper.createObjectNode().put("schemaVersion", "v12.round3.proposal.v1")
                .put("proposalId", "prop-1");
        String hash = "a".repeat(64);
        ObjectNode result = mapper.createObjectNode();
        result.put("schemaVersion", "v12.ai-research.validation-result.v1");
        result.put("status", "accepted");
        result.put("proposalHash", hash);
        result.set("normalizedProposal", proposal);
        result.putObject("ruleCheck").put("status", "passed").put("proposalHash", hash);
        result.putObject("instructionCheck").put("status", "passed");
        result.putObject("permissions").put("orders", false).put("live", false)
                .put("aiOverride", false).put("riskChanges", false);
        result.putArray("allowedTaskTypes").add(23).add(24).add(25).add(26).add(27);
        result.putArray("issues");
        responseBody.set(mapper.writeValueAsString(result));

        var accepted = clients.validate(proposal);

        assertTrue(accepted.accepted());
        assertEquals(hash, accepted.proposalHash());
        assertEquals("prop-1", accepted.normalizedProposal().path("proposalId").asText());
        assertEquals("Bearer validator-token", authorization.get());
    }

    @Test
    void rejectsValidatorResponseThatAttemptsTradingPermissionAndKeepsContextRedacted() throws IOException {
        String hash = "b".repeat(64);
        ObjectNode result = mapper.createObjectNode();
        result.put("schemaVersion", "v12.ai-research.validation-result.v1");
        result.put("status", "accepted");
        result.put("proposalHash", hash);
        result.set("normalizedProposal", mapper.createObjectNode().put("schemaVersion", "v12.round3.proposal.v1"));
        result.putObject("ruleCheck").put("status", "passed");
        result.putObject("instructionCheck").put("status", "passed");
        result.putObject("permissions").put("orders", true).put("live", false)
                .put("aiOverride", false).put("riskChanges", false);
        result.putArray("allowedTaskTypes").add(23).add(24).add(25).add(26).add(27);
        result.putArray("issues");
        responseBody.set(mapper.writeValueAsString(result));
        assertThrows(AutonomousResearchPorts.PortProtocolException.class,
                () -> clients.validate(mapper.createObjectNode()));

        ObjectNode context = mapper.createObjectNode();
        context.put("schemaVersion", "v12.ai-research.context.v1");
        ObjectNode item = context.putArray("items").addObject();
        item.put("jobId", "job-1").put("taskType", 23).put("completedAt", "2026-12-18T00:00:00Z")
                .put("inputDigest", "c".repeat(64)).put("conclusion", "CANDIDATE")
                .put("summary", "脱敏摘要").put("apiKey", "must-not-leak");
        item.putObject("metrics").put("trades", 20);
        responseBody.set(mapper.writeValueAsString(context));

        var read = clients.read(8);

        assertFalse(read.context().toString().contains("must-not-leak"));
        assertFalse(read.context().toString().contains("apiKey"));
        assertEquals("job-1", read.context().path("items").get(0).path("jobId").asText());
        assertTrue(read.digest().matches("[0-9a-f]{64}"));
    }
}
