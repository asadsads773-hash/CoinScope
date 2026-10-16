package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class CoinalyzePublicClientTest {
    @Test void boundedReaderPreservesUtf8WithoutInventingNumbers() throws Exception {
        byte[] bytes = "<h1>来源 · All coins</h1>".getBytes(StandardCharsets.UTF_8);
        assertEquals("<h1>来源 · All coins</h1>", CoinalyzePublicClient.readBounded(new ByteArrayInputStream(bytes)));
    }
    @Test void oversizedBodyIsRejectedBeforeItCanBeParsedOrCached() {
        byte[] bytes = new byte[CoinalyzePublicClient.MAX_BODY_BYTES + 1];
        assertThrows(IOException.class, () -> CoinalyzePublicClient.readBounded(new ByteArrayInputStream(bytes)));
    }

    @Test void configuredCollectorUsesFixedReadOnlyRouteAndValidatesUpstreamEnvelope() throws Exception {
        var request = new AtomicReference<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            request.set(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            byte[] body = envelope("coinalyze-liquidations", CoinalyzePublicClient.SOURCE_URL,
                    "<h1>Actual public totals</h1>", Instant.now()).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start();
        try {
            var client = new CoinalyzePublicClient("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            assertEquals("<h1>Actual public totals</h1>", client.getLiquidationsPage());
            assertEquals("GET /public-market-source/coinalyze-liquidations", request.get());
        } finally { server.stop(0); }
    }

    @Test void wrongSourceUrlNameStaleOrFutureTimeEmptyAndOversizedHtmlCannotBecomeFreshMetrics() throws Exception {
        var client = new CoinalyzePublicClient();
        Instant now = Instant.parse("2026-10-14T12:00:00Z");
        String valid = envelope("askthetape-elr", CoinalyzePublicClient.REFERENCE_URL, "<h1>BTC reference</h1>", now);
        assertEquals("<h1>BTC reference</h1>", client.collectorHtml(valid, "askthetape-elr", CoinalyzePublicClient.REFERENCE_URL, now));
        for (String invalid : new String[]{valid.replace("askthetape-elr", "coinalyze-liquidations"),
                valid.replace("https://askthetape.com", "https://example.com"),
                envelope("askthetape-elr", CoinalyzePublicClient.REFERENCE_URL, "x", now.minusSeconds(61)),
                envelope("askthetape-elr", CoinalyzePublicClient.REFERENCE_URL, "x", now.plusSeconds(6)),
                valid.replace(now.toString(), "invalid"), envelope("askthetape-elr", CoinalyzePublicClient.REFERENCE_URL, " ", now),
                envelope("askthetape-elr", CoinalyzePublicClient.REFERENCE_URL, "x".repeat(CoinalyzePublicClient.MAX_BODY_BYTES + 1), now),
                "{}", "[]", "null"}) {
            assertThrows(IOException.class, () -> client.collectorHtml(invalid, "askthetape-elr", CoinalyzePublicClient.REFERENCE_URL, now));
        }
    }

    @Test void failedOrRedirectedCollectorDoesNotFallBackToAChallengeOrInventValues() throws Exception {
        for (int status : new int[]{302, 403, 429, 502}) {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                exchange.getResponseHeaders().set("Location", "https://example.com/");
                exchange.sendResponseHeaders(status, -1);
                exchange.close();
            });
            server.start();
            try {
                var client = new CoinalyzePublicClient("http://127.0.0.1:" + server.getAddress().getPort());
                var error = assertThrows(IllegalStateException.class, client::getLiquidationsPage);
                assertFalse(error.getMessage().contains("example.com"));
            } finally { server.stop(0); }
        }
    }

    private static String envelope(String name, String url, String html, Instant time) throws IOException {
        return new ObjectMapper().writeValueAsString(Map.of("source", name, "sourceUrl", url, "html", html, "observedAt", time.toString()));
    }
}
