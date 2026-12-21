package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.server.ResponseStatusException;

class OKXDemoGatewayTest {
    private static final String UUID = "12345678-1234-4567-89ab-123456789abc";
    private static final String CLID = "123456781234456789ab123456789abc";
    private static final String INST = "BTC-USDT-SWAP";
    private static final String LOOKUP = "/api/v5/trade/order?instId=" + INST + "&clOrdId=" + CLID;
    private static final String SPEC = "/api/v5/public/instruments?instType=SWAP&instId=" + INST;
    private static final String PENDING = "/api/v5/trade/orders-pending?instType=SWAP&instId=" + INST + "&limit=100";
    private static final String SECRET = "test-server-only-secret";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-10T10:20:30.456Z"), ZoneOffset.UTC);
    private final ObjectMapper mapper = new ObjectMapper();
    private final Deque<Reply> replies = new ArrayDeque<>();
    private final List<Request> requests = new ArrayList<>();
    private HttpServer server;
    private String baseUrl;
    private OKXDemoGateway gateway;
    private volatile String unexpected;
    private volatile boolean parallelSnapshot;

    @BeforeEach void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String path = exchange.getRequestURI().toString();
            Map<String, List<String>> headers = Map.copyOf(exchange.getRequestHeaders());
            requests.add(new Request(exchange.getRequestMethod(), path, body, headers));
            Reply reply = parallelSnapshot ? replies.stream().filter(r -> r.path().equals(path)).findFirst().orElse(null)
                    : replies.pollFirst();
            if (parallelSnapshot && reply != null) replies.remove(reply);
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

    @Test void credentialCheckReportsPermissionsAndOnlyAKeyHint() {
        reply("GET", "/api/v5/account/config", success(
                "{\"posMode\":\"net_mode\",\"acctLv\":\"2\",\"perm\":\"trade,read_only\",\"uid\":\"99887766\"}"));
        var checked = gateway.verifyCredentials(new OkxRestAuthentication("fixture-key-9876", SECRET, "pass"));
        assertTrue(checked.readable());
        assertEquals(List.of("read_only", "trade"), checked.permissions());
        assertTrue(checked.tradePermission());
        assertEquals("net_mode", checked.positionMode());
        assertEquals("2", checked.accountLevel());
        assertEquals("****9876", checked.accountHint());
        assertEquals(CLOCK.instant(), checked.checkedAt());
        assertFalse(checked.toString().contains("fixture-key-9876"));
        assertFalse(checked.toString().contains(SECRET));
    }

    @Test void productionConstructorRejectsNonOfficialEndpointsAndUserinfo() {
        for (String value : List.of("http://www.okx.com", "https://okx.evil.test", baseUrl,
                "https://www.okx.com@evil.test", "https://www.okx.com/api/v5", "https://www.okx.com?token=x"))
            assertThrows(IllegalArgumentException.class, () -> new OKXDemoGateway(mapper, value, "key", "secret", "pass"));
        assertTrue(new OKXDemoGateway(mapper, "https://openapi.okx.com", "key", "secret", "pass").configured());
    }

    @Test void demoProxyRequiresExplicitValidCredentialFreeHttpAddress() {
        for (String value : List.of("https://localhost:7890", "socks5://localhost:7890", "http://localhost",
                "http://localhost:0", "http://localhost:65536", "http://user:private-password@localhost:7890",
                "http://localhost:7890/", "http://localhost:7890?secret=value", "http://localhost:7890#private")) {
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> new OKXDemoGateway(mapper, "https://openapi.okx.com", "key", "secret", "pass", "", value));
            assertTrue(failure.getMessage().contains("OKX_DEMO_HTTP_PROXY"));
            assertFalse(failure.getMessage().contains("private-password"));
            assertFalse(failure.getMessage().contains("secret=value"));
        }
        for (String value : new String[]{null, "", "  "}) {
            try (HttpClient direct = OKXDemoGateway.demoHttpClient(value)) {
                assertEquals(List.of(Proxy.NO_PROXY), direct.proxy().orElseThrow().select(URI.create("https://openapi.okx.com")));
                assertEquals(HttpClient.Redirect.NEVER, direct.followRedirects());
            }
        }
    }

    @Test void actualHttpProxiesKeepSignedDemoAndPublicRequestsOnSeparateRoutes() throws Exception {
        try (var publicProxy = tickerProxy();
             var demoProxy = new HttpProxyFixture(200, success(order("filled", "1", "100.5")), null);
             var privateClient = OKXDemoGateway.demoHttpClient(demoProxy.url());
             var publicClient = OKXDemoGateway.publicHttpClient(publicProxy.url())) {
            gateway = new OKXDemoGateway(mapper, privateClient, publicClient, baseUrl,
                    "test-api-key", SECRET, "test-passphrase", CLOCK, true);

            assertEquals("9988", gateway.order(INST, UUID).path("orderId").asText());
            assertEquals("100.2", gateway.ticker(INST).path("last").asText());
            assertTrue(requests.isEmpty(), "Neither route may silently bypass its selected proxy");
            assertEquals(1, demoProxy.received.size());
            assertEquals(1, publicProxy.received.size());
            Request signed = demoProxy.received.getFirst();
            assertEquals(baseUrl + LOOKUP, signed.path(), "Proxy receives the actual absolute HTTP target");
            assertEquals("1", signed.header("x-simulated-trading"));
            assertEquals("test-api-key", signed.header("OK-ACCESS-KEY"));
            assertEquals("test-passphrase", signed.header("OK-ACCESS-PASSPHRASE"));
            assertEquals(sign(new Request(signed.method(), LOOKUP, signed.body(), signed.headers())), signed.header("OK-ACCESS-SIGN"));
            assertNoAuthentication(publicProxy.received.getFirst());
        }
    }

    @Test void blankDemoProxyNeverSendsPrivateRequestsToConfiguredPublicProxy() throws Exception {
        try (var publicProxy = tickerProxy();
             var privateClient = OKXDemoGateway.demoHttpClient("");
             var publicClient = OKXDemoGateway.publicHttpClient(publicProxy.url())) {
            gateway = new OKXDemoGateway(mapper, privateClient, publicClient, baseUrl,
                    "test-api-key", SECRET, "test-passphrase", CLOCK, true);
            reply("GET", LOOKUP, success(order("filled", "1", "100.5")));
            gateway.order(INST, UUID);
            assertEquals(1, requests.size());
            assertEquals("test-api-key", requests.getFirst().header("OK-ACCESS-KEY"));
            assertTrue(publicProxy.received.isEmpty(), "Public-only proxy must never inherit a private request");
            gateway.ticker(INST);
            assertEquals(1, publicProxy.received.size());
            assertNoAuthentication(publicProxy.received.getFirst());
        }
    }

    @Test void redirectFromDemoProxyDoesNotForwardCredentialsOrFallBackToPublicRoute() throws Exception {
        try (var publicProxy = tickerProxy();
             var demoProxy = new HttpProxyFixture(302, "{}", baseUrl + "/leak");
             var privateClient = OKXDemoGateway.demoHttpClient(demoProxy.url());
             var publicClient = OKXDemoGateway.publicHttpClient(publicProxy.url())) {
            gateway = new OKXDemoGateway(mapper, privateClient, publicClient, baseUrl,
                    "test-api-key", SECRET, "test-passphrase", CLOCK, true);
            assertEquals(502, error(() -> gateway.order(INST, UUID)).getStatusCode().value());
            assertEquals(1, demoProxy.received.size());
            assertTrue(publicProxy.received.isEmpty());
            assertTrue(requests.isEmpty(), "Redirect must not reach its new origin");
        }
    }

    @Test void realHttpsProxyConnectContainsOnlyTargetAndNoOkxCredentials() throws Exception {
        try (ServerSocket listener = new ServerSocket()) {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            listener.setSoTimeout(5000);
            CompletableFuture<Request> captured = new CompletableFuture<>();
            Thread worker = Thread.ofPlatform().daemon().start(() -> {
                try (var socket = listener.accept()) {
                    socket.setSoTimeout(5000);
                    var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    String[] start = reader.readLine().split(" ", 3);
                    Map<String, List<String>> headers = new LinkedHashMap<>();
                    for (String line; (line = reader.readLine()) != null && !line.isEmpty();) {
                        int colon = line.indexOf(':');
                        headers.put(line.substring(0, colon), List.of(line.substring(colon + 1).trim()));
                    }
                    captured.complete(new Request(start[0], start[1], "", headers));
                    socket.getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().flush();
                } catch (Exception exception) { captured.completeExceptionally(exception); }
            });
            gateway = new OKXDemoGateway(mapper, "https://openapi.okx.com", "test-api-key", SECRET,
                    "test-passphrase", "", "http://127.0.0.1:" + listener.getLocalPort());
            assertEquals(503, error(() -> gateway.order(INST, UUID)).getStatusCode().value());
            Request connect = captured.get(5, TimeUnit.SECONDS);
            assertEquals("CONNECT", connect.method());
            assertEquals("openapi.okx.com:443", connect.path());
            assertNoAuthentication(connect);
            assertNull(connect.header("Proxy-Authorization"));
            worker.join(1000);
        }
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
    @Test void incomeBillsUseSignedReadOnlyBoundedQuery() {
        reply("GET","/api/v5/account/bills?instType=SWAP&ctType=linear&ccy=USDT&begin=100&end=200&limit=100&after=123",success(""));
        assertTrue(gateway.incomeBills(100,200,"123").isArray());
        assertEquals("test-api-key",requests.getFirst().header("OK-ACCESS-KEY"));
        assertEquals("1",requests.getFirst().header("x-simulated-trading"));
        assertEquals(400,error(()->gateway.incomeBills(100,200,"x&secret=bad")).getStatusCode().value());
    }

    @Test void transferBillsUseSignedAccountScopedQueryWithoutSwapFilter() {
        reply("GET","/api/v5/account/bills?ccy=USDT&type=1&begin=100&end=200&limit=100&after=123",success(""));
        assertTrue(gateway.transferBills(100,200,"123").isArray());
        assertEquals("test-api-key",requests.getFirst().header("OK-ACCESS-KEY"));
        assertEquals("1",requests.getFirst().header("x-simulated-trading"));
        assertFalse(requests.getFirst().path().contains("instType=SWAP"));
        assertFalse(requests.getFirst().path().contains("ctType=linear"));
        assertEquals(400,error(()->gateway.transferBills(100,200,"x&secret=bad")).getStatusCode().value());
    }

    @Test void credentialReplacementInvalidatesOldUidAndBillBindingUntilUidIsReadAgain() {
        reply("GET", "/api/v5/account/config",
                success("{\"posMode\":\"net_mode\",\"acctLv\":\"2\",\"perm\":\"read_only\",\"uid\":\"old-account\"}"));
        var oldBinding = gateway.requireBillBinding();
        assertEquals("old-account", oldBinding.uid());
        gateway.replaceAuthentication(new OkxRestAuthentication("new-key-9876", "new-secret", "new-passphrase"));
        assertNull(gateway.stableAccountId());
        assertThrows(OkxTradingGateway.BillBindingPendingException.class,
                () -> gateway.incomeBills(100, 200, null, oldBinding));
        assertEquals(1, requests.size());

        reply("GET", "/api/v5/account/config",
                success("{\"posMode\":\"net_mode\",\"acctLv\":\"2\",\"perm\":\"read_only\",\"uid\":\"new-account\"}"));
        reply("GET", "/api/v5/account/bills?instType=SWAP&ctType=linear&ccy=USDT&begin=100&end=200&limit=100",
                success(""));
        var newBinding = gateway.requireBillBinding();
        assertEquals("new-account", newBinding.uid());
        assertNotEquals(oldBinding.credentialVersion(), newBinding.credentialVersion());
        assertTrue(gateway.incomeBills(100, 200, null, newBinding).isArray());
        assertEquals("new-key-9876", requests.get(2).header("OK-ACCESS-KEY"));
    }

    @Test void fillHistoryUsesSignedBoundedQueryAndPreservesBillIdentity() {
        reply("GET","/api/v5/trade/fills-history?instType=SWAP&begin=100&end=200&limit=100&after=123",
                success("{\"billId\":\"88\",\"tradeId\":\"77\",\"ordId\":\"66\",\"clOrdId\":\"" + CLID
                        + "\",\"instId\":\"" + INST + "\",\"side\":\"buy\",\"fillPx\":\"100.5\",\"fillSz\":\"2\","
                        + "\"fee\":\"-0.1\",\"feeCcy\":\"USDT\",\"fillPnl\":\"0\",\"fillTime\":\"1791627630456\","
                        + "\"ts\":\"1791627630456\"}"));
        JsonNode rows=gateway.fillHistory(100,200,"123");
        assertEquals("88",rows.get(0).path("billId").asText());
        assertEquals("77",rows.get(0).path("exchangeTradeId").asText());
        assertEquals(INST + ":77",rows.get(0).path("tradeId").asText());
        assertEquals("2026-10-10T10:20:30.456Z",rows.get(0).path("exchangeTs").asText());
        assertEquals("test-api-key",requests.getFirst().header("OK-ACCESS-KEY"));
        assertEquals("1",requests.getFirst().header("x-simulated-trading"));
        assertEquals(400,error(()->gateway.fillHistory(100,200,"x&secret=bad")).getStatusCode().value());
    }

    @Test void leverageUsesTheSignedDemoSwapAccountContract() throws Exception {
        String leverage = "{\"instId\":\"BTC-USDT-SWAP\",\"mgnMode\":\"isolated\",\"posSide\":\"net\",\"lever\":\"3\"}";
        reply("GET", "/api/v5/account/leverage-info?instId=" + INST + "&mgnMode=isolated", success(leverage));
        reply("POST", "/api/v5/account/set-leverage", success(leverage));
        assertEquals(new BigDecimal("3"), gateway.isolatedLeverage(INST));
        gateway.setIsolatedLeverage(INST, new BigDecimal("3.00"));
        JsonNode body = mapper.readTree(requests.get(1).body());
        assertEquals(mapper.createObjectNode().put("instId", INST).put("mgnMode", "isolated").put("lever", "3"), body);
        for (Request request : requests) {
            assertEquals("1", request.header("x-simulated-trading"));
            assertEquals(sign(request), request.header("OK-ACCESS-SIGN"));
        }
    }

    @Test void placementSignsExactBodyAndConfirmsActualFillWithSeparateQuery() throws Exception {
        missing(); spec(); config("net_mode", "2");
        reply("POST", "/api/v5/trade/order", success("{\"ordId\":\"9988\",\"clOrdId\":\"" + CLID + "\",\"sCode\":\"0\"}"));
        reply("GET", LOOKUP, success(order("filled", "1", "100.5")));
        JsonNode result = gateway.place(intent());
        assertEquals("ALLTRADED", result.path("status").asText());
        Request post = requests.get(3);
        JsonNode body = mapper.readTree(post.body());
        assertEquals("isolated", body.path("tdMode").asText());
        assertEquals("net", body.path("posSide").asText());
        assertEquals("buy", body.path("side").asText());
        assertEquals("post_only", body.path("ordType").asText());
        assertEquals("1", body.path("sz").asText());
        assertEquals(CLID, body.path("clOrdId").asText());
        assertFalse(body.path("reduceOnly").asBoolean());
        assertEquals("100.2", body.path("px").asText());
        assertEquals(Long.toString(CLOCK.millis() + 5000), post.header("expTime"));
        assertEquals(sign(post), post.header("OK-ACCESS-SIGN"));
        for (Request request : requests) assertEquals("1", request.header("x-simulated-trading"));
        assertNull(requests.get(1).header("OK-ACCESS-KEY"), "Public metadata must not receive credentials");
    }

    @Test void realGatewayUsesProductionCredentialsAndPlacesOnlyIsolatedMakerOrders() throws Exception {
        var transport = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        var real = new OkxTradingGateway(mapper, transport, transport, baseUrl, "fixture-real-key", SECRET,
                "fixture-real-passphrase", CLOCK, true, OkxTradingEnvironment.REAL);
        missing(); spec();
        reply("GET", "/api/v5/account/config", success("{\"posMode\":\"net_mode\",\"acctLv\":\"2\",\"perm\":\"read_only,trade\"}"));
        reply("POST", "/api/v5/trade/order", success("{\"ordId\":\"9988\",\"sCode\":\"0\"}"));
        reply("GET", LOOKUP, success(order("live", "0", "").replace("\"buy\"", "\"sell\"").replace("\"false\"", "\"true\"")));
        var placed = real.place(intent().put("direction", "SHORT").put("offset", "CLOSE"));
        assertEquals("OKX_REAL", placed.path("gatewayName").asText());
        assertEquals("NOTTRADED", placed.path("status").asText());
        assertEquals(5, requests.size());
        assertTrue(requests.stream().allMatch(r -> r.header("x-simulated-trading") == null));
        var post = requests.get(3);
        assertEquals("fixture-real-key", post.header("OK-ACCESS-KEY"));
        assertNull(requests.get(1).header("OK-ACCESS-KEY"));
        var body = mapper.readTree(post.body());
        assertEquals("isolated", body.path("tdMode").asText());
        assertEquals("post_only", body.path("ordType").asText());
        assertTrue(body.path("reduceOnly").asBoolean());
        assertEquals("net", body.path("posSide").asText());
    }

    @Test void rejectsMarketPlacementAndMissingLimitPriceBeforeAnyHttp() {
        ObjectNode market = intent().put("type", "MARKET");
        ObjectNode missingPrice = intent();
        missingPrice.remove("price");
        assertEquals(400, error(() -> gateway.place(market)).getStatusCode().value());
        assertEquals(400, error(() -> gateway.place(missingPrice)).getStatusCode().value());
        assertTrue(requests.isEmpty());
    }

    @Test void previousMarketOrdersRemainReadable() {
        reply("GET", LOOKUP, success(order("filled", "1", "100.5").replace("\"post_only\"", "\"market\"")));
        assertEquals("MARKET", gateway.order(INST, UUID).path("type").asText());
    }

    @Test void protectionUsesSignedDemoIocAndReadsTheExchangePartialFill() throws Exception {
        missing(); spec(); config("net_mode", "2");
        reply("POST", "/api/v5/trade/order", success("{\"ordId\":\"9988\",\"sCode\":\"0\"}"));
        reply("GET", LOOKUP, success(order("canceled", "0.5", "100.5")
                .replace("\"post_only\"", "\"ioc\"").replace("\"buy\"", "\"sell\"").replace("\"false\"", "\"true\"")));
        var result = gateway.placeProtectiveClose(intent().put("direction", "SHORT").put("offset", "CLOSE"));
        assertEquals("CANCELLED", result.path("status").asText());
        assertEquals(0, new BigDecimal("0.5").compareTo(result.path("traded").decimalValue()));
        var post = requests.get(3);
        var body = mapper.readTree(post.body());
        assertEquals("1", post.header("x-simulated-trading"));
        assertEquals(sign(post), post.header("OK-ACCESS-SIGN"));
        assertEquals("ioc", body.path("ordType").asText());
        assertTrue(body.path("reduceOnly").asBoolean());
    }
    @Test void acceptedPostFollowedByMissingDetailIsUncertainInsteadOfRejected() {
        missing();spec();config("net_mode","2");
        reply("POST","/api/v5/trade/order",success("{\"ordId\":\"9988\",\"sCode\":\"0\"}"));
        missing();
        var failure=error(()->gateway.place(intent()));
        assertEquals(503,failure.getStatusCode().value());
        assertTrue(failure.getReason().contains("已受理"));
        assertEquals(1,requests.stream().filter(r->r.method().equals("POST")).count());
    }

    @Test void closePlacementUsesActualContractQuantityAndReduceOnly() throws Exception {
        missing(); spec(); config("net_mode", "2");
        reply("POST", "/api/v5/trade/order", success("{\"ordId\":\"9988\",\"sCode\":\"0\"}"));
        reply("GET", LOOKUP, success(order("live", "0", "").replace("\"buy\"", "\"sell\"").replace("\"false\"", "\"true\"")));
        ObjectNode request = intent().put("direction", "SHORT").put("offset", "CLOSE").put("type", "LIMIT").put("price", new java.math.BigDecimal("100.2"));
        JsonNode result = gateway.place(request);
        JsonNode body = mapper.readTree(requests.get(3).body());
        assertEquals("sell", body.path("side").asText());
        assertEquals("post_only", body.path("ordType").asText());
        assertTrue(result.path("postOnly").asBoolean());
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

    @Test void makerRetryUsesPersistedExchangePriceAndNeverSendsAnotherPost() {
        reply("GET", LOOKUP, success(order("live", "0", "")));
        JsonNode result = gateway.place(intent().put("type", "LIMIT").put("price", 110).put("exchangePrice", new java.math.BigDecimal("100.2")));
        assertTrue(result.path("postOnly").asBoolean());
        assertEquals(1, requests.size());
    }

    @Test void exchangeCancelledMakerOrderDoesNotFallBackToMarket() throws Exception {
        missing(); spec(); config("net_mode", "2");
        reply("POST", "/api/v5/trade/order", success("{\"ordId\":\"9988\",\"sCode\":\"0\"}"));
        reply("GET", LOOKUP, success(order("canceled", "0", "")));
        JsonNode result = gateway.place(intent().put("type", "LIMIT").put("price", 110).put("exchangePrice", new java.math.BigDecimal("100.2")));
        assertEquals("CANCELLED", result.path("status").asText());
        assertEquals("100.2", mapper.readTree(requests.get(3).body()).path("px").asText());
        assertEquals("post_only", mapper.readTree(requests.get(3).body()).path("ordType").asText());
        assertEquals(1, requests.stream().filter(r -> r.method().equals("POST")).count());
    }

    @Test void isolatedCloseAlwaysSetsReduceOnlyEvenWithLegacyIntentMetadata() throws Exception {
        missing(); spec(); config("net_mode", "2");
        reply("POST", "/api/v5/trade/order", success("{\"ordId\":\"9988\",\"sCode\":\"0\"}"));
        reply("GET", LOOKUP, success(order("filled", "1", "100.5").replace("\"buy\"", "\"sell\"")));

        JsonNode result = gateway.place(intent().put("direction", "SHORT").put("offset", "CLOSE")
                .put("exchangeReduceOnly", false));

        JsonNode body = mapper.readTree(requests.get(3).body());
        assertEquals("sell", body.path("side").asText());
        assertEquals("isolated", body.path("tdMode").asText());
        assertTrue(body.path("reduceOnly").isBoolean());
        assertTrue(body.path("reduceOnly").asBoolean());
        assertFalse(body.has("exchangeReduceOnly"), "Internal execution metadata must not be sent to OKX");
        assertEquals("ALLTRADED", result.path("status").asText());
    }

    @Test void committedLegacyCloseWithoutReduceOnlyCannotBeReused() {
        reply("GET", LOOKUP, success(order("filled", "1", "100.5").replace("\"buy\"", "\"sell\"")));
        assertEquals(409, error(() -> gateway.place(intent().put("direction", "SHORT").put("offset", "CLOSE")
                .put("exchangeReduceOnly", false))).getStatusCode().value());
        assertEquals(1, requests.size());
    }

    @Test void existingCrossOrderCannotSatisfyAnIsolatedIntent() {
        reply("GET", LOOKUP, success(order("live", "0", "").replace("\"isolated\"", "\"cross\"")));
        assertEquals(409, error(() -> gateway.place(intent())).getStatusCode().value());
        assertEquals(1, requests.size());
    }

    @Test void malformedExchangeReduceOnlyIsRejectedBeforeAnyHttp() throws Exception {
        for (String source : List.of("\"false\"", "0", "null", "[]", "{}")) {
            ObjectNode request = intent();
            request.set("exchangeReduceOnly", mapper.readTree(source));

            assertEquals(400, error(() -> gateway.place(request)).getStatusCode().value(), source);
        }
        assertEquals(0, requests.size());
    }

    @Test void reusedClientIdWithDifferentIntentIsConflict() {
        reply("GET", LOOKUP, success(order("live", "0", "")));
        assertEquals(409, error(() -> gateway.place(intent().put("volume", 2))).getStatusCode().value());
        assertEquals(1, requests.size());
    }

    @Test void uncertainLookupDoesNotPostAnotherOrder() {
        reply("GET", LOOKUP, "{\"code\":\"50001\",\"data\":[],\"msg\":\"private-secret\"}");
        var failure = error(() -> gateway.place(intent()));
        assertInstanceOf(OKXDemoGateway.TransientReadException.class, failure);
        assertTrue(failure.getReason().contains("50001"));
        assertFalse(failure.getReason().contains("private-secret"));
        assertEquals(1, requests.size());
    }

    @Test void unavailableAccountReadExposesSafeStatusAndCodeWithoutRawBody() {
        replies.add(new Reply("GET", "/api/v5/account/config", 503,
                "{\"code\":\"50001\",\"msg\":\"private-secret\",\"data\":[]}", null));
        var failure = error(gateway::state);
        assertInstanceOf(OKXDemoGateway.TransientReadException.class, failure);
        assertTrue(failure.getReason().contains("HTTP 503"));
        assertTrue(failure.getReason().contains("50001"));
        assertFalse(failure.getReason().contains("private-secret"));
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

    @Test void hedgeOrdersRequireExplicitLegAndUseSideInsteadOfReduceOnly() throws Exception {
        for (String leg : java.util.List.of("long","short")) for (boolean close : new boolean[]{false,true}) {
            boolean buy="long".equals(leg)!=close;
            int index=requests.size();
            missing();
            if (index==0) spec(); // subsequent calls use the same cached instrument
            config("long_short_mode","2");
            reply("POST","/api/v5/trade/order",success("{\"ordId\":\"9988\",\"sCode\":\"0\"}"));
            var fill=(ObjectNode)mapper.readTree(order("filled","1","100.2"));
            fill.put("side",buy?"buy":"sell").put("posSide",leg);
            reply("GET",LOOKUP,success(fill.toString()));
            var result=gateway.place(intent().put("direction",buy?"LONG":"SHORT")
                    .put("offset",close?"CLOSE":"OPEN").put("posSide",leg));
            Request post=requests.get(requests.size()-2);
            assertEquals("1",post.header("x-simulated-trading"));
            var body=mapper.readTree(post.body());
            assertEquals(leg,body.path("posSide").asText());
            assertEquals(buy?"buy":"sell",body.path("side").asText());
            assertFalse(body.has("reduceOnly"));
            assertEquals(close,result.path("reduceOnly").asBoolean());
        }
    }
    @Test void hedgeLeverageRequiresBothSidesAndEqualValues() {
        String path="/api/v5/account/leverage-info?instId="+INST+"&mgnMode=isolated";
        String leg="{\"instId\":\""+INST+"\",\"mgnMode\":\"isolated\",\"posSide\":\"long\",\"lever\":\"3\"}";
        reply("GET",path,success(leg+","+leg.replace("long","short")));
        assertEquals(3,gateway.isolatedLeverage(INST).intValueExact());
        reply("GET",path,success(leg+","+leg.replace("long","short").replace("\"3\"","\"4\"")));
        assertEquals(409,error(()->gateway.isolatedLeverage(INST)).getStatusCode().value());
    }
    @Test void leverageMustMatchTheLastConfirmedPositionMode() {
        parallelSnapshot = true;
        String path = "/api/v5/account/leverage-info?instId=" + INST + "&mgnMode=isolated";
        String leg = "{\"instId\":\"" + INST + "\",\"mgnMode\":\"isolated\",\"posSide\":\"long\",\"lever\":\"3\"}";
        for (String mode : java.util.List.of("long_short_mode", "net_mode")) {
            config(mode, "2");
            reply("GET", "/api/v5/account/balance?ccy=USDT", success("{\"details\":[]}"));
            reply("GET", "/api/v5/account/positions?instType=SWAP", success(""));
            for (String segment : java.util.List.of("orders-pending", "orders-history", "fills"))
                reply("GET", "/api/v5/trade/" + segment + "?instType=SWAP&limit=100", success(""));
            assertEquals(mode, gateway.state().path("connection").path("posMode").asText());
            String both = leg + "," + leg.replace("long", "short");
            String net = leg.replace("long", "net");
            boolean hedge = mode.equals("long_short_mode");
            reply("GET", path, success(hedge ? both : net));
            assertEquals(3, gateway.isolatedLeverage(INST).intValueExact());
            reply("GET", path, success(hedge ? net : both));
            assertEquals(409, error(() -> gateway.isolatedLeverage(INST)).getStatusCode().value());
        }
    }
    @Test void positiveShortQuantityIsSignedForInternalReconciliation() {
        parallelSnapshot = true;
        config("long_short_mode","2");
        reply("GET","/api/v5/account/balance?ccy=USDT",success("{\"details\":[]}"));
        reply("GET","/api/v5/account/positions?instType=SWAP",success("{\"instId\":\"BTC-USDT-SWAP\",\"posSide\":\"short\",\"pos\":\"2\",\"availPos\":\"2\",\"mgnMode\":\"isolated\"}"));
        for(String path:java.util.List.of("orders-pending","orders-history","fills"))
            reply("GET","/api/v5/trade/"+path+"?instType=SWAP&limit=100",success(""));
        assertEquals(-2,gateway.state().path("positions").get(0).path("volume").asInt());
    }
    @Test void untaggedIntentRejectedInLongShortModeWithoutMutatingConfiguration() {
        missing(); spec(); config("long_short_mode", "2");
        assertEquals(409, error(() -> gateway.place(intent())).getStatusCode().value());
        assertEquals(3, requests.size());
    }

    @Test void spotOnlyAccountModeIsRejectedBeforeSwapOrder() {
        missing(); spec(); config("net_mode", "1");
        var failure = error(() -> gateway.place(intent()));
        assertEquals(409, failure.getStatusCode().value());
        assertTrue(failure.getReason().contains("逐仓永续"));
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
        parallelSnapshot = true;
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

    @Test void stateMergesPendingAndHistoryByTrustedOrderIdAndReconcilesLateTerminalRows() {
        parallelSnapshot = true;
        config("net_mode", "2");
        reply("GET", "/api/v5/account/balance?ccy=USDT", success("{\"totalEq\":\"23000\",\"details\":[{\"ccy\":\"USDT\",\"eq\":\"20100\"}]}"));
        reply("GET", "/api/v5/account/positions?instType=SWAP", success(""));
        reply("GET", "/api/v5/trade/orders-pending?instType=SWAP&limit=100", success(
                live("1001", "live", "0", "1791627630000")
                        + "," + live("1002", "partially_filled", "0.3", "1791627630000")
                        + "," + live("1003", "live", "0", "1791627630000")
                        + "," + live("1004", "live", "0", "")
                        + "," + live("1005", "live", "0", "1791627630000")
                        + "," + live("1006", "live", "0", "1791627630000")
                        + "," + live("1007", "live", "0", "1791627630000")));
        reply("GET", "/api/v5/trade/orders-history?instType=SWAP&limit=100", success(
                live("1001", "filled", "1", "1791627630456")
                        + "," + live("1002", "canceled", "0.3", "1791627630456")
                        + "," + live("1003", "filled", "1", "1791627629999")
                        + "," + live("1004", "canceled", "0", "")
                        + "," + live("1005", "filled", "1", "1791627630456").replace("\"clOrdId\":\"" + CLID + "\"", "\"clOrdId\":\"abcdefabcdefabcdefabcdefabcdefab\"")
                        + "," + live("1006", "filled", "1", "1791627630456").replace("\"instId\":\"" + INST + "\"", "\"instId\":\"ETH-USDT-SWAP\"")
                        + "," + live("1007", "partially_filled", "0.3", "1791627630456")));
        reply("GET", "/api/v5/trade/fills?instType=SWAP&limit=100", success(""));

        JsonNode state = gateway.state();
        JsonNode orders = state.path("orders");
        assertEquals(8, orders.size());
        assertEquals("ALLTRADED", status(orders, "1001"));
        assertEquals("CANCELLED", status(orders, "1002"));
        assertEquals("NEEDS_RECONCILIATION", status(orders, "1003"));
        assertEquals("CONTRADICTORY_ORDER_STATE", orders.get(index(orders, "1003")).path("conflictReason").asText());
        assertEquals("NEEDS_RECONCILIATION", status(orders, "1004"));
        assertEquals("MISSING_UPDATE_TIME", orders.get(index(orders, "1004")).path("conflictReason").asText());
        assertEquals("NEEDS_RECONCILIATION", status(orders, "1005"));
        assertEquals("CONTRADICTORY_ORDER_STATE", orders.get(index(orders, "1005")).path("conflictReason").asText());
        assertEquals(2, count(orders, "1006"));
        assertEquals("SAME_ORDER_ID_DIFFERENT_SCOPE", orders.get(index(orders, "1006")).path("conflictReason").asText());
        for (JsonNode order : orders) if ("1006".equals(order.path("orderId").asText()))
            assertEquals("NEEDS_RECONCILIATION", order.path("status").asText());
        assertEquals("PARTTRADED", status(orders, "1007"));
        assertTrue(state.path("snapshotNote").asText().contains("不视为活动委托"));
    }

    @Test void stateKeepsIdenticalDuplicatesAndOlderHistoryAsOneRow() {
        parallelSnapshot = true;
        config("net_mode", "2");
        reply("GET", "/api/v5/account/balance?ccy=USDT", success("{\"totalEq\":\"23000\",\"details\":[{\"ccy\":\"USDT\",\"eq\":\"20100\"}]}"));
        reply("GET", "/api/v5/account/positions?instType=SWAP", success(""));
        reply("GET", "/api/v5/trade/orders-pending?instType=SWAP&limit=100", success(
                live("2001", "partially_filled", "0.3", "1791627630456") + "," + live("2002", "live", "0", "1791627630456")));
        reply("GET", "/api/v5/trade/orders-history?instType=SWAP&limit=100", success(
                live("2001", "partially_filled", "0.3", "1791627630456")
                        + "," + live("2002", "live", "0", "1791627630000")));
        reply("GET", "/api/v5/trade/fills?instType=SWAP&limit=100", success(""));

        JsonNode orders = gateway.state().path("orders");
        assertEquals(2, orders.size());
        assertEquals("PARTTRADED", status(orders, "2001"));
        assertEquals("NOTTRADED", status(orders, "2002"));
    }

    @Test void stateMarksAFullPendingPageAsPossiblyTruncated() {
        parallelSnapshot = true;
        config("net_mode", "2");
        reply("GET", "/api/v5/account/balance?ccy=USDT", success("{\"totalEq\":\"23000\",\"details\":[{\"ccy\":\"USDT\",\"eq\":\"20100\"}]}"));
        reply("GET", "/api/v5/account/positions?instType=SWAP", success(""));
        reply("GET", "/api/v5/trade/orders-pending?instType=SWAP&limit=100", pendingPage(1000, 100));
        reply("GET", "/api/v5/trade/orders-history?instType=SWAP&limit=100", success(""));
        reply("GET", "/api/v5/trade/fills?instType=SWAP&limit=100", success(""));

        JsonNode state = gateway.state();
        assertEquals(100, state.path("orders").size());
        assertTrue(state.path("possiblyTruncated").asBoolean());
        assertTrue(state.path("pendingLimitReached").asBoolean());
        assertFalse(state.path("historyLimitReached").asBoolean());
    }

    @Test void pendingOrdersReadsEveryPageAndSignsTheExactCursorQuery() throws Exception {
        reply("GET", PENDING, pendingPage(1000, 100));
        reply("GET", PENDING + "&after=901", pendingPage(900, 2));

        JsonNode result = gateway.pendingOrders(INST);

        assertEquals(102, result.size());
        assertEquals("1000", result.get(0).path("orderId").asText());
        assertEquals("901", result.get(99).path("orderId").asText());
        assertEquals("900", result.get(100).path("orderId").asText());
        assertEquals("899", result.get(101).path("orderId").asText());
        for (JsonNode order : result) {
            assertEquals(INST, order.path("instId").asText());
            assertEquals("NOTTRADED", order.path("status").asText());
            assertEquals(UUID, order.path("clientOrderId").asText());
        }
        assertEquals(2, requests.size(), "A short final page must stop pagination");
        for (Request request : requests) {
            assertEquals("1", request.header("x-simulated-trading"));
            assertEquals(sign(request), request.header("OK-ACCESS-SIGN"));
        }
    }

    @Test void pendingOrdersAllowsAnEmptyPageAfterExactlyOneHundredOrders() {
        reply("GET", PENDING, pendingPage(1000, 100));
        reply("GET", PENDING + "&after=901", success(""));

        assertEquals(100, gateway.pendingOrders(INST).size());
        assertEquals(2, requests.size());
    }

    @Test void pendingOrdersRejectsNonAdvancingFullPageInsteadOfLooping() {
        String firstPage = pendingPage(1000, 100);
        reply("GET", PENDING, firstPage);
        reply("GET", PENDING + "&after=901", firstPage);

        assertEquals(502, error(() -> gateway.pendingOrders(INST)).getStatusCode().value());
        assertEquals(2, requests.size());
    }

    @Test void pendingOrdersRejectsAnotherInstrumentsOrderOnLaterPages() {
        reply("GET", PENDING, pendingPage(1000, 100));
        reply("GET", PENDING + "&after=901", success(order("live", "0", "").replace(INST, "ETH-USDT-SWAP")));

        assertEquals(502, error(() -> gateway.pendingOrders(INST)).getStatusCode().value());
        assertEquals(2, requests.size());
    }

    @Test void pendingOrdersRejectsOrderWithoutInstrument() {
        reply("GET", PENDING, success(order("live", "0", "").replace("\"instId\":\"" + INST + "\",", "")));

        assertEquals(502, error(() -> gateway.pendingOrders(INST)).getStatusCode().value());
        assertEquals(1, requests.size());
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

    @Test void publicClientUsesValidatedMarketProxyAndNeverFollowsRedirects() {
        HttpClient publicTransport = OKXDemoGateway.publicHttpClient("http://127.0.0.1:17890");
        Proxy selected = publicTransport.proxy().orElseThrow().select(URI.create("https://openapi.okx.com")).getFirst();
        assertEquals(Proxy.Type.HTTP, selected.type());
        assertEquals(17890, ((InetSocketAddress) selected.address()).getPort());
        assertEquals(HttpClient.Redirect.NEVER, publicTransport.followRedirects());
        assertTrue(OKXDemoGateway.publicHttpClient("").proxy().isEmpty());
        for (String invalid : List.of("https://proxy.test:1234", "http://key:secret@proxy.test:1234", "http://proxy.test:1234/path")) {
            assertThrows(IllegalArgumentException.class, () -> OKXDemoGateway.publicHttpClient(invalid));
        }
    }

    @SuppressWarnings("unchecked")
    @Test void publicSpecsAndQuotesUseOnlyPublicTransportAndPrivateCredentialsStayOnPrivateTransport() throws Exception {
        HttpClient privateTransport = mock(HttpClient.class);
        HttpClient publicTransport = mock(HttpClient.class);
        HttpResponse<String> metadata = mock(HttpResponse.class);
        when(metadata.statusCode()).thenReturn(200);
        when(metadata.body()).thenReturn(success("{\"instId\":\"BTC-USDT-SWAP\",\"instType\":\"SWAP\",\"tickSz\":\"0.1\",\"lotSz\":\"0.01\",\"minSz\":\"0.01\",\"ctVal\":\"0.01\",\"ctValCcy\":\"BTC\",\"settleCcy\":\"USDT\",\"ctType\":\"linear\",\"state\":\"live\"}"));
        HttpResponse<String> quote = mock(HttpResponse.class);
        when(quote.statusCode()).thenReturn(200);
        when(quote.body()).thenReturn(success("{\"instId\":\"BTC-USDT-SWAP\",\"last\":\"100.2\",\"bidPx\":\"100.1\",\"askPx\":\"100.3\",\"ts\":\"1791627630456\"}"));
        when(publicTransport.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(metadata, quote);
        gateway = new OKXDemoGateway(mapper, privateTransport, publicTransport, baseUrl, "test-api-key", SECRET, "test-passphrase", CLOCK, true);

        gateway.instrument(INST);
        gateway.ticker(INST);
        verifyNoInteractions(privateTransport);
        ArgumentCaptor<HttpRequest> publicRequests = ArgumentCaptor.forClass(HttpRequest.class);
        verify(publicTransport, times(2)).send(publicRequests.capture(), any(HttpResponse.BodyHandler.class));
        for (HttpRequest request : publicRequests.getAllValues()) {
            assertTrue(request.headers().firstValue("OK-ACCESS-KEY").isEmpty());
            assertTrue(request.headers().firstValue("OK-ACCESS-SIGN").isEmpty());
            assertTrue(request.headers().firstValue("OK-ACCESS-PASSPHRASE").isEmpty());
        }

        HttpResponse<String> orderResponse = mock(HttpResponse.class);
        when(orderResponse.statusCode()).thenReturn(200);
        when(orderResponse.body()).thenReturn(success(order("filled", "1", "100.5")));
        when(privateTransport.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(orderResponse);
        gateway.order(INST, UUID);
        ArgumentCaptor<HttpRequest> privateRequests = ArgumentCaptor.forClass(HttpRequest.class);
        verify(privateTransport).send(privateRequests.capture(), any(HttpResponse.BodyHandler.class));
        assertEquals("test-api-key", privateRequests.getValue().headers().firstValue("OK-ACCESS-KEY").orElseThrow());
        assertTrue(privateRequests.getValue().headers().firstValue("OK-ACCESS-SIGN").isPresent());
        verifyNoMoreInteractions(publicTransport);
    }

    @Test void publicInstrumentMetadataIsCachedAndReturnsExactDecimalValues() {
        gateway = gateway("", "", "");
        assertNull(gateway.cachedInstrument(INST));
        assertTrue(requests.isEmpty());
        spec();
        JsonNode first = gateway.instrument(INST);
        assertEquals("BTC", gateway.cachedInstrument(INST).path("ctValCcy").asText());
        ((ObjectNode) first).put("tickSz", 123);
        JsonNode second = gateway.instrument(INST);
        assertEquals("0.1", second.path("tickSz").asText());
        assertEquals("0.01", second.path("ctVal").asText());
        assertEquals("1", second.path("ctMult").asText());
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
    private HttpProxyFixture tickerProxy() throws Exception {
        return new HttpProxyFixture(200, success("{\"instId\":\"BTC-USDT-SWAP\",\"last\":\"100.2\",\"bidPx\":\"100.1\",\"askPx\":\"100.3\",\"ts\":\"1791627630456\"}"), null);
    }
    private void assertNoAuthentication(Request request) {
        for (String key : List.of("OK-ACCESS-KEY", "OK-ACCESS-SIGN", "OK-ACCESS-PASSPHRASE", "OK-ACCESS-TIMESTAMP"))
            assertNull(request.header(key), key + " must not leave the authenticated TLS request");
    }
    private static final class HttpProxyFixture implements AutoCloseable {
        private final HttpServer proxy;
        private final List<Request> received = new CopyOnWriteArrayList<>();

        private HttpProxyFixture(int status, String body, String location) throws Exception {
            proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            proxy.createContext("/", exchange -> {
                String incoming = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                received.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().toString(), incoming,
                        Map.copyOf(exchange.getRequestHeaders())));
                if (location != null) exchange.getResponseHeaders().set("Location", location);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                byte[] response = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            proxy.start();
        }
        private String url() { return "http://127.0.0.1:" + proxy.getAddress().getPort(); }
        @Override public void close() { proxy.stop(0); }
    }
    private ObjectNode intent() {
        return mapper.createObjectNode().put("clientOrderId", UUID).put("instId", INST)
                .put("direction", "LONG").put("offset", "OPEN").put("type", "LIMIT").put("price", new java.math.BigDecimal("100.2")).put("volume", 1);
    }
    private void reply(String method, String path, String body) { replies.add(new Reply(method, path, 200, body, null)); }
    private void missing() { reply("GET", LOOKUP, "{\"code\":\"51603\",\"data\":[]}"); }
    private void spec() { reply("GET", SPEC, success("{\"instId\":\"BTC-USDT-SWAP\",\"instType\":\"SWAP\",\"tickSz\":\"0.1\",\"lotSz\":\"0.1\",\"minSz\":\"0.1\",\"ctVal\":\"0.01\",\"ctMult\":\"1\",\"ctValCcy\":\"BTC\",\"settleCcy\":\"USDT\",\"ctType\":\"linear\",\"state\":\"live\"}")); }
    private void config(String mode, String level) { reply("GET", "/api/v5/account/config", success("{\"posMode\":\"" + mode + "\",\"acctLv\":\"" + level + "\"}")); }
    private String success(String data) { return "{\"code\":\"0\",\"data\":[" + data + "]}"; }
    private String pendingPage(int firstOrderId, int count) {
        List<String> orders = new ArrayList<>();
        for (int index = 0; index < count; index++)
            orders.add(order("live", "0", "").replace("\"ordId\":\"9988\"", "\"ordId\":\"" + (firstOrderId - index) + "\""));
        return success(String.join(",", orders));
    }
    private String order(String state, String traded, String average) {
        return "{\"ordId\":\"9988\",\"clOrdId\":\"" + CLID + "\",\"instId\":\"" + INST
                + "\",\"side\":\"buy\",\"ordType\":\"post_only\",\"px\":\"100.2\",\"sz\":\"1\",\"accFillSz\":\"" + traded
                + "\",\"avgPx\":\"" + average + "\",\"state\":\"" + state
                + "\",\"tdMode\":\"isolated\",\"reduceOnly\":\"false\",\"cTime\":\"1791627630000\",\"uTime\":\"1791627630456\"}";
    }
    private String live(String orderId, String state, String traded, String updatedAt) {
        return order(state, traded, "").replace("\"ordId\":\"9988\"", "\"ordId\":\"" + orderId + "\"")
                .replace("\"uTime\":\"1791627630456\"", "\"uTime\":\"" + updatedAt + "\"");
    }
    private static int index(JsonNode orders, String orderId) {
        for (int index = 0; index < orders.size(); index++) if (orderId.equals(orders.get(index).path("orderId").asText())) return index;
        return -1;
    }
    private static String status(JsonNode orders, String orderId) { return orders.get(index(orders, orderId)).path("status").asText(); }
    private static int count(JsonNode orders, String orderId) {
        int count = 0;
        for (JsonNode order : orders) if (orderId.equals(order.path("orderId").asText())) count++;
        return count;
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
