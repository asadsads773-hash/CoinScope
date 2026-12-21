package com.stockvision.quant;

import jakarta.annotation.PostConstruct;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class QuantLiveSchema {
    private final JdbcTemplate jdbc;
    QuantLiveSchema(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    @PostConstruct void initialize() {
        createTables(OkxTradingEnvironment.DEMO);
        createTables(OkxTradingEnvironment.REAL);
        createForwardSessionEvents();
        migrateDemoSchema();
    }
    private void createTables(OkxTradingEnvironment environment) {
        jdbc.execute(environment.tableSql("""
            CREATE TABLE IF NOT EXISTS quant_live_session (
                session_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
                account_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                template_id VARCHAR(40) NOT NULL, strategy_name VARCHAR(80) NOT NULL,
                inst_id VARCHAR(32) NOT NULL, bar VARCHAR(8) NOT NULL, parameters_json LONGTEXT NOT NULL,
                unit_volume DECIMAL(28,8) NOT NULL, price_tick DECIMAL(28,8) NOT NULL,
                status VARCHAR(16) NOT NULL, terminal_status VARCHAR(16) NOT NULL,
                active_key VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NULL,
                created_at TIMESTAMP(6) NOT NULL, updated_at TIMESTAMP(6) NOT NULL,
                last_bar_time TIMESTAMP(6) NULL, last_tick_time TIMESTAMP(6) NULL,
                message VARCHAR(1200) NOT NULL, runtime_json LONGTEXT NOT NULL, flat_reconciled_at TIMESTAMP(6) NULL,
                UNIQUE KEY quant_live_active (active_key), INDEX quant_live_account (account_id, created_at)
            ) ENGINE=InnoDB
            """));
        jdbc.execute(environment.tableSql("""
            CREATE TABLE IF NOT EXISTS quant_live_order (
                session_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                account_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                client_order_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                exchange_order_id VARCHAR(64) NULL, order_json LONGTEXT NULL, intent_json LONGTEXT NULL,
                lifecycle_version_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NULL,
                lifecycle_strategy_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
                lifecycle_content_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
                lifecycle_bound_at_ms BIGINT NULL,
                created_at TIMESTAMP(6) NOT NULL, last_attempt_at TIMESTAMP(6) NULL,
                PRIMARY KEY (session_id, client_order_id),
                UNIQUE KEY quant_live_owned_client (client_order_id),
                FOREIGN KEY (session_id) REFERENCES quant_live_session(session_id)
            ) ENGINE=InnoDB
            """));
        jdbc.execute(environment.tableSql("""
            CREATE TABLE IF NOT EXISTS quant_live_order_event (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                account_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                session_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
                client_order_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                exchange_order_id VARCHAR(64) NULL,
                inst_id VARCHAR(32) NULL,
                status VARCHAR(24) NOT NULL,
                source VARCHAR(24) NOT NULL,
                message VARCHAR(1000) NOT NULL,
                occurred_at TIMESTAMP(6) NOT NULL,
                event_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                payload LONGTEXT NULL,
                UNIQUE KEY quant_live_order_event_key (event_key),
                INDEX quant_live_order_event_owner (account_id, client_order_id, id)
            ) ENGINE=InnoDB
            """));
        jdbc.execute(environment.tableSql("""
            CREATE TABLE IF NOT EXISTS quant_live_alert (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                account_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                fingerprint VARCHAR(180) NOT NULL,
                code VARCHAR(64) NOT NULL,
                severity VARCHAR(16) NOT NULL,
                status VARCHAR(16) NOT NULL,
                active_key VARCHAR(220) CHARACTER SET ascii COLLATE ascii_bin NULL,
                triggered_at TIMESTAMP(6) NOT NULL,
                last_seen_at TIMESTAMP(6) NOT NULL,
                occurrence_count INT NOT NULL,
                acknowledged_at TIMESTAMP(6) NULL,
                acknowledged_by VARCHAR(128) NULL,
                resolved_at TIMESTAMP(6) NULL,
                message VARCHAR(1000) NOT NULL,
                scope_json LONGTEXT NOT NULL,
                verification VARCHAR(16) NOT NULL DEFAULT 'CONFIRMED',
                UNIQUE KEY quant_live_alert_active (active_key),
                INDEX quant_live_alert_account (account_id, id)
            ) ENGINE=InnoDB
            """));
        jdbc.execute(environment.tableSql("""
            CREATE TABLE IF NOT EXISTS quant_live_control (
                account_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
                active BOOLEAN NOT NULL,
                reason VARCHAR(500) NOT NULL,
                scope_json LONGTEXT NOT NULL,
                preview_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
                state_digest VARCHAR(64) NULL,
                triggered_at TIMESTAMP(6) NULL,
                triggered_by VARCHAR(128) NULL,
                resumed_at TIMESTAMP(6) NULL,
                resumed_by VARCHAR(128) NULL,
                pending_reconcile BOOLEAN NOT NULL,
                last_result_json LONGTEXT NULL,
                updated_at TIMESTAMP(6) NOT NULL
            ) ENGINE=InnoDB
            """));
        jdbc.execute(environment.tableSql("""
            CREATE TABLE IF NOT EXISTS quant_live_action_preview (
                preview_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
                kind VARCHAR(16) NOT NULL,
                account_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                created_at TIMESTAMP(6) NOT NULL,
                expires_at TIMESTAMP(6) NOT NULL,
                state_digest VARCHAR(64) NOT NULL,
                payload LONGTEXT NOT NULL,
                consumed_at TIMESTAMP(6) NULL,
                result_json LONGTEXT NULL
            ) ENGINE=InnoDB
            """));
    }

    private void createForwardSessionEvents() {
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

    private void migrateDemoSchema() {
        migrateEnvironmentSchema(OkxTradingEnvironment.DEMO);
        migrateEnvironmentSchema(OkxTradingEnvironment.REAL);
        addColumn("quant_live_session", "flat_reconciled_at", "TIMESTAMP(6) NULL");
        addColumn("quant_real_session", "flat_reconciled_at", "TIMESTAMP(6) NULL");
    }

    private void migrateEnvironmentSchema(OkxTradingEnvironment environment) {
        String orderTable = environment.tableSql("quant_live_order");
        addColumn(orderTable, "last_attempt_at", "TIMESTAMP(6) NULL");
        addColumn(orderTable, "intent_json", "LONGTEXT NULL");
        addColumn(orderTable, "lifecycle_version_id",
                "VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NULL");
        addColumn(orderTable, "lifecycle_strategy_digest",
                "CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL");
        addColumn(orderTable, "lifecycle_content_digest",
                "CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL");
        addColumn(orderTable, "lifecycle_bound_at_ms", "BIGINT NULL");
        String alertTable = environment.tableSql("quant_live_alert");
        addColumn(alertTable, "verification", "VARCHAR(16) NOT NULL DEFAULT 'CONFIRMED'");
    }

    private void addColumn(String table, String column, String definition) {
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
