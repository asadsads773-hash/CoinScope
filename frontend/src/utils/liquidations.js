const supported = new Set(['BTC-USDT-SWAP', 'ETH-USDT-SWAP'])
export const LIQUIDATION_WINDOW_MS = 15 * 60_000

// Public pushes are samples and can arrive out of order. Never sum them into a market total.
export function parseLiquidations(message, instId, now = Date.now()) {
  if (!supported.has(instId) || message?.arg?.channel !== 'liquidation-orders'
    || message.arg.instType !== 'SWAP' || !Array.isArray(message.data)) return []
  const result = []
  for (const item of message.data) {
    if (item.instId !== instId || item.instType !== 'SWAP' || !Array.isArray(item.details)) continue
    for (const detail of item.details) {
      const numeric = value => (typeof value === 'number' || typeof value === 'string' && value.trim() !== '')
        && Number.isFinite(Number(value))
      if (!['buy', 'sell'].includes(detail.side) || !['long', 'short', 'net'].includes(detail.posSide)
        || !numeric(detail.sz) || Number(detail.sz) <= 0 || !numeric(detail.bkPx) || Number(detail.bkPx) <= 0
        || !numeric(detail.ts) || !Number.isSafeInteger(Number(detail.ts))) continue
      const timestamp = Number(detail.ts)
      if (timestamp < now - LIQUIDATION_WINDOW_MS || timestamp > now + 5000) continue
      const contracts = Number(detail.sz)
      const markPrice = Number(detail.bkPx)
      result.push({
        key: [instId, timestamp, detail.side, detail.posSide, contracts, markPrice].join('|'),
        instId, timestamp, updatedAt: new Date(timestamp).toISOString(), contracts, markPrice,
        side: detail.side, positionSide: detail.posSide,
        liquidatedSide: detail.posSide === 'net' ? (detail.side === 'sell' ? 'long' : 'short') : detail.posSide,
      })
    }
  }
  return result
}

export function mergeLiquidations(previous, incoming, now = Date.now()) {
  const rows = new Map()
  for (const row of [...previous, ...incoming]) {
    if (row.timestamp >= now - LIQUIDATION_WINDOW_MS && row.timestamp <= now + 5000) rows.set(row.key, row)
  }
  return [...rows.values()].sort((a, b) => b.timestamp - a.timestamp || a.key.localeCompare(b.key)).slice(0, 50)
}

export function liquidationSocketUrl(path, location) {
  if (/^wss?:\/\//i.test(path)) return path
  return `${location.protocol === 'https:' ? 'wss:' : 'ws:'}//${location.host}${path.startsWith('/') ? path : `/${path}`}`
}
