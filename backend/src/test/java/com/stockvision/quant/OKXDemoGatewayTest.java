package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class OKXDemoGatewayTest {
    private static final String UUID = "12345678-1234-4567-89ab-123456789abc";
    private static final String CLID = "123456781234456789ab123456789abc";
    private static final String INST = "BTC-USDT-SWAP";
    private static final String LOOKUP = "/api/v5/trade/order?instId=" + INST + "&clOrdId=" + CLID;
    private static final String SPEC = "/api/v5/public/instruments?instType=SWAP&instId=" + INST;
    private static final String SECRET = "test-server-only-secret";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-10T10:20:30.456Z"), ZoneOffset.UTC);
    private final ObjectMapper mapper = new ObjectMapper();
    private final Deque<Reply> replies = new ArrayDeque<>();
    private final List<Request> requests = new ArrayList<>();
    private HttpServer server;
    private String baseUrl;
    private OKXDemoGateway gateway;
    private volatile String unexpected;

    @BeforeEach void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String path = exchange.getRequestURI().toString();
            Map<String, List<String>> headers = Map.copyOf(exchange.getRequestHeaders());
            requests.add(new Request(exchange.getRequestMethod(), path, body, headers));
            Reply reply = replies.pollFirst();
            if (reply == null || !reply.method().equals(exchange.getRequestMethod()) || !reply.path().equals(path)) {
                unexpected = exchange.getRequestMethod() + " " + path;
                reply = new Reply(exchange.getRequestMethod(), path, 500, "{\"code\":\"50000\",\"data\":[]}", null);
            }
            if (reply.location() != null) exchange.getResponseHeaders().set("Location", reply.location());
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            byte[] data = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(reply.status(), data.length);
            exchange.getResponseBody().write(data);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        gateway = gateway("test-api-key", SECRET, "test-passphrase");
    }

    @AfterEach void cleanup() {
        server.stop(0);
        assertNull(unexpected, "Unexpected mock HTTP request");
        assertTrue(replies.isEmpty(), "Expected HTTP requests were not made");
    }

    @Test void absentCredentialsReturnUnknownAccountWithoutAnyHttp() {
        gateway = gateway("", "", "");
        JsonNode state = gateway.state();
        assertFalse(state.path("connection").path("configured").asBoolean());
        assertFalse(state.path("connection").path("connected").asBoolean());
        assertTrue(state.path("account").path("balance").isNull());
        assertTrue(state.path("account").path("initialBalance").isNull());
        assertEquals(503, error(() -> gateway.place(intent())).getStatusCode().value());
        assertEquals(0, requests.size());
    }

    @Test void productionConstructorRejectsNonOfficialEndpointsAndUserinfo() {
        for (String value : List.of("http://www.okx.com", "https://okx.evil.test", baseUrl,
                "https://www.okx.com@evil.test", "https://www.okx.com/api/v5", "https://www.okx.com?token=x"))
            assertThrows(IllegalArgumentException.class, () -> new OKXDemoGateway(mapper, value, "key", "secret", "pass"));
        assertTrue(new OKXDemoGateway(mapper, "https://openapi.okx.com", "key", "secret", "pass").configured());
    }

    @Test void signedGetIncludesExactQueryAndImmutableDemoHeader() throws Exception {
        reply("GET", LOOKUP, success(order("filled", "1", "100.5")));
        JsonNode result = gateway.order(INST, UUID);
        Request request = requests.getFirst();
        assertEquals("1", request.header("x-simulated-trading"));
        assertEquals("test-api-key", request.header("OK-ACCESS-KEY"));
        assertEquals("test-passphrase", request.header("OK-ACCESS-PASSPHRASE"));
        assertEquals("2026-10-10T10:20:30.456Z", request.header("OK-ACCESS-TIMESTAMP"));
        assertEquals(sign(request), request.header("OK-ACCESS-SIGN"));
        assertEquals(UUID, result.path("clientOrderId").asText());
        assertEquals("ALLTRADED", result.path("status").asText());
        assertEquals("100.5", result.path("averageFillPrice").asText());
    }

    @Test void placementSignsExactBodyAndConfirmsActualFillWithSeparateQuery() throws Exception {
        missing(); spec(); config("net_mode", "2");
        reply("POST", "/api/v5/trade/order", success("{\"ordId\":\"9988\",\"clOrdId\":\"" + CLID + "\",\"sCode\":\"0\"}"));
        reply("GET", LOOKUP, success(order("filled", "1", "100.5")));
        JsonNode result = gateway.place(intent());
        assertEquals("ALLTRADED", result.path("status").asText());
        Request post = requests.get(3);
        JsonNode body = mapper.readTree(post.body());
        assertEquals("cross", body.path("tdMode").asText());
        assertEquals("net", body.path("posSide").asText());
        assertEquals("buy", body.path("side").asText());
        assertEquals("market", body.path("ordType").asText());
        assertEquals("1", body.path("sz").asText());
        assertEquals(CLID, body.path("clOrdId").asText());
        assertFalse(body.path("reduceOnly").asBoolean());
        assertFalse(body.has("px"));
        assertEquals(Long.toString(CLOCK.millis() + 5000), post.header("expTime"));
        assertEquals(sign(post), post.header("OK-ACCESS-SIGN"));
        for (Request request : requests) assertEquals("1", request.header("x-simulated-trading"));
        assertNull(requests.get(1).header("OK-ACCESS-KEY"), "Public metadata must not receive credentials");
    }

    @Test void closePlacementUsesActualContractQuantityAndReduceOnly() throws Exception {
        missing(); spec(); config("net_mode", "2");
        reply("POST", "/api/v5/trade/order", success("{\"ordId\":\"9988\",\"sCode\":\"0\"}"));
        reply("GET", LOOKUP, success(order("live", "0", "").replace("\"buy\"", "\"sell\"").replace("\"market\"", "\"limit\"")
                .replace("\"px\":\"\"", "\"px\":\"100.2\"").replace("\"false\"", "\"true\"")));
        ObjectNode request = intent().put("direction", "SHORT").put("offset", "CLOSE").put("type", "LIMIT").put("price", new java.math.BigDecimal("100.2"));
        JsonNode result = gateway.place(request);
        JsonNode body = mapper.readTree(requests.get(3).body());
        assertEquals("sell", body.path("side").asText());
        assertTrue(body.path("reduceOnly").asBoolean());
        assertEquals("100.2", body.path("px").asText());
        assertEquals("1", body.path("sz").asText(), "ctVal is not a contract-quantity multiplier");
        assertEquals("NOTTRADED", result.path("status").asText());
    }

    @Test void committedClientIdRetryReturnsExistingOrderWithoutPosting() {
        reply("GET", LOOKUP, success(order("filled", "1", "100.5")));
        assertEquals("9988", gateway.place(intent()).path("orderId").asText());
        assertEquals(1, requests.size());
    }

    @Test void reusedClientIdWithDifferentIntentIsConflict() {
        reply("GET", LOOKUP, success(order("live", "0", "")));
        assertEquals(409, error(() -> gateway.place(intent().put("volume", 2))).getStatusCode().value());
        assertEquals(1, requests.size());
    }

    @Test void uncertainLookupDoesNotPostAnotherOrder() {
        reply("GET", LOOKUP, "{\"code\":\"50001\",\"data\":[],\"msg\":\"private-secret\"}");
        assertEquals(502, error(() -> gateway.place(intent())).getStatusCode().value());
        assertEquals(1, requests.size());
    }

    @Test void offLotQuantityIsRejectedBeforePost() {
        missing(); spec();
        assertEquals(400, error(() -> gateway.place(intent().put("volume", new java.math.BigDecimal("0.15")))).getStatusCode().value());
        assertEquals(2, requests.size());
    }

    @Test void offTickLimitPriceIsRejectedBeforePost() {
        missing(); spec();
        assertEquals(400, error(() -> gateway.place(intent().put("type", "LIMIT").put("price", new java.math.BigDecimal("100.15")))).getStatusCode().value());
        assertEquals(2, requests.size());
    }

    @Test void longShortAccountModeIsRejectedWithoutMutatingConfiguration() {
        missing(); spec(); config("long_short_mode", "2");
        assertEquals(409, error(() -> gateway.place(intent())).getStatusCode().value());
        assertEquals(3, requests.size());
    }

    @Test void spotOnlyAccountModeIsRejectedBeforeSwapOrder() {
        missing(); spec(); config("net_mode", "1");
        var failure = error(() -> gateway.place(intent()));
        assertEquals(409, failure.getStatusCode().value());
        assertTrue(failure.getReason().contains("网页"));
    }

    @Test void itemRejectionOverridesTopLevelBatchFailureWithoutLeakingMessage() {
        missing(); spec(); config("net_mode", "2");
        reply("POST", "/api/v5/trade/order", "{\"code\":\"1\",\"msg\":\"" + SECRET + "\",\"data\":[{\"sCode\":\"51008\",\"sMsg\":\"" + SECRET + "\"}]}");
        var failure = error(() -> gateway.place(intent()));
        assertEquals(502, failure.getStatusCode().value());
        assertTrue(failure.getReason().contains("51008"));
        assertFalse(failure.getReason().contains(SECRET));
    }

    @Test void authenticationErrorIsSafeChinese503() {
        reply("GET", LOOKUP, "{\"code\":\"50101\",\"msg\":\"test-api-key " + SECRET + "\",\"data\":[]}");
        var failure = error(() -> gateway.order(INST, UUID));
        assertEquals(503, failure.getStatusCode().value());
        assertTrue(failure.getReason().contains("模拟盘认证失败"));
        assertFalse(failure.getReason().contains(SECRET));
        assertFalse(failure.getReason().contains("test-api-key"));
    }

    @Test void terminalCancellationIsIdempotentAndDoesNotSendCancelPost() {
        reply("GET", LOOKUP, success(order("canceled", "0.3", "100.5")));
        JsonNode result = gateway.cancel(INST, UUID);
        assertEquals("CANCELLED", result.path("status").asText());
        assertEquals("0.3", result.path("traded").asText());
        assertEquals(1, requests.size());
    }

    @Test void cancelFillRaceReturnsActualFilledState() {
        reply("GET", LOOKUP, success(order("live", "0", "")));
        reply("POST", "/api/v5/trade/cancel-order", "{\"code\":\"1\",\"data\":[{\"sCode\":\"51400\"}]}");
        reply("GET", LOOKUP, success(order("filled", "1", "100.5")));
        assertEquals("ALLTRADED", gateway.cancel(INST, UUID).path("status").asText());
        assertEquals(3, requests.size());
    }

    @Test void acceptedCancellationIsQueriedInsteadOfInventedTerminalState() {
        reply("GET", LOOKUP, success(order("partially_filled", "0.3", "100.5")));
        reply("POST", "/api/v5/trade/cancel-order", success("{\"ordId\":\"9988\",\"sCode\":\"0\"}"));
        reply("GET", LOOKUP, success(order("partially_filled", "0.3", "100.5")));
        assertEquals("PARTTRADED", gateway.cancel(INST, UUID).path("status").asText());
    }

    @Test void exchangeStateUsesActualUsdtBalancesSignedPositionsAndFillFees() {
        config("net_mode", "2");
        reply("GET", "/api/v5/account/balance?ccy=USDT", success("{\"totalEq\":\"23000\",\"details\":[{\"ccy\":\"USDT\",\"cashBal\":\"20000.01\",\"availEq\":\"19000\",\"eq\":\"20100\",\"frozenBal\":\"50\",\"upl\":\"99.99\"}]}"));
        reply("GET", "/api/v5/account/positions?instType=SWAP", success("{\"instId\":\"BTC-USDT-SWAP\",\"posSide\":\"net\",\"pos\":\"-2\",\"availPos\":\"2\",\"avgPx\":\"100\",\"markPx\":\"99\",\"upl\":\"0.02\",\"uTime\":\"1791627630456\"}"));
        reply("GET", "/api/v5/trade/orders-pending?instType=SWAP&limit=100", success(order("partially_filled", "0.3", "100.5")));
        reply("GET", "/api/v5/trade/orders-history?instType=SWAP&limit=100", "{\"code\":\"0\",\"data\":[]}");
        reply("GET", "/api/v5/trade/fills?instType=SWAP&limit=100", success("{\"tradeId\":\"22\",\"ordId\":\"9988\",\"clOrdId\":\"" + CLID + "\",\"instId\":\"BTC-USDT-SWAP\",\"side\":\"sell\",\"fillPx\":\"100.5\",\"fillSz\":\"0.3\",\"fee\":\"-0.002\",\"feeCcy\":\"USDT\",\"fillTime\":\"1791627630456\"}"));
        JsonNode state = gateway.state();
        assertEquals("20100", state.path("account").path("equity").asText());
        assertEquals("23000", state.path("account").path("totalEquityUsd").asText());
        assertTrue(state.path("account").path("initialBalance").isNull());
        assertTrue(state.path("account").path("fees").isNull());
        assertEquals(-2, state.path("positions").get(0).path("volume").asInt());
        assertEquals("PARTTRADED", state.path("orders").get(0).path("status").asText());
        assertEquals("-0.002", state.path("trades").get(0).path("fee").asText());
        assertEquals(UUID, state.path("trades").get(0).path("clientOrderId").asText());
        assertTrue(state.path("connection").path("connected").asBoolean());
        assertEquals("2", state.path("connection").path("acctLv").asText());
        assertFalse(state.toString().contains(SECRET));
        assertFalse(state.toString().contains("test-api-key"));
    }

    @Test void publicTickerWorksWithoutKeysAndPreservesExchangeBidAsk() {
        gateway = gateway("", "", "");
        reply("GET", "/api/v5/market/ticker?instId=" + INST, success("{\"instId\":\"BTC-USDT-SWAP\",\"last\":\"100.2\",\"bidPx\":\"100.1\",\"askPx\":\"100.3\",\"ts\":\"1791627630456\"}"));
        JsonNode ticker = gateway.ticker(INST);
        assertEquals("100.1", ticker.path("bidPrice").asText());
        assertEquals("100.3", ticker.path("askPrice").asText());
        assertEquals(Instant.ofEpochMilli(1791627630456L).toString(), ticker.path("datetime").asText());
        assertNull(requests.getFirst().header("OK-ACCESS-KEY"));
        assertEquals("1", requests.getFirst().header("x-simulated-trading"));
    }

    @Test void publicInstrumentMetadataIsCachedAndReturnsExactDecimalValues() {
        gateway = gateway("", "", ""); spec();
        JsonNode first = gateway.instrument(INST);
        ((ObjectNode) first).put("tickSz", 123);
        JsonNode second = gateway.instrument(INST);
        assertEquals("0.1", second.path("tickSz").asText());
        assertEquals("0.01", second.path("ctVal").asText());
        assertEquals("BTC", second.path("ctValCcy").asText());
        assertEquals(1, requests.size());
    }

    @Test void arbitraryWatchlistSwapIsCheckedAgainstItsRealPublicMetadata() {
        gateway = gateway("", "", "");
        String symbol = "QQQ-USDT-SWAP";
        reply("GET", "/api/v5/public/instruments?instType=SWAP&instId=" + symbol,
                success("{\"instId\":\"QQQ-USDT-SWAP\",\"instType\":\"SWAP\",\"tickSz\":\"0.01\",\"lotSz\":\"1\",\"minSz\":\"1\",\"ctVal\":\"0.01\",\"ctValCcy\":\"QQQ\",\"settleCcy\":\"USDT\",\"ctType\":\"linear\",\"state\":\"live\"}"));
        assertEquals(symbol, gateway.instrument(symbol).path("instId").asText());
        assertNull(requests.getFirst().header("OK-ACCESS-KEY"));
    }

    @Test void syntacticallyValidIdCannotUseAnotherProductsSpecificationOrInverseSettlement() {
        for (String source : List.of(
                "{\"instId\":\"BTC-USDT-SWAP\",\"instType\":\"SWAP\"}",
                "{\"instId\":\"QQQ-USDT-SWAP\",\"instType\":\"SWAP\",\"tickSz\":\"0.01\",\"lotSz\":\"1\",\"minSz\":\"1\",\"ctVal\":\"0.01\",\"ctValCcy\":\"QQQ\",\"settleCcy\":\"USD\",\"ctType\":\"inverse\",\"state\":\"live\"}")) {
            reply("GET", "/api/v5/public/instruments?instType=SWAP&instId=QQQ-USDT-SWAP", success(source));
            assertThrows(ResponseStatusException.class, () -> gateway.instrument("QQQ-USDT-SWAP"));
        }
    }

    @Test void missingZeroAndInvertedBidAskAreRejectedWithoutSyntheticQuotes() {
        for (String fields : List.of("\"bidPx\":\"100\",\"askPx\":\"\"", "\"bidPx\":\"0\",\"askPx\":\"101\"",
                "\"bidPx\":\"102\",\"askPx\":\"101\"")) {
            reply("GET", "/api/v5/market/ticker?instId=" + INST,
                    success("{\"instId\":\"BTC-USDT-SWAP\",\"last\":\"100.2\",\"ts\":\"1791627630456\"," + fields + "}"));
            var failure = error(() -> gateway.ticker(INST));
            assertEquals(502, failure.getStatusCode().value());
            assertTrue(failure.getReason().contains("买一卖一"));
        }
        assertEquals(3, requests.size());
    }

    @Test void redirectsNeverForwardAuthenticatedRequests() {
        replies.add(new Reply("GET", LOOKUP, 302, "{}", baseUrl + "/leak"));
        assertEquals(502, error(() -> gateway.order(INST, UUID)).getStatusCode().value());
        assertEquals(1, requests.size());
    }

    @Test void malformedSuccessAndWrongInstrumentAreRejected() {
        reply("GET", "/api/v5/market/ticker?instId=" + INST, success("{\"instId\":\"ETH-USDT-SWAP\",\"last\":\"100\",\"ts\":\"1791627630456\"}"));
        assertEquals(502, error(() -> gateway.ticker(INST)).getStatusCode().value());
        reply("GET", LOOKUP, "not-json " + SECRET);
        var failure = error(() -> gateway.order(INST, UUID));
        assertEquals(502, failure.getStatusCode().value());
        assertFalse(failure.getReason().contains(SECRET));
    }

    private OKXDemoGateway gateway(String key, String secret, String passphrase) {
        return new OKXDemoGateway(mapper, HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
                baseUrl, key, secret, passphrase, CLOCK, true);
    }
    private ObjectNode intent() {
        return mapper.createObjectNode().put("clientOrderId", UUID).put("instId", INST)
                .put("direction", "LONG").put("offset", "OPEN").put("type", "MARKET").put("volume", 1);
    }
    private void reply(String method, String path, String body) { replies.add(new Reply(method, path, 200, body, null)); }
    private void missing() { reply("GET", LOOKUP, "{\"code\":\"51603\",\"data\":[]}"); }
    private void spec() { reply("GET", SPEC, success("{\"instId\":\"BTC-USDT-SWAP\",\"instType\":\"SWAP\",\"tickSz\":\"0.1\",\"lotSz\":\"0.1\",\"minSz\":\"0.1\",\"ctVal\":\"0.01\",\"ctValCcy\":\"BTC\",\"settleCcy\":\"USDT\",\"ctType\":\"linear\",\"state\":\"live\"}")); }
    private void config(String mode, String level) { reply("GET", "/api/v5/account/config", success("{\"posMode\":\"" + mode + "\",\"acctLv\":\"" + level + "\"}")); }
    private String success(String data) { return "{\"code\":\"0\",\"data\":[" + data + "]}"; }
    private String order(String state, String traded, String average) {
        return "{\"ordId\":\"9988\",\"clOrdId\":\"" + CLID + "\",\"instId\":\"" + INST
                + "\",\"side\":\"buy\",\"ordType\":\"market\",\"px\":\"\",\"sz\":\"1\",\"accFillSz\":\"" + traded
                + "\",\"avgPx\":\"" + average + "\",\"state\":\"" + state
                + "\",\"reduceOnly\":\"false\",\"cTime\":\"1791627630000\",\"uTime\":\"1791627630456\"}";
    }
    private String sign(Request request) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String text = request.header("OK-ACCESS-TIMESTAMP") + request.method() + request.path() + request.body();
        return Base64.getEncoder().encodeToString(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
    }
    private ResponseStatusException error(org.junit.jupiter.api.function.Executable work) { return assertThrows(ResponseStatusException.class, work); }
    private record Reply(String method, String path, int status, String body, String location) { }
    private record Request(String method, String path, String body, Map<String, List<String>> headers) {
        String header(String key) {
            return headers.entrySet().stream().filter(item -> item.getKey().equalsIgnoreCase(key))
                    .map(item -> item.getValue().getFirst()).findFirst().orElse(null);
        }
    }
}
