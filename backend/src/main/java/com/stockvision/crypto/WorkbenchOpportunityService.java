package com.stockvision.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.crypto.WorkbenchStructureCalculator.Analysis;
import com.stockvision.crypto.WorkbenchStructureCalculator.Calculation;
import com.stockvision.crypto.WorkbenchStructureCalculator.Plan;
import com.stockvision.crypto.WorkbenchStructureCalculator.Zone;
import jakarta.annotation.PostConstruct;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class WorkbenchOpportunityService {
    static final String TIMEFRAME = "4H";
    static final List<String> INSTRUMENTS = List.of(
            "BTC-USDT-SWAP", "XAU-USDT-SWAP", "QQQ-USDT-SWAP", "SPY-USDT-SWAP");
    private static final Logger LOGGER = LoggerFactory.getLogger(WorkbenchOpportunityService.class);
    private static final long FOUR_HOURS = WorkbenchStructureCalculator.FOUR_HOURS;
    private static final Set<String> STATUSES = Set.of(
            "OPPORTUNITY", "NO_SIGNAL", "REJECTED", "UNAVAILABLE");
    private static final Set<String> DIRECTIONS = Set.of("LONG", "SHORT", "NONE");
    private static final Set<String> PLAN_DIRECTIONS = Set.of("LONG", "SHORT");
    private static final Pattern DIGEST = Pattern.compile("[0-9a-fA-F]{64}");
    private static final String ISOLATED_REASON_PREFIX = "服务器观察记录不符合契约";

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final CandleOutlookService outlooks;
    private final CryptoInstrumentAvailabilityService availability;
    private final Clock clock;
    private final long scanGraceMillis;
    private final long retryMillis;

    @Autowired
    public WorkbenchOpportunityService(JdbcTemplate jdbc, ObjectMapper mapper,
            CandleOutlookService outlooks, CryptoInstrumentAvailabilityService availability,
            @Value("${coinscope.workbench-opportunities.grace-ms:60000}") long scanGraceMillis,
            @Value("${coinscope.workbench-opportunities.retry-ms:120000}") long retryMillis) {
        this(jdbc, mapper, outlooks, availability, Clock.systemUTC(), scanGraceMillis, retryMillis);
    }

    WorkbenchOpportunityService(JdbcTemplate jdbc, ObjectMapper mapper, CandleOutlookService outlooks,
            CryptoInstrumentAvailabilityService availability, Clock clock,
            long scanGraceMillis, long retryMillis) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.outlooks = outlooks;
        this.availability = availability;
        this.clock = clock;
        this.scanGraceMillis = scanGraceMillis;
        this.retryMillis = retryMillis;
    }

    @PostConstruct
    void setup() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS market_structure_observation (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  inst_id VARCHAR(32) NOT NULL,
                  timeframe VARCHAR(8) NOT NULL,
                  data_cutoff_at TIMESTAMP(6) NOT NULL,
                  observed_at TIMESTAMP(6) NOT NULL,
                  valid_until TIMESTAMP(6) NOT NULL,
                  algorithm_version VARCHAR(32) NOT NULL,
                  source VARCHAR(32),
                  input_digest VARCHAR(64),
                  status VARCHAR(16) NOT NULL,
                  preferred_direction VARCHAR(8) NOT NULL,
                  rejection_reason VARCHAR(500),
                  payload LONGTEXT NOT NULL,
                  UNIQUE (inst_id, timeframe, data_cutoff_at, algorithm_version)
                )
                """);
    }

    @Scheduled(initialDelayString = "${coinscope.workbench-opportunities.initial-delay-ms:3000}",
            fixedDelayString = "${coinscope.workbench-opportunities.scan-delay-ms:60000}",
            scheduler = "workbenchOpportunityScheduler")
    void scheduledScan() {
        try {
            ensureBoundary(currentBoundary(clock.instant(), scanGraceMillis));
        } catch (RuntimeException failure) {
            LOGGER.warn("Workbench opportunity scan will retry", failure);
        }
    }

    public synchronized void scanCurrent() {
        ensureBoundary(currentBoundary(clock.instant(), scanGraceMillis));
    }

    synchronized void ensureBoundary(Instant closedAt) {
        if (closedAt == null || Math.floorMod(closedAt.toEpochMilli(), FOUR_HOURS) != 0
                || closedAt.isAfter(clock.instant())) {
            throw new IllegalArgumentException("Opportunity boundary must be an aligned, elapsed 4H close");
        }
        List<String> pending = new ArrayList<>();
        for (String instId : INSTRUMENTS) {
            Stored existing = existing(instId, closedAt);
            if (existing != null && !"UNAVAILABLE".equals(existing.status())) continue;
            if (existing != null && clock.instant().isBefore(existing.observedAt().plusMillis(retryMillis))) continue;
            pending.add(instId);
        }
        if (pending.isEmpty()) return;
        Map<String, String> states;
        try {
            states = availability.getAvailability(String.join(",", INSTRUMENTS));
        } catch (RuntimeException failure) {
            states = Map.of();
        }
        for (String instId : pending) {
            observe(instId, closedAt, states.get(instId));
        }
    }

    private void observe(String instId, Instant closedAt, String availabilityState) {
        Instant observedAt = clock.instant();
        Instant validUntil = closedAt.plusMillis(FOUR_HOURS);
        if (!"available".equals(availabilityState)) {
            boolean retry = availabilityState == null || "unavailable".equals(availabilityState);
            String reason = retry ? "合约可用性暂不可核验，等待重试。"
                    : "合约当前状态为 " + availabilityState + "，停止生成观察计划。";
            save(rejected(instId, closedAt, observedAt, validUntil, WorkbenchStructureCalculator.VERSION,
                    null, null, retry ? "UNAVAILABLE" : "REJECTED", reason));
            return;
        }
        CandleOutlook outlook;
        try {
            outlook = outlooks.getOutlook(instId, TIMEFRAME, closedAt.toString());
        } catch (RuntimeException failure) {
            save(rejected(instId, closedAt, observedAt, validUntil, WorkbenchStructureCalculator.VERSION,
                    null, null, "UNAVAILABLE", "已收盘 4H 行情暂不可用，等待重试。"));
            return;
        }
        if (!instId.equals(outlook.instId()) || !TIMEFRAME.equals(outlook.timeframe())
                || !closedAt.toString().equals(outlook.asOf())) {
            save(rejected(instId, closedAt, observedAt, validUntil, WorkbenchStructureCalculator.VERSION,
                    outlook.source(), null, "UNAVAILABLE", "行情响应与请求的合约、周期或截止时间不一致。"));
            return;
        }
        Calculation calculation = WorkbenchStructureCalculator.calculate(instId, outlook.candles(), closedAt);
        if (calculation.analysis() == null) {
            save(rejected(instId, closedAt, observedAt, validUntil, WorkbenchStructureCalculator.VERSION,
                    outlook.source(), null, calculation.retryable() ? "UNAVAILABLE" : "REJECTED",
                    calculation.rejectionReason()));
            return;
        }
        Analysis analysis = calculation.analysis();
        boolean confirmed = analysis.plans().stream().anyMatch(Plan::confirmed);
        String status = confirmed ? "OPPORTUNITY" : "NO_SIGNAL";
        String direction = !confirmed ? "NONE" : analysis.zoneSide() == 1 ? "LONG"
                : analysis.zoneSide() == -1 ? "SHORT" : "NONE";
        String reason = confirmed ? null : analysis.zoneSide() == 0
                ? "收盘价未确认支撑反弹或阻力回落条件。"
                : "收盘价已越过对侧目标，不追价，等待下一根已收盘 4H K 线。";
        ObjectNode payload = basePayload(instId, closedAt, observedAt, validUntil,
                outlook.source(), analysis.inputDigest(), status, direction, reason);
        payload.put("signalOpenAt", analysis.signalOpenAt().toString())
                .put("atr", analysis.atr()).put("baseSide", analysis.baseSide()).put("zoneSide", analysis.zoneSide());
        ObjectNode base = payload.putObject("base");
        base.set("support", zoneNode(analysis.baseSupport()));
        base.set("resistance", zoneNode(analysis.baseResistance()));
        ObjectNode zones = payload.putObject("zones");
        zones.set("support", zoneNode(analysis.support()));
        zones.set("resistance", zoneNode(analysis.resistance()));
        ArrayNode plans = payload.putArray("plans");
        for (Plan plan : analysis.plans()) {
            plans.addObject().put("direction", plan.direction()).put("trigger", plan.trigger())
                    .put("invalid", plan.invalid()).put("target", plan.target()).put("confirmed", plan.confirmed())
                    .put("triggerCondition", plan.triggerCondition())
                    .put("invalidationCondition", plan.invalidationCondition());
        }
        save(new Observation(instId, closedAt, observedAt, validUntil, WorkbenchStructureCalculator.VERSION,
                outlook.source(), analysis.inputDigest(), status, direction, reason, payload.toString()));
    }

    private Observation rejected(String instId, Instant closedAt, Instant observedAt, Instant validUntil,
            String version, String source, String digest, String status, String reason) {
        ObjectNode payload = basePayload(instId, closedAt, observedAt, validUntil, source, digest,
                status, "NONE", reason);
        payload.putNull("signalOpenAt").putNull("atr").put("baseSide", 0).put("zoneSide", 0);
        ObjectNode base = payload.putObject("base");
        base.putNull("support");
        base.putNull("resistance");
        ObjectNode zones = payload.putObject("zones");
        zones.putNull("support");
        zones.putNull("resistance");
        payload.putArray("plans");
        return new Observation(instId, closedAt, observedAt, validUntil, version, source, digest,
                status, "NONE", reason, payload.toString());
    }

    private ObjectNode basePayload(String instId, Instant closedAt, Instant observedAt, Instant validUntil,
            String source, String digest, String status, String direction, String reason) {
        ObjectNode payload = mapper.createObjectNode().put("instId", instId).put("timeframe", TIMEFRAME)
                .put("dataCutoffAt", closedAt.toString()).put("observedAt", observedAt.toString())
                .put("validUntil", validUntil.toString()).put("source", source)
                .put("algorithmVersion", WorkbenchStructureCalculator.VERSION).put("inputDigest", digest)
                .put("status", status).put("preferredDirection", direction);
        if (reason == null) payload.putNull("rejectionReason");
        else payload.put("rejectionReason", reason);
        return payload;
    }

    private ObjectNode zoneNode(Zone zone) {
        if (zone == null) return null;
        return mapper.createObjectNode().put("center", clean(zone.center())).put("lower", clean(zone.lower()))
                .put("upper", clean(zone.upper())).put("count", zone.count());
    }

    private static double clean(double value) {
        return Double.parseDouble(java.math.BigDecimal.valueOf(value).stripTrailingZeros().toPlainString());
    }

    private Stored existing(String instId, Instant closedAt) {
        return jdbc.query("""
                SELECT id, status, observed_at FROM market_structure_observation
                WHERE inst_id=? AND timeframe=? AND data_cutoff_at=? AND algorithm_version=?
                """, result -> result.next() ? new Stored(result.getLong("id"), result.getString("status"),
                result.getTimestamp("observed_at").toInstant()) : null,
                instId, TIMEFRAME, Timestamp.from(closedAt), WorkbenchStructureCalculator.VERSION);
    }

    private void save(Observation observation) {
        requireValidObservation(observation);
        Stored existing = existing(observation.instId(), observation.dataCutoffAt());
        if (existing == null) {
            try {
                jdbc.update("""
                        INSERT INTO market_structure_observation
                        (inst_id,timeframe,data_cutoff_at,observed_at,valid_until,algorithm_version,source,input_digest,
                         status,preferred_direction,rejection_reason,payload)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                        """, observation.instId(), observation.timeframe(), Timestamp.from(observation.dataCutoffAt()),
                        Timestamp.from(observation.observedAt()), Timestamp.from(observation.validUntil()),
                        observation.algorithmVersion(), observation.source(), observation.inputDigest(),
                        observation.status(), observation.preferredDirection(), observation.rejectionReason(),
                        observation.payload());
                return;
            } catch (DuplicateKeyException race) {
                existing = existing(observation.instId(), observation.dataCutoffAt());
            }
        }
        if (existing != null && "UNAVAILABLE".equals(existing.status())) {
            jdbc.update("""
                    UPDATE market_structure_observation
                    SET observed_at=?,valid_until=?,source=?,input_digest=?,status=?,preferred_direction=?,
                        rejection_reason=?,payload=?
                    WHERE id=? AND status='UNAVAILABLE'
                    """, Timestamp.from(observation.observedAt()), Timestamp.from(observation.validUntil()),
                    observation.source(), observation.inputDigest(), observation.status(),
                    observation.preferredDirection(), observation.rejectionReason(), observation.payload(),
                    existing.id());
        }
    }

    public ObjectNode latest(String rawInstIds, String rawBar, int limit) {
        String bar = rawBar == null || rawBar.isBlank() ? TIMEFRAME : rawBar.trim().toUpperCase(Locale.ROOT);
        if (!TIMEFRAME.equals(bar)) throw badRequest("机会查询目前仅支持 4H。");
        if (limit < 1 || limit > 100) throw badRequest("查询数量应为 1 至 100。");
        List<String> ids = instruments(rawInstIds);
        String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        List<Object> arguments = new ArrayList<>(ids);
        arguments.add(TIMEFRAME);
        arguments.add(limit);
        ArrayNode items = mapper.createArrayNode();
        List<StoredRecord> rows = jdbc.query("SELECT id,inst_id,timeframe,data_cutoff_at,observed_at,valid_until,"
                        + "algorithm_version,source,input_digest,status,preferred_direction,rejection_reason,payload "
                        + "FROM market_structure_observation WHERE inst_id IN (" + placeholders
                        + ") AND timeframe=? ORDER BY data_cutoff_at DESC,inst_id LIMIT ?",
                (result, row) -> new StoredRecord(result.getLong("id"), result.getString("inst_id"),
                        result.getString("timeframe"), timestamp(result, "data_cutoff_at"),
                        timestamp(result, "observed_at"), timestamp(result, "valid_until"),
                        result.getString("algorithm_version"), result.getString("source"),
                        result.getString("input_digest"), result.getString("status"),
                        result.getString("preferred_direction"),
                        result.getString("rejection_reason"), result.getString("payload")),
                arguments.toArray());
        for (StoredRecord row : rows) {
            ObjectNode item = storedItem(row);
            if (item != null) items.add(item);
        }
        ObjectNode response = mapper.createObjectNode().put("role", "OBSERVATION_ONLY")
                .put("timeframe", TIMEFRAME).put("algorithmVersion", WorkbenchStructureCalculator.VERSION);
        response.set("items", items);
        return response;
    }

    private ObjectNode storedItem(StoredRecord row) {
        if (!validStoredMetadata(row)) return isolated(row, "持久化元数据无效");
        JsonNode parsed;
        try {
            parsed = mapper.readTree(row.payload());
        } catch (java.io.IOException | RuntimeException failure) {
            return isolated(row, "payload 无法解析");
        }
        if (!(parsed instanceof ObjectNode item)) return isolated(row, "payload 不是对象");
        String invalid = invalidReason(parsed, row.instId(), row.dataCutoffAt());
        if (invalid == null && !rowMatches(item, row)) invalid = "payload 与持久化元数据不一致";
        if (invalid != null) return isolated(row, invalid);
        return item.put("id", row.id());
    }

    private ObjectNode isolated(StoredRecord row, String detail) {
        if (!validStoredMetadata(row)) {
            LOGGER.warn("Skipping invalid workbench observation id={} inst={} reason={}",
                    row.id(), row.instId(), detail);
            return null;
        }
        LOGGER.warn("Isolating invalid workbench observation id={} inst={} reason={}",
                row.id(), row.instId(), detail);
        ObjectNode payload = mapper.createObjectNode()
                .put("id", row.id()).put("instId", row.instId()).put("timeframe", TIMEFRAME)
                .put("dataCutoffAt", row.dataCutoffAt().toString())
                .put("observedAt", row.observedAt().toString())
                .put("validUntil", row.validUntil().toString())
                .put("source", row.source())
                .put("algorithmVersion", WorkbenchStructureCalculator.VERSION)
                .putNull("inputDigest").put("status", "UNAVAILABLE").put("preferredDirection", "NONE")
                .put("rejectionReason", ISOLATED_REASON_PREFIX + "（" + detail
                        + "），已隔离此合约；其他市场不受影响。");
        payload.putNull("signalOpenAt").putNull("atr").put("baseSide", 0).put("zoneSide", 0);
        ObjectNode base = payload.putObject("base");
        base.putNull("support");
        base.putNull("resistance");
        ObjectNode zones = payload.putObject("zones");
        zones.putNull("support");
        zones.putNull("resistance");
        payload.putArray("plans");
        return payload;
    }

    private void requireValidObservation(Observation observation) {
        JsonNode payload;
        try {
            payload = mapper.readTree(observation.payload());
        } catch (java.io.IOException | RuntimeException failure) {
            throw new IllegalStateException("Refusing to persist unreadable workbench observation", failure);
        }
        String invalid = invalidReason(payload, observation.instId(), observation.dataCutoffAt());
        if (invalid == null && !observationMatches(payload, observation)) {
            invalid = "payload 与待持久化元数据不一致";
        }
        if (invalid != null) {
            throw new IllegalStateException("Refusing to persist invalid workbench observation: " + invalid);
        }
    }

    private static boolean observationMatches(JsonNode payload, Observation observation) {
        return observation.timeframe().equals(text(payload, "timeframe"))
                && observation.algorithmVersion().equals(text(payload, "algorithmVersion"))
                && observation.status().equals(text(payload, "status"))
                && observation.preferredDirection().equals(text(payload, "preferredDirection"))
                && observation.observedAt().equals(instant(payload.get("observedAt")))
                && observation.validUntil().equals(instant(payload.get("validUntil")))
                && matchesNullableText(payload, "source", observation.source())
                && matchesNullableText(payload, "inputDigest", observation.inputDigest())
                && matchesNullableText(payload, "rejectionReason", observation.rejectionReason());
    }

    private static boolean rowMatches(ObjectNode payload, StoredRecord row) {
        return observationMatches(payload, new Observation(row.instId(), row.timeframe(),
                row.dataCutoffAt(), row.observedAt(), row.validUntil(), row.algorithmVersion(),
                row.source(), row.inputDigest(), row.status(), row.preferredDirection(),
                row.rejectionReason(), row.payload()));
    }

    private String invalidReason(JsonNode node, String expectedInstId, Instant expectedCutoff) {
        if (!(node instanceof ObjectNode item)) return "payload 不是对象";
        String instId = text(item, "instId");
        if (instId == null || !INSTRUMENTS.contains(instId)
                || (expectedInstId != null && !expectedInstId.equals(instId))) {
            return "合约标识无效";
        }
        if (!TIMEFRAME.equals(text(item, "timeframe"))) return "周期不是 4H";
        if (!WorkbenchStructureCalculator.VERSION.equals(text(item, "algorithmVersion"))) {
            return "算法版本无效";
        }
        Instant cutoff = instant(item.get("dataCutoffAt"));
        Instant observed = instant(item.get("observedAt"));
        Instant validUntil = instant(item.get("validUntil"));
        if (cutoff == null || observed == null || validUntil == null) return "观察时间或有效期限缺失";
        if (Math.floorMod(cutoff.toEpochMilli(), FOUR_HOURS) != 0) return "数据截止时间未对齐 4H";
        if (expectedCutoff != null && !expectedCutoff.equals(cutoff)) return "数据截止时间与持久化元数据不一致";
        if (!validUntil.equals(cutoff.plusMillis(FOUR_HOURS))) return "有效期限不是下一个 4H 收盘时点";
        if (observed.isBefore(cutoff) || !observed.isBefore(validUntil)) return "服务器观察时间不在有效窗口内";

        String status = text(item, "status");
        String direction = text(item, "preferredDirection");
        if (status == null || !STATUSES.contains(status)) return "观察状态无效";
        if (direction == null || !DIRECTIONS.contains(direction)) return "偏好方向无效";

        JsonNode digestNode = item.get("inputDigest");
        boolean digestRequired = "OPPORTUNITY".equals(status) || "NO_SIGNAL".equals(status);
        if (digestRequired && (digestNode == null || digestNode.isNull())) return "观察摘要缺失";
        if (digestNode != null && !digestNode.isNull()) {
            String digest = text(item, "inputDigest");
            if (digest == null || !DIGEST.matcher(digest).matches()) return "观察摘要格式无效";
        }

        JsonNode plansNode = item.get("plans");
        if (!(plansNode instanceof ArrayNode plans)) return "计划列表缺失";
        Set<String> seenDirections = new LinkedHashSet<>();
        List<String> confirmedDirections = new ArrayList<>();
        for (JsonNode nodePlan : plans) {
            if (!(nodePlan instanceof ObjectNode plan)) return "计划项不是对象";
            String planDirection = text(plan, "direction");
            if (planDirection == null || !PLAN_DIRECTIONS.contains(planDirection)) return "计划方向无效";
            if (!seenDirections.add(planDirection)) return "计划方向重复";
            if (!positiveNumber(plan.get("trigger")) || !positiveNumber(plan.get("invalid"))
                    || !positiveNumber(plan.get("target"))) return "计划价格缺失或无效";
            double trigger = plan.get("trigger").doubleValue();
            double invalid = plan.get("invalid").doubleValue();
            double target = plan.get("target").doubleValue();
            if ("LONG".equals(planDirection) && !(invalid < trigger && trigger < target)) {
                return "做多计划价格顺序无效";
            }
            if ("SHORT".equals(planDirection) && !(target < trigger && trigger < invalid)) {
                return "做空计划价格顺序无效";
            }
            JsonNode confirmed = plan.get("confirmed");
            if (confirmed == null || !confirmed.isBoolean()) return "计划确认状态无效";
            if (!textPresent(plan.get("triggerCondition"))
                    || !textPresent(plan.get("invalidationCondition"))) return "计划条件说明缺失";
            if (confirmed.booleanValue()) confirmedDirections.add(planDirection);
        }

        String reason = text(item, "rejectionReason");
        if ("OPPORTUNITY".equals(status)) {
            if (!PLAN_DIRECTIONS.contains(direction)) return "机会方向不是 LONG 或 SHORT";
            if (confirmedDirections.size() != 1 || !confirmedDirections.contains(direction)) {
                return "机会缺少同向已确认计划";
            }
        } else if ("NO_SIGNAL".equals(status)) {
            if (!"NONE".equals(direction)) return "无信号记录方向必须为 NONE";
            if (plans.isEmpty() || !confirmedDirections.isEmpty()) return "无信号记录仍包含已确认机会";
            if (reason == null) return "无信号原因缺失";
        } else {
            if (!"NONE".equals(direction)) return "拒绝或不可用记录方向必须为 NONE";
            if (!plans.isEmpty()) return "拒绝或不可用记录不应包含计划";
            if (reason == null) return "拒绝或不可用原因缺失";
        }
        return null;
    }

    private static boolean validStoredMetadata(StoredRecord row) {
        if (row == null || row.instId() == null || !INSTRUMENTS.contains(row.instId())
                || !TIMEFRAME.equals(row.timeframe())
                || !WorkbenchStructureCalculator.VERSION.equals(row.algorithmVersion())
                || !STATUSES.contains(row.status()) || !DIRECTIONS.contains(row.preferredDirection())
                || row.dataCutoffAt() == null || row.observedAt() == null || row.validUntil() == null) {
            return false;
        }
        return Math.floorMod(row.dataCutoffAt().toEpochMilli(), FOUR_HOURS) == 0
                && row.validUntil().equals(row.dataCutoffAt().plusMillis(FOUR_HOURS))
                && !row.observedAt().isBefore(row.dataCutoffAt())
                && row.observedAt().isBefore(row.validUntil());
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.textValue().isBlank()) return null;
        return value.textValue();
    }

    private static boolean textPresent(JsonNode value) {
        return value != null && value.isTextual() && !value.textValue().isBlank();
    }

    private static boolean positiveNumber(JsonNode value) {
        return value != null && value.isNumber() && Double.isFinite(value.doubleValue())
                && value.doubleValue() > 0;
    }

    private static boolean matchesNullableText(JsonNode node, String field, String expected) {
        JsonNode value = node.get(field);
        if (expected == null) return value == null || value.isNull();
        return value != null && value.isTextual() && expected.equals(value.textValue());
    }

    private static Instant instant(JsonNode value) {
        if (value == null || !value.isTextual()) return null;
        try {
            return Instant.parse(value.textValue());
        } catch (RuntimeException failure) {
            return null;
        }
    }

    private static Instant timestamp(ResultSet result, String column) throws SQLException {
        Timestamp value = result.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private List<String> instruments(String rawInstIds) {
        if (rawInstIds == null || rawInstIds.isBlank()) return INSTRUMENTS;
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (String value : Arrays.stream(rawInstIds.split(",", -1)).map(String::trim)
                .map(item -> item.toUpperCase(Locale.ROOT)).toList()) {
            if (!INSTRUMENTS.contains(value)) throw badRequest("仅支持 BTC、XAU、QQQ、SPY 的 OKX USDT 永续合约。");
            result.add(value);
        }
        if (result.isEmpty()) throw badRequest("请提供至少一个市场合约。");
        return List.copyOf(result);
    }

    static Instant currentBoundary(Instant now, long graceMillis) {
        long elapsed = now.toEpochMilli() - Math.max(0, graceMillis);
        return Instant.ofEpochMilli(Math.floorDiv(elapsed, FOUR_HOURS) * FOUR_HOURS);
    }

    private static ResponseStatusException badRequest(String detail) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail);
    }

    private record Stored(long id, String status, Instant observedAt) { }

    private record StoredRecord(long id, String instId, String timeframe, Instant dataCutoffAt,
            Instant observedAt, Instant validUntil, String algorithmVersion, String source,
            String inputDigest, String status, String preferredDirection, String rejectionReason,
            String payload) { }

    private record Observation(String instId, String timeframe, Instant dataCutoffAt, Instant observedAt,
            Instant validUntil, String algorithmVersion, String source, String inputDigest, String status,
            String preferredDirection, String rejectionReason, String payload) {
        Observation(String instId, Instant dataCutoffAt, Instant observedAt, Instant validUntil,
                String algorithmVersion, String source, String inputDigest, String status,
                String preferredDirection, String rejectionReason, String payload) {
            this(instId, TIMEFRAME, dataCutoffAt, observedAt, validUntil, algorithmVersion, source,
                    inputDigest, status, preferredDirection, rejectionReason, payload);
        }
    }
}
