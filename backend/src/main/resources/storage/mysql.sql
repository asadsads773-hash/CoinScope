-- Managed by MarketStorageSchema, not by Hibernate. All timestamps are UTC epoch milliseconds.
CREATE TABLE IF NOT EXISTS market_storage_migration (
  name VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  completed_at DATETIME(3) NOT NULL,
  row_count BIGINT UNSIGNED NOT NULL
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS market_instrument (
  instrument_id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
  venue VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  external_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  market_type VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  base_asset VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  quote_asset VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  shard_id SMALLINT UNSIGNED NOT NULL DEFAULT 0,
  active BOOLEAN NOT NULL DEFAULT TRUE,
  UNIQUE KEY uq_venue_code (venue, external_code)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS market_interval (
  interval_id SMALLINT UNSIGNED PRIMARY KEY,
  code VARCHAR(12) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
  duration_seconds INT UNSIGNED NULL,
  calendar_months TINYINT UNSIGNED NULL,
  boundary_timezone VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL
) ENGINE=InnoDB;

-- One revision allocator per MySQL shard; never reset this counter on restart or retention.
CREATE TABLE IF NOT EXISTS market_storage_sequence (
  id TINYINT PRIMARY KEY,
  revision BIGINT UNSIGNED NOT NULL
) ENGINE=InnoDB;
INSERT IGNORE INTO market_storage_sequence VALUES (1, 1);

CREATE TABLE IF NOT EXISTS market_candle_hot (
  instrument_id BIGINT UNSIGNED NOT NULL,
  interval_id SMALLINT UNSIGNED NOT NULL,
  price_basis TINYINT UNSIGNED NOT NULL DEFAULT 0,
  open_time BIGINT NOT NULL,
  open_price DECIMAL(36,18) NOT NULL,
  high_price DECIMAL(36,18) NOT NULL,
  low_price DECIMAL(36,18) NOT NULL,
  close_price DECIMAL(36,18) NOT NULL,
  volume DECIMAL(36,18) NULL,
  quote_volume DECIMAL(36,18) NULL,
  state TINYINT UNSIGNED NOT NULL COMMENT '0 unknown, 1 provisional, 2 final',
  source TINYINT UNSIGNED NOT NULL COMMENT '0 legacy, 1 REST, 2 browser WebSocket',
  received_at BIGINT NULL,
  version BIGINT UNSIGNED NOT NULL,
  PRIMARY KEY (instrument_id, interval_id, price_basis, open_time)
) ENGINE=InnoDB PARTITION BY RANGE (open_time) (
  __PARTITIONS__
);

-- Coalesce pending revisions by candle key. The payload and hot row commit atomically.
CREATE TABLE IF NOT EXISTS market_candle_outbox (
  instrument_id BIGINT UNSIGNED NOT NULL,
  interval_id SMALLINT UNSIGNED NOT NULL,
  price_basis TINYINT UNSIGNED NOT NULL DEFAULT 0,
  open_time BIGINT NOT NULL,
  open_price DECIMAL(36,18) NOT NULL,
  high_price DECIMAL(36,18) NOT NULL,
  low_price DECIMAL(36,18) NOT NULL,
  close_price DECIMAL(36,18) NOT NULL,
  volume DECIMAL(36,18) NULL,
  quote_volume DECIMAL(36,18) NULL,
  state TINYINT UNSIGNED NOT NULL,
  source TINYINT UNSIGNED NOT NULL,
  received_at BIGINT NULL,
  version BIGINT UNSIGNED NOT NULL,
  queued_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (instrument_id, interval_id, price_basis, open_time),
  KEY idx_archive_queue (queued_at)
) ENGINE=InnoDB;
