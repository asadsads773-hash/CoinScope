package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.auth.AuthPrincipal;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class QuantResearchJobService {
    static final String TASK_TYPE = "BACKTEST";
    private static final BigDecimal MIN_SIZE = new BigDecimal("0.000001");
    private static final BigDecimal MAX_SIZE = new BigDecimal("100");
    private static final BigDecimal RECONCILIATION_TOLERANCE = new BigDecimal("0.00001");
    private static final BigDecimal FUNDING_RATE_TOLERANCE = new BigDecimal("0.000000000000001");
    private static final String MATCHING_MODEL = "next-bar-open-ohlc-all-or-none";
    private static final String FUNDS_MODEL_RESEARCH = "none";
    private static final String FUNDS_MODEL_SWAP = "isolated_margin";
    private static final String FUNDS_MODEL_SPOT = "spot_cash";
    private static final String VOLUME_UNIT_SWAP = "contract";
    private static final String VOLUME_UNIT_SPOT = "base";
    private static final String QUANTITY_RULE = "min_size_and_lot_step";

    private final QuantResearchJobRepository repository;
    private final QuantResearchJobProperties properties;
    private final QuantTradingService trading;
    private final OKXDemoGateway market;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final String workerId = "research-worker-" + UUID.randomUUID();

    @Autowired
    public QuantResearchJobService(QuantResearchJobRepository repository,
                                   QuantResearchJobProperties properties,
                                   QuantTradingService trading,
                                   OKXDemoGateway market,
                                   ObjectMapper mapper) {
        this(repository, properties, trading, market, mapper, Clock.systemUTC());
    }

    QuantResearchJobService(QuantResearchJobRepository repository,
                            QuantResearchJobProperties properties,
                            QuantTradingService trading,
                            OKXDemoGateway market,
                            ObjectMapper mapper,
                            Clock clock) {
        this.repository = repository;
        this.properties = properties;
        this.trading = trading;
        this.market = market;
        this.mapper = mapper;
        this.clock = clock;
    }

    public JsonNode submit(AuthPrincipal actor, JsonNode body) {
        requireEnabled();
        Submission submission = parseSubmission(body);
        QuantResearchBacktestRequest request = QuantResearchBacktestRequest.parse(submission.input(), mapper);
        String submissionDigest = QuantResearchDigest.sha256(
                QuantResearchDigest.canonical(request.payload()));
        var existing = repository.findIdempotent(actor.accountId(), TASK_TYPE, submission.idempotencyKey());
        if (existing.isPresent()) return replay(existing.get(), submissionDigest, actor);

        Catalog catalog = catalog(request);
        String strategyVersion = catalog.resolve(request.requestedStrategyVersion());
        request.payload().put("strategyVersion", strategyVersion)
                .put("strategyCodeDigest", catalog.codeDigest())
                .put("algorithmVersion", catalog.algorithmVersion());
        ObjectNode parameterTypes = request.payload().putObject("parameterTypes");
        catalog.parameterTypes().forEach(parameterTypes::put);

        InstrumentSpec instrument = instrument(request);
        applyContract(request, instrument);
        ObjectNode frozen = trading.prepareResearchBacktest(request);
        applyFrozenRange(frozen);
        applyFunding(frozen, request, instrument);
        String requestDigest = QuantResearchDigest.requestDigest(
                frozen, catalog.codeDigest(), catalog.parameterTypes());
        String inputDigest = QuantResearchDigest.inputDigest(
                frozen, catalog.codeDigest(), catalog.parameterTypes());
        long now = clock.millis();
        QuantResearchJobRepository.NewJob newJob = new QuantResearchJobRepository.NewJob(
                UUID.randomUUID().toString(), TASK_TYPE, actor.username(), actor.accountId(),
                submission.idempotencyKey(), submissionDigest, requestDigest, inputDigest,
                request.templateId(), strategyVersion, catalog.algorithmVersion(),
                request.payload().path("capital").decimalValue(),
                write(frozen), now);
        try {
            QuantResearchJobRepository.JobRow inserted = repository.insert(newJob);
            return detail(actor, inserted.id());
        } catch (DuplicateKeyException exception) {
            QuantResearchJobRepository.JobRow raced = repository.findIdempotent(
                            actor.accountId(), TASK_TYPE, submission.idempotencyKey())
                    .orElseThrow(() -> exception);
            return replay(raced, submissionDigest, actor);
        }
    }

    public JsonNode list(AuthPrincipal actor, String taskType, String status, int limit) {
        if (limit < 1 || limit > 100) throw bad("limit 必须在 1 至 100 之间。");
        String type = blankToNull(taskType, true);
        String normalizedStatus = blankToNull(status, true);
        ObjectNode result = mapper.createObjectNode().put("taskType", type);
        ArrayNode jobs = result.putArray("jobs");
        for (var row : repository.list(actor.accountId(), type, normalizedStatus, limit)) {
            jobs.add(snapshot(row, false, false));
        }
        result.put("count", jobs.size());
        return result;
    }

    public JsonNode detail(AuthPrincipal actor, String jobId) {
        return snapshot(owned(actor, jobId), true, true);
    }

    public JsonNode cancel(AuthPrincipal actor, String jobId) {
        QuantResearchJobRepository.JobRow current = owned(actor, jobId);
        if (QuantResearchJobRepository.isTerminal(current.status())) {
            return snapshot(current, true, true);
        }
        long now = clock.millis();
        QuantResearchJobRepository.JobRow cancelled = repository.cancel(jobId, actor.accountId(), now)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "任务状态已变化，请重新打开。"));
        return snapshot(cancelled, true, true);
    }

    public List<QuantResearchJobRepository.EventRow> events(AuthPrincipal actor, String jobId, int after) {
        if (after < 0) throw bad("after 不能小于 0。");
        owned(actor, jobId);
        return repository.events(jobId, after);
    }

    public JsonNode types() {
        return typeSnapshot();
    }

    public JsonNode instrument(String instId) {
        InstrumentSpec spec = instrumentBySymbol(instId);
        ObjectNode result = spec.spec().deepCopy();
        result.put("marketType", spec.marketType());
        if ("SPOT".equals(spec.marketType())) {
            result.put("instType", "SPOT").put("ctType", "spot").put("settleCcy", "USDT")
                    .put("ctVal", 1);
        }
        return result;
    }

    public JsonNode setTypeEnabled(AuthPrincipal actor, String taskType, boolean enabled) {
        if (!TASK_TYPE.equals(taskType)) throw bad("仅支持操作 BACKTEST 任务类型。");
        repository.saveTypeSetting(TASK_TYPE, enabled, actor.username(), clock.millis());
        return typeSnapshot();
    }

    public ExportFile export(AuthPrincipal actor, String jobId, String format) {
        QuantResearchJobRepository.JobRow row = owned(actor, jobId);
        JsonNode snapshot = snapshot(row, true, true);
        String normalized = format == null ? "json" : format.trim().toLowerCase();
        return switch (normalized) {
            case "json" -> new ExportFile("coinscope-backtest-" + row.id() + ".json",
                    "application/json", jsonBytes(snapshot));
            case "csv" -> new ExportFile("coinscope-backtest-" + row.id() + ".csv",
                    "text/csv; charset=UTF-8", exportCsv(row, snapshot));
            default -> throw bad("导出格式仅支持 json 或 csv。");
        };
    }

    public String sseEventStream(AuthPrincipal actor, String jobId, int after) {
        List<QuantResearchJobRepository.EventRow> rows = events(actor, jobId, after);
        StringBuilder stream = new StringBuilder("retry: 1000\n\n");
        for (var row : rows) {
            stream.append("id: ").append(row.sequence()).append('\n')
                    .append("event: ").append(row.type()).append('\n')
                    .append("data: ").append(ssePayload(row)).append("\n\n");
        }
        if (rows.isEmpty()) stream.append(": no-new-events\n\n");
        return stream.toString();
    }

    boolean processNext() {
        if (!properties.isEnabled() || !taskTypeEnabled()) return false;
        long now = clock.millis();
        QuantResearchJobRepository.JobRow job = repository.claimNext(
                TASK_TYPE, workerId, now, properties.getLeaseMs(), properties.getMaxAttempts());
        if (job == null) return false;
        try {
            ObjectNode frozen = (ObjectNode) mapper.readTree(job.inputJson());
            JsonNode result = trading.executeFrozenBacktest(frozen);
            ObjectNode verified = verifiedResult(job, frozen, result);
            return repository.complete(job.id(), workerId, write(verified), clock.millis());
        } catch (ResponseStatusException exception) {
            String reason = exception.getReason() == null || exception.getReason().isBlank()
                    ? "研究回测失败。" : exception.getReason();
            repository.fail(job.id(), workerId, reason, clock.millis());
            return true;
        } catch (Exception exception) {
            repository.fail(job.id(), workerId, safeFailure(exception), clock.millis());
            return true;
        }
    }

    String workerId() {
        return workerId;
    }

    boolean taskTypeEnabled() {
        return repository.findTypeSetting(TASK_TYPE)
                .map(QuantResearchJobRepository.TypeSetting::enabled)
                .orElse(properties.isBacktestEnabled());
    }

    private JsonNode replay(QuantResearchJobRepository.JobRow existing, String submissionDigest,
                            AuthPrincipal actor) {
        if (!submissionDigest.equals(existing.submissionDigest())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "同一幂等键已用于不同的回测输入，请更换幂等键。");
        }
        return snapshot(existing, true, true);
    }

    private Catalog catalog(QuantResearchBacktestRequest request) {
        JsonNode catalog;
        try {
            catalog = trading.templates();
        } catch (ResponseStatusException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "策略模板目录暂时不可用，无法固定策略版本。", exception);
        }
        JsonNode template = null;
        for (JsonNode item : catalog.path("templates")) {
            if (request.templateId().equals(item.path("id").asText())) {
                template = item;
                break;
            }
        }
        if (template == null) throw bad("所选策略模板不在研究服务白名单中。");
        String version = template.path("version").asText("");
        String codeDigest = template.path("codeDigest").asText("");
        if (version.isBlank() || !codeDigest.matches("[0-9a-f]{64}")) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "量化研究服务尚未发布策略版本及代码摘要，无法冻结本次输入。");
        }
        List<String> versions = new ArrayList<>();
        for (JsonNode item : template.path("versions")) versions.add(item.asText());
        if (versions.isEmpty()) versions.add(version);
        if (!versions.contains(version)) throw upstream("策略模板目录的当前版本不在版本白名单中。");
        Map<String, String> parameterTypes = new LinkedHashMap<>();
        for (JsonNode field : template.path("parameters")) {
            if (field.path("key").isTextual() && field.path("type").isTextual()) {
                parameterTypes.put(field.path("key").asText(), field.path("type").asText());
            }
        }
        String commit = catalog.path("engine").path("ctaCommit").asText("unknown");
        String algorithmVersion = "vnpy-cta@" + commit + ":code@" + codeDigest;
        return new Catalog(version, versions, codeDigest, algorithmVersion, parameterTypes);
    }

    private InstrumentSpec instrument(QuantResearchBacktestRequest request) {
        return instrumentBySymbol(request.instId());
    }

    private InstrumentSpec instrumentBySymbol(String instId) {
        if (QuantInstruments.swap(instId)) {
            if (!Set.of("BTC-USDT-SWAP", "ETH-USDT-SWAP").contains(instId)) {
                throw bad("研究回测的永续品种目前仅支持 BTC-USDT-SWAP、ETH-USDT-SWAP。");
            }
            JsonNode spec = market.instrument(instId);
            validateSwapSpec(instId, spec);
            ObjectNode frozenSpec = (ObjectNode) spec.deepCopy();
            boolean suppliedMultiplier = spec.has("ctMult") && !spec.get("ctMult").isNull();
            BigDecimal contractMultiplier = suppliedMultiplier
                    ? positiveDecimal(spec, "ctMult") : BigDecimal.ONE;
            BigDecimal maxLeverage = positiveDecimal(spec, "maxLeverage");
            frozenSpec.put("ctMult", contractMultiplier).put("maxLeverage", maxLeverage);
            return new InstrumentSpec("SWAP", frozenSpec, decimal(spec, "tickSz"), decimal(spec, "lotSz"),
                    decimal(spec, "minSz"), decimal(spec, "ctVal").multiply(contractMultiplier),
                    maxLeverage, contractMultiplier);
        }
        if (!QuantInstruments.spot(instId)) {
            throw bad("请选择有效的 OKX USDT 现货或受支持永续品种。");
        }
        JsonNode spec = market.spotInstrument(instId);
        validateSpotSpec(instId, spec);
        ObjectNode frozenSpec = (ObjectNode) spec.deepCopy();
        frozenSpec.put("ctMult", BigDecimal.ONE).put("maxLeverage", BigDecimal.ONE);
        return new InstrumentSpec("SPOT", frozenSpec, decimal(frozenSpec, "tickSz"),
                decimal(frozenSpec, "lotSz"), decimal(frozenSpec, "minSz"), BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE);
    }

    private void applyContract(QuantResearchBacktestRequest request, InstrumentSpec instrument) {
        ObjectNode payload = request.payload();
        BigDecimal lotSize = request.explicitLotSize()
                ? decimal(payload, "lotSize")
                : defaultStep(instrument.lotSize());
        BigDecimal minSize = request.explicitMinSize()
                ? decimal(payload, "minSize")
                : defaultStep(instrument.minSize());
        BigDecimal priceTick = request.explicitPriceTick()
                ? decimal(payload, "priceTick")
                : instrument.tickSize();
        if (minSize.compareTo(instrument.minSize()) < 0 || minSize.compareTo(MIN_SIZE) < 0
                || minSize.compareTo(MAX_SIZE) > 0) {
            throw bad("最小下单量不得低于交易所 minSz，并须在研究范围 0.000001 至 100 内。");
        }
        if (lotSize.compareTo(instrument.lotSize()) < 0 || lotSize.compareTo(MIN_SIZE) < 0
                || lotSize.compareTo(MAX_SIZE) > 0
                || lotSize.remainder(instrument.lotSize()).signum() != 0) {
            throw bad("数量步长不得低于交易所 lotSz，且必须按其整数倍设置。");
        }
        if (minSize.remainder(lotSize).signum() != 0) {
            throw bad("最小下单量 minSize 必须是数量步长 lotSize 的整数倍。");
        }
        if (priceTick.compareTo(instrument.tickSize()) < 0
                || priceTick.remainder(instrument.tickSize()).signum() != 0) {
            throw bad("价格步长不得低于交易所 tickSz，且必须按其整数倍设置。");
        }
        BigDecimal size;
        if ("SWAP".equals(instrument.marketType())) {
            size = instrument.contractValue();
            if (request.explicitSize() && payload.path("size").decimalValue().compareTo(size) != 0) {
                throw bad("永续合约的每张面值由公开 ctVal 固定为 " + size.stripTrailingZeros().toPlainString() + "。");
            }
        } else {
            size = request.explicitSize() ? decimal(payload, "size") : BigDecimal.ONE;
        }
        if (size.compareTo(MIN_SIZE) < 0 || size.compareTo(MAX_SIZE) > 0) {
            throw bad("合约每单位数量必须在 0.000001 至 100 之间。");
        }
        applyExecutionConstraints(request, instrument);
        payload.put("priceTick", priceTick).put("minSize", minSize)
                .put("lotSize", lotSize).put("size", size)
                .put("maxLeverage", instrument.maxLeverage())
                .put("ctMult", instrument.contractMultiplier());
        payload.set("instrument", instrument.spec().deepCopy());
        payload.put("marketType", instrument.marketType());
    }

    private void applyExecutionConstraints(QuantResearchBacktestRequest request, InstrumentSpec instrument) {
        if (QuantResearchBacktestRequest.EXECUTION_RESEARCH.equals(request.executionMode())) {
            return;
        }
        if ("SPOT".equals(instrument.marketType())) {
            if (request.leverage().compareTo(BigDecimal.ONE) != 0) {
                throw bad("可执行现货验证的 leverage 必须为 1。");
            }
            return;
        }
        if (request.leverage().compareTo(instrument.maxLeverage()) > 0) {
            throw bad("可执行永续验证的 leverage 不得高于公开 maxLeverage："
                    + instrument.maxLeverage().stripTrailingZeros().toPlainString() + "。");
        }
    }

    private void applyFrozenRange(ObjectNode frozen) {
        JsonNode candles = frozen.path("candles");
        if (!candles.isArray() || candles.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "历史行情未返回有效 K 线，回测尚未入队。");
        }
        for (JsonNode candle : candles) exactInstant(candle.path("datetime"), "历史 K 线时间");
        String startAt = QuantResearchDigest.pythonTimestamp(candles.get(0).path("datetime").asText());
        String endAt = QuantResearchDigest.pythonTimestamp(candles.get(candles.size() - 1).path("datetime").asText());
        frozen.put("startAt", startAt).put("endAt", endAt).put("bars", candles.size());
        ObjectNode range = frozen.putObject("dataRange");
        range.put("start", startAt).put("end", endAt);
    }

    private void applyFunding(ObjectNode frozen, QuantResearchBacktestRequest request, InstrumentSpec instrument) {
        ArrayNode events = mapper.createArrayNode();
        if (request.includeFunding()) {
            if (!"SWAP".equals(instrument.marketType())) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                        "现货回测没有资金费；请改用 BTC-USDT-SWAP 或 ETH-USDT-SWAP，或关闭资金费口径。");
            }
            JsonNode candles = frozen.path("candles");
            int warmup = QuantBacktestRequest.warmupBars(request.templateId(), request.bar());
            if (warmup >= candles.size()) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "预热区间占满全部 K 线，无法计算交易期资金费。");
            }
            long interval = request.intervalMillis();
            Instant start = exactInstant(candles.get(warmup).path("datetime"), "资金费交易区间起点");
            Instant endExclusive = exactInstant(candles.get(candles.size() - 1).path("datetime"),
                    "资金费交易区间终点").plusMillis(interval);
            Set<Instant> tradingStarts = new LinkedHashSet<>();
            for (int index = warmup; index < candles.size(); index++) {
                tradingStarts.add(exactInstant(candles.get(index).path("datetime"), "资金费交易区间 K 线时间"));
            }
            JsonNode loaded = market.fundingHistory(request.instId(), start.toEpochMilli(), endExclusive.toEpochMilli());
            if (loaded == null || !loaded.isArray()) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "历史资金费响应格式无效，回测尚未入队。");
            }
            Map<Instant, BigDecimal> unique = new TreeMap<>();
            for (JsonNode row : loaded) {
                Instant time = Instant.ofEpochMilli(exactEpochMillis(row, "time"));
                if (!tradingStarts.contains(time)) {
                    throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                            "资金费结算时间未与交易区间内的 K 线起点对齐。");
                }
                BigDecimal rate = decimal(row, "rate");
                if (rate.abs().compareTo(new BigDecimal("0.01")) > 0) {
                    throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "资金费率超出研究范围。");
                }
                BigDecimal previous = unique.putIfAbsent(time, rate);
                if (previous != null && previous.compareTo(rate) != 0) {
                    throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                            "同一资金费结算时间存在冲突费率。");
                }
            }
            for (Map.Entry<Instant, BigDecimal> entry : unique.entrySet()) {
                events.addObject()
                        .put("datetime", QuantResearchDigest.pythonTimestamp(
                                entry.getKey().toString()))
                        .put("rate", entry.getValue());
            }
            if (events.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                        "所选交易区间内没有可核验的资金费结算事件，请关闭资金费口径或更换区间。");
            }
            frozen.put("fundingSource", "OKX_PUBLIC_REALIZED_FUNDING_RATE");
        }
        frozen.set("fundingEvents", events);
    }

    private ObjectNode verifiedResult(QuantResearchJobRepository.JobRow job, ObjectNode frozen, JsonNode raw) {
        if (raw == null || !raw.isObject()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "量化服务返回了无效回测结果。");
        }
        String codeDigest = frozen.path("strategyCodeDigest").asText();
        Map<String, String> parameterTypes = new LinkedHashMap<>();
        frozen.path("parameterTypes").fields().forEachRemaining(entry -> parameterTypes.put(entry.getKey(), entry.getValue().asText()));
        String expectedInput = QuantResearchDigest.inputDigest(frozen, codeDigest, parameterTypes);
        String expectedRequest = QuantResearchDigest.requestDigest(frozen, codeDigest, parameterTypes);
        if (!expectedInput.equals(raw.path("inputDigest").asText())
                || !expectedRequest.equals(raw.path("requestDigest").asText())) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "回测结果输入摘要与冻结输入不一致，已拒绝保存。");
        }
        if (!frozen.path("strategyVersion").asText().equals(raw.path("strategyVersion").asText())
                || !codeDigest.equals(raw.path("strategyCodeDigest").asText())) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "回测结果策略版本与已冻结版本不一致，已拒绝保存。");
        }
        if (!raw.path("trades").isArray() || !raw.path("equity").isArray()
                || !raw.path("unfilledOrders").isArray() || !raw.path("statistics").isObject()
                || !raw.path("equityReconciliation").isObject() || !raw.path("contract").isObject()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "回测服务结果缺少成交、净值、指标、未成交原因或合约信息，不能验收。");
        }
        if (decimal(raw, "startingBudget").compareTo(frozen.path("capital").decimalValue()) != 0
                || raw.path("seed").asLong(-1) != frozen.path("seed").asLong()
                || !frozen.path("matchingRule").asText().equals(raw.path("matchingRule").asText())) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "回测结果起始预算、随机种子或撮合规则与冻结输入不一致。");
        }
        JsonNode contract = raw.path("contract");
        if (!frozen.path("instId").asText().equals(contract.path("instId").asText())
                || !frozen.path("marketType").asText().equals(contract.path("marketType").asText())) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "回测结果合约身份与冻结输入不一致。");
        }
        for (String field : List.of("size", "priceTick", "minSize", "lotSize")) {
            if (!contract.path(field).isNumber()
                    || contract.path(field).decimalValue().compareTo(frozen.path(field).decimalValue()) != 0) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "回测结果合约约束与冻结输入不一致：" + field + "。");
            }
        }
        verifyExecutionValidation(frozen, raw);
        verifyFundingEvents(frozen, raw);
        verifyLedger(raw);
        ObjectNode result = raw.deepCopy();
        result.put("jobId", job.id()).put("taskType", TASK_TYPE)
                .put("strategyVersion", frozen.path("strategyVersion").asText())
                .put("algorithmVersion", frozen.path("algorithmVersion").asText())
                .put("inputDigest", expectedInput)
                .put("requestDigest", expectedRequest)
                .put("matchingRule", frozen.path("matchingRule").asText());
        return result;
    }

    private void verifyExecutionValidation(ObjectNode frozen, JsonNode result) {
        String mode = frozen.path("executionMode").asText(QuantResearchBacktestRequest.EXECUTION_RESEARCH);
        if (!Set.of(QuantResearchBacktestRequest.EXECUTION_RESEARCH,
                QuantResearchBacktestRequest.EXECUTION_EXECUTABLE).contains(mode)
                || !result.path("executionMode").isTextual()
                || !mode.equals(result.path("executionMode").asText())) {
            throw upstream("回测结果执行模式与冻结输入不一致。");
        }
        JsonNode validation = result.path("executionValidation");
        if (!validation.isObject()) {
            throw upstream("回测结果缺少执行约束与理想撮合边界。");
        }
        requireResultText(validation, "mode", mode, "执行验证模式");
        boolean executable = QuantResearchBacktestRequest.EXECUTION_EXECUTABLE.equals(mode);
        requireResultBoolean(validation, "capitalConstrained", executable, "资金约束标记");
        requireResultBoolean(validation, "liquidityConstrained", executable, "流动性约束标记");
        String marketType = frozen.path("marketType").asText();
        boolean spot = "SPOT".equals(marketType);
        String fundsModel = !executable ? FUNDS_MODEL_RESEARCH
                : spot ? FUNDS_MODEL_SPOT : FUNDS_MODEL_SWAP;
        requireResultText(validation, "fundsModel", fundsModel, "资金模型");

        JsonNode constraints = validation.path("constraints");
        if (!constraints.isObject()) throw upstream("回测结果缺少冻结约束详情。");
        BigDecimal capital = frozen.path("capital").decimalValue();
        BigDecimal leverage = frozen.hasNonNull("leverage")
                ? decimal(frozen, "leverage") : BigDecimal.ONE;
        BigDecimal participation = frozen.hasNonNull("maxVolumeParticipationRate")
                ? decimal(frozen, "maxVolumeParticipationRate") : BigDecimal.ZERO;
        String liquidityPolicy = frozen.path("liquidityPolicy").asText(
                executable ? QuantResearchBacktestRequest.LIQUIDITY_BAR_VOLUME_PARTICIPATION
                        : QuantResearchBacktestRequest.LIQUIDITY_NONE);
        requireResultDecimal(constraints, "startingCapital", capital, "起始资金约束");
        requireResultDecimal(constraints, "leverage", leverage, "杠杆约束");
        requireResultDecimal(constraints, "maxVolumeParticipationRate", participation, "成交量参与率约束");
        requireResultText(constraints, "liquidityPolicy", liquidityPolicy, "流动性规则");
        requireResultText(constraints, "volumeUnit", spot ? VOLUME_UNIT_SPOT : VOLUME_UNIT_SWAP, "成交量单位");
        requireResultText(constraints, "quantityRule", QUANTITY_RULE, "数量规则");

        BigDecimal maxLeverage = frozenLeverageLimit(frozen, spot);
        requireResultDecimal(constraints, "maxLeverage", maxLeverage, "公开最大杠杆");
        JsonNode spotBuyingPower = constraints.get("spotBuyingPower");
        if (spotBuyingPower == null) throw upstream("回测结果缺少现货购买力约束字段。");
        if (spot && executable) {
            requireResultDecimal(constraints, "spotBuyingPower", capital, "现货购买力");
        } else if (!spotBuyingPower.isNull()) {
            throw upstream("非现货可执行验证的 spotBuyingPower 必须为空。");
        }

        JsonNode usage = validation.path("capitalUsage");
        if (!usage.isObject()) throw upstream("回测结果缺少资金占用明细。");
        requireResultDecimal(usage, "initialCapital", capital, "初始资金");
        for (String field : List.of("endingOccupiedCapital", "endingReservedCapital",
                "endingAvailableCapital", "peakOrderNotional")) {
            requireFiniteResultNumber(usage, field, "资金占用");
        }

        JsonNode counts = validation.path("counts");
        if (!counts.isObject()) throw upstream("回测结果缺少资金/流动性拒绝计数。");
        for (String field : List.of("rejectedOrders", "liquidityDeferredOrders", "unfilledAtEnd")) {
            requireNonnegativeResultCount(counts, field);
        }
        if (!executable && counts.path("liquidityDeferredOrders").longValue() != 0) {
            throw upstream("研究回放不得产生流动性递延成交。");
        }

        requireResultText(validation, "matchingModel", MATCHING_MODEL, "撮合模型");
        if (!validation.path("idealizedMatching").isBoolean()
                || !validation.path("idealizedMatching").booleanValue()) {
            throw upstream("回测结果必须明确标记为理想撮合。");
        }
        JsonNode limitations = validation.path("limitations");
        if (!limitations.isArray() || limitations.isEmpty()) {
            throw upstream("回测结果缺少理想撮合或资金模型适用边界。");
        }
        boolean capitalFeasibilityBoundary = false;
        for (JsonNode limitation : limitations) {
            if (!limitation.isTextual() || limitation.asText().isBlank()) {
                throw upstream("回测结果模型边界说明无效。");
            }
            String text = limitation.asText().toLowerCase(java.util.Locale.ROOT);
            if (text.contains("资金可行性") || text.contains("capital feasibility")) {
                capitalFeasibilityBoundary = true;
            }
        }
        if (!executable && !capitalFeasibilityBoundary) {
            throw upstream("研究模式结果必须明确说明不可用于资金可行性判断。");
        }
    }

    private static BigDecimal frozenLeverageLimit(JsonNode frozen, boolean spot) {
        JsonNode value = frozen.path("maxLeverage");
        if (!value.isNumber()) value = frozen.path("instrument").path("maxLeverage");
        if (value.isNumber()) return value.decimalValue();
        if (spot) return BigDecimal.ONE;
        throw upstream("冻结输入缺少公开 maxLeverage，无法验收执行约束。");
    }

    private void verifyFundingEvents(JsonNode frozen, JsonNode result) {
        JsonNode configured = frozen.path("fundingEvents");
        if (!configured.isArray()) throw upstream("冻结输入缺少资金费事件清单。");
        Map<Instant, BigDecimal> allowed = new LinkedHashMap<>();
        for (JsonNode event : configured) {
            Instant at = exactInstant(event.path("datetime"), "冻结资金费结算时间");
            BigDecimal rate = decimal(event, "rate");
            BigDecimal previous = allowed.putIfAbsent(at, rate);
            if (previous != null && previous.compareTo(rate) != 0) {
                throw upstream("冻结输入存在冲突资金费事件。");
            }
        }
        JsonNode funding = result.path("funding");
        if (!funding.isObject()) throw upstream("回测结果缺少资金费结算明细。");
        requireExactResultCount(funding, "eventCount", allowed.size());
        JsonNode events = funding.path("events");
        if (!events.isArray()) throw upstream("回测结果缺少资金费逐笔事件。");
        requireExactResultCount(funding, "chargedCount", events.size());
        BigDecimal totalFee = decimal(funding, "totalFee");
        BigDecimal summedFee = BigDecimal.ZERO;
        Instant previous = null;
        for (JsonNode event : events) {
            Instant at = exactInstant(event.path("datetime"), "结果资金费结算时间");
            if (previous != null && !at.isAfter(previous)) {
                throw upstream("回测结果资金费事件重复、乱序或结算时间不合法。");
            }
            BigDecimal expectedRate = allowed.get(at);
            if (expectedRate == null) {
                throw upstream("回测结果在实际结算时点记入资金费，违反冻结时点对齐。");
            }
            BigDecimal actualRate = decimal(event, "rate");
            if (actualRate.subtract(expectedRate).abs().compareTo(FUNDING_RATE_TOLERANCE) > 0) {
                throw upstream("回测结果资金费结算费率与冻结事件不一致。");
            }
            summedFee = summedFee.add(decimal(event, "fee"));
            previous = at;
        }
        if (summedFee.subtract(totalFee).abs().compareTo(RECONCILIATION_TOLERANCE) > 0) {
            throw upstream("回测结果资金费逐笔费用与资金费总额不一致。");
        }
    }

    private static void requireResultText(JsonNode node, String field, String expected, String label) {
        JsonNode value = node.path(field);
        if (!value.isTextual() || !expected.equals(value.asText())) {
            throw upstream("回测结果" + label + "与冻结输入不一致。");
        }
    }

    private static void requireResultBoolean(JsonNode node, String field, boolean expected, String label) {
        JsonNode value = node.path(field);
        if (!value.isBoolean() || value.booleanValue() != expected) {
            throw upstream("回测结果" + label + "与冻结输入不一致。");
        }
    }

    private static void requireResultDecimal(JsonNode node, String field, BigDecimal expected, String label) {
        JsonNode value = node.path(field);
        if (!value.isNumber() || value.decimalValue().compareTo(expected) != 0) {
            throw upstream("回测结果" + label + "与冻结输入不一致。");
        }
    }

    private static void requireFiniteResultNumber(JsonNode node, String field, String label) {
        JsonNode value = node.path(field);
        if (!value.isNumber() || !Double.isFinite(value.doubleValue())) {
            throw upstream("回测结果" + label + "字段无效：" + field + "。");
        }
    }

    private static void requireNonnegativeResultCount(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) {
            throw upstream("回测结果拒绝计数无效：" + field + "。");
        }
    }

    private static void requireExactResultCount(JsonNode node, String field, long expected) {
        requireNonnegativeResultCount(node, field);
        if (node.path(field).longValue() != expected) {
            throw upstream("回测结果资金费计数与逐笔事件不一致：" + field + "。");
        }
    }

    private void verifyLedger(JsonNode result) {
        JsonNode reconciliation = result.path("equityReconciliation");
        if (!reconciliation.path("balanced").asBoolean(false)) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "回测权益对账未通过。");
        }
        BigDecimal start = decimal(reconciliation, "startingEquity");
        BigDecimal end = decimal(reconciliation, "endingEquity");
        BigDecimal tradeNet = decimal(result.path("statistics"), "tradeNetPnl");
        BigDecimal funding = result.path("funding").path("totalFee").isNumber()
                ? decimal(result.path("funding"), "totalFee") : BigDecimal.ZERO;
        BigDecimal unrealized = decimal(reconciliation, "endingUnrealizedPnl");
        BigDecimal identity = start.add(tradeNet).add(funding).add(unrealized);
        if (identity.subtract(end).abs().compareTo(RECONCILIATION_TOLERANCE) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "首尾权益与逐笔损益对账不一致。");
        }
        JsonNode equity = result.path("equity");
        if (!equity.isEmpty()) {
            JsonNode first = equity.get(0);
            JsonNode last = equity.get(equity.size() - 1);
            if (first.has("openingBalance")
                    && decimal(first, "openingBalance").subtract(start).abs()
                    .compareTo(RECONCILIATION_TOLERANCE) > 0) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "净值曲线起点与研究起始预算不一致。");
            }
            if (last.has("balance")
                    && decimal(last, "balance").subtract(end).abs()
                    .compareTo(RECONCILIATION_TOLERANCE) > 0) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "净值曲线末值与权益对账不一致。");
            }
        }
    }

    private JsonNode snapshot(QuantResearchJobRepository.JobRow row, boolean includeInput,
                              boolean includeEvents) {
        ObjectNode result = mapper.createObjectNode();
        ObjectNode input = readJson(row.inputJson(), mapper.createObjectNode());
        result.put("jobId", row.id()).put("taskType", row.taskType())
                .put("jobType", row.taskType())
                .put("status", row.status()).put("statusLabel", statusLabel(row.status()))
                .put("progress", row.progress()).put("message", row.message())
                .put("idempotencyKey", row.idempotencyKey())
                .put("inputDigest", row.inputDigest()).put("requestDigest", row.requestDigest())
                .put("submissionDigest", row.submissionDigest())
                .put("strategyTemplateId", row.strategyTemplateId())
                .put("strategyVersion", row.strategyVersion())
                .put("algorithmVersion", row.algorithmVersion())
                .put("startingBudget", row.startingBudgetUsdt())
                .put("budgetReferenceUsdt", 200)
                .put("instId", input.path("instId").asText(""))
                .put("bar", input.path("bar").asText(""))
                .put("executionMode", input.path("executionMode").asText(
                        QuantResearchBacktestRequest.EXECUTION_RESEARCH))
                .put("leverage", input.path("leverage").isNumber()
                        ? input.path("leverage").decimalValue() : BigDecimal.ONE)
                .put("liquidityPolicy", input.path("liquidityPolicy").asText(
                        QuantResearchBacktestRequest.LIQUIDITY_NONE))
                .put("maxVolumeParticipationRate", input.path("maxVolumeParticipationRate").isNumber()
                        ? input.path("maxVolumeParticipationRate").decimalValue() : BigDecimal.ZERO)
                .put("maxAttempts", properties.getMaxAttempts())
                .put("attempt", row.attempt()).put("cancelRequested", row.cancelRequested())
                .put("terminal", QuantResearchJobRepository.isTerminal(row.status()))
                .put("createdAt", timestamp(row.createdAtMs()))
                .put("updatedAt", timestamp(row.updatedAtMs()));
        if (row.startedAtMs() != null) result.put("startedAt", timestamp(row.startedAtMs()));
        if (row.finishedAtMs() != null) result.put("finishedAt", timestamp(row.finishedAtMs()));
        if (row.error() != null) result.put("error", row.error());
        if (includeInput) result.set("input", input);
        if (row.resultJson() != null) result.set("result", readJson(row.resultJson(), null));
        if (includeEvents) {
            ArrayNode events = result.putArray("events");
            for (var event : repository.events(row.id(), 0)) events.add(eventSnapshot(event));
        }
        return result;
    }

    private ObjectNode eventSnapshot(QuantResearchJobRepository.EventRow event) {
        ObjectNode item = mapper.createObjectNode();
        item.put("id", event.sequence()).put("sequence", event.sequence()).put("type", event.type())
                .set("data", eventData(event));
        return item;
    }

    private ObjectNode eventData(QuantResearchJobRepository.EventRow event) {
        ObjectNode data = readJson(event.payloadJson(), mapper.createObjectNode());
        if (data instanceof ObjectNode object) {
            object.put("jobId", event.jobId()).put("sequence", event.sequence())
                    .put("type", event.type()).put("occurredAt", timestamp(event.createdAtMs()));
            if (!object.has("terminal")) object.put("terminal", false);
            return object;
        }
        return mapper.createObjectNode();
    }

    private String ssePayload(QuantResearchJobRepository.EventRow event) {
        ObjectNode payload = eventData(event);
        try {
            return mapper.writeValueAsString(payload);
        } catch (Exception exception) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "事件序列化失败。", exception);
        }
    }

    private JsonNode typeSnapshot() {
        boolean persisted = repository.findTypeSetting(TASK_TYPE).isPresent();
        var setting = repository.findTypeSetting(TASK_TYPE);
        boolean typeEnabled = setting.map(QuantResearchJobRepository.TypeSetting::enabled)
                .orElse(properties.isBacktestEnabled());
        ObjectNode result = mapper.createObjectNode();
        result.put("jobsEnabled", properties.isEnabled());
        result.put("scheduleEnabled", properties.isScheduleEnabled());
        ArrayNode types = result.putArray("types");
        ObjectNode type = types.addObject();
        type.put("taskType", TASK_TYPE).put("configured", true)
                .put("enabled", typeEnabled).put("effectiveEnabled", properties.isEnabled() && typeEnabled)
                .put("source", persisted ? "PERSISTED" : "CONFIG")
                .put("reason", !properties.isEnabled() ? "GLOBAL_DISABLED"
                        : typeEnabled ? "ENABLED" : "TASK_TYPE_DISABLED");
        setting.ifPresent(value -> type.put("updatedBy", value.updatedBy())
                .put("updatedAt", timestamp(value.updatedAtMs())));
        return result;
    }

    private QuantResearchJobRepository.JobRow owned(AuthPrincipal actor, String jobId) {
        QuantResearchJobRepository.JobRow row = repository.findById(jobId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "研究任务不存在。"));
        if (!actor.accountId().equals(row.ownerAccountId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "研究任务不存在。");
        }
        return row;
    }

    private byte[] exportCsv(QuantResearchJobRepository.JobRow row, JsonNode snapshot) {
        List<Map<String, String>> rows = new ArrayList<>();
        JsonNode result = snapshot.path("result");
        JsonNode input = snapshot.path("input");
        rows.add(flatRow("job", null, Map.of(
                "jobId", row.id(), "taskType", row.taskType(), "status", row.status(),
                "inputDigest", row.inputDigest(), "requestDigest", row.requestDigest(),
                "strategyVersion", row.strategyVersion(), "algorithmVersion", row.algorithmVersion(),
                "startingBudget", row.startingBudgetUsdt().toPlainString(),
                "budgetReferenceUsdt", "200",
                "executionMode", snapshot.path("executionMode").asText())));
        Map<String, String> inputSummary = new LinkedHashMap<>();
        for (String key : List.of("templateId", "instId", "bar", "bars", "startAt", "endAt", "capital",
                "rate", "slippage", "size", "priceTick", "minSize", "lotSize", "seed", "includeFunding",
                "matchingRule", "strategyVersion", "executionMode", "leverage", "liquidityPolicy",
                "maxVolumeParticipationRate")) {
            if (input.has(key) && input.get(key).isValueNode()) inputSummary.put(key, input.get(key).asText());
        }
        rows.add(flatRow("input", null, inputSummary));
        appendObjects(rows, "trade", result.path("trades"));
        appendObjects(rows, "unfilled", result.path("unfilledOrders"));
        appendObjects(rows, "funding", result.path("funding").path("events"));
        appendObjects(rows, "equity", result.path("equity"));
        appendFlat(rows, "metric", result.path("statistics"));
        appendFlat(rows, "reconciliation", result.path("equityReconciliation"));
        LinkedHashSet<String> columns = new LinkedHashSet<>(List.of("rowType", "rowIndex"));
        for (Map<String, String> entry : rows) columns.addAll(entry.keySet());
        StringBuilder csv = new StringBuilder();
        writeCsvRow(csv, new ArrayList<>(columns));
        for (Map<String, String> entry : rows) {
            List<String> values = new ArrayList<>();
            for (String column : columns) values.add(entry.getOrDefault(column, ""));
            writeCsvRow(csv, values);
        }
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    private void appendObjects(List<Map<String, String>> rows, String type, JsonNode values) {
        if (!values.isArray()) return;
        int index = 0;
        for (JsonNode value : values) {
            Map<String, String> row = new LinkedHashMap<>();
            flatten("", value, row);
            rows.add(flatRow(type, index++, row));
        }
    }

    private void appendFlat(List<Map<String, String>> rows, String type, JsonNode value) {
        if (!value.isObject()) return;
        Map<String, String> row = new LinkedHashMap<>();
        flatten("", value, row);
        rows.add(flatRow(type, null, row));
    }

    private static Map<String, String> flatRow(String type, Integer index, Map<String, String> values) {
        Map<String, String> row = new LinkedHashMap<>();
        row.put("rowType", type);
        row.put("rowIndex", index == null ? "" : Integer.toString(index));
        values.forEach((key, value) -> row.put(type + "." + key, value));
        return row;
    }

    private void flatten(String prefix, JsonNode node, Map<String, String> row) {
        if (node == null || node.isNull()) return;
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                String key = prefix.isEmpty() ? entry.getKey() : prefix + "." + entry.getKey();
                flatten(key, entry.getValue(), row);
            }
            return;
        }
        if (node.isValueNode()) row.put(prefix, node.asText());
        else if (node.isArray()) row.put(prefix, node.toString());
    }

    private static void writeCsvRow(StringBuilder output, List<String> values) {
        for (int index = 0; index < values.size(); index++) {
            if (index > 0) output.append(',');
            String value = values.get(index);
            if (value.contains(",") || value.contains("\"") || value.contains("\n") || value.contains("\r")) {
                output.append('"').append(value.replace("\"", "\"\"")).append('"');
            } else {
                output.append(value);
            }
        }
        output.append('\n');
    }

    private Submission parseSubmission(JsonNode body) {
        if (body == null || !body.isObject()) throw bad("研究任务请求必须是 JSON 对象。");
        body.fieldNames().forEachRemaining(field -> {
            if (!Set.of("taskType", "idempotencyKey", "input").contains(field)) {
                throw bad("不支持的研究任务字段：" + field + "。");
            }
        });
        String type = body.path("taskType").asText("");
        if (!TASK_TYPE.equals(type)) throw bad("taskType 仅支持 BACKTEST。");
        String key = body.path("idempotencyKey").asText("");
        if (key.isBlank() || key.length() > 128 || key.matches(".*[\\r\\n\\u0000-\\u001f].*")) {
            throw bad("idempotencyKey 必须是 1 至 128 个字符的单行文本。");
        }
        JsonNode input = body.get("input");
        if (input == null || !input.isObject()) throw bad("缺少回测 input 对象。");
        return new Submission(type, key, input);
    }

    private static void validateSwapSpec(String instId, JsonNode spec) {
        if (spec == null || !spec.isObject() || !instId.equals(spec.path("instId").asText())
                || !"linear".equals(spec.path("ctType").asText())
                || !"USDT".equals(spec.path("settleCcy").asText())
                || !"live".equals(spec.path("state").asText())) {
            throw upstream("公开永续合约规格与所选品种不匹配或当前不可用。");
        }
        if (!instId.substring(0, instId.indexOf('-')).equals(spec.path("ctValCcy").asText())) {
            throw upstream("公开永续合约面值币种与所选品种不匹配。");
        }
        for (String key : List.of("tickSz", "lotSz", "minSz", "ctVal")) {
            BigDecimal value = decimal(spec, key);
            if (value.signum() <= 0) throw upstream("公开永续合约规格缺少有效约束。");
        }
    }

    private static void validateSpotSpec(String instId, JsonNode spec) {
        if (spec == null || !spec.isObject() || !instId.equals(spec.path("instId").asText())
                || !"USDT".equals(spec.path("quoteCcy").asText())
                || !"live".equals(spec.path("state").asText())) {
            throw upstream("公开现货规格与所选品种不匹配或当前不可用。");
        }
        for (String key : List.of("tickSz", "lotSz", "minSz")) {
            if (decimal(spec, key).signum() <= 0) throw upstream("公开现货规格缺少有效约束。");
        }
    }

    private static BigDecimal defaultStep(BigDecimal exchangeMinimum) {
        return exchangeMinimum.max(MIN_SIZE).setScale(Math.max(exchangeMinimum.stripTrailingZeros().scale(), 6),
                RoundingMode.UNNECESSARY);
    }

    private static BigDecimal positiveDecimal(JsonNode node, String field) {
        BigDecimal value = decimal(node, field);
        if (value.signum() <= 0) throw upstream("公开合约规格缺少有效约束：" + field + "。");
        return value;
    }

    private static Instant exactInstant(JsonNode node, String field) {
        if (node == null || !node.isTextual() || node.asText().isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, field + " 必须为有效时间文本。");
        }
        Instant value;
        try {
            value = Instant.parse(node.asText());
        } catch (RuntimeException exception) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, field + " 格式无效。");
        }
        if (value.getNano() % 1_000_000 != 0) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    field + " 不得包含亚毫秒精度，回测时点不能被截断。");
        }
        return value;
    }

    private static long exactEpochMillis(JsonNode row, String field) {
        JsonNode node = row == null ? null : row.get(field);
        BigDecimal value;
        try {
            if (node != null && node.isNumber()) value = node.decimalValue();
            else if (node != null && node.isTextual()) value = new BigDecimal(node.asText());
            else throw new NumberFormatException();
        } catch (NumberFormatException exception) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "资金费结算 " + field + " 必须为精确毫秒数值。");
        }
        try {
            long millis = value.longValueExact();
            if (millis <= 0) throw new ArithmeticException();
            return millis;
        } catch (ArithmeticException exception) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "资金费结算 " + field + " 必须为整数毫秒，不得截断小数部分。");
        }
    }

    private static BigDecimal decimal(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isNumber()) {
            return value.decimalValue();
        } else if (value.isTextual()) {
            try {
                return new BigDecimal(value.asText());
            } catch (NumberFormatException ignored) {
                // Fall through to the shared validation error.
            }
        }
        throw upstream("缺少有效的数值字段：" + field + "。");
    }

    private ObjectNode readJson(String value, ObjectNode fallback) {
        try {
            JsonNode parsed = mapper.readTree(value);
            return parsed instanceof ObjectNode object ? object : fallback;
        } catch (Exception exception) {
            return fallback;
        }
    }

    private String write(JsonNode value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception exception) {
            throw new IllegalStateException("JSON 序列化失败。", exception);
        }
    }

    private byte[] jsonBytes(JsonNode value) {
        try {
            return mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(value);
        } catch (Exception exception) {
            throw new IllegalStateException("JSON 导出序列化失败。", exception);
        }
    }

    private static String timestamp(long epochMillis) {
        return Instant.ofEpochMilli(epochMillis).toString();
    }

    private static String statusLabel(String status) {
        return switch (status) {
            case QuantResearchJobRepository.QUEUED -> "排队中";
            case QuantResearchJobRepository.RUNNING -> "运行中";
            case QuantResearchJobRepository.SUCCEEDED -> "已完成";
            case QuantResearchJobRepository.FAILED -> "失败";
            case QuantResearchJobRepository.CANCELLED -> "已取消";
            default -> "未知";
        };
    }

    private void requireEnabled() {
        if (!properties.isEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "研究任务入口已关闭（RESEARCH_JOBS_ENABLED=false）。");
        }
        if (!taskTypeEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "历史回测任务已单项停用。");
        }
    }

    private static String blankToNull(String value, boolean uppercase) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.trim();
        return uppercase ? normalized.toUpperCase() : normalized;
    }

    private static String safeFailure(Exception exception) {
        String message = exception.getMessage();
        if (message == null || message.isBlank()) return "研究回测执行失败，未生成可验收结果。";
        return message.length() <= 1200 ? message : message.substring(0, 1200);
    }

    private static ResponseStatusException bad(String detail) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail);
    }

    private static ResponseStatusException upstream(String detail) {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, detail);
    }

    record ExportFile(String filename, String contentType, byte[] content) { }
    private record Submission(String taskType, String idempotencyKey, JsonNode input) { }
    private record InstrumentSpec(String marketType, JsonNode spec, BigDecimal tickSize,
                                  BigDecimal lotSize, BigDecimal minSize, BigDecimal contractValue,
                                  BigDecimal maxLeverage, BigDecimal contractMultiplier) { }
    private record Catalog(String currentVersion, List<String> versions, String codeDigest,
                           String algorithmVersion, Map<String, String> parameterTypes) {
        String resolve(String requested) {
            if (requested == null) return currentVersion;
            if (!versions.contains(requested)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "所选策略版本不在服务端白名单中：" + requested + "。");
            }
            return requested;
        }
    }
}
