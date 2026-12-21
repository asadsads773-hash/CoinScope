package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Durable opt-in. Each event takes a snapshot of the settings in force when observed. */
@RestController
class BtcEventAutomation {
    record Config(String account, boolean enabled, Instant since, BigDecimal margin, BigDecimal leverage, BigDecimal reward) {}
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final QuantBreakoutEventsService events;
    private final QuantLiveService live;
    private volatile Instant scanned;
    private volatile String message = "等待扫描";
    BtcEventAutomation(JdbcTemplate jdbc, ObjectMapper mapper, QuantBreakoutEventsService events, QuantLiveService live) {
        this.jdbc = jdbc; this.mapper = mapper; this.events = events; this.live = live;
    }
    @PostConstruct void setup() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_demo_event_config (
              id INTEGER PRIMARY KEY, account_id CHAR(36) NOT NULL, enabled BOOLEAN NOT NULL, since_at TIMESTAMP(6) NOT NULL,
              margin DECIMAL(16,4) NOT NULL, leverage DECIMAL(8,2) NOT NULL, reward DECIMAL(8,3) NOT NULL)
            """);
    }
    private Config config() {
        return jdbc.query("SELECT * FROM quant_demo_event_config WHERE id=1",
                (r,i) -> new Config(r.getString("account_id"),r.getBoolean("enabled"),r.getTimestamp("since_at").toInstant(),
                        r.getBigDecimal("margin"),r.getBigDecimal("leverage"),r.getBigDecimal("reward"))).stream().findFirst().orElse(null);
    }
    ObjectNode status() {
        var c = config();
        var result = mapper.createObjectNode().put("enabled", c != null && c.enabled())
                .put("message", message)
                .put("managementClass", "UNMANAGED_EVENT")
                .put("lifecycleVersionEligible", false)
                .put("gateScope", "独立 BTC 事件路线不参与第 28 项冻结版本绑定；仍受事件配置资格、紧急保护、撤单和平仓通道约束。");
        if (scanned != null) result.put("lastScan", scanned.toString());
        if (c != null) result.put("margin",c.margin()).put("leverage",c.leverage()).put("reward",c.reward());
        return result;
    }
    @PostMapping("/api/quant/live/btc-event-automation")
    synchronized JsonNode configure(@RequestHeader("X-Paper-Account") String account, @RequestBody JsonNode input) {
        if (input.has("lifecycleVersionId")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "独立 BTC 事件路线不支持冻结版本绑定；如需版本绑定请使用普通模拟策略启动。");
        }
        var margin = input.path("margin").decimalValue();
        var leverage = input.path("leverage").decimalValue();
        var reward = input.path("reward").decimalValue();
        if (!input.path("enabled").isBoolean() || margin.signum() <= 0 || margin.scale()>4
                || !QuantLiveRequest.allowsLeverage(leverage) || leverage.scale()>2 || margin.compareTo(new BigDecimal("1000000"))>0
                || reward.signum()<=0 || reward.compareTo(new BigDecimal("100"))>0 || reward.scale()>3)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请检查事件仓位与止盈参数。");
        jdbc.update("""
            INSERT INTO quant_demo_event_config VALUES (1,?,?,?,?,?,?)
            ON DUPLICATE KEY UPDATE since_at=IF(enabled=0 AND VALUES(enabled)=1,VALUES(since_at),since_at),
              account_id=VALUES(account_id), enabled=VALUES(enabled),margin=VALUES(margin),leverage=VALUES(leverage),reward=VALUES(reward)
            """, UUID.fromString(account).toString(),input.path("enabled").asBoolean(),Timestamp.from(Instant.now()),margin,leverage,reward);
        if (!input.path("enabled").asBoolean()) live.disableEventEntries();
        scanned = null;
        return status();
    }
    @Scheduled(fixedDelay=5000, initialDelay=10000, scheduler="btcEventScheduler")
    synchronized void scan() {
        var c = config();
        if (c == null || !c.enabled()) { live.disableEventEntries(); message="自动等待已关闭"; return; }
        var end = Instant.ofEpochSecond(Math.floorDiv(Instant.now().getEpochSecond()-15,900)*900);
        if (end.equals(scanned)) return;
        try {
            var report = events.evaluate(100);
            live.observeEvents(c, report);
            scanned = Instant.parse(report.path("latest15mClose").asText());
            message = "等待新事件或下一根15分钟收盘";
        } catch (RuntimeException e) { message="事件扫描未完成，后台重试"; throw e; }
    }
}
