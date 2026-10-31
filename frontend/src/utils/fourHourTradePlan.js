const interval = 14400000
const numeric = value => typeof value === 'number' && Number.isFinite(value)
const positive = value => numeric(value) && value > 0
const timestamp = value => typeof value === 'string' && /(?:Z|[+-]\d{2}:\d{2})$/.test(value) && Number.isFinite(Date.parse(value))
const setupKinds = {
  SUPPORT_PULLBACK_LONG: ['LONG', 'PULLBACK'],
  RESISTANCE_PULLBACK_SHORT: ['SHORT', 'PULLBACK'],
  RESISTANCE_BREAKOUT_LONG: ['LONG', 'BREAKOUT'],
  SUPPORT_BREAKOUT_SHORT: ['SHORT', 'BREAKOUT'],
}

/** Reject mixed-timeframe, mixed-cutoff, or malformed price plans before rendering them. */
export function validFourHourTradePlan(plan, snapshot) {
  if (!plan || snapshot.timeframe !== '4H' || plan.timeframe !== '4H'
    || !['READY', 'UNAVAILABLE'].includes(plan.status) || typeof plan.reason !== 'string'
    || !Array.isArray(plan.setups)) return false
  if (plan.status === 'UNAVAILABLE') return plan.setups.length === 0
  if (snapshot.status !== 'READY' || plan.referencePrice !== snapshot.price
    || !timestamp(plan.candleCloseTime) || !timestamp(plan.validUntil)
    || Date.parse(plan.candleCloseTime) !== Date.parse(snapshot.candleCloseTime)
    || Date.parse(plan.validUntil) !== Date.parse(plan.candleCloseTime) + interval
    || ![plan.referencePrice, plan.atr14, plan.support, plan.resistance].every(positive)
    || plan.support >= plan.resistance || !['LONG', 'SHORT', 'WAIT'].includes(plan.preferredDirection)
    || plan.setups.length !== 4 || new Set(plan.setups.map(row => row?.id)).size !== 4) return false
  for (const row of plan.setups) {
    const kind = setupKinds[row?.id]
    if (!kind || row.direction !== kind[0] || row.type !== kind[1]
      || !['WAITING', 'CONFIRMED', 'BLOCKED'].includes(row.status)
      || !['label', 'trigger', 'invalidation'].every(key => typeof row[key] === 'string' && row[key].length > 0)) return false
    const prices = [row.entryLow, row.entryHigh, row.stopLoss, row.target1, row.target2]
    // A blocked, mathematically invalid setup must never expose partial executable prices.
    if (row.status === 'BLOCKED' && prices.every(value => value == null)) continue
    if (!prices.every(positive) || row.entryLow >= row.entryHigh || !positive(row.rewardRisk)) return false
    if (row.direction === 'LONG'
      ? !(row.stopLoss < row.entryLow && row.entryHigh < row.target1 && row.target1 < row.target2)
      : !(row.target2 < row.target1 && row.target1 < row.entryLow && row.entryHigh < row.stopLoss)) return false
    const entry = row.direction === 'LONG' ? row.entryHigh : row.entryLow
    const risk = Math.abs(entry - row.stopLoss), sign = row.direction === 'LONG' ? 1 : -1
    const near = (actual, expected) => Math.abs(actual - expected) <= Math.max(Math.abs(expected) * 1e-9, Number.MIN_VALUE)
    if (!near(row.rewardRisk, 2) || !near(row.target1, entry + sign * risk)
      || !near(row.target2, entry + sign * risk * 2)) return false
    if (row.status === 'CONFIRMED' && (plan.referencePrice < row.entryLow || plan.referencePrice > row.entryHigh)) return false
  }
  const confirmed = new Set(plan.setups.filter(row => row.status === 'CONFIRMED').map(row => row.direction))
  const preferred = confirmed.size === 1 ? [...confirmed][0] : 'WAIT'
  if (plan.preferredDirection !== preferred) return false
  return true
}
