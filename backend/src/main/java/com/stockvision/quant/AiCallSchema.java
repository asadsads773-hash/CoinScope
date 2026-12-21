package com.stockvision.quant;

import jakarta.annotation.PostConstruct;
import java.sql.DatabaseMetaData;
import org.springframework.jdbc.core.JdbcTemplate;

class AiCallSchema {
    private final JdbcTemplate jdbc;

    AiCallSchema(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    void initialize() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS quant_ai_budget (
                    budget_month VARCHAR(7) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    limit_usd DECIMAL(18,8) NOT NULL,
                    committed_usd DECIMAL(18,8) NOT NULL,
                    reserved_usd DECIMAL(18,8) NOT NULL,
                    updated_at_ms BIGINT NOT NULL,
                    PRIMARY KEY (budget_month)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS quant_ai_call_audit (
                    request_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    idempotency_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    call_action VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    actor VARCHAR(128) NOT NULL,
                    profile_id VARCHAR(128) NOT NULL,
                    model VARCHAR(160) NOT NULL,
                    provider_format VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    input_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    input_preview VARCHAR(1400) NOT NULL,
                    redaction_count INT NOT NULL,
                    input_bytes INT NOT NULL,
                    max_tokens INT NOT NULL,
                    cache_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
                    cacheable BOOLEAN NOT NULL,
                    status VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    cache_hit BOOLEAN NOT NULL,
                    degraded BOOLEAN NOT NULL,
                    error_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
                    reserved_usd DECIMAL(18,8) NOT NULL,
                    committed_usd DECIMAL(18,8) NOT NULL,
                    cost_usd DECIMAL(18,8) NULL,
                    cost_status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    input_price_usd_per_million DECIMAL(18,8) NULL,
                    output_price_usd_per_million DECIMAL(18,8) NULL,
                    input_tokens BIGINT NULL,
                    output_tokens BIGINT NULL,
                    total_tokens BIGINT NULL,
                    provider_request_id VARCHAR(200) NULL,
                    result_preview VARCHAR(1400) NULL,
                    result_json LONGTEXT NULL,
                    source_request_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
                    budget_month VARCHAR(7) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    created_at_ms BIGINT NOT NULL,
                    started_at_ms BIGINT NULL,
                    finished_at_ms BIGINT NULL,
                    cache_expires_at_ms BIGINT NULL,
                    PRIMARY KEY (request_id),
                    UNIQUE KEY quant_ai_call_idempotency (idempotency_key),
                    INDEX quant_ai_call_cache (cache_key, created_at_ms),
                    INDEX quant_ai_call_budget (budget_month, created_at_ms),
                    INDEX quant_ai_call_status (status, created_at_ms)
                ) ENGINE=InnoDB
                """);
        migrate();
    }

    private void migrate() {
        addColumn("quant_ai_budget", "circuit_open", "BOOLEAN NOT NULL DEFAULT FALSE");
        addColumn("quant_ai_budget", "circuit_reason", "VARCHAR(64) NULL");
        addColumn("quant_ai_call_audit", "profile_revision", "VARCHAR(128) NULL");
        addColumn("quant_ai_call_audit", "config_digest", "CHAR(64) NULL");
        addColumn("quant_ai_call_audit", "estimated_usd", "DECIMAL(18,8) NULL");
        addColumn("quant_ai_call_audit", "recovery_state", "VARCHAR(40) NOT NULL DEFAULT 'NONE'");
        addColumn("quant_ai_call_audit", "cost_reason", "VARCHAR(128) NULL");
    }

    private void addColumn(String table, String column, String definition) {
        if (column(table, column)) return;
        jdbc.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
    }

    private boolean column(String table, String column) {
        Boolean found = jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) connection -> {
            DatabaseMetaData metadata = connection.getMetaData();
            try (var columns = metadata.getColumns(connection.getCatalog(), connection.getSchema(),
                    table, column)) {
                return columns.next();
            }
        });
        return Boolean.TRUE.equals(found);
    }
}
