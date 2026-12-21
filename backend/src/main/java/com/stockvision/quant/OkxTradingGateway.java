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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** OKX REST execution with an environment fixed at construction. */
class OkxTradingGateway {
    record CredentialCheck(boolean readable, List<String> permissions, boolean tradePermission,
            String accountLevel, String positionMode, String accountHint, Instant checkedAt) { }
    record BillBinding(String environment, String uid, String credentialVersion, long credentialRevision) { }

    static final class BillBindingPendingException extends RuntimeException {
        BillBindingPendingException(String message) {
            super(message);
        }
    }

    /** Only safe GET transport failures; never an uncertain exchange write. */
    static final class TransientReadException extends com.stockvision.common.TransientReadException {
        TransientReadException(String message) { super(message); }
    }
    private static final Set<String> HOSTS = Set.of("openapi.okx.com", "www.okx.com", "eea.okx.com", "us.okx.com", "tr.okx.com");
    static final String MARGIN_MODE = "isolated";
    private final ObjectMapper mapper;
    private final HttpClient client;
    private final HttpClient publicClient;
    private final URI base;
    private volatile OkxRestAuthentication authentication;
    private final Clock clock;
    private final OkxTradingEnvironment environment;
    private final Map<String, CachedInstrument> instruments = new ConcurrentHashMap<>();
    private final Object billRequestLock = new Object();
    private final ReentrantReadWriteLock accountLock = new ReentrantReadWriteLock();
    private long lastBillRequestNanos;
    private final Object fillRequestLock = new Object();
    private long lastFillRequestNanos;
    private volatile boolean connected;
    private volatile String positionMode;
    private volatile String accountLevel;
    private volatile boolean tradePermission;
    private volatile String accountUid;

    static HttpClient publicHttpClient(String configuredProxy) {
        return httpClient(OkxMarketConfiguration.parseHttpProxy(configuredProxy), false);
    }

    /** Private traffic uses its environment's explicit transport configuration. */
    static HttpClient privateHttpClient(String configuredProxy, String option) {
        Proxy proxy;
        try {
            proxy = OkxMarketConfiguration.parseHttpProxy(configuredProxy);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(option + " must be an HTTP proxy URL in the form "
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
    OkxTradingGateway(ObjectMapper mapper, HttpClient client, HttpClient publicClient, String baseUrl, String apiKey,
            String secretKey, String passphrase, Clock clock, boolean allowTestLoopback, OkxTradingEnvironment environment) {
        this.mapper = mapper;
        this.client = client;
        this.publicClient = publicClient;
        this.base = safeBase(baseUrl, allowTestLoopback);
        this.authentication = new OkxRestAuthentication(apiKey, secretKey, passphrase);
        this.clock = clock;
        this.environment = environment;
    }

    public boolean configured() { return authentication.configured(); }

    private volatile long accountRevision;
    long accountRevision() { return accountRevision; }

    void replaceAuthentication(OkxRestAuthentication replacement) {
        var lock = accountLock.writeLock();
        lock.lock();
        try {
            authentication = replacement;
            accountRevision++;
            accountUid = null;
            connected = false;
            tradePermission = false;
            positionMode = null;
            accountLevel = null;
        } finally {
            lock.unlock();
        }
    }

    private BigDecimal legLeverage(JsonNode leg) {
        ObjectNode value = mapper.createObjectNode();
        numeric(value, "leverage", leg, "lever");
        if (!value.path("leverage").isNumber() || value.path("leverage").decimalValue().compareTo(BigDecimal.ONE)<0)
            throw upstream("双向逐仓杠杆无效。");
        return value.path("leverage").decimalValue();
    }
    BigDecimal isolatedLeverage(String rawInstId) {
        String instId = symbol(rawInstId);
        JsonNode rows = privateRequest("GET", "/api/v5/account/leverage-info?instId=" + instId + "&mgnMode=" + MARGIN_MODE, null);
        JsonNode row = first(rows, "逐仓杠杆");
        String mode = positionMode;
        if (environment == OkxTradingEnvironment.DEMO && mode != null
                && !mode.equals(rows.size() == 2 ? "long_short_mode" : "net_mode")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "模拟盘持仓模式与逐仓杠杆明细不一致，请重新核对账户。");
        }
        if (environment == OkxTradingEnvironment.DEMO && rows.size() == 2) {
            var sides = new java.util.HashSet<String>();
            for (JsonNode leg : rows) {
                if (!instId.equals(leg.path("instId").asText()) || !MARGIN_MODE.equals(leg.path("mgnMode").asText())
                        || !Set.of("long","short").contains(leg.path("posSide").asText())
                        || !sides.add(leg.path("posSide").asText())
                        || legLeverage(leg).compareTo(legLeverage(row)) != 0)
                    throw new ResponseStatusException(HttpStatus.CONFLICT,"双向模拟策略要求多空逐仓杠杆一致，请先在 OKX 核对。");
            }
            return legLeverage(row);
        }
        if (rows.size() != 1 || !instId.equals(row.path("instId").asText()) || !MARGIN_MODE.equals(row.path("mgnMode").asText())) {
            throw upstream("OKX 返回的逐仓杠杆与请求不符。");
        }
        if (!Set.of("net", "").contains(row.path("posSide").asText())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "策略需要单向持仓，当前合约的逐仓杠杆按多空分别设置。");
        }
        ObjectNode result = mapper.createObjectNode();
        numeric(result, "leverage", row, "lever");
        if (result.path("leverage").decimalValue().compareTo(BigDecimal.ONE) < 0) throw upstream("OKX 未返回有效逐仓杠杆。");
        return result.path("leverage").decimalValue();
    }

    void setIsolatedLeverage(String rawInstId, BigDecimal leverage) {
        if (environment == OkxTradingEnvironment.DEMO && "long_short_mode".equals(positionMode))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"双向模拟盘使用交易所现有逐仓杠杆，不自动修改。");
        if (!QuantLiveRequest.allowsLeverage(leverage)) throw bad("逐仓杠杆必须在 1 至 " + QuantLiveRequest.MAX_LEVERAGE + " 倍之间。");
        ObjectNode body = mapper.createObjectNode().put("instId", symbol(rawInstId)).put("mgnMode", MARGIN_MODE)
                .put("lever", leverage.stripTrailingZeros().toPlainString());
        privateRequest("POST", "/api/v5/account/set-leverage", body);
    }

    /** Read-only bills, isolated from execution polling and its latency budget. */
    JsonNode incomeBills(long begin, long end, String after) {
        return bills(begin,end,after,"instType=SWAP&ctType=linear&ccy=USDT&", null);
    }

    JsonNode incomeBills(long begin, long end, String after, BillBinding binding) {
        return bills(begin,end,after,"instType=SWAP&ctType=linear&ccy=USDT&", binding);
    }

    JsonNode transferBills(long begin, long end, String after) {
        return bills(begin,end,after,"ccy=USDT&type=1&", null);
    }

    JsonNode transferBills(long begin, long end, String after, BillBinding binding) {
        return bills(begin,end,after,"ccy=USDT&type=1&", binding);
    }

    private JsonNode bills(long begin, long end, String after, String filters, BillBinding binding) {
        if (after != null && !after.matches("[0-9]{1,40}")) throw bad("账单游标无效。");
        synchronized (billRequestLock) {
            // OKX allows five account bill requests per second per user.
            if (lastBillRequestNanos != 0) {
                long remaining = Duration.ofMillis(250).toNanos() - (System.nanoTime() - lastBillRequestNanos);
                if (remaining > 0) {
                    try { Thread.sleep(Duration.ofNanos(remaining)); }
                    catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw unavailable("账单读取已中断，请稍后重试。");
                    }
                }
            }
            lastBillRequestNanos = System.nanoTime();
            String path = "/api/v5/account/bills?" + filters + "begin=" + begin
                    + "&end=" + end + "&limit=100" + (after == null ? "" : "&after=" + after);
            if (binding == null) return privateRequest("GET", path, null);
            OkxRestAuthentication credentials = credentialsFor(binding);
            JsonNode rows;
            try {
                rows = request("GET", path, null, credentials, false);
            } catch (RuntimeException exception) {
                requireBillBinding(binding);
                throw exception;
            }
            requireBillBinding(binding);
            return rows;
        }
    }

    JsonNode fillHistory(long begin, long end, String after) {
        if (after != null && !after.matches("[0-9]{1,40}")) throw bad("成交游标无效。");
        synchronized (fillRequestLock) {
            if (lastFillRequestNanos != 0) {
                long remaining = Duration.ofMillis(250).toNanos() - (System.nanoTime() - lastFillRequestNanos);
                if (remaining > 0) {
                    try { Thread.sleep(Duration.ofNanos(remaining)); }
                    catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw unavailable("成交历史读取已中断，请稍后重试。");
                    }
                }
            }
            lastFillRequestNanos = System.nanoTime();
            JsonNode rows = privateRequest("GET", "/api/v5/trade/fills-history?instType=SWAP&begin=" + begin
                    + "&end=" + end + "&limit=100" + (after == null ? "" : "&after=" + after), null);
            ArrayNode result = mapper.createArrayNode();
            for (JsonNode row : rows) result.add(trade(row));
            return result;
        }
    }

    public ObjectNode connection() {
        ObjectNode result = mapper.createObjectNode().put("configured", configured())
                .put("connected", configured() && connected).put("environment", environment.name()).put("tradePermission", tradePermission)
                .put("gatewayName", environment.gatewayName()).put("marginMode", MARGIN_MODE);
        if (positionMode == null) result.putNull("posMode"); else result.put("posMode", positionMode);
        if (accountLevel == null) result.putNull("acctLv"); else result.put("acctLv", accountLevel);
        result.put("message", !configured() ? "尚未配置 OKX 官方" + environment.label() + " API 凭据。"
                : connected ? "已连接 OKX 官方" + environment.label() + "。" : "OKX " + environment.label() + "尚未连接，请检查凭据、权限和网络。");
        return result;
    }

    // Read-only batches. Finish every request before returning to the execution lock's caller.
    private JsonNode[] snapshotReads(String... paths) {
        try (var scope = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var reads = java.util.Arrays.stream(paths)
                    .map(path -> scope.submit(() -> privateRequest("GET", path, null))).toList();
            JsonNode[] result = new JsonNode[paths.length];
            for (int i = 0; i < paths.length; i++) result[i] = reads.get(i).get();
            return result;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable("账户读取已中断，请稍后重试。");
        } catch (java.util.concurrent.ExecutionException failure) {
            if (failure.getCause() instanceof RuntimeException cause) throw cause;
            throw unavailable("账户读取失败，请稍后重试。");
        }
    }

    public JsonNode state() {
        ObjectNode result = emptyState();
        if (!configured()) return result;
        try {
            readAccountConfiguration();
            JsonNode[] current = snapshotReads("/api/v5/account/balance?ccy=USDT",
                    "/api/v5/account/positions?instType=SWAP", "/api/v5/trade/orders-pending?instType=SWAP&limit=100");
            JsonNode balances = first(current[0], "账户余额");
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
            for (JsonNode item : current[1]) positions.add(position(item));
            Map<String, JsonNode> uniqueOrders = new LinkedHashMap<>();
            for (JsonNode item : current[2]) mergeSnapshotOrder(uniqueOrders, item);
            // Read history after pending orders so transitions cannot fall between the two reads.
            JsonNode[] recent = snapshotReads("/api/v5/trade/orders-history?instType=SWAP&limit=100",
                    "/api/v5/trade/fills?instType=SWAP&limit=100");
            for (JsonNode item : recent[0]) mergeSnapshotOrder(uniqueOrders, item);
            ArrayNode orders = (ArrayNode) result.path("orders");
            for (JsonNode item : uniqueOrders.values()) orders.add(normalizeOrder(item));
            ArrayNode trades = (ArrayNode) result.path("trades");
            for (JsonNode item : recent[1]) trades.add(trade(item));
            connected = true;
            result.set("connection", connection());
            result.put("orderCount", orders.size()).put("tradeCount", trades.size());
            result.put("snapshotLimit", 100);
            result.put("pendingLimitReached", current[2].size() >= 100)
                    .put("historyLimitReached", recent[0].size() >= 100)
                    .put("possiblyTruncated", current[2].size() >= 100 || recent[0].size() >= 100);
            result.put("snapshotNote", "展示最近 100 笔成交与最近挂单；策略执行按委托 ID 单独核对。未进入最近挂单的历史订单及无法判定的状态均不视为活动委托。");
            return result;
        } catch (RuntimeException exception) {
            connected = false;
            throw exception;
        }
    }

    OkxTradingEnvironment environment() {
        return environment;
    }

    String stableAccountId() {
        String value = accountUid;
        return value == null || value.isBlank() ? null : value;
    }

    BillBinding requireBillBinding() {
        if (!configured()) throw unavailable("尚未配置 OKX " + environment.label() + "只读账单凭证。");
        OkxRestAuthentication credentials;
        long revision;
        var read = accountLock.readLock();
        read.lock();
        try {
            credentials = authentication;
            revision = accountRevision;
        } finally {
            read.unlock();
        }
        JsonNode config;
        try {
            config = first(request("GET", "/api/v5/account/config", null, credentials, false), "账户配置");
        } catch (RuntimeException exception) {
            if (credentialsChanged(credentials, revision))
                throw new BillBindingPendingException("OKX " + environment.label()
                        + "账户身份待核对：读取配置失败且凭证已切换。");
            throw exception;
        }
        var write = accountLock.writeLock();
        write.lock();
        try {
            if (revision != accountRevision || credentials != authentication)
                throw new BillBindingPendingException("OKX " + environment.label() + "账户身份待核对：读取配置期间凭证已切换。");
            applyAccountConfiguration(config);
            if (accountUid == null)
                throw new BillBindingPendingException("OKX " + environment.label() + "账户身份待核对：未取得可信交易所 UID。");
            return new BillBinding(environment.name(), accountUid, credentials.credentialVersion(), revision);
        } finally {
            write.unlock();
        }
    }

    void requireBillBinding(BillBinding binding) {
        var lock = accountLock.readLock();
        lock.lock();
        try {
            requireBillBindingLocked(binding);
        } finally {
            lock.unlock();
        }
    }

    <T> T withBillBinding(BillBinding binding, Supplier<T> action) {
        var lock = accountLock.readLock();
        lock.lock();
        try {
            requireBillBindingLocked(binding);
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    private OkxRestAuthentication credentialsFor(BillBinding binding) {
        var lock = accountLock.readLock();
        lock.lock();
        try {
            requireBillBindingLocked(binding);
            return authentication;
        } finally {
            lock.unlock();
        }
    }

    private boolean credentialsChanged(OkxRestAuthentication credentials, long revision) {
        var lock = accountLock.readLock();
        lock.lock();
        try {
            return revision != accountRevision || credentials != authentication;
        } finally {
            lock.unlock();
        }
    }

    private void requireBillBindingLocked(BillBinding binding) {
        if (binding == null || !environment.name().equals(binding.environment())
                || !Objects.equals(accountUid, binding.uid())
                || accountRevision != binding.credentialRevision()
                || authentication == null
                || !authentication.credentialVersion().equals(binding.credentialVersion()))
            throw new BillBindingPendingException("OKX " + environment.label()
                    + "账户身份或凭证版本已变化，账单页待核对，未写入账本。");
    }

    /** Read-only balance and position snapshot used by the background equity sampler. */
    JsonNode equitySnapshot() {
        ObjectNode result = mapper.createObjectNode();
        result.put("connected", false);
        result.putNull("accountId");
        result.putNull("equityUsdt");
        result.put("valuationComplete", false);
        result.putNull("marginUsedUsdt");
        result.put("marginComplete", false);
        result.putNull("marginSource");
        result.putArray("positions");
        if (!configured()) return result;
        try {
            readAccountConfiguration();
            JsonNode[] current = snapshotReads("/api/v5/account/balance?ccy=USDT",
                    "/api/v5/account/positions?instType=SWAP");
            JsonNode balances = first(current[0], "账户余额");
            JsonNode currency = null;
            for (JsonNode detail : balances.path("details")) {
                if ("USDT".equals(detail.path("ccy").asText())) {
                    currency = detail;
                    break;
                }
            }
            BigDecimal equity = currency == null ? null : decimalOrNull(currency, "eq");
            BigDecimal margin = currency == null ? null : decimalOrNull(currency, "imr");
            result.put("connected", true);
            if (accountUid == null) result.putNull("accountId"); else result.put("accountId", accountUid);
            if (equity == null) result.putNull("equityUsdt"); else result.put("equityUsdt", equity);
            result.put("valuationComplete", equity != null);
            if (margin == null || margin.signum() < 0) {
                result.putNull("marginUsedUsdt");
                result.put("marginComplete", false);
                result.putNull("marginSource");
            } else {
                result.put("marginUsedUsdt", margin);
                result.put("marginComplete", true);
                result.put("marginSource", "OKX_BALANCE_USDT_IMR");
            }
            ArrayNode positions = (ArrayNode) result.path("positions");
            for (JsonNode item : current[1]) {
                ObjectNode position = positions.addObject()
                        .put("instId", item.path("instId").asText())
                        .put("posSide", item.path("posSide").asText())
                        .put("marginMode", item.path("mgnMode").asText());
                for (String field : List.of("imr", "mmr", "mgnRatio")) {
                    String target = switch (field) {
                        case "imr" -> "initialMarginUsdt";
                        case "mmr" -> "maintenanceMarginUsdt";
                        default -> "marginRatio";
                    };
                    BigDecimal value = decimalOrNull(item, field);
                    if (value == null) position.putNull(target); else position.put(target, value);
                }
            }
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
        for (String key : new String[]{"tickSz", "lotSz", "minSz", "ctVal", "ctMult"}) numeric(result, key, item, key);
        numeric(result, "maxLeverage", item, "lever");
        for (String key : new String[]{"ctValCcy", "settleCcy", "ctType", "state"}) result.put(key, item.path(key).asText());
        for (String key : new String[]{"tickSz", "lotSz", "minSz", "ctVal"})
            if (result.path(key).isNull() || result.path(key).decimalValue().signum() <= 0)
                throw upstream("OKX 合约规格缺少有效的最小数量、价格精度或合约面值。");
        if (!"USDT".equals(result.path("settleCcy").asText()) || !"linear".equals(result.path("ctType").asText()))
            throw bad("仅支持 OKX USDT 结算的线性永续合约。");
        instruments.put(instId, new CachedInstrument(result.deepCopy(), clock.instant().plusSeconds(3600)));
        return result;
    }

    /** Public spot constraints for reproducible research inputs; never reads account state. */
    public JsonNode spotInstrument(String rawInstId) {
        if (!QuantInstruments.spot(rawInstId)) throw bad("请选择有效的 OKX USDT 现货品种。");
        JsonNode item = first(request("GET", "/api/v5/public/instruments?instType=SPOT&instId=" + rawInstId,
                null, false, false), "现货规格");
        if (!rawInstId.equals(item.path("instId").asText()) || !"SPOT".equals(item.path("instType").asText()))
            throw upstream("OKX 返回的现货规格与请求不符。");
        ObjectNode result = mapper.createObjectNode().put("instId", rawInstId).put("instType", "SPOT");
        for (String key : new String[]{"tickSz", "lotSz", "minSz"}) numeric(result, key, item, key);
        for (String key : new String[]{"baseCcy", "quoteCcy", "state"}) result.put(key, item.path(key).asText());
        for (String key : new String[]{"tickSz", "lotSz", "minSz"}) {
            JsonNode value = result.path(key);
            if (!value.isNumber() || value.decimalValue().compareTo(new BigDecimal("0.00000001")) < 0
                    || value.decimalValue().compareTo(new BigDecimal("100000000")) > 0)
                throw upstream("OKX 现货规格缺少有效的价格精度、数量步长或最小下单量。");
        }
        if (!"USDT".equals(result.path("quoteCcy").asText()) || !"live".equals(result.path("state").asText()))
            throw upstream("所选 OKX 现货品种当前不可用。");
        return result;
    }

    JsonNode fundingHistory(String rawInstId, long start, long end) {
        String instId = symbol(rawInstId);
        var events = new java.util.TreeMap<Long, BigDecimal>();
        long cursor = end;
        long maximumInterval = Duration.ofHours(8).toMillis();
        try {
            for (int page = 0; page < 24 && cursor > start; page++) {
                if (page > 0) Thread.sleep(Duration.ofMillis(250));
                JsonNode rows = request("GET", "/api/v5/public/funding-rate-history?instId=" + instId
                        + "&after=" + cursor + "&limit=100", null, false, false);
                if (rows.isEmpty()) break;
                long oldest = cursor;
                for (JsonNode row : rows) {
                    long time = Long.parseLong(row.path("fundingTime").asText());
                    if (!instId.equals(row.path("instId").asText()) || time >= cursor || time <= 0 || time % 1000 != 0)
                        throw new IllegalArgumentException();
                    BigDecimal rate = new BigDecimal(row.path("realizedRate").asText());
                    if (rate.abs().compareTo(BigDecimal.ONE) >= 0 || events.putIfAbsent(time, rate) != null)
                        throw new IllegalArgumentException();
                    oldest = Math.min(oldest, time);
                }
                cursor = oldest;
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw unavailable("历史资金费读取已中断，请重试。");
        } catch (RuntimeException exception) {
            throw upstream("历史资金费暂不可用，请重试或选择仅交易成本。");
        }
        Long preceding = events.floorKey(start);
        if (preceding == null || start - preceding > maximumInterval || end - events.lastKey() > maximumInterval)
            throw fundingCoverageError();
        var result = mapper.createArrayNode();
        long prior = preceding;
        for (var event : events.tailMap(start, true).entrySet()) {
            if (event.getKey() - prior > maximumInterval) throw fundingCoverageError();
            result.addObject().put("time", event.getKey()).put("rate", event.getValue());
            prior = event.getKey();
        }
        return result;
    }

    private static ResponseStatusException fundingCoverageError() {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "历史资金费结算记录覆盖不足，请缩短回放或选择仅交易成本。");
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

    private void eventDemo() {
        if (environment != OkxTradingEnvironment.DEMO) throw bad("事件交易仅限模拟盘。");
    }
    JsonNode eventEntry(JsonNode intent) {
        eventDemo();
        return place(intent, "fok", true);
    }
    JsonNode eventAlgo(String client) {
        eventDemo();
        String key = clientId(client);
        JsonNode algo = first(privateRequest("GET", "/api/v5/trade/order-algo?algoClOrdId=" + key,null),"保护委托");
        if (!key.equals(algo.path("algoClOrdId").asText())) throw upstream("保护委托标识不符。");
        return algo;
    }
    JsonNode eventChild(String symbol, String id, String client) {
        eventDemo();
        if (!id.matches("[0-9]+")) throw bad("无效子订单");
        JsonNode row = first(privateRequest("GET","/api/v5/trade/order?instId="+symbol(symbol)+"&ordId="+id,null),"保护成交");
        if (!id.equals(row.path("ordId").asText()) || !symbol.equals(row.path("instId").asText())) throw upstream("保护成交归属不符。");
        return normalizeOrder(row).put("clientOrderId",client).put("eventChild",true);
    }
    void updateEventTarget(String symbol, String id, BigDecimal price) {
        eventDemo();
        first(request("POST","/api/v5/trade/amend-algos",mapper.createObjectNode().put("instId",symbol(symbol))
                .put("algoClOrdId",clientId(id)).put("newTpTriggerPx",price.toPlainString()).put("newTpOrdPx","-1"),true,true),"更新止盈");
    }
    void cancelEventAlgo(String symbol, String id) {
        eventDemo();
        if (!id.matches("[0-9]+")) throw bad("无效保护委托");
        var rows = mapper.createArrayNode();
        rows.addObject().put("instId",symbol(symbol)).put("algoId",id);
        first(request("POST","/api/v5/trade/cancel-algos",rows,true,true),"撤销保护");
    }

    public JsonNode place(JsonNode intent) {
        return place(intent, false);
    }

    public JsonNode placeProtectiveClose(JsonNode intent) {
        return place(intent, "ioc", false);
    }

    JsonNode placeDriftEntry(JsonNode intent) {
        eventDemo();
        return place(intent, "fok", false);
    }

    private JsonNode place(JsonNode intent, boolean protective) {
        return place(intent, protective ? "ioc" : "post_only", false);
    }
    private JsonNode place(JsonNode intent, String orderType, boolean event) {
        requireConfigured();
        if (intent == null || !intent.isObject()) throw bad("委托参数必须是 JSON 对象。");
        String instId = symbol(intent.path("instId").asText());
        String clOrdId = clientId(intent.path("clientOrderId").asText());
        String direction = intent.path("direction").asText();
        String type = intent.path("type").asText();
        String offset = intent.path("offset").asText();
        if (intent.has("exchangeReduceOnly") && !intent.path("exchangeReduceOnly").isBoolean()) throw bad("exchangeReduceOnly 必须是布尔值。");
        boolean reduceOnly = "CLOSE".equals(offset);
        String posSide = intent.path("posSide").asText("net");
        boolean hedge = environment == OkxTradingEnvironment.DEMO && !"net".equals(posSide);
        if (!"net".equals(posSide) && (!hedge || !posSide.equals(("LONG".equals(direction) != reduceOnly) ? "long" : "short")))
            throw bad("模拟委托的方向与持仓侧不一致。");
        if ("ioc".equals(orderType) && !reduceOnly) throw bad("保护平仓只接受只减仓委托。");
        if ("fok".equals(orderType) && reduceOnly) throw bad("入场 IOC/FOK 委托方向无效。");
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
                    || !posSide.equals(existing.path("posSide").asText("net"))
                    || (reduceOnly != existing.path("reduceOnly").asBoolean())
                    || !orderType.equals(existing.path("exchangeOrderType").asText()))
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
        readAccountConfiguration();
        if (environment == OkxTradingEnvironment.REAL ? !"2".equals(accountLevel) : !Set.of("2", "3").contains(accountLevel))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先在 OKX 官方" + environment.label() + "切换为支持逐仓永续合约的账户模式。");
        if (!(hedge ? "long_short_mode" : "net_mode").equals(positionMode))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "委托与 OKX 持仓模式不一致，禁止发送。");
        if (environment == OkxTradingEnvironment.REAL && !tradePermission) throw bad("实盘 API Key 缺少交易权限。");
        ObjectNode body = mapper.createObjectNode().put("instId", instId).put("tdMode", MARGIN_MODE)
                .put("posSide", posSide).put("side", "LONG".equals(direction) ? "buy" : "sell")
                .put("ordType", orderType).put("px", price.stripTrailingZeros().toPlainString())
                .put("sz", volume.stripTrailingZeros().toPlainString()).put("clOrdId", clOrdId);
        if (!hedge) body.put("reduceOnly", reduceOnly);
        if ("fok".equals(orderType)) {
            if (!clock.instant().plusSeconds(5).isBefore(Instant.parse(intent.path("entryDeadline").asText()))) throw bad("确认后的开盘窗口已结束。");
            body.put("stpMode","cancel_taker");
        }
        if (event) {
            body.putArray("attachAlgoOrds").addObject()
                    .put("attachAlgoClOrdId",clientId(intent.path("protectionId").asText()))
                    .put("slTriggerPx",positive(intent.path("stopPrice"),"止损价").toPlainString()).put("slOrdPx","-1")
                    .put("tpTriggerPx",positive(intent.path("targetPrice"),"止盈价").toPlainString()).put("tpOrdPx","-1");
        }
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

    private void readAccountConfiguration() {
        OkxRestAuthentication credentials;
        long revision;
        var read = accountLock.readLock();
        read.lock();
        try {
            credentials = authentication;
            revision = accountRevision;
        } finally {
            read.unlock();
        }
        JsonNode config;
        try {
            config = first(request("GET", "/api/v5/account/config", null, credentials, false), "账户配置");
        } catch (RuntimeException exception) {
            if (credentialsChanged(credentials, revision))
                throw new BillBindingPendingException("OKX " + environment.label()
                        + "账户身份待核对：读取配置失败且凭证已切换。");
            throw exception;
        }
        var write = accountLock.writeLock();
        write.lock();
        try {
            if (revision != accountRevision || credentials != authentication)
                throw new BillBindingPendingException("OKX " + environment.label() + "账户身份待核对：读取配置期间凭证已切换。");
            applyAccountConfiguration(config);
        } finally {
            write.unlock();
        }
    }

    private void applyAccountConfiguration(JsonNode config) {
        positionMode = config.path("posMode").asText("");
        accountLevel = config.path("acctLv").asText("");
        tradePermission = java.util.Arrays.asList(config.path("perm").asText("").split(",")).contains("trade");
        String uid = config.path("uid").asText("");
        accountUid = uid.matches("[A-Za-z0-9_-]{1,64}") ? uid : null;
    }

    private boolean terminal(JsonNode order) { return Set.of("ALLTRADED", "CANCELLED").contains(order.path("status").asText()); }

    private void mergeSnapshotOrder(Map<String, JsonNode> orders, JsonNode item) {
        String id = item.path("ordId").asText();
        if (id.isBlank() || !id.matches("[0-9]+")) throw upstream("OKX 订单缺少可信交易所编号。");
        String instId = item.path("instId").asText();
        if (instId.isBlank()) throw upstream("OKX 订单缺少合约。");
        String key = instId + "/" + id;
        JsonNode previous = orders.get(key);
        if (previous == null) {
            String otherScope = orders.entrySet().stream()
                    .filter(entry -> !entry.getKey().equals(key) && entry.getKey().endsWith("/" + id))
                    .map(Map.Entry::getKey).findFirst().orElse(null);
            if (otherScope != null) {
                markScopeConflict(orders, otherScope);
                markScopeConflict(orders, key, item);
                return;
            }
            orders.put(key, item);
            return;
        }
        orders.put(key, reconcileSnapshotOrders(previous, item));
    }

    private void markScopeConflict(Map<String, JsonNode> orders, String key) {
        JsonNode existing = orders.get(key);
        if (existing != null) orders.put(key, markConflict(existing, "SAME_ORDER_ID_DIFFERENT_SCOPE"));
    }

    private void markScopeConflict(Map<String, JsonNode> orders, String key, JsonNode incoming) {
        orders.put(key, markConflict(incoming, "SAME_ORDER_ID_DIFFERENT_SCOPE"));
    }

    private JsonNode markConflict(JsonNode order, String reason) {
        ObjectNode conflict = order.deepCopy();
        conflict.put("state", "needs_reconciliation");
        conflict.put("status", "NEEDS_RECONCILIATION");
        conflict.put("conflictReason", reason);
        return conflict;
    }

    private JsonNode reconcileSnapshotOrders(JsonNode previous, JsonNode incoming) {
        if (previous.equals(incoming)) return previous;
        if (orderTime(previous, "uTime") == null || orderTime(incoming, "uTime") == null)
            return markConflict(previous, "MISSING_UPDATE_TIME");
        JsonNode selected = newerSnapshotOrder(previous, incoming);
        JsonNode rejected = selected == previous ? incoming : previous;
        if (orderFactsConflict(selected, rejected)) return markConflict(selected, "CONTRADICTORY_ORDER_STATE");
        return selected;
    }

    private JsonNode newerSnapshotOrder(JsonNode first, JsonNode second) {
        Long firstTime = orderTime(first, "uTime");
        Long secondTime = orderTime(second, "uTime");
        if (firstTime == null || secondTime == null || firstTime.equals(secondTime)) return first;
        return secondTime > firstTime ? second : first;
    }

    private Long orderTime(JsonNode order, String field) {
        String value = order.path(field).asText();
        if (!value.matches("[0-9]{1,19}")) return null;
        try { return Long.parseLong(value); }
        catch (NumberFormatException exception) { return null; }
    }

    private boolean orderFactsConflict(JsonNode selected, JsonNode rejected) {
        String selectedStatus = snapshotStatus(selected);
        String rejectedStatus = snapshotStatus(rejected);
        if ("NEEDS_RECONCILIATION".equals(selectedStatus) || "NEEDS_RECONCILIATION".equals(rejectedStatus)) return true;
        String selectedClient = selected.path("clOrdId").asText();
        String rejectedClient = rejected.path("clOrdId").asText();
        if (!selectedClient.isBlank() && !rejectedClient.isBlank() && !selectedClient.equals(rejectedClient)) return true;
        for (String field : new String[]{"side", "ordType"}) {
            String selectedValue = selected.path(field).asText();
            String rejectedValue = rejected.path(field).asText();
            if (!selectedValue.isBlank() && !rejectedValue.isBlank() && !selectedValue.equals(rejectedValue)) return true;
        }
        BigDecimal selectedSize = decimalOrNull(selected, "sz");
        BigDecimal rejectedSize = decimalOrNull(rejected, "sz");
        if (selectedSize != null && rejectedSize != null && selectedSize.compareTo(rejectedSize) != 0) return true;
        if (selectedSize == null && !selected.path("sz").asText("").isBlank()) return true;
        if (rejectedSize == null && !rejected.path("sz").asText("").isBlank()) return true;
        BigDecimal selectedFilled = decimalOrNull(selected, "accFillSz");
        BigDecimal rejectedFilled = decimalOrNull(rejected, "accFillSz");
        if (selectedFilled != null && rejectedFilled != null && selectedFilled.compareTo(rejectedFilled) < 0) return true;
        if (selectedStatus.equals(rejectedStatus)) return false;
        if ("PARTTRADED".equals(selectedStatus) && "NOTTRADED".equals(rejectedStatus)) {
            return selectedFilled == null || selectedFilled.signum() <= 0
                    || rejectedFilled != null && selectedFilled.compareTo(rejectedFilled) <= 0;
        }
        if (Set.of("ALLTRADED", "CANCELLED").contains(selectedStatus)
                && Set.of("NOTTRADED", "PARTTRADED").contains(rejectedStatus)) {
            if ("CANCELLED".equals(selectedStatus)
                    && "NOTTRADED".equals(rejectedStatus)
                    && (selectedFilled == null || selectedFilled.signum() == 0)
                    && (rejectedFilled == null || rejectedFilled.signum() == 0)) return false;
            if (selectedFilled == null || selectedFilled.signum() <= 0) return true;
            if (rejectedFilled != null && selectedFilled.compareTo(rejectedFilled) < 0) return true;
            if (rejectedFilled == null && "PARTTRADED".equals(rejectedStatus)) return true;
            if ("ALLTRADED".equals(selectedStatus)) {
                BigDecimal volume = decimalOrNull(selected, "sz");
                if (volume == null || selectedFilled.compareTo(volume) < 0) return true;
            }
            return false;
        }
        if (Set.of("ALLTRADED", "CANCELLED").contains(rejectedStatus)
                && Set.of("NOTTRADED", "PARTTRADED").contains(selectedStatus)) return true;
        return true;
    }

    private String snapshotStatus(JsonNode order) {
        if (order.path("status").isTextual()) return order.path("status").asText();
        return switch (order.path("state").asText()) {
            case "live" -> "NOTTRADED";
            case "partially_filled" -> "PARTTRADED";
            case "filled" -> "ALLTRADED";
            case "canceled", "mmp_canceled" -> "CANCELLED";
            default -> "";
        };
    }

    private JsonNode privateRequest(String method, String path, JsonNode body) { return request(method, path, body, true, false); }

    private JsonNode request(String method, String path, JsonNode body, boolean authenticated, boolean expiring) {
        if (authenticated) requireConfigured();
        return request(method, path, body, authenticated ? authentication : null, expiring);
    }

    CredentialCheck verifyCredentials(OkxRestAuthentication candidate) {
        JsonNode config = first(request("GET", "/api/v5/account/config", null, candidate, false), "账户配置");
        List<String> permissions = java.util.Arrays.stream(config.path("perm").asText("").split(","))
                .map(String::trim).filter(value -> value.matches("[a-z_]{1,32}")).distinct().sorted().toList();
        return new CredentialCheck(true, permissions, permissions.contains("trade"),
                config.path("acctLv").asText(""), config.path("posMode").asText(""),
                candidate.hint(), clock.instant());
    }

    CredentialCheck inspectCredentials() {
        if (!configured()) throw bad("尚未配置 OKX 官方" + environment.label() + " API 凭据。");
        return verifyCredentials(authentication);
    }

    private JsonNode request(String method, String path, JsonNode body, OkxRestAuthentication credentials, boolean expiring) {
        boolean authenticated = credentials != null;
        try {
            String serialized = body == null ? "" : mapper.writeValueAsString(body);
            HttpRequest.Builder builder = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(12))
                    .header("Accept", "application/json").header("Content-Type", "application/json");
            if (environment == OkxTradingEnvironment.DEMO) builder.header("x-simulated-trading", "1");
            if (authenticated) credentials.sign(builder, clock.instant(), method, path, serialized);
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
            throw unavailable(authenticated ? "OKX " + environment.label() + "请求已中断，请稍后重试。" : "OKX 公开行情请求已中断，请稍后重试。");
        } catch (IOException exception) {
            if ("GET".equals(method)) throw new TransientReadException("OKX 网络读取暂时失败，等待自动重试。");
            throw unavailable("无法连接 OKX 官方" + environment.label() + "，请检查网络、API 域名和凭据配置。");
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            throw unavailable(authenticated ? "无法连接 OKX 官方" + environment.label() + "，请检查网络、API 域名和凭据配置。"
                    : "无法读取 OKX 公开合约行情，请检查公共行情连接后重试。");
        }
    }

    private ObjectNode emptyState() {
        ObjectNode result = mapper.createObjectNode().put("gatewayName", environment.gatewayName());
        ObjectNode account = result.putObject("account").put("accountId", environment.gatewayName()).put("currency", "USDT").put("valuationComplete", false);
        for (String key : new String[]{"initialBalance", "balance", "available", "equity", "frozen", "unrealizedPnl", "realizedPnl", "fees", "totalEquityUsd"}) account.putNull(key);
        result.putArray("positions"); result.putArray("orders"); result.putArray("trades");
        result.putNull("feeRate"); result.put("orderCount", 0).put("tradeCount", 0);
        result.set("connection", connection());
        return result;
    }

    private ObjectNode position(JsonNode item) {
        ObjectNode result = mapper.createObjectNode().put("instId", item.path("instId").asText())
                .put("posSide", item.path("posSide").asText()).put("gatewayName", environment.gatewayName())
                .put("marginMode", item.path("mgnMode").asText());
        numeric(result, "volume", item, "pos"); numeric(result, "available", item, "availPos");
        if (environment == OkxTradingEnvironment.DEMO && "short".equals(item.path("posSide").asText())
                && result.path("volume").isNumber())
            result.put("volume", result.path("volume").decimalValue().abs().negate());
        numeric(result, "averagePrice", item, "avgPx"); numeric(result, "lastPrice", item, "markPx");
        numeric(result, "unrealizedPnl", item, "upl"); timestamp(result, "quoteTime", item, "uTime");
        result.putNull("frozen"); result.putNull("marketValue");
        return result;
    }

    private ObjectNode normalizeOrder(JsonNode item) {
        String state = item.path("state").asText();
        if ("needs_reconciliation".equals(state)) state = item.path("status").asText();
        String status = switch (state) {
            case "NEEDS_RECONCILIATION" -> "NEEDS_RECONCILIATION";
            case "live" -> "NOTTRADED"; case "partially_filled" -> "PARTTRADED";
            case "filled" -> "ALLTRADED"; case "canceled", "mmp_canceled" -> "CANCELLED";
            default -> throw upstream("OKX 委托状态无法识别，请重新同步。");
        };
        ObjectNode result = mapper.createObjectNode().put("orderId", item.path("ordId").asText())
                .put("clientOrderId", restoreClientId(item.path("clOrdId").asText()))
                .put("instId", item.path("instId").asText()).put("direction", side(item.path("side").asText()))
                .put("type", "market".equals(item.path("ordType").asText()) ? "MARKET" : "LIMIT")
                .put("postOnly", "post_only".equals(item.path("ordType").asText()))
                .put("exchangeOrderType", item.path("ordType").asText())
                .put("status", status).put("offset", "NONE").put("gatewayName", environment.gatewayName())
                .put("reduceOnly", item.path("reduceOnly").asBoolean())
                .put("marginMode", item.path("tdMode").asText());
        String posSide = item.path("posSide").asText("net");
        result.put("posSide", posSide);
        if (environment == OkxTradingEnvironment.DEMO && Set.of("long","short").contains(posSide)) {
            boolean close = "long".equals(posSide) != "buy".equals(item.path("side").asText());
            result.put("offset", close ? "CLOSE" : "OPEN").put("reduceOnly",close);
        }
        numeric(result, "price", item, presentNumber(item, "px") ? "px" : "avgPx");
        numeric(result, "averageFillPrice", item, "avgPx");
        if (item.path("attachAlgoOrds").isArray()) result.set("attachments",item.path("attachAlgoOrds"));
        if (item.hasNonNull("conflictReason")) result.put("conflictReason", item.path("conflictReason").asText());
        numeric(result, "volume", item, "sz"); numeric(result, "traded", item, "accFillSz");
        numeric(result, "fee", item, "fee"); result.put("feeCcy", item.path("feeCcy").asText());
        timestamp(result, "createdAt", item, "cTime"); timestamp(result, "updatedAt", item, "uTime");
        return result;
    }

    private ObjectNode trade(JsonNode item) {
        String exchangeTradeId = item.path("tradeId").asText();
        String billId = item.path("billId").asText("");
        ObjectNode result = mapper.createObjectNode().put("tradeId", item.path("instId").asText() + ":" + exchangeTradeId)
                .put("exchangeTradeId", exchangeTradeId)
                .put("billId", billId.isBlank() ? null : billId)
                .put("orderId", item.path("ordId").asText()).put("clientOrderId", restoreClientId(item.path("clOrdId").asText()))
                .put("instId", item.path("instId").asText()).put("direction", side(item.path("side").asText()))
                .put("side", item.path("side").asText().toUpperCase())
                .put("posSide", item.path("posSide").asText("net").toUpperCase())
                .put("feeCcy", item.path("feeCcy").asText()).put("gatewayName", environment.gatewayName());
        numeric(result, "price", item, "fillPx"); numeric(result, "volume", item, "fillSz"); numeric(result, "fee", item, "fee");
        numeric(result, "realizedPnl", item, "fillPnl"); result.putNull("notional");
        timestamp(result, "datetime", item, item.path("fillTime").asText().isBlank() ? "ts" : "fillTime");
        timestamp(result, "exchangeTs", item, "ts");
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
    private BigDecimal decimalOrNull(JsonNode source, String field) {
        String raw = source.path(field).asText("");
        if (raw.isBlank()) return null;
        try { return new BigDecimal(raw); }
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
        if (!configured()) throw unavailable("请先在后端配置 OKX_" + environment.name() + "_API_KEY、OKX_" + environment.name() + "_SECRET_KEY 和 OKX_" + environment.name() + "_PASSPHRASE " + environment.label() + "凭据。");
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
        if ("51603".equals(code)) return new ResponseStatusException(HttpStatus.NOT_FOUND, "OKX " + environment.label() + "不存在该委托（51603）。");
        if (code.startsWith("501")) return new com.stockvision.common.TransientReadException("OKX " + environment.label() + "认证失败，暂停新交易；请检查密钥、交易权限及服务器时间（" + code + "）。");
        if ("50011".equals(code)) return new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "OKX 请求频率过高，请稍后重试（50011）。");
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "OKX " + environment.label() + "拒绝请求，错误代码 " + code + "。请检查账户模式、保证金和委托参数。");
    }
    private ResponseStatusException bad(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
    private ResponseStatusException upstream(String message) { return new ResponseStatusException(HttpStatus.BAD_GATEWAY, message); }
    private ResponseStatusException unavailable(String message) { return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message); }
    private record CachedInstrument(JsonNode data, Instant expiry) { }
}
