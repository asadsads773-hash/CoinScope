package com.stockvision.quant;

import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class QuantStrategyLifecycleSchema {
    private final JdbcTemplate jdbc;

    QuantStrategyLifecycleSchema(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    void initialize() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_strategy_version (
                version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
                request_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                creation_request_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                strategy_key VARCHAR(120) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                version_no INT NOT NULL,
                display_name VARCHAR(160) NOT NULL,
                template_id VARCHAR(40) NOT NULL,
                inst_id VARCHAR(64) NOT NULL,
                bar VARCHAR(8) NOT NULL,
                parameters_json LONGTEXT NOT NULL,
                strategy_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                content_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                admission_json LONGTEXT NOT NULL,
                admission_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                evidence_task_id VARCHAR(120) NOT NULL,
                research_budget_ends_at_ms BIGINT NULL,
                frozen_at_ms BIGINT NOT NULL,
                created_by VARCHAR(128) NOT NULL,
                UNIQUE KEY quant_strategy_version_request (request_id),
                UNIQUE KEY quant_strategy_version_number (strategy_key, version_no),
                INDEX quant_strategy_version_key (strategy_key, frozen_at_ms)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_strategy_lifecycle (
                version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
                state VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                revision BIGINT NOT NULL,
                paused_from_state VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL,
                observation_started_at_ms BIGINT NULL,
                research_budget_ends_at_ms BIGINT NULL,
                budget_renewal_count INT NOT NULL,
                updated_at_ms BIGINT NOT NULL,
                updated_by VARCHAR(128) NOT NULL,
                reason VARCHAR(500) NOT NULL,
                last_event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                INDEX quant_strategy_lifecycle_state (state, updated_at_ms)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_strategy_lifecycle_preview (
                preview_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
                version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                from_state VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                target_state VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                expected_revision BIGINT NOT NULL,
                actor VARCHAR(128) NOT NULL,
                reason VARCHAR(500) NOT NULL,
                evidence_task_id VARCHAR(120) NOT NULL,
                evidence_json LONGTEXT NOT NULL,
                evidence_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                request_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                created_at_ms BIGINT NOT NULL,
                expires_at_ms BIGINT NOT NULL,
                consumed_at_ms BIGINT NULL,
                consumed_by_request_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NULL,
                event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
                INDEX quant_strategy_preview_version (version_id, created_at_ms),
                UNIQUE KEY quant_strategy_preview_event (event_id)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_strategy_lifecycle_event (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                request_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                event_type VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                from_state VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL,
                to_state VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                from_revision BIGINT NOT NULL,
                to_revision BIGINT NOT NULL,
                actor VARCHAR(128) NOT NULL,
                reason VARCHAR(500) NOT NULL,
                evidence_task_id VARCHAR(120) NOT NULL,
                evidence_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                version_no INT NOT NULL,
                content_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                admission_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                occurred_at_ms BIGINT NOT NULL,
                preview_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
                details_json LONGTEXT NOT NULL,
                UNIQUE KEY quant_strategy_event_id (event_id),
                UNIQUE KEY quant_strategy_event_request (request_id),
                UNIQUE KEY quant_strategy_event_preview (preview_id),
                INDEX quant_strategy_event_version (version_id, id)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_strategy_budget_renewal (
                renewal_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
                version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                request_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                request_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                actor VARCHAR(128) NOT NULL,
                reason VARCHAR(500) NOT NULL,
                evidence_task_id VARCHAR(120) NOT NULL,
                previous_end_ms BIGINT NULL,
                new_end_ms BIGINT NOT NULL,
                renewed_at_ms BIGINT NOT NULL,
                lifecycle_state VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                lifecycle_revision BIGINT NOT NULL,
                UNIQUE KEY quant_strategy_renewal_id (renewal_id),
                UNIQUE KEY quant_strategy_renewal_request (request_id),
                INDEX quant_strategy_renewal_version (version_id, renewed_at_ms)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_strategy_lifecycle_session (
                environment VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                session_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                bound_by VARCHAR(128) NOT NULL,
                bound_at_ms BIGINT NOT NULL,
                binding_status VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                management_class VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                binding_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
                effective_revision BIGINT NULL,
                PRIMARY KEY (environment, session_id),
                INDEX quant_strategy_session_version (version_id, environment)
            ) ENGINE=InnoDB
            """);
        ensureColumn("quant_strategy_lifecycle_session", "binding_status",
                "ALTER TABLE quant_strategy_lifecycle_session ADD COLUMN binding_status "
                        + "VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL");
        ensureColumn("quant_strategy_lifecycle_session", "management_class",
                "ALTER TABLE quant_strategy_lifecycle_session ADD COLUMN management_class "
                        + "VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL");
        ensureColumn("quant_strategy_lifecycle_session", "binding_digest",
                "ALTER TABLE quant_strategy_lifecycle_session ADD COLUMN binding_digest "
                        + "CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL");
        ensureColumn("quant_strategy_lifecycle_session", "effective_revision",
                "ALTER TABLE quant_strategy_lifecycle_session ADD COLUMN effective_revision BIGINT NULL");
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_strategy_risk_boundary (
                boundary_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
                version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                environment VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                session_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                state VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                effective_revision BIGINT NOT NULL,
                effective_at_ms BIGINT NOT NULL,
                risk_blocked BOOLEAN NOT NULL,
                actor VARCHAR(128) NOT NULL,
                reason VARCHAR(500) NOT NULL,
                status VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                reconciled_at_ms BIGINT NULL,
                details_json LONGTEXT NOT NULL,
                UNIQUE KEY quant_strategy_boundary_revision (version_id, session_id, effective_revision),
                INDEX quant_strategy_boundary_session (environment, session_id, effective_revision)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_strategy_legacy_scope (
                scope_id SMALLINT PRIMARY KEY,
                cutoff_at_ms BIGINT NOT NULL,
                created_at_ms BIGINT NOT NULL,
                description VARCHAR(240) NOT NULL
            ) ENGINE=InnoDB
            """);
        Integer scopeCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM quant_strategy_legacy_scope WHERE scope_id=1", Integer.class);
        if (scopeCount == null || scopeCount == 0) {
            long now = System.currentTimeMillis();
            jdbc.update("""
                    INSERT INTO quant_strategy_legacy_scope
                    (scope_id,cutoff_at_ms,created_at_ms,description) VALUES (1,?,?,?)
                    """, now, now,
                    "部署时刻之前已存在且无绑定实例的历史兼容范围；不适用于之后新建实例。");
        }
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_strategy_admission_evidence (
                evidence_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
                version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                kind VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                source_type VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                source_id VARCHAR(160) NOT NULL,
                source_version VARCHAR(200) NOT NULL,
                account_id VARCHAR(128) NOT NULL,
                session_id VARCHAR(128) NOT NULL,
                template_id VARCHAR(40) NOT NULL,
                inst_id VARCHAR(64) NOT NULL,
                bar VARCHAR(8) NOT NULL,
                parameters_digest VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                strategy_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                data_snapshot_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                data_snapshot_json LONGTEXT NOT NULL,
                verdict VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                issued_at_ms BIGINT NOT NULL,
                expires_at_ms BIGINT NOT NULL,
                payload_json LONGTEXT NOT NULL,
                evidence_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                created_by VARCHAR(128) NOT NULL,
                created_at_ms BIGINT NOT NULL,
                UNIQUE KEY quant_strategy_evidence_source (version_id, kind, source_type, source_id),
                INDEX quant_strategy_evidence_version (version_id, kind, expires_at_ms)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_strategy_manual_review (
                review_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
                version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                request_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                expected_revision BIGINT NOT NULL,
                decision VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                reviewer VARCHAR(128) NOT NULL,
                reason VARCHAR(500) NOT NULL,
                confirmed_version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                content_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                admission_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                evidence_bundle_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                review_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                created_at_ms BIGINT NOT NULL,
                UNIQUE KEY quant_strategy_review_request (request_id),
                INDEX quant_strategy_review_version (version_id, created_at_ms)
            ) ENGINE=InnoDB
            """);
    }

    private void ensureColumn(String table, String column, String ddl) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE LOWER(table_name)=? AND LOWER(column_name)=?
                  AND LOWER(table_schema) IN (LOWER(DATABASE()), 'public')
                """, Integer.class, table, column);
        if (count == null || count == 0) {
            jdbc.execute(ddl);
        }
    }
}
