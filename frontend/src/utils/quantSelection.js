import { quantBars } from './quantBacktest.js'

export function quantSelectionQuery({ templateId, instId, bar, parameters, unitVolume, unitNotionalUsdt }) {
  return { templateId, instId, bar, parameters: JSON.stringify(parameters || {}),
    ...(unitVolume == null ? {} : { unitVolume: String(unitVolume) }),
    ...(unitNotionalUsdt == null ? {} : { unitNotionalUsdt: String(unitNotionalUsdt) }) }
}

export function readQuantSelection(query) {
  const { templateId, instId, bar, parameters } = query
  if (typeof templateId !== 'string' || !/^[a-z][a-z0-9-]{0,63}$/.test(templateId)
      || typeof instId !== 'string' || !/^[A-Z0-9]{1,20}-USDT-SWAP$/.test(instId)
      || !quantBars.some(item => item.value === bar)
      || typeof parameters !== 'string' || parameters.length > 2000) return null
  try {
    const values = JSON.parse(parameters)
    if (!values || typeof values !== 'object' || Array.isArray(values)
        || Object.keys(values).length > 16
        || Object.values(values).some(value => typeof value !== 'number' || !Number.isFinite(value))) return null
    const unit = typeof query.unitVolume === 'string' ? Number(query.unitVolume) : 0
    const notional = typeof query.unitNotionalUsdt === 'string' ? Number(query.unitNotionalUsdt) : 0
    return { templateId, instId, bar, parameters: values, ...(unit > 0 && unit <= 100 ? { unitVolume: unit } : {}),
      ...(notional >= 0.00000001 && notional <= 100000000 ? { unitNotionalUsdt: notional } : {}) }
  } catch {
    return null
  }
}
