package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class OKXEquitySnapshotTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void readsOnlyConfigurationBalanceAndPositionsForRawEquityAndMargin() throws Exception {
        OKXDemoGateway gateway = gateway(Map.of(
                "/api/v5/account/config",
                "[{\"posMode\":\"net_mode\",\"acctLv\":\"2\",\"perm\":\"read_only\",\"uid\":\"99887766\"}]",
                "/api/v5/account/balance?ccy=USDT",
                "[{\"totalEq\":\"23000\",\"details\":[{\"ccy\":\"USDT\",\"eq\":\"20100.25\",\"imr\":\"123.45\"}]}]",
                "/api/v5/account/positions?instType=SWAP",
                "[{\"instId\":\"BTC-USDT-SWAP\",\"posSide\":\"net\",\"mgnMode\":\"isolated\","
                        + "\"pos\":\"1\",\"imr\":\"100\",\"mmr\":\"20\",\"mgnRatio\":\"1.5\"}]"));

        JsonNode snapshot = gateway.equitySnapshot();
        assertTrue(snapshot.path("connected").asBoolean());
        assertEquals("99887766", snapshot.path("accountId").asText());
        assertEquals(0, new BigDecimal("20100.25").compareTo(snapshot.path("equityUsdt").decimalValue()));
        assertEquals(0, new BigDecimal("123.45").compareTo(snapshot.path("marginUsedUsdt").decimalValue()));
        assertEquals("OKX_BALANCE_USDT_IMR", snapshot.path("marginSource").asText());
        assertTrue(snapshot.path("valuationComplete").asBoolean());
        assertTrue(snapshot.path("marginComplete").asBoolean());
        assertEquals(1, snapshot.path("positions").size());
        assertEquals(0, new BigDecimal("100").compareTo(
                snapshot.path("positions").get(0).path("initialMarginUsdt").decimalValue()));
    }

    @Test
    void zeroBalanceIsValidButMissingInitialMarginIsNotInvented() throws Exception {
        OKXDemoGateway zero = gateway(Map.of(
                "/api/v5/account/config",
                "[{\"posMode\":\"net_mode\",\"acctLv\":\"2\",\"perm\":\"read_only\",\"uid\":\"99887766\"}]",
                "/api/v5/account/balance?ccy=USDT",
                "[{\"details\":[{\"ccy\":\"USDT\",\"eq\":\"0\",\"imr\":\"0\"}]}]",
                "/api/v5/account/positions?instType=SWAP", "[]"));
        JsonNode zeroSnapshot = zero.equitySnapshot();
        assertTrue(zeroSnapshot.path("equityUsdt").isNumber());
        assertEquals(0, zeroSnapshot.path("equityUsdt").decimalValue().signum());
        assertTrue(zeroSnapshot.path("marginUsedUsdt").isNumber());
        assertEquals(0, zeroSnapshot.path("marginUsedUsdt").decimalValue().signum());
        assertTrue(zeroSnapshot.path("marginComplete").asBoolean());

        server.stop(0);
        server = null;
        OKXDemoGateway missing = gateway(Map.of(
                "/api/v5/account/config",
                "[{\"posMode\":\"net_mode\",\"acctLv\":\"2\",\"perm\":\"read_only\",\"uid\":\"99887766\"}]",
                "/api/v5/account/balance?ccy=USDT",
                "[{\"details\":[{\"ccy\":\"USDT\",\"eq\":\"50\"}]}]",
                "/api/v5/account/positions?instType=SWAP", "[]"));
        JsonNode missingSnapshot = missing.equitySnapshot();
        assertTrue(missingSnapshot.path("valuationComplete").asBoolean());
        assertTrue(missingSnapshot.path("marginUsedUsdt").isNull());
        assertFalse(missingSnapshot.path("marginComplete").asBoolean());
    }

    private OKXDemoGateway gateway(Map<String, String> data) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().toString();
            String payload = data.containsKey(path)
                    ? "{\"code\":\"0\",\"data\":" + data.get(path) + "}"
                    : "{\"code\":\"50000\",\"data\":[]}";
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(data.containsKey(path) ? 200 : 500, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        HttpClient client = HttpClient.newBuilder().build();
        return new OKXDemoGateway(mapper, client, baseUrl, "key", "secret", "pass",
                Clock.fixed(Instant.parse("2026-12-18T00:00:00Z"), ZoneOffset.UTC), true);
    }
}
