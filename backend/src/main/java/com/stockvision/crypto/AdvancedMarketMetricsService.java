package com.stockvision.crypto;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class AdvancedMarketMetricsService {
    private static final Map<String, String> COINS = Map.of("BTC-USDT", "BTC", "ETH-USDT", "ETH",
            "BTC-USDT-SWAP", "BTC", "ETH-USDT-SWAP", "ETH");
    private static final String SCOPE = "Coinalyze 覆盖交易所与合约的全部币种公开强平汇总";
    private static final String WARNING = "公开页面数值经过取整，仅覆盖来源支持的 COIN/USD、COIN/USDT、COIN/BUSD 合约；部分交易所强平推送不完整，不能视为无遗漏的全市场总量。来源未提供数据更新时间，以下时间仅表示本系统读取时间。";
    private final CoinalyzePublicClient client;
    private final Clock clock;
    // One market aggregate is shared across every supported instrument.
    private final Object lock = new Object();
    private Cached cached;
    private final Object referenceLock = new Object();
    private CachedReference referenceCache;
    private static final String REFERENCE_WARNING = "BTC 独立口径参考：分子为固定核心场所的 BTC 永续未平仓量，分母为来源地址映射覆盖的交易所储备，覆盖范围不同；储备由链上锚点与净流量重建，不能与同范围标准 ELR 直接比较，也不是平均交易杠杆倍数。ETH 页面同样展示 BTC 背景参考，不代表 ETH ELR。";
    private static final String CANONICAL_REASON = "暂未取得无需订阅且提供同范围交易所储备的标准 ELR 来源；ETH 的标准 ELR 仍不可用。";

    @Autowired public AdvancedMarketMetricsService(CoinalyzePublicClient client) { this(client, Clock.systemUTC()); }
    AdvancedMarketMetricsService(CoinalyzePublicClient client, Clock clock) { this.client = client; this.clock = clock; }

    public AdvancedMarketMetrics getMetrics(String rawInstId) {
        String instId = rawInstId == null ? "" : rawInstId.trim().toUpperCase(Locale.ROOT);
        if (!COINS.containsKey(instId)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "高级市场指标仅支持 BTC、ETH 的 USDT 现货及永续合约。");
        var elr = bitcoinReference();
        var global = liquidations();
        return new AdvancedMarketMetrics(instId, COINS.get(instId), clock.instant().toString(), elr, global);
    }

    private AdvancedMarketMetrics.Elr bitcoinReference() {
        synchronized (referenceLock) {
            Instant now = clock.instant();
            if (referenceCache != null && now.isBefore(referenceCache.expiresAt())
                    && (referenceCache.value().observedAt() == null || referenceFresh(referenceCache.value(), now))) return referenceCache.value();
            try {
                Reference reference = parseReference(client.getBitcoinReferencePage(), clock.instant());
                String observed = clock.instant().toString();
                var value = referenceValue("REFERENCE", reference, observed, CANONICAL_REASON);
                referenceCache = new CachedReference(value, clock.instant().plusSeconds(600));
                return value;
            } catch (RuntimeException exception) {
                now = clock.instant();
                AdvancedMarketMetrics.Elr value;
                if (referenceCache != null && referenceCache.value().observedAt() != null && referenceFresh(referenceCache.value(), now)
                        && !Instant.parse(referenceCache.value().observedAt()).isBefore(now.minusSeconds(1800))) {
                    var old = referenceCache.value();
                    value = new AdvancedMarketMetrics.Elr("STALE", old.canonicalStatus(), old.asset(), old.value(), old.unit(),
                            old.openInterestBtc(), old.reserveBtc(), old.dataDate(), old.asOf(), old.buildAt(), old.source(), old.sourceUrl(),
                            old.scope(), old.venueCoverage(), old.reserveCoverage(), old.observedAt(), old.sourceUpdatedAt(),
                            old.warning(), "免费 BTC 参考来源暂不可用，保留最近一次已验证结果；" + CANONICAL_REASON);
                } else value = referenceValue("UNAVAILABLE", null, null, "免费 BTC 参考来源暂不可用；" + CANONICAL_REASON);
                referenceCache = new CachedReference(value, now.plusSeconds(30));
                return value;
            }
        }
    }

    private AdvancedMarketMetrics.GlobalLiquidations liquidations() {
        synchronized (lock) {
            Instant now = clock.instant();
            if (cached != null && now.isBefore(cached.expiresAt())
                    && (cached.value().observedAt() == null || age(cached.value(), now) <= 300)) return cached.value();
            try {
                Totals totals = parse(client.getLiquidationsPage());
                Instant observed = clock.instant();
                var value = value("READY", totals.total(), totals.longs(), totals.shorts(), observed.toString(), null);
                cached = new Cached(value, observed.plusSeconds(60));
                return value;
            } catch (RuntimeException exception) {
                // Only a recent actual successful read may survive a failed refresh, clearly marked stale.
                String reason = "免费公开强平统计暂不可用，请稍后重试。";
                AdvancedMarketMetrics.GlobalLiquidations value;
                now = clock.instant();
                if (cached != null && cached.value().observedAt() != null && age(cached.value(), now) <= 300) {
                    var previous = cached.value();
                    value = value("STALE", previous.totalUsd(), previous.longUsd(), previous.shortUsd(), previous.observedAt(), reason);
                } else value = value("UNAVAILABLE", null, null, null, null, reason);
                cached = new Cached(value, now.plusSeconds(30));
                return value;
            }
        }
    }

    static Totals parse(String html) {
        String text = publicText(html);
        var heading = Pattern.compile("(?is)<h1\\b[^>]*>(.*?)</h1>").matcher(html);
        if (!heading.find() || !"All coins".equals(publicText(heading.group(1)))
                || !text.contains("Contract Type All: Perpetual: Future:")) throw new IllegalArgumentException();
        int start = text.indexOf("Liquidations Statistics:");
        int end = text.indexOf("Liqudations per Exchange", start);
        if (start < 0 || end <= start || end - start > 5_000) throw new IllegalArgumentException();
        String statistics = text.substring(start, end);
        Amount total = amount(statistics, "Liquidations 24H"), longs = amount(statistics, "Long Liqs. 24H"), shorts = amount(statistics, "Short Liqs. 24H");
        BigDecimal tolerance = total.resolution().add(longs.resolution()).add(shorts.resolution()).divide(BigDecimal.valueOf(2));
        if (total.value().subtract(longs.value().add(shorts.value())).abs().compareTo(tolerance) > 0) throw new IllegalArgumentException();
        return new Totals(total.value(), longs.value(), shorts.value());
    }

    static Reference parseReference(String html, Instant now) {
        String text = publicText(html);
        var headline = Pattern.compile("([0-9]+\\.[0-9]{1,8}) bets per coin on exchanges.*?core venues, the same ([0-9]{1,2}) all the way: ([A-Za-z0-9 ,.-]+) on ([A-Za-z]{3}-[0-9]{2} [0-9]{4}), the last day in this build").matcher(text);
        var inputs = Pattern.compile("On ([A-Za-z]{3}-[0-9]{2} [0-9]{4}) there were ([0-9]{1,3}(?:,[0-9]{3})*|[0-9]{1,15}) BTC of open bets on the ([0-9]{1,2}) core venues against ([0-9]{1,3}(?:,[0-9]{3})*|[0-9]{1,15}) BTC sitting on the exchanges our map covers: ([0-9]+\\.[0-9]{1,8}) bets per coin").matcher(text);
        var build = Pattern.compile("numbers above come from the last build, ([A-Za-z]{3}-[0-9]{2} [0-9]{4} [0-9]{2}:[0-9]{2})Z").matcher(text);
        var coverage = Pattern.compile("our address map holds ([0-9]{1,3}) entities").matcher(text);
        if (!headline.find() || !inputs.find() || !build.find() || !coverage.find()) throw new IllegalArgumentException();
        BigDecimal ratio = new BigDecimal(headline.group(1)), stated = new BigDecimal(inputs.group(5));
        BigDecimal interest = new BigDecimal(inputs.group(2).replace(",", "")), reserve = new BigDecimal(inputs.group(4).replace(",", ""));
        if (!headline.group(2).equals(inputs.group(3)) || !headline.group(4).equals(inputs.group(1)) || ratio.compareTo(stated) != 0
                || reserve.signum() <= 0 || interest.signum() <= 0 || ratio.signum() <= 0
                || ratio.compareTo(new BigDecimal("100")) > 0 || interest.precision() > 15 || reserve.precision() > 15
                || ratio.subtract(interest.divide(reserve, 12, RoundingMode.HALF_UP)).abs().compareTo(new BigDecimal("0.00001")) > 0) throw new IllegalArgumentException();
        LocalDate date = LocalDate.parse(inputs.group(1), DateTimeFormatter.ofPattern("MMM-dd uuuu", Locale.ENGLISH));
        Instant asOf = date.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC);
        Instant built = LocalDateTime.parse(build.group(1), DateTimeFormatter.ofPattern("MMM-dd uuuu HH:mm", Locale.ENGLISH)).toInstant(ZoneOffset.UTC);
        if (asOf.isAfter(now) || asOf.isBefore(now.minusSeconds(3 * 86_400L)) || built.isAfter(now.plusSeconds(300))
                || built.isBefore(asOf) || built.isBefore(now.minusSeconds(2 * 86_400L))) throw new IllegalArgumentException();
        String venueCoverage = headline.group(2) + " 个固定核心场所：" + headline.group(3).trim();
        String reserveCoverage = "来源自建 " + coverage.group(1) + " 家交易所实体地址映射；链上储备锚点结合净流量滚动重建，覆盖不完全。";
        return new Reference(ratio, interest, reserve, date.toString(), asOf, built, venueCoverage, reserveCoverage);
    }

    private static String publicText(String html) {
        if (html == null || html.length() > CoinalyzePublicClient.MAX_BODY_BYTES) throw new IllegalArgumentException();
        return html.replaceAll("(?is)<script\\b[^>]*>.*?</script>|<style\\b[^>]*>.*?</style>|<!--.*?-->", " ")
                .replaceAll("<[^>]*>", " ").replace("&nbsp;", " ").replace("&#160;", " ")
                .replace("&#36;", "$").replace("&dollar;", "$").replaceAll("\\s+", " ").trim();
    }

    private static boolean referenceFresh(AdvancedMarketMetrics.Elr value, Instant now) {
        Instant asOf = Instant.parse(value.asOf()), built = Instant.parse(value.buildAt());
        return !asOf.isAfter(now) && !asOf.isBefore(now.minusSeconds(3 * 86_400L))
                && !built.isAfter(now.plusSeconds(300)) && !built.isBefore(now.minusSeconds(2 * 86_400L));
    }

    private static AdvancedMarketMetrics.Elr referenceValue(String status, Reference reference, String observed, String reason) {
        return new AdvancedMarketMetrics.Elr(status, "UNAVAILABLE", "BTC", reference == null ? null : reference.ratio(), "ratio",
                reference == null ? null : reference.interest(), reference == null ? null : reference.reserve(),
                reference == null ? null : reference.date(), reference == null ? null : reference.asOf().toString(),
                reference == null ? null : reference.built().toString(), "ASKTHETAPE_PUBLIC", CoinalyzePublicClient.REFERENCE_URL,
                "BTC 固定核心永续场所 OI / 来源覆盖交易所储备（独立口径）",
                reference == null ? null : reference.venueCoverage(), reference == null ? null : reference.reserveCoverage(),
                observed, reference == null ? null : reference.built().toString(), REFERENCE_WARNING, reason);
    }

    private static Amount amount(String text, String label) {
        var matcher = Pattern.compile(Pattern.quote(label) + "\\s*\\$\\s*([0-9]{1,15}(?:\\.[0-9]{1,6})?)\\s*([kKmMbB]?)(?=\\s|$)").matcher(text);
        if (!matcher.find()) throw new IllegalArgumentException();
        String digits = matcher.group(1), suffix = matcher.group(2).toLowerCase(Locale.ROOT);
        int power = switch (suffix) { case "k" -> 3; case "m" -> 6; case "b" -> 9; default -> 0; };
        BigDecimal value = new BigDecimal(digits).scaleByPowerOfTen(power);
        int decimals = digits.contains(".") ? digits.length() - digits.indexOf('.') - 1 : 0;
        BigDecimal resolution = BigDecimal.ONE.scaleByPowerOfTen(power - decimals);
        if (value.compareTo(new BigDecimal("1000000000000000")) > 0 || matcher.find()) throw new IllegalArgumentException();
        return new Amount(value, resolution);
    }
    private static long age(AdvancedMarketMetrics.GlobalLiquidations value, Instant now) {
        long seconds = java.time.Duration.between(Instant.parse(value.observedAt()), now).getSeconds();
        return seconds < 0 ? Long.MAX_VALUE : seconds;
    }
    private static AdvancedMarketMetrics.GlobalLiquidations value(String status, BigDecimal total, BigDecimal longs, BigDecimal shorts, String observed, String reason) {
        return new AdvancedMarketMetrics.GlobalLiquidations(status, "24h", "USD", total, longs, shorts, false, true,
                "COINALYZE_PUBLIC", CoinalyzePublicClient.SOURCE_URL, SCOPE, observed, null, WARNING, reason);
    }
    record Totals(BigDecimal total, BigDecimal longs, BigDecimal shorts) { }
    record Reference(BigDecimal ratio, BigDecimal interest, BigDecimal reserve, String date, Instant asOf, Instant built,
                     String venueCoverage, String reserveCoverage) { }
    private record Amount(BigDecimal value, BigDecimal resolution) { }
    private record Cached(AdvancedMarketMetrics.GlobalLiquidations value, Instant expiresAt) { }
    private record CachedReference(AdvancedMarketMetrics.Elr value, Instant expiresAt) { }
}
