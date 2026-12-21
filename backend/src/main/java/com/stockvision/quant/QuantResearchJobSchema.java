package com.stockvision.quant;

import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class QuantResearchJobSchema {
    private final JdbcTemplate jdbc;

    QuantResearchJobSchema(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    void initialize() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_research_job (
                id VARCHAR(36) NOT NULL,
                task_type VARCHAR(32) NOT NULL,
                owner_username VARCHAR(128) NOT NULL,
                owner_account_id VARCHAR(128) NOT NULL,
                idempotency_key VARCHAR(128) NOT NULL,
                submission_digest CHAR(64) NOT NULL,
                request_digest CHAR(64) NOT NULL,
                input_digest CHAR(64) NOT NULL,
                strategy_template_id VARCHAR(64) NOT NULL,
                strategy_version VARCHAR(128) NOT NULL,
                algorithm_version VARCHAR(160) NOT NULL,
                starting_budget_usdt DECIMAL(38,18) NOT NULL,
                input_json LONGTEXT NOT NULL,
                result_json LONGTEXT NULL,
                status VARCHAR(16) NOT NULL,
                progress INT NOT NULL,
                message VARCHAR(512) NOT NULL,
                error VARCHAR(2000) NULL,
                cancel_requested BOOLEAN NOT NULL,
                attempt INT NOT NULL,
                lease_owner VARCHAR(128) NULL,
                lease_expires_at_ms BIGINT NULL,
                created_at_ms BIGINT NOT NULL,
                started_at_ms BIGINT NULL,
                finished_at_ms BIGINT NULL,
                updated_at_ms BIGINT NOT NULL,
                PRIMARY KEY (id),
                UNIQUE KEY quant_research_job_idempotency (owner_account_id, task_type, idempotency_key),
                INDEX quant_research_job_queue (task_type, status, lease_expires_at_ms, created_at_ms),
                INDEX quant_research_job_owner (owner_account_id, created_at_ms)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_research_job_event (
                job_id VARCHAR(36) NOT NULL,
                sequence INT NOT NULL,
                event_type VARCHAR(32) NOT NULL,
                payload_json LONGTEXT NOT NULL,
                created_at_ms BIGINT NOT NULL,
                PRIMARY KEY (job_id, sequence),
                INDEX quant_research_job_event_created (job_id, created_at_ms, sequence)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_research_type_setting (
                task_type VARCHAR(32) NOT NULL,
                enabled BOOLEAN NOT NULL,
                updated_by VARCHAR(128) NOT NULL,
                updated_at_ms BIGINT NOT NULL,
                PRIMARY KEY (task_type)
            ) ENGINE=InnoDB
            """);
    }
}
