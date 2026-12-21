package com.stockvision.quant;

import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class AutonomousResearchSchema {
    private final JdbcTemplate jdbc;

    AutonomousResearchSchema(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    void initialize() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS quant_ai_research_run (
                    run_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    trigger_key VARCHAR(160) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    trigger_type VARCHAR(24) NOT NULL,
                    requested_by VARCHAR(80) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    proposal_id VARCHAR(96) NULL,
                    proposal_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
                    proposal_json LONGTEXT NULL,
                    raw_proposal_json LONGTEXT NULL,
                    validation_json LONGTEXT NULL,
                    context_json LONGTEXT NULL,
                    context_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
                    conclusion VARCHAR(32) NULL,
                    reason VARCHAR(500) NULL,
                    model_cost_usd DECIMAL(38,18) NULL,
                    task_resource_units DECIMAL(38,18) NULL,
                    lease_owner VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NULL,
                    lease_until TIMESTAMP(6) NULL,
                    started_at TIMESTAMP(6) NULL,
                    finished_at TIMESTAMP(6) NULL,
                    created_at TIMESTAMP(6) NOT NULL,
                    updated_at TIMESTAMP(6) NOT NULL,
                    PRIMARY KEY (run_id),
                    UNIQUE KEY quant_ai_research_run_trigger (trigger_key),
                    INDEX quant_ai_research_run_status (status, updated_at)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS quant_ai_research_task (
                    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    run_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    parent_task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
                    root_task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    stage_order INT NOT NULL,
                    task_type INT NOT NULL,
                    task_name VARCHAR(80) NOT NULL,
                    task_key VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    idempotency_key VARCHAR(180) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    depends_on_json LONGTEXT NOT NULL,
                    parameters_json LONGTEXT NOT NULL,
                    input_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    external_job_id VARCHAR(128) NULL,
                    attempt INT NOT NULL,
                    max_attempts INT NOT NULL,
                    resource_units DECIMAL(38,18) NULL,
                    estimated_cost_usd DECIMAL(38,18) NULL,
                    failure_code VARCHAR(80) NULL,
                    failure_message VARCHAR(500) NULL,
                    failure_retryable BOOLEAN NOT NULL DEFAULT FALSE,
                    conclusion VARCHAR(32) NULL,
                    admission VARCHAR(24) NULL,
                    outcome_json LONGTEXT NULL,
                    next_poll_at TIMESTAMP(6) NULL,
                    deadline_at TIMESTAMP(6) NULL,
                    started_at TIMESTAMP(6) NULL,
                    finished_at TIMESTAMP(6) NULL,
                    created_at TIMESTAMP(6) NOT NULL,
                    updated_at TIMESTAMP(6) NOT NULL,
                    PRIMARY KEY (task_id),
                    UNIQUE KEY quant_ai_research_task_key (run_id, task_key),
                    UNIQUE KEY quant_ai_research_task_idempotency (idempotency_key),
                    INDEX quant_ai_research_task_run (run_id, stage_order),
                    INDEX quant_ai_research_task_status (status, updated_at)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS quant_ai_research_event (
                    event_id BIGINT NOT NULL AUTO_INCREMENT,
                    run_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
                    sequence_no BIGINT NOT NULL,
                    event_type VARCHAR(80) NOT NULL,
                    payload_json LONGTEXT NOT NULL,
                    created_at TIMESTAMP(6) NOT NULL,
                    PRIMARY KEY (event_id),
                    UNIQUE KEY quant_ai_research_event_sequence (run_id, sequence_no),
                    INDEX quant_ai_research_event_run (run_id, event_id)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS quant_ai_research_model_call (
                    call_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    run_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    idempotency_key VARCHAR(180) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    budget_day DATE NOT NULL,
                    provider VARCHAR(80) NULL,
                    model VARCHAR(160) NULL,
                    request_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    gateway_request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
                    status VARCHAR(32) NOT NULL,
                    reserved_cost_usd DECIMAL(38,18) NOT NULL,
                    actual_cost_usd DECIMAL(38,18) NULL,
                    usage_json LONGTEXT NULL,
                    failure_code VARCHAR(80) NULL,
                    failure_message VARCHAR(500) NULL,
                    started_at TIMESTAMP(6) NOT NULL,
                    finished_at TIMESTAMP(6) NULL,
                    PRIMARY KEY (call_id),
                    UNIQUE KEY quant_ai_research_call_idempotency (idempotency_key),
                    INDEX quant_ai_research_call_day (budget_day, status),
                    INDEX quant_ai_research_call_run (run_id, started_at)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS quant_ai_research_budget (
                    budget_day DATE NOT NULL,
                    daily_limit_usd DECIMAL(38,18) NOT NULL,
                    reserved_usd DECIMAL(38,18) NOT NULL,
                    spent_usd DECIMAL(38,18) NOT NULL,
                    updated_at TIMESTAMP(6) NOT NULL,
                    PRIMARY KEY (budget_day)
                ) ENGINE=InnoDB
                """);
        if (!column("quant_ai_research_model_call", "gateway_request_id")) {
            jdbc.execute("ALTER TABLE quant_ai_research_model_call ADD COLUMN "
                    + "gateway_request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL");
        }
        if (!column("quant_ai_research_run", "raw_proposal_json")) {
            jdbc.execute("ALTER TABLE quant_ai_research_run ADD COLUMN raw_proposal_json LONGTEXT NULL");
        }
        if (!column("quant_ai_research_task", "next_poll_at")) {
            jdbc.execute("ALTER TABLE quant_ai_research_task ADD COLUMN next_poll_at TIMESTAMP(6) NULL");
        }
        if (!column("quant_ai_research_task", "deadline_at")) {
            jdbc.execute("ALTER TABLE quant_ai_research_task ADD COLUMN deadline_at TIMESTAMP(6) NULL");
        }
    }

    private boolean column(String table, String column) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE LOWER(table_name)=LOWER(?) AND LOWER(column_name)=LOWER(?)
                """, Long.class, table, column);
        return count != null && count > 0;
    }
}
