package com.stockvision.crypto;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;

/** OKX non-UTC daily/weekly candles follow the opening calendar in UTC+8. */
final class CandleTimeframes {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final long SHANGHAI_OFFSET_MILLIS = 28_800_000L;

    private CandleTimeframes() { }

    static long boundary(Instant time, String bar, long intervalMillis) {
        if ("1W".equals(bar)) {
            return time.atZone(SHANGHAI).toLocalDate()
                    .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                    .atStartOfDay(SHANGHAI).toInstant().toEpochMilli();
        }
        long phase = "1D".equals(bar) ? SHANGHAI_OFFSET_MILLIS : 0;
        return Math.floorDiv(time.toEpochMilli() + phase, intervalMillis) * intervalMillis - phase;
    }

    static boolean aligned(Instant time, String bar, long intervalMillis) {
        return boundary(time, bar, intervalMillis) == time.toEpochMilli();
    }
}
