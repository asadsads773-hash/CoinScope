package com.stockvision.quant;

import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class QuantEquitySnapshotSchema {
    static final String TABLE = "quant_equity_snapshot";

    private final JdbcTemplate jdbc;

    QuantEquitySnapshotSchema(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    void initialize() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_equity_snapshot (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                environment VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                bucket_seconds INT NOT NULL,
                bucket_start_ms BIGINT NOT NULL,
                sampled_at_ms BIGINT NOT NULL,
                currency VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                equity_usdt DECIMAL(38,18) NULL,
                margin_used_usdt DECIMAL(38,18) NULL,
                margin_source VARCHAR(48) NULL,
                flow_from_ms BIGINT NULL,
                flow_to_ms BIGINT NULL,
                external_flow_in_usdt DECIMAL(38,18) NULL,
                external_flow_out_usdt DECIMAL(38,18) NULL,
                external_flow_net_usdt DECIMAL(38,18) NULL,
                flow_bill_count INT NULL,
                flow_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
                flow_complete BOOLEAN NOT NULL,
                valuation_complete BOOLEAN NOT NULL,
                margin_complete BOOLEAN NOT NULL,
                complete BOOLEAN NOT NULL,
                reason_code VARCHAR(64) NOT NULL,
                flow_reason_code VARCHAR(64) NULL,
                created_at_ms BIGINT NOT NULL,
                UNIQUE KEY quant_equity_bucket (environment, account_id, bucket_start_ms),
                INDEX quant_equity_range (environment, account_id, bucket_start_ms, sampled_at_ms)
            ) ENGINE=InnoDB
            """);
    }
}
