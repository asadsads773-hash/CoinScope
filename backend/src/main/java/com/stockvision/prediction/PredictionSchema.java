package com.stockvision.prediction;

import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Additive research tables, independent of paper and live-trading ledgers. */
@Component
class PredictionSchema {
    private final JdbcTemplate jdbc;
    PredictionSchema(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    @PostConstruct void initialize() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS prediction_strategy (
              id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
              owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
              name VARCHAR(100) NOT NULL, config_json LONGTEXT NOT NULL,
              created_at TIMESTAMP(6) NOT NULL, INDEX prediction_strategy_owner(owner_id,created_at)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS prediction_model (
              id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
              owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
              strategy_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
              result_json LONGTEXT NOT NULL, created_at TIMESTAMP(6) NOT NULL,
              INDEX prediction_model_owner(owner_id,created_at),
              FOREIGN KEY(strategy_id) REFERENCES prediction_strategy(id)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS prediction_record (
              id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
              owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
              strategy_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
              model_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
              result_json LONGTEXT NOT NULL, outcome_json LONGTEXT NOT NULL,
              resolved BOOLEAN NOT NULL DEFAULT FALSE, created_at TIMESTAMP(6) NOT NULL,
              INDEX prediction_record_owner(owner_id,created_at), INDEX prediction_pending(resolved,created_at),
              FOREIGN KEY(strategy_id) REFERENCES prediction_strategy(id),
              FOREIGN KEY(model_id) REFERENCES prediction_model(id)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS prediction_task (
              id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
              owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
              kind VARCHAR(16) NOT NULL, status VARCHAR(16) NOT NULL,
              strategy_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
              input_json LONGTEXT NOT NULL, result_json LONGTEXT NULL, error VARCHAR(500) NULL,
              created_at TIMESTAMP(6) NOT NULL, updated_at TIMESTAMP(6) NOT NULL,
              INDEX prediction_task_owner(owner_id,created_at), INDEX prediction_task_queue(status,created_at)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS prediction_backtest (
              id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
              owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
              strategy_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
              task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
              report_json LONGTEXT NOT NULL, created_at TIMESTAMP(6) NOT NULL,
              INDEX prediction_backtest_owner(owner_id,created_at), UNIQUE KEY prediction_report_task(task_id),
              FOREIGN KEY(strategy_id) REFERENCES prediction_strategy(id)
            ) ENGINE=InnoDB
            """);
    }
}
