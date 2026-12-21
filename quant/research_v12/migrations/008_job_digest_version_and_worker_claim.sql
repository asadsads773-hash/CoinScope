ALTER TABLE research_jobs
  ADD COLUMN request_digest_version TINYINT UNSIGNED NOT NULL DEFAULT 1
  AFTER request_digest;

ALTER TABLE research_workers
  ADD COLUMN claim_enabled TINYINT(1) NOT NULL DEFAULT 0
  AFTER current_job_id,
  ADD COLUMN last_claim_at DATETIME(6) NULL
  AFTER claim_enabled;
