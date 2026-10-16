const states = ['READY', 'STALE', 'UNAVAILABLE']
const numeric = value => typeof value === 'number' && Number.isFinite(value) && value >= 0
const timestamp = value => typeof value === 'string' && Number.isFinite(Date.parse(value))
const dataDate = value => typeof value === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(value) && Number.isFinite(Date.parse(`${value}T00:00:00Z`)) && new Date(`${value}T00:00:00Z`).toISOString().slice(0, 10) === value

export function advancedMetricSourceUrl(value) {
  try { const url = new URL(value); return url.protocol === 'https:' && ['www.okx.com', 'coinalyze.net', 'www.coinalyze.net', 'docs.glassnode.com', 'askthetape.com', 'www.askthetape.com'].includes(url.hostname) ? url.href : '' }
  catch { return '' }
}

export function validAdvancedMarketMetrics(snapshot, instId) {
  if (!snapshot || snapshot.instId !== instId || snapshot.coinSymbol !== instId.split('-')[0] || !timestamp(snapshot.updatedAt)) return false
  const elr = snapshot.elr, liquidation = snapshot.globalLiquidations
  if (!elr || ![...states, 'REFERENCE'].includes(elr.status) || elr.unit !== 'ratio' || typeof elr.source !== 'string' || typeof elr.scope !== 'string' || !(elr.observedAt == null || timestamp(elr.observedAt)) || !(elr.sourceUpdatedAt == null || timestamp(elr.sourceUpdatedAt))) return false
  if (elr.status === 'UNAVAILABLE' ? elr.value != null || typeof elr.reason !== 'string' : !numeric(elr.value) || !timestamp(elr.observedAt)) return false
  if (elr.source === 'ASKTHETAPE_PUBLIC' && elr.status !== 'UNAVAILABLE') {
    if (!['REFERENCE', 'STALE'].includes(elr.status) || elr.canonicalStatus !== 'UNAVAILABLE' || elr.asset !== 'BTC' || !numeric(elr.openInterestBtc) || !numeric(elr.reserveBtc) || elr.reserveBtc <= 0 || Math.abs(elr.value - elr.openInterestBtc / elr.reserveBtc) > .00001 || !dataDate(elr.dataDate) || !timestamp(elr.asOf) || !timestamp(elr.buildAt) || !advancedMetricSourceUrl(elr.sourceUrl) || typeof elr.venueCoverage !== 'string' || typeof elr.reserveCoverage !== 'string') return false
  } else if (elr.status === 'REFERENCE') return false
  if (!liquidation || !states.includes(liquidation.status) || liquidation.period !== '24h' || liquidation.unit !== 'USD' || liquidation.complete !== false || liquidation.approximated !== true || liquidation.source !== 'COINALYZE_PUBLIC' || typeof liquidation.scope !== 'string' || !advancedMetricSourceUrl(liquidation.sourceUrl) || !(liquidation.sourceUpdatedAt == null || timestamp(liquidation.sourceUpdatedAt))) return false
  const amounts = [liquidation.totalUsd, liquidation.longUsd, liquidation.shortUsd]
  return liquidation.status === 'UNAVAILABLE' ? amounts.every(value => value == null) && typeof liquidation.reason === 'string' : amounts.every(numeric) && timestamp(liquidation.observedAt) && (liquidation.warning == null || typeof liquidation.warning === 'string')
}
