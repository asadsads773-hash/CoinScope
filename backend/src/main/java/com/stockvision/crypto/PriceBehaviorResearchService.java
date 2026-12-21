package com.stockvision.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.auth.AuthPrincipal;
import com.stockvision.crypto.PriceBehaviorEvaluator.Evaluation;
import com.stockvision.crypto.PriceBehaviorEvaluator.InputWindow;
import com.stockvision.crypto.PriceBehaviorEvaluator.Outcome;
import com.stockvision.crypto.PriceBehaviorEvaluator.Plan;
import com.stockvision.crypto.PriceBehaviorEvaluator.SourceObservation;
import com.stockvision.crypto.PriceBehaviorEvaluator.Zone;
import com.stockvision.crypto.PriceBehaviorCandleSource.Snapshot;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * Price behavior research: reads persisted 07/08 observations, evaluates the
 * subsequent price path, persists every observation separately and exposes
 * owner-scoped research tasks. It has no order, account or credential path.
 */
@Service
public class PriceBehaviorResearchService {
    static final String TASK_TYPE = "PRICE_BEHAVIOR";
    static final String TIMEFRAME = "4H";
    static final List<String> INSTRUMENTS = WorkbenchOpportunityService.INSTRUMENTS;
    static final String SYSTEM_OWNER = "system";
    static final int DEFAULT_MAX_RANGE_DAYS = 31;
    private static final long DEFAULT_LEASE_MS = 120_000;
    private static final int DEFAULT_MAX_ATTEMPTS = 3;
    private static final Logger LOGGER = LoggerFactory.getLogger(PriceBehaviorResearchService.class);
    private static final int MAX_LIST_LIMIT = 200;
    private static final Set<String> TRIGGERED_OUTCOMES = Set.of(
            "BREAKOUT", "INVALIDATED", "REVERSED", "UNRESOLVED", "PENDING", "DATA_GAP");
    private static final Set<String> RESOLVED_OUTCOMES = Set.of(
            "BREAKOUT", "INVALIDATED", "REVERSED", "UNRESOLVED");

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final PriceBehaviorCandleSource candles;
    private final Clock clock;
    private final boolean readEnabled;
    private final boolean runEnabled;
    private final boolean scheduleEnabled;
    private final int defaultForwardBars;
    private final int maxObservations;
    private final int maxRangeDays;
    private final long leaseMs;
    private final int maxAttempts;
    private final String workerId;
    private final TransactionTemplate transactions;
    private final Executor executor;
    private final ExecutorService ownedExecutor;

    @Autowired
    public PriceBehaviorResearchService(JdbcTemplate jdbc, ObjectMapper mapper, PriceBehaviorCandleSource candles,
            @Value("${coinscope.price-behavior.read-enabled:false}") boolean readEnabled,
            @Value("${coinscope.price-behavior.run-enabled:false}") boolean runEnabled,
            @Value("${coinscope.price-behavior.schedule-enabled:false}") boolean scheduleEnabled,
            @Value("${coinscope.price-behavior.forward-bars:6}") int forwardBars,
            @Value("${coinscope.price-behavior.max-observations:200}") int maxObservations,
            @Value("${coinscope.price-behavior.max-range-days:31}") int maxRangeDays,
            @Value("${coinscope.price-behavior.lease-ms:120000}") long leaseMs,
            @Value("${coinscope.price-behavior.max-attempts:3}") int maxAttempts) {
        this(jdbc, mapper, candles, readEnabled, runEnabled, scheduleEnabled, forwardBars, maxObservations,
                maxRangeDays, Clock.systemUTC(), null, leaseMs, maxAttempts);
    }

    PriceBehaviorResearchService(JdbcTemplate jdbc, ObjectMapper mapper, PriceBehaviorCandleSource candles,
            boolean readEnabled, boolean runEnabled, boolean scheduleEnabled, int forwardBars,
            int maxObservations, int maxRangeDays, Clock clock, Executor executor) {
        this(jdbc, mapper, candles, readEnabled, runEnabled, scheduleEnabled, forwardBars, maxObservations,
                maxRangeDays, clock, executor, DEFAULT_LEASE_MS, DEFAULT_MAX_ATTEMPTS);
    }

    PriceBehaviorResearchService(JdbcTemplate jdbc, ObjectMapper mapper, PriceBehaviorCandleSource candles,
            boolean readEnabled, boolean runEnabled, boolean scheduleEnabled, int forwardBars,
            int maxObservations, int maxRangeDays, Clock clock, Executor executor,
            long leaseMs, int maxAttempts) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.candles = candles;
        this.readEnabled = readEnabled;
        this.runEnabled = runEnabled;
        this.scheduleEnabled = scheduleEnabled;
        this.defaultForwardBars = clamp(forwardBars, PriceBehaviorEvaluator.MIN_HORIZON,
                PriceBehaviorEvaluator.MAX_HORIZON);
        this.maxObservations = clamp(maxObservations, 1, 1000);
        this.maxRangeDays = clamp(maxRangeDays, 1, 366);
        this.clock = clock;
        this.leaseMs = Math.max(10_000, leaseMs);
        this.maxAttempts = clamp(maxAttempts, 1, 10);
        this.workerId = "price-behavior-" + UUID.randomUUID();
        this.transactions = jdbc.getDataSource() == null ? null
                : new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        if (executor == null) {
            this.ownedExecutor = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "price-behavior-research");
                thread.setDaemon(true);
                return thread;
            });
            this.executor = this.ownedExecutor;
        } else {
            this.ownedExecutor = null;
            this.executor = executor;
        }
    }

    @PreDestroy
    void shutdown() {
        if (ownedExecutor != null) ownedExecutor.shutdownNow();
    }

    public JsonNode status() {
        ObjectNode result = mapper.createObjectNode();
        result.put("taskType", TASK_TYPE)
                .put("enabled", readEnabled)
                .put("readEnabled", readEnabled)
                .put("runEnabled", runEnabled)
                .put("scheduleEnabled", scheduleEnabled && runEnabled)
                .put("typeEnabled", typeEnabled())
                .put("algorithmVersion", PriceBehaviorEvaluator.VERSION)
                .put("zoneVersion", WorkbenchStructureCalculator.VERSION)
                .put("forwardBars", defaultForwardBars)
                .put("leaseMs", leaseMs)
                .put("maxAttempts", maxAttempts);
        ObjectNode limits = result.putObject("limits");
        limits.put("minHorizon", PriceBehaviorEvaluator.MIN_HORIZON)
                .put("maxHorizon", PriceBehaviorEvaluator.MAX_HORIZON)
                .put("maxObservations", maxObservations)
                .put("maxRangeDays", maxRangeDays);
        ArrayNode instruments = result.putArray("instruments");
        INSTRUMENTS.forEach(instruments::add);
        result.set("typeSetting", typeSetting());
        return result;
    }

    public JsonNode types() {
        ObjectNode result = mapper.createObjectNode();
        result.put("jobsEnabled", readEnabled && runEnabled)
                .put("scheduleEnabled", scheduleEnabled && runEnabled);
        ArrayNode types = result.putArray("types");
        ObjectNode setting = typeSetting();
        setting.put("configured", true);
        types.add(setting);
        return result;
    }

    // ---------------------------------------------------------------- read

    public JsonNode summary(Instant rawFrom, Instant rawTo, Integer rawHorizon) {
        requireRead();
        Range range = range(rawFrom, rawTo, 30);
        int horizon = horizon(rawHorizon);
        List<ObservationRow> rows = queryObservations(null, null, null, range.from(), range.to(), horizon, null);
        return aggregate(rows, range, horizon);
    }

    public JsonNode observations(String rawInstId, String rawDirection, String rawOutcome, Instant rawFrom,
            Instant rawTo, Integer rawHorizon, int rawLimit, int rawOffset) {
        requireRead();
        Range range = range(rawFrom, rawTo, 30);
        int horizon = horizon(rawHorizon);
        int limit = clamp(rawLimit, 1, MAX_LIST_LIMIT);
        int offset = Math.max(0, rawOffset);
        String instId = rawInstId == null || rawInstId.isBlank() ? null
                : rawInstId.trim().toUpperCase(Locale.ROOT);
        if (instId != null && !INSTRUMENTS.contains(instId)) {
            throw badRequest("仅支持 BTC、XAU、QQQ、SPY 的 OKX USDT 永续合约。");
        }
        String direction = normalizeDirection(rawDirection);
        String outcome = normalizeOutcome(rawOutcome);
        List<ObservationRow> all = queryObservations(instId, direction, outcome, range.from(), range.to(),
                horizon, null);
        ObjectNode result = mapper.createObjectNode().put("enabled", true)
                .put("horizonBars", horizon).put("total", all.size())
                .put("limit", limit).put("offset", offset);
        ArrayNode items = result.putArray("items");
        for (int index = offset; index < all.size() && index < offset + limit; index++) {
            items.add(observationNode(all.get(index), false));
        }
        return result;
    }

    public JsonNode observation(long id) {
        requireRead();
        List<ObservationRow> rows = jdbc.query("""
                SELECT * FROM price_behavior_observation WHERE id=?
                """, (result, row) -> row(result), id);
        if (rows.isEmpty()) throw new ResourceNotFound("价格行为观察记录不存在。");
        return observationNode(rows.getFirst(), true);
    }

    // -------------------------------------------------------------- tasks

    public JsonNode listTasks(AuthPrincipal principal, int rawLimit) {
        return listTasks(principal, rawLimit, null);
    }

    public JsonNode listTasks(AuthPrincipal principal, int rawLimit, String rawIdempotencyKey) {
        requireRead();
        int limit = clamp(rawLimit, 1, MAX_LIST_LIMIT);
        String idempotencyKey = rawIdempotencyKey == null || rawIdempotencyKey.isBlank()
                ? null : rawIdempotencyKey.trim();
        if (idempotencyKey != null && idempotencyKey.length() > 120) {
            throw badRequest("idempotencyKey 不能超过 120 个字符。");
        }
        List<TaskRow> rows;
        if (idempotencyKey == null) {
            rows = jdbc.query("""
                    SELECT * FROM price_behavior_task
                    WHERE task_type=? AND owner_account_id=?
                    ORDER BY created_at_ms DESC, task_id DESC LIMIT ?
                    """, (result, row) -> taskRow(result), TASK_TYPE, principal.accountId(), limit);
        } else {
            rows = jdbc.query("""
                    SELECT * FROM price_behavior_task
                    WHERE task_type=? AND owner_account_id=? AND idempotency_key=?
                    ORDER BY created_at_ms DESC, task_id DESC LIMIT ?
                    """, (result, row) -> taskRow(result), TASK_TYPE, principal.accountId(), idempotencyKey,
                    limit);
        }
        ObjectNode result = mapper.createObjectNode();
        ArrayNode items = result.putArray("items");
        for (TaskRow row : rows) items.add(taskNode(row));
        result.put("total", rows.size());
        return result;
    }

    public JsonNode getTask(AuthPrincipal principal, String taskId) {
        requireRead();
        TaskRow row = findTask(taskId);
        if (row == null || !row.ownerAccountId().equals(principal.accountId())) {
            throw new ResourceNotFound("价格行为研究任务不存在。");
        }
        return taskDetailNode(row);
    }

    public JsonNode submit(AuthPrincipal principal, JsonNode body) {
        requireRead();
        if (!runEnabled) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "价格行为研究任务尚未启用。");
        }
        if (!typeEnabled()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "价格行为研究任务类型已停用。");
        }
        if (body == null || !body.isObject()) throw badRequest("请求体必须是 JSON 对象。");
        TaskRequest taskRequest = parseTaskRequest(body);
        TaskInput input = resolveTaskInput(taskRequest);
        String idempotencyKey = text(body, "idempotencyKey");
        if (idempotencyKey == null || idempotencyKey.length() < 4 || idempotencyKey.length() > 120) {
            throw badRequest("idempotencyKey 长度应为 4 至 120。");
        }
        String requestDigest = requestDigest(taskRequest);
        TaskRow existing = jdbc.query("""
                SELECT * FROM price_behavior_task
                WHERE owner_account_id=? AND task_type=? AND idempotency_key=?
                """, (result, row) -> taskRow(result), principal.accountId(), TASK_TYPE, idempotencyKey)
                .stream().findFirst().orElse(null);
        if (existing != null) {
            if (!existing.requestDigest().equals(requestDigest)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "幂等键已用于不同的价格行为研究输入。");
            }
            return taskDetailNode(existing);
        }
        String taskId;
        try {
            taskId = createTask(principal.username(), principal.accountId(), idempotencyKey, requestDigest,
                    input);
        } catch (DuplicateKeyException raced) {
            TaskRow concurrent = jdbc.query("""
                    SELECT * FROM price_behavior_task
                    WHERE owner_account_id=? AND task_type=? AND idempotency_key=?
                    """, (result, row) -> taskRow(result), principal.accountId(), TASK_TYPE, idempotencyKey)
                    .stream().findFirst().orElseThrow(() -> raced);
            if (!concurrent.requestDigest().equals(requestDigest)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "幂等键已用于不同的价格行为研究输入。");
            }
            return taskDetailNode(concurrent);
        }
        dispatch(taskId);
        return taskDetailNode(findTask(taskId));
    }

    public JsonNode setTypeEnabled(AuthPrincipal principal, boolean enabled) {
        requireRead();
        long now = clock.millis();
        if (jdbc.update("UPDATE price_behavior_type_setting SET enabled=?, updated_by=?, updated_at_ms=? WHERE task_type=?",
                enabled, principal.username(), now, TASK_TYPE) == 0) {
            jdbc.update("""
                    INSERT INTO price_behavior_type_setting(task_type, enabled, updated_by, updated_at_ms)
                    VALUES (?, ?, ?, ?)
                    """, TASK_TYPE, enabled, principal.username(), now);
        }
        return typeSetting();
    }

    @Scheduled(initialDelayString = "${coinscope.price-behavior.initial-delay-ms:60000}",
            fixedDelayString = "${coinscope.price-behavior.scan-delay-ms:300000}",
            scheduler = "workbenchOpportunityScheduler")
    void scheduledScan() {
        if (!readEnabled || !runEnabled || !scheduleEnabled || !typeEnabled()) return;
        try {
            recoverPendingTasks();
            Instant boundary = WorkbenchOpportunityService.currentBoundary(clock.instant(), 60_000);
            String idempotencyKey = "schedule|zones-v1|" + PriceBehaviorEvaluator.VERSION + "|" + boundary;
            String requestDigest = digest(Map.of("taskType", TASK_TYPE, "scheduleBoundary", boundary.toString(),
                    "algorithmVersion", PriceBehaviorEvaluator.VERSION));
            TaskRow existing = jdbc.query("""
                    SELECT * FROM price_behavior_task
                    WHERE owner_account_id=? AND task_type=? AND idempotency_key=?
                    """, (result, row) -> taskRow(result), SYSTEM_OWNER, TASK_TYPE, idempotencyKey)
                    .stream().findFirst().orElse(null);
            if (existing != null) return;
            TaskInput input = new TaskInput(INSTRUMENTS, boundary.minus(Duration.ofDays(7)), boundary,
                    defaultForwardBars);
            String taskId;
            try {
                taskId = createTask(SYSTEM_OWNER, SYSTEM_OWNER, idempotencyKey, requestDigest, input);
            } catch (DuplicateKeyException raced) {
                return;
            }
            dispatch(taskId);
        } catch (RuntimeException failure) {
            LOGGER.warn("Price behavior scheduled scan failed", failure);
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    void recoverOnStartup() {
        recoverPendingTasks();
    }

    void recoverPendingTasks() {
        if (!runEnabled) return;
        try {
            recoverStaleTasks();
            List<String> queued = jdbc.queryForList("""
                    SELECT task_id FROM price_behavior_task
                    WHERE task_type=? AND status='QUEUED'
                    ORDER BY created_at_ms ASC, task_id ASC LIMIT 100
                    """, String.class, TASK_TYPE);
            for (String taskId : queued) dispatch(taskId);
        } catch (RuntimeException failure) {
            LOGGER.warn("Price behavior pending task recovery failed", failure);
        }
    }

    private void recoverStaleTasks() {
        long now = clock.millis();
        List<String> expired = jdbc.queryForList("""
                SELECT task_id FROM price_behavior_task
                WHERE task_type=? AND status='RUNNING'
                  AND (lease_until_ms IS NULL OR lease_until_ms < ?)
                ORDER BY created_at_ms ASC, task_id ASC LIMIT 100
                """, String.class, TASK_TYPE, now);
        for (String taskId : expired) {
            try {
                inTransaction(() -> {
                    TaskRow row = lockTask(taskId);
                    if (row == null || !"RUNNING".equals(row.status())
                            || row.leaseUntilMs() != null && row.leaseUntilMs() >= now) return null;
                    ObjectNode expiredEvent = eventState(row)
                            .put("previousAttempt", row.attempt())
                            .put("message", "任务执行租约已失效。");
                    if (row.leaseUntilMs() == null) expiredEvent.putNull("leaseExpiredAt");
                    else expiredEvent.put("leaseExpiredAt",
                            Instant.ofEpochMilli(row.leaseUntilMs()).toString());
                    appendEventLocked(row, "lease_expired", expiredEvent, now);
                    boolean exhausted = row.attempt() >= row.maxAttempts();
                    boolean missingInput = row.inputJson() == null || row.inputJson().isBlank();
                    if (exhausted || missingInput) {
                        String reason = missingInput
                                ? "TASK_INTERRUPTED/FROZEN_INPUT_UNAVAILABLE: 服务重启或任务租约失效，"
                                        + "任务缺少冻结输入，无法恢复。"
                                : "TASK_INTERRUPTED: 服务重启或任务租约超时，尝试次数已用尽。";
                        jdbc.update("""
                                UPDATE price_behavior_task
                                SET status='FAILED', progress=100, failure_reason=?,
                                    lease_owner=NULL, lease_until_ms=NULL, finished_at_ms=?, updated_at_ms=?
                                WHERE task_id=? AND status='RUNNING'
                                """, reason, now, now, taskId);
                        TaskRow failed = findTask(taskId);
                        appendEventLocked(failed, "failed", completedOrFailedEvent(failed, reason), now);
                    } else {
                        jdbc.update("""
                                UPDATE price_behavior_task
                                SET status='QUEUED', progress=0, failure_reason=NULL,
                                    lease_owner=NULL, lease_until_ms=NULL,
                                    recovery_count=recovery_count+1, updated_at_ms=?
                                WHERE task_id=? AND status='RUNNING'
                                """, now, taskId);
                        TaskRow queued = findTask(taskId);
                        appendEventLocked(queued, "requeued", eventState(queued)
                                .put("message", "租约失效后保留冻结输入，等待重新领取。")
                                .put("retryAttempt", queued.attempt() + 1), now);
                    }
                    return null;
                });
            } catch (RuntimeException failure) {
                LOGGER.warn("Price behavior stale task {} recovery failed", taskId, failure);
            }
        }
    }

    private String createTask(String username, String accountId, String idempotencyKey, String requestDigest,
            TaskInput input) {
        FrozenInput frozenInput = freezeInput(input);
        String frozenJson = json(frozenInputNode(frozenInput));
        String inputDigest = sha256(frozenJson);
        String taskId = "pb-" + UUID.randomUUID();
        long now = clock.millis();
        ObjectNode parameters = mapper.createObjectNode();
        ArrayNode ids = parameters.putArray("instIds");
        input.instIds().forEach(ids::add);
        parameters.put("from", input.from().toString()).put("to", input.to().toString())
                .put("horizonBars", input.horizonBars());
        inTransaction(() -> {
            jdbc.update("""
                    INSERT INTO price_behavior_task(task_id,task_type,owner_username,owner_account_id,
                      idempotency_key,request_digest,input_digest,algorithm_version,parameters_json,input_json,
                      status,progress,attempt,max_attempts,recovery_count,created_at_ms,updated_at_ms)
                    VALUES(?,?,?,?,?,?,?,?,?,?,'QUEUED',0,0,?,0,?,?)
                    """, taskId, TASK_TYPE, username, accountId, idempotencyKey, requestDigest, inputDigest,
                    PriceBehaviorEvaluator.VERSION, json(parameters), frozenJson, maxAttempts, now, now);
            TaskRow row = findTask(taskId);
            appendEventLocked(row, "queued", eventState(row)
                    .put("message", "价格行为研究任务已登记并冻结输入。")
                    .put("observationCount", frozenInput.observations().size()), now);
            return null;
        });
        return taskId;
    }

    // ------------------------------------------------------------ execution

    public void execute(String taskId) {
        TaskRow task = claimTask(taskId);
        if (task == null) return;
        try {
            FrozenInput frozen = readFrozenInput(task);
            TaskInput input = frozen.input();
            List<SourceObservation> observations = frozen.observations();
            Map<String, Snapshot> snapshots = frozen.snapshots();
            Map<String, String> marketErrors = frozen.marketErrors();
            int created = 0;
            int reused = 0;
            int updated = 0;
            int ignoredCorrections = 0;
            int processed = 0;
            for (SourceObservation observation : observations) {
                Snapshot snapshot = snapshots.get(observation.instId());
                Evaluation evaluation = snapshot == null
                        ? unavailable(observation, input.horizonBars(), marketErrors.get(observation.instId()))
                        : PriceBehaviorEvaluator.evaluate(observation, snapshot.closedBars(), input.horizonBars(),
                                snapshot.source());
                PersistOutcome outcome = persistSample(task, evaluation, input);
                if (outcome.created()) created++;
                if (outcome.reused()) reused++;
                if (outcome.updated()) updated++;
                if (outcome.ignoredCorrection()) ignoredCorrections++;
                processed++;
                if (observations.size() >= 20 && processed % 20 == 0) {
                    updateProgress(task, observedProgress(processed, observations.size()));
                }
            }
            refreshOverlap(task, input.from(), input.to(), input.horizonBars());
            updateProgress(task, 80);
            Range range = new Range(input.from(), input.to());
            List<ObservationRow> rows = queryObservations(null, null, null, range.from(), range.to(),
                    input.horizonBars(), null);
            ObjectNode result = (ObjectNode) aggregate(rows, range, input.horizonBars());
            result.put("taskId", taskId).put("inputDigest", task.inputDigest())
                    .put("newSampleCount", created).put("reusedSampleCount", reused)
                    .put("updatedSampleCount", updated).put("ignoredCorrectionCount", ignoredCorrections)
                    .put("observationCount", observations.size());
            ObjectNode errors = result.putObject("marketErrors");
            marketErrors.forEach(errors::put);
            String resultJson = json(result);
            if (!completeTask(task, resultJson, digest(readMap(result)))) throw new LeaseLostException();
        } catch (LeaseLostException lost) {
            LOGGER.info("Price behavior task {} lost its lease before completion", taskId);
        } catch (FrozenInputException failure) {
            failTask(task, failure.getMessage());
        } catch (RuntimeException failure) {
            String reason = (failure.getClass().getSimpleName() + ": "
                    + (failure.getMessage() == null ? "" : failure.getMessage())).trim();
            failTask(task, reason);
            LOGGER.warn("Price behavior task {} failed", taskId, failure);
        }
    }

    private TaskRow claimTask(String taskId) {
        return inTransaction(() -> {
            long now = clock.millis();
            int changed = jdbc.update("""
                    UPDATE price_behavior_task
                    SET status='RUNNING', progress=5, attempt=attempt+1, lease_owner=?,
                        lease_until_ms=?, started_at_ms=COALESCE(started_at_ms, ?),
                        finished_at_ms=NULL, failure_reason=NULL, updated_at_ms=?
                    WHERE task_id=? AND task_type=? AND status='QUEUED'
                    """, workerId, now + leaseMs, now, now, taskId, TASK_TYPE);
            if (changed != 1) return null;
            TaskRow claimed = findTask(taskId);
            appendEventLocked(claimed, "running", eventState(claimed)
                    .put("message", "已领取任务并校验冻结输入。")
                    .put("recovered", claimed.recoveryCount() > 0), now);
            return claimed;
        });
    }

    private boolean completeTask(TaskRow task, String resultJson, String resultDigest) {
        return inTransaction(() -> {
            long now = clock.millis();
            int changed = jdbc.update("""
                    UPDATE price_behavior_task
                    SET status='SUCCEEDED', progress=100, result_summary_json=?, result_digest=?,
                        failure_reason=NULL, lease_owner=NULL, lease_until_ms=NULL,
                        finished_at_ms=?, updated_at_ms=?
                    WHERE task_id=? AND status='RUNNING' AND lease_owner=? AND attempt=?
                    """, resultJson, resultDigest, now, now, task.taskId(), workerId, task.attempt());
            if (changed != 1) return false;
            TaskRow completed = findTask(task.taskId());
            ObjectNode payload = completedOrFailedEvent(completed, null);
            payload.set("result", readJson(resultJson));
            appendEventLocked(completed, "completed", payload, now);
            return true;
        });
    }

    private void failTask(TaskRow task, String reason) {
        String limited = limit(reason == null || reason.isBlank() ? "价格行为研究任务执行失败。" : reason, 900);
        boolean changed = inTransaction(() -> {
            long now = clock.millis();
            int changedRows = jdbc.update("""
                    UPDATE price_behavior_task
                    SET status='FAILED', progress=100, failure_reason=?, lease_owner=NULL,
                        lease_until_ms=NULL, finished_at_ms=?, updated_at_ms=?
                    WHERE task_id=? AND status='RUNNING' AND lease_owner=? AND attempt=?
                    """, limited, now, now, task.taskId(), workerId, task.attempt());
            if (changedRows != 1) return false;
            TaskRow failed = findTask(task.taskId());
            appendEventLocked(failed, "failed", completedOrFailedEvent(failed, limited), now);
            return true;
        });
        if (!changed) LOGGER.info("Price behavior task {} failure ignored after lease loss", task.taskId());
    }

    private void updateProgress(TaskRow task, int progress) {
        int changed = inTransaction(() -> jdbc.update("""
                UPDATE price_behavior_task SET progress=?, updated_at_ms=?
                WHERE task_id=? AND status='RUNNING' AND lease_owner=? AND attempt=?
                """, progress, clock.millis(), task.taskId(), workerId, task.attempt()));
        if (changed != 1) throw new LeaseLostException();
    }

    private void dispatch(String taskId) {
        try {
            executor.execute(() -> execute(taskId));
        } catch (RuntimeException failure) {
            LOGGER.warn("Price behavior task {} dispatch failed; it remains recoverable", taskId, failure);
        }
    }

    private static int observedProgress(int processed, int total) {
        if (total <= 0) return 60;
        return Math.min(70, 10 + (int) Math.round(60.0 * processed / total));
    }

    private Evaluation unavailable(SourceObservation observation, int horizonBars, String reason) {
        Instant start = observation.dataCutoffAt();
        InputWindow window = new InputWindow(start.minusMillis(PriceBehaviorEvaluator.INPUT_BARS
                * PriceBehaviorEvaluator.BAR_MS), start, PriceBehaviorEvaluator.INPUT_BARS, null, "UNAVAILABLE");
        boolean requiresVerification = "OPPORTUNITY".equals(observation.status())
                || "NO_SIGNAL".equals(observation.status());
        Outcome outcome = requiresVerification ? Outcome.UNVERIFIED : Outcome.REJECTED;
        String direction = "LONG".equals(observation.direction()) || "SHORT".equals(observation.direction())
                ? observation.direction() : "NONE";
        String detail = requiresVerification
                ? "行情源暂不可用，无法重建原始 61 根输入，待核验且不计入有效结果："
                        + (reason == null ? "unknown" : reason)
                : "原观察被拒绝或数据不可用：" + (reason == null ? "unknown" : reason);
        return new Evaluation(observation, false, direction, PriceBehaviorEvaluator.TRIGGER_NONE,
                window, start, start.plusMillis(horizonBars * PriceBehaviorEvaluator.BAR_MS), horizonBars, false,
                0, outcome, detail,
                null, null, null, null, null, null, "UNAVAILABLE");
    }

    private PersistOutcome persistSample(TaskRow task, Evaluation eval, TaskInput input) {
        try {
            return inTransaction(() -> persistSampleLocked(task, eval, input));
        } catch (DuplicateKeyException raced) {
            return inTransaction(() -> persistSampleLocked(task, eval, input));
        }
    }

    private PersistOutcome persistSampleLocked(TaskRow task, Evaluation eval, TaskInput input) {
        requireLease(task, lockTask(task.taskId()));
        SourceObservation observation = eval.observation();
        long cutoff = observation.dataCutoffAt().toEpochMilli();
        ObservationRow existing = jdbc.query("""
                SELECT * FROM price_behavior_observation
                WHERE inst_id=? AND timeframe=? AND data_cutoff_ms=? AND zone_version=?
                  AND evaluation_version=? AND direction=? AND horizon_bars=?
                """, (result, row) -> row(result),
                observation.instId(), TIMEFRAME, cutoff, observation.zoneVersion(),
                PriceBehaviorEvaluator.VERSION, eval.direction(), eval.horizonBars())
                .stream().findFirst().orElse(null);
        long now = clock.millis();
        Plan plan = "LONG".equals(observation.direction()) ? observation.longPlan()
                : "SHORT".equals(observation.direction()) ? observation.shortPlan() : null;
        ObjectNode payload = samplePayload(eval);

        if (existing == null) {
            jdbc.update("""
                    INSERT INTO price_behavior_observation(inst_id,timeframe,data_cutoff_ms,observed_at_ms,
                      direction,trigger_type,source_status,rejection_reason,zone_version,evaluation_version,
                      horizon_bars,window_start_ms,window_end_ms,window_complete,bars_available,outcome,
                      outcome_detail,resolved_at_ms,bars_to_resolution,signal_close,max_favorable_excursion,
                      max_adverse_excursion,forward_return,overlap_skipped,data_source,source_observation_id,
                      source_input_digest,input_window_start_ms,input_window_end_ms,input_bars,rebuild_digest,
                      rebuild_status,trigger_price,invalid_price,target_price,zones_json,payload_json,
                      first_task_id,last_task_id,first_evaluated_at_ms,updated_at_ms,evaluation_revision,
                      correction_count)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,1,0)
                    """, observation.instId(), TIMEFRAME, cutoff, observation.observedAt().toEpochMilli(),
                    eval.direction(), eval.triggerType(), observation.status(), observation.rejectionReason(),
                    observation.zoneVersion(), PriceBehaviorEvaluator.VERSION, eval.horizonBars(),
                    eval.windowStartAt().toEpochMilli(), eval.windowEndAt().toEpochMilli(), eval.windowComplete(),
                    eval.barsAvailable(), eval.outcome().name(), limit(eval.outcomeDetail(), 480),
                    eval.resolvedAt() == null ? null : eval.resolvedAt().toEpochMilli(), eval.barsToResolution(),
                    eval.signalClose(), eval.maxFavorableExcursion(), eval.maxAdverseExcursion(),
                    eval.forwardReturn(), eval.dataSource(), observation.id(), observation.inputDigest(),
                    eval.inputWindow().startAt().toEpochMilli(), eval.inputWindow().endAt().toEpochMilli(),
                    eval.inputWindow().bars(), eval.inputWindow().digest(), eval.inputWindow().rebuildStatus(),
                    plan == null ? null : finite(plan.trigger()), plan == null ? null : finite(plan.invalid()),
                    plan == null ? null : finite(plan.target()), json(zonesNode(observation)), json(payload),
                    task.taskId(), task.taskId(), now, now);
            ObservationRow inserted = findObservation(observation, eval);
            insertTaskSample(task.taskId(), inserted.id(), now);
            insertRevision(inserted.id(), 1, task, eval, "INITIAL", null, true, null, payload, now);
            return new PersistOutcome(true, false, false, false);
        }
        if (sameEvaluation(existing, eval)) {
            jdbc.update("UPDATE price_behavior_observation SET last_task_id=?, updated_at_ms=? WHERE id=?",
                    task.taskId(), now, existing.id());
            insertTaskSample(task.taskId(), existing.id(), now);
            if (!revisionExists(existing.id(), task.taskId()) && nextRevision(existing.id()) == 0) {
                insertRevision(existing.id(), 1, task, eval, "BASELINE", null, true, null, payload, now);
            }
            return new PersistOutcome(false, true, false, false);
        }
        boolean incomingVerified = "MATCHED".equals(eval.inputWindow().rebuildStatus());
        boolean existingVerifiedConclusion = "MATCHED".equals(existing.rebuildStatus())
                && !"PENDING".equals(existing.outcome());
        boolean canVerifyExisting = !"MATCHED".equals(existing.rebuildStatus()) && incomingVerified;
        boolean canAdvancePending = "PENDING".equals(existing.outcome()) && incomingVerified;
        boolean canMarkUnverified = !"MATCHED".equals(existing.rebuildStatus())
                && !"UNVERIFIED".equals(existing.outcome()) && eval.outcome() == Outcome.UNVERIFIED;
        if (canVerifyExisting || canAdvancePending || canMarkUnverified) {
            int next = nextRevision(existing.id());
            String changeType = canMarkUnverified ? "VERIFICATION_FAILURE"
                    : canAdvancePending ? "PENDING_ADVANCE" : "VERIFICATION";
            jdbc.update("""
                    UPDATE price_behavior_observation SET outcome=?, outcome_detail=?,
                      window_complete=?, bars_available=?, resolved_at_ms=?, bars_to_resolution=?, signal_close=?,
                      max_favorable_excursion=?, max_adverse_excursion=?, forward_return=?, data_source=?,
                      source_input_digest=?, rebuild_digest=?, rebuild_status=?, trigger_price=?, invalid_price=?,
                      target_price=?, zones_json=?, payload_json=?, last_task_id=?, updated_at_ms=?,
                      evaluation_revision=?, source_status=?, rejection_reason=?
                    WHERE id=?
                    """, eval.outcome().name(), limit(eval.outcomeDetail(), 480), eval.windowComplete(),
                    eval.barsAvailable(), eval.resolvedAt() == null ? null : eval.resolvedAt().toEpochMilli(),
                    eval.barsToResolution(), eval.signalClose(), eval.maxFavorableExcursion(),
                    eval.maxAdverseExcursion(), eval.forwardReturn(), eval.dataSource(), observation.inputDigest(),
                    eval.inputWindow().digest(), eval.inputWindow().rebuildStatus(),
                    plan == null ? null : finite(plan.trigger()), plan == null ? null : finite(plan.invalid()),
                    plan == null ? null : finite(plan.target()), json(zonesNode(observation)), json(payload),
                    task.taskId(),
                    now, existing.evaluationRevision() + 1, observation.status(), observation.rejectionReason(),
                    existing.id());
            insertRevision(existing.id(), next, task, eval, changeType, existing.evaluationRevision(), true,
                    eval.outcomeDetail(), payload, now);
            insertTaskSample(task.taskId(), existing.id(), now);
            return new PersistOutcome(false, true, true, false);
        }
        if (!revisionExists(existing.id(), task.taskId())) {
            int next = nextRevision(existing.id());
            String reason = "保留已核验结论；本次复算未应用（重建 " + eval.inputWindow().rebuildStatus()
                    + "，结果 " + eval.outcome() + "）：" + (eval.outcomeDetail() == null ? "" : eval.outcomeDetail());
            insertRevision(existing.id(), next, task, eval, "REJECTED_CORRECTION",
                    existing.evaluationRevision(), false, limit(reason, 480), payload, now);
        }
        insertTaskSample(task.taskId(), existing.id(), now);
        if (existingVerifiedConclusion) LOGGER.info(
                "Price behavior task {} did not overwrite verified observation {}", task.taskId(), existing.id());
        return new PersistOutcome(false, true, false, true);
    }

    private void refreshOverlap(TaskRow task, Instant from, Instant to, int horizon) {
        inTransaction(() -> {
            requireLease(task, lockTask(task.taskId()));
            List<String[]> affected = jdbc.query("""
                    SELECT DISTINCT inst_id, direction FROM price_behavior_observation
                    WHERE horizon_bars=? AND evaluation_version=? AND data_cutoff_ms>=? AND data_cutoff_ms<=?
                    """, (result, index) -> new String[]{result.getString(1), result.getString(2)},
                    horizon, PriceBehaviorEvaluator.VERSION, from.toEpochMilli(), to.toEpochMilli());
            for (String[] key : affected) {
                List<ObservationRow> rows = jdbc.query("""
                        SELECT * FROM price_behavior_observation
                        WHERE horizon_bars=? AND evaluation_version=? AND inst_id=? AND direction=?
                        ORDER BY data_cutoff_ms
                        """, (result, row) -> row(result), horizon, PriceBehaviorEvaluator.VERSION, key[0], key[1]);
                Long acceptedEnd = null;
                for (ObservationRow row : rows) {
                    boolean evaluable = "MATCHED".equals(row.rebuildStatus())
                            && RESOLVED_OUTCOMES.contains(row.outcome()) && !"NONE".equals(row.direction());
                    boolean skipped = false;
                    if (evaluable) {
                        if (acceptedEnd != null && row.dataCutoffMs() < acceptedEnd) {
                            skipped = true;
                        } else {
                            acceptedEnd = row.windowEndMs();
                        }
                    }
                    if (skipped != row.overlapSkipped()) {
                        jdbc.update("UPDATE price_behavior_observation SET overlap_skipped=? WHERE id=?",
                                skipped ? 1 : 0, row.id());
                    }
                }
            }
            return null;
        });
    }

    private ObjectNode samplePayload(Evaluation eval) {
        SourceObservation observation = eval.observation();
        ObjectNode payload = mapper.createObjectNode();
        payload.put("instId", observation.instId()).put("timeframe", TIMEFRAME)
                .put("dataCutoffAt", observation.dataCutoffAt().toString())
                .put("observedAt", observation.observedAt().toString())
                .put("sourceStatus", observation.status())
                .put("preferredDirection", observation.direction())
                .put("direction", eval.direction()).put("triggerType", eval.triggerType())
                .put("zoneVersion", observation.zoneVersion())
                .put("evaluationVersion", PriceBehaviorEvaluator.VERSION)
                .put("outcome", eval.outcome().name()).put("outcomeDetail", eval.outcomeDetail())
                .put("windowComplete", eval.windowComplete()).put("barsAvailable", eval.barsAvailable())
                .put("dataSource", eval.dataSource());
        ObjectNode window = payload.putObject("inputWindow");
        window.put("startAt", eval.inputWindow().startAt().toString())
                .put("endAt", eval.inputWindow().endAt().toString())
                .put("bars", eval.inputWindow().bars())
                .put("digest", eval.inputWindow().digest())
                .put("rebuildStatus", eval.inputWindow().rebuildStatus());
        ObjectNode forward = payload.putObject("window");
        forward.put("startAt", eval.windowStartAt().toString()).put("endAt", eval.windowEndAt().toString())
                .put("barsExpected", eval.horizonBars()).put("barsAvailable", eval.barsAvailable())
                .put("complete", eval.windowComplete());
        if (eval.signalClose() != null) payload.put("signalClose", eval.signalClose());
        if (eval.maxFavorableExcursion() != null) {
            payload.put("maxFavorableExcursion", eval.maxFavorableExcursion());
        }
        if (eval.maxAdverseExcursion() != null) payload.put("maxAdverseExcursion", eval.maxAdverseExcursion());
        if (eval.forwardReturn() != null) payload.put("forwardReturn", eval.forwardReturn());
        payload.set("zones", zonesNode(observation));
        payload.set("plans", plansNode(observation));
        return payload;
    }

    private ObservationRow findObservation(SourceObservation observation, Evaluation eval) {
        return jdbc.query("""
                SELECT * FROM price_behavior_observation
                WHERE inst_id=? AND timeframe=? AND data_cutoff_ms=? AND zone_version=?
                  AND evaluation_version=? AND direction=? AND horizon_bars=?
                """, (result, row) -> row(result), observation.instId(), TIMEFRAME,
                observation.dataCutoffAt().toEpochMilli(), observation.zoneVersion(),
                PriceBehaviorEvaluator.VERSION, eval.direction(), eval.horizonBars())
                .stream().findFirst().orElseThrow(() -> new IllegalStateException("观察记录写入后无法回读。"));
    }

    private void insertTaskSample(String taskId, long observationId, long now) {
        try {
            jdbc.update("""
                    INSERT INTO price_behavior_task_sample(task_id, observation_id, created_at_ms)
                    VALUES (?, ?, ?)
                    """, taskId, observationId, now);
        } catch (DuplicateKeyException ignored) {
            // One sample belongs to one task only once; retries are idempotent.
        }
    }

    private int nextRevision(long observationId) {
        Integer value = jdbc.queryForObject("""
                SELECT COALESCE(MAX(revision_no), 0) + 1 FROM price_behavior_observation_revision
                WHERE observation_id=?
                """, Integer.class, observationId);
        return value == null ? 1 : value;
    }

    private boolean revisionExists(long observationId, String taskId) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM price_behavior_observation_revision
                WHERE observation_id=? AND task_id=?
                """, Integer.class, observationId, taskId);
        return count != null && count > 0;
    }

    private void insertRevision(long observationId, int revisionNo, TaskRow task, Evaluation eval,
            String changeType, Integer supersedesRevision, boolean applied, String reason,
            ObjectNode evaluationPayload, long now) {
        ObjectNode snapshot = evaluationPayload.deepCopy();
        snapshot.put("taskId", task.taskId()).put("attempt", task.attempt())
                .put("revisionNo", revisionNo).put("changeType", changeType)
                .put("applied", applied)
                .put("supersedesRevision", supersedesRevision)
                .put("reason", reason).put("recordedAt", Instant.ofEpochMilli(now).toString());
        jdbc.update("""
                INSERT INTO price_behavior_observation_revision(observation_id,revision_no,task_id,attempt,
                  evaluation_version,input_digest,rebuild_status,outcome,window_complete,change_type,
                  supersedes_revision,applied,reason,payload_json,created_at_ms)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, observationId, revisionNo, task.taskId(), task.attempt(),
                PriceBehaviorEvaluator.VERSION, task.inputDigest(), eval.inputWindow().rebuildStatus(),
                eval.outcome().name(), eval.windowComplete(), changeType, supersedesRevision, applied,
                limit(reason, 480), json(snapshot), now);
    }

    private static boolean sameEvaluation(ObservationRow row, Evaluation eval) {
        return row.sourceStatus().equals(eval.observation().status())
                && java.util.Objects.equals(row.rejectionReason(), eval.observation().rejectionReason())
                && row.outcome().equals(eval.outcome().name())
                && row.rebuildStatus().equals(eval.inputWindow().rebuildStatus())
                && java.util.Objects.equals(row.rebuildDigest(), eval.inputWindow().digest())
                && row.windowComplete() == eval.windowComplete()
                && row.barsAvailable() == eval.barsAvailable()
                && java.util.Objects.equals(row.resolvedAtMs(),
                        eval.resolvedAt() == null ? null : eval.resolvedAt().toEpochMilli())
                && java.util.Objects.equals(row.barsToResolution(), eval.barsToResolution())
                && java.util.Objects.equals(row.signalClose(), eval.signalClose())
                && java.util.Objects.equals(row.maxFavorableExcursion(), eval.maxFavorableExcursion())
                && java.util.Objects.equals(row.maxAdverseExcursion(), eval.maxAdverseExcursion())
                && java.util.Objects.equals(row.forwardReturn(), eval.forwardReturn())
                && java.util.Objects.equals(row.dataSource(), eval.dataSource());
    }

    private TaskRow lockTask(String taskId) {
        return jdbc.query("SELECT * FROM price_behavior_task WHERE task_id=? FOR UPDATE",
                (result, row) -> taskRow(result), taskId).stream().findFirst().orElse(null);
    }

    private void requireLease(TaskRow claimed, TaskRow current) {
        if (current == null || !"RUNNING".equals(current.status())
                || !workerId.equals(current.leaseOwner()) || current.attempt() != claimed.attempt()) {
            throw new LeaseLostException();
        }
        long now = clock.millis();
        int renewed = jdbc.update("""
                UPDATE price_behavior_task SET lease_until_ms=?, updated_at_ms=?
                WHERE task_id=? AND status='RUNNING' AND lease_owner=? AND attempt=?
                """, now + leaseMs, now, current.taskId(), workerId, current.attempt());
        if (renewed != 1) throw new LeaseLostException();
    }

    private ObjectNode eventState(TaskRow row) {
        ObjectNode payload = mapper.createObjectNode();
        payload.put("taskId", row.taskId()).put("status", row.status())
                .put("progress", row.progress()).put("attempt", row.attempt())
                .put("maxAttempts", row.maxAttempts()).put("recoveryCount", row.recoveryCount())
                .put("inputDigest", row.inputDigest()).put("requestDigest", row.requestDigest())
                .put("terminal", Set.of("SUCCEEDED", "FAILED").contains(row.status()));
        return payload;
    }

    private ObjectNode completedOrFailedEvent(TaskRow row, String failureReason) {
        ObjectNode payload = eventState(row).put("terminal", true);
        if (failureReason == null) payload.putNull("failureReason");
        else payload.put("failureReason", failureReason);
        if (row.resultDigest() == null) payload.putNull("resultDigest");
        else payload.put("resultDigest", row.resultDigest());
        return payload;
    }

    private void appendEventLocked(TaskRow row, String type, ObjectNode payload, long now) {
        int sequence = jdbc.queryForObject("""
                SELECT COALESCE(MAX(sequence_no), 0) + 1 FROM price_behavior_task_event WHERE task_id=?
                """, Integer.class, row.taskId());
        payload.put("sequence", sequence).put("type", type)
                .put("at", Instant.ofEpochMilli(now).toString());
        jdbc.update("""
                INSERT INTO price_behavior_task_event(task_id,sequence_no,event_type,payload_json,at_ms)
                VALUES(?,?,?,?,?)
                """, row.taskId(), sequence, type, json(payload), now);
    }

    private <T> T inTransaction(java.util.function.Supplier<T> work) {
        if (transactions == null) return work.get();
        return transactions.execute(status -> work.get());
    }

    // ------------------------------------------------------------- queries

    private List<SourceObservation> loadObservations(List<String> instIds, Instant from, Instant to) {
        String placeholders = String.join(",", Collections.nCopies(instIds.size(), "?"));
        List<Object> args = new ArrayList<>(instIds);
        args.add(timestamp(from));
        args.add(timestamp(to));
        args.add(maxObservations);
        List<JsonRow> rows = jdbc.query("""
                SELECT id,inst_id,timeframe,data_cutoff_at,observed_at,algorithm_version,source,input_digest,
                  status,preferred_direction,rejection_reason,payload
                FROM market_structure_observation
                WHERE timeframe=? AND inst_id IN (%s) AND data_cutoff_at>=? AND data_cutoff_at<=?
                ORDER BY data_cutoff_at DESC, inst_id LIMIT ?
                """.formatted(placeholders), (result, row) -> jsonRow(result),
                prepend(TIMEFRAME, args));
        List<SourceObservation> result = new ArrayList<>();
        for (JsonRow row : rows) result.add(parseObservation(row));
        result.sort(Comparator.comparing(SourceObservation::dataCutoffAt).thenComparing(SourceObservation::instId));
        return result;
    }

    private SourceObservation parseObservation(JsonRow row) {
        JsonNode payload = readJson(row.payload());
        Zone support = zone(payload.path("zones").path("support"));
        Zone resistance = zone(payload.path("zones").path("resistance"));
        Zone baseSupport = zone(payload.path("base").path("support"));
        Zone baseResistance = zone(payload.path("base").path("resistance"));
        Instant signalOpenAt = textInstant(payload.path("signalOpenAt"));
        return new SourceObservation(row.id(), row.instId(), row.timeframe(),
                row.dataCutoffAt().toInstant(), row.observedAt().toInstant(), row.algorithmVersion(),
                row.source(), row.inputDigest(), row.status(), blankToNull(row.direction()),
                blankToNull(row.rejectionReason()), row.payload(), support, resistance, baseSupport,
                baseResistance, plan(payload.path("plans"), "LONG"), plan(payload.path("plans"), "SHORT"),
                signalOpenAt);
    }

    private static Zone zone(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        if (!node.path("center").isNumber() || !node.path("lower").isNumber() || !node.path("upper").isNumber()) {
            return null;
        }
        return new Zone(node.path("center").asDouble(), node.path("lower").asDouble(),
                node.path("upper").asDouble(), node.path("count").asInt(0));
    }

    private static Plan plan(JsonNode plans, String direction) {
        if (plans == null || !plans.isArray()) return null;
        for (JsonNode plan : plans) {
            if (!direction.equals(plan.path("direction").asText())) continue;
            if (!plan.path("trigger").isNumber() || !plan.path("invalid").isNumber()
                    || !plan.path("target").isNumber()) {
                return null;
            }
            return new Plan(direction, plan.path("trigger").asDouble(), plan.path("invalid").asDouble(),
                    plan.path("target").asDouble(), plan.path("confirmed").asBoolean(false));
        }
        return null;
    }

    private List<ObservationRow> queryObservations(String instId, String direction, String outcome, Instant from,
            Instant to, int horizon, Integer limit) {
        StringBuilder sql = new StringBuilder("""
                SELECT * FROM price_behavior_observation
                WHERE horizon_bars=? AND evaluation_version=? AND data_cutoff_ms>=? AND data_cutoff_ms<=?
                """);
        List<Object> args = new ArrayList<>(List.of(
                horizon, PriceBehaviorEvaluator.VERSION, from.toEpochMilli(), to.toEpochMilli()));
        if (instId != null) {
            sql.append(" AND inst_id=?");
            args.add(instId);
        }
        if (direction != null) {
            sql.append(" AND direction=?");
            args.add(direction);
        }
        if (outcome != null) {
            sql.append(" AND outcome=?");
            args.add(outcome);
        }
        sql.append(" ORDER BY data_cutoff_ms DESC, inst_id, direction");
        if (limit != null) {
            sql.append(" LIMIT ?");
            args.add(limit);
        }
        return jdbc.query(sql.toString(), (result, row) -> row(result), args.toArray());
    }

    private JsonNode aggregate(List<ObservationRow> rows, Range range, int horizon) {
        Map<String, List<ObservationRow>> byMarket = new LinkedHashMap<>();
        for (String instId : INSTRUMENTS) byMarket.put(instId, new ArrayList<>());
        for (ObservationRow row : rows) byMarket.computeIfAbsent(row.instId(), key -> new ArrayList<>()).add(row);
        ObjectNode result = mapper.createObjectNode();
        result.put("enabled", true).put("scope", TASK_TYPE)
                .put("from", range.from().toString()).put("to", range.to().toString())
                .put("horizonBars", horizon)
                .put("algorithmVersion", PriceBehaviorEvaluator.VERSION)
                .put("zoneVersion", WorkbenchStructureCalculator.VERSION);
        ArrayNode markets = result.putArray("markets");
        int totalTriggered = 0;
        int totalResolved = 0;
        int totalPending = 0;
        int totalDataGap = 0;
        int totalPendingVerification = 0;
        for (Map.Entry<String, List<ObservationRow>> entry : byMarket.entrySet()) {
            List<ObservationRow> marketRows = entry.getValue();
            ObjectNode market = markets.addObject().put("instId", entry.getKey());
            ArrayNode directions = market.putArray("directions");
            for (String direction : List.of("LONG", "SHORT")) {
                List<ObservationRow> selected = marketRows.stream()
                        .filter(row -> direction.equals(row.direction())
                                && "OPPORTUNITY".equals(row.sourceStatus())).toList();
                List<ObservationRow> validSignals = selected.stream().filter(this::countsAsTriggered).toList();
                List<ObservationRow> counted = validSignals.stream().filter(row -> !row.overlapSkipped()).toList();
                List<ObservationRow> resolved = counted.stream()
                        .filter(row -> RESOLVED_OUTCOMES.contains(row.outcome())).toList();
                ObjectNode item = directions.addObject().put("direction", direction);
                item.put("triggered", counted.size())
                        .put("breakout", count(counted, "BREAKOUT"))
                        .put("invalidated", count(counted, "INVALIDATED"))
                        .put("reversed", count(counted, "REVERSED"))
                        .put("unresolved", count(counted, "UNRESOLVED"))
                        .put("pending", count(counted, "PENDING"))
                        .put("dataGap", count(counted, "DATA_GAP"))
                        .put("pendingVerification", (int) selected.stream()
                                .filter(this::needsVerification).count())
                        .put("overlapSkipped", validSignals.size() - counted.size());
                ObjectNode rebuild = item.putObject("rebuild");
                rebuild.put("matched", countRebuild(selected, "MATCHED"))
                        .put("mismatch", countRebuild(selected, "MISMATCH"))
                        .put("unavailable", countRebuild(selected, "UNAVAILABLE"))
                        .put("unverified", countRebuild(selected, "UNVERIFIED"));
                ObjectNode performance = item.putObject("performance");
                performance.put("resolved", resolved.size());
                performance.set("meanFavorableExcursion", mean(resolved, ObservationRow::maxFavorableExcursion));
                performance.set("meanAdverseExcursion", mean(resolved, ObservationRow::maxAdverseExcursion));
                performance.set("meanForwardReturn", mean(resolved, ObservationRow::forwardReturn));
                totalTriggered += counted.size();
                totalResolved += resolved.size();
                totalPending += count(counted, "PENDING");
                totalDataGap += count(counted, "DATA_GAP");
            }
            List<ObservationRow> noSignal = marketRows.stream()
                    .filter(row -> "MATCHED".equals(row.rebuildStatus())
                            && "NO_SIGNAL".equals(row.outcome())).toList();
            List<ObservationRow> rejected = marketRows.stream()
                    .filter(row -> "MATCHED".equals(row.rebuildStatus())
                            && "REJECTED".equals(row.outcome())).toList();
            int pendingVerification = (int) marketRows.stream().filter(this::needsVerification).count();
            market.put("noSignal", noSignal.size()).put("rejected", rejected.size())
                    .put("pendingVerification", pendingVerification);
            totalPendingVerification += pendingVerification;
            ObjectNode reasons = market.putObject("rejectedReasons");
            Map<String, Integer> reasonCounts = new LinkedHashMap<>();
            for (ObservationRow row : rejected) {
                String reason = row.rejectionReason() == null || row.rejectionReason().isBlank()
                        ? "未注明原因" : row.rejectionReason();
                reasonCounts.merge(reason, 1, Integer::sum);
            }
            reasonCounts.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                    .limit(5).forEach(reason -> reasons.put(reason.getKey(), reason.getValue()));
        }
        ObjectNode totals = result.putObject("totals");
        totals.put("triggered", totalTriggered).put("resolved", totalResolved)
                .put("pending", totalPending).put("dataGap", totalDataGap)
                .put("pendingVerification", totalPendingVerification)
                .put("observations", rows.size());
        return result;
    }

    private boolean countsAsTriggered(ObservationRow row) {
        return "MATCHED".equals(row.rebuildStatus()) && TRIGGERED_OUTCOMES.contains(row.outcome())
                && !"NONE".equals(row.direction());
    }

    private boolean needsVerification(ObservationRow row) {
        return "UNVERIFIED".equals(row.outcome())
                || (("OPPORTUNITY".equals(row.sourceStatus()) || "NO_SIGNAL".equals(row.sourceStatus()))
                && !"MATCHED".equals(row.rebuildStatus()));
    }

    private ObjectNode observationNode(ObservationRow row, boolean detail) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", row.id()).put("instId", row.instId()).put("timeframe", row.timeframe())
                .put("dataCutoffAt", Instant.ofEpochMilli(row.dataCutoffMs()).toString())
                .put("observedAt", Instant.ofEpochMilli(row.observedAtMs()).toString())
                .put("direction", row.direction()).put("triggerType", row.triggerType())
                .put("sourceStatus", row.sourceStatus())
                .put("rejectionReason", row.rejectionReason())
                .put("zoneVersion", row.zoneVersion()).put("evaluationVersion", row.evaluationVersion())
                .put("horizonBars", row.horizonBars()).put("outcome", row.outcome())
                .put("outcomeDetail", row.outcomeDetail()).put("windowComplete", row.windowComplete())
                .put("barsAvailable", row.barsAvailable()).put("overlapSkipped", row.overlapSkipped())
                .put("dataSource", row.dataSource()).put("sourceObservationId", row.sourceObservationId())
                .put("sourceInputDigest", row.sourceInputDigest())
                .put("firstTaskId", row.firstTaskId()).put("lastTaskId", row.lastTaskId())
                .put("evaluationRevision", row.evaluationRevision())
                .put("correctionCount", row.correctionCount());
        if (row.resolvedAtMs() != null) node.put("resolvedAt", Instant.ofEpochMilli(row.resolvedAtMs()).toString());
        else node.putNull("resolvedAt");
        if (row.barsToResolution() != null) node.put("barsToResolution", row.barsToResolution());
        ObjectNode window = node.putObject("window");
        window.put("startAt", Instant.ofEpochMilli(row.windowStartMs()).toString())
                .put("endAt", Instant.ofEpochMilli(row.windowEndMs()).toString())
                .put("barsExpected", row.horizonBars()).put("barsAvailable", row.barsAvailable())
                .put("complete", row.windowComplete());
        ObjectNode input = node.putObject("inputWindow");
        input.put("startAt", Instant.ofEpochMilli(row.inputWindowStartMs()).toString())
                .put("endAt", Instant.ofEpochMilli(row.inputWindowEndMs()).toString())
                .put("bars", row.inputBars()).put("digest", row.rebuildDigest())
                .put("sourceDigest", row.sourceInputDigest()).put("rebuildStatus", row.rebuildStatus());
        ObjectNode performance = node.putObject("performance");
        performance.set("maxFavorableExcursion", number(row.maxFavorableExcursion()));
        performance.set("maxAdverseExcursion", number(row.maxAdverseExcursion()));
        performance.set("forwardReturn", number(row.forwardReturn()));
        node.set("signalClose", number(row.signalClose()));
        node.set("triggerPrice", number(row.triggerPrice()));
        node.set("invalidPrice", number(row.invalidPrice()));
        node.set("targetPrice", number(row.targetPrice()));
        node.set("zones", readJson(row.zonesJson()));
        JsonNode payload = readJson(row.payloadJson());
        node.set("plans", payload.path("plans").isArray() ? payload.path("plans") : mapper.createArrayNode());
        if (detail) {
            node.set("payload", payload);
            node.set("revisions", revisionNodes(row.id()));
            node.put("firstEvaluatedAt", Instant.ofEpochMilli(row.firstEvaluatedAtMs()).toString());
            node.put("updatedAt", Instant.ofEpochMilli(row.updatedAtMs()).toString());
        }
        return node;
    }

    private ObjectNode taskNode(TaskRow row) {
        ObjectNode node = mapper.createObjectNode();
        node.put("taskId", row.taskId()).put("taskType", row.taskType())
                .put("ownerUsername", row.ownerUsername())
                .put("idempotencyKey", row.idempotencyKey())
                .put("requestDigest", row.requestDigest())
                .put("inputDigest", row.inputDigest())
                .put("algorithmVersion", row.algorithmVersion())
                .put("status", row.status()).put("progress", row.progress())
                .put("attempt", row.attempt()).put("maxAttempts", row.maxAttempts())
                .put("recoveryCount", row.recoveryCount())
                .put("terminal", Set.of("SUCCEEDED", "FAILED").contains(row.status()))
                .put("frozenInputAvailable", row.inputJson() != null && !row.inputJson().isBlank())
                .put("failureReason", row.failureReason())
                .put("createdAt", Instant.ofEpochMilli(row.createdAtMs()).toString())
                .put("updatedAt", Instant.ofEpochMilli(row.updatedAtMs()).toString());
        if (row.resultDigest() == null) node.putNull("resultDigest");
        else node.put("resultDigest", row.resultDigest());
        if (row.leaseUntilMs() == null) node.putNull("leaseExpiresAt");
        else node.put("leaseExpiresAt", Instant.ofEpochMilli(row.leaseUntilMs()).toString());
        if (row.startedAtMs() != null) node.put("startedAt", Instant.ofEpochMilli(row.startedAtMs()).toString());
        else node.putNull("startedAt");
        if (row.finishedAtMs() != null) node.put("finishedAt", Instant.ofEpochMilli(row.finishedAtMs()).toString());
        else node.putNull("finishedAt");
        node.set("parameters", readJson(row.parametersJson()));
        return node;
    }

    private ObjectNode taskDetailNode(TaskRow row) {
        ObjectNode result = taskNode(row);
        result.set("result", readJson(row.resultSummaryJson()));
        result.set("events", taskEventsNode(row.taskId(), 0));
        return result;
    }

    public JsonNode taskEvents(AuthPrincipal principal, String taskId, int after) {
        requireRead();
        if (after < 0) throw badRequest("after 不能小于 0。");
        TaskRow row = findTask(taskId);
        if (row == null || !row.ownerAccountId().equals(principal.accountId())) {
            throw new ResourceNotFound("价格行为研究任务不存在。");
        }
        ObjectNode result = mapper.createObjectNode().put("taskId", taskId);
        result.set("items", taskEventsNode(taskId, after));
        return result;
    }

    private ArrayNode taskEventsNode(String taskId, int after) {
        ArrayNode events = mapper.createArrayNode();
        jdbc.query("""
                SELECT sequence_no,event_type,payload_json,at_ms FROM price_behavior_task_event
                WHERE task_id=? AND sequence_no>? ORDER BY sequence_no
                """, result -> {
            ObjectNode item = events.addObject();
            item.put("sequence", result.getInt("sequence_no"))
                    .put("type", result.getString("event_type"))
                    .put("at", Instant.ofEpochMilli(result.getLong("at_ms")).toString());
            item.set("data", readJson(result.getString("payload_json")));
        }, taskId, after);
        return events;
    }

    private ArrayNode revisionNodes(long observationId) {
        ArrayNode revisions = mapper.createArrayNode();
        jdbc.query("""
                SELECT * FROM price_behavior_observation_revision
                WHERE observation_id=? ORDER BY revision_no DESC LIMIT 100
                """, result -> {
            ObjectNode item = revisions.addObject();
            item.put("revision", result.getInt("revision_no"))
                    .put("taskId", result.getString("task_id"))
                    .put("attempt", result.getInt("attempt"))
                    .put("evaluationVersion", result.getString("evaluation_version"))
                    .put("inputDigest", result.getString("input_digest"))
                    .put("rebuildStatus", result.getString("rebuild_status"))
                    .put("outcome", result.getString("outcome"))
                    .put("windowComplete", result.getBoolean("window_complete"))
                    .put("changeType", result.getString("change_type"))
                    .put("applied", result.getBoolean("applied"))
                    .put("reason", result.getString("reason"))
                    .put("createdAt", Instant.ofEpochMilli(result.getLong("created_at_ms")).toString());
            int supersedes = result.getInt("supersedes_revision");
            if (result.wasNull()) item.putNull("supersedesRevision");
            else item.put("supersedesRevision", supersedes);
            item.set("payload", readJson(result.getString("payload_json")));
        }, observationId);
        return revisions;
    }

    private ObjectNode typeSetting() {
        List<ObjectNode> rows = jdbc.query("""
                SELECT enabled, updated_by, updated_at_ms FROM price_behavior_type_setting WHERE task_type=?
                """, (result, row) -> {
            ObjectNode node = mapper.createObjectNode();
            node.put("taskType", TASK_TYPE).put("enabled", result.getBoolean("enabled"))
                    .put("updatedBy", result.getString("updated_by"))
                    .put("updatedAt", Instant.ofEpochMilli(result.getLong("updated_at_ms")).toString());
            return node;
        }, TASK_TYPE);
        if (!rows.isEmpty()) return rows.getFirst();
        return mapper.createObjectNode().put("taskType", TASK_TYPE).put("enabled", false)
                .put("updatedBy", "default").put("updatedAt", clock.instant().toString());
    }

    private boolean typeEnabled() {
        return jdbc.query("SELECT enabled FROM price_behavior_type_setting WHERE task_type=?", result ->
                result.next() ? result.getBoolean(1) : false, TASK_TYPE);
    }

    private TaskRow findTask(String taskId) {
        return jdbc.query("SELECT * FROM price_behavior_task WHERE task_id=?", (result, row) -> taskRow(result),
                taskId).stream().findFirst().orElse(null);
    }

    // ------------------------------------------------------------- helpers

    private TaskRequest parseTaskRequest(JsonNode body) {
        List<String> instIds = new ArrayList<>();
        JsonNode rawIds = body.path("instIds");
        if (rawIds.isArray()) {
            for (JsonNode item : rawIds) {
                String value = item.asText("").trim().toUpperCase(Locale.ROOT);
                if (!INSTRUMENTS.contains(value)) throw badRequest("仅支持 BTC、XAU、QQQ、SPY 的 OKX USDT 永续合约。");
                if (!instIds.contains(value)) instIds.add(value);
            }
        }
        if (instIds.isEmpty()) instIds.addAll(INSTRUMENTS);
        Instant requestedTo = optionalInstant(body, "to");
        Instant requestedFrom = optionalInstant(body, "from");
        Instant now = clock.instant();
        Instant to = requestedTo;
        Instant from = requestedFrom;
        if (to == null) to = now;
        if (from == null) from = to.minus(Duration.ofDays(30));
        if (!from.isBefore(to)) throw badRequest("研究输入窗口必须满足 from < to。");
        if (Duration.between(from, to).compareTo(Duration.ofDays(maxRangeDays)) > 0) {
            throw badRequest("研究输入窗口不能超过 " + maxRangeDays + " 天。");
        }
        int horizon = body.path("horizonBars").isMissingNode() || body.path("horizonBars").isNull()
                ? defaultForwardBars : body.path("horizonBars").asInt(defaultForwardBars);
        if (!body.path("horizonBars").isMissingNode() && !body.path("horizonBars").isNumber()) {
            throw badRequest("horizonBars 必须是数字。");
        }
        if (horizon < PriceBehaviorEvaluator.MIN_HORIZON || horizon > PriceBehaviorEvaluator.MAX_HORIZON) {
            throw badRequest("前瞻窗口必须为 1 至 24 根 4H K 线。");
        }
        return new TaskRequest(List.copyOf(instIds), requestedFrom, requestedTo,
                from.truncatedTo(ChronoUnit.MILLIS), to.truncatedTo(ChronoUnit.MILLIS), horizon);
    }

    private static TaskInput resolveTaskInput(TaskRequest request) {
        return new TaskInput(request.instIds(), request.from(), request.to(), request.horizonBars());
    }

    private String requestDigest(TaskRequest request) {
        ObjectNode canonical = mapper.createObjectNode();
        canonical.put("taskType", TASK_TYPE).put("algorithmVersion", PriceBehaviorEvaluator.VERSION)
                .put("zoneVersion", WorkbenchStructureCalculator.VERSION)
                .put("horizonBars", request.horizonBars());
        ArrayNode ids = canonical.putArray("instIds");
        request.instIds().forEach(ids::add);
        if (request.requestedFrom() == null) canonical.putNull("requestedFrom");
        else canonical.put("requestedFrom", request.requestedFrom().toString());
        if (request.requestedTo() == null) canonical.putNull("requestedTo");
        else canonical.put("requestedTo", request.requestedTo().toString());
        return digest(canonical);
    }

    private Range range(Instant rawFrom, Instant rawTo, int defaultDays) {
        Instant to = rawTo == null ? clock.instant() : rawTo;
        Instant from = rawFrom == null ? to.minus(Duration.ofDays(defaultDays)) : rawFrom;
        if (!from.isBefore(to)) throw badRequest("时间窗口必须满足 from < to。");
        if (Duration.between(from, to).compareTo(Duration.ofDays(maxRangeDays)) > 0) {
            throw badRequest("查询窗口不能超过 " + maxRangeDays + " 天。");
        }
        return new Range(from, to);
    }

    private int horizon(Integer raw) {
        int value = raw == null ? defaultForwardBars : raw;
        if (value < PriceBehaviorEvaluator.MIN_HORIZON || value > PriceBehaviorEvaluator.MAX_HORIZON) {
            throw badRequest("前瞻窗口必须为 1 至 24 根 4H K 线。");
        }
        return value;
    }

    private String normalizeDirection(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String value = raw.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("LONG", "SHORT", "NONE").contains(value)) throw badRequest("direction 仅支持 LONG、SHORT 或 NONE。");
        return value;
    }

    private String normalizeOutcome(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String value = raw.trim().toUpperCase(Locale.ROOT);
        try {
            Outcome.valueOf(value);
        } catch (IllegalArgumentException failure) {
            throw badRequest("不支持的结果类型：" + raw);
        }
        return value;
    }

    private void requireRead() {
        if (!readEnabled) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "价格行为研究读取尚未启用。");
        }
    }

    private ObjectNode zonesNode(SourceObservation observation) {
        ObjectNode zones = mapper.createObjectNode();
        zones.set("support", zoneNode(observation.support()));
        zones.set("resistance", zoneNode(observation.resistance()));
        ObjectNode base = zones.putObject("base");
        base.set("support", zoneNode(observation.baseSupport()));
        base.set("resistance", zoneNode(observation.baseResistance()));
        return zones;
    }

    private JsonNode zoneNode(Zone zone) {
        if (zone == null) return mapper.nullNode();
        ObjectNode node = mapper.createObjectNode();
        node.set("center", number(zone.center()));
        node.set("lower", number(zone.lower()));
        node.set("upper", number(zone.upper()));
        node.put("count", zone.count());
        return node;
    }

    private ArrayNode plansNode(SourceObservation observation) {
        ArrayNode plans = mapper.createArrayNode();
        for (Plan plan : List.of(observation.longPlan(), observation.shortPlan())) {
            if (plan == null) continue;
            plans.add(planNode(plan));
        }
        return plans;
    }

    private ObjectNode planNode(Plan plan) {
        if (plan == null) return null;
        ObjectNode node = mapper.createObjectNode();
        node.put("direction", plan.direction());
        node.set("trigger", number(plan.trigger()));
        node.set("invalid", number(plan.invalid()));
        node.set("target", number(plan.target()));
        node.put("confirmed", plan.confirmed());
        return node;
    }

    private FrozenInput freezeInput(TaskInput input) {
        List<SourceObservation> observations = loadObservations(input.instIds(), input.from(), input.to());
        Map<String, Snapshot> snapshots = new LinkedHashMap<>();
        Map<String, String> marketErrors = new LinkedHashMap<>();
        for (String instId : input.instIds()) {
            try {
                Snapshot snapshot = candles.latest(instId);
                if (snapshot == null || snapshot.closedBars() == null || snapshot.closedBars().isEmpty()) {
                    throw new IllegalStateException("没有可用的已收盘 K 线。");
                }
                snapshots.put(instId, snapshot);
            } catch (RuntimeException failure) {
                marketErrors.put(instId, failure.getMessage() == null
                        ? failure.getClass().getSimpleName() : limit(failure.getMessage(), 480));
            }
        }
        return new FrozenInput(input, List.copyOf(observations), Collections.unmodifiableMap(snapshots),
                Collections.unmodifiableMap(marketErrors));
    }

    private ObjectNode frozenInputNode(FrozenInput frozen) {
        ObjectNode root = mapper.createObjectNode();
        root.put("schemaVersion", 1).put("taskType", TASK_TYPE)
                .put("evaluationVersion", PriceBehaviorEvaluator.VERSION);
        ObjectNode input = root.putObject("input");
        input.put("from", frozen.input().from().toString())
                .put("to", frozen.input().to().toString())
                .put("horizonBars", frozen.input().horizonBars());
        ArrayNode ids = input.putArray("instIds");
        frozen.input().instIds().forEach(ids::add);
        ArrayNode observations = root.putArray("observations");
        for (SourceObservation observation : frozen.observations()) {
            observations.add(frozenObservationNode(observation));
        }
        ArrayNode snapshots = root.putArray("snapshots");
        for (String instId : frozen.input().instIds()) {
            Snapshot snapshot = frozen.snapshots().get(instId);
            if (snapshot == null) continue;
            ObjectNode item = snapshots.addObject();
            item.put("instId", instId).put("source", snapshot.source())
                    .put("latestClosedOpen", snapshot.latestClosedOpen() == null
                            ? null : snapshot.latestClosedOpen().toString());
            ArrayNode bars = item.putArray("closedBars");
            for (Candle candle : snapshot.closedBars()) {
                ObjectNode bar = bars.addObject();
                bar.put("datetime", candle.datetime());
                bar.set("open", mapper.getNodeFactory().numberNode(candle.open()));
                bar.set("high", mapper.getNodeFactory().numberNode(candle.high()));
                bar.set("low", mapper.getNodeFactory().numberNode(candle.low()));
                bar.set("close", mapper.getNodeFactory().numberNode(candle.close()));
                if (candle.volume() == null) bar.putNull("volume");
                else bar.put("volume", candle.volume());
                if (candle.quoteVolume() == null) bar.putNull("quoteVolume");
                else bar.put("quoteVolume", candle.quoteVolume());
                if (candle.confirmed() == null) bar.putNull("confirmed");
                else bar.put("confirmed", candle.confirmed());
            }
        }
        ObjectNode errors = root.putObject("marketErrors");
        frozen.marketErrors().entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(entry -> errors.put(entry.getKey(), entry.getValue()));
        return root;
    }

    private ObjectNode frozenObservationNode(SourceObservation observation) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", observation.id()).put("instId", observation.instId())
                .put("timeframe", observation.timeframe())
                .put("dataCutoffAt", observation.dataCutoffAt().toString())
                .put("observedAt", observation.observedAt().toString())
                .put("zoneVersion", observation.zoneVersion())
                .put("source", observation.source())
                .put("inputDigest", observation.inputDigest())
                .put("status", observation.status())
                .put("direction", observation.direction())
                .put("rejectionReason", observation.rejectionReason())
                .put("payloadJson", observation.payloadJson());
        node.set("support", zoneNode(observation.support()));
        node.set("resistance", zoneNode(observation.resistance()));
        node.set("baseSupport", zoneNode(observation.baseSupport()));
        node.set("baseResistance", zoneNode(observation.baseResistance()));
        node.set("longPlan", planNode(observation.longPlan()));
        node.set("shortPlan", planNode(observation.shortPlan()));
        if (observation.signalOpenAt() == null) node.putNull("signalOpenAt");
        else node.put("signalOpenAt", observation.signalOpenAt().toString());
        return node;
    }

    private FrozenInput readFrozenInput(TaskRow task) {
        if (task.inputJson() == null || task.inputJson().isBlank()) {
            throw new FrozenInputException("FROZEN_INPUT_UNAVAILABLE: 任务没有可恢复的冻结输入。");
        }
        if (!sha256(task.inputJson()).equalsIgnoreCase(task.inputDigest())) {
            throw new FrozenInputException("FROZEN_INPUT_DIGEST_MISMATCH: 冻结输入摘要校验失败。");
        }
        JsonNode root = readJson(task.inputJson());
        if (!root.isObject() || root.path("schemaVersion").asInt(-1) != 1
                || !TASK_TYPE.equals(root.path("taskType").asText())
                || !PriceBehaviorEvaluator.VERSION.equals(root.path("evaluationVersion").asText())) {
            throw new FrozenInputException("FROZEN_INPUT_INVALID: 冻结输入版本或结构无效。");
        }
        JsonNode inputNode = root.path("input");
        List<String> instIds = new ArrayList<>();
        for (JsonNode id : inputNode.path("instIds")) instIds.add(id.asText());
        if (instIds.isEmpty() || !INSTRUMENTS.containsAll(instIds)) {
            throw new FrozenInputException("FROZEN_INPUT_INVALID: 冻结输入市场列表无效。");
        }
        int horizon = inputNode.path("horizonBars").asInt(-1);
        if (horizon < PriceBehaviorEvaluator.MIN_HORIZON || horizon > PriceBehaviorEvaluator.MAX_HORIZON) {
            throw new FrozenInputException("FROZEN_INPUT_INVALID: 冻结输入前瞻窗口无效。");
        }
        TaskInput input;
        try {
            input = new TaskInput(List.copyOf(instIds), Instant.parse(inputNode.path("from").asText()),
                    Instant.parse(inputNode.path("to").asText()), horizon);
        } catch (RuntimeException failure) {
            throw new FrozenInputException("FROZEN_INPUT_INVALID: 冻结输入时间窗口无效。");
        }
        List<SourceObservation> observations = new ArrayList<>();
        for (JsonNode node : root.path("observations")) {
            observations.add(parseFrozenObservation(node));
        }
        Map<String, Snapshot> snapshots = new LinkedHashMap<>();
        for (JsonNode item : root.path("snapshots")) {
            String instId = item.path("instId").asText();
            if (!instIds.contains(instId)) {
                throw new FrozenInputException("FROZEN_INPUT_INVALID: 冻结行情包含未请求市场。");
            }
            List<Candle> bars = new ArrayList<>();
            for (JsonNode bar : item.path("closedBars")) {
                bars.add(new Candle(bar.path("datetime").asText(), decimal(bar.get("open")),
                        decimal(bar.get("high")), decimal(bar.get("low")), decimal(bar.get("close")),
                        nullableText(bar.get("volume")), nullableText(bar.get("quoteVolume")),
                        bar.path("confirmed").isBoolean() ? bar.path("confirmed").asBoolean() : null));
            }
            Instant latest = textInstant(item.path("latestClosedOpen"));
            snapshots.put(instId, new Snapshot(List.copyOf(bars), latest, item.path("source").asText("")));
        }
        Map<String, String> errors = new LinkedHashMap<>();
        root.path("marketErrors").fields().forEachRemaining(entry ->
                errors.put(entry.getKey(), entry.getValue().asText()));
        return new FrozenInput(input, List.copyOf(observations), Collections.unmodifiableMap(snapshots),
                Collections.unmodifiableMap(errors));
    }

    private static SourceObservation parseFrozenObservation(JsonNode node) {
        try {
            long id = node.path("id").asLong(-1);
            Instant cutoff = Instant.parse(node.path("dataCutoffAt").asText());
            Instant observed = Instant.parse(node.path("observedAt").asText());
            if (id <= 0 || !node.isObject()) throw new IllegalArgumentException();
            return new SourceObservation(id, node.path("instId").asText(), node.path("timeframe").asText(),
                    cutoff, observed, node.path("zoneVersion").asText(), nullableText(node.get("source")),
                    nullableText(node.get("inputDigest")), node.path("status").asText(),
                    nullableText(node.get("direction")), nullableText(node.get("rejectionReason")),
                    node.path("payloadJson").asText(""), zone(node.get("support")),
                    zone(node.get("resistance")), zone(node.get("baseSupport")),
                    zone(node.get("baseResistance")), frozenPlan(node.get("longPlan"), "LONG"),
                    frozenPlan(node.get("shortPlan"), "SHORT"), textInstant(node.get("signalOpenAt")));
        } catch (RuntimeException failure) {
            throw new FrozenInputException("FROZEN_INPUT_INVALID: 冻结观察记录结构无效。");
        }
    }

    private static Plan frozenPlan(JsonNode node, String expectedDirection) {
        if (node == null || !node.isObject() || !node.path("trigger").isNumber()
                || !node.path("invalid").isNumber() || !node.path("target").isNumber()) return null;
        String direction = node.path("direction").asText(expectedDirection);
        return new Plan(direction, node.path("trigger").asDouble(), node.path("invalid").asDouble(),
                node.path("target").asDouble(), node.path("confirmed").asBoolean(false));
    }

    private static BigDecimal decimal(JsonNode node) {
        if (node == null || node.isNull()) return null;
        try {
            return node.isNumber() ? node.decimalValue() : new BigDecimal(node.asText());
        } catch (RuntimeException failure) {
            return null;
        }
    }

    private static String nullableText(JsonNode node) {
        return node == null || node.isNull() || !node.isTextual() ? null : node.asText();
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private String digest(Object value) {
        try {
            String canonical = mapper.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                    .writeValueAsString(value);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception failure) {
            throw new IllegalStateException("Unable to digest research input", failure);
        }
    }

    private Map<String, Object> readMap(JsonNode node) {
        return mapper.convertValue(node, LinkedHashMap.class);
    }

    private String json(JsonNode node) {
        try {
            return mapper.writeValueAsString(node);
        } catch (Exception failure) {
            throw new IllegalStateException("Unable to serialize JSON", failure);
        }
    }

    private JsonNode readJson(String text) {
        if (text == null || text.isBlank()) return mapper.nullNode();
        try {
            return mapper.readTree(text);
        } catch (Exception failure) {
            return mapper.nullNode();
        }
    }

    private JsonNode number(Double value) {
        return value == null || !Double.isFinite(value) ? mapper.nullNode()
                : mapper.getNodeFactory().numberNode(value);
    }

    private static Double finite(Double value) {
        return value != null && Double.isFinite(value) ? value : null;
    }

    private static int count(List<ObservationRow> rows, String outcome) {
        return (int) rows.stream().filter(row -> outcome.equals(row.outcome())).count();
    }

    private static int countRebuild(List<ObservationRow> rows, String status) {
        return (int) rows.stream().filter(row -> status.equals(row.rebuildStatus())).count();
    }

    private JsonNode mean(List<ObservationRow> rows, java.util.function.Function<ObservationRow, Double> getter) {
        List<Double> values = rows.stream().map(getter)
                .filter(value -> value != null && Double.isFinite(value)).toList();
        if (values.isEmpty()) return mapper.nullNode();
        return mapper.getNodeFactory().numberNode(values.stream().mapToDouble(Double::doubleValue).average()
                .orElse(0));
    }

    private static Instant optionalInstant(JsonNode body, String field) {
        String value = text(body, field);
        if (value == null) return null;
        try {
            return Instant.parse(value);
        } catch (RuntimeException failure) {
            throw badRequest(field + " 必须是带时区的 ISO 日期时间。");
        }
    }

    private static String text(JsonNode body, String field) {
        JsonNode node = body.path(field);
        return node.isTextual() && !node.asText().isBlank() ? node.asText().trim() : null;
    }

    private static Instant textInstant(JsonNode node) {
        if (node == null || !node.isTextual()) return null;
        try {
            return Instant.parse(node.asText());
        } catch (RuntimeException failure) {
            return null;
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String limit(String value, int maximum) {
        if (value == null) return null;
        return value.length() <= maximum ? value : value.substring(0, maximum);
    }

    private static double clean(double value) {
        return Double.parseDouble(BigDecimal.valueOf(value).stripTrailingZeros().toPlainString());
    }

    private static Timestamp timestamp(Instant value) {
        return Timestamp.from(value);
    }

    private static Object[] prepend(Object first, List<Object> rest) {
        List<Object> all = new ArrayList<>(rest.size() + 1);
        all.add(first);
        all.addAll(rest);
        return all.toArray();
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    private static ResponseStatusException badRequest(String detail) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail);
    }

    private static final class ResourceNotFound extends ResponseStatusException {
        ResourceNotFound(String detail) {
            super(HttpStatus.NOT_FOUND, detail);
        }
    }

    private record Range(Instant from, Instant to) { }

    private record TaskRequest(List<String> instIds, Instant requestedFrom, Instant requestedTo,
            Instant from, Instant to, int horizonBars) { }

    private record TaskInput(List<String> instIds, Instant from, Instant to, int horizonBars) { }

    private record FrozenInput(TaskInput input, List<SourceObservation> observations,
            Map<String, Snapshot> snapshots, Map<String, String> marketErrors) { }

    private record PersistOutcome(boolean created, boolean reused, boolean updated,
            boolean ignoredCorrection) { }

    private record TaskRow(String taskId, String taskType, String ownerUsername, String ownerAccountId,
            String idempotencyKey, String requestDigest, String inputDigest, String algorithmVersion,
            String parametersJson, String inputJson, String status, int progress, int attempt, int maxAttempts,
            int recoveryCount, String leaseOwner, Long leaseUntilMs, String resultSummaryJson,
            String resultDigest, String failureReason, Long createdAtMs, Long startedAtMs,
            Long finishedAtMs, Long updatedAtMs) { }

    private record JsonRow(long id, String instId, String timeframe, Timestamp dataCutoffAt, Timestamp observedAt,
            String algorithmVersion, String source, String inputDigest, String status, String direction,
            String rejectionReason, String payload) { }

    private record ObservationRow(long id, String instId, String timeframe, long dataCutoffMs, long observedAtMs,
            String direction, String triggerType, String sourceStatus, String rejectionReason, String zoneVersion,
            String evaluationVersion, int horizonBars, long windowStartMs, long windowEndMs, boolean windowComplete,
            int barsAvailable, String outcome, String outcomeDetail, Long resolvedAtMs, Integer barsToResolution,
            Double signalClose, Double maxFavorableExcursion, Double maxAdverseExcursion, Double forwardReturn,
            boolean overlapSkipped, String dataSource, long sourceObservationId, String sourceInputDigest,
            long inputWindowStartMs, long inputWindowEndMs, int inputBars, String rebuildDigest,
            String rebuildStatus, Double triggerPrice, Double invalidPrice, Double targetPrice, String zonesJson,
            String payloadJson, String firstTaskId, String lastTaskId, long firstEvaluatedAtMs, long updatedAtMs,
            int evaluationRevision, int correctionCount) { }

    private static final class FrozenInputException extends RuntimeException {
        FrozenInputException(String message) {
            super(message);
        }
    }

    private static final class LeaseLostException extends RuntimeException { }

    private TaskRow taskRow(ResultSet result) throws SQLException {
        return new TaskRow(result.getString("task_id"), result.getString("task_type"),
                result.getString("owner_username"), result.getString("owner_account_id"),
                result.getString("idempotency_key"), result.getString("request_digest"),
                result.getString("input_digest"), result.getString("algorithm_version"),
                result.getString("parameters_json"), result.getString("input_json"),
                result.getString("status"), result.getInt("progress"), result.getInt("attempt"),
                result.getInt("max_attempts"), result.getInt("recovery_count"),
                result.getString("lease_owner"), nullableLong(result, "lease_until_ms"),
                result.getString("result_summary_json"), result.getString("result_digest"),
                result.getString("failure_reason"), result.getLong("created_at_ms"),
                nullableLong(result, "started_at_ms"), nullableLong(result, "finished_at_ms"),
                result.getLong("updated_at_ms"));
    }

    private JsonRow jsonRow(ResultSet result) throws SQLException {
        return new JsonRow(result.getLong("id"), result.getString("inst_id"), result.getString("timeframe"),
                result.getTimestamp("data_cutoff_at"), result.getTimestamp("observed_at"),
                result.getString("algorithm_version"), result.getString("source"), result.getString("input_digest"),
                result.getString("status"), result.getString("preferred_direction"),
                result.getString("rejection_reason"), result.getString("payload"));
    }

    private ObservationRow row(ResultSet result) throws SQLException {
        return new ObservationRow(result.getLong("id"), result.getString("inst_id"),
                result.getString("timeframe"), result.getLong("data_cutoff_ms"), result.getLong("observed_at_ms"),
                result.getString("direction"), result.getString("trigger_type"), result.getString("source_status"),
                result.getString("rejection_reason"), result.getString("zone_version"),
                result.getString("evaluation_version"), result.getInt("horizon_bars"),
                result.getLong("window_start_ms"), result.getLong("window_end_ms"), result.getBoolean("window_complete"),
                result.getInt("bars_available"), result.getString("outcome"), result.getString("outcome_detail"),
                nullableLong(result, "resolved_at_ms"), nullableInt(result, "bars_to_resolution"),
                nullableDouble(result, "signal_close"), nullableDouble(result, "max_favorable_excursion"),
                nullableDouble(result, "max_adverse_excursion"), nullableDouble(result, "forward_return"),
                result.getBoolean("overlap_skipped"), result.getString("data_source"),
                result.getLong("source_observation_id"), result.getString("source_input_digest"),
                result.getLong("input_window_start_ms"), result.getLong("input_window_end_ms"),
                result.getInt("input_bars"), result.getString("rebuild_digest"), result.getString("rebuild_status"),
                nullableDouble(result, "trigger_price"), nullableDouble(result, "invalid_price"),
                nullableDouble(result, "target_price"), result.getString("zones_json"), result.getString("payload_json"),
                result.getString("first_task_id"), result.getString("last_task_id"),
                result.getLong("first_evaluated_at_ms"), result.getLong("updated_at_ms"),
                result.getInt("evaluation_revision"), result.getInt("correction_count"));
    }

    private static Long nullableLong(ResultSet result, String column) throws SQLException {
        long value = result.getLong(column);
        return result.wasNull() ? null : value;
    }

    private static Integer nullableInt(ResultSet result, String column) throws SQLException {
        int value = result.getInt(column);
        return result.wasNull() ? null : value;
    }

    private static Double nullableDouble(ResultSet result, String column) throws SQLException {
        double value = result.getDouble(column);
        return result.wasNull() ? null : value;
    }
}
