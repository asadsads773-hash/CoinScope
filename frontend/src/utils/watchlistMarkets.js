import { instrumentVariants, isValidInstrument, normalizeInstId } from './instruments.js'

export function watchlistMarketInstId(rawInstId, marketType) {
  const instId = normalizeInstId(rawInstId)
  if (!isValidInstrument(instId) || !['spot', 'swap'].includes(marketType)) return null
  const target = instrumentVariants(instId)[marketType]
  return target && isValidInstrument(target) ? target : null
}

// Each saved instrument belongs to its own market. Switching tabs only filters
// these exact IDs; it never creates or merges the spot/perpetual counterpart.
export function watchlistMarketRows(savedIds, marketType) {
  const rows = new Map()
  if (!['spot', 'swap'].includes(marketType)) return { rows: [], unavailable: [] }
  for (const rawId of savedIds) {
    if (typeof rawId !== 'string') continue
    const instId = normalizeInstId(rawId)
    if (!isValidInstrument(instId) || instId.endsWith('-SWAP') !== (marketType === 'swap')) continue
    rows.set(instId, { instId, sourceIds: [instId] })
  }
  return { rows: [...rows.values()], unavailable: [] }
}
