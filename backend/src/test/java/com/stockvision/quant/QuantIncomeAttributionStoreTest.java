package com.stockvision.quant;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.*;

class QuantIncomeAttributionStoreTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:attribution-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("""
                CREATE TABLE quant_income_strategy_version (
                    environment VARCHAR(8) NOT NULL,
                    version_id VARCHAR(80) NOT NULL,
                    session_id CHAR(36) NOT NULL,
                    account_id VARCHAR(128) NOT NULL,
                    template_id VARCHAR(40) NOT NULL,
                    strategy_name VARCHAR(80) NOT NULL,
                    inst_id VARCHAR(64) NOT NULL,
                    bar VARCHAR(8) NOT NULL,
                    parameters_json LONGTEXT NOT NULL,
                    parameters_digest VARCHAR(80) NOT NULL,
                    frozen_at TIMESTAMP(6) NOT NULL,
                    snapshot_source VARCHAR(32) NOT NULL,
                    PRIMARY KEY (environment, session_id, version_id))
                """);
        jdbc.execute("""
                CREATE TABLE quant_income_attribution (
                    environment VARCHAR(8) NOT NULL,
                    account_id VARCHAR(128) NOT NULL,
                    bill_id VARCHAR(40) NOT NULL,
                    bill_ts BIGINT NOT NULL,
                    inst_id VARCHAR(64) NOT NULL,
                    attribution_kind VARCHAR(24) NOT NULL,
                    reason VARCHAR(64) NOT NULL,
                    session_id CHAR(36),
                    strategy_version_id VARCHAR(80),
                    strategy_name VARCHAR(80),
                    template_id VARCHAR(40),
                    bar VARCHAR(8),
                    direction VARCHAR(16),
                    order_id VARCHAR(64),
                    client_order_id VARCHAR(64),
                    fill_id VARCHAR(128),
                    pnl DECIMAL(38,18) NOT NULL,
                    fee DECIMAL(38,18) NOT NULL,
                    net DECIMAL(38,18) NOT NULL,
                    window_from TIMESTAMP(6) NOT NULL,
                    window_as_of TIMESTAMP(6) NOT NULL,
                    computed_at TIMESTAMP(6) NOT NULL,
                    evidence_json LONGTEXT NOT NULL,
                    PRIMARY KEY (environment, account_id, bill_id))
                """);
    }

    @Test void frozenVersionIsStableAndKeepsTheNameFromTheInstanceAtFreezeTime() {
        var store = new QuantIncomeAttributionStore(jdbc, mapper, OkxTradingEnvironment.DEMO);
        var session = session("s1", "旧版双均线");
        var first = store.freeze(session);
        var second = store.freeze(session);
        assertEquals(first.versionId(), second.versionId());
        assertEquals("旧版双均线", first.strategyName());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM quant_income_strategy_version", Integer.class));

        var renamed = session("s1", "新版双均线");
        var frozenAgain = store.freeze(renamed);
        assertEquals(first.versionId(), frozenAgain.versionId());
        assertEquals("旧版双均线", frozenAgain.strategyName());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM quant_income_strategy_version", Integer.class));
        assertEquals("旧版双均线", jdbc.queryForObject("""
                SELECT strategy_name FROM quant_income_strategy_version WHERE environment='DEMO' AND version_id=?
                """, String.class, first.versionId()));

        var sameVersionOtherInstance = store.freeze(session("s2", "旧版双均线"));
        assertEquals(first.versionId(), sameVersionOtherInstance.versionId());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM quant_income_strategy_version", Integer.class));
    }

    @Test void demoAndRealKeepIndependentVersionsAndAttributionRows() {
        var session = session("s1", "双均线");
        var demo = new QuantIncomeAttributionStore(jdbc, mapper, OkxTradingEnvironment.DEMO);
        var real = new QuantIncomeAttributionStore(jdbc, mapper, OkxTradingEnvironment.REAL);
        var demoVersion = demo.freeze(session);
        var realVersion = real.freeze(session);
        assertEquals(demoVersion.versionId(), realVersion.versionId());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM quant_income_strategy_version", Integer.class));

        var report = mapper.createObjectNode();
        var item = report.putArray("items").addObject().put("billId", "1").put("ts", 1000)
                .put("instId", "BTC-USDT-SWAP").put("attributionKind", "STRATEGY")
                .put("reason", "ORDER_MATCHED").put("sessionId", "s1")
                .put("strategyVersionId", demoVersion.versionId()).put("strategyName", "双均线")
                .put("templateId", "double-ma").put("bar", "4H").put("direction", "LONG")
                .put("orderId", "o1").putNull("clientOrderId").put("fillId", "t1")
                .put("pnl", 10).put("fee", -1).put("net", 9);
        demo.save(report, "acct", Instant.EPOCH, Instant.EPOCH.plusSeconds(604800), Instant.EPOCH);
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM quant_income_attribution WHERE environment='DEMO'", Integer.class));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM quant_income_attribution WHERE environment='REAL'", Integer.class));
        assertEquals("STRATEGY", jdbc.queryForObject("""
                SELECT attribution_kind FROM quant_income_attribution
                WHERE environment='DEMO' AND account_id='acct' AND bill_id='1'
                """, String.class));
    }

    private QuantLiveModels.Session session(String id, String name) {
        var parameters = mapper.createObjectNode().put("fast", 5).put("slow", 20);
        return new QuantLiveModels.Session(id, "acct", "double-ma", name, "BTC-USDT-SWAP", "4H",
                parameters, BigDecimal.ONE, new BigDecimal("0.1"), "RUNNING", "STOPPED",
                Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2026-12-01T00:00:00Z"),
                null, null, "", mapper.createObjectNode());
    }
}
