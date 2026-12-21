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
        || Object.entries(values).some(([key,value]) => !/^[a-zA-Z][a-zA-Z0-9_]*$/.test(key)
          || ['constructor','prototype'].includes(key)
          || (typeof value !== 'boolean' && !Number.isFinite(value)))) return null
    const unit = typeof query.unitVolume === 'string' ? Number(query.unitVolume) : 0
    const notional = typeof query.unitNotionalUsdt === 'string' ? Number(query.unitNotionalUsdt) : 0
    return { templateId, instId, bar, parameters: values, ...(unit > 0 && unit <= 100 ? { unitVolume: unit } : {}),
      ...(notional >= 0.00000001 && notional <= 100000000 ? { unitNotionalUsdt: notional } : {}) }
  } catch {
    return null
  }
}

// Only transfer the strategy definition. Each venue owns its sizing, leverage and orders.
export function executionLink(selection, real = false) {
  const { templateId, instId, bar, parameters } = selection
  const query = quantSelectionQuery({ templateId, instId, bar, parameters })
  if (templateId === 'test-strategy' || !parameters || !readQuantSelection(query)) return null
  return { name: real ? 'quant-real' : 'quant-strategies', hash: '#strategy-setup', query }
}

export function reviewedDemo(session, template, connection, reconciliation) {
  if (!session || !template || template.id !== session.templateId || template.paperOnly
      || template.id === 'test-strategy' || connection?.environment !== 'DEMO'
      || !connection.connected || session.status !== 'STOPPED'
      || reconciliation?.status !== 'MATCHED' || reconciliation.actualNetContracts !== 0
      || reconciliation.sessionManagedNetContracts !== 0 || !Array.isArray(session.orders)) return false
  const fills = session.orders.filter(order => Number.isFinite(order.traded) && order.traded > 0)
  const offsets = fills.map(order => {
    if (order.posSide === 'net' && order.offset === 'NONE' && typeof order.reduceOnly === 'boolean')
      return order.reduceOnly ? 'CLOSE' : 'OPEN'
    return order.offset
  })
  return session.orders.every(order => ['ALLTRADED','CANCELLED','REJECTED'].includes(order.status))
    && offsets.includes('OPEN') && offsets.includes('CLOSE')
}
