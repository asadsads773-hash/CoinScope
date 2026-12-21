package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Item 18: persistent exchange-bill ledger with an incremental sync watermark and a Beijing-time
 * profit/loss calendar. The seven-day income response is never used to reconstruct history.
 */
final class QuantIncomeCalendarService {
    static final String SCOPE = "ACCOUNT_INCOME_CALENDAR";
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final int PAGE_SIZE = 100;

    private final OkxTradingGateway gateway;
    private final QuantIncomeCalendarStore store;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final OkxTradingEnvironment environment;
    private final QuantIncomeCalendarProperties properties;

    QuantIncomeCalendarService(OkxTradingGateway gateway, QuantIncomeCalendarStore store, ObjectMapper mapper,
                               Clock clock, OkxTradingEnvironment environment,
                               QuantIncomeCalendarProperties properties) {
        this.gateway = gateway;
        this.store = store;
        this.mapper = mapper;
        this.clock = clock;
        this.environment = environment;
        this.properties = properties;
    }

    public synchronized JsonNode sync(String accountId) {
        if (!properties.syncEnabledFor(environment)) return syncEnvelope(accountId, false, "DISABLED",
                "盈亏日历增量同步开关未启用，已保留现有流水与水位。");
        if (!gateway.configured())
            throw new ResponseStatusException(HttpStatus.CONFLICT, environment.label() + "未配置只读账单凭证。");

        OkxTradingGateway.BillBinding binding;
        try {
            binding = gateway.requireBillBinding();
        } catch (OkxTradingGateway.BillBindingPendingException exception) {
            return pendingSyncEnvelope(null, null, "ACCOUNT_IDENTITY_PENDING", exception.getMessage());
        } catch (RuntimeException exception) {
            return pendingSyncEnvelope(null, null, "ACCOUNT_IDENTITY_PENDING",
                    "读取可信账户配置失败，未沿用旧 UID。");
        }
        if (!environment.name().equals(binding.environment()) || binding.uid() == null)
            return pendingSyncEnvelope(null, null, "ACCOUNT_IDENTITY_PENDING",
                    "账户环境或可信 UID 不匹配，已停止写入。");
        String owner = binding.uid();
        Instant now = clock.instant();
        long nowMs = now.toEpochMilli();
        QuantIncomeCalendarStore.SyncState before = store.state(owner);
        if (QuantIncomeCalendarStore.NEEDS_RECONCILIATION.equals(before.status()))
            return pendingSyncEnvelope(owner, before, "EXISTING_RECONCILIATION",
                    "该账户的账单页归属待核对，已停止增量写入并保留原始账单。");
        long overlapMs = Duration.ofDays(properties.getOverlapDays()).toMillis();
        long initialMs = Duration.ofDays(properties.getInitialLookbackDays()).toMillis();
        long proposedFrom = before.coveredTo() == null ? nowMs - initialMs
                : Math.max(before.coveredFrom() == null ? Long.MIN_VALUE : before.coveredFrom(),
                        before.coveredTo() - overlapMs);
        QuantIncomeCalendarStore.SyncState run;
        try {
            run = gateway.withBillBinding(binding,
                    () -> store.beginOrResumeBound(owner, proposedFrom, nowMs, now, binding.credentialVersion()));
        } catch (OkxTradingGateway.BillBindingPendingException exception) {
            if (before.runId() != null && ("RUNNING".equals(before.status()) || "FAILED".equals(before.status())))
                store.markNeedsReconciliation(owner, before.runId(), before.phase(), before.cursor(),
                        "账户或凭证版本在恢复同步前变化，已保留原游标并停止写入，需复核。", now);
            return pendingSyncEnvelope(owner, store.state(owner), "CREDENTIAL_CHANGED", exception.getMessage());
        }
        if (QuantIncomeCalendarStore.NEEDS_RECONCILIATION.equals(run.status()))
            return pendingSyncEnvelope(owner, run, "BOUND_PAGE_RECONCILIATION",
                    "既有账单页缺少可信账户或凭证版本绑定，已停止同步并保留原始流水。");
        long startedNanos = System.nanoTime();
        int pagesThisCall = 0;
        int insertedThisCall = 0;
        int duplicatesThisCall = 0;
        int inserted = run.insertedCount();
        int duplicates = run.duplicateCount();
        String phase = run.phase();
        String cursor = run.cursor();
        boolean complete = false;
        try {
            while (pagesThisCall < properties.getMaxPages()
                    && Duration.ofNanos(System.nanoTime() - startedNanos).toMillis() < properties.getScanBudgetMs()) {
                JsonNode rows = "TRANSFER".equals(phase)
                        ? gateway.transferBills(run.windowFrom(), run.windowTo(), cursor, binding)
                        : gateway.incomeBills(run.windowFrom(), run.windowTo(), cursor, binding);
                if (!rows.isArray()) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "账单分页响应无效。");
                if (rows.size() > PAGE_SIZE) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "账单单页超过 100 笔。");
                boolean lastPage = rows.size() < PAGE_SIZE;
                String nextCursor = null;
                if (!lastPage) {
                    String lastBillId = rows.get(rows.size() - 1).path("billId").asText("");
                    if (!lastBillId.matches("[0-9]{1,40}") || lastBillId.equals(cursor))
                        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "账单分页游标无效。");
                    nextCursor = lastBillId;
                }
                String nextPhase = lastPage ? ("INCOME".equals(phase) ? "TRANSFER" : "DONE") : phase;
                QuantIncomeCalendarStore.PageSpec page = new QuantIncomeCalendarStore.PageSpec(
                        run.runId(), phase, cursor, nextPhase, lastPage ? null : nextCursor);
                QuantIncomeCalendarStore.PageOutcome outcome = gateway.withBillBinding(binding,
                        () -> store.applyPageBound(owner, page, binding.credentialVersion(), rows, clock.instant()));
                pagesThisCall++;
                insertedThisCall += outcome.inserted();
                duplicatesThisCall += outcome.duplicates();
                inserted += outcome.inserted();
                duplicates += outcome.duplicates();
                if (lastPage && "DONE".equals(nextPhase)) {
                    complete = true;
                    break;
                }
                phase = nextPhase;
                cursor = lastPage ? null : nextCursor;
            }
            if (!complete) {
                store.pauseRunBound(owner, run.runId(), phase, cursor,
                        "账单分页尚未读完，保留游标并在下次同步继续。", clock.instant());
            }
        } catch (OkxTradingGateway.BillBindingPendingException exception) {
            store.markNeedsReconciliation(owner, run.runId(), phase, cursor,
                    "账户或凭证版本在同步中变化，已保留原游标并停止写入，需复核。", clock.instant());
            QuantIncomeCalendarStore.SyncState blocked = store.state(owner);
            return pendingSyncEnvelope(owner, blocked, "CREDENTIAL_CHANGED", exception.getMessage());
        } catch (RuntimeException exception) {
            String message = exception instanceof ResponseStatusException status && status.getReason() != null
                    ? status.getReason() : "账单同步中断：" + exception.getMessage();
            store.failRunBound(owner, run.runId(), phase, cursor, message, clock.instant());
            throw exception;
        }
        QuantIncomeCalendarStore.SyncState after = store.state(owner);
        if (QuantIncomeCalendarStore.NEEDS_RECONCILIATION.equals(after.status()))
            return pendingSyncEnvelope(owner, after, "STALE_PAGE_REJECTED",
                    "检测到并发或过期的账单页，已停止写入并等待核对。");
        ObjectNode result = syncEnvelope(owner, true, complete ? "COMPLETE" : "RUNNING",
                complete ? "增量账单已同步并与水位同事务提交。" : "本次同步达到分页或时间上限，下次将按水位继续。");
        result.put("windowFrom", iso(after.windowFrom() == null ? run.windowFrom() : after.windowFrom()))
                .put("windowTo", iso(after.windowTo() == null ? run.windowTo() : after.windowTo()))
                .put("pages", pagesThisCall).put("runPages", after.pages())
                .put("insertedBillsThisCall", insertedThisCall).put("duplicateBillsThisCall", duplicatesThisCall)
                .put("insertedBills", inserted).put("duplicateBills", duplicates)
                .put("phase", after.phase()).put("cursor", after.cursor());
        result.set("coverage", coverage(owner, after, null, null));
        return result;
    }

    private ObjectNode pendingSyncEnvelope(String owner, QuantIncomeCalendarStore.SyncState state,
                                           String reason, String detail) {
        ObjectNode result = syncEnvelope(owner, true, QuantIncomeCalendarStore.NEEDS_RECONCILIATION,
                "账户归属或凭证版本待核对，本次未写入账单或推进水位。");
        ObjectNode locator = result.putObject("reconciliation");
        locator.put("required", true).put("reason", reason).put("environment", environment.name())
                .put("accountMasked", mask(owner, 4))
                .put("runIdMasked", state == null ? null : mask(state.runId(), 6))
                .put("phase", state == null ? null : state.phase())
                .put("cursorMasked", state == null ? null : mask(state.cursor(), 4))
                .put("windowFrom", state == null || state.windowFrom() == null ? null : iso(state.windowFrom()))
                .put("windowTo", state == null || state.windowTo() == null ? null : iso(state.windowTo()))
                .put("coveredFrom", state == null || state.coveredFrom() == null ? null : iso(state.coveredFrom()))
                .put("coveredTo", state == null || state.coveredTo() == null ? null : iso(state.coveredTo()))
                .put("automaticDataDeletion", false);
        if (detail != null && !detail.isBlank()) locator.put("detail", detail);
        ArrayNode review = locator.putArray("reviewPlan");
        review.add("冻结该环境与账户的增量同步，保留 quant_income_bill 和 quant_income_sync_state，不删除或覆盖。");
        review.add("按上述脱敏定位导出同步状态和对应窗口账单，与 OKX 原始账单逐笔复核账户归属及凭证版本。");
        review.add("操作员确认后再建立新的增量游标；本版本不会自动清库、迁移或改写旧页。");
        result.put("message", "账户归属或凭证版本待核对，已保留原流水和游标；请按 reconciliation 定位复核后再恢复同步。");
        return result;
    }

    private static String mask(String value, int suffix) {
        if (value == null || value.isBlank()) return null;
        int keep = value.length() <= 4 ? 0
                : Math.min(Math.max(0, suffix), value.length() - 1);
        return "*".repeat(value.length() - keep) + value.substring(value.length() - keep);
    }

    public JsonNode month(String accountId, String monthText) {
        String owner = account(accountId);
        if (!properties.isReadEnabled()) return disabledPeriod(owner, monthText, null, null, true);
        YearMonth month = parseMonth(monthText);
        LocalDate start = month.atDay(1);
        LocalDate end = month.plusMonths(1).atDay(1);
        return period(owner, start, end, month.toString(), true);
    }

    public JsonNode range(String accountId, String fromText, String toText) {
        String owner = account(accountId);
        if (!properties.isReadEnabled()) return disabledPeriod(owner, null, fromText, toText, false);
        LocalDate from = parseDate(fromText, "起始日期");
        LocalDate to = parseDate(toText, "结束日期");
        if (to.isBefore(from)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "结束日期不能早于起始日期。");
        long days = ChronoUnit.DAYS.between(from, to) + 1;
        if (days > 92) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "单次区间查询不能超过 92 天。");
        return period(owner, from, to.plusDays(1), null, false);
    }

    public JsonNode day(String accountId, String dateText) {
        String owner = account(accountId);
        if (!properties.isReadEnabled()) return disabledDay(owner, dateText);
        LocalDate date = parseDate(dateText, "日期");
        long startMs = startOf(date);
        long endMs = startOf(date.plusDays(1));
        QuantIncomeCalendarStore.SyncState state = store.state(owner);
        boolean blocked = QuantIncomeCalendarStore.NEEDS_RECONCILIATION.equals(state.status());
        List<QuantIncomeCalendarStore.BillRow> all = blocked ? List.of()
                : store.bills(owner, startMs, endMs, true);
        DayCoverage coverage = coverageFor(startMs, endMs, state);
        DayAggregate aggregate = aggregate(all, coverage);
        ObjectNode result = periodEnvelope(owner, date, date.plusDays(1), null, false);
        result.put("date", date.toString());
        ObjectNode day = result.putObject("day");
        writeDay(day, date, aggregate, coverage, state);
        ArrayNode bills = result.putArray("bills");
        int count = 0;
        int limit = properties.getMaxDayItems();
        if (!"GAP".equals(coverage.status())) {
            long from = Math.max(startMs, coverage.fromMs());
            long to = Math.min(endMs, coverage.toMs());
            for (QuantIncomeCalendarStore.BillRow bill : all) {
                if (bill.ts() < from || bill.ts() >= to) continue;
                if (count >= limit) break;
                bills.add(bill(bill));
                count++;
            }
        }
        result.put("billCount", aggregate.totalBillCount()).put("returnedBillCount", count)
                .put("truncated", aggregate.totalBillCount() > count);
        if (blocked) result.put("message", "该账户账单归属待核对，旧覆盖与金额暂不可展示；请先完成复核。");
        return result;
    }

    private JsonNode period(String owner, LocalDate start, LocalDate endExclusive, String month, boolean monthView) {
        long fromMs = startOf(start);
        long toMs = startOf(endExclusive);
        QuantIncomeCalendarStore.SyncState state = store.state(owner);
        boolean blocked = QuantIncomeCalendarStore.NEEDS_RECONCILIATION.equals(state.status());
        List<QuantIncomeCalendarStore.BillRow> bills = blocked ? List.of()
                : store.bills(owner, fromMs, toMs, false);
        ObjectNode result = periodEnvelope(owner, start, endExclusive, month, monthView);
        ArrayNode days = result.putArray("days");
        Totals total = new Totals();
        int verifiedBillCount = 0;
        int gapDays = 0, partialDays = 0, noTradeDays = 0, transferOnlyDays = 0, fundingOnlyDays = 0;
        List<String> partialDateList = new ArrayList<>();
        for (LocalDate date = start; date.isBefore(endExclusive); date = date.plusDays(1)) {
            long dayStart = startOf(date);
            long dayEnd = startOf(date.plusDays(1));
            DayCoverage coverage = coverageFor(dayStart, dayEnd, state);
            DayAggregate aggregate = aggregate(bills, coverage);
            ObjectNode day = days.addObject();
            writeDay(day, date, aggregate, coverage, state);
            if ("GAP".equals(coverage.status())) gapDays++;
            else {
                if ("PARTIAL".equals(coverage.status())) {
                    partialDays++;
                    partialDateList.add(date.toString());
                }
                if (aggregate.amountsAvailable()) {
                    if (aggregate.totals().tradeCount() == 0 && aggregate.totals().fundingCount() == 0
                            && aggregate.totals().transferCount() == 0) noTradeDays++;
                    else if (aggregate.totals().tradeCount() == 0 && aggregate.totals().fundingCount() == 0) transferOnlyDays++;
                    else if (aggregate.totals().tradeCount() == 0) fundingOnlyDays++;
                }
                total.add(aggregate.totals());
                verifiedBillCount += aggregate.totalBillCount();
            }
        }
        boolean amountsAvailable = !blocked && total.amountsAvailable();
        ObjectNode totals = result.putObject("totals");
        writeTotals(totals, total, amountsAvailable);
        boolean completeCoverage = gapDays == 0 && partialDays == 0;
        result.put("complete", amountsAvailable && completeCoverage);
        ObjectNode checks = result.putObject("checks");
        checks.put("persistedBillCount", bills.size())
                .put("verifiedBillCount", verifiedBillCount)
                .put("dayTotalBillCount", verifiedBillCount)
                .put("billCountMatches", true)
                .put("unclassifiedBillCount", total.unclassifiedCount())
                .put("rowBalanceDifferenceCount", total.rowBalanceDifferenceCount())
                .put("invalidTransferCount", total.invalidTransferCount())
                .put("sumMatches", daySumsMatch(days, totals));
        result.put("gapDayCount", gapDays).put("partialDayCount", partialDays)
                .put("noTradeDayCount", noTradeDays).put("transferOnlyDayCount", transferOnlyDays)
                .put("fundingOnlyDayCount", fundingOnlyDays);
        ObjectNode coverage = result.putObject("coverage");
        coverage(owner, state, fromMs, toMs).fields().forEachRemaining(entry -> coverage.set(entry.getKey(), entry.getValue()));
        coverage.put("complete", completeCoverage);
        coverage.put("amountsAvailable", amountsAvailable);
        ArrayNode partial = coverage.putArray("partialDays");
        partialDateList.forEach(partial::add);
        result.put("message", blocked ? "该账户账单归属待核对，旧覆盖与金额暂不可展示；请先完成复核。"
                : amountsAvailable && completeCoverage
                ? "按北京时间自然日汇总已持久化账单；区间逐笔合计与日历合计一致。"
                : "部分日期处于最早可核验时间之前、尚未同步或仅部分覆盖；缺口不按零收益处理。");
        return result;
    }

    private boolean daySumsMatch(ArrayNode days, ObjectNode totals) {
        if (!totals.path("amountsAvailable").asBoolean(false)) return true;
        BigDecimal net = BigDecimal.ZERO;
        for (JsonNode day : days) {
            if (!day.path("amountsAvailable").asBoolean(false)) continue;
            if (day.path("netRealizedPnl").isNumber()) net = net.add(day.path("netRealizedPnl").decimalValue());
        }
        return totals.path("netRealizedPnl").isNumber()
                && net.compareTo(totals.path("netRealizedPnl").decimalValue()) == 0;
    }

    private DayAggregate aggregate(List<QuantIncomeCalendarStore.BillRow> bills, DayCoverage coverage) {
        DayAggregate aggregate = new DayAggregate();
        if ("GAP".equals(coverage.status())) return aggregate;
        for (QuantIncomeCalendarStore.BillRow bill : bills) {
            if (bill.ts() < coverage.fromMs() || bill.ts() >= coverage.toMs()) continue;
            aggregate.add(bill);
        }
        return aggregate;
    }

    private void writeDay(ObjectNode day, LocalDate date, DayAggregate aggregate, DayCoverage coverage,
                          QuantIncomeCalendarStore.SyncState state) {
        day.put("date", date.toString()).put("status", coverage.status())
                .put("partial", "PARTIAL".equals(coverage.status()))
                .put("gapReason", coverage.gapReason())
                .put("partialReason", coverage.partialReason())
                .put("activity", coverage.status().equals("GAP") ? "UNKNOWN" : aggregate.activity())
                .put("amountsAvailable", !"GAP".equals(coverage.status()) && aggregate.amountsAvailable())
                .put("billCount", aggregate.totalBillCount())
                .put("incomeBillCount", aggregate.totals().tradeCount() + aggregate.totals().fundingCount())
                .put("tradeBillCount", aggregate.totals().tradeCount())
                .put("fundingBillCount", aggregate.totals().fundingCount())
                .put("transferBillCount", aggregate.totals().transferCount())
                .put("unclassifiedBillCount", aggregate.totals().unclassifiedCount())
                .put("rowBalanceDifferenceCount", aggregate.totals().rowBalanceDifferenceCount());
        if (aggregate.firstBillAt() != null) day.put("firstBillAt", iso(aggregate.firstBillAt()));
        if (aggregate.lastBillAt() != null) day.put("lastBillAt", iso(aggregate.lastBillAt()));
        writeTotals(day, aggregate.totals(), !"GAP".equals(coverage.status()) && aggregate.amountsAvailable());
        ArrayNode markets = day.putArray("markets");
        aggregate.totals().markets.forEach((instId, market) -> {
            ObjectNode item = markets.addObject().put("instId", instId)
                    .put("billCount", market.tradeCount + market.fundingCount)
                    .put("tradeBillCount", market.tradeCount)
                    .put("fundingBillCount", market.fundingCount)
                    .put("grossRealizedPnl", market.gross)
                    .put("tradingFees", market.fees)
                    .put("fundingPnl", market.funding)
                    .put("netRealizedPnl", market.gross.add(market.fees).add(market.funding));
        });
    }

    private void writeTotals(ObjectNode node, Totals totals, boolean available) {
        if (!available) {
            node.put("amountsAvailable", false);
            for (String key : List.of("netRealizedPnl", "grossRealizedPnl", "tradingFees", "fundingPnl",
                    "transferIn", "transferOut", "netExternalFlow")) node.putNull(key);
            node.put("billCount", totals.totalCount());
            return;
        }
        node.put("amountsAvailable", true)
                .put("netRealizedPnl", totals.net()).put("grossRealizedPnl", totals.gross)
                .put("tradingFees", totals.fees).put("fundingPnl", totals.funding)
                .put("transferIn", totals.transferIn).put("transferOut", totals.transferOut)
                .put("netExternalFlow", totals.netExternal()).put("billCount", totals.totalCount())
                .put("incomeBillCount", totals.tradeCount + totals.fundingCount)
                .put("tradeBillCount", totals.tradeCount).put("fundingBillCount", totals.fundingCount)
                .put("transferBillCount", totals.transferCount);
    }

    private ObjectNode periodEnvelope(String owner, LocalDate start, LocalDate endExclusive, String month,
                                      boolean monthView) {
        ObjectNode result = mapper.createObjectNode()
                .put("enabled", true).put("environment", environment.name()).put("scope", SCOPE)
                .put("currency", "USDT").put("timezone", "Asia/Shanghai")
                .put("from", iso(startOf(start))).put("to", iso(startOf(endExclusive)))
                .put("generatedAt", clock.instant().toString());
        if (month != null) result.put("month", month);
        return result;
    }

    private ObjectNode syncEnvelope(String owner, boolean enabled, String status, String message) {
        return mapper.createObjectNode().put("enabled", enabled).put("environment", environment.name())
                .put("scope", SCOPE).put("status", status).put("message", message)
                .put("readEnabled", properties.isReadEnabled())
                .put("syncEnabled", properties.syncEnabledFor(environment))
                .put("generatedAt", clock.instant().toString());
    }

    private ObjectNode coverage(String owner, QuantIncomeCalendarStore.SyncState state, Long fromMs, Long toMs) {
        boolean blocked = QuantIncomeCalendarStore.NEEDS_RECONCILIATION.equals(state.status());
        ObjectNode coverage = mapper.createObjectNode()
                .put("status", state.status())
                .put("earliestVerifiedAt", blocked || state.coveredFrom() == null ? null : iso(state.coveredFrom()))
                .put("coveredFrom", blocked || state.coveredFrom() == null ? null : iso(state.coveredFrom()))
                .put("coveredTo", blocked || state.coveredTo() == null ? null : iso(state.coveredTo()))
                .put("lastSuccessAt", blocked || state.lastSuccessAt() == null ? null : state.lastSuccessAt().toString())
                .put("lastAttemptAt", state.lastAttemptAt() == null ? null : state.lastAttemptAt().toString())
                .put("lastError", state.lastError())
                .put("syncEnabled", properties.syncEnabledFor(environment));
        ArrayNode gaps = coverage.putArray("gaps");
        if (fromMs != null && toMs != null) {
            if (blocked) {
                gaps.addObject().put("from", iso(fromMs)).put("to", iso(toMs))
                        .put("reason", "PENDING_RECONCILIATION");
            } else {
                for (Gap gap : gaps(fromMs, toMs, state)) {
                    gaps.addObject().put("from", iso(gap.fromMs())).put("to", iso(gap.toMs()))
                            .put("reason", gap.reason());
                }
            }
        }
        return coverage;
    }

    private List<Gap> gaps(long fromMs, long toMs, QuantIncomeCalendarStore.SyncState state) {
        List<Gap> gaps = new ArrayList<>();
        if (state.coveredFrom() == null || state.coveredTo() == null) {
            gaps.add(new Gap(fromMs, toMs, "NEVER_SYNCED"));
            return gaps;
        }
        if (fromMs < state.coveredFrom()) {
            gaps.add(new Gap(fromMs, Math.min(toMs, state.coveredFrom()), "BEFORE_EARLIEST_VERIFIABLE"));
        }
        if (toMs > state.coveredTo()) {
            gaps.add(new Gap(Math.max(fromMs, state.coveredTo()), toMs, "NOT_YET_SYNCED"));
        }
        return gaps;
    }

    private DayCoverage coverageFor(long dayStart, long dayEnd, QuantIncomeCalendarStore.SyncState state) {
        if (QuantIncomeCalendarStore.NEEDS_RECONCILIATION.equals(state.status()))
            return new DayCoverage("GAP", dayStart, dayEnd, "PENDING_RECONCILIATION", null);
        if (state.coveredFrom() == null || state.coveredTo() == null) {
            return new DayCoverage("GAP", dayStart, dayEnd, "NEVER_SYNCED", null);
        }
        long coveredFrom = state.coveredFrom();
        long coveredTo = state.coveredTo();
        if (dayEnd <= coveredFrom) return new DayCoverage("GAP", dayStart, dayEnd, "BEFORE_EARLIEST_VERIFIABLE", null);
        if (dayStart >= coveredTo) return new DayCoverage("GAP", dayStart, dayEnd, "NOT_YET_SYNCED", null);
        boolean startPartial = dayStart < coveredFrom;
        boolean endPartial = dayEnd > coveredTo;
        String reason = startPartial && endPartial ? "COVERAGE_START_AND_END_MID_DAY"
                : startPartial ? "COVERAGE_START_MID_DAY" : endPartial ? "COVERAGE_END_MID_DAY" : null;
        return new DayCoverage(reason == null ? "COMPLETE" : "PARTIAL", Math.max(dayStart, coveredFrom),
                Math.min(dayEnd, coveredTo), null, reason);
    }

    private JsonNode bill(QuantIncomeCalendarStore.BillRow bill) {
        ObjectNode item = mapper.createObjectNode()
                .put("billId", bill.billId()).put("ts", bill.ts()).put("time", iso(bill.ts()))
                .put("beijingDate", bill.beijingDate().toString()).put("type", bill.type())
                .put("subType", bill.subType()).put("instId", bill.instId())
                .put("orderId", bill.orderId()).put("marginMode", bill.mgnMode())
                .put("category", category(bill));
        writeNullable(item, "pnl", bill.pnl());
        writeNullable(item, "fee", bill.fee());
        writeNullable(item, "balanceChange", bill.balanceChange());
        writeNullable(item, "balance", bill.balance());
        writeNullable(item, "size", bill.size());
        writeNullable(item, "price", bill.price());
        try {
            item.set("raw", mapper.readTree(bill.rawJson()));
        } catch (Exception exception) {
            item.putNull("raw");
        }
        return item;
    }

    private static void writeNullable(ObjectNode node, String key, BigDecimal value) {
        if (value == null) node.putNull(key); else node.put(key, value);
    }

    private String category(QuantIncomeCalendarStore.BillRow bill) {
        if ("1".equals(bill.type())) {
            if (List.of("11", "12").contains(bill.subType())) return "TRANSFER";
            return "UNCLASSIFIED";
        }
        if ("2".equals(bill.type())) return "TRADE";
        if ("8".equals(bill.type()) || List.of("173", "174").contains(bill.subType())) return "FUNDING";
        return "UNCLASSIFIED";
    }

    private JsonNode disabledPeriod(String owner, String month, String fromText, String toText, boolean monthView) {
        ObjectNode result = mapper.createObjectNode().put("enabled", false).put("environment", environment.name())
                .put("scope", SCOPE).put("currency", "USDT").put("timezone", "Asia/Shanghai")
                .put("generatedAt", clock.instant().toString()).put("message", "盈亏日历读取开关已关闭，保留已持久化原始账单。");
        if (month != null) result.put("month", month);
        if (fromText != null) result.put("from", fromText);
        if (toText != null) result.put("to", toText);
        result.putArray("days");
        result.putObject("totals").put("amountsAvailable", false);
        result.putObject("checks");
        result.putObject("coverage");
        return result;
    }

    private JsonNode disabledDay(String owner, String dateText) {
        ObjectNode result = mapper.createObjectNode().put("enabled", false).put("environment", environment.name())
                .put("scope", SCOPE).put("date", dateText).put("generatedAt", clock.instant().toString())
                .put("message", "盈亏日历读取开关已关闭，保留已持久化原始账单。");
        result.putObject("day").put("amountsAvailable", false);
        result.putArray("bills");
        return result;
    }

    private String account(String hint) {
        String stable = gateway.stableAccountId();
        if (gateway.configured()) {
            if (stable == null || stable.isBlank()) {
                try {
                    gateway.state();
                } catch (RuntimeException ignored) {
                    // Fall through to the explicit failure below.
                }
                stable = gateway.stableAccountId();
            }
            if (stable == null || stable.isBlank())
                throw new ResponseStatusException(HttpStatus.CONFLICT, "尚未取得可验证的稳定账户标识，盈亏日历不可用。");
            return stable;
        }
        String value = stable == null || stable.isBlank() ? hint : stable;
        if (value == null || value.isBlank() || value.length() > 128)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "尚未取得可验证的稳定账户标识，盈亏日历不可用。");
        return value;
    }

    private YearMonth parseMonth(String text) {
        try {
            return YearMonth.parse(text == null ? "" : text);
        } catch (DateTimeParseException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "月份格式应为 YYYY-MM。");
        }
    }

    private LocalDate parseDate(String text, String label) {
        try {
            return LocalDate.parse(text == null ? "" : text);
        } catch (DateTimeParseException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, label + "格式应为 YYYY-MM-DD。");
        }
    }

    private static long startOf(LocalDate date) {
        return date.atStartOfDay(BEIJING).toInstant().toEpochMilli();
    }

    private static String iso(long millis) {
        return Instant.ofEpochMilli(millis).toString();
    }

    private record DayCoverage(String status, long fromMs, long toMs, String gapReason, String partialReason) { }

    private record Gap(long fromMs, long toMs, String reason) { }

    private final class DayAggregate {
        private final Totals totals = new Totals();
        private Long firstBillAt;
        private Long lastBillAt;

        void add(QuantIncomeCalendarStore.BillRow bill) {
            totals.add(bill);
            if (firstBillAt == null || bill.ts() < firstBillAt) firstBillAt = bill.ts();
            if (lastBillAt == null || bill.ts() > lastBillAt) lastBillAt = bill.ts();
        }

        Totals totals() { return totals; }
        Long firstBillAt() { return firstBillAt; }
        Long lastBillAt() { return lastBillAt; }
        int totalBillCount() { return totals.totalCount(); }
        boolean amountsAvailable() { return totals.amountsAvailable(); }
        String activity() {
            if (!totals.amountsAvailable()) return totals.unclassifiedCount() > 0 || totals.invalidTransferCount() > 0
                    ? "UNCLASSIFIED" : "UNRECONCILED";
            if (totals.tradeCount() > 0) return "TRADING";
            if (totals.fundingCount() > 0) return "FUNDING_ONLY";
            if (totals.transferCount() > 0) return "TRANSFER_ONLY";
            return "NO_TRADE";
        }
    }

    private static final class Totals {
        private BigDecimal gross = BigDecimal.ZERO;
        private BigDecimal fees = BigDecimal.ZERO;
        private BigDecimal funding = BigDecimal.ZERO;
        private BigDecimal transferIn = BigDecimal.ZERO;
        private BigDecimal transferOut = BigDecimal.ZERO;
        private int tradeCount;
        private int fundingCount;
        private int transferCount;
        private int unclassifiedCount;
        private int rowBalanceDifferenceCount;
        private int invalidTransferCount;
        private final Map<String, MarketTotals> markets = new TreeMap<>();

        void add(Totals other) {
            gross = gross.add(other.gross);
            fees = fees.add(other.fees);
            funding = funding.add(other.funding);
            transferIn = transferIn.add(other.transferIn);
            transferOut = transferOut.add(other.transferOut);
            tradeCount += other.tradeCount;
            fundingCount += other.fundingCount;
            transferCount += other.transferCount;
            unclassifiedCount += other.unclassifiedCount;
            rowBalanceDifferenceCount += other.rowBalanceDifferenceCount;
            invalidTransferCount += other.invalidTransferCount;
            other.markets.forEach((key, value) -> markets.merge(key, value.copy(), MarketTotals::merge));
        }

        void add(QuantIncomeCalendarStore.BillRow bill) {
            String category = categoryOf(bill);
            String instId = bill.instId().isBlank() ? "未归属" : bill.instId();
            switch (category) {
                case "TRADE" -> {
                    tradeCount++;
                    gross = gross.add(bill.pnl() == null ? BigDecimal.ZERO : bill.pnl());
                    fees = fees.add(bill.fee() == null ? BigDecimal.ZERO : bill.fee());
                    if (bill.pnl() != null && bill.fee() != null && bill.balanceChange() != null
                            && bill.balanceChange().compareTo(bill.pnl().add(bill.fee())) != 0)
                        rowBalanceDifferenceCount++;
                    markets.computeIfAbsent(instId, ignored -> new MarketTotals()).addTrade(bill);
                }
                case "FUNDING" -> {
                    fundingCount++;
                    funding = funding.add(bill.pnl() == null ? BigDecimal.ZERO : bill.pnl());
                    fees = fees.add(bill.fee() == null ? BigDecimal.ZERO : bill.fee());
                    if (bill.pnl() != null && bill.fee() != null && bill.balanceChange() != null
                            && bill.balanceChange().compareTo(bill.pnl().add(bill.fee())) != 0)
                        rowBalanceDifferenceCount++;
                    markets.computeIfAbsent(instId, ignored -> new MarketTotals()).addFunding(bill);
                }
                case "TRANSFER" -> {
                    BigDecimal amount = bill.balanceChange();
                    if (amount == null) {
                        unclassifiedCount++;
                        return;
                    }
                    boolean incoming = "11".equals(bill.subType());
                    if (incoming && amount.signum() <= 0 || !incoming && amount.signum() >= 0) {
                        invalidTransferCount++;
                        return;
                    }
                    transferCount++;
                    if (incoming) transferIn = transferIn.add(amount); else transferOut = transferOut.add(amount);
                }
                default -> unclassifiedCount++;
            }
        }

        BigDecimal net() { return gross.add(fees).add(funding); }
        BigDecimal netExternal() { return transferIn.add(transferOut); }
        int tradeCount() { return tradeCount; }
        int fundingCount() { return fundingCount; }
        int transferCount() { return transferCount; }
        int totalCount() { return tradeCount + fundingCount + transferCount + unclassifiedCount; }
        int unclassifiedCount() { return unclassifiedCount; }
        int rowBalanceDifferenceCount() { return rowBalanceDifferenceCount; }
        int invalidTransferCount() { return invalidTransferCount; }
        boolean amountsAvailable() { return unclassifiedCount == 0 && rowBalanceDifferenceCount == 0
                && invalidTransferCount == 0; }

        private static String categoryOf(QuantIncomeCalendarStore.BillRow bill) {
            if ("1".equals(bill.type())) return List.of("11", "12").contains(bill.subType()) ? "TRANSFER" : "UNCLASSIFIED";
            if ("2".equals(bill.type())) return "TRADE";
            if ("8".equals(bill.type()) || List.of("173", "174").contains(bill.subType())) return "FUNDING";
            return "UNCLASSIFIED";
        }
    }

    private static final class MarketTotals {
        private BigDecimal gross = BigDecimal.ZERO;
        private BigDecimal fees = BigDecimal.ZERO;
        private BigDecimal funding = BigDecimal.ZERO;
        private int tradeCount;
        private int fundingCount;

        void addTrade(QuantIncomeCalendarStore.BillRow bill) {
            tradeCount++;
            gross = gross.add(bill.pnl() == null ? BigDecimal.ZERO : bill.pnl());
            fees = fees.add(bill.fee() == null ? BigDecimal.ZERO : bill.fee());
        }

        void addFunding(QuantIncomeCalendarStore.BillRow bill) {
            fundingCount++;
            funding = funding.add(bill.pnl() == null ? BigDecimal.ZERO : bill.pnl());
            fees = fees.add(bill.fee() == null ? BigDecimal.ZERO : bill.fee());
        }

        MarketTotals copy() {
            MarketTotals copy = new MarketTotals();
            copy.gross = gross; copy.fees = fees; copy.funding = funding;
            copy.tradeCount = tradeCount; copy.fundingCount = fundingCount;
            return copy;
        }

        MarketTotals merge(MarketTotals other) {
            gross = gross.add(other.gross); fees = fees.add(other.fees); funding = funding.add(other.funding);
            tradeCount += other.tradeCount; fundingCount += other.fundingCount;
            return this;
        }
    }
}
