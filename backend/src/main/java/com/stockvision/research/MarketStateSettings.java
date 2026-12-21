package com.stockvision.research;

import jakarta.annotation.PostConstruct;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Persistent per-market enablement for the market-state research task type. */
@Component
public class MarketStateSettings {
    private final JdbcTemplate jdbc;

    public MarketStateSettings(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    void initialize() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS quant_research_market_state_setting (
                    market VARCHAR(32) NOT NULL,
                    enabled BOOLEAN NOT NULL,
                    updated_by VARCHAR(128) NULL,
                    updated_at_ms BIGINT NULL,
                    PRIMARY KEY (market)
                )
                """);
    }

    public boolean isEnabled(String market) {
        String normalized = ResearchMarkets.normalize(market);
        if (!ResearchMarkets.supported(normalized)) return false;
        List<Boolean> rows = jdbc.query(
                "SELECT enabled FROM quant_research_market_state_setting WHERE market = ?",
                (row, index) -> row.getBoolean(1), normalized);
        return rows.isEmpty() || rows.getFirst();
    }

    public List<Setting> settings() {
        Map<String, Setting> rows = new HashMap<>();
        jdbc.query("SELECT market, enabled, updated_by, updated_at_ms FROM quant_research_market_state_setting",
                row -> {
                    String market = ResearchMarkets.normalize(row.getString("market"));
                    long updatedAt = row.getLong("updated_at_ms");
                    boolean hasUpdatedAt = !row.wasNull();
                    rows.put(market, new Setting(market, row.getBoolean("enabled"),
                            row.getString("updated_by"),
                            hasUpdatedAt ? Instant.ofEpochMilli(updatedAt) : null));
                });
        return ResearchMarkets.ALL.stream()
                .map(market -> rows.getOrDefault(market, new Setting(market, true, null, null)))
                .toList();
    }

    public Setting setEnabled(String market, boolean enabled, String actor, Instant at) {
        String normalized = ResearchMarkets.normalize(market);
        if (!ResearchMarkets.supported(normalized)) throw new IllegalArgumentException("仅支持 BTC、XAU、QQQ、SPY。");
        long updatedAt = at.toEpochMilli();
        int changed = jdbc.update("""
                UPDATE quant_research_market_state_setting
                SET enabled = ?, updated_by = ?, updated_at_ms = ?
                WHERE market = ?
                """, enabled, actor, updatedAt, normalized);
        if (changed == 0) {
            try {
                jdbc.update("""
                        INSERT INTO quant_research_market_state_setting (market, enabled, updated_by, updated_at_ms)
                        VALUES (?, ?, ?, ?)
                        """, normalized, enabled, actor, updatedAt);
            } catch (DuplicateKeyException race) {
                jdbc.update("""
                        UPDATE quant_research_market_state_setting
                        SET enabled = ?, updated_by = ?, updated_at_ms = ?
                        WHERE market = ?
                        """, enabled, actor, updatedAt, normalized);
            }
        }
        return new Setting(normalized, enabled, actor, at);
    }

    public record Setting(String market, boolean enabled, String updatedBy, Instant updatedAt) { }
}
