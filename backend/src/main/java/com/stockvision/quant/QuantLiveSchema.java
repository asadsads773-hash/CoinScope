package com.stockvision.quant;

import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class QuantLiveSchema {
    private final JdbcTemplate jdbc;
    QuantLiveSchema(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    @PostConstruct void initialize() {
        createTables(OkxTradingEnvironment.DEMO);
        createTables(OkxTradingEnvironment.REAL);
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
                created_at TIMESTAMP(6) NOT NULL, last_attempt_at TIMESTAMP(6) NULL,
                PRIMARY KEY (session_id, client_order_id),
                UNIQUE KEY quant_live_owned_client (client_order_id),
                FOREIGN KEY (session_id) REFERENCES quant_live_session(session_id)
            ) ENGINE=InnoDB
            """));
    }
    private void migrateDemoSchema() {
        Integer attempts = jdbc.queryForObject("""
            SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
              AND table_name='quant_live_order' AND column_name='last_attempt_at'
            """, Integer.class);
        if (attempts != null && attempts == 0) jdbc.execute("ALTER TABLE quant_live_order ADD COLUMN last_attempt_at TIMESTAMP(6) NULL");
        Integer intents = jdbc.queryForObject("""
            SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
              AND table_name='quant_live_order' AND column_name='intent_json'
            """, Integer.class);
        if (intents != null && intents == 0) jdbc.execute("ALTER TABLE quant_live_order ADD COLUMN intent_json LONGTEXT NULL");
        Integer reconciliations = jdbc.queryForObject("""
            SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
              AND table_name='quant_live_session' AND column_name='flat_reconciled_at'
            """, Integer.class);
        if (reconciliations != null && reconciliations == 0) {
            jdbc.execute("ALTER TABLE quant_live_session ADD COLUMN flat_reconciled_at TIMESTAMP(6) NULL");
        }
    }
}
