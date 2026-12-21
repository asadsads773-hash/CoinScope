CREATE TABLE IF NOT EXISTS quant_forward_observation (
    observation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    environment VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    strategy_version_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    template_id VARCHAR(40) NOT NULL,
    strategy_name VARCHAR(80) NOT NULL,
    inst_id VARCHAR(64) NOT NULL,
    bar VARCHAR(8) NOT NULL,
    parameters_digest VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    start_at TIMESTAMP(6) NOT NULL,
    frozen_at TIMESTAMP(6) NOT NULL,
    frozen_by VARCHAR(128) NOT NULL,
    min_duration_days INT NOT NULL,
    min_closed_trades INT NOT NULL,
    min_net_profit_usdt DECIMAL(38,18) NOT NULL,
    max_trading_cost_usdt DECIMAL(38,18) NOT NULL,
    max_realized_drawdown_usdt DECIMAL(38,18) NOT NULL,
    max_evidence_gap_seconds INT NOT NULL,
    criteria_json LONGTEXT NOT NULL,
    criteria_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    baseline_order_count INT NOT NULL,
    baseline_order_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (observation_id),
    UNIQUE KEY quant_forward_observation_identity
        (environment, account_id, session_id, strategy_version_id, start_at),
    INDEX quant_forward_observation_account (environment, account_id, frozen_at)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS quant_forward_observation_sample (
    observation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sampled_at TIMESTAMP(6) NOT NULL,
    session_status VARCHAR(24) NOT NULL,
    session_updated_at TIMESTAMP(6) NULL,
    ledger_status VARCHAR(16) NOT NULL,
    ledger_covered_from TIMESTAMP(6) NULL,
    ledger_covered_to TIMESTAMP(6) NULL,
    strategy_version_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    evidence_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (observation_id, sampled_at),
    INDEX quant_forward_observation_sample_time (observation_id, sampled_at)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS quant_forward_order_version (
    environment VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    client_order_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    strategy_version_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    observed_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (environment, account_id, session_id, client_order_id),
    INDEX quant_forward_order_version_strategy
        (environment, account_id, strategy_version_id, observed_at)
) ENGINE=InnoDB;
