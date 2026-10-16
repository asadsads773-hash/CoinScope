-- Local engine. Future production shards use ReplicatedReplacingMergeTree and Distributed.
CREATE TABLE IF NOT EXISTS market_candle_history (
  instrument_id UInt64,
  interval_id UInt16,
  price_basis UInt8,
  open_time Int64,
  open_price Decimal(36,18) CODEC(ZSTD(3)),
  high_price Decimal(36,18) CODEC(ZSTD(3)),
  low_price Decimal(36,18) CODEC(ZSTD(3)),
  close_price Decimal(36,18) CODEC(ZSTD(3)),
  volume Nullable(Decimal(36,18)) CODEC(ZSTD(3)),
  quote_volume Nullable(Decimal(36,18)) CODEC(ZSTD(3)),
  state UInt8,
  source UInt8,
  received_at Nullable(Int64),
  version UInt64
)
ENGINE = ReplacingMergeTree(version)
PARTITION BY toYYYYMM(fromUnixTimestamp64Milli(open_time, 'UTC'))
ORDER BY (instrument_id, interval_id, price_basis, open_time)
SETTINGS index_granularity = 8192;
