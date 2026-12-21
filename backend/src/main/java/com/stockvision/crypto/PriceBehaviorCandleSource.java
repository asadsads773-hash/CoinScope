package com.stockvision.crypto;

import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Read-only source of the latest closed 4H bars for price behavior research.
 * It never receives account, order or credential data.
 */
interface PriceBehaviorCandleSource {
    Snapshot latest(String instId);

    record Snapshot(List<Candle> closedBars, Instant latestClosedOpen, String source) { }
}

@Component
class CandleOutlookPriceBehaviorSource implements PriceBehaviorCandleSource {
    private final CandleOutlookService outlooks;

    CandleOutlookPriceBehaviorSource(CandleOutlookService outlooks) {
        this.outlooks = outlooks;
    }

    @Override
    public Snapshot latest(String instId) {
        CandleOutlook outlook = outlooks.getOutlook(instId, "4H", null);
        if (outlook == null || outlook.candles() == null || outlook.candles().isEmpty()) {
            throw new IllegalStateException("4H 已收盘行情暂不可用。");
        }
        List<Candle> candles = List.copyOf(outlook.candles());
        Instant latestOpen = Instant.parse(candles.getLast().datetime());
        return new Snapshot(candles, latestOpen,
                outlook.source() == null || outlook.source().isBlank() ? "OKX_PUBLIC" : outlook.source());
    }
}
