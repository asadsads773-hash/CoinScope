package com.stockvision.research;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.quant.QuantResearchService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Server-side authority for the four-market state task. Java owns identity, permission,
 * idempotency and frozen input; the isolated research service only stores and executes jobs.
 */
@Service
public class ResearchJobService {
    public static final String JOB_TYPE = "MARKET_STATE_4H";
    public static final String LEGACY_JOB_TYPE = "BTC_MARKET_STATE_4H";
    public static final String TASK_TYPE = "MARKET_STATE_4H";
    public static final String INST_ID = ResearchMarkets.BTC;
    public static final String BAR = ResearchMarkets.BAR;
    public static final String ALGORITHM_VERSION = "market-state-4h-v1";
    public static final String LEGACY_ALGORITHM_VERSION = "btc-4h-market-state-v1";
    public static final long FOUR_HOURS_MS = 4L * 60 * 60 * 1000;
    static final int CANDLE_COUNT = 300;

    private static final Logger log = LoggerFactory.getLogger(ResearchJobService.class);
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{8,128}");
    private static final Pattern JOB_ID = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final Pattern PARAMETER_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]{0,63}");
    private static final Set<String> SUBMIT_FIELDS = Set.of("jobType", "instId", "bar", "idempotencyKey", "parameters");
    private static final Set<String> RAW_STATUSES = Set.of("QUEUED", "RUNNING", "RETRY_WAIT", "SUCCEEDED", "FAILED", "CANCELLED");
    private static final Set<String> TERMINAL = Set.of("SUCCEEDED", "FAILED", "CANCELLED", "CANCELED");
    private static final List<String> INPUT_FIELDS = List.of("instId", "bar", "observedAt", "pairedInstId",
            "candles", "pairedCandles", "orderFlow", "funding", "dataChecks");

    private final ResearchProperties properties;
    private final ResearchApiClient client;
    private final QuantResearchService quantResearch;
    private final MarketStateSettings settings;
    private final ObjectMapper mapper;
    private final Clock clock;

    @Autowired
    public ResearchJobService(ResearchProperties properties, ResearchApiClient client,
            QuantResearchService quantResearch, MarketStateSettings settings, ObjectMapper mapper) {
        this(properties, client, quantResearch, settings, mapper, Clock.systemUTC());
    }

    ResearchJobService(ResearchProperties properties, ResearchApiClient client,
            QuantResearchService quantResearch, MarketStateSettings settings, ObjectMapper mapper, Clock clock) {
        this.properties = properties;
        this.client = client;
        this.quantResearch = quantResearch;
        this.settings = settings;
        this.mapper = mapper;
        this.clock = clock;
    }

    public JsonNode submit(ResearchPrincipal actor, JsonNode body, String headerKey) {
        requireEnabled();
        ObjectNode request = requireObject(body);
        requireOnlyFields(request, SUBMIT_FIELDS, "研究任务提交");
        String key = resolveIdempotencyKey(request.path("idempotencyKey"), headerKey);
        String requestedType = optionalText(request, "jobType", JOB_TYPE).toUpperCase(Locale.ROOT);
        String instId = ResearchMarkets.normalize(optionalText(request, "instId", INST_ID));
        String bar = optionalText(request, "bar", BAR);
        if ("4h".equalsIgnoreCase(bar)) bar = "4H";
        if (!JOB_TYPE.equals(requestedType) && !LEGACY_JOB_TYPE.equals(requestedType)) {
            throw badRequest("当前仅支持 MARKET_STATE_4H 四市场状态任务。");
        }
        if (LEGACY_JOB_TYPE.equals(requestedType) && !ResearchMarkets.BTC.equals(instId)) {
            throw badRequest("旧 BTC 任务类型只能用于 BTC-USDT-SWAP。");
        }
        if (!ResearchMarkets.supported(instId)) throw badRequest("当前研究任务仅支持 BTC、XAU、QQQ、SPY 永续合约。");
        if (!BAR.equals(bar)) throw badRequest("当前研究任务仅支持 4H 周期。");
        ObjectNode fixed = fixedParameters(instId, bar);
        ObjectNode parameters = parameters(request.path("parameters"));
        if (!parameters.isEmpty() && !parameters.equals(fixed)) throw badRequest("研究任务参数与固定白名单不一致。");
        requireMarketEnabled(instId);

        JsonNode existing = findByKey(actor.username(), key);
        if (existing != null) return reuse(existing, key, JOB_TYPE, instId, bar, false);

        ObjectNode frozen = freeze(instId, bar);
        ObjectNode input = researchInput(frozen);
        ObjectNode range = dataRange(frozen);
        return submitFrozen(actor, key, instId, bar, fixed, input, range, null);
    }

    public JsonNode list(ResearchPrincipal actor, String idempotencyKey, int limit) {
        return list(actor, idempotencyKey, limit, null, null, null, null);
    }

    public JsonNode list(ResearchPrincipal actor, String idempotencyKey, int limit,
            String market, String timeframe, String from, String to) {
        requireEnabled();
        if (limit < 1 || limit > properties.getMaxListLimit()) {
            throw badRequest("研究任务列表数量必须在 1 到 " + properties.getMaxListLimit() + " 之间。");
        }
        if (idempotencyKey != null && !idempotencyKey.isBlank() && !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
            throw badRequest("幂等键格式无效。");
        }
        String normalizedMarket = blankToNull(market);
        if (normalizedMarket != null) {
            normalizedMarket = ResearchMarkets.normalize(normalizedMarket);
            if (!ResearchMarkets.supported(normalizedMarket)) throw badRequest("市场过滤条件无效。");
        }
        String normalizedTimeframe = blankToNull(timeframe);
        if (normalizedTimeframe != null && !BAR.equalsIgnoreCase(normalizedTimeframe)) {
            throw badRequest("周期过滤条件仅支持 4H。");
        }
        if (normalizedTimeframe != null) normalizedTimeframe = BAR;
        String normalizedFrom = instantFilter(from, "from");
        String normalizedTo = instantFilter(to, "to");
        if (normalizedFrom != null && normalizedTo != null && parseInstant(normalizedFrom).isAfter(parseInstant(normalizedTo))) {
            throw badRequest("开始时间不能晚于结束时间。");
        }

        Map<String, ObjectNode> merged = new LinkedHashMap<>();
        JsonNode own = fetchList(actor.username(), idempotencyKey, limit, normalizedMarket,
                normalizedTimeframe, normalizedFrom, normalizedTo);
        for (JsonNode raw : own.path("jobs")) {
            validateRaw(raw);
            requireOwnership(actor, raw);
            ObjectNode normalized = normalizeJob(raw);
            merged.put(normalized.path("jobId").asText(), normalized);
        }
        JsonNode scheduled = fetchList(ResearchPrincipal.scheduler().username(), idempotencyKey, limit,
                normalizedMarket, normalizedTimeframe, normalizedFrom, normalizedTo);
        for (JsonNode raw : scheduled.path("jobs")) {
            validateRaw(raw);
            if (!requireReadable(actor, raw)) continue;
            ObjectNode normalized = normalizeJob(raw);
            merged.putIfAbsent(normalized.path("jobId").asText(), normalized);
        }
        List<ObjectNode> jobs = new ArrayList<>(merged.values());
        jobs.sort(Comparator.comparing((ObjectNode job) -> job.path("createdAt").asText(""))
                .reversed().thenComparing(job -> job.path("jobId").asText(""), Comparator.<String>reverseOrder()));
        ArrayNode normalizedJobs = mapper.createArrayNode();
        for (int index = 0; index < jobs.size() && index < limit; index++) normalizedJobs.add(jobs.get(index));
        ObjectNode result = mapper.createObjectNode();
        result.set("jobs", normalizedJobs);
        result.put("count", normalizedJobs.size());
        if (idempotencyKey != null && !idempotencyKey.isBlank()) result.put("idempotencyKey", idempotencyKey.trim());
        return result;
    }

    public JsonNode detail(ResearchPrincipal actor, String jobId) {
        requireEnabled();
        validateJobId(jobId);
        JsonNode raw = fetch(actor, jobId);
        validateRaw(raw);
        if (!requireReadable(actor, raw)) throw forbidden();
        ObjectNode normalized = normalizeJob(raw);
        attachResult(raw, normalized);
        return normalized;
    }

    /** Authorization and existence check for event streaming without reading the terminal result. */
    public JsonNode streamContext(ResearchPrincipal actor, String jobId) {
        requireEnabled();
        validateJobId(jobId);
        JsonNode raw = fetch(actor, jobId);
        validateRaw(raw);
        if (!requireReadable(actor, raw)) throw forbidden();
        return normalizeJob(raw);
    }

    public JsonNode events(ResearchPrincipal actor, String jobId, long after, int limit) {
        requireEnabled();
        validateJobId(jobId);
        if (after < 0) throw badRequest("事件序号不能为负数。");
        if (limit < 1 || limit > properties.getMaxEventsPerBatch()) {
            throw badRequest("事件批量数量必须在 1 到 " + properties.getMaxEventsPerBatch() + " 之间。");
        }
        JsonNode raw = fetch(actor, jobId);
        validateRaw(raw);
        if (!requireReadable(actor, raw)) throw forbidden();
        JsonNode batch;
        try {
            batch = client.events(jobId, actor.username(), after, limit);
        } catch (ResearchApiTimeoutException exception) {
            throw unavailable("研究服务响应超时，请稍后重试。");
        } catch (ResearchApiUnavailableException exception) {
            throw unavailable("研究任务服务暂不可用，请稍后重试。");
        }
        if (!jobId.equals(batch.path("jobId").asText()) || !batch.path("events").isArray()) {
            throw badGateway("研究服务返回了无效事件。");
        }
        ObjectNode result = mapper.createObjectNode();
        result.put("jobId", jobId);
        String jobStatus = mapStatus(raw.path("status").asText(), cancelRequested(raw));
        ArrayNode events = result.putArray("events");
        long previous = after;
        for (JsonNode event : batch.path("events")) {
            long sequence = event.has("sequence") ? event.path("sequence").asLong(-1) : event.path("seq").asLong(-1);
            String type = event.hasNonNull("type") ? event.path("type").asText("")
                    : event.path("eventType").asText("");
            if (sequence <= previous || type.isBlank()) throw badGateway("研究服务返回了无效或乱序事件。");
            previous = sequence;
            int progress = Math.max(0, Math.min(100, event.path("progress").asInt(0)));
            JsonNode payload = event.path("payload").isObject() ? event.path("payload") : mapper.createObjectNode();
            String terminalStatus = payload.path("terminalStatus").asText("");
            boolean terminal = TERMINAL.contains(terminalStatus.toUpperCase(Locale.ROOT));
            String eventStatus = terminal ? mapStatus(terminalStatus, false) : eventStatus(type, jobStatus);
            ObjectNode mapped = events.addObject();
            mapped.put("sequence", sequence);
            mapped.put("type", type);
            mapped.put("jobId", jobId);
            mapped.put("progress", progress);
            if (event.hasNonNull("createdAt")) mapped.put("createdAt", event.path("createdAt").asText());
            ObjectNode data = mapped.putObject("data");
            if (payload.isObject()) data.setAll((ObjectNode) payload);
            data.put("jobId", jobId).put("status", eventStatus).put("progress", progress).put("terminal", terminal);
        }
        result.put("jobStatus", jobStatus);
        result.put("terminal", TERMINAL.contains(mapStatus(raw.path("status").asText(), cancelRequested(raw))));
        result.put("lastSequence", previous);
        result.put("nextAfter", previous);
        result.put("pageSize", events.size());
        result.put("hasMore", events.size() >= limit);
        return result;
    }

    public JsonNode cancel(ResearchPrincipal actor, String jobId, String reason) {
        requireEnabled();
        validateJobId(jobId);
        JsonNode raw = fetch(actor, jobId);
        validateRaw(raw);
        if (!requireReadable(actor, raw)) throw forbidden();
        if (TERMINAL.contains(raw.path("status").asText().toUpperCase(Locale.ROOT))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "研究任务已结束，无法取消。");
        }
        ObjectNode request = mapper.createObjectNode()
                .put("subject", principalOf(raw))
                .put("requestedBy", actor.username());
        JsonNode response;
        try {
            response = client.cancel(jobId, request);
        } catch (ResearchApiTimeoutException exception) {
            throw unavailable("研究任务取消结果未知，请刷新任务状态核对。");
        } catch (ResearchApiUnavailableException exception) {
            throw unavailable("研究任务服务暂不可用，请稍后重试。");
        }
        if (!jobId.equals(response.path("jobId").asText()) || !response.path("status").isTextual()) {
            throw badGateway("研究服务返回了无效取消结果。");
        }
        ObjectNode result = mapper.createObjectNode();
        result.put("jobId", jobId);
        result.put("accepted", true);
        result.put("status", mapStatus(response.path("status").asText(), response.path("cancelRequested").asBoolean(false)));
        result.put("cancelRequested", response.path("cancelRequested").asBoolean(true));
        result.put("at", clock.instant().toString());
        if (reason != null && !reason.isBlank()) result.put("reason", sanitizeReason(reason));
        return result;
    }

    /** Status is diagnostic: unavailable upstream is reported in the body instead of failing the page. */
    public ObjectNode serviceStatus() {
        ObjectNode root = mapper.createObjectNode();
        root.put("enabled", properties.isJobsEnabled())
                .put("jobsEnabled", properties.isJobsEnabled())
                .put("scheduleEnabled", properties.isScheduleEnabled())
                .put("configured", properties.configured());
        ObjectNode service = root.putObject("service");
        if (!properties.isJobsEnabled()) {
            service.put("available", false).put("error", "DISABLED");
        } else if (!properties.configured()) {
            service.put("available", false).put("error", "NOT_CONFIGURED");
        } else {
            try {
                JsonNode upstream = client.status();
                service.put("available", true).put("service", upstream.path("service").asText(properties.getServiceName()))
                        .put("version", upstream.path("serviceVersion").asText(upstream.path("version").asText("unknown")))
                        .putNull("error");
                putNullableBoolean(service, "intakeEnabled", upstream.path("intakeEnabled"));
                putNullableBoolean(service, "claimEnabled", upstream.path("claimEnabled"));
                putNullableText(service, "claimState", textOrNull(upstream.path("claimState")));
                putNullableText(service, "workerHeartbeatState",
                        textOrNull(upstream.path("workerHeartbeatState")));
                putNullableText(service, "queueState", textOrNull(upstream.path("queueState")));
                numberOrNull(service, "queueLength", upstream.path("queueLength"));
                numberOrNull(service, "executableQueueLength", upstream.path("executableQueueLength"));
                numberOrNull(service, "oldestWaitingSeconds", upstream.path("oldestWaitingSeconds"));
                String heartbeat = textOrNull(upstream.path("workerHeartbeatAt"));
                if (heartbeat == null) service.putNull("workerHeartbeatAt");
                else service.put("workerHeartbeatAt", heartbeat);
                Instant heartbeatAt = parseInstantOrNull(heartbeat);
                Instant checkedAt = clock.instant();
                String heartbeatState = textOrNull(upstream.path("workerHeartbeatState"));
                boolean future = "FUTURE".equalsIgnoreCase(heartbeatState)
                        || heartbeatAt != null && heartbeatAt.isAfter(checkedAt.plusSeconds(5));
                Long age = heartbeatAt == null || future ? null
                        : Math.max(0, Duration.between(heartbeatAt, checkedAt).getSeconds());
                if (age == null) service.putNull("workerHeartbeatAgeSeconds"); else service.put("workerHeartbeatAgeSeconds", age);
                boolean serverFresh = heartbeatState == null || "FRESH".equalsIgnoreCase(heartbeatState);
                boolean heartbeatValid = !future && serverFresh && age != null
                        && age * 1000 <= properties.getWorkerStaleAfterMs();
                boolean claimPaused = upstream.path("claimEnabled").isBoolean()
                        && !upstream.path("claimEnabled").asBoolean();
                service.put("workerClockSkew", future);
                service.put("workerHeartbeatValid", heartbeatValid);
                service.put("workerHealthy", heartbeatValid && !claimPaused);
                String lastSuccess = textOrNull(upstream.path("lastSuccessAt"));
                if (lastSuccess == null) service.putNull("lastSuccessAt"); else service.put("lastSuccessAt", lastSuccess);
                String workerState = textOrNull(upstream.path("workerState"));
                if (workerState != null) service.put("workerState", workerState);
            } catch (ResponseStatusException exception) {
                service.put("available", false).put("error", statusCode(exception));
            } catch (ResearchApiTimeoutException exception) {
                service.put("available", false).put("error", "TIMEOUT");
            } catch (ResearchApiUnavailableException exception) {
                service.put("available", false).put("error", "UNAVAILABLE");
            }
        }
        root.put("checkedAt", clock.instant().toString());
        return root;
    }

    public JsonNode settings() {
        ObjectNode root = mapper.createObjectNode();
        root.put("taskType", JOB_TYPE).put("algorithmVersion", ALGORITHM_VERSION).put("bar", BAR);
        ArrayNode markets = root.putArray("markets");
        for (MarketStateSettings.Setting setting : settings.settings()) {
            ObjectNode entry = markets.addObject();
            entry.put("instId", setting.market()).put("code", ResearchMarkets.code(setting.market()))
                    .put("enabled", setting.enabled());
            if (setting.updatedBy() == null) entry.putNull("updatedBy"); else entry.put("updatedBy", setting.updatedBy());
            if (setting.updatedAt() == null) entry.putNull("updatedAt"); else entry.put("updatedAt", setting.updatedAt().toString());
        }
        root.put("checkedAt", clock.instant().toString());
        return root;
    }

    public JsonNode setMarketEnabled(ResearchPrincipal actor, String market, boolean enabled) {
        requireEnabled();
        String normalized = ResearchMarkets.normalize(market);
        if (!ResearchMarkets.supported(normalized)) throw badRequest("仅支持 BTC、XAU、QQQ、SPY。");
        settings.setEnabled(normalized, enabled, actor.username(), clock.instant());
        return settings();
    }

    public Map<String, Boolean> enabledMarkets() {
        Map<String, Boolean> enabled = new LinkedHashMap<>();
        for (String market : ResearchMarkets.ALL) enabled.put(market, settings.isEnabled(market));
        return enabled;
    }

    /**
     * Java is the only periodic trigger. Every market is attempted independently; the deterministic
     * close-time key means a restart or retry cannot create a second record for the same cutoff.
     */
    public List<ScheduledTrigger> triggerScheduled(Instant now) {
        requireEnabled();
        long closedAtMillis = latestClosedAtMillis(now);
        if (now.toEpochMilli() < closedAtMillis + properties.getCloseGraceMs()) return List.of();
        Instant closedAt = Instant.ofEpochMilli(closedAtMillis);
        List<ScheduledTrigger> results = new ArrayList<>();
        for (String instId : ResearchMarkets.ALL) {
            results.add(triggerScheduledAt(instId, closedAt, now));
        }
        return results;
    }

    public ScheduledTrigger triggerScheduledAt(String instId, Instant closedAt, Instant now) {
        String key = scheduledKey(instId, closedAt.toEpochMilli(), ALGORITHM_VERSION);
        ResearchPrincipal actor = ResearchPrincipal.scheduler();
        try {
            JsonNode existing = findByKey(actor.username(), key);
            if (existing != null) {
                ObjectNode reused = reuse(existing, key, JOB_TYPE, instId, BAR, false);
                return new ScheduledTrigger(instId, closedAt, "REUSED", null, reused);
            }
            if (!settings.isEnabled(instId)) {
                return new ScheduledTrigger(instId, closedAt, "SKIPPED", "MARKET_DISABLED", null);
            }
            ObjectNode frozen = freeze(instId, BAR, closedAt);
            ObjectNode job = submitFrozen(actor, key, instId, BAR, fixedParameters(instId, BAR),
                    researchInput(frozen), dataRange(frozen), closedAt);
            String action = job.path("reused").asBoolean(false) ? "REUSED" : "SUBMITTED";
            return new ScheduledTrigger(instId, closedAt, action, null, job);
        } catch (ResearchSubmissionUnknownException exception) {
            return new ScheduledTrigger(instId, closedAt, "PENDING_UNKNOWN",
                    "SUBMISSION_UNKNOWN:" + key, null);
        } catch (ResponseStatusException exception) {
            int status = exception.getStatusCode().value();
            if (status == HttpStatus.CONFLICT.value()) {
                try {
                    JsonNode existing = findByKey(actor.username(), key);
                    if (existing != null) {
                        ObjectNode reused = reuse(existing, key, JOB_TYPE, instId, BAR, true);
                        return new ScheduledTrigger(instId, closedAt, "REUSED", null, reused);
                    }
                } catch (RuntimeException ignored) {
                    // Preserve the original conflict below when exact recovery also fails.
                }
            }
            String message = safeMessage(exception);
            log.warn("市场状态定时任务暂不可完成 market={} closedAt={} reason={}", instId, closedAt, message);
            return new ScheduledTrigger(instId, closedAt,
                    status == HttpStatus.UNPROCESSABLE_ENTITY.value()
                            || status == HttpStatus.BAD_GATEWAY.value()
                            || status == HttpStatus.SERVICE_UNAVAILABLE.value()
                            || status == HttpStatus.GATEWAY_TIMEOUT.value() ? "PENDING" : "FAILED",
                    message, null);
        } catch (RuntimeException exception) {
            String message = safeMessage(exception);
            log.warn("市场状态定时任务失败 market={} closedAt={} reason={}", instId, closedAt, message);
            return new ScheduledTrigger(instId, closedAt, "FAILED", message, null);
        }
    }

    public static long latestClosedAtMillis(Instant now) {
        return Math.floorDiv(now.toEpochMilli(), FOUR_HOURS_MS) * FOUR_HOURS_MS;
    }

    public static String scheduledKey(String instId, long closedAtMillis) {
        return scheduledKey(instId, closedAtMillis, ALGORITHM_VERSION);
    }

    static String scheduledKey(String instId, long closedAtMillis, String algorithmVersion) {
        return "scheduled:" + instId + ":" + BAR + ":" + closedAtMillis + ":" + algorithmVersion;
    }

    private ObjectNode submitFrozen(ResearchPrincipal actor, String key, String instId, String bar,
            ObjectNode parameters, ObjectNode input, ObjectNode range, Instant closedAt) {
        ObjectNode payload = mapper.createObjectNode();
        payload.put("taskType", TASK_TYPE).put("subject", actor.username()).put("idempotencyKey", key)
                .put("algorithmVersion", ALGORITHM_VERSION).put("maxAttempts", 3);
        payload.set("parameters", parameters);
        payload.set("input", input);
        if (closedAt != null) {
            payload.putObject("schedule").put("market", instId).put("timeframe", bar).put("closeAt", closedAt.toString());
        }
        try {
            JsonNode response = client.submit(payload);
            JsonNode raw = response.path("job").isObject() ? response.path("job") : response;
            validateRaw(raw);
            requireOwnership(actor, raw);
            if (!key.equals(raw.path("idempotencyKey").asText())) throw badGateway("研究服务返回的幂等键不一致。");
            if (response.hasNonNull("jobId") && !response.path("jobId").asText().equals(raw.path("jobId").asText())) {
                throw badGateway("研究服务返回的任务编号不一致。");
            }
            boolean reused = response.path("deduplicated").asBoolean(false);
            ObjectNode result = normalizeJob(raw);
            if (result.path("dataRange").isNull() && range != null) result.set("dataRange", range);
            result.put("reused", reused);
            return result;
        } catch (ResearchApiTimeoutException exception) {
            JsonNode recovered = recoverByKey(actor.username(), key);
            if (recovered != null) {
                ObjectNode result = reuse(recovered, key, JOB_TYPE, instId, bar, true);
                result.put("recovered", true);
                return result;
            }
            throw new ResearchSubmissionUnknownException(key);
        } catch (ResearchApiUnavailableException exception) {
            throw unavailable("研究任务服务暂不可用，请稍后按幂等键查询后再试。");
        }
    }

    private JsonNode recoverByKey(String principal, String key) {
        try {
            return findByKey(principal, key);
        } catch (RuntimeException exception) {
            log.warn("研究任务提交超时后按幂等键找回失败：{}", exception.getMessage());
            return null;
        }
    }

    private JsonNode findByKey(String principal, String key) {
        JsonNode response = fetchList(principal, key, Math.min(20, properties.getMaxListLimit()), null, null, null, null);
        JsonNode jobs = response.path("jobs");
        if (!jobs.isArray()) throw badGateway("研究服务返回了无效任务列表。");
        JsonNode match = null;
        for (JsonNode candidate : jobs) {
            validateRaw(candidate);
            if (!principal.equals(principalOf(candidate))) throw badGateway("研究服务返回了越权任务。");
            if (!key.equals(candidate.path("idempotencyKey").asText())) continue;
            if (match != null && !match.path("jobId").asText().equals(candidate.path("jobId").asText())) {
                throw badGateway("研究服务返回了重复的幂等键结果。");
            }
            match = candidate;
        }
        return match;
    }

    private JsonNode fetchList(String subject, String key, int limit, String market, String timeframe,
            String from, String to) {
        try {
            return client.list(subject, key, limit, market, timeframe, from, to);
        } catch (ResearchApiTimeoutException exception) {
            throw unavailable("研究服务响应超时，请稍后重试。");
        } catch (ResearchApiUnavailableException exception) {
            throw unavailable("研究任务服务暂不可用，请稍后重试。");
        }
    }

    private JsonNode fetch(ResearchPrincipal actor, String jobId) {
        try {
            return client.job(jobId, actor.username());
        } catch (ResearchApiTimeoutException exception) {
            throw unavailable("研究服务响应超时，请稍后重试。");
        } catch (ResearchApiUnavailableException exception) {
            throw unavailable("研究任务服务暂不可用，请稍后重试。");
        }
    }

    private void attachResult(JsonNode raw, ObjectNode normalized) {
        if (!TERMINAL.contains(raw.path("status").asText().toUpperCase(Locale.ROOT))) return;
        JsonNode result = raw.has("result") && raw.path("result").isObject() ? raw.path("result") : null;
        if (result == null) {
            try {
                result = client.result(raw.path("jobId").asText(), principalOf(raw));
            } catch (ResearchApiTimeoutException | ResearchApiUnavailableException exception) {
                throw unavailable("研究终态结果暂时不可用，请稍后刷新。");
            } catch (ResponseStatusException exception) {
                if (exception.getStatusCode().value() != HttpStatus.NOT_FOUND.value()) throw exception;
                return;
            }
        }
        if (result == null || !result.isObject()) return;
        ObjectNode copy = result.deepCopy();
        if (copy.hasNonNull("inputDigest")) copy.put("inputDigest", digestWithPrefix(copy.path("inputDigest").asText()));
        if (copy.hasNonNull("outputDigest")) copy.put("outputDigest", digestWithPrefix(copy.path("outputDigest").asText()));
        normalized.set("result", copy);
        JsonNode output = copy.path("output");
        if (output.isObject()) {
            JsonNode stateRange = output.path("marketState").path("dataRange");
            if (normalized.path("dataRange").isNull() && stateRange.isObject()) normalized.set("dataRange", stateRange.deepCopy());
            JsonNode errorCode = copy.path("errorCode");
            if (normalized.path("error").isNull() && errorCode.isTextual() && !errorCode.asText().isBlank()) {
                normalized.set("error", error(errorCode.asText(), copy.path("errorMessage").asText(""),
                        normalized.path("finishedAt").asText(null)));
            }
        }
        if (normalized.path("error").isNull() && copy.hasNonNull("errorCode")) {
            normalized.set("error", error(copy.path("errorCode").asText(), copy.path("errorMessage").asText(""),
                    normalized.path("finishedAt").asText(null)));
        }
    }

    private ObjectNode reuse(JsonNode raw, String key, String jobType, String instId, String bar, boolean recovered) {
        validateRaw(raw);
        if (!key.equals(raw.path("idempotencyKey").asText())) throw badGateway("研究服务返回的幂等键不一致。");
        String actualType = canonicalJobType(jobTypeOf(raw));
        String actualInst = instIdOf(raw);
        String actualBar = barOf(raw);
        if (!jobType.equals(actualType) || !instId.equals(actualInst) || !bar.equals(actualBar)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该幂等键已用于另一项研究任务。");
        }
        JsonNode actualParameters = raw.path("parameters");
        if (!actualParameters.isObject() || !actualParameters.equals(fixedParameters(instId, bar))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该幂等键已用于另一组研究任务参数。");
        }
        ObjectNode result = normalizeJob(raw);
        result.put("reused", true);
        if (recovered) result.put("recovered", true);
        return result;
    }

    private ObjectNode normalizeJob(JsonNode raw) {
        validateRaw(raw);
        String rawStatus = raw.path("status").asText().toUpperCase(Locale.ROOT);
        boolean cancelRequested = cancelRequested(raw);
        ObjectNode result = mapper.createObjectNode();
        result.put("jobId", raw.path("jobId").asText());
        result.put("jobType", canonicalJobType(jobTypeOf(raw)));
        result.put("taskType", raw.path("taskType").asText(canonicalJobType(jobTypeOf(raw))));
        String instId = instIdOf(raw);
        String bar = barOf(raw);
        result.put("instId", instId).put("bar", bar).put("market", instId).put("timeframe", bar)
                .put("marketCode", ResearchMarkets.code(instId));
        result.put("status", mapStatus(rawStatus, cancelRequested));
        result.put("progress", Math.max(0, Math.min(100, raw.path("progress").asInt(0))));
        result.put("attempt", raw.path("attempt").isNumber() ? raw.path("attempt").asInt() : raw.path("attemptNo").asInt(0));
        result.put("maxAttempts", raw.path("maxAttempts").asInt(3));
        result.put("idempotencyKey", raw.path("idempotencyKey").asText(""));
        result.put("inputDigest", digestWithPrefix(raw.path("inputDigest").asText("")));
        result.put("algorithmVersion", raw.path("algorithmVersion").asText(""));
        result.put("createdAt", raw.path("createdAt").asText(""));
        putNullableText(result, "startedAt", textOrNull(raw.path("startedAt")));
        putNullableText(result, "finishedAt", textOrNull(raw.path("finishedAt")));
        result.put("cancelRequested", cancelRequested);
        putNullableText(result, "triggerKind", textOrNull(raw.path("triggerKind")));
        if (raw.path("schedule").isObject()) result.set("schedule", raw.path("schedule").deepCopy());
        else result.putNull("schedule");
        if (raw.path("parameters").isObject()) result.set("parameters", raw.path("parameters").deepCopy());
        else result.putNull("parameters");
        String closeAt = raw.path("schedule").path("closeAt").asText("");
        putNullableText(result, "closeAt", closeAt.isBlank() ? null : closeAt);
        if (raw.path("dataRange").isObject()) result.set("dataRange", raw.path("dataRange").deepCopy());
        else result.putNull("dataRange");
        JsonNode resultValue = raw.has("result") && !raw.path("result").isNull()
                ? raw.path("result").deepCopy() : mapper.nullNode();
        result.set("result", resultValue);
        JsonNode existingError = normalizeError(raw.path("error"), null);
        if (existingError != null) result.set("error", existingError);
        else if (raw.hasNonNull("lastErrorCode") && !raw.path("lastErrorCode").asText().isBlank()) {
            result.set("error", error(raw.path("lastErrorCode").asText(), raw.path("lastErrorMessage").asText(""),
                    textOrNull(raw.path("finishedAt"))));
        } else result.putNull("error");
        result.put("terminal", TERMINAL.contains(mapStatus(rawStatus, cancelRequested)));
        return result;
    }

    private JsonNode normalizeError(JsonNode value, String fallbackAt) {
        if (value == null || !value.isObject()) return null;
        String code = value.path("code").asText("");
        String message = value.path("message").asText("");
        if (code.isBlank() || message.isBlank()) return null;
        return error(code, message, textOrNull(value.path("at")) == null ? fallbackAt : value.path("at").asText());
    }

    private ObjectNode error(String code, String message, String at) {
        ObjectNode error = mapper.createObjectNode();
        error.put("code", code.isBlank() ? "RESEARCH_FAILED" : code);
        error.put("message", message.isBlank() ? "研究任务失败。" : message);
        if (at == null || at.isBlank()) error.putNull("at"); else error.put("at", at);
        return error;
    }

    private void requireMarketEnabled(String market) {
        if (!settings.isEnabled(market)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该市场的市场状态任务已停用，请先启用。");
        }
    }

    private ObjectNode freeze(String instId, String bar, Instant closedAt) {
        try {
            return quantResearch.frozenInput(instId, bar, closedAt);
        } catch (ResponseStatusException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            log.warn("研究输入冻结失败 market={}：{}", instId, exception.getMessage());
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "研究输入暂时不可用，请稍后重试。");
        }
    }

    private ObjectNode freeze(String instId, String bar) {
        try {
            return quantResearch.frozenInput(instId, bar);
        } catch (ResponseStatusException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            log.warn("研究输入冻结失败 market={}：{}", instId, exception.getMessage());
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "研究输入暂时不可用，请稍后重试。");
        }
    }

    private ObjectNode researchInput(JsonNode frozen) {
        if (frozen == null || !frozen.isObject()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "研究输入不完整。");
        }
        ObjectNode input = mapper.createObjectNode();
        for (String field : INPUT_FIELDS) {
            JsonNode value = frozen.get(field);
            if (value == null) {
                if ("pairedInstId".equals(field) || "orderFlow".equals(field) || "funding".equals(field)) {
                    input.putNull(field);
                    continue;
                }
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "研究输入缺少 " + field + "。");
            }
            input.set(field, value.deepCopy());
        }
        if (!input.path("candles").isArray() || input.path("candles").size() != CANDLE_COUNT) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "市场状态研究需要 300 根已收盘 K 线。");
        }
        return input;
    }

    private ObjectNode dataRange(JsonNode frozen) {
        if (frozen.path("dataRange").isObject()) return (ObjectNode) frozen.path("dataRange").deepCopy();
        JsonNode candles = frozen.path("candles");
        if (!candles.isArray() || candles.isEmpty()) return null;
        ObjectNode range = mapper.createObjectNode();
        range.put("start", candles.get(0).path("datetime").asText(""));
        range.put("end", candles.get(candles.size() - 1).path("datetime").asText(""));
        return range;
    }

    private ObjectNode fixedParameters(String instId, String bar) {
        return mapper.createObjectNode().put("market", instId).put("timeframe", bar).put("candleCount", CANDLE_COUNT);
    }

    private static void validateRaw(JsonNode raw) {
        if (raw == null || !raw.isObject()) throw badGateway("研究服务返回了无效任务。");
        if (!JOB_ID.matcher(raw.path("jobId").asText("")).matches()) throw badGateway("研究服务返回的任务编号无效。");
        if (principalOf(raw).isBlank()) throw badGateway("研究服务未返回任务主体。");
        if (raw.path("idempotencyKey").asText("").isBlank()) throw badGateway("研究服务未返回幂等键。");
        if (raw.path("inputDigest").asText("").isBlank()) throw badGateway("研究服务未返回输入摘要。");
        String status = raw.path("status").asText("").toUpperCase(Locale.ROOT);
        if (!RAW_STATUSES.contains(status)) throw badGateway("研究服务返回了未知任务状态。");
        String createdAt = raw.path("createdAt").asText("");
        if (parseInstantOrNull(createdAt) == null) throw badGateway("研究服务返回的创建时间无效。");
        if (raw.has("progress") && (!raw.path("progress").isNumber() || raw.path("progress").asInt() < 0
                || raw.path("progress").asInt() > 100)) {
            throw badGateway("研究服务返回了无效进度。");
        }
    }

    private static String principalOf(JsonNode raw) {
        String principal = raw.path("principal").asText("");
        if (!principal.isBlank()) return principal;
        return raw.path("subject").asText("");
    }

    private static String jobTypeOf(JsonNode raw) {
        String value = raw.path("jobType").asText("");
        if (value.isBlank()) value = raw.path("taskType").asText("");
        return value;
    }

    private static String canonicalJobType(String value) {
        String upper = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
        if ("BTC_4H_MARKET_STATE".equals(upper) || LEGACY_JOB_TYPE.equals(upper) || JOB_TYPE.equals(upper)) return JOB_TYPE;
        return upper;
    }

    private static boolean isMarketState(JsonNode raw) {
        return JOB_TYPE.equals(canonicalJobType(jobTypeOf(raw)));
    }

    private static boolean isScheduled(JsonNode raw) {
        return "SCHEDULE".equalsIgnoreCase(raw.path("triggerKind").asText(""))
                || raw.path("schedule").isObject();
    }

    private static String instIdOf(JsonNode raw) {
        String value = raw.path("instId").asText("");
        if (value.isBlank()) value = raw.path("parameters").path("market").asText("");
        if (value.isBlank()) value = raw.path("schedule").path("market").asText("");
        String normalized = ResearchMarkets.normalize(value);
        if (normalized.isBlank() && canonicalJobType(jobTypeOf(raw)).equals(JOB_TYPE)) return ResearchMarkets.BTC;
        return normalized;
    }

    private static String barOf(JsonNode raw) {
        String value = raw.path("bar").asText("");
        if (value.isBlank()) value = raw.path("parameters").path("timeframe").asText("");
        if (value.isBlank()) value = raw.path("schedule").path("timeframe").asText("");
        return value.isBlank() ? BAR : value;
    }

    private static boolean cancelRequested(JsonNode raw) {
        if (raw.path("cancelRequested").isBoolean()) return raw.path("cancelRequested").asBoolean();
        return raw.hasNonNull("cancelRequestedAt");
    }

    private static boolean requireOwnership(ResearchPrincipal actor, JsonNode raw) {
        if (!actor.username().equals(principalOf(raw))) throw forbidden();
        return true;
    }

    private static boolean requireReadable(ResearchPrincipal actor, JsonNode raw) {
        if (actor.username().equals(principalOf(raw))) return true;
        return isScheduled(raw) && isMarketState(raw);
    }

    private static ResponseStatusException forbidden() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问该研究任务。");
    }

    private static String mapStatus(String rawStatus, boolean cancelRequested) {
        String normalized = rawStatus == null ? "" : rawStatus.trim().toUpperCase(Locale.ROOT);
        if ("RETRY_WAIT".equals(normalized)) normalized = "RETRYING";
        if ("CANCELED".equals(normalized)) normalized = "CANCELLED";
        if (cancelRequested && !TERMINAL.contains(normalized)) return "CANCEL_REQUESTED";
        return normalized;
    }

    private static String eventStatus(String type, String current) {
        String value = type == null ? "" : type.toLowerCase(Locale.ROOT);
        return switch (value) {
            case "job_queued" -> "QUEUED";
            case "attempt_started" -> "RUNNING";
            case "cancel_requested" -> "CANCEL_REQUESTED";
            case "lease_expired" -> "RETRYING";
            case "succeeded" -> "SUCCEEDED";
            case "failed" -> "FAILED";
            case "cancelled" -> "CANCELLED";
            default -> current;
        };
    }

    private static boolean isTerminal(String status) { return TERMINAL.contains(status); }

    private static void validateJobId(String jobId) {
        if (jobId == null || !JOB_ID.matcher(jobId).matches()) throw badRequest("研究任务编号无效。");
    }

    private static ObjectNode requireObject(JsonNode body) {
        if (body == null || !body.isObject()) throw badRequest("研究任务请求体必须是 JSON 对象。");
        return (ObjectNode) body;
    }

    private static void requireOnlyFields(ObjectNode body, Set<String> allowed, String label) {
        Set<String> unknown = new LinkedHashSet<>();
        Iterator<String> fields = body.fieldNames();
        while (fields.hasNext()) {
            String field = fields.next();
            if (!allowed.contains(field)) unknown.add(field);
        }
        if (!unknown.isEmpty()) throw badRequest(label + "包含不支持的字段：" + String.join(", ", unknown));
    }

    private static String resolveIdempotencyKey(JsonNode bodyKey, String headerKey) {
        String body = bodyKey == null || bodyKey.isNull() ? null : bodyKey.asText("");
        String header = headerKey == null ? null : headerKey.trim();
        if (body != null && !body.isBlank()) body = body.trim();
        if (body != null && !body.isBlank() && header != null && !header.isBlank() && !body.equals(header)) {
            throw badRequest("请求头与请求体中的幂等键不一致。");
        }
        String key = body == null || body.isBlank() ? header : body;
        if (key == null || key.isBlank()) throw badRequest("研究任务提交必须提供幂等键。");
        if (!IDEMPOTENCY_KEY.matcher(key).matches()) throw badRequest("幂等键格式无效。");
        return key;
    }

    private static String optionalText(ObjectNode body, String field, String fallback) {
        JsonNode value = body.path(field);
        if (value.isMissingNode() || value.isNull()) return fallback;
        if (!value.isTextual()) throw badRequest(field + " 必须是字符串。");
        String text = value.asText("").trim();
        if (text.isEmpty() || text.length() > 64) throw badRequest(field + " 无效。");
        return text;
    }

    private ObjectNode parameters(JsonNode value) {
        ObjectNode result = mapper.createObjectNode();
        if (value.isMissingNode() || value.isNull()) return result;
        if (!value.isObject()) throw badRequest("parameters 必须是 JSON 对象。");
        if (value.size() > 20) throw badRequest("parameters 最多允许 20 个字段。");
        Iterator<String> names = value.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            if (!PARAMETER_NAME.matcher(name).matches()) throw badRequest("parameters 字段名无效。");
            JsonNode entry = value.get(name);
            if (entry.isTextual()) {
                if (entry.asText("").length() > 200) throw badRequest("parameters 文本值过长。");
                result.put(name, entry.asText(""));
            } else if (entry.isNumber() || entry.isBoolean() || entry.isNull()) {
                result.set(name, entry.deepCopy());
            } else {
                throw badRequest("parameters 只允许标量值。");
            }
        }
        return result;
    }

    private static String sanitizeReason(String reason) {
        if (reason == null || reason.isBlank()) return "web-user";
        String value = reason.replaceAll("[\\r\\n\\t]+", " ").trim();
        return value.length() > 200 ? value.substring(0, 200) : value;
    }

    private static String instantFilter(String value, String field) {
        String text = blankToNull(value);
        if (text == null) return null;
        Instant parsed = parseInstantOrNull(text);
        if (parsed == null) throw badRequest(field + " 必须是带时区的 ISO-8601 时间。");
        return parsed.toString();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String digestWithPrefix(String value) {
        if (value == null || value.isBlank()) return value == null ? "" : value;
        return value.startsWith("sha256:") ? value : "sha256:" + value;
    }

    private static void putNullableText(ObjectNode target, String field, String value) {
        if (value == null || value.isBlank()) target.putNull(field); else target.put(field, value);
    }

    private static void numberOrNull(ObjectNode target, String field, JsonNode value) {
        if (value.isNumber() && Double.isFinite(value.asDouble()) && value.asDouble() >= 0) target.put(field, value.asDouble());
        else target.putNull(field);
    }

    private static void putNullableBoolean(ObjectNode target, String field, JsonNode value) {
        if (value != null && value.isBoolean()) target.put(field, value.asBoolean());
        else target.putNull(field);
    }

    private static String textOrNull(JsonNode node) {
        return node != null && node.isTextual() && !node.asText().isBlank() ? node.asText() : null;
    }

    private static Instant parseInstant(String value) {
        Instant parsed = parseInstantOrNull(value);
        if (parsed == null) throw badRequest("时间格式无效。");
        return parsed;
    }

    private static Instant parseInstantOrNull(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException ignored) {
            try {
                return OffsetDateTime.parse(value).toInstant();
            } catch (DateTimeParseException invalid) {
                return null;
            }
        }
    }

    private static String safeMessage(RuntimeException exception) {
        String message = exception instanceof ResponseStatusException status && status.getReason() != null
                ? status.getReason() : exception.getMessage();
        if (message == null || message.isBlank()) message = exception.getClass().getSimpleName();
        message = message.replaceAll("[\\r\\n\\t]+", " ").trim();
        return message.length() > 300 ? message.substring(0, 300) : message;
    }

    private static String statusCode(ResponseStatusException exception) {
        int status = exception.getStatusCode().value();
        if (status == 403) return "FORBIDDEN";
        if (status == 404) return "NOT_FOUND";
        if (status >= 500) return "UNAVAILABLE";
        return "INVALID";
    }

    private void requireEnabled() {
        if (!properties.isJobsEnabled()) throw unavailable("研究任务入口未启用。");
        if (!properties.configured()) throw unavailable("研究任务服务地址未配置。");
    }

    private static ResponseStatusException badRequest(String detail) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail); }
    private static ResponseStatusException badGateway(String detail) { return new ResponseStatusException(HttpStatus.BAD_GATEWAY, detail); }
    private static ResponseStatusException unavailable(String detail) { return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, detail); }

    public record ScheduledTrigger(String instId, Instant closedAt, String action, String error, JsonNode job) { }
}
