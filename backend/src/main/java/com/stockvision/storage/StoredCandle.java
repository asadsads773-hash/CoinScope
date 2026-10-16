package com.stockvision.storage;

import com.stockvision.crypto.Candle;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** Internal numeric storage model. It preserves unknown quantity and confirmation fields. */
public record StoredCandle(long instrumentId, int intervalId, int priceBasis, long openTime,
        BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal close,
        BigDecimal volume, BigDecimal quoteVolume, int state, int source, Long receivedAt, long version) {
    public static final String COLUMNS = "instrument_id, interval_id, price_basis, open_time, open_price, high_price, low_price, close_price, volume, quote_volume, state, source, received_at, version";
    public static StoredCandle fromSql(ResultSet row, int index) throws SQLException {
        return new StoredCandle(row.getLong("instrument_id"), row.getInt("interval_id"), row.getInt("price_basis"),
                row.getLong("open_time"), row.getBigDecimal("open_price"), row.getBigDecimal("high_price"),
                row.getBigDecimal("low_price"), row.getBigDecimal("close_price"), row.getBigDecimal("volume"),
                row.getBigDecimal("quote_volume"), row.getInt("state"), row.getInt("source"),
                row.getObject("received_at", Long.class), row.getLong("version"));
    }
    public Object[] arguments() {
        return new Object[]{instrumentId, intervalId, priceBasis, openTime, open, high, low, close,
                volume, quoteVolume, state, source, receivedAt, version};
    }
    public Map<String, Object> json() {
        var map = new LinkedHashMap<String, Object>();
        String[] columns = COLUMNS.split(", ");
        Object[] args = arguments();
        for (int i = 0; i < columns.length; i++) map.put(columns[i], args[i] instanceof BigDecimal decimal ? decimal.toPlainString() : args[i]);
        return map;
    }
    public Candle toCandle() {
        return new Candle(Instant.ofEpochMilli(openTime).toString(), open, high, low, close,
                volume == null ? null : volume.stripTrailingZeros().toPlainString(),
                quoteVolume == null ? null : quoteVolume.stripTrailingZeros().toPlainString(),
                state == 0 ? null : state == 2);
    }
    public String key() { return instrumentId + ":" + intervalId + ":" + priceBasis + ":" + openTime; }
    public boolean samePayload(StoredCandle other) {
        return other != null && state == other.state && equal(open, other.open) && equal(high, other.high)
                && equal(low, other.low) && equal(close, other.close) && equal(volume, other.volume)
                && equal(quoteVolume, other.quoteVolume);
    }
    private static boolean equal(BigDecimal a, BigDecimal b) {
        return a == null ? b == null : b != null && a.compareTo(b) == 0;
    }
}
