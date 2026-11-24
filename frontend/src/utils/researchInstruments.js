import { instrumentVariants, isValidInstrument, normalizeInstId } from './instruments.js'

export function isResearchInstrument(value) {
  return typeof value === 'string' && isValidInstrument(value) && /^[A-Z0-9]{2,16}-USDT-SWAP$/.test(value)
}

function researchFavourites(savedIds) {
  const favourites = new Map()
  for (const rawId of savedIds) {
    const source = normalizeInstId(rawId)
    if (!isValidInstrument(source)) continue
    const target = instrumentVariants(source).swap
    if (!isResearchInstrument(target)) continue
    const sources = favourites.get(target) || new Set()
    sources.add(source)
    favourites.set(target, sources)
  }
  return favourites
}

export function researchInstrumentCandidates(savedIds = []) {
  return [...researchFavourites(savedIds).keys()]
}

// Only favourites with a confirmed live USDT perpetual become selectable.
export function researchInstrumentOptions(savedIds = [], availability = {}) {
  return [...researchFavourites(savedIds)].flatMap(([instId, sources]) => {
    if (availability[instId] !== 'available') return []
    const mappedFromSpot = !sources.has(instId)
    return [{ instId, mappedFromSpot,
      label: `${instId.split('-')[0]} · 永续 · 自选${mappedFromSpot ? '（现货对应）' : ''}` }]
  })
}
