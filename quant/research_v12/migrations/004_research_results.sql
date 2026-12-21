CREATE TABLE IF NOT EXISTS research_results (
  job_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  terminal_status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  attempt_no INT UNSIGNED NOT NULL,
  input_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  algorithm_version VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  data_quality JSON NOT NULL,
  output JSON NULL,
  canonical_output LONGTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL,
  error_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  error_message VARCHAR(1024) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL,
  output_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (job_id),
  CONSTRAINT fk_research_results_job FOREIGN KEY (job_id) REFERENCES research_jobs (job_id),
  CONSTRAINT chk_research_results_terminal CHECK (terminal_status IN ('SUCCEEDED', 'FAILED', 'CANCELLED')),
  CONSTRAINT chk_research_results_payload CHECK (
    (terminal_status = 'SUCCEEDED' AND output IS NOT NULL AND canonical_output IS NOT NULL
      AND output_digest IS NOT NULL AND error_code IS NULL)
    OR
    (terminal_status IN ('FAILED', 'CANCELLED') AND output IS NULL AND canonical_output IS NULL
      AND output_digest IS NULL AND error_code IS NOT NULL)
  )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
