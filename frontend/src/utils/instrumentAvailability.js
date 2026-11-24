import api from './api.js'
import { instrumentVariants, isBareInstrument, isValidInstrument, normalizeInstId } from './instruments.js'

const statuses = new Set(['available', 'missing', 'inactive', 'unavailable'])
const pending = new Map()

export async function fetchInstrumentAvailability(instIds) {
  const ids = [...new Set(instIds.filter(isValidInstrument))].sort()
  if (!ids.length) return {}
  const key = ids.join(',')
  if (!pending.has(key)) {
    const batches = []
    // Read the markets independently so one slow catalog does not consume the
    // entire timeout or make the other market look unavailable.
    for (const swap of [false, true]) {
      const marketIds = ids.filter(id => id.endsWith('-SWAP') === swap)
      for (let offset = 0; offset < marketIds.length; offset += 32) batches.push(marketIds.slice(offset, offset + 32))
    }
    const request = Promise.all(batches.map(async batch => {
      let data
      try {
        ({ data } = await api.get('/crypto/instrument-availability', { params: { instIds: batch.join(',') } }))
      } catch { /* A failed lookup says nothing about whether these markets exist. */ }
      return batch.map(id => [id, statuses.has(data?.[id]) ? data[id] : 'unavailable'])
    })).then(results => Object.fromEntries(results.flat())).finally(() => pending.delete(key))
    pending.set(key, request)
  }
  return pending.get(key)
}

export async function resolveSearchedInstrument(raw) {
  const id = normalizeInstId(raw)
  if (!isValidInstrument(id) || !isBareInstrument(raw)) return id
  const { spot, swap } = instrumentVariants(id)
  const availability = await fetchInstrumentAvailability([spot, swap])
  // Explicit pairs and provider outages must not redirect to another market.
  return availability[spot] === 'missing' && availability[swap] === 'available' ? swap : id
}

export function instrumentTypeOptions(instId, availability) {
  const variants = instrumentVariants(instId)
  return [{ key: 'spot', label: '现货' }, { key: 'swap', label: '永续合约' }]
    .map(option => ({ ...option, instId: variants[option.key] }))
    .filter(option => availability[option.instId] === 'available' ||
      option.instId === instId && availability[option.instId] !== 'missing' && availability[option.instId] !== 'inactive')
}
