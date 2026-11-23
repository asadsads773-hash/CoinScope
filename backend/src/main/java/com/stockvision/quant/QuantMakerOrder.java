package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.common.TransientReadException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;

/** Preserve the signal limit while pricing on the passive side of a fresh book. */
final class QuantMakerOrder {
    private QuantMakerOrder() { }

    static ObjectNode prepare(JsonNode intent, JsonNode quote, BigDecimal tick, Instant now) {
        ObjectNode routed = intent.deepCopy();
        if (!"LIMIT".equals(intent.path("type").asText())) return routed;
        try {
            Instant time = Instant.parse(quote.path("datetime").asText());
            BigDecimal bid = new BigDecimal(quote.path("bidPrice").asText());
            BigDecimal ask = new BigDecimal(quote.path("askPrice").asText());
            if (time.isBefore(now.minusSeconds(30)) || time.isAfter(now.plusSeconds(5))
                    || bid.signum() <= 0 || bid.compareTo(ask) >= 0 || tick.signum() <= 0) throw new IllegalArgumentException();
            BigDecimal signal = new BigDecimal(intent.path("price").asText());
            boolean buy = "LONG".equals(intent.path("direction").asText());
            BigDecimal price = (buy ? signal.min(bid) : signal.max(ask))
                    .divide(tick, 0, buy ? RoundingMode.FLOOR : RoundingMode.CEILING).multiply(tick);
            if (price.signum() <= 0) throw new IllegalArgumentException();
            routed.put("exchangePrice", price).put("postOnly", true);
            return routed;
        } catch (RuntimeException exception) {
            throw new TransientReadException("只挂单报价无效或过期，保留交易意图并等待新鲜盘口。");
        }
    }
}
