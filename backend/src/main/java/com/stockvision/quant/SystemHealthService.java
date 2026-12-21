package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.jin10.Jin10QuoteGateway;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class SystemHealthService {
    private static final Map<String, String> TASK_LABELS = new LinkedHashMap<>();

    static {
        TASK_LABELS.put(TaskHeartbeatRegistry.DEMO_STRATEGY, "模拟盘策略轮询");
        TASK_LABELS.put(TaskHeartbeatRegistry.REAL_STRATEGY, "实盘策略轮询");
    }

    private final JdbcTemplate jdbc;
    private final Jin10QuoteGateway jin10;
    private final QuantHealthClient runner;
    private final TaskHeartbeatRegistry heartbeats;
    private final ObjectMapper mapper;
    private final ApplicationBuildInfo build;
    private final Clock clock;
    private final Duration sampleStaleAfter;
    private final Duration taskStaleAfter;
    private final Duration marketStaleAfter;
    private volatile ObjectNode latest;

    @Autowired
    public SystemHealthService(JdbcTemplate jdbc, Jin10QuoteGateway jin10, QuantHealthClient runner,
            TaskHeartbeatRegistry heartbeats, ObjectMapper mapper, ApplicationBuildInfo build,
            @Value("${coinscope.health.stale-after-ms:45000}") long sampleStaleAfter,
            @Value("${coinscope.health.task-stale-after-ms:20000}") long taskStaleAfter,
            @Value("${coinscope.health.market-stale-after-ms:120000}") long marketStaleAfter) {
        this(jdbc, jin10, runner, heartbeats, mapper, build, Clock.systemUTC(),
                Duration.ofMillis(sampleStaleAfter), Duration.ofMillis(taskStaleAfter),
                Duration.ofMillis(marketStaleAfter));
    }

    SystemHealthService(JdbcTemplate jdbc, Jin10QuoteGateway jin10, QuantHealthClient runner,
            TaskHeartbeatRegistry heartbeats, ObjectMapper mapper, ApplicationBuildInfo build, Clock clock,
            Duration sampleStaleAfter, Duration taskStaleAfter, Duration marketStaleAfter) {
        this.jdbc = jdbc;
        this.jin10 = jin10;
        this.runner = runner;
        this.heartbeats = heartbeats;
        this.mapper = mapper;
        this.build = build;
        this.clock = clock;
        this.sampleStaleAfter = sampleStaleAfter;
        this.taskStaleAfter = taskStaleAfter;
        this.marketStaleAfter = marketStaleAfter;
    }

    @Scheduled(initialDelayString = "${coinscope.health.initial-delay-ms:2000}",
            fixedDelayString = "${coinscope.health.sample-delay-ms:10000}", scheduler = "systemHealthScheduler")
    synchronized void scheduledSample() {
        sample();
    }

    synchronized ObjectNode sample() {
        Instant now = clock.instant();
        ObjectNode result = base(now);
        ObjectNode components = result.putObject("components");

        ComponentProbe database = databaseProbe(now);
        components.set("database", component(database, now).put("latencyMs", database.latencyMs()));

        ComponentProbe okx = okxMarketProbe(now);
        ComponentProbe gold = jin10MarketProbe(now);
        String marketStatus = aggregateMarket(okx.status(), gold.status());
        ObjectNode market = component(new ComponentProbe(marketStatus, marketMessage(marketStatus),
                now.toEpochMilli(), 0), now);
        market.set("okx", component(okx, now).put("observedAt", okx.timestamp() == 0 ? null : okx.timestamp()));
        market.set("jin10", component(gold, now).put("observedAt", gold.timestamp() == 0 ? null : gold.timestamp()));
        components.set("market", market);

        ComponentProbe runnerProbe = runnerProbe(now);
        components.set("runner", component(runnerProbe, now));
        components.set("tasks", taskProbe(now));

        result.put("status", overall(database.status(), marketStatus, runnerProbe.status(), components.path("tasks")));
        if (!"HEALTHY".equals(result.path("status").asText())) {
            result.put("message", overallMessage(result.path("status").asText()));
        }
        latest = result;
        return result.deepCopy();
    }

    ObjectNode snapshot() {
        ObjectNode current = latest;
        if (current == null) return unknownSnapshot(clock.instant());
        ObjectNode result = current.deepCopy();
        long sampledAt = result.path("sampledAt").asLong();
        if (clock.millis() - sampledAt > sampleStaleAfter.toMillis()) {
            result.put("status", "STALE");
            result.put("message", "健康采样已过期，等待后台采样恢复。");
        }
        return result;
    }

    private ComponentProbe databaseProbe(Instant now) {
        long started = System.nanoTime();
        try {
            Integer value = jdbc.queryForObject("SELECT 1", Integer.class);
            if (value == null || value != 1) throw new IllegalStateException();
            return new ComponentProbe("UP", "数据库连通。", now.toEpochMilli(), elapsedMillis(started));
        } catch (RuntimeException failure) {
            return new ComponentProbe("DOWN", "数据库连接失败，请检查服务端。", now.toEpochMilli(),
                    elapsedMillis(started));
        }
    }

    private ComponentProbe okxMarketProbe(Instant now) {
        try {
            Instant latestQuote = jdbc.query("SELECT MAX(ticker_time) FROM crypto_ticker_latest", result -> {
                if (!result.next()) return null;
                Timestamp value = result.getTimestamp(1);
                return value == null ? null : value.toInstant();
            });
            if (latestQuote == null) return new ComponentProbe("UNKNOWN", "尚未取得 OKX 最新行情时间。", 0, 0);
            if (latestQuote.isAfter(now.plusSeconds(5)) || latestQuote.isBefore(now.minus(marketStaleAfter))) {
                return new ComponentProbe("STALE", "OKX 行情时间已过期或超前。", latestQuote.toEpochMilli(), 0);
            }
            return new ComponentProbe("UP", "OKX 行情时间正常。", latestQuote.toEpochMilli(), 0);
        } catch (RuntimeException failure) {
            return new ComponentProbe("UNKNOWN", "无法读取 OKX 行情时间。", 0, 0);
        }
    }

    private ComponentProbe jin10MarketProbe(Instant now) {
        Jin10QuoteGateway.Status status = jin10.status();
        long quoteAt = 0;
        try {
            if (status.lastQuoteAt() != null) quoteAt = Instant.parse(status.lastQuoteAt()).toEpochMilli();
        } catch (RuntimeException ignored) {
            quoteAt = 0;
        }
        if (!status.enabled()) return new ComponentProbe("UNKNOWN", "辅助行情源未启用。", 0, 0);
        if (status.lastQuoteAt() == null) {
            return new ComponentProbe(status.lastError() == null || status.lastError().isBlank() ? "UNKNOWN" : "DOWN",
                    status.lastError() == null || status.lastError().isBlank() ? "尚未收到辅助行情报价。"
                            : "辅助行情源连接失败。", 0, 0);
        }
        Instant observed = Instant.ofEpochMilli(quoteAt);
        if (jin10.isFresh() && !observed.isAfter(now.plusSeconds(5))
                && !observed.isBefore(now.minus(marketStaleAfter))) {
            return new ComponentProbe("UP", "辅助行情报价正常。", quoteAt, 0);
        }
        return new ComponentProbe(status.lastError() == null || status.lastError().isBlank() ? "STALE" : "DOWN",
                "辅助行情报价已过期或连接异常。", quoteAt, 0);
    }

    private ComponentProbe runnerProbe(Instant now) {
        try {
            runner.health();
            return new ComponentProbe("UP", "量化运行服务连通。", now.toEpochMilli(), 0);
        } catch (RuntimeException failure) {
            return new ComponentProbe("DOWN", "量化运行服务不可用。", now.toEpochMilli(), 0);
        }
    }

    private ObjectNode taskProbe(Instant now) {
        ArrayNode items = mapper.createArrayNode();
        String overall = "UP";
        for (Map.Entry<String, String> task : TASK_LABELS.entrySet()) {
            TaskHeartbeatRegistry.Entry heartbeat = heartbeats.entry(task.getKey());
            String status;
            String message;
            if (heartbeat == null) {
                status = "UNKNOWN";
                message = "尚未收到任务心跳。";
            } else if (Duration.between(heartbeat.lastAttemptAt(), now).compareTo(taskStaleAfter) > 0) {
                status = "STALE";
                message = "任务心跳已过期。";
            } else if (!heartbeat.ok()) {
                status = "DOWN";
                message = "任务最近一次轮询失败。";
            } else {
                status = "UP";
                message = "任务心跳正常。";
            }
            ObjectNode item = items.addObject().put("id", task.getKey()).put("label", task.getValue())
                    .put("status", status).put("message", message);
            if (heartbeat != null) {
                item.put("lastAttemptAt", heartbeat.lastAttemptAt().toEpochMilli());
                if (heartbeat.lastSuccessAt() == null) item.putNull("lastSuccessAt");
                else item.put("lastSuccessAt", heartbeat.lastSuccessAt().toEpochMilli());
            } else {
                item.putNull("lastAttemptAt").putNull("lastSuccessAt");
            }
            overall = worse(overall, status);
        }
        ObjectNode task = component(new ComponentProbe(overall,
                "UP".equals(overall) ? "后台任务心跳正常。" : "存在未知、过期或失败的后台任务心跳。",
                now.toEpochMilli(), 0), now);
        task.set("items", items);
        return task;
    }

    private String overall(String database, String market, String runner, JsonNode tasks) {
        if (!"UP".equals(database)) return "DOWN";
        if ("UP".equals(market) && "UP".equals(runner) && "UP".equals(tasks.path("status").asText())) return "HEALTHY";
        return "DEGRADED";
    }

    private ObjectNode base(Instant now) {
        ObjectNode result = mapper.createObjectNode().put("at", now.toEpochMilli())
                .put("sampledAt", now.toEpochMilli()).put("version", build.version()).put("status", "UNKNOWN");
        result.set("build", mapper.createObjectNode().put("version", build.version())
                .put("revision", build.revision()).put("builtAt", build.builtAt()));
        return result;
    }

    private ObjectNode unknownSnapshot(Instant now) {
        ObjectNode result = base(now);
        ObjectNode components = result.putObject("components");
        for (String name : List.of("database", "market", "runner")) {
            components.set(name, component(new ComponentProbe("UNKNOWN", "等待首次健康采样。",
                    now.toEpochMilli(), 0), now));
        }
        ObjectNode tasks = component(new ComponentProbe("UNKNOWN", "等待首次健康采样。",
                now.toEpochMilli(), 0), now);
        tasks.putArray("items");
        components.set("tasks", tasks);
        result.put("message", "等待首次健康采样。");
        return result;
    }

    private ObjectNode component(ComponentProbe probe, Instant checkedAt) {
        return mapper.createObjectNode().put("status", probe.status()).put("message", probe.message())
                .put("checkedAt", checkedAt.toEpochMilli());
    }

    private static String aggregateMarket(String okx, String jin10) {
        if ("UP".equals(okx) || "UP".equals(jin10)) return "UP";
        return worse(okx, jin10);
    }

    private static String marketMessage(String status) {
        return switch (status) {
            case "UP" -> "至少一个行情源可用。";
            case "STALE" -> "行情源时间已过期，等待刷新。";
            case "DOWN" -> "行情源连接失败。";
            default -> "行情源状态尚未核验。";
        };
    }

    private static String worse(String left, String right) {
        return severity(left) >= severity(right) ? left : right;
    }

    private static int severity(String status) {
        return switch (status) {
            case "DOWN" -> 3;
            case "STALE" -> 2;
            case "UNKNOWN" -> 1;
            default -> 0;
        };
    }

    private static String overallMessage(String status) {
        return "DOWN".equals(status) ? "服务存在不可用组件，请立即核对。"
                : "服务已采样，但存在未就绪或过期的组件。";
    }

    private static long elapsedMillis(long started) {
        return Math.max(0, Duration.ofNanos(System.nanoTime() - started).toMillis());
    }

    private record ComponentProbe(String status, String message, long timestamp, long latencyMs) { }
}
