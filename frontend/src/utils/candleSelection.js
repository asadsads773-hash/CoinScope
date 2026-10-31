const intervals = {
  '1m': 60_000,
  '5m': 300_000,
  '15m': 900_000,
  '1H': 3_600_000,
  '4H': 14_400_000,
  '1D': 86_400_000,
  '1W': 604_800_000,
}

// Chart timestamps describe the start of a candle; research uses its close.
export function candleAnalysisSelection(event, candles, bar, now = Date.now()) {
  if (event?.seriesId !== 'market-candles' || !Number.isInteger(event.dataIndex)
      || event.dataIndex < 0 || !intervals[bar]) return null
  const candle = candles[event.dataIndex]
  if (!candle || candle.confirmed !== true || candle.provisional) return null
  const openedAt = Date.parse(candle.datetime)
  const closedAt = openedAt + intervals[bar]
  if (!Number.isFinite(openedAt) || !Number.isFinite(now) || closedAt > now) return null
  return { bar, asOf: new Date(closedAt).toISOString() }
}
