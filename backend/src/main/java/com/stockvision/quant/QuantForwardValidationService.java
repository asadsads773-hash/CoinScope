package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static com.stockvision.quant.QuantLiveModels.Session;

/** Item 29: authoritative demo-only forward observation and immutable acceptance evidence. */
final class QuantForwardValidationService {
    private static final String DISPLAY_TIMEZONE = "Asia/Shanghai";

    private final QuantLiveRepository repository;
    private final OKXDemoGateway gateway;
    private final QuantIncomeCalendarStore ledger;
    private final QuantForwardValidationStore store;
    private final QuantStrategyLifecycleRepository lifecycle;
    private final QuantForwardValidationProperties properties;
    private final ObjectMapper mapper;
    private final Clock clock;

    QuantForwardValidationService(QuantLiveRepository repository, OKXDemoGateway gateway,
                                  QuantIncomeCalendarStore ledger,
                                  QuantForwardValidationStore store,
                                  QuantStrategyLifecycleRepository lifecycle,
                                  QuantForwardValidationProperties properties,
                                  ObjectMapper mapper, Clock clock) {
        this.repository = repository;
        this.gateway = gateway;
        this.ledger = ledger;
        this.store = store;
        this.lifecycle = lifecycle;
        this.properties = properties;
        this.mapper = mapper.copy().findAndRegisterModules();
        this.clock = clock;
    }

    JsonNode overview() {
        Instant now = clock.instant();
        if (!properties.isReadEnabled()) return disabled(now, "前向盈利验证读取开关未启用。");
        String accountId = stableAccountId();
        if (accountId == null) {
            ObjectNode result = base("FORWARD_PROFIT_VALIDATION", now);
            result.put("accountAvailable", false)
                    .put("message", "尚未取得可验证的 OKX 模拟盘稳定账户标识。");
            result.set("observations", mapper.createArrayNode());
            result.set("eligibleSessions", mapper.createArrayNode());
            return result;
        }
        ObjectNode result = base("FORWARD_PROFIT_VALIDATION", now);
        result.put("accountAvailable", true).put("readEnabled", true)
                .put("freezeEnabled", properties.isFreezeEnabled())
                .put("samplingEnabled", properties.isSamplingEnabled())
                .put("sealedLookupEnabled", properties.isReadEnabled());
        ArrayNode observations = result.putArray("observations");
        for (QuantForwardValidation.Observation observation : store.observations(accountId,
                properties.getMaxObservations())) {
            observations.add(reportView(observation, accountId, now, false));
        }
        result.set("eligibleSessions", eligibleSessions(accountId));
        result.put("message",
                "只统计冻结起点后由第 28 生命周期版本绑定的 OKX 模拟盘闭合往返；当前健康度与历史封存结果分开展示。");
        return result;
    }

    JsonNode report(String observationId) {
        Instant now = clock.instant();
        if (!properties.isReadEnabled()) return disabled(now, "前向盈利验证读取开关未启用。");
        String accountId = requireStableAccount();
        return reportView(requiredObservation(accountId, observationId), accountId, now, true);
    }

    JsonNode sealedResult(String resultId) {
        if (!properties.isReadEnabled()) {
            return disabled(clock.instant(), "前向盈利验证读取开关未启用。");
        }
        QuantForwardValidationStore.SealedResult sealed = store.sealedResultById(resultId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "未找到前向验收凭证。"));
        String accountId = requireStableAccount();
        QuantForwardValidation.Observation observation =
                requiredObservation(accountId, sealed.observationId());
        ObjectNode result = base("FORWARD_SEALED_RESULT", clock.instant());
        result.put("readOnly", true).put("acceptanceId", sealed.resultId());
        result.set("acceptance", sealedView(sealed));
        result.put("observationId", observation.observationId())
                .put("environment", observation.environment())
                .put("accountId", observation.accountId())
                .put("sessionId", observation.sessionId())
                .put("lifecycleVersionId", observation.lifecycleVersionId())
                .put("strategyDigest", observation.strategyDigest())
                .put("message", "该接口为第 28 项只读查验入口，不提供确认、启动、停止或交易操作。");
        return result;
    }

    JsonNode freeze(JsonNode input, String actor) {
        if (!properties.isFreezeEnabled()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "前向观察冻结开关未启用。");
        }
        String accountId = requireStableAccount();
        Instant now = clock.instant();
        String sessionId = requiredText(input, "sessionId");
        Instant startAt = requiredInstant(input, "startAt");
        if (startAt.isBefore(now)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "观察起点不能早于冻结时间。");
        }
        Session session = repository.find(accountId, sessionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "当前模拟账户下未找到指定策略实例。"));
        String requestedVersion = text(input == null ? null : input.path("lifecycleVersionId"));
        QuantStrategyLifecycleRepository.BindingRow binding = lifecycle.binding(
                        OkxTradingEnvironment.DEMO.name(), sessionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT,
                        "策略实例没有第 28 生命周期绑定，不能冻结前向观察。"));
        if (!accountId.equals(binding.accountId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "生命周期绑定的账户与当前 OKX 模拟账户不一致。");
        }
        if (!requestedVersion.isBlank() && !requestedVersion.equals(binding.versionId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "请求的生命周期版本与实例权威绑定不一致。");
        }
        QuantStrategyLifecycleRepository.VersionRow version = lifecycle.version(binding.versionId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT,
                        "生命周期绑定指向的冻结版本不存在。"));
        verifyVersion(session, version);
        QuantForwardValidation.Criteria criteria = criteria(input);
        String frozenBy = actor == null || actor.isBlank() ? "authenticated-operator" : actor.trim();
        String parametersDigest = QuantIncomeAttribution.parametersDigest(
                session.parameters(), mapper);
        QuantForwardValidation.Observation observation = new QuantForwardValidation.Observation(
                UUID.randomUUID().toString(), QuantForwardValidation.ENVIRONMENT, accountId,
                sessionId, binding.versionId(), version.strategyDigest(), version.contentDigest(),
                binding.boundAtMs(), session.templateId(), session.strategyName(), session.instId(),
                session.bar(), parametersDigest, startAt, now, frozenBy, criteria,
                QuantForwardValidation.criteriaDigest(criteria),
                QuantForwardValidation.EVIDENCE_MODEL_VERSION, null);
        QuantForwardValidation.Observation saved = store.insertObservation(observation,
                criteriaJson(criteria));
        if (!startAt.isAfter(now)) {
            QuantForwardValidation.Baseline baseline = captureBaseline(saved, accountId, now);
            store.insertBaseline(saved.observationId(), baseline);
            saved = requiredObservation(accountId, saved.observationId());
        }
        return reportView(saved, accountId, now, true);
    }

    JsonNode sample(String observationId) {
        if (!properties.isSamplingEnabled()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "前向观察只读采样开关未启用。");
        }
        String accountId = requireStableAccount();
        QuantForwardValidation.Observation observation = requiredObservation(accountId, observationId);
        String key = "manual:" + observationId + ":" + clock.instant().toEpochMilli();
        sampleNow(observation, accountId, key, "operator");
        return reportView(requiredObservation(accountId, observationId), accountId,
                clock.instant(), true);
    }

    void sampleDue() {
        if (!properties.isSamplingEnabled()) return;
        String accountId = stableAccountId();
        if (accountId == null) return;
        Instant now = clock.instant();
        long delay = properties.getSampleDelayMs();
        Instant dueBefore = now.minusMillis(delay);
        Instant cursorTime = null;
        String cursorAccount = null;
        String cursorObservation = null;
        int pages = 0;
        while (pages++ < properties.getMaxDuePages()) {
            List<QuantForwardValidationStore.DueObservation> due = store.dueObservations(
                    accountId, now, dueBefore, cursorTime, cursorAccount, cursorObservation,
                    properties.getSamplePageSize());
            if (due.isEmpty()) break;
            for (QuantForwardValidationStore.DueObservation item : due) {
                QuantForwardValidation.Observation observation = item.observation();
                long bucket = now.toEpochMilli() / Math.max(1_000L, delay);
                String key = "worker:" + observation.observationId() + ":" + bucket;
                try {
                    sampleNow(observation, accountId, key, "forward-worker");
                } catch (RuntimeException failure) {
                    String message = failure instanceof ResponseStatusException status
                            && status.getReason() != null ? status.getReason() : failure.getMessage();
                    store.insertSamplingFault(accountId, observation.sessionId(),
                            observation.observationId(), message, clock.instant());
                }
            }
            QuantForwardValidationStore.DueObservation last = due.getLast();
            cursorTime = last.cursorTime();
            cursorAccount = last.observation().accountId();
            cursorObservation = last.observation().observationId();
            if (due.size() < properties.getSamplePageSize()) break;
        }
    }

    private void sampleNow(QuantForwardValidation.Observation observation, String accountId,
                           String samplingKey, String actor) {
        Instant now = clock.instant();
        if (now.isBefore(observation.startAt())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "观察尚未到冻结起点。");
        }
        QuantForwardValidation.Baseline baseline = observation.baseline();
        if (baseline == null) {
            baseline = captureBaseline(observation, accountId, now);
            observation = new QuantForwardValidation.Observation(observation.observationId(),
                    observation.environment(), observation.accountId(), observation.sessionId(),
                    observation.lifecycleVersionId(), observation.strategyDigest(),
                    observation.contentDigest(), observation.lifecycleBoundAtMs(),
                    observation.templateId(), observation.strategyName(), observation.instId(),
                    observation.bar(), observation.parametersDigest(), observation.startAt(),
                    observation.frozenAt(), observation.frozenBy(), observation.criteria(),
                    observation.criteriaDigest(), observation.evidenceModelVersion(), baseline);
        }
        Session session = repository.find(accountId, observation.sessionId()).orElse(null);
        QuantForwardValidation.SessionState current = currentState(observation, session);
        EvidenceScan scan = fetchFills(observation, accountId, now);
        List<QuantForwardValidation.Fill> allFills = mergeFills(
                store.fills(accountId, observation.startAt(), now), scan.fills());
        List<String> errors = new ArrayList<>(scan.errors());
        List<QuantForwardValidation.Bill> bills = bills(accountId, observation.startAt(), now,
                errors);
        if (!scan.complete() || !errors.isEmpty()) {
            String reason = String.join(",", errors);
            store.insertSamplingFault(accountId, observation.sessionId(),
                    observation.observationId(),
                    reason.isBlank() ? "FILL_HISTORY_INCOMPLETE" : reason, now);
        }
        QuantIncomeCalendarStore.SyncState ledgerState = ledger.state(accountId);
        Instant coveredFrom = ledgerState.coveredFrom() == null ? null
                : Instant.ofEpochMilli(ledgerState.coveredFrom());
        Instant coveredTo = ledgerState.coveredTo() == null ? null
                : Instant.ofEpochMilli(ledgerState.coveredTo());
        Instant cutoff = now;
        List<QuantForwardValidation.Event> events = store.events(accountId,
                observation.sessionId(), observation.observationId(), observation.startAt(), now);
        String eventDigest = QuantForwardValidation.eventSetDigest(events, cutoff);
        String fillDigest = QuantForwardValidation.fillSetDigest(allFills, cutoff);
        String billDigest = QuantForwardValidation.billSetDigest(bills, cutoff);
        int eventCount = events.size();
        int fillCount = allFills.size();
        int billCount = bills.size();
        boolean fillScanComplete = scan.complete() && errors.isEmpty();
        String versionId = current.lifecycleVersionId() == null ? "UNVERIFIED"
                : current.lifecycleVersionId();
        String evidenceDigest = QuantForwardValidation.sampleEvidenceDigest(
                observation.observationId(), now, samplingKey, current.status(),
                session == null ? null : session.updatedAt(), ledgerState.status(), coveredFrom,
                coveredTo, versionId, baseline.frozenAt(), eventCount, eventDigest, fillCount,
                fillDigest, billCount, billDigest, fillScanComplete,
                QuantForwardValidation.EVIDENCE_MODEL_VERSION);
        QuantForwardValidation.Sample sample = new QuantForwardValidation.Sample(now,
                samplingKey, current.status(), session == null ? null : session.updatedAt(),
                ledgerState.status(), coveredFrom, coveredTo, versionId, baseline.frozenAt(),
                eventCount, eventDigest, fillCount, fillDigest, billCount, billDigest,
                fillScanComplete, QuantForwardValidation.EVIDENCE_MODEL_VERSION, evidenceDigest);
        store.commitSample(observation.observationId(), baseline, scan.fills(), sample);
        QuantForwardValidation.Observation refreshed =
                requiredObservation(accountId, observation.observationId());
        Evaluation evaluation = evaluateEvidence(refreshed, accountId, now, now, true);
        if (evaluation.result().windowReadyToSeal()
                && evaluation.result().integrityFailures().isEmpty()
                && now.isAfter(refreshed.startAt().plus(Duration.ofDays(
                        refreshed.criteria().minDurationDays())))) {
            seal(refreshed, evaluation.result(), actor, now);
        }
    }

    private QuantForwardValidation.Baseline captureBaseline(
            QuantForwardValidation.Observation observation, String accountId, Instant now) {
        JsonNode snapshot;
        try {
            if (!gateway.configured()) throw new IllegalStateException("模拟盘只读凭证未配置。");
            snapshot = gateway.state();
        } catch (RuntimeException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "无法在观察起点读取 OKX 模拟盘仓位与挂单，基线未固化。");
        }
        if (!snapshot.path("connection").path("connected").asBoolean(false)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "OKX 模拟盘未连接，不能原子固化观察起点基线。");
        }
        List<QuantForwardValidation.Position> positions = new ArrayList<>();
        Map<String, String> positionKeys = new LinkedHashMap<>();
        for (JsonNode item : snapshot.path("positions")) {
            String instId = text(item.path("instId"));
            String posSide = text(item.path("posSide")).toUpperCase();
            BigDecimal quantity = decimalOrNull(item.path("volume"));
            if (instId.isBlank() || quantity == null || quantity.signum() == 0) continue;
            if (posSide.isBlank()) posSide = "NET";
            BigDecimal average = decimalOrNull(item.path("averagePrice"));
            if (average == null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "起点持仓缺少均价，不能形成可复核基线。");
            }
            String key = posSide + "|" + instId;
            if (positionKeys.putIfAbsent(key, key) != null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "起点持仓存在重复仓位键，基线未固化。");
            }
            positions.add(new QuantForwardValidation.Position(instId, posSide, quantity.abs(), average));
        }
        positions.sort(Comparator.comparing(QuantForwardValidation.Position::instId)
                .thenComparing(QuantForwardValidation.Position::posSide));
        String positionJson = mapper.valueToTree(positions).toString();
        String positionDigest = QuantForwardValidationStore.digestPositions(positions);
        List<QuantForwardValidationStore.OrderRow> orderRows = store.accountOrders(accountId);
        int orderCount = (int) QuantForwardValidationStore.baselineOrderCount(
                orderRows, observation.sessionId(), observation.startAt());
        String orderDigest = QuantForwardValidationStore.baselineOrderDigest(
                orderRows, observation.sessionId(), observation.startAt());
        List<JsonNode> pending = new ArrayList<>();
        for (JsonNode item : snapshot.path("orders")) {
            String status = text(item.path("status"));
            if (Set.of("NOTTRADED", "PARTTRADED", "NEEDS_RECONCILIATION").contains(status)) {
                pending.add(item.deepCopy());
            }
        }
        pending.sort(Comparator.comparing((JsonNode item) -> text(item.path("clientOrderId")))
                .thenComparing(item -> text(item.path("orderId"))));
        String pendingJson = mapper.valueToTree(pending).toString();
        String pendingDigest = pendingDigest(pending);
        QuantIncomeCalendarStore.SyncState state = ledger.state(accountId);
        List<String> ignored = new ArrayList<>();
        List<QuantForwardValidation.Bill> beforeStart = billsRaw(accountId, 0L,
                observation.startAt().toEpochMilli(), ignored);
        String ledgerDigest = QuantForwardValidation.billSetDigest(beforeStart,
                observation.startAt());
        Instant coveredFrom = state.coveredFrom() == null ? null
                : Instant.ofEpochMilli(state.coveredFrom());
        Instant coveredTo = state.coveredTo() == null ? null
                : Instant.ofEpochMilli(state.coveredTo());
        String source = QuantForwardValidation.sha256(String.join("\u001f",
                "V12-FORWARD-BASELINE-2", observation.observationId(), now.toString(),
                positionDigest, orderDigest, pendingDigest, ledgerDigest, state.status(),
                coveredFrom == null ? "" : coveredFrom.toString(),
                coveredTo == null ? "" : coveredTo.toString()));
        return new QuantForwardValidation.Baseline(now, List.copyOf(positions), positionDigest,
                positionJson, orderCount, orderDigest, pending.size(), pendingDigest, pendingJson,
                state.status(), coveredFrom, coveredTo, ledgerDigest, source);
    }

    private EvidenceScan fetchFills(QuantForwardValidation.Observation observation,
                                    String accountId, Instant now) {
        List<QuantForwardValidation.Fill> result = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        long started = System.nanoTime();
        boolean complete = false;
        while (pages < properties.getMaxFillPages()
                && Duration.ofNanos(System.nanoTime() - started).toMillis()
                    < properties.getFillScanBudgetMs()) {
            pages++;
            JsonNode rows;
            try {
                rows = gateway.fillHistory(observation.startAt().toEpochMilli(),
                        now.toEpochMilli(), cursor);
            } catch (RuntimeException failure) {
                errors.add("FILL_HISTORY_UNAVAILABLE");
                break;
            }
            if (rows == null || !rows.isArray() || rows.size() > 100) {
                errors.add("FILL_HISTORY_INVALID_PAGE");
                break;
            }
            for (JsonNode row : rows) {
                try {
                    result.add(fill(accountId, row));
                } catch (RuntimeException failure) {
                    errors.add("FILL_FIELD_MISSING:" + text(row.path("orderId"))
                            + ":" + text(row.path("tradeId")));
                }
            }
            if (rows.size() < 100) {
                complete = true;
                break;
            }
            String next = text(rows.get(rows.size() - 1).path("billId"));
            if (!next.matches("[0-9]{1,40}") || next.equals(cursor)) {
                errors.add("FILL_HISTORY_CURSOR_INVALID");
                break;
            }
            cursor = next;
        }
        if (!complete && errors.isEmpty()) errors.add("FILL_HISTORY_PAGE_LIMIT");
        return new EvidenceScan(List.copyOf(result), complete && errors.isEmpty(), pages,
                null, List.copyOf(errors));
    }

    private QuantForwardValidation.Fill fill(String accountId, JsonNode row) {
        String tradeId = text(row.path("exchangeTradeId"));
        if (tradeId.isBlank()) {
            String normalized = text(row.path("tradeId"));
            tradeId = normalized.contains(":") ? normalized.substring(normalized.indexOf(':') + 1)
                    : normalized;
        }
        BigDecimal size = decimalRequired(row.path("volume"), "成交数量");
        BigDecimal price = decimalRequired(row.path("price"), "成交价格");
        BigDecimal fee = decimalRequired(row.path("fee"), "成交手续费");
        BigDecimal pnl = decimalRequired(row.path("realizedPnl"), "成交盈亏");
        String side = text(row.path("side")).toUpperCase();
        if (side.isBlank()) {
            side = switch (text(row.path("direction")).toUpperCase()) {
                case "LONG" -> "BUY";
                case "SHORT" -> "SELL";
                default -> "";
            };
        }
        String posSide = text(row.path("posSide")).toUpperCase();
        if (posSide.isBlank()) posSide = "NET";
        Instant at = instantText(row.path("datetime"), row.path("exchangeTs"));
        return new QuantForwardValidation.Fill(QuantForwardValidation.ENVIRONMENT, accountId,
                tradeId, text(row.path("billId")), requiredText(row, "orderId"),
                text(row.path("clientOrderId")), requiredText(row, "instId"), side, posSide,
                size, price, fee, text(row.path("feeCcy")), pnl, at);
    }

    private List<QuantForwardValidation.Fill> mergeFills(
            List<QuantForwardValidation.Fill> persisted,
            List<QuantForwardValidation.Fill> fetched) {
        Map<String, QuantForwardValidation.Fill> unique = new LinkedHashMap<>();
        for (QuantForwardValidation.Fill fill : persisted) {
            unique.put(fill.environment() + "|" + fill.accountId() + "|" + fill.instId()
                    + "|" + fill.exchangeTradeId(), fill);
        }
        for (QuantForwardValidation.Fill fill : fetched) {
            String key = fill.environment() + "|" + fill.accountId() + "|" + fill.instId()
                    + "|" + fill.exchangeTradeId();
            QuantForwardValidation.Fill previous = unique.putIfAbsent(key, fill);
            if (previous != null && !QuantForwardValidation.fillSetDigest(List.of(previous),
                    previous.fillAt()).equals(QuantForwardValidation.fillSetDigest(List.of(fill),
                    fill.fillAt()))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "同一成交编号存在冲突的权威记录。");
            }
        }
        return unique.values().stream().sorted(Comparator.comparing(
                QuantForwardValidation.Fill::fillAt)).toList();
    }

    private List<QuantForwardValidation.Bill> bills(String accountId, Instant from, Instant to,
                                                    List<String> errors) {
        return billsRaw(accountId, from.toEpochMilli(), to.toEpochMilli() + 1, errors);
    }

    private List<QuantForwardValidation.Bill> billsRaw(String accountId, long fromMs, long toMs,
                                                       List<String> errors) {
        List<QuantForwardValidation.Bill> result = new ArrayList<>();
        for (QuantIncomeCalendarStore.BillRow row : ledger.bills(accountId, fromMs, toMs, true)) {
            try {
                result.add(bill(accountId, row, errors));
            } catch (RuntimeException failure) {
                errors.add("BILL_EVIDENCE_INVALID:" + row.billId());
            }
        }
        return result;
    }

    private QuantForwardValidation.Bill bill(String accountId,
                                             QuantIncomeCalendarStore.BillRow row,
                                             List<String> errors) {
        JsonNode raw = null;
        if (row.rawJson() == null || row.rawJson().isBlank()) {
            errors.add("BILL_RAW_SOURCE_MISSING:" + row.billId());
        } else {
            try {
                raw = mapper.readTree(row.rawJson());
            } catch (Exception exception) {
                errors.add("BILL_RAW_SOURCE_INVALID:" + row.billId());
            }
        }
        String fillId = raw == null ? null
                : firstText(raw.path("tradeId"), raw.path("fillId"));
        String client = raw == null ? null
                : firstText(raw.path("clOrdId"), raw.path("clientOrderId"));
        BigDecimal fee = row.fee();
        if (raw != null && ("8".equals(row.type())
                || Set.of("173", "174").contains(text(row.subType())))
                && !raw.has("fee")) {
            fee = null;
        }
        return new QuantForwardValidation.Bill(row.billId(), Instant.ofEpochMilli(row.ts()),
                QuantForwardValidation.ENVIRONMENT, accountId, row.type(), row.subType(),
                row.ccy(), row.instId(), row.orderId(), client, fillId, row.pnl(), fee,
                row.balanceChange(), row.size(), row.price());
    }

    private Evaluation evaluateEvidence(QuantForwardValidation.Observation observation,
                                         String accountId, Instant now, Instant cutoff,
                                         boolean checkLateBaseline) {
        Session session = repository.find(accountId, observation.sessionId()).orElse(null);
        QuantForwardValidation.SessionState current = currentState(observation, session);
        List<QuantForwardValidation.OrderLink> links = store.accountOrders(accountId).stream()
                .map(QuantForwardValidationStore.OrderRow::link).toList();
        List<String> mappingErrors = new ArrayList<>();
        if (checkLateBaseline) {
            if (observation.baseline() == null) {
                mappingErrors.add("BASELINE_NOT_FROZEN");
            } else {
                List<QuantForwardValidationStore.OrderRow> rows = store.accountOrders(accountId);
                long count = QuantForwardValidationStore.baselineOrderCount(
                        rows, observation.sessionId(), observation.startAt());
                if (count != observation.baseline().orderCount()) {
                    mappingErrors.add("BASELINE_ORDER_COUNT_CHANGED_AFTER_FREEZE");
                }
                if (!QuantForwardValidationStore.baselineOrderDigest(rows,
                        observation.sessionId(), observation.startAt())
                        .equals(observation.baseline().orderDigest())) {
                    mappingErrors.add("BASELINE_ORDER_DIGEST_MISMATCH");
                }
                List<String> ignored = new ArrayList<>();
                List<QuantForwardValidation.Bill> before = billsRaw(accountId, 0L,
                        observation.startAt().toEpochMilli(), ignored);
                if (!QuantForwardValidation.billSetDigest(before, observation.startAt())
                        .equals(observation.baseline().ledgerDigest())) {
                    mappingErrors.add("BASELINE_LEDGER_DIGEST_MISMATCH");
                }
            }
        }
        List<QuantForwardValidation.Fill> fills = store.fills(accountId,
                observation.startAt(), cutoff);
        List<String> billErrors = new ArrayList<>();
        List<QuantForwardValidation.Bill> bills = bills(accountId, observation.startAt(),
                cutoff, billErrors);
        mappingErrors.addAll(billErrors);
        List<QuantForwardValidation.Event> events = store.events(accountId,
                observation.sessionId(), observation.observationId(), observation.startAt(), now);
        QuantForwardValidation.Result result = QuantForwardValidation.evaluate(observation,
                current, store.samples(observation.observationId()), links, fills, bills, events,
                now, cutoff, mappingErrors);
        return new Evaluation(result, fills, bills, events);
    }

    private void seal(QuantForwardValidation.Observation observation,
                      QuantForwardValidation.Result result, String actor, Instant now) {
        if (store.sealedResult(observation.observationId()).isPresent()) return;
        String resultId = UUID.randomUUID().toString();
        String evidence = mapper.valueToTree(result).toString();
        String sealedBy = actor == null || actor.isBlank() ? "forward-worker" : actor.trim();
        store.insertSealedResult(new QuantForwardValidationStore.SealedResult(resultId,
                observation.observationId(), result.cutoffAt(), result.requiredEndAt(),
                QuantForwardValidation.RESULT_MODEL_VERSION, observation.criteriaDigest(),
                result.sourceDigest(), result.baselineDigest(), result.eventDigest(),
                result.orderDigest(), result.fillDigest(), result.billDigest(),
                result.verdict().name(), result.netAfterCostUsdt(), result.tradingCostsUsdt(),
                result.fundingPnl(), result.closedTradeCount(), evidence, now, sealedBy));
    }

    private ObjectNode reportView(QuantForwardValidation.Observation observation, String accountId,
                                  Instant now, boolean detailed) {
        QuantForwardValidationStore.SealedResult sealed = store.sealedResult(
                observation.observationId()).orElse(null);
        Evaluation current = evaluateEvidence(observation, accountId, now, now, true);
        QuantForwardValidation.Result display = current.result();
        JsonNode sealedEvidence = null;
        if (sealed != null) {
            try {
                sealedEvidence = mapper.readTree(sealed.evidenceJson());
            } catch (Exception exception) {
                current.result().integrityFailures();
            }
        }
        boolean currentHealthy = current.result().runHealth() == QuantForwardValidation.RunHealth.HEALTHY;
        boolean sealedPassed = sealed != null && "PASSED".equals(sealed.conclusion());
        boolean currentPassed = sealedPassed && currentHealthy
                && current.result().integrityFailures().isEmpty()
                && currentEvidenceContinuous(sealed, current.result());
        ObjectNode response = base("FORWARD_OBSERVATION", now);
        response.put("observationId", observation.observationId())
                .put("accountId", observation.accountId())
                .put("environment", observation.environment())
                .put("startAt", observation.startAt().toString())
                .put("frozenAt", observation.frozenAt().toString())
                .put("frozenBy", observation.frozenBy())
                .put("requiredEndAt", display.requiredEndAt().toString())
                .put("cutoffAt", display.cutoffAt().toString())
                .put("status", responseStatus(display, currentPassed))
                .put("runHealth", current.result().runHealth().name())
                .put("passed", currentPassed)
                .put("historicalPassed", sealedPassed)
                .put("requiresNewObservation", display.requiresNewObservation())
                .put("currentPassBlockedByStale", sealedPassed && !currentPassed)
                .put("durationSatisfied", display.durationSatisfied())
                .put("sampleSatisfied", display.sampleSatisfied())
                .put("windowReadyToSeal", display.windowReadyToSeal())
                .put("validObservationSeconds", display.validObservationSeconds())
                .put("requiredObservationSeconds", display.requiredObservationSeconds())
                .put("validObservationDays", display.validObservationSeconds() / 86_400.0)
                .put("requiredObservationDays", observation.criteria().minDurationDays())
                .put("interruptionCount", display.interruptionCount())
                .put("restartCount", display.restartCount())
                .put("faultCount", display.faultCount())
                .put("sessionEventCount", display.sessionEventCount())
                .put("lastSampledAt", latestSampleAt(observation.observationId()))
                .put("identityStatus", identityStatus(observation))
                .put("evidenceModelVersion", observation.evidenceModelVersion());
        ObjectNode strategy = response.putObject("strategy");
        strategy.put("sessionId", observation.sessionId())
                .put("versionId", observation.lifecycleVersionId())
                .put("lifecycleVersionId", observation.lifecycleVersionId())
                .put("templateId", observation.templateId())
                .put("strategyName", observation.strategyName())
                .put("instId", observation.instId()).put("bar", observation.bar())
                .put("parametersDigest", observation.parametersDigest())
                .put("strategyDigest", observation.strategyDigest())
                .put("contentDigest", observation.contentDigest())
                .put("lifecycleBoundAtMs", observation.lifecycleBoundAtMs())
                .put("identityStatus", identityStatus(observation));
        response.set("criteria", criteriaView(observation.criteria(), observation.criteriaDigest()));
        ObjectNode metrics = response.putObject("metrics");
        metrics.put("matchedBillCount", display.matchedBillCount())
                .put("matchedFillCount", display.matchedFills().size())
                .put("openingBillCount", display.openingBillCount())
                .put("closingFillCount", display.closingFillCount())
                .put("closedTradeCount", display.closedTradeCount())
                .put("roundTripCount", display.roundTrips().size())
                .put("grossRealizedPnl", display.grossRealizedPnl())
                .put("tradingFees", display.tradingFees())
                .put("fundingPnl", display.fundingPnl())
                .put("tradingCostsUsdt", display.tradingCostsUsdt())
                .put("netAfterCostUsdt", display.netAfterCostUsdt())
                .put("realizedDrawdownUsdt", display.realizedDrawdownUsdt())
                .put("settlementCcy", "USDT");
        ObjectNode excluded = response.putObject("excluded");
        excluded.put("preStart", display.excludedPreStartCount())
                .put("preStartPosition", display.excludedPreStartPositionCount())
                .put("preStartPendingOrder", observation.baseline() == null ? 0
                        : observation.baseline().pendingOrderCount())
                .put("preStartPositionClose", display.excludedPreStartPositionCloseCount())
                .put("preStartPositionPnl", display.preStartPositionPnlExcludedUsdt())
                .put("lateRecord", lateRecordCount(display))
                .put("manual", display.excludedManualCount())
                .put("otherVersion", display.excludedOtherVersionCount())
                .put("otherInstance", display.excludedOtherInstanceCount())
                .put("otherInstrument", display.excludedOtherInstrumentCount())
                .put("real", display.excludedRealCount())
                .put("otherAccount", display.excludedOtherAccountCount())
                .put("transfer", display.excludedTransferCount())
                .put("duplicateIgnored", display.duplicateIgnoredCount())
                .put("ambiguousMatch", display.ambiguousMatchCount())
                .put("unattributedSettlement", display.unattributedSettlementCount())
                .put("fundingUnattributed", display.fundingUnattributedCount())
                .put("fundingExcludedUsdt", display.fundingExcludedUsdt())
                .put("unverifiedOrder", display.unverifiedOrderCount())
                .put("unverifiedFill", display.unverifiedFillCount())
                .put("missingFill", display.missingFillCount())
                .put("missingBill", display.missingBillCount())
                .put("reverseFill", display.reverseFillCount())
                .put("multiCurrency", display.nonUsdtBillCount())
                .put("unclassified", display.unclassifiedCount());
        response.set("currentHealth", currentHealth(current.result(), observation, now));
        response.set("currentEvaluation", currentEvaluation(current.result(), currentPassed));
        if (sealed != null) response.set("sealedResult", sealedView(sealed));
        else response.putNull("sealedResult");
        response.set("baseline", baselineView(observation));
        ArrayNode integrity = response.putArray("integrityFailures");
        display.integrityFailures().forEach(integrity::add);
        ArrayNode passFailures = response.putArray("passFailures");
        display.passFailures().forEach(passFailures::add);
        ArrayNode warnings = response.putArray("warnings");
        display.warnings().forEach(warnings::add);
        ArrayNode gaps = response.putArray("gaps");
        for (QuantForwardValidation.Gap gap : display.gaps()) {
            gaps.addObject().put("from", gap.from().toString()).put("to", gap.to().toString())
                    .put("durationSeconds", Duration.between(gap.from(), gap.to()).toSeconds())
                    .put("reason", gap.reason());
        }
        ArrayNode samples = response.putArray("samples");
        for (QuantForwardValidation.Sample sample : display.samples()) {
            samples.addObject().put("sampledAt", sample.sampledAt().toString())
                    .put("samplingKey", sample.samplingKey())
                    .put("sessionStatus", sample.sessionStatus())
                    .put("ledgerStatus", sample.ledgerStatus())
                    .put("ledgerCoveredFrom", sample.ledgerCoveredFrom() == null ? null
                            : sample.ledgerCoveredFrom().toString())
                    .put("ledgerCoveredTo", sample.ledgerCoveredTo() == null ? null
                            : sample.ledgerCoveredTo().toString())
                    .put("versionId", sample.lifecycleVersionId())
                    .put("eventCount", sample.eventCount())
                    .put("fillCount", sample.fillCount())
                    .put("billCount", sample.billCount())
                    .put("fillScanComplete", sample.fillScanComplete())
                    .put("evidenceDigest", sample.evidenceDigest());
        }
        ArrayNode fills = response.putArray("matchedTrades");
        for (QuantForwardValidation.MatchedFill fill : display.matchedFills()) {
            fills.addObject().put("fillId", fill.fillId()).put("billId", fill.billId())
                    .put("orderId", fill.orderId()).put("clientOrderId", fill.clientOrderId())
                    .put("instId", fill.instId()).put("side", fill.side())
                    .put("posSide", fill.posSide()).put("ts", fill.ts().toString())
                    .put("executionKind", fill.executionKind())
                    .put("roundTripId", fill.roundTripId()).put("size", fill.size())
                    .put("pnl", fill.pnl()).put("fee", fill.fee()).put("net", fill.net());
        }
        ArrayNode trips = response.putArray("roundTrips");
        for (QuantForwardValidation.RoundTrip trip : display.roundTrips()) {
            ObjectNode item = trips.addObject();
            item.put("roundTripId", trip.roundTripId()).put("instId", trip.instId())
                    .put("direction", trip.direction())
                    .put("openedAt", trip.openedAt().toString())
                    .put("closedAt", trip.closedAt() == null ? null : trip.closedAt().toString())
                    .put("openQuantity", trip.openQuantity())
                    .put("closedQuantity", trip.closedQuantity())
                    .put("openFillCount", trip.openFillCount())
                    .put("closeFillCount", trip.closeFillCount())
                    .put("grossPnl", trip.grossPnl()).put("fees", trip.fees())
                    .put("funding", trip.funding()).put("net", trip.net())
                    .put("status", trip.status());
            ArrayNode fillIds = item.putArray("fillIds");
            trip.fillIds().forEach(fillIds::add);
            ArrayNode billIds = item.putArray("billIds");
            trip.billIds().forEach(billIds::add);
        }
        response.put("complete", display.integrityFailures().isEmpty()
                && display.validObservationSeconds() >= display.requiredObservationSeconds());
        ObjectNode sampling = response.putObject("sampling");
        sampling.put("enabled", properties.isSamplingEnabled())
                .put("sampleDelaySeconds", properties.getSampleDelayMs() / 1000)
                .put("nextDueAt", nextDue(observation, now))
                .put("lastAttemptAt", latestSampleAt(observation.observationId()));
        response.put("message", message(display, sealed, currentHealthy));
        if (!detailed) {
            // Overview intentionally carries the same immutable evidence; no alternate calculation.
        }
        return response;
    }

    private ObjectNode sealedView(QuantForwardValidationStore.SealedResult sealed) {
        ObjectNode item = mapper.createObjectNode();
        item.put("acceptanceId", sealed.resultId()).put("resultId", sealed.resultId())
                .put("observationId", sealed.observationId())
                .put("cutoffAt", sealed.cutoffAt().toString())
                .put("windowEndAt", sealed.cutoffAt().toString())
                .put("requiredEndAt", sealed.requiredEndAt().toString())
                .put("modelVersion", sealed.modelVersion())
                .put("criteriaDigest", sealed.criteriaDigest())
                .put("sourceDigest", sealed.sourceDigest())
                .put("baselineDigest", sealed.baselineDigest())
                .put("eventDigest", sealed.eventDigest())
                .put("orderDigest", sealed.orderDigest())
                .put("fillDigest", sealed.fillDigest())
                .put("billDigest", sealed.billDigest())
                .put("conclusion", sealed.conclusion())
                .put("passed", "PASSED".equals(sealed.conclusion()))
                .put("netProfitUsdt", sealed.netProfitUsdt())
                .put("feeUsdt", sealed.feesUsdt())
                .put("fundingFeeUsdt", sealed.fundingUsdt())
                .put("closedRoundTripCount", sealed.closedTradeCount())
                .put("reconciliationVerdict", "RECONCILED")
                .put("sealedAt", sealed.sealedAt().toString())
                .put("sealedBy", sealed.sealedBy());
        try {
            item.set("evidence", mapper.readTree(sealed.evidenceJson()));
        } catch (Exception exception) {
            item.put("evidenceUnavailable", true);
        }
        return item;
    }

    private ObjectNode currentHealth(QuantForwardValidation.Result result,
                                     QuantForwardValidation.Observation observation, Instant now) {
        ObjectNode health = mapper.createObjectNode();
        health.put("status", result.runHealth().name())
                .put("asOf", now.toString())
                .put("lastSampledAt", latestSampleAt(observation.observationId()))
                .put("fresh", result.runHealth() == QuantForwardValidation.RunHealth.HEALTHY)
                .put("gapCount", result.gaps().size())
                .put("faultCount", result.faultCount())
                .put("interruptionCount", result.interruptionCount())
                .put("restartCount", result.restartCount());
        return health;
    }

    private ObjectNode currentEvaluation(QuantForwardValidation.Result result, boolean passed) {
        ObjectNode evaluation = mapper.createObjectNode();
        String status = passed ? "PASSED"
                : result.runHealth() != QuantForwardValidation.RunHealth.HEALTHY
                ? "EVIDENCE_STALE" : result.verdict().name();
        if (!passed && "PASSED".equals(status)) status = "OBSERVING";
        evaluation.put("status", status).put("passed", passed)
                .put("blocked", !passed)
                .put("reason", passed ? "CURRENT_AND_SEALED_EVIDENCE_HEALTHY"
                        : result.runHealth() != QuantForwardValidation.RunHealth.HEALTHY
                        ? "CURRENT_EVIDENCE_NOT_HEALTHY"
                        : result.verdict() == QuantForwardValidation.Verdict.PASSED
                        ? "CURRENT_EVIDENCE_CONTINUITY_BLOCKED"
                        : "HISTORICAL_ACCEPTANCE_NOT_PASSED");
        return evaluation;
    }

    private ObjectNode baselineView(QuantForwardValidation.Observation observation) {
        ObjectNode view = mapper.createObjectNode();
        if (observation.baseline() == null) {
            view.put("status", "WAITING_FOR_START").put("preStartPositionCount", 0)
                    .put("preStartPendingOrderCount", 0).put("preStartOrderCount", 0);
            return view;
        }
        QuantForwardValidation.Baseline baseline = observation.baseline();
        view.put("status", "SEALED").put("frozenAt", baseline.frozenAt().toString())
                .put("preStartPositionCount", baseline.positions().size())
                .put("preStartPendingOrderCount", baseline.pendingOrderCount())
                .put("preStartOrderCount", baseline.orderCount())
                .put("positionDigest", baseline.positionDigest())
                .put("orderDigest", baseline.orderDigest())
                .put("pendingOrderDigest", baseline.pendingOrderDigest())
                .put("ledgerDigest", baseline.ledgerDigest())
                .put("sourceDigest", baseline.sourceDigest());
        return view;
    }

    private ObjectNode criteriaView(QuantForwardValidation.Criteria criteria, String digest) {
        return mapper.createObjectNode().put("minDurationDays", criteria.minDurationDays())
                .put("minClosedTrades", criteria.minClosedTrades())
                .put("minNetProfitUsdt", criteria.minNetProfitUsdt())
                .put("maxTradingCostUsdt", criteria.maxTradingCostUsdt())
                .put("maxRealizedDrawdownUsdt", criteria.maxRealizedDrawdownUsdt())
                .put("maxEvidenceGapSeconds", criteria.maxEvidenceGapSeconds())
                .put("criteriaDigest", digest);
    }

    private ArrayNode eligibleSessions(String accountId) {
        ArrayNode sessions = mapper.createArrayNode();
        for (Session session : repository.sessions(accountId)) {
            QuantStrategyLifecycleRepository.BindingRow binding;
            try {
                binding = lifecycle.binding(OkxTradingEnvironment.DEMO.name(),
                        session.sessionId()).orElse(null);
            } catch (DataAccessException missingAuthority) {
                binding = null;
            }
            if (binding == null || !accountId.equals(binding.accountId())) continue;
            QuantStrategyLifecycleRepository.VersionRow version = lifecycle.version(
                    binding.versionId()).orElse(null);
            if (version == null) continue;
            sessions.addObject().put("sessionId", session.sessionId())
                    .put("lifecycleVersionId", binding.versionId())
                    .put("versionId", binding.versionId())
                    .put("accountId", binding.accountId()).put("environment", "DEMO")
                    .put("templateId", session.templateId())
                    .put("strategyName", session.strategyName())
                    .put("instId", session.instId()).put("bar", session.bar())
                    .put("status", session.status())
                    .put("strategyDigest", version.strategyDigest())
                    .put("contentDigest", version.contentDigest())
                    .put("bindingStatus", "BOUND")
                    .put("lifecycleState", lifecycleState(binding.versionId()))
                    .put("createdAt", session.createdAt() == null ? null : session.createdAt().toString())
                    .put("existingOrderCount", store.accountOrders(accountId).stream()
                            .filter(row -> session.sessionId().equals(row.sessionId())).count())
                    .put("canFreezeNewObservation", "OBSERVING".equals(
                            lifecycleState(binding.versionId())));
        }
        return sessions;
    }

    private String lifecycleState(String versionId) {
        try {
            return lifecycle.lifecycle(versionId).map(QuantStrategyLifecycleRepository.LifecycleRow::state)
                    .orElse("UNKNOWN");
        } catch (DataAccessException exception) {
            return "UNKNOWN";
        }
    }

    private void verifyVersion(Session session, QuantStrategyLifecycleRepository.VersionRow version) {
        if (!session.templateId().equals(version.templateId())
                || !session.instId().equals(version.instId())
                || !session.bar().equals(version.bar())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "策略实例与生命周期版本的模板、合约或周期不一致。");
        }
        ObjectNode strategy = mapper.createObjectNode()
                .put("templateId", session.templateId()).put("instId", session.instId())
                .put("bar", session.bar());
        strategy.set("parameters", digestNumbers(session.parameters()));
        String recomputed = QuantResearchDigest.sha256(QuantResearchDigest.canonical(strategy));
        if (!recomputed.equals(version.strategyDigest())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "策略实例参数与第 28 生命周期冻结版本摘要不一致。");
        }
    }

    private JsonNode digestNumbers(JsonNode node) {
        if (node == null || node.isNull()) return node;
        if (node.isNumber()) {
            return com.fasterxml.jackson.databind.node.TextNode.valueOf(
                    node.decimalValue().stripTrailingZeros().toPlainString());
        }
        if (node.isArray()) {
            ArrayNode result = mapper.createArrayNode();
            node.forEach(item -> result.add(digestNumbers(item)));
            return result;
        }
        if (node.isObject()) {
            ObjectNode result = mapper.createObjectNode();
            node.fields().forEachRemaining(entry ->
                    result.set(entry.getKey(), digestNumbers(entry.getValue())));
            return result;
        }
        return node;
    }

    private QuantForwardValidation.SessionState currentState(
            QuantForwardValidation.Observation observation, Session session) {
        if (session == null) {
            return new QuantForwardValidation.SessionState("MISSING", null, null, null);
        }
        QuantStrategyLifecycleRepository.BindingRow binding;
        try {
            binding = lifecycle.binding(OkxTradingEnvironment.DEMO.name(),
                    observation.sessionId()).orElse(null);
        } catch (DataAccessException missingAuthority) {
            binding = null;
        }
        if (binding == null || !observation.accountId().equals(binding.accountId())) {
            return new QuantForwardValidation.SessionState(session.status(), session.updatedAt(),
                    null, null);
        }
        QuantStrategyLifecycleRepository.VersionRow version = lifecycle.version(
                binding.versionId()).orElse(null);
        return new QuantForwardValidation.SessionState(session.status(), session.updatedAt(),
                binding.versionId(), version == null ? null : version.strategyDigest());
    }

    private QuantForwardValidation.Criteria criteria(JsonNode input) {
        return new QuantForwardValidation.Criteria(integer(input, "minDurationDays"),
                integer(input, "minClosedTrades"), decimal(input, "minNetProfitUsdt"),
                decimal(input, "maxTradingCostUsdt"), decimal(input, "maxRealizedDrawdownUsdt"),
                integer(input, "maxEvidenceGapSeconds"));
    }

    private String criteriaJson(QuantForwardValidation.Criteria criteria) {
        return mapper.createObjectNode()
                .put("minDurationDays", criteria.minDurationDays())
                .put("minClosedTrades", criteria.minClosedTrades())
                .put("minNetProfitUsdt", criteria.minNetProfitUsdt())
                .put("maxTradingCostUsdt", criteria.maxTradingCostUsdt())
                .put("maxRealizedDrawdownUsdt", criteria.maxRealizedDrawdownUsdt())
                .put("maxEvidenceGapSeconds", criteria.maxEvidenceGapSeconds()).toString();
    }

    private String message(QuantForwardValidation.Result result,
                           QuantForwardValidationStore.SealedResult sealed, boolean healthy) {
        if (sealed != null) {
            if ("PASSED".equals(sealed.conclusion())) {
                return healthy
                        ? "历史窗口已有封存通过凭证，当前证据仍健康；该结论不得替代新的前向观察。"
                        : "历史窗口存在封存结果，但当前证据已过期或断档，当前不得显示通过。";
            }
            return "历史窗口已封存，结论为 " + sealed.conclusion()
                    + "；当前证据另行计算，不能回写历史凭证。";
        }
        return switch (result.verdict()) {
            case RUNNING_HEALTHY -> "观察运行健康，但期限、闭合样本或证据完整性尚未达到封存门槛。";
            case OBSERVING -> "观察中；基线、采样覆盖、成交或账单尚未形成完整证据。";
            case INSUFFICIENT_SAMPLE -> "证据窗口完整，但完整闭合往返不足，不能显示通过。";
            case PASSED -> "完整闭合往返、USDT 净利、费用、资金费与对账均已满足冻结标准；等待封存。";
            case FAILED -> result.integrityFailures().isEmpty()
                    ? "证据窗口未达到盈利、成本或回撤门槛。"
                    : "成交、账单、版本或区间完整性未通过，保持失败关闭。";
        };
    }

    private String responseStatus(QuantForwardValidation.Result result, boolean passed) {
        if (passed) return "PASSED";
        if (result.runHealth() != QuantForwardValidation.RunHealth.HEALTHY) {
            return result.verdict() == QuantForwardValidation.Verdict.FAILED ? "FAILED" : "OBSERVING";
        }
        if (result.verdict() == QuantForwardValidation.Verdict.PASSED) return "OBSERVING";
        return result.verdict().name();
    }

    private String identityStatus(QuantForwardValidation.Observation observation) {
        return QuantForwardValidation.EVIDENCE_MODEL_VERSION.equals(observation.evidenceModelVersion())
                && !observation.lifecycleVersionId().isBlank()
                && !"0".repeat(64).equals(observation.strategyDigest()) ? "VERIFIED" : "UNVERIFIED";
    }

    private int lateRecordCount(QuantForwardValidation.Result result) {
        return (int) result.integrityFailures().stream()
                .filter(reason -> reason.contains("LATE_OR_TAMPERED")
                        || reason.startsWith("BASELINE_ORDER_")
                        || reason.startsWith("BASELINE_LEDGER_"))
                .count();
    }

    private boolean currentEvidenceContinuous(QuantForwardValidationStore.SealedResult sealed,
                                              QuantForwardValidation.Result current) {
        if (sealed == null || current == null) return false;
        Instant cutoff = sealed.cutoffAt();
        return current.gaps().stream().noneMatch(gap ->
                gap.to().isAfter(cutoff) && !gap.from().isAfter(cutoff)
                        || gap.from().isAfter(cutoff));
    }

    private String latestSampleAt(String observationId) {
        return store.latestSample(observationId)
                .map(sample -> sample.sampledAt().toString()).orElse(null);
    }

    private String nextDue(QuantForwardValidation.Observation observation, Instant now) {
        if (now.isBefore(observation.startAt())) return observation.startAt().toString();
        String latest = latestSampleAt(observation.observationId());
        if (latest == null) return now.toString();
        Instant next = Instant.parse(latest).plusMillis(properties.getSampleDelayMs());
        return next.isBefore(now) ? now.toString() : next.toString();
    }

    private ObjectNode disabled(Instant now, String message) {
        ObjectNode result = base("FORWARD_PROFIT_VALIDATION", now);
        result.put("enabled", false).put("readEnabled", false)
                .put("freezeEnabled", properties.isFreezeEnabled())
                .put("samplingEnabled", properties.isSamplingEnabled())
                .put("accountAvailable", false).put("message", message);
        result.set("observations", mapper.createArrayNode());
        result.set("eligibleSessions", mapper.createArrayNode());
        return result;
    }

    private ObjectNode base(String scope, Instant now) {
        return mapper.createObjectNode().put("enabled", true)
                .put("environment", QuantForwardValidation.ENVIRONMENT)
                .put("scope", scope).put("asOf", now.toString());
    }

    private String stableAccountId() {
        String value;
        try {
            value = gateway.stableAccountId();
        } catch (RuntimeException exception) {
            return null;
        }
        return value == null || value.isBlank() || value.length() > 128 ? null : value.trim();
    }

    private String requireStableAccount() {
        String accountId = stableAccountId();
        if (accountId == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "尚未取得可验证的 OKX 模拟盘稳定账户标识。");
        }
        return accountId;
    }

    private QuantForwardValidation.Observation requiredObservation(String accountId,
                                                                   String observationId) {
        if (observationId == null || observationId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少前向观察编号。");
        }
        return store.findObservation(accountId, observationId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "未找到该账户下的前向观察。"));
    }

    private static String requiredText(JsonNode input, String field) {
        String value = text(input == null ? null : input.path(field));
        if (value.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少 " + field + "。");
        }
        return value.trim();
    }

    private static String requiredText(JsonNode input, String field, boolean optional) {
        return optional ? text(input.path(field)) : requiredText(input, field);
    }

    private static Instant requiredInstant(JsonNode input, String field) {
        String value = requiredText(input, field);
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    field + " 必须为带时区的 ISO 时间。");
        }
    }

    private static int integer(JsonNode input, String field) {
        JsonNode value = input == null ? null : input.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, field + " 必须为整数。");
        }
        return value.intValue();
    }

    private static BigDecimal decimal(JsonNode input, String field) {
        JsonNode value = input == null ? null : input.get(field);
        if (value == null || (!value.isNumber() && !value.isTextual())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, field + " 必须为数字。");
        }
        try {
            return value.isNumber() ? value.decimalValue() : new BigDecimal(value.asText());
        } catch (NumberFormatException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, field + " 必须为数字。");
        }
    }

    private static BigDecimal decimalRequired(JsonNode value, String field) {
        BigDecimal result = decimalOrNull(value);
        if (result == null) throw new IllegalArgumentException(field + "缺失");
        return result;
    }

    private static BigDecimal decimalOrNull(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) return null;
        String raw = value.asText("");
        if (raw.isBlank()) return null;
        try {
            return new BigDecimal(raw);
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private static Instant instantText(JsonNode first, JsonNode fallback) {
        String value = text(first);
        if (value.isBlank()) value = text(fallback);
        if (value.isBlank()) throw new IllegalArgumentException("成交时间缺失");
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException exception) {
            try {
                return Instant.ofEpochMilli(Long.parseLong(value));
            } catch (RuntimeException ignored) {
                throw new IllegalArgumentException("成交时间无效");
            }
        }
    }

    private static String firstText(JsonNode first, JsonNode fallback) {
        String value = text(first);
        return value.isBlank() ? text(fallback) : value;
    }

    private static String text(JsonNode node) {
        return node != null && node.isTextual() ? node.asText() : "";
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    private static String pendingDigest(List<JsonNode> pending) {
        StringBuilder canonical = new StringBuilder("V12-FORWARD-BASELINE-PENDING-2");
        for (JsonNode item : pending) {
            canonical.append('\u001e').append(text(item.path("orderId"))).append('\u001f')
                    .append(text(item.path("clientOrderId"))).append('\u001f')
                    .append(text(item.path("instId"))).append('\u001f')
                    .append(text(item.path("posSide"))).append('\u001f')
                    .append(text(item.path("status"))).append('\u001f')
                    .append(text(item.path("traded"))).append('\u001f')
                    .append(text(item.path("volume")));
        }
        return QuantForwardValidation.sha256(canonical.toString());
    }

    private record EvidenceScan(List<QuantForwardValidation.Fill> fills, boolean complete,
                                int pages, String message, List<String> errors) { }

    private record Evaluation(QuantForwardValidation.Result result,
                              List<QuantForwardValidation.Fill> fills,
                              List<QuantForwardValidation.Bill> bills,
                              List<QuantForwardValidation.Event> events) { }
}
