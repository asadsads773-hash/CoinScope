package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.config.OkxMarketConfiguration;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** A demo-only OKX REST gateway. Credentials never leave this server. */
@Service
public class OKXDemoGateway {
    /** Only safe GET transport failures; never an uncertain exchange write. */
    static final class TransientReadException extends com.stockvision.common.TransientReadException {
        TransientReadException(String message) { super(message); }
    }
    private static final Set<String> HOSTS = Set.of("openapi.okx.com", "www.okx.com", "eea.okx.com", "us.okx.com", "tr.okx.com");
    static final String MARGIN_MODE = "isolated";
    private static final DateTimeFormatter TIMESTAMP = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private final ObjectMapper mapper;
    private final HttpClient client;
    private final HttpClient publicClient;
    private final URI base;
    private final String apiKey;
    private final String secretKey;
    private final String passphrase;
    private final Clock clock;
    private final Map<String, CachedInstrument> instruments = new ConcurrentHashMap<>();
    private volatile boolean connected;
    private volatile String positionMode;
    private volatile String accountLevel;

    @Autowired
    public OKXDemoGateway(ObjectMapper mapper,
            @Value("${OKX_API_BASE_URL:https://openapi.okx.com}") String baseUrl,
            @Value("${OKX_DEMO_API_KEY:}") String apiKey,
            @Value("${OKX_DEMO_SECRET_KEY:}") String secretKey,
            @Value("${OKX_DEMO_PASSPHRASE:}") String passphrase,
            @Value("${coinscope.okx.http-proxy:}") String publicHttpProxy,
            @Value("${OKX_DEMO_HTTP_PROXY:}") String demoHttpProxy) {
        this(mapper, demoHttpClient(demoHttpProxy), publicHttpClient(publicHttpProxy), baseUrl, apiKey, secretKey, passphrase,
                Clock.systemUTC(), false);
    }

    public OKXDemoGateway(ObjectMapper mapper, String baseUrl, String apiKey, String secretKey,
            String passphrase, String publicHttpProxy) {
        this(mapper, baseUrl, apiKey, secretKey, passphrase, publicHttpProxy, "");
    }

    public OKXDemoGateway(ObjectMapper mapper, String baseUrl, String apiKey, String secretKey, String passphrase) {
        this(mapper, baseUrl, apiKey, secretKey, passphrase, "");
    }

    static HttpClient publicHttpClient(String configuredProxy) {
        return httpClient(OkxMarketConfiguration.parseHttpProxy(configuredProxy), false);
    }

    /** Private demo traffic never inherits a public or system proxy. */
    static HttpClient demoHttpClient(String configuredProxy) {
        Proxy proxy;
        try {
            proxy = OkxMarketConfiguration.parseHttpProxy(configuredProxy);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("OKX_DEMO_HTTP_PROXY must be an HTTP proxy URL in the form "
                    + "http://host:port without credentials, path, query or fragment");
        }
        return httpClient(proxy, true);
    }

    private static HttpClient httpClient(Proxy proxy, boolean directWhenBlank) {
        HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER);
        if (proxy != null || directWhenBlank)
            builder.proxy(ProxySelector.of(proxy == null ? null : (InetSocketAddress) proxy.address()));
        return builder.build();
    }

    /** Loopback HTTP is available only to package-local tests, never via configuration. */
    OKXDemoGateway(ObjectMapper mapper, HttpClient client, String baseUrl, String apiKey,
            String secretKey, String passphrase, Clock clock, boolean allowTestLoopback) {
        this(mapper, client, client, baseUrl, apiKey, secretKey, passphrase, clock, allowTestLoopback);
    }

    OKXDemoGateway(ObjectMapper mapper, HttpClient client, HttpClient publicClient, String baseUrl, String apiKey,
            String secretKey, String passphrase, Clock clock, boolean allowTestLoopback) {
        this.mapper = mapper;
        this.client = client;
        this.publicClient = publicClient;
        this.base = safeBase(baseUrl, allowTestLoopback);
        this.apiKey = apiKey == null ? "" : apiKey;
        this.secretKey = secretKey == null ? "" : secretKey;
        this.passphrase = passphrase == null ? "" : passphrase;
        this.clock = clock;
    }

    public boolean configured() { return !apiKey.isBlank() && !secretKey.isBlank() && !passphrase.isBlank(); }

    /** Read-only bills, isolated from execution polling and its latency budget. */
    JsonNode incomeBills(long begin, long end, String after) {
        if (after != null && !after.matches("[0-9]{1,40}")) throw bad("账单游标无效。");
        return privateRequest("GET", "/api/v5/account/bills?instType=SWAP&ctType=linear&ccy=USDT&begin=" + begin
                + "&end=" + end + "&limit=100" + (after == null ? "" : "&after=" + after), null);
    }

    public ObjectNode connection() {
        ObjectNode result = mapper.createObjectNode().put("configured", configured())
                .put("connected", configured() && connected).put("environment", "DEMO")
                .put("gatewayName", "OKX_DEMO").put("marginMode", MARGIN_MODE);
        if (positionMode == null) result.putNull("posMode"); else result.put("posMode", positionMode);
        if (accountLevel == null) result.putNull("acctLv"); else result.put("acctLv", accountLevel);
        result.put("message", !configured() ? "尚未配置 OKX 官方模拟盘 API 凭据。"
                : connected ? "已连接 OKX 官方模拟盘。" : "OKX 模拟盘尚未连接，请检查凭据、权限和网络。");
        return result;
    }

    public JsonNode state() {
        ObjectNode result = emptyState();
        if (!configured()) return result;
        try {
            JsonNode config = first(privateRequest("GET", "/api/v5/account/config", null), "账户配置");
            positionMode = config.path("posMode").asText("");
            accountLevel = config.path("acctLv").asText("");
            JsonNode balances = first(privateRequest("GET", "/api/v5/account/balance?ccy=USDT", null), "账户余额");
            JsonNode currency = mapper.createObjectNode();
            for (JsonNode detail : balances.path("details")) if ("USDT".equals(detail.path("ccy").asText())) currency = detail;
            ObjectNode account = (ObjectNode) result.path("account");
            numeric(account, "balance", currency, "cashBal");
            numeric(account, "available", currency, presentNumber(currency, "availEq") ? "availEq" : "availBal");
            numeric(account, "equity", currency, "eq");
            numeric(account, "frozen", currency, "frozenBal");
            numeric(account, "unrealizedPnl", currency, "upl");
            numeric(account, "totalEquityUsd", balances, "totalEq");
            account.put("valuationComplete", presentNumber(currency, "eq"));
            ArrayNode positions = (ArrayNode) result.path("positions");
            for (JsonNode item : privateRequest("GET", "/api/v5/account/positions?instType=SWAP", null)) positions.add(position(item));
            Map<String, JsonNode> uniqueOrders = new LinkedHashMap<>();
            for (JsonNode item : privateRequest("GET", "/api/v5/trade/orders-pending?instType=SWAP&limit=100", null))
                uniqueOrders.put(item.path("ordId").asText(), item);
            for (JsonNode item : privateRequest("GET", "/api/v5/trade/orders-history?instType=SWAP&limit=100", null))
                uniqueOrders.putIfAbsent(item.path("ordId").asText(), item);
            ArrayNode orders = (ArrayNode) result.path("orders");
            for (JsonNode item : uniqueOrders.values()) orders.add(normalizeOrder(item));
            ArrayNode trades = (ArrayNode) result.path("trades");
            for (JsonNode item : privateRequest("GET", "/api/v5/trade/fills?instType=SWAP&limit=100", null)) trades.add(trade(item));
            connected = true;
            result.set("connection", connection());
            result.put("orderCount", orders.size()).put("tradeCount", trades.size());
            result.put("snapshotLimit", 100);
            result.put("snapshotNote", "展示最近 100 笔成交与最近订单；策略执行按委托 ID 单独核对。");
            return result;
        } catch (RuntimeException exception) {
            connected = false;
            throw exception;
        }
    }

    public JsonNode instrument(String rawInstId) {
        String instId = symbol(rawInstId);
        JsonNode cached = cachedInstrument(instId);
        if (cached != null) return cached;
        JsonNode item = first(request("GET", "/api/v5/public/instruments?instType=SWAP&instId=" + instId, null, false, false), "合约规格");
        if (!instId.equals(item.path("instId").asText()) || !"SWAP".equals(item.path("instType").asText()))
            throw upstream("OKX 返回的合约规格与请求不符。");
        ObjectNode result = mapper.createObjectNode().put("instId", instId);
        for (String key : new String[]{"tickSz", "lotSz", "minSz", "ctVal"}) numeric(result, key, item, key);
        for (String key : new String[]{"ctValCcy", "settleCcy", "ctType", "state"}) result.put(key, item.path(key).asText());
        for (String key : new String[]{"tickSz", "lotSz", "minSz", "ctVal"})
            if (result.path(key).isNull() || result.path(key).decimalValue().signum() <= 0)
                throw upstream("OKX 合约规格缺少有效的最小数量、价格精度或合约面值。");
        if (!"USDT".equals(result.path("settleCcy").asText()) || !"linear".equals(result.path("ctType").asText()))
            throw bad("仅支持 OKX USDT 结算的线性永续合约。");
        instruments.put(instId, new CachedInstrument(result.deepCopy(), clock.instant().plusSeconds(3600)));
        return result;
    }

    /** No network access: account-state reads must not wait for public metadata. */
    public JsonNode cachedInstrument(String rawInstId) {
        String instId = symbol(rawInstId);
        CachedInstrument cached = instruments.get(instId);
        return cached != null && clock.instant().isBefore(cached.expiry()) ? cached.data().deepCopy() : null;
    }

    public JsonNode ticker(String rawInstId) {
        String instId = symbol(rawInstId);
        JsonNode item = first(request("GET", "/api/v5/market/ticker?instId=" + instId, null, false, false), "实时行情");
        if (!instId.equals(item.path("instId").asText())) throw upstream("OKX 返回的行情品种与请求不符。");
        ObjectNode result = mapper.createObjectNode().put("instId", instId);
        numeric(result, "price", item, "last");
        numeric(result, "last", item, "last");
        numeric(result, "bidPrice", item, "bidPx");
        numeric(result, "askPrice", item, "askPx");
        timestamp(result, "datetime", item, "ts");
        if (result.path("last").isNull() || result.path("last").decimalValue().signum() <= 0 || result.path("datetime").isNull())
            throw upstream("OKX 实时行情缺少有效价格或时间戳。");
        if (result.path("bidPrice").isNull() || result.path("askPrice").isNull()
                || result.path("bidPrice").decimalValue().signum() <= 0 || result.path("askPrice").decimalValue().signum() <= 0
                || result.path("bidPrice").decimalValue().compareTo(result.path("askPrice").decimalValue()) > 0)
            throw upstream("OKX 实时行情缺少有效买一卖一或盘口倒挂，暂不执行新委托。");
        return result;
    }

    public JsonNode order(String rawInstId, String rawClientOrderId) {
        String instId = symbol(rawInstId);
        String clientId = clientId(rawClientOrderId);
        JsonNode item = first(privateRequest("GET", "/api/v5/trade/order?instId=" + instId + "&clOrdId=" + clientId, null), "委托详情");
        if (!instId.equals(item.path("instId").asText()) || !clientId.equals(item.path("clOrdId").asText()))
            throw upstream("OKX 返回的委托与请求不符。");
        return normalizeOrder(item);
    }

    /** Exact-symbol startup check; account snapshots may contain only 100 orders. */
    public JsonNode pendingOrders(String rawInstId) {
        String instId = symbol(rawInstId);
        ArrayNode result = mapper.createArrayNode();
        java.util.Set<String> seen = new java.util.HashSet<>();
        String after = null;
        while (true) {
            String path = "/api/v5/trade/orders-pending?instType=SWAP&instId=" + instId + "&limit=100"
                    + (after == null ? "" : "&after=" + after);
            JsonNode page = privateRequest("GET", path, null);
            for (JsonNode item : page) {
                String id = item.path("ordId").asText();
                if (!instId.equals(item.path("instId").asText()) || !id.matches("[0-9]+") || !seen.add(id)) {
                    throw upstream("OKX 挂单分页返回品种不匹配或未推进的记录。");
                }
                result.add(normalizeOrder(item));
            }
            if (page.size() < 100) break;
            after = page.get(page.size() - 1).path("ordId").asText();
        }
        return result;
    }

    public JsonNode place(JsonNode intent) {
        requireConfigured();
        if (intent == null || !intent.isObject()) throw bad("委托参数必须是 JSON 对象。");
        String instId = symbol(intent.path("instId").asText());
        String clOrdId = clientId(intent.path("clientOrderId").asText());
        String direction = intent.path("direction").asText();
        String type = intent.path("type").asText();
        String offset = intent.path("offset").asText();
        if (intent.has("exchangeReduceOnly") && !intent.path("exchangeReduceOnly").isBoolean()) throw bad("exchangeReduceOnly 必须是布尔值。");
        boolean reduceOnly = "CLOSE".equals(offset);
        if (!"LIMIT".equals(type)) throw bad("策略仅支持限价挂单。");
        if (!Set.of("LONG", "SHORT").contains(direction)
                || !Set.of("OPEN", "CLOSE").contains(offset)) throw bad("委托方向或开平仓参数无效。");
        BigDecimal volume = positive(intent.path("volume"), "委托合约张数");
        BigDecimal price = positive(intent.has("exchangePrice") ? intent.path("exchangePrice") : intent.path("price"), "限价");
        try {
            JsonNode existing = order(instId, intent.path("clientOrderId").asText());
            if (!direction.equals(existing.path("direction").asText()) || !type.equals(existing.path("type").asText())
                    || !MARGIN_MODE.equals(existing.path("marginMode").asText())
                    || existing.path("volume").isNull() || volume.compareTo(existing.path("volume").decimalValue()) != 0
                    || existing.path("price").isNull() || price.compareTo(existing.path("price").decimalValue()) != 0
                    || (reduceOnly != existing.path("reduceOnly").asBoolean())
                    || !existing.path("postOnly").asBoolean())
                throw new ResponseStatusException(HttpStatus.CONFLICT, "clientOrderId 已用于另一笔委托。");
            return existing;
        } catch (ResponseStatusException exception) {
            if (exception.getStatusCode().value() != 404) throw exception;
        }
        JsonNode specification = instrument(instId);
        if (!"live".equals(specification.path("state").asText())) throw bad("所选 OKX 合约当前不可交易。");
        if (volume.compareTo(specification.path("minSz").decimalValue()) < 0
                || volume.remainder(specification.path("lotSz").decimalValue()).signum() != 0)
            throw bad("委托张数低于最小值或不符合 OKX 合约数量步长。");
        if (price.remainder(specification.path("tickSz").decimalValue()).signum() != 0)
            throw bad("限价不符合 OKX 合约价格步长。");
        JsonNode config = first(privateRequest("GET", "/api/v5/account/config", null), "账户配置");
        positionMode = config.path("posMode").asText("");
        accountLevel = config.path("acctLv").asText("");
        if (!Set.of("2", "3").contains(accountLevel))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先在 OKX 官方模拟盘切换为支持逐仓永续合约的账户模式。");
        if (!"net_mode".equals(positionMode))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先在 OKX 官方模拟盘将持仓模式设置为单向持仓（net_mode）。");
        ObjectNode body = mapper.createObjectNode().put("instId", instId).put("tdMode", MARGIN_MODE)
                .put("posSide", "net").put("side", "LONG".equals(direction) ? "buy" : "sell")
                .put("ordType", "post_only").put("px", price.stripTrailingZeros().toPlainString())
                .put("sz", volume.stripTrailingZeros().toPlainString()).put("clOrdId", clOrdId)
                .put("reduceOnly", reduceOnly);
        first(request("POST", "/api/v5/trade/order", body, true, true), "下单回执");
        // An accepted placement is not a fill. Return only the exchange's queried state.
        try { return order(instId, intent.path("clientOrderId").asText()); }
        catch (RuntimeException exception) {
            throw unavailable("OKX 已受理委托，但详情尚未确认，后台将按原委托标识核对，禁止重复发单。");
        }
    }

    public JsonNode cancel(String instId, String clientOrderId) {
        JsonNode existing = order(instId, clientOrderId);
        if (terminal(existing)) return existing;
        ObjectNode body = mapper.createObjectNode().put("instId", symbol(instId)).put("clOrdId", clientId(clientOrderId));
        try { privateRequest("POST", "/api/v5/trade/cancel-order", body); }
        catch (ResponseStatusException exception) {
            // A fill can race cancellation. Reconcile the exchange before reporting a failure.
            JsonNode latest = order(instId, clientOrderId);
            if (terminal(latest)) return latest;
            throw exception;
        }
        return order(instId, clientOrderId);
    }

    private boolean terminal(JsonNode order) { return Set.of("ALLTRADED", "CANCELLED").contains(order.path("status").asText()); }

    private JsonNode privateRequest(String method, String path, JsonNode body) { return request(method, path, body, true, false); }

    private JsonNode request(String method, String path, JsonNode body, boolean authenticated, boolean expiring) {
        if (authenticated) requireConfigured();
        try {
            String serialized = body == null ? "" : mapper.writeValueAsString(body);
            HttpRequest.Builder builder = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(12))
                    .header("Accept", "application/json").header("Content-Type", "application/json")
                    .header("x-simulated-trading", "1");
            if (authenticated) {
                String timestamp = TIMESTAMP.format(clock.instant());
                builder.header("OK-ACCESS-KEY", apiKey).header("OK-ACCESS-PASSPHRASE", passphrase)
                        .header("OK-ACCESS-TIMESTAMP", timestamp).header("OK-ACCESS-SIGN", signature(timestamp, method, path, serialized));
            }
            if (expiring) builder.header("expTime", Long.toString(clock.millis() + 5000));
            builder.method(method, serialized.isEmpty() ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(serialized, StandardCharsets.UTF_8));
            HttpClient transport = authenticated ? client : publicClient;
            HttpResponse<String> response = transport.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if ("GET".equals(method) && (response.statusCode() == 429 || response.statusCode() >= 500)) {
                String code = "";
                try {
                    String value = mapper.readTree(response.body()).path("code").asText();
                    if (value.matches("[0-9]{5}")) code = "，错误码 " + value;
                } catch (Exception ignored) { /* Never expose an upstream response body. */ }
                throw new TransientReadException("OKX 读取暂时不可用（HTTP " + response.statusCode() + code + "），等待自动重试。");
            }
            if (response.statusCode() >= 300 && response.statusCode() < 400) throw upstream("OKX 接口返回重定向，已拒绝转发认证信息。");
            JsonNode result;
            try { result = mapper.readTree(response.body()); }
            catch (IOException exception) { throw upstream("OKX 接口响应格式无效。"); }
            if (result == null || !result.isObject()) throw upstream("OKX 接口响应格式无效。");
            String code = result.path("code").asText("");
            JsonNode data = result.path("data");
            if (data.isArray()) for (JsonNode item : data)
                if (item.hasNonNull("sCode") && !item.path("sCode").asText().isBlank()
                        && !"0".equals(item.path("sCode").asText())) throw exchangeError(item.path("sCode").asText());
            if ("GET".equals(method) && Set.of("50001", "50011", "50013").contains(code))
                throw new TransientReadException("OKX 读取暂时不可用或限频（错误码 " + code + "），等待自动重试。");
            if (!"0".equals(code)) throw exchangeError(code);
            if (response.statusCode() < 200 || response.statusCode() >= 300) throw upstream("OKX 接口暂时不可用，请稍后重试。");
            if (!data.isArray()) throw upstream("OKX 接口响应缺少结果数组。");
            return data;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw unavailable(authenticated ? "OKX 模拟盘请求已中断，请稍后重试。" : "OKX 公开行情请求已中断，请稍后重试。");
        } catch (IOException exception) {
            if ("GET".equals(method)) throw new TransientReadException("OKX 网络读取暂时失败，等待自动重试。");
            throw unavailable("无法连接 OKX 官方模拟盘，请检查网络、API 域名和凭据配置。");
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            throw unavailable(authenticated ? "无法连接 OKX 官方模拟盘，请检查网络、API 域名和凭据配置。"
                    : "无法读取 OKX 公开合约行情，请检查公共行情连接后重试。");
        }
    }

    private String signature(String timestamp, String method, String path, String body) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secretKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getEncoder().encodeToString(mac.doFinal((timestamp + method + path + body).getBytes(StandardCharsets.UTF_8)));
    }

    private ObjectNode emptyState() {
        ObjectNode result = mapper.createObjectNode().put("gatewayName", "OKX_DEMO");
        ObjectNode account = result.putObject("account").put("accountId", "OKX_DEMO").put("currency", "USDT").put("valuationComplete", false);
        for (String key : new String[]{"initialBalance", "balance", "available", "equity", "frozen", "unrealizedPnl", "realizedPnl", "fees", "totalEquityUsd"}) account.putNull(key);
        result.putArray("positions"); result.putArray("orders"); result.putArray("trades");
        result.putNull("feeRate"); result.put("orderCount", 0).put("tradeCount", 0);
        result.set("connection", connection());
        return result;
    }

    private ObjectNode position(JsonNode item) {
        ObjectNode result = mapper.createObjectNode().put("instId", item.path("instId").asText())
                .put("posSide", item.path("posSide").asText()).put("gatewayName", "OKX_DEMO")
                .put("marginMode", item.path("mgnMode").asText());
        numeric(result, "volume", item, "pos"); numeric(result, "available", item, "availPos");
        numeric(result, "averagePrice", item, "avgPx"); numeric(result, "lastPrice", item, "markPx");
        numeric(result, "unrealizedPnl", item, "upl"); timestamp(result, "quoteTime", item, "uTime");
        result.putNull("frozen"); result.putNull("marketValue");
        return result;
    }

    private ObjectNode normalizeOrder(JsonNode item) {
        String state = item.path("state").asText();
        String status = switch (state) {
            case "live" -> "NOTTRADED"; case "partially_filled" -> "PARTTRADED";
            case "filled" -> "ALLTRADED"; case "canceled", "mmp_canceled" -> "CANCELLED";
            default -> throw upstream("OKX 委托状态无法识别，请重新同步。");
        };
        ObjectNode result = mapper.createObjectNode().put("orderId", item.path("ordId").asText())
                .put("clientOrderId", restoreClientId(item.path("clOrdId").asText()))
                .put("instId", item.path("instId").asText()).put("direction", side(item.path("side").asText()))
                .put("type", "market".equals(item.path("ordType").asText()) ? "MARKET" : "LIMIT")
                .put("postOnly", "post_only".equals(item.path("ordType").asText()))
                .put("status", status).put("offset", "NONE").put("gatewayName", "OKX_DEMO")
                .put("reduceOnly", item.path("reduceOnly").asBoolean())
                .put("marginMode", item.path("tdMode").asText());
        numeric(result, "price", item, presentNumber(item, "px") ? "px" : "avgPx");
        numeric(result, "averageFillPrice", item, "avgPx");
        numeric(result, "volume", item, "sz"); numeric(result, "traded", item, "accFillSz");
        numeric(result, "fee", item, "fee"); result.put("feeCcy", item.path("feeCcy").asText());
        timestamp(result, "createdAt", item, "cTime"); timestamp(result, "updatedAt", item, "uTime");
        return result;
    }

    private ObjectNode trade(JsonNode item) {
        ObjectNode result = mapper.createObjectNode().put("tradeId", item.path("instId").asText() + ":" + item.path("tradeId").asText())
                .put("orderId", item.path("ordId").asText()).put("clientOrderId", restoreClientId(item.path("clOrdId").asText()))
                .put("instId", item.path("instId").asText()).put("direction", side(item.path("side").asText()))
                .put("feeCcy", item.path("feeCcy").asText()).put("gatewayName", "OKX_DEMO");
        numeric(result, "price", item, "fillPx"); numeric(result, "volume", item, "fillSz"); numeric(result, "fee", item, "fee");
        numeric(result, "realizedPnl", item, "fillPnl"); result.putNull("notional");
        timestamp(result, "datetime", item, item.path("fillTime").asText().isBlank() ? "ts" : "fillTime");
        return result;
    }

    private String side(String raw) {
        if ("buy".equals(raw)) return "LONG";
        if ("sell".equals(raw)) return "SHORT";
        throw upstream("OKX 委托方向无法识别。");
    }
    private void numeric(ObjectNode target, String key, JsonNode source, String field) {
        String raw = source.path(field).asText("");
        if (raw.isBlank()) { target.putNull(key); return; }
        try { target.put(key, new BigDecimal(raw)); }
        catch (NumberFormatException exception) { throw upstream("OKX 接口包含无效数值。"); }
    }
    private boolean presentNumber(JsonNode source, String key) { return !source.path(key).asText("").isBlank(); }
    private void timestamp(ObjectNode target, String key, JsonNode source, String field) {
        String raw = source.path(field).asText("");
        if (raw.isBlank()) { target.putNull(key); return; }
        try { target.put(key, Instant.ofEpochMilli(Long.parseLong(raw)).toString()); }
        catch (RuntimeException exception) { throw upstream("OKX 接口包含无效时间戳。"); }
    }
    private JsonNode first(JsonNode items, String label) {
        if (items.isEmpty() || !items.get(0).isObject()) throw upstream("OKX " + label + "未返回有效结果。");
        return items.get(0);
    }
    private void requireConfigured() {
        if (!configured()) throw unavailable("请先在后端配置 OKX_DEMO_API_KEY、OKX_DEMO_SECRET_KEY 和 OKX_DEMO_PASSPHRASE 模拟盘凭据。");
    }
    private String symbol(String value) {
        if (!QuantInstruments.swap(value)) throw bad("请选择有效的 OKX USDT 永续合约。");
        return value;
    }
    private String clientId(String value) {
        try {
            String canonical = UUID.fromString(value).toString();
            if (!canonical.equalsIgnoreCase(value)) throw new IllegalArgumentException();
            return canonical.replace("-", "");
        } catch (RuntimeException exception) { throw bad("clientOrderId 必须为 UUID。"); }
    }
    private String restoreClientId(String value) {
        if (value.matches("[0-9a-fA-F]{32}"))
            return value.substring(0, 8) + "-" + value.substring(8, 12) + "-" + value.substring(12, 16)
                    + "-" + value.substring(16, 20) + "-" + value.substring(20);
        return value;
    }
    private BigDecimal positive(JsonNode value, String label) {
        if (!value.isNumber()) throw bad(label + "必须为正数。");
        BigDecimal result = value.decimalValue();
        if (result.signum() <= 0 || result.compareTo(new BigDecimal("1000000000")) > 0 || result.scale() > 18)
            throw bad(label + "必须为有效正数，最多 18 位小数。");
        return result;
    }
    private static URI safeBase(String raw, boolean allowTestLoopback) {
        try {
            URI uri = URI.create(raw);
            boolean official = "https".equals(uri.getScheme()) && HOSTS.contains(uri.getHost()) && (uri.getPort() == -1 || uri.getPort() == 443);
            boolean local = allowTestLoopback && "http".equals(uri.getScheme()) && Set.of("127.0.0.1", "localhost", "[::1]").contains(uri.getHost());
            if ((!official && !local) || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || !(uri.getPath().isEmpty() || "/".equals(uri.getPath()))) throw new IllegalArgumentException();
            return uri;
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("OKX_API_BASE_URL 必须使用官方 HTTPS API 域名。");
        }
    }
    private ResponseStatusException exchangeError(String rawCode) {
        String code = rawCode.matches("[0-9]{1,8}") ? rawCode : "UNKNOWN";
        if ("51603".equals(code)) return new ResponseStatusException(HttpStatus.NOT_FOUND, "OKX 模拟盘不存在该委托（51603）。");
        if (code.startsWith("501")) return new com.stockvision.common.TransientReadException("OKX 模拟盘认证失败，暂停新交易；请检查模拟盘密钥、交易权限及服务器时间（" + code + "）。");
        if ("50011".equals(code)) return new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "OKX 请求频率过高，请稍后重试（50011）。");
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "OKX 模拟盘拒绝请求，错误代码 " + code + "。请检查账户模式、保证金和委托参数。");
    }
    private ResponseStatusException bad(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
    private ResponseStatusException upstream(String message) { return new ResponseStatusException(HttpStatus.BAD_GATEWAY, message); }
    private ResponseStatusException unavailable(String message) { return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message); }
    private record CachedInstrument(JsonNode data, Instant expiry) { }
}
