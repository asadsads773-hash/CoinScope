-- CoinScope V12 item 18 · income calendar tables (MySQL 8).
-- Apply only in an isolated/approved database. Do not drop these tables during rollback.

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
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS quant_income_sync_state (
    environment VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    phase VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    cursor VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NULL,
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
) ENGINE=InnoDB;
