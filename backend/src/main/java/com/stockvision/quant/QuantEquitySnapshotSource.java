package com.stockvision.quant;

import java.math.BigDecimal;
import java.time.Instant;

interface QuantEquitySnapshotSource {
    record Observation(String accountId, boolean connected, BigDecimal equityUsdt, boolean valuationComplete,
                       BigDecimal marginUsedUsdt, boolean marginComplete, String reasonCode) { }

    record TransferFlow(BigDecimal externalFlowInUsdt, BigDecimal externalFlowOutUsdt,
                        BigDecimal externalFlowNetUsdt, int billCount, String digest,
                        boolean complete, String reasonCode) {
        static TransferFlow unavailable(String reasonCode) {
            return new TransferFlow(null, null, null, 0, null, false, reasonCode);
        }
    }

    String BASELINE_ABSENT = "NO_PREVIOUS_SAMPLE";

    OkxTradingEnvironment environment();

    String accountId();

    long credentialVersion();

    Observation observe();

    TransferFlow transferFlow(Instant fromExclusive, Instant toInclusive);
}
