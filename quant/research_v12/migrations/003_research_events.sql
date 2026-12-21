CREATE TABLE IF NOT EXISTS research_events (
  job_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  seq BIGINT UNSIGNED NOT NULL,
  event_type VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  attempt_no INT UNSIGNED NOT NULL,
  progress TINYINT UNSIGNED NOT NULL,
  payload JSON NOT NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (job_id, seq),
  KEY ix_research_events_type_time (event_type, created_at),
  CONSTRAINT fk_research_events_job FOREIGN KEY (job_id) REFERENCES research_jobs (job_id),
  CONSTRAINT chk_research_events_progress CHECK (progress <= 100)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
