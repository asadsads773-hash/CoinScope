export const quantMetricFeeds = Object.freeze({
  openInterest: { path: 'open-interest', label: '未平仓合约量', refreshMs: 10000 },
  funding: { path: 'funding-rate', label: '资金费率', refreshMs: 30000 },
  orderFlow: { path: 'order-flow', label: '主动买卖与累计成交量差', refreshMs: 60000 },
  longShort: { path: 'long-short-ratio', label: '多空持仓人数比', refreshMs: 60000 },
  basis: { path: 'basis', label: '现货与永续基差', refreshMs: 10000 },
  orderBook: { path: 'order-book-imbalance', label: '订单簿不平衡', refreshMs: 10000 },
  volume: { path: 'volume', label: '成交量与成交额', refreshMs: 60000 },
  options: { path: 'options-metrics', label: '期权指标', refreshMs: 60000 },
})

const numeric = (value, minimum = 0, maximum = Infinity) => typeof value === 'number' && Number.isFinite(value) && value >= minimum && value <= maximum
const optionalNumeric = (value, minimum = 0, maximum = Infinity) => value === null || numeric(value, minimum, maximum)
const timestamp = value => typeof value === 'string' && Number.isFinite(Date.parse(value))
const almostEqual = (a, b) => Math.abs(a - b) <= 1e-8 * Math.max(1, Math.abs(a), Math.abs(b))

// Research data are available for BTC / ETH; contract-only feeds stay scoped to the related perpetual.
export function quantMetricInstId(key, instId) {
  const match = /^(BTC|ETH)-USDT(-SWAP)?$/.exec(instId || '')
  return match ? key === 'orderFlow' ? instId : `${match[1]}-USDT-SWAP` : null
}

export function quantMetricTimestamp(key, snapshot) {
  return key === 'funding' ? snapshot?.datetime : snapshot?.updatedAt
}

export function orderFlowCoverage(snapshot) {
  const available = snapshot?.availableBuckets ?? snapshot?.points?.length ?? 0
  return { available, expected: snapshot?.expectedBuckets ?? available, missing: snapshot?.missingBuckets ?? 0, complete: snapshot?.complete !== false }
}

export function quantMetricError(key, failure) {
  const message = failure?.response?.data?.detail || failure?.message || ''
  if (key === 'orderFlow' && /缺.*桶|桶.*缺|不连续|连续.*缺口/.test(message)) return '主动成交窗口存在缺桶，暂不能计算连续 CVD。刷新后重试；缺失桶不会按 0 补齐。'
  return /[\u4e00-\u9fff]/.test(message) ? String(message).replace(/okx/gi, '行情源') : `${quantMetricFeeds[key].label}暂时无法读取，请重试。`
}

export function validQuantMetric(key, snapshot, instId) {
  if (!snapshot || snapshot.instId !== instId || !timestamp(quantMetricTimestamp(key, snapshot))) return false
  if (key === 'funding') return numeric(snapshot.fundingRate, -Infinity) && (snapshot.settlementRate == null || numeric(snapshot.settlementRate, -Infinity)) && [snapshot.fundingTime, snapshot.nextFundingTime].every(value => value == null || timestamp(value)) && typeof snapshot.stale === 'boolean' && (snapshot.warning == null || typeof snapshot.warning === 'string')
  if (snapshot.source !== 'OKX') return false
  const coin = instId.split('-')[0]
  switch (key) {
    case 'openInterest':
      return snapshot.coinSymbol === coin && ['contracts', 'coinVolume', 'usdValue'].every(field => optionalNumeric(snapshot[field]))
    case 'orderFlow': {
      if (snapshot.coinSymbol !== coin || snapshot.unit !== coin || snapshot.marketType !== (instId.endsWith('-SWAP') ? 'CONTRACTS' : 'SPOT') || snapshot.period !== '5m' || typeof snapshot.scope !== 'string' || !timestamp(snapshot.windowStart) || !timestamp(snapshot.windowEnd) || Date.parse(snapshot.windowEnd) <= Date.parse(snapshot.windowStart) || !numeric(snapshot.buyVolume) || !numeric(snapshot.sellVolume) || !numeric(snapshot.delta, -Infinity) || !numeric(snapshot.cvd, -Infinity) || !Array.isArray(snapshot.points) || !snapshot.points.length || !(snapshot.warning == null || typeof snapshot.warning === 'string')) return false
      const coverageFields = ['expectedBuckets', 'availableBuckets', 'complete', 'missingBuckets']
      if (coverageFields.some(field => snapshot[field] != null)) {
        const coverage = orderFlowCoverage(snapshot)
        if (!Number.isInteger(snapshot.expectedBuckets) || snapshot.expectedBuckets < 1 || snapshot.expectedBuckets > 100 || !Number.isInteger(snapshot.availableBuckets) || snapshot.availableBuckets !== snapshot.points.length || !Number.isInteger(snapshot.missingBuckets) || snapshot.missingBuckets < 0 || snapshot.availableBuckets + snapshot.missingBuckets > snapshot.expectedBuckets || typeof snapshot.complete !== 'boolean' || coverage.complete && (coverage.available !== coverage.expected || coverage.missing !== 0)) return false
      }
      let buy = 0, sell = 0, cvd = 0, previous = -Infinity
      for (const point of snapshot.points) {
        const time = Date.parse(point.timestamp)
        if (!timestamp(point.timestamp) || time <= previous || Number.isFinite(previous) && time - previous !== 300000 || time < Date.parse(snapshot.windowStart) || time >= Date.parse(snapshot.windowEnd) || !numeric(point.buyVolume) || !numeric(point.sellVolume) || !numeric(point.delta, -Infinity) || !numeric(point.cvd, -Infinity) || !almostEqual(point.delta, point.buyVolume - point.sellVolume)) return false
        buy += point.buyVolume; sell += point.sellVolume; cvd += point.delta; previous = time
        if (!almostEqual(point.cvd, cvd)) return false
      }
      return Date.parse(snapshot.windowStart) === Date.parse(snapshot.points[0].timestamp) && Date.parse(snapshot.windowEnd) === previous + 300000 && almostEqual(snapshot.buyVolume, buy) && almostEqual(snapshot.sellVolume, sell) && almostEqual(snapshot.delta, buy - sell) && almostEqual(snapshot.cvd, cvd)
    }
    case 'longShort':
      return snapshot.coinSymbol === coin && snapshot.period === '5m' && numeric(snapshot.ratio)
    case 'basis':
      return snapshot.spotInstId === `${coin}-USDT` && numeric(snapshot.spotPrice, Number.MIN_VALUE) && numeric(snapshot.swapPrice, Number.MIN_VALUE) && numeric(snapshot.basis, -Infinity) && numeric(snapshot.basisPercent, -Infinity)
    case 'orderBook':
      return snapshot.depth === 20 && numeric(snapshot.bidSize) && numeric(snapshot.askSize) && snapshot.bidSize + snapshot.askSize > 0 && numeric(snapshot.imbalance, -1, 1)
    case 'volume':
      return snapshot.coinSymbol === coin && snapshot.quoteCcy === 'USDT' && optionalNumeric(snapshot.contracts24h) && optionalNumeric(snapshot.coinVolume24h) && optionalNumeric(snapshot.turnover24h) && typeof snapshot.turnoverComplete === 'boolean' && typeof snapshot.turnoverStale === 'boolean' && (!snapshot.turnoverComplete || snapshot.turnover24h !== null) && (snapshot.warning === null || typeof snapshot.warning === 'string')
    case 'options': {
      const option = (value, side) => value === null || (typeof value?.instId === 'string' && value.instId.startsWith(`${coin}-USD-`) && value.instId.endsWith(`-${side}`) && ['markIv', 'bidIv', 'askIv', 'contracts'].every(field => optionalNumeric(value[field])))
      return snapshot.coinSymbol === coin && snapshot.instFamily === `${coin}-USD` && Number.isInteger(snapshot.totalInstrumentCount) && snapshot.totalInstrumentCount >= 0 && ['totalContracts', 'totalCoinVolume', 'totalUsdValue', 'referenceStrike', 'underlyingPrice'].every(field => optionalNumeric(snapshot[field])) && (snapshot.referenceExpiry === null || Number.isFinite(Date.parse(snapshot.referenceExpiry))) && option(snapshot.call, 'C') && option(snapshot.put, 'P') && (snapshot.warning === null || typeof snapshot.warning === 'string')
    }
    default: return false
  }
}

export function metricNumber(value, decimals = 2) {
  return typeof value === 'number' && Number.isFinite(value) ? value.toLocaleString('en-US', { minimumFractionDigits: decimals, maximumFractionDigits: decimals }) : '—'
}

export function metricQuantity(value) {
  return metricNumber(value, 8).replace(/(\.\d*?)0+$/, '$1').replace(/\.$/, '')
}

export function metricSigned(value, decimals = 2) {
  return typeof value === 'number' && Number.isFinite(value) ? `${value > 0 ? '+' : ''}${metricNumber(value, decimals)}` : '—'
}

export function metricIv(value) {
  return typeof value === 'number' && Number.isFinite(value) ? `${metricNumber(value * 100)}%` : '—'
}

export function metricTime(value) {
  const parsed = Date.parse(value)
  return Number.isFinite(parsed) ? new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' }).format(parsed) : '—'
}

export function metricExpiry(value) {
  const parsed = Date.parse(value)
  return Number.isFinite(parsed) ? new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit' }).format(parsed) : '—'
}
