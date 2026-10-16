import { metricNumber, metricTime } from './quantMarketMetrics.js'

export const researchRegimeLabels = { trend: '趋势行情', range: '震荡行情', transition: '过渡行情', unavailable: '数据不足' }
export const researchSignalLabels = { long: '偏多', short: '偏空', flat: '观望', unavailable: '数据不足', unsupported: '当前品种不支持' }
export const researchCheckLabels = { ready: '可用', unavailable: '缺失', stale: '有延迟', unsupported: '当前品种不支持' }
export const researchCheckNames = { candles: '已收盘 K 线', pairedCandles: '配对 K 线', orderFlow: '主动成交', funding: '资金费率' }
export const researchStrategyNames = { 'adx-regime': 'ADX 市场状态', tsmom: '时间序列动量', 'zscore-reversion': 'Z-score 均值回归', supertrend: 'Supertrend', squeeze: '波动挤压突破' }
const finite = value => typeof value === 'number' && Number.isFinite(value)
const optionalNumber = (value, minimum = -Infinity, maximum = Infinity) => value == null || finite(value) && value >= minimum && value <= maximum
const string = value => typeof value === 'string'

export function validStrategyResearch(snapshot, instId, bar) {
  if (!snapshot || snapshot.instId !== instId || snapshot.bar !== bar || !string(snapshot.updatedAt) || !Number.isFinite(Date.parse(snapshot.updatedAt))) return false
  const regime = snapshot.regime
  if (!regime || !Object.hasOwn(researchRegimeLabels, regime.state) || !optionalNumber(regime.adx, 0, 100) || !optionalNumber(regime.plusDi, 0, 100) || !optionalNumber(regime.minusDi, 0, 100) || !(regime.selectedStrategy == null || string(regime.selectedStrategy))) return false
  const signal = (value, mode) => value && string(value.id) && string(value.name) && string(value.detail) && Object.hasOwn(researchSignalLabels, value.signal) && optionalNumber(value.value) && typeof value.dataReady === 'boolean' && value.executionMode === mode && (mode === 'research' ? value.priority === 'P2' : ['P0', 'P1'].includes(value.priority)) && (value.dataReady || value.signal === 'unavailable' || mode === 'research' && value.signal === 'unsupported' && value.value == null) && !(value.signal === 'unsupported' && (mode !== 'research' || value.dataReady))
  if (!Array.isArray(snapshot.signals) || !Object.keys(researchStrategyNames).every(id => snapshot.signals.some(row => row?.id === id)) || !snapshot.signals.every(row => signal(row, 'live')) || new Set(snapshot.signals.map(row => row.id)).size !== snapshot.signals.length) return false
  if (!Array.isArray(snapshot.research) || !['order-flow', 'funding', 'stat-arb'].every(id => snapshot.research.some(row => row?.id === id)) || !snapshot.research.every(row => signal(row, 'research')) || new Set(snapshot.research.map(row => row.id)).size !== snapshot.research.length) return false
  const risk = snapshot.risk
  if (!risk || !optionalNumber(risk.annualizedVolatility, 0) || !optionalNumber(risk.targetVolatility, 0) || !optionalNumber(risk.positionFactor, 0, 1) || !optionalNumber(risk.maxPosition, 0) || risk.mode !== 'relative-units' || !string(risk.detail)) return false
  return Array.isArray(snapshot.dataChecks) && snapshot.dataChecks.every(row => string(row.key) && Object.hasOwn(researchCheckLabels, row.status) && string(row.detail))
}

export function researchPercent(value) {
  return finite(value) ? `${metricNumber(value * 100)}%` : '—'
}

export function researchValue(value) {
  return finite(value) ? metricNumber(value, 4) : '—'
}

export function researchSignalValue(row) {
  if (row.signal === 'unsupported') return '暂无适用数据'
  if (row.id === 'tsmom') return `窗口收益 ${researchPercent(row.value)}`
  if (row.id === 'funding') return `预估费率 ${researchPercent(row.value)}`
  if (row.id === 'order-flow') return `成交差额占比 ${researchPercent(row.value)}`
  if (row.id === 'supertrend') return `趋势线 ${researchValue(row.value)} USDT`
  if (row.id === 'adx-regime') return `ADX ${researchValue(row.value)}`
  if (['stat-arb', 'zscore-reversion'].includes(row.id)) return `Z-score ${researchValue(row.value)}`
  return `信号值 ${researchValue(row.value)}`
}

export function researchInputRows(inputs) {
  if (!inputs || typeof inputs !== 'object' || Array.isArray(inputs)) return []
  const labels = {
    pair: '配对品种', pairedInstId: '配对品种', beta: '回归系数 β', correlation: '相关系数', zscore: '残差 Z-score', zScore: '残差 Z-score',
    fundingRate: '资金费率', cvd: '窗口 CVD', delta: '主动成交差额', buyVolume: '主动买入', sellVolume: '主动卖出',
    observationCount: '样本数', sampleCount: '样本数', points: '分桶数', lookback: '观察窗口', spread: '价差', residual: '当前残差',
    normalizedDelta: '成交差额占比', imbalance: '成交差额占比', matchedBars: '对齐 K 线数', signalTime: '信号时间',
    buckets: '成交分桶数', unit: '成交量单位', windowStart: '观察起点', windowEnd: '观察终点', intervalHours: '结算间隔（小时）',
    fundingTime: '下次结算', nextFundingTime: '后续结算', paymentDirection: '资金费支付方向', trainingBars: '历史拟合 K 线数',
    alpha: '回归截距', hedgeRatio: '对冲系数', returnCorrelation: '收益相关系数', residualAr1: '残差回归系数', halfLifeBars: '残差半衰期（K 线）',
    diagnosticPass: '相关性与回归诊断', cointegrationValidated: '正式协整检验',
  }
  return Object.entries(inputs).filter(([key]) => Object.hasOwn(labels, key)).map(([key, value]) => {
    let display = value == null ? '—' : finite(value) ? metricNumber(value, 4).replace(/(\.\d*?)0+$/, '$1').replace(/\.$/, '') : typeof value === 'string' ? value : '—'
    if (['fundingRate', 'normalizedDelta', 'imbalance'].includes(key)) display = researchPercent(value)
    if (['windowStart', 'windowEnd', 'fundingTime', 'nextFundingTime', 'signalTime'].includes(key)) display = metricTime(value)
    if (key === 'paymentDirection') display = { 'long-pays-short': '多头付空头', 'short-pays-long': '空头付多头', none: '无' }[value] || '—'
    if (key === 'diagnosticPass') display = value === true ? '通过' : value === false ? '未通过' : '—'
    if (key === 'cointegrationValidated') display = value === true ? '已验证' : value === false ? '未验证' : '—'
    return { key, label: labels[key], value: display }
  })
}
