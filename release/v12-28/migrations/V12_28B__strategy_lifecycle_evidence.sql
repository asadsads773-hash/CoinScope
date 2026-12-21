-- CoinScope V12 item 28A/28B: managed binding metadata, auditable risk boundary,
-- server-side admission evidence and separate manual review records.
-- Existing quant_strategy_lifecycle_session columns are added idempotently by
-- QuantStrategyLifecycleSchema on application startup (MySQL-compatible ALTER).

CREATE TABLE IF NOT EXISTS quant_strategy_risk_boundary (
    boundary_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    environment VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    state VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    effective_revision BIGINT NOT NULL,
    effective_at_ms BIGINT NOT NULL,
    risk_blocked BOOLEAN NOT NULL,
    actor VARCHAR(128) NOT NULL,
    reason VARCHAR(500) NOT NULL,
    status VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    reconciled_at_ms BIGINT NULL,
    details_json LONGTEXT NOT NULL,
    UNIQUE KEY quant_strategy_boundary_revision (version_id, session_id, effective_revision),
    INDEX quant_strategy_boundary_session (environment, session_id, effective_revision)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS quant_strategy_legacy_scope (
    scope_id SMALLINT PRIMARY KEY,
    cutoff_at_ms BIGINT NOT NULL,
    created_at_ms BIGINT NOT NULL,
    description VARCHAR(240) NOT NULL
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS quant_strategy_admission_evidence (
    evidence_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    kind VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_type VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_id VARCHAR(160) NOT NULL,
    source_version VARCHAR(200) NOT NULL,
    account_id VARCHAR(128) NOT NULL,
    session_id VARCHAR(128) NOT NULL,
    template_id VARCHAR(40) NOT NULL,
    inst_id VARCHAR(64) NOT NULL,
    bar VARCHAR(8) NOT NULL,
    parameters_digest VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    strategy_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    data_snapshot_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    data_snapshot_json LONGTEXT NOT NULL,
    verdict VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    issued_at_ms BIGINT NOT NULL,
    expires_at_ms BIGINT NOT NULL,
    payload_json LONGTEXT NOT NULL,
    evidence_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_by VARCHAR(128) NOT NULL,
    created_at_ms BIGINT NOT NULL,
    UNIQUE KEY quant_strategy_evidence_source (version_id, kind, source_type, source_id),
    INDEX quant_strategy_evidence_version (version_id, kind, expires_at_ms)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS quant_strategy_manual_review (
    review_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    expected_revision BIGINT NOT NULL,
    decision VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    reviewer VARCHAR(128) NOT NULL,
    reason VARCHAR(500) NOT NULL,
    confirmed_version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    admission_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    evidence_bundle_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    review_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at_ms BIGINT NOT NULL,
    UNIQUE KEY quant_strategy_review_request (request_id),
    INDEX quant_strategy_review_version (version_id, created_at_ms)
) ENGINE=InnoDB;
