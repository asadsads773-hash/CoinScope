CREATE TABLE IF NOT EXISTS quant_oos_task (
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    owner_account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_by VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    plan_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    holdout_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    template_id VARCHAR(64) NOT NULL,
    inst_id VARCHAR(64) NOT NULL,
    bar VARCHAR(8) NOT NULL,
    plan_json LONGTEXT NOT NULL,
    status VARCHAR(32) NOT NULL,
    enabled TINYINT(1) NOT NULL,
    latest_version INT NULL,
    failure_reason VARCHAR(1000) NULL,
    created_at_ms BIGINT NOT NULL,
    updated_at_ms BIGINT NOT NULL,
    disabled_at_ms BIGINT NULL,
    PRIMARY KEY (task_id),
    UNIQUE KEY quant_oos_owner_idempotency (owner_account_id, idempotency_key),
    INDEX quant_oos_owner_created (owner_account_id, created_at_ms)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS quant_oos_version (
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version_number INT NOT NULL,
    version_key VARCHAR(64) NULL,
    status VARCHAR(32) NOT NULL,
    candidate_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    parameter_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    input_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    parameters_json LONGTEXT NULL,
    result_json LONGTEXT NULL,
    result_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    execution_lock_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    failure_reason VARCHAR(1000) NULL,
    created_at_ms BIGINT NOT NULL,
    updated_at_ms BIGINT NOT NULL,
    PRIMARY KEY (task_id, version_number)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS quant_oos_holdout_claim (
    holdout_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    dataset VARCHAR(128) NOT NULL,
    inst_id VARCHAR(64) NOT NULL,
    bar VARCHAR(8) NOT NULL,
    interval_ms BIGINT NOT NULL,
    observation_type VARCHAR(32) NOT NULL,
    window_start_ms BIGINT NOT NULL,
    window_end_ms BIGINT NOT NULL,
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version_number INT NOT NULL,
    execution_lock_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    claim_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(32) NOT NULL,
    input_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    result_json LONGTEXT NULL,
    result_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    failure_reason VARCHAR(1000) NULL,
    claimed_at_ms BIGINT NOT NULL,
    completed_at_ms BIGINT NULL,
    fingerprint CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    opened_at_ms BIGINT NULL,
    lease_expires_at_ms BIGINT NULL,
    attempt_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    last_disposition VARCHAR(48) NULL,
    updated_at_ms BIGINT NULL,
    PRIMARY KEY (holdout_key),
    INDEX quant_oos_claim_fingerprint (fingerprint),
    INDEX quant_oos_claim_task (task_id, version_number)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS quant_oos_holdout_scope (
    scope_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at_ms BIGINT NOT NULL,
    PRIMARY KEY (scope_key)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS quant_oos_view_log (
    id BIGINT NOT NULL AUTO_INCREMENT,
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    event_type VARCHAR(48) NOT NULL,
    actor VARCHAR(128) NOT NULL,
    version_number INT NULL,
    occurred_at_ms BIGINT NOT NULL,
    detail_json LONGTEXT NULL,
    PRIMARY KEY (id),
    INDEX quant_oos_event_task (task_id, id)
) ENGINE=InnoDB;
