package com.stockvision.quant;

import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class QuantFactorTaskSchema {
    private final JdbcTemplate jdbc;

    QuantFactorTaskSchema(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    void initialize() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS quant_factor_task (
                    id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    owner_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    trigger_type VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    enabled BOOLEAN NOT NULL,
                    schedule_key VARCHAR(191) CHARACTER SET ascii COLLATE ascii_bin NULL,
                    idempotency_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
                    request_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    input_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
                    plan_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
                    method_version INT NOT NULL,
                    search_version INT NOT NULL,
                    code_revision VARCHAR(160) NOT NULL,
                    closed_through BIGINT NULL,
                    status VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    progress_completed INT NOT NULL,
                    progress_total INT NOT NULL,
                    event_seq INT NOT NULL,
                    lease_owner VARCHAR(160) CHARACTER SET ascii COLLATE ascii_bin NULL,
                    lease_until_ms BIGINT NULL,
                    attempt INT NOT NULL,
                    max_attempts INT NOT NULL,
                    cancel_requested BOOLEAN NOT NULL,
                    request_json LONGTEXT NOT NULL,
                    snapshot_json LONGTEXT NULL,
                    unavailable_json LONGTEXT NULL,
                    result_json LONGTEXT NULL,
                    leakage_check_json LONGTEXT NULL,
                    failure_code VARCHAR(64) NULL,
                    failure_reason VARCHAR(1000) NULL,
                    created_at_ms BIGINT NOT NULL,
                    updated_at_ms BIGINT NOT NULL,
                    started_at_ms BIGINT NULL,
                    finished_at_ms BIGINT NULL,
                    PRIMARY KEY (id),
                    UNIQUE KEY quant_factor_task_schedule (schedule_key),
                    UNIQUE KEY quant_factor_task_idempotency (owner_id, idempotency_key),
                    INDEX quant_factor_task_queue (status, enabled, lease_until_ms, created_at_ms),
                    INDEX quant_factor_task_owner (owner_id, created_at_ms)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS quant_factor_trial (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    task_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    trial_order INT NOT NULL,
                    evaluation_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
                    hypothesis_key VARCHAR(191) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    formula_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    formula_version INT NOT NULL,
                    formula_expression VARCHAR(500) NOT NULL,
                    lookback_bars INT NOT NULL,
                    direction INT NOT NULL,
                    cost_bps DECIMAL(18,8) NOT NULL,
                    inst_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    source VARCHAR(160) NOT NULL,
                    applicable_market VARCHAR(128) NOT NULL,
                    prediction_target VARCHAR(255) NOT NULL,
                    status VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    stage VARCHAR(64) NULL,
                    reason VARCHAR(1000) NULL,
                    score DOUBLE NULL,
                    cost_contribution_json LONGTEXT NULL,
                    duplicate_relationship VARCHAR(500) NULL,
                    invalidation_condition VARCHAR(1000) NULL,
                    result_json LONGTEXT NULL,
                    budgeted BOOLEAN NOT NULL,
                    created_at_ms BIGINT NOT NULL,
                    updated_at_ms BIGINT NOT NULL,
                    finished_at_ms BIGINT NULL,
                    UNIQUE KEY quant_factor_trial_identity (task_id, hypothesis_key),
                    INDEX quant_factor_trial_status (task_id, status, trial_order)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS quant_factor_evaluation (
                    evaluation_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    task_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    owner_token VARCHAR(191) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    lease_until_ms BIGINT NOT NULL,
                    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    result_json LONGTEXT NULL,
                    failure_code VARCHAR(64) NULL,
                    failure_reason VARCHAR(1000) NULL,
                    created_at_ms BIGINT NOT NULL,
                    updated_at_ms BIGINT NOT NULL,
                    PRIMARY KEY (evaluation_key),
                    INDEX quant_factor_evaluation_lease (status, lease_until_ms)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS quant_factor_event (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    task_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    sequence_no INT NOT NULL,
                    kind VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    message VARCHAR(500) NOT NULL,
                    payload_json LONGTEXT NULL,
                    at_ms BIGINT NOT NULL,
                    UNIQUE KEY quant_factor_event_sequence (task_id, sequence_no)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS quant_factor_setting (
                    setting_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    enabled BOOLEAN NOT NULL,
                    updated_by VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    updated_at_ms BIGINT NOT NULL,
                    PRIMARY KEY (setting_key)
                ) ENGINE=InnoDB
                """);
    }
}
