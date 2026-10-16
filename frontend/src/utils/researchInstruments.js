import { instrumentVariants, isValidInstrument, normalizeInstId } from './instruments.js'

export const defaultResearchInstruments = ['BTC-USDT-SWAP', 'ETH-USDT-SWAP']

export function isResearchInstrument(value) {
  return typeof value === 'string' && isValidInstrument(value) && /^[A-Z0-9]{2,16}-USDT-SWAP$/.test(value)
}

// A spot favourite is a selection shortcut for its perpetual counterpart.
// This list never mutates saved favourites or claims a contract exists.
export function researchInstrumentOptions(savedIds = [], availableIds = [], selectedId = '') {
  const ids = new Set(defaultResearchInstruments)
  const favourites = new Map()
  for (const rawId of savedIds) {
    const source = normalizeInstId(rawId)
    if (!isValidInstrument(source)) continue
    const target = instrumentVariants(source).swap
    if (!isResearchInstrument(target)) continue
    ids.add(target)
    const sources = favourites.get(target) || new Set()
    sources.add(source)
    favourites.set(target, sources)
  }
  for (const id of availableIds) if (isResearchInstrument(id)) ids.add(id)
  if (isResearchInstrument(selectedId)) ids.add(selectedId)
  return [...ids].map(instId => {
    const sources = favourites.get(instId)
    const fromWatchlist = Boolean(sources?.size)
    const mappedFromSpot = fromWatchlist && !sources.has(instId)
    return { instId, fromWatchlist, mappedFromSpot,
      label: `${instId.split('-')[0]} · 永续${fromWatchlist ? ' · 自选' : ''}${mappedFromSpot ? '（现货对应）' : ''}` }
  })
}
