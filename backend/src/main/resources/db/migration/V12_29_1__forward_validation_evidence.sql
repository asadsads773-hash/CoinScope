ALTER TABLE quant_live_order ADD COLUMN lifecycle_version_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NULL;
ALTER TABLE quant_live_order ADD COLUMN lifecycle_strategy_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL;
ALTER TABLE quant_live_order ADD COLUMN lifecycle_content_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL;
ALTER TABLE quant_live_order ADD COLUMN lifecycle_bound_at_ms BIGINT NULL;

ALTER TABLE quant_real_order ADD COLUMN lifecycle_version_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NULL;
ALTER TABLE quant_real_order ADD COLUMN lifecycle_strategy_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL;
ALTER TABLE quant_real_order ADD COLUMN lifecycle_content_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL;
ALTER TABLE quant_real_order ADD COLUMN lifecycle_bound_at_ms BIGINT NULL;

ALTER TABLE quant_forward_observation ADD COLUMN strategy_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL;
ALTER TABLE quant_forward_observation ADD COLUMN content_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL;
ALTER TABLE quant_forward_observation ADD COLUMN lifecycle_bound_at_ms BIGINT NULL;
ALTER TABLE quant_forward_observation ADD COLUMN evidence_model_version VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NULL;
ALTER TABLE quant_forward_observation ADD COLUMN last_sampled_at TIMESTAMP(6) NULL;
ALTER TABLE quant_forward_observation ADD COLUMN last_sampling_key VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NULL;
ALTER TABLE quant_forward_observation ADD COLUMN sampling_attempts INT NULL;

ALTER TABLE quant_forward_observation_sample ADD COLUMN sampling_key VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NULL;
ALTER TABLE quant_forward_observation_sample ADD COLUMN baseline_frozen_at TIMESTAMP(6) NULL;
ALTER TABLE quant_forward_observation_sample ADD COLUMN event_count INT NULL;
ALTER TABLE quant_forward_observation_sample ADD COLUMN event_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL;
ALTER TABLE quant_forward_observation_sample ADD COLUMN fill_count INT NULL;
ALTER TABLE quant_forward_observation_sample ADD COLUMN fill_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL;
ALTER TABLE quant_forward_observation_sample ADD COLUMN bill_count INT NULL;
ALTER TABLE quant_forward_observation_sample ADD COLUMN bill_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL;
ALTER TABLE quant_forward_observation_sample ADD COLUMN fill_scan_complete BOOLEAN NULL;
ALTER TABLE quant_forward_observation_sample ADD COLUMN evidence_model_version VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NULL;

CREATE UNIQUE INDEX quant_forward_observation_sampling_key
    ON quant_forward_observation_sample (observation_id, sampling_key);

CREATE INDEX quant_forward_observation_due
    ON quant_forward_observation (environment, account_id, last_sampled_at, observation_id);

CREATE TABLE IF NOT EXISTS quant_forward_baseline (
    observation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    frozen_at TIMESTAMP(6) NOT NULL,
    position_count INT NOT NULL,
    position_qty DECIMAL(38,18) NOT NULL,
    position_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    position_json LONGTEXT NOT NULL,
    order_count INT NOT NULL,
    order_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    pending_order_count INT NOT NULL,
    pending_order_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    pending_order_json LONGTEXT NOT NULL,
    ledger_status VARCHAR(16) NOT NULL,
    ledger_covered_from TIMESTAMP(6) NULL,
    ledger_covered_to TIMESTAMP(6) NULL,
    ledger_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (observation_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS quant_forward_fill (
    environment VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    inst_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    exchange_trade_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    bill_id VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NULL,
    order_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    client_order_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    side VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    pos_side VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    fill_size DECIMAL(38,18) NOT NULL,
    fill_price DECIMAL(38,18) NOT NULL,
    fee DECIMAL(38,18) NOT NULL,
    fee_ccy VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    realized_pnl DECIMAL(38,18) NOT NULL,
    fill_at TIMESTAMP(6) NOT NULL,
    raw_json LONGTEXT NOT NULL,
    evidence_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (environment, account_id, inst_id, exchange_trade_id),
    INDEX quant_forward_fill_order (environment, account_id, order_id, fill_at),
    INDEX quant_forward_fill_time (environment, account_id, fill_at, inst_id)
) ENGINE=InnoDB;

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
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS quant_forward_sealed_result (
    result_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    observation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    cutoff_at TIMESTAMP(6) NOT NULL,
    required_end_at TIMESTAMP(6) NOT NULL,
    model_version VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    criteria_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    baseline_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    event_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    order_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    fill_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    bill_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    conclusion VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    net_profit_usdt DECIMAL(38,18) NOT NULL,
    fees_usdt DECIMAL(38,18) NOT NULL,
    funding_usdt DECIMAL(38,18) NOT NULL,
    closed_trade_count INT NOT NULL,
    evidence_json LONGTEXT NOT NULL,
    sealed_at TIMESTAMP(6) NOT NULL,
    sealed_by VARCHAR(128) NOT NULL,
    PRIMARY KEY (result_id),
    UNIQUE KEY quant_forward_sealed_observation (observation_id),
    INDEX quant_forward_sealed_at (cutoff_at, result_id)
) ENGINE=InnoDB;
