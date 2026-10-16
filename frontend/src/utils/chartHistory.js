export const historyRanges = [
  { value: '1D', label: '1天', intervalLabel: '5分钟', bar: '5m', intervalMillis: 300_000, days: 1 },
  { value: '1W', label: '1周', intervalLabel: '1小时', bar: '1H', intervalMillis: 3_600_000, days: 7 },
  { value: '1M', label: '1个月', intervalLabel: '4小时', bar: '4H', intervalMillis: 14_400_000, months: 1 },
  { value: '3M', label: '3个月', intervalLabel: '日线', bar: '1D', intervalMillis: 86_400_000, months: 3 },
  { value: '1Y', label: '1年', intervalLabel: '日线', bar: '1D', intervalMillis: 86_400_000, months: 12 },
]

const MARKET_OFFSET = 8 * 3_600_000

export function historyWindowStart(value, now = Date.now()) {
  const selection = historyRanges.find(item => item.value === value)
  if (!selection) return null
  let start = now - (selection.days || 0) * 86_400_000
  if (selection.months) {
    // Calendar subtraction in UTC+8, clamping dates such as March 31 to February 28.
    const date = new Date(now + MARKET_OFFSET)
    const day = date.getUTCDate()
    date.setUTCDate(1)
    date.setUTCMonth(date.getUTCMonth() - selection.months)
    const lastDay = new Date(Date.UTC(date.getUTCFullYear(), date.getUTCMonth() + 1, 0)).getUTCDate()
    date.setUTCDate(Math.min(day, lastDay))
    start = date.getTime() - MARKET_OFFSET
  }
  return Math.floor((start + MARKET_OFFSET) / selection.intervalMillis) * selection.intervalMillis - MARKET_OFFSET
}

export function defaultChartZoomStart(candles, value, now = Date.now()) {
  const total = candles.length
  if (total <= 1) return 0
  const start = historyWindowStart(value, now)
  const firstIndex = start == null ? Math.max(0, total - 100)
    : candles.findIndex(item => Date.parse(item.datetime) >= start)
  if (firstIndex < 0) return 100
  return firstIndex / (total - 1) * 100
}

export function zoomAfterPrepending(zoom, oldLength, newLength, panBars = 0) {
  const oldSpan = Math.max(0, oldLength - 1)
  const newSpan = Math.max(1, newLength - 1)
  const added = Math.max(0, newLength - oldLength)
  const startIndex = zoom.start / 100 * oldSpan + added
  const endIndex = zoom.end / 100 * oldSpan + added
  const movement = Math.min(Math.max(0, panBars), startIndex)
  return {
    zoom: { start: (startIndex - movement) / newSpan * 100, end: (endIndex - movement) / newSpan * 100 },
    remainingPan: Math.max(0, panBars - movement),
  }
}

export function historyPanBeyondStart(zoom, length, delta, plotWidth) {
  if (!Number.isFinite(delta) || delta <= 0 || !Number.isFinite(plotWidth) || plotWidth <= 0) return 0
  const totalSpan = Math.max(1, length - 1)
  const visibleSpan = Math.max(1, (zoom.end - zoom.start) / 100 * totalSpan)
  const startIndex = zoom.start / 100 * totalSpan
  return Math.max(0, delta / plotWidth * visibleSpan - startIndex)
}
