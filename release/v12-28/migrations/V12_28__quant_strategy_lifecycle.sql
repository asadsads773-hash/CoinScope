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
) ENGINE=InnoDB;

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
) ENGINE=InnoDB;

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
) ENGINE=InnoDB;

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
) ENGINE=InnoDB;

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
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS quant_strategy_lifecycle_session (
    environment VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    bound_by VARCHAR(128) NOT NULL,
    bound_at_ms BIGINT NOT NULL,
    PRIMARY KEY (environment, session_id),
    INDEX quant_strategy_session_version (version_id, environment)
) ENGINE=InnoDB;
