CREATE TABLE IF NOT EXISTS research_workers (
  worker_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  service_version VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  heartbeat_at DATETIME(6) NOT NULL,
  expires_at DATETIME(6) NOT NULL,
  current_job_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (worker_id),
  KEY ix_research_workers_expiry (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
