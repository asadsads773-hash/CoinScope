package com.stockvision.paper;

import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Additive paper-only tables. No real exchange credentials, balances or history tables. */
@Component
class PaperSchema {
    private final JdbcTemplate jdbc;
    PaperSchema(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    @PostConstruct
    void initialize() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS paper_account (
                account_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
                balance DECIMAL(36,18) NOT NULL, frozen DECIMAL(36,18) NOT NULL,
                realized_pnl DECIMAL(36,18) NOT NULL, fees DECIMAL(36,18) NOT NULL,
                created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS paper_position (
                account_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                inst_id VARCHAR(32) NOT NULL, volume DECIMAL(36,18) NOT NULL,
                frozen DECIMAL(36,18) NOT NULL, cost DECIMAL(36,18) NOT NULL,
                PRIMARY KEY (account_id, inst_id),
                FOREIGN KEY (account_id) REFERENCES paper_account(account_id)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS paper_order (
                order_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
                account_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                client_order_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                inst_id VARCHAR(32) NOT NULL, direction VARCHAR(8) NOT NULL,
                order_type VARCHAR(8) NOT NULL, price DECIMAL(36,18) NOT NULL,
                volume DECIMAL(36,18) NOT NULL, traded DECIMAL(36,18) NOT NULL,
                status VARCHAR(16) NOT NULL, reserved_cash DECIMAL(36,18) NOT NULL,
                reserved_volume DECIMAL(36,18) NOT NULL, created_at TIMESTAMP(6) NOT NULL,
                updated_at TIMESTAMP(6) NOT NULL,
                UNIQUE KEY paper_client_order (account_id, client_order_id),
                INDEX paper_open_order (status, account_id, created_at),
                INDEX paper_account_order (account_id, created_at),
                FOREIGN KEY (account_id) REFERENCES paper_account(account_id)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS paper_trade (
                trade_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
                account_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                order_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                inst_id VARCHAR(32) NOT NULL, direction VARCHAR(8) NOT NULL,
                price DECIMAL(36,18) NOT NULL, volume DECIMAL(36,18) NOT NULL,
                notional DECIMAL(36,18) NOT NULL, fee DECIMAL(36,18) NOT NULL,
                trade_time TIMESTAMP(6) NOT NULL,
                INDEX paper_account_trade (account_id, trade_time),
                UNIQUE KEY paper_order_fill (order_id),
                FOREIGN KEY (account_id) REFERENCES paper_account(account_id),
                FOREIGN KEY (order_id) REFERENCES paper_order(order_id)
            ) ENGINE=InnoDB
            """);
    }
}
