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
    public CandleHistoryReader(CryptoCandleHistoryRepository legacy,ObjectProvider<TieredCandleStore> tiered) {
        this.legacy=legacy; this.tiered=tiered.getIfAvailable();
    }
    public List<Candle> readDescending(String instId,String bar,Long before,int limit) {
        if (tiered!=null) return tiered.read(instId,bar,before,limit);
        var page=PageRequest.of(0,limit);
        return (before==null ? legacy.findByInstIdAndBarOrderByCandleTimeDesc(instId,bar,page)
                : legacy.findByInstIdAndBarAndCandleTimeBeforeOrderByCandleTimeDesc(instId,bar,Instant.ofEpochMilli(before),page))
                .stream().map(CryptoCandleHistory::toCandle).toList();
    }
    public boolean existsBefore(String instId,String bar,long before) {
        return !readDescending(instId,bar,before,1).isEmpty();
    }
}
