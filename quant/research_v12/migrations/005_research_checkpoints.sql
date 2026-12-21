CREATE TABLE IF NOT EXISTS research_checkpoints (
  job_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  checkpoint_no INT UNSIGNED NOT NULL,
  attempt_no INT UNSIGNED NOT NULL,
  checkpoint_schema_version VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  input_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  algorithm_version VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  payload JSON NOT NULL,
  canonical_payload LONGTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  progress TINYINT UNSIGNED NOT NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (job_id, checkpoint_no),
  CONSTRAINT fk_research_checkpoints_job FOREIGN KEY (job_id) REFERENCES research_jobs (job_id),
  CONSTRAINT chk_research_checkpoints_progress CHECK (progress <= 100)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
