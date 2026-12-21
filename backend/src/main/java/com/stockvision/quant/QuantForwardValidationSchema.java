package com.stockvision.quant;

import jakarta.annotation.PostConstruct;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class QuantForwardValidationSchema {
    private final JdbcTemplate jdbc;

    QuantForwardValidationSchema(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    void initialize() {
        observation();
        baseline();
        sample();
        fill();
        event();
        sealed();
        migrateExisting();
    }

    private void observation() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_forward_observation (
                observation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                environment VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                session_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                strategy_version_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                strategy_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
                content_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
                lifecycle_bound_at_ms BIGINT NULL,
                template_id VARCHAR(40) NOT NULL,
                strategy_name VARCHAR(80) NOT NULL,
                inst_id VARCHAR(64) NOT NULL,
                bar VARCHAR(8) NOT NULL,
                parameters_digest VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                start_at TIMESTAMP(6) NOT NULL,
                frozen_at TIMESTAMP(6) NOT NULL,
                frozen_by VARCHAR(128) NOT NULL,
                min_duration_days INT NOT NULL,
                min_closed_trades INT NOT NULL,
                min_net_profit_usdt DECIMAL(38,18) NOT NULL,
                max_trading_cost_usdt DECIMAL(38,18) NOT NULL,
                max_realized_drawdown_usdt DECIMAL(38,18) NOT NULL,
                max_evidence_gap_seconds INT NOT NULL,
                criteria_json LONGTEXT NOT NULL,
                criteria_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                baseline_order_count INT NOT NULL,
                baseline_order_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                evidence_model_version VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                last_sampled_at TIMESTAMP(6) NULL,
                last_sampling_key VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NULL,
                sampling_attempts INT NOT NULL,
                created_at TIMESTAMP(6) NOT NULL,
                PRIMARY KEY (observation_id),
                UNIQUE KEY quant_forward_observation_identity
                    (environment, account_id, session_id, strategy_version_id, start_at),
                INDEX quant_forward_observation_account (environment, account_id, frozen_at),
                INDEX quant_forward_observation_due
                    (environment, account_id, last_sampled_at, observation_id)
            ) ENGINE=InnoDB
            """);
    }

    private void baseline() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_forward_baseline (
                observation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                frozen_at TIMESTAMP(6) NOT NULL,
                position_count INT NOT NULL,
                position_qty DECIMAL(38,18) NOT NULL,
                position_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                position_json LONGTEXT NOT NULL,
                order_count INT NOT NULL,
                order_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                pending_order_count INT NOT NULL,
                pending_order_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                pending_order_json LONGTEXT NOT NULL,
                ledger_status VARCHAR(16) NOT NULL,
                ledger_covered_from TIMESTAMP(6) NULL,
                ledger_covered_to TIMESTAMP(6) NULL,
                ledger_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                PRIMARY KEY (observation_id)
            ) ENGINE=InnoDB
            """);
    }

    private void sample() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_forward_observation_sample (
                observation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                sampling_key VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NULL,
                sampled_at TIMESTAMP(6) NOT NULL,
                session_status VARCHAR(24) NOT NULL,
                session_updated_at TIMESTAMP(6) NULL,
                ledger_status VARCHAR(16) NOT NULL,
                ledger_covered_from TIMESTAMP(6) NULL,
                ledger_covered_to TIMESTAMP(6) NULL,
                strategy_version_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                baseline_frozen_at TIMESTAMP(6) NULL,
                event_count INT NOT NULL,
                event_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                fill_count INT NOT NULL,
                fill_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                bill_count INT NOT NULL,
                bill_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                fill_scan_complete BOOLEAN NOT NULL,
                evidence_model_version VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                evidence_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                created_at TIMESTAMP(6) NOT NULL,
                PRIMARY KEY (observation_id, sampled_at),
                UNIQUE KEY quant_forward_observation_sampling_key (observation_id, sampling_key)
            ) ENGINE=InnoDB
            """);
    }

    private void fill() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_forward_fill (
                environment VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                inst_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                exchange_trade_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                bill_id VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NULL,
                order_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                client_order_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
                side VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                pos_side VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                fill_size DECIMAL(38,18) NOT NULL,
                fill_price DECIMAL(38,18) NOT NULL,
                fee DECIMAL(38,18) NOT NULL,
                fee_ccy VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                realized_pnl DECIMAL(38,18) NOT NULL,
                fill_at TIMESTAMP(6) NOT NULL,
                raw_json LONGTEXT NOT NULL,
                evidence_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                created_at TIMESTAMP(6) NOT NULL,
                PRIMARY KEY (environment, account_id, inst_id, exchange_trade_id),
                INDEX quant_forward_fill_order (environment, account_id, order_id, fill_at),
                INDEX quant_forward_fill_time (environment, account_id, fill_at, inst_id)
            ) ENGINE=InnoDB
            """);
    }

    private void event() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_forward_session_event (
                event_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
                environment VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                session_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                observation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
                lifecycle_version_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NULL,
                event_type VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                session_status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                occurred_at TIMESTAMP(6) NOT NULL,
                reason VARCHAR(500) NOT NULL,
                source VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                event_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                INDEX quant_forward_session_event_observation
                    (environment, account_id, session_id, occurred_at, event_id),
                INDEX quant_forward_session_event_run (observation_id, occurred_at, event_id)
            ) ENGINE=InnoDB
            """);
    }

    private void sealed() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_forward_sealed_result (
                result_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                observation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                cutoff_at TIMESTAMP(6) NOT NULL,
                required_end_at TIMESTAMP(6) NOT NULL,
                model_version VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                criteria_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                baseline_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                event_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                order_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                fill_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                bill_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                conclusion VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                net_profit_usdt DECIMAL(38,18) NOT NULL,
                fees_usdt DECIMAL(38,18) NOT NULL,
                funding_usdt DECIMAL(38,18) NOT NULL,
                closed_trade_count INT NOT NULL,
                evidence_json LONGTEXT NOT NULL,
                sealed_at TIMESTAMP(6) NOT NULL,
                sealed_by VARCHAR(128) NOT NULL,
                PRIMARY KEY (result_id),
                UNIQUE KEY quant_forward_sealed_observation (observation_id),
                INDEX quant_forward_sealed_at (cutoff_at, result_id)
            ) ENGINE=InnoDB
            """);
    }

    private void migrateExisting() {
        add("quant_forward_observation", "strategy_digest", "CHAR(64) NULL");
        add("quant_forward_observation", "content_digest", "CHAR(64) NULL");
        add("quant_forward_observation", "lifecycle_bound_at_ms", "BIGINT NULL");
        add("quant_forward_observation", "evidence_model_version", "VARCHAR(80) NULL");
        add("quant_forward_observation", "last_sampled_at", "TIMESTAMP(6) NULL");
        add("quant_forward_observation", "last_sampling_key", "VARCHAR(96) NULL");
        add("quant_forward_observation", "sampling_attempts", "INT NULL");
        add("quant_forward_observation_sample", "sampling_key", "VARCHAR(96) NULL");
        add("quant_forward_observation_sample", "baseline_frozen_at", "TIMESTAMP(6) NULL");
        add("quant_forward_observation_sample", "event_count", "INT NULL");
        add("quant_forward_observation_sample", "event_digest", "CHAR(64) NULL");
        add("quant_forward_observation_sample", "fill_count", "INT NULL");
        add("quant_forward_observation_sample", "fill_digest", "CHAR(64) NULL");
        add("quant_forward_observation_sample", "bill_count", "INT NULL");
        add("quant_forward_observation_sample", "bill_digest", "CHAR(64) NULL");
        add("quant_forward_observation_sample", "fill_scan_complete", "BOOLEAN NULL");
        add("quant_forward_observation_sample", "evidence_model_version", "VARCHAR(80) NULL");
        add("quant_forward_session_event", "observation_id", "CHAR(36) NULL");
    }

    private void add(String table, String column, String definition) {
        try {
            jdbc.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
        } catch (DataAccessException alreadyPresent) {
            String message = String.valueOf(alreadyPresent.getMostSpecificCause().getMessage()).toLowerCase();
            if (!message.contains("duplicate column") && !message.contains("already exists")) {
                throw alreadyPresent;
            }
        }
    }

}
