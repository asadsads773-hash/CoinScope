package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Converts a startup notional to fixed contract units; never changes leverage or places orders. */
final class QuantNotionalSizing {
    static BigDecimal contracts(BigDecimal amount, JsonNode instrument, JsonNode ticker, Instant now) {
        String symbol = instrument.path("instId").asText();
        if (!QuantInstruments.swap(symbol) || !"linear".equals(instrument.path("ctType").asText())
                || !"USDT".equals(instrument.path("settleCcy").asText())
                || !symbol.substring(0, symbol.length() - 10).equals(instrument.path("ctValCcy").asText())
                || !symbol.equals(ticker.path("instId").asText())) throw invalid("合约或行情规格不匹配，无法换算 USDT 金额。");
        try {
            Instant timestamp = Instant.parse(ticker.path("datetime").asText());
            if (timestamp.isBefore(now.minusSeconds(30)) || timestamp.isAfter(now.plusSeconds(5)))
                throw invalid("行情已过期，无法换算 USDT 金额，请稍后重试。");
        } catch (java.time.DateTimeException exception) { throw invalid("行情时间无效，无法换算 USDT 金额。"); }
        BigDecimal price = positive(ticker, "last");
        BigDecimal face = QuantContractSpec.contractValue(instrument);
        if (face == null || face.signum() <= 0) {
            throw invalid("合约或行情字段 ctVal 或 ctMult 无效，无法换算 USDT 金额。");
        }
        BigDecimal lot = positive(instrument, "lotSz"), minimum = positive(instrument, "minSz");
        BigDecimal perContract = price.multiply(face);
        BigDecimal contracts = amount.divide(perContract.multiply(lot), 0, RoundingMode.DOWN).multiply(lot);
        if (contracts.compareTo(minimum) < 0) throw invalid("金额不足最小委托，按当前价格至少需要 "
                + minimum.divide(lot, 0, RoundingMode.UP).multiply(lot).multiply(perContract).toPlainString() + " USDT。");
        if (contracts.compareTo(new BigDecimal("100")) > 0) throw invalid("金额折算后超过每策略单位 100 张上限，请降低金额。");
        return contracts;
    }
    private static BigDecimal positive(JsonNode node, String key) {
        try {
            BigDecimal value = new BigDecimal(node.path(key).asText());
            if (value.signum() > 0) return value;
        } catch (NumberFormatException ignored) { }
        throw invalid("合约或行情字段 " + key + " 无效，无法换算 USDT 金额。");
    }
    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
