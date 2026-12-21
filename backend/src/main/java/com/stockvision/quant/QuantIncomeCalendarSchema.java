package com.stockvision.quant;

import jakarta.annotation.PostConstruct;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class QuantIncomeCalendarSchema {
    private final JdbcTemplate jdbc;

    QuantIncomeCalendarSchema(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    void initialize() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_income_bill (
                environment VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                bill_id VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                ts BIGINT NOT NULL,
                beijing_date DATE NOT NULL,
                type VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                sub_type VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                ccy VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                inst_type VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                ct_type VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                inst_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                mgn_mode VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                ord_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                pnl DECIMAL(38,18) NULL,
                fee DECIMAL(38,18) NULL,
                bal_chg DECIMAL(38,18) NULL,
                bal DECIMAL(38,18) NULL,
                sz DECIMAL(38,18) NULL,
                px DECIMAL(38,18) NULL,
                content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                raw_json LONGTEXT NOT NULL,
                first_seen_at TIMESTAMP(6) NOT NULL,
                last_seen_at TIMESTAMP(6) NOT NULL,
                PRIMARY KEY (environment, account_id, bill_id),
                UNIQUE KEY quant_income_bill_identity (environment, account_id, bill_id),
                INDEX quant_income_bill_day (environment, account_id, beijing_date, ts),
                INDEX quant_income_bill_time (environment, account_id, ts, bill_id)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_income_sync_state (
                environment VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                phase VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                `cursor` VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NULL,
                window_from BIGINT NULL,
                window_to BIGINT NULL,
                covered_from BIGINT NULL,
                covered_to BIGINT NULL,
                last_success_at TIMESTAMP(6) NULL,
                last_attempt_at TIMESTAMP(6) NULL,
                last_error VARCHAR(500) NULL,
                pages INT NOT NULL,
                inserted_count INT NOT NULL,
                duplicate_count INT NOT NULL,
                run_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
                run_started_at TIMESTAMP(6) NULL,
                credential_version VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
                PRIMARY KEY (environment, account_id)
            ) ENGINE=InnoDB
            """);
        ensureSyncStateColumn("credential_version",
                "ALTER TABLE quant_income_sync_state ADD COLUMN credential_version "
                        + "VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL");
        ensureSyncStateStatusWidth();
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_income_strategy_version (
                environment VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                version_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                session_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                template_id VARCHAR(40) NOT NULL,
                strategy_name VARCHAR(80) NOT NULL,
                inst_id VARCHAR(64) NOT NULL,
                bar VARCHAR(8) NOT NULL,
                parameters_json LONGTEXT NOT NULL,
                parameters_digest VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                frozen_at TIMESTAMP(6) NOT NULL,
                snapshot_source VARCHAR(32) NOT NULL,
                PRIMARY KEY (environment, session_id, version_id),
                INDEX quant_income_strategy_version_account (environment, account_id, inst_id)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_income_attribution (
                environment VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                bill_id VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                bill_ts BIGINT NOT NULL,
                inst_id VARCHAR(64) NOT NULL,
                attribution_kind VARCHAR(24) NOT NULL,
                reason VARCHAR(64) NOT NULL,
                session_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
                strategy_version_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NULL,
                strategy_name VARCHAR(80) NULL,
                template_id VARCHAR(40) NULL,
                bar VARCHAR(8) NULL,
                direction VARCHAR(16) NULL,
                order_id VARCHAR(64) NULL,
                client_order_id VARCHAR(64) NULL,
                fill_id VARCHAR(128) NULL,
                pnl DECIMAL(38,18) NOT NULL,
                fee DECIMAL(38,18) NOT NULL,
                net DECIMAL(38,18) NOT NULL,
                window_from TIMESTAMP(6) NOT NULL,
                window_as_of TIMESTAMP(6) NOT NULL,
                computed_at TIMESTAMP(6) NOT NULL,
                evidence_json LONGTEXT NOT NULL,
                PRIMARY KEY (environment, account_id, bill_id),
                INDEX quant_income_attribution_strategy (environment, account_id, strategy_version_id, bill_ts)
            ) ENGINE=InnoDB
            """);
    }

    private void ensureSyncStateColumn(String column, String alterSql) {
        try (var connection = jdbc.getDataSource().getConnection()) {
            DatabaseMetaData metadata = connection.getMetaData();
            for (String table : new String[]{"quant_income_sync_state", "QUANT_INCOME_SYNC_STATE"}) {
                for (String name : new String[]{column, column.toUpperCase()}) {
                    try (ResultSet columns = metadata.getColumns(connection.getCatalog(), null, table, name)) {
                        if (columns.next()) return;
                    }
                }
            }
        } catch (Exception exception) {
            throw new IllegalStateException("无法检查盈亏日历同步表结构。", exception);
        }
        jdbc.execute(alterSql);
    }

    private void ensureSyncStateStatusWidth() {
        String product = "";
        try (var connection = jdbc.getDataSource().getConnection()) {
            DatabaseMetaData metadata = connection.getMetaData();
            product = metadata.getDatabaseProductName();
            for (String table : new String[]{"quant_income_sync_state", "QUANT_INCOME_SYNC_STATE"}) {
                for (String name : new String[]{"status", "STATUS"}) {
                    try (ResultSet columns = metadata.getColumns(connection.getCatalog(), null, table, name)) {
                        if (columns.next() && columns.getInt("COLUMN_SIZE") >= 20) return;
                    }
                }
            }
        } catch (Exception exception) {
            throw new IllegalStateException("无法检查盈亏日历同步状态宽度。", exception);
        }
        if (product.toLowerCase().contains("h2"))
            jdbc.execute("ALTER TABLE quant_income_sync_state ALTER COLUMN status SET DATA TYPE VARCHAR(24)");
        else
            jdbc.execute("ALTER TABLE quant_income_sync_state MODIFY COLUMN status "
                    + "VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL");
    }
}
