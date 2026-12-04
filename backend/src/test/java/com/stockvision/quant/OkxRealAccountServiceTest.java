package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class OkxRealAccountServiceTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-24T12:00:00Z"), ZoneOffset.UTC);

    @Test void onlySignsProductionGetsAndProjectsAccountData() throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            var headers = exchange.getRequestHeaders();
            assertEquals("GET", exchange.getRequestMethod());
            assertNull(headers.getFirst("x-simulated-trading"));
            assertEquals("test-api-key", headers.getFirst("OK-ACCESS-KEY"));
            assertEquals("test-passphrase", headers.getFirst("OK-ACCESS-PASSPHRASE"));
            assertEquals("2026-11-24T12:00:00.000Z", headers.getFirst("OK-ACCESS-TIMESTAMP"));
            assertNotNull(headers.getFirst("OK-ACCESS-SIGN"));
            String rows = switch (exchange.getRequestURI().toString()) {
                case "/api/v5/account/config" -> "[{\"posMode\":\"long_short_mode\",\"uid\":\"hidden\",\"perm\":\"read_only\"}]";
                case "/api/v5/account/balance?ccy=USDT" -> "[{\"totalEq\":\"300.12\",\"details\":[{\"ccy\":\"USDT\",\"eq\":\"285\",\"availEq\":\"\",\"availBal\":\"250\",\"upl\":\"1.25\"}]}]";
                case "/api/v5/account/positions?instType=SWAP" -> "[{\"instId\":\"BTC-USDT-SWAP\",\"pos\":\"2\",\"posSide\":\"short\",\"mgnMode\":\"isolated\",\"lever\":\"3\"},{\"pos\":\"0\"}]";
                case "/api/v5/trade/orders-pending?instType=SWAP&limit=100" -> "[{\"ordId\":\"hidden\"}]";
                default -> throw new AssertionError("unexpected account request");
            };
            byte[] bytes = ("{\"code\":\"0\",\"data\":" + rows + "}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var stream = exchange.getResponseBody()) { stream.write(bytes); }
        });
        server.start();
        try {
            var mapper = new ObjectMapper().findAndRegisterModules();
            var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var service = new OkxRealAccountService(mapper, HttpClient.newHttpClient(), origin,
                    new OkxRestAuthentication("test-api-key", "test-secret", "test-passphrase"), CLOCK);
            var result = service.snapshot();
            assertTrue(result.connected());
            assertEquals("REAL", result.environment());
            assertEquals("300.12", result.account().totalEquityUsd().toPlainString());
            assertEquals("250", result.account().availableUsdt().toPlainString());
            assertEquals("SHORT", result.positions().getFirst().direction());
            assertEquals(1, result.positions().size());
            assertEquals(1, result.openOrders());
            String serialized = mapper.writeValueAsString(result);
            assertFalse(serialized.contains("hidden"));
            assertFalse(serialized.contains("test-"));
            assertEquals(result, service.snapshot());
            assertEquals(4, requests.get());
        } finally {
            server.stop(0);
        }
    }
}
