package com.stockvision.storage;

import com.stockvision.crypto.Candle;
import com.stockvision.crypto.CryptoCandleHistory;
import com.stockvision.crypto.CryptoCandleHistoryRepository;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Repository;

/** Existing HTTP callers keep their contract while the database implementation is replaced. */
@Repository
public class CandleHistoryReader {
    private final CryptoCandleHistoryRepository legacy;
    private final TieredCandleStore tiered;
    private final MarketHistoryLifecycle lifecycle;
    public CandleHistoryReader(CryptoCandleHistoryRepository legacy,ObjectProvider<TieredCandleStore> tiered,
            MarketHistoryLifecycle lifecycle) {
        this.legacy=legacy; this.tiered=tiered.getIfAvailable(); this.lifecycle=lifecycle;
    }
    public List<Candle> readDescending(String instId,String bar,Long before,int limit) {
        if (lifecycle.phase(instId) != MarketHistoryLifecycle.Phase.ACTIVE) return List.of();
        if (tiered!=null) return tiered.read(instId,bar,before,limit);
        var page=PageRequest.of(0,limit);
        return (before==null ? legacy.findByInstIdAndBarOrderByCandleTimeDesc(instId,bar,page)
                : legacy.findByInstIdAndBarAndCandleTimeBeforeOrderByCandleTimeDesc(instId,bar,Instant.ofEpochMilli(before),page))
                .stream().map(CryptoCandleHistory::toCandle).toList();
    }
    public boolean existsBefore(String instId,String bar,long before) {
        return !readDescending(instId,bar,before,1).isEmpty();
    }
    public long coverage(String instId, String bar, long startMs, long endMs) {
        if (startMs >= endMs) return 0;
        if (lifecycle.phase(instId) != MarketHistoryLifecycle.Phase.ACTIVE) return 0;
        if (tiered != null) return tiered.coverage(instId, bar, startMs, endMs);
        return legacy.countByInstIdAndBarAndConfirmedTrueAndCandleTimeGreaterThanEqualAndCandleTimeLessThan(
                instId, bar, Instant.ofEpochMilli(startMs), Instant.ofEpochMilli(endMs));
    }
    public List<Candle> readServerDescending(String instId, String bar, Long before, int limit) {
        // The legacy table stores no data-source marker.
        if (tiered == null || lifecycle.phase(instId) != MarketHistoryLifecycle.Phase.ACTIVE) return List.of();
        return tiered.read(instId, bar, before, limit, true);
    }
}
