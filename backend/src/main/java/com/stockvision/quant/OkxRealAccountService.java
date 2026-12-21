package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Authenticated production account reads, isolated from the demo execution gateway. */
@Service
public class OkxRealAccountService {
    private static final URI ORIGIN = URI.create("https://openapi.okx.com");
    private static final Duration CACHE_TIME = Duration.ofSeconds(10);
    private final ObjectMapper mapper;
    private final HttpClient client;
    private final URI origin;
    private OkxRestAuthentication authentication;
    private final Clock clock;
    private Snapshot cached;
    private Instant checkedAt;

    @Autowired
    OkxRealAccountService(ObjectMapper mapper, @Value("${OKX_REAL_API_KEY:}") String apiKey,
            @Value("${OKX_REAL_SECRET_KEY:}") String secretKey, @Value("${OKX_REAL_PASSPHRASE:}") String passphrase,
            @Value("${OKX_REAL_HTTP_PROXY:}") String proxyUrl) {
        this(mapper, privateClient(proxyUrl), ORIGIN, new OkxRestAuthentication(apiKey, secretKey, passphrase), Clock.systemUTC());
    }

    OkxRealAccountService(ObjectMapper mapper, HttpClient client, URI origin, OkxRestAuthentication authentication, Clock clock) {
        this.mapper = mapper;
        this.client = client;
        this.origin = origin;
        this.authentication = authentication;
        this.clock = clock;
    }

    private static HttpClient privateClient(String proxyUrl) {
        Proxy proxy = OkxMarketConfiguration.parseHttpProxy(proxyUrl);
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER)
                .proxy(ProxySelector.of(proxy == null ? null : (InetSocketAddress) proxy.address())).build();
    }

    synchronized void replaceAuthentication(OkxRestAuthentication replacement) {
        authentication = replacement;
        cached = null;
        checkedAt = null;
    }

    public synchronized Snapshot snapshot() {
        if (!authentication.configured()) return unavailable(false, "尚未配置 OKX 实盘凭证。");
        if (cached != null && clock.instant().isBefore(checkedAt.plus(CACHE_TIME))) return cached;
        try {
            var config = first(read("/api/v5/account/config"));
            var balance = first(read("/api/v5/account/balance?ccy=USDT"));
            JsonNode usdt = mapper.missingNode();
            for (var row : balance.path("details")) if ("USDT".equals(row.path("ccy").asText())) usdt = row;
            var positions = new ArrayList<Position>();
            for (var row : read("/api/v5/account/positions?instType=SWAP")) {
                BigDecimal size = number(row, "pos");
                if (size == null || size.signum() == 0) continue;
                String side = row.path("posSide").asText();
                String direction = "long".equals(side) || !"short".equals(side) && size.signum() > 0 ? "LONG" : "SHORT";
                positions.add(new Position(row.path("instId").asText(), row.path("mgnMode").asText(), direction, size.abs(),
                        number(row, "avgPx"), number(row, "upl"), number(row, "lever")));
            }
            int openOrders = read("/api/v5/trade/orders-pending?instType=SWAP&limit=100").size();
            var account = new Account(number(balance, "totalEq"), number(usdt, "eq"), number(usdt, "availEq", "availBal"),
                    number(usdt, "upl"), config.path("posMode").asText());
            cached = new Snapshot("REAL", true, true, "OKX 实盘账户已连接。", clock.instant(), account,
                    List.copyOf(positions), openOrders);
        } catch (ReadFailure failure) {
            cached = unavailable(true, failure.getMessage());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return unavailable(true, "实盘请求已中断，请稍后重试。");
        } catch (IOException | GeneralSecurityException | IllegalArgumentException exception) {
            cached = unavailable(true, "实盘账户数据暂时不可用，请检查连接或凭证。");
        }
        checkedAt = clock.instant();
        return cached;
    }

    private JsonNode read(String path) throws IOException, InterruptedException, GeneralSecurityException {
        var request = HttpRequest.newBuilder(origin.resolve(path)).timeout(Duration.ofSeconds(6))
                .header("Accept", "application/json").GET();
        authentication.sign(request, clock.instant(), "GET", path, "");
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 300 && response.statusCode() < 400) throw new ReadFailure("实盘接口返回重定向。");
        JsonNode result = mapper.readTree(response.body());
        if (result == null || !result.isObject()) throw new ReadFailure("实盘接口响应无效。");
        String code = result.path("code").asText();
        if (!"0".equals(code) || response.statusCode() != 200) {
            throw new ReadFailure(switch (code) {
                case "50101" -> "API Key 与 OKX 实盘环境不匹配（50101）。";
                case "50110" -> "OKX 拒绝了服务端出口 IP（50110）。";
                case "50105", "50111", "50113", "50119" -> "OKX 未接受实盘凭证（" + code + "）。";
                case "50120" -> "实盘 API Key 缺少账户读取权限（50120）。";
                default -> "OKX 实盘接口暂时不可用。";
            });
        }
        if (!result.path("data").isArray()) throw new ReadFailure("实盘接口响应不完整。");
        return result.path("data");
    }

    private static JsonNode first(JsonNode rows) {
        if (rows.isEmpty() || !rows.get(0).isObject()) throw new ReadFailure("实盘接口没有返回账户数据。");
        return rows.get(0);
    }

    private static BigDecimal number(JsonNode row, String key) {
        return number(row, key, key);
    }

    private static BigDecimal number(JsonNode row, String key, String fallback) {
        String value = row.path(key).asText("");
        if (value.isBlank()) value = row.path(fallback).asText("");
        return value.isBlank() ? null : new BigDecimal(value);
    }

    private static Snapshot unavailable(boolean configured, String message) {
        return new Snapshot("REAL", configured, false, message, null, null, List.of(), null);
    }

    public record Snapshot(String environment, boolean configured, boolean connected, String message, Instant asOf,
                           Account account, List<Position> positions, Integer openOrders) {}
    public record Account(BigDecimal totalEquityUsd, BigDecimal equityUsdt, BigDecimal availableUsdt,
                          BigDecimal unrealizedPnlUsdt, String positionMode) {}
    public record Position(String instId, String marginMode, String direction, BigDecimal size, BigDecimal averagePrice,
                           BigDecimal unrealizedPnl, BigDecimal leverage) {}

    private static final class ReadFailure extends RuntimeException {
        ReadFailure(String message) { super(message); }
    }
}
