package com.stockvision.quant;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/** Exact-range net income reconstructed from item 18's persisted exchange-bill ledger. */
final class QuantPersistedNetIncome {
    private QuantPersistedNetIncome() { }

    static QuantCapitalEfficiency.NetIncome read(
            QuantIncomeCalendarStore store, QuantIncomeCalendarStore.SyncState state,
            String accountId, String environment, long fromMs, long toMs) {
        String status = state == null || state.status() == null ? "NEVER" : state.status();
        boolean committed = state != null
                && state.coveredFrom() != null && state.coveredTo() != null
                && state.coveredFrom() < state.coveredTo()
                && state.lastSuccessAt() != null;
        boolean queryCovered = committed
                && state.coveredFrom() <= fromMs && state.coveredTo() >= toMs;
        if (!committed) {
            String reason = "NEVER".equals(status)
                    ? "INCOME_LEDGER_NOT_SYNCED" : "INCOME_SYNC_INCOMPLETE";
            return QuantCapitalEfficiency.NetIncome.unavailable(fromMs, toMs, environment, accountId,
                    QuantCapitalEfficiency.CURRENCY, reason,
                    watermark(state, false, false, false, reason));
        }
        if (state.coveredFrom() > fromMs) {
            return QuantCapitalEfficiency.NetIncome.unavailable(fromMs, toMs, environment, accountId,
                    QuantCapitalEfficiency.CURRENCY, "INCOME_COVERAGE_START_GAP",
                    watermark(state, true, false, false, "INCOME_COVERAGE_START_GAP"));
        }
        if (state.coveredTo() < toMs) {
            return QuantCapitalEfficiency.NetIncome.unavailable(fromMs, toMs, environment, accountId,
                    QuantCapitalEfficiency.CURRENCY, "INCOME_COVERAGE_END_GAP",
                    watermark(state, true, false, false, "INCOME_COVERAGE_END_GAP"));
        }
        boolean running = "RUNNING".equals(status);
        if (!"COMPLETE".equals(status) && !running) {
            return QuantCapitalEfficiency.NetIncome.unavailable(fromMs, toMs, environment, accountId,
                    QuantCapitalEfficiency.CURRENCY, "INCOME_SYNC_INCOMPLETE",
                    watermark(state, true, queryCovered, false, "INCOME_SYNC_INCOMPLETE"));
        }
        boolean activeRunOverlapsQuery = running && state.windowFrom() != null && state.windowTo() != null
                && state.windowFrom() < toMs && state.windowTo() > fromMs;
        if (running && activeRunOverlapsQuery) {
            return QuantCapitalEfficiency.NetIncome.unavailable(fromMs, toMs, environment, accountId,
                    QuantCapitalEfficiency.CURRENCY, "INCOME_SYNC_IN_PROGRESS",
                    watermark(state, true, queryCovered, false, "INCOME_SYNC_IN_PROGRESS"));
        }

        List<QuantIncomeCalendarStore.BillRow> rows = store.bills(accountId, fromMs, toMs, false);
        BigDecimal gross = BigDecimal.ZERO;
        BigDecimal fees = BigDecimal.ZERO;
        BigDecimal funding = BigDecimal.ZERO;
        BigDecimal transferIn = BigDecimal.ZERO;
        BigDecimal transferOut = BigDecimal.ZERO;
        int tradeCount = 0;
        int fundingCount = 0;
        int transferCount = 0;
        int unclassifiedCount = 0;
        String failure = null;
        StringBuilder digest = new StringBuilder();

        for (QuantIncomeCalendarStore.BillRow row : rows) {
            if (row.ts() < fromMs || row.ts() >= toMs) {
                failure = "INCOME_RANGE_MISMATCH";
                break;
            }
            digest.append(row.billId()).append('|').append(row.ts()).append('|')
                    .append(row.type()).append('|').append(row.subType()).append('|')
                    .append(decimal(row.pnl())).append('|').append(decimal(row.fee())).append('|')
                    .append(decimal(row.balanceChange())).append('\n');
            if (!"USDT".equals(row.ccy())) {
                failure = "INCOME_CURRENCY_MISMATCH";
                break;
            }
            if ("2".equals(row.type())) {
                if (!"SWAP".equals(row.instType()) || row.pnl() == null || row.fee() == null
                        || row.balanceChange() == null) {
                    failure = "INCOME_ROW_INCOMPLETE";
                    break;
                }
                if (row.balanceChange().compareTo(row.pnl().add(row.fee())) != 0) {
                    failure = "INCOME_ROW_RECONCILIATION_FAILED";
                    break;
                }
                gross = gross.add(row.pnl());
                fees = fees.add(row.fee());
                tradeCount++;
            } else if ("8".equals(row.type())
                    || (row.subType() != null && Set.of("173", "174").contains(row.subType()))) {
                BigDecimal fee = row.fee() == null ? BigDecimal.ZERO : row.fee();
                if (!"SWAP".equals(row.instType()) || row.pnl() == null || row.balanceChange() == null) {
                    failure = "INCOME_ROW_INCOMPLETE";
                    break;
                }
                if (row.balanceChange().compareTo(row.pnl().add(fee)) != 0) {
                    failure = "INCOME_ROW_RECONCILIATION_FAILED";
                    break;
                }
                funding = funding.add(row.pnl());
                fees = fees.add(fee);
                fundingCount++;
            } else if ("1".equals(row.type()) && row.subType() != null
                    && Set.of("11", "12").contains(row.subType())) {
                if (row.balanceChange() == null) {
                    failure = "INCOME_ROW_INCOMPLETE";
                    break;
                }
                boolean incoming = "11".equals(row.subType());
                if ((incoming && row.balanceChange().signum() <= 0)
                        || (!incoming && row.balanceChange().signum() >= 0)) {
                    failure = "INCOME_TRANSFER_SIGN_INVALID";
                    break;
                }
                if (incoming) transferIn = transferIn.add(row.balanceChange());
                else transferOut = transferOut.add(row.balanceChange());
                transferCount++;
            } else {
                unclassifiedCount++;
                failure = "INCOME_UNCLASSIFIED_BILL";
                break;
            }
        }

        boolean complete = failure == null && unclassifiedCount == 0;
        QuantCapitalEfficiency.IncomeWatermark incomeWatermark = watermark(
                state, true, queryCovered, complete && running, complete ? "OK" : failure);
        int billCount = tradeCount + fundingCount;
        BigDecimal net = gross.add(fees).add(funding);
        BigDecimal netExternal = transferIn.add(transferOut);
        String digestValue = "sha256:" + sha256(digest.toString());
        if (!complete) {
            return new QuantCapitalEfficiency.NetIncome(fromMs, toMs, environment, accountId,
                    QuantCapitalEfficiency.CURRENCY, false, null, null, null, null, null, null, null,
                    billCount, tradeCount, fundingCount, transferCount, unclassifiedCount, null, failure,
                    incomeWatermark);
        }
        return new QuantCapitalEfficiency.NetIncome(fromMs, toMs, environment, accountId,
                QuantCapitalEfficiency.CURRENCY, true, net, gross, fees, funding, transferIn,
                transferOut, netExternal, billCount, tradeCount, fundingCount, transferCount, 0,
                digestValue, "OK", incomeWatermark);
    }

    private static QuantCapitalEfficiency.IncomeWatermark watermark(
            QuantIncomeCalendarStore.SyncState state, boolean committed, boolean queryCovered,
            boolean reused, String reasonCode) {
        String status = state == null || state.status() == null ? "NEVER" : state.status();
        return new QuantCapitalEfficiency.IncomeWatermark(
                status, state == null ? null : state.phase(), committed, reused, queryCovered,
                state == null ? null : state.windowFrom(),
                state == null ? null : state.windowTo(),
                state == null ? null : state.coveredFrom(),
                state == null ? null : state.coveredTo(),
                state == null ? null : state.runId(), reasonCode);
    }

    private static String decimal(BigDecimal value) {
        return value == null ? "" : value.stripTrailingZeros().toPlainString();
    }

    private static String sha256(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
