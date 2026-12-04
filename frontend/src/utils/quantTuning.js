// Parameter starting points from the shared research, keyed by exact OKX contract.
const profiles = {
  'BTC-USDT-SWAP': {
    '15m': { adx: 25, ema: [20, 60], supertrend: [10, 3.2], momentum: 16, turtle: [20, 10], zscore: [40, 2.2], boll: 2.2, rsiLower: 28, stopAtr: 2.2 },
    '4H': { adx: 23, ema: [20, 100], supertrend: [14, 3.5], momentum: 12, turtle: [55, 20], zscore: [30, 2.3], boll: 2.2, stopAtr: 2.8 },
  },
  'QQQ-USDT-SWAP': {
    '15m': { adx: 22, ema: [12, 48], supertrend: [10, 2.5], momentum: 16, dualThrust: [16, 0.45], zscore: [35, 2], boll: 2, stopAtr: 1.8 },
    '4H': { adx: 20, ema: [20, 80], supertrend: [14, 3.1], momentum: 12, turtle: [40, 20], zscore: [40, 2.2], boll: 2.2, stopAtr: 2.4 },
  },
  'XAU-USDT-SWAP': {
    '15m': { adx: 23, ema: [20, 60], supertrend: [10, 2.7], momentum: 16, dualThrust: [20, 0.45], zscore: [40, 2], boll: 2, stopAtr: 1.8 },
    '4H': { adx: 22, ema: [20, 80], supertrend: [14, 3], momentum: 16, turtle: [40, 20], zscore: [30, 2.1], boll: 2, stopAtr: 2.5 },
  },
  'SPY-USDT-SWAP': {
    '15m': { adx: 21, ema: [20, 60], supertrend: [10, 2.4], momentum: 16, dualThrust: [20, 0.4], zscore: [30, 1.8], boll: 2, stopAtr: 1.6 },
    '4H': { adx: 20, ema: [20, 100], supertrend: [14, 3], momentum: 16, turtle: [55, 20], zscore: [40, 2], boll: 2, stopAtr: 2.2 },
  },
}

export const quantMarketLabels = {
  trend: '单边趋势',
  range: '区间震荡',
  transition: '过渡观察',
  unknown: '待识别',
}

const strategyGroups = {
  trend: {
    label: '单边趋势',
    ids: ['ema-cross', 'double-ma', 'tsmom', 'supertrend', 'atr-rsi', 'boll-channel', 'dual-thrust', 'turtle-signal'],
  },
  range: { label: '区间震荡', ids: ['zscore-reversion'] },
  adaptive: { label: '趋势／震荡自适应', ids: ['adx-regime'] },
  transition: { label: '震荡转突破', ids: ['squeeze'] },
  test: { label: '委托测试', ids: ['test-strategy'] },
  other: { label: '其他策略', ids: [] },
}

function strategyGroup(templateId) {
  return Object.keys(strategyGroups).find(key => strategyGroups[key].ids.includes(templateId)) || 'other'
}

export function quantTuningGroups(templates, market) {
  const order = [...new Set([market, 'adaptive', 'trend', 'range', 'transition', 'test', 'other'])]
    .filter(group => Object.hasOwn(strategyGroups, group))
  return order.map(group => ({
    label: strategyGroups[group].label,
    templates: templates.filter(template => strategyGroup(template.id) === group),
  })).filter(group => group.templates.length)
}

export function quantStrategyMarketLabel(templateId) {
  return strategyGroups[strategyGroup(templateId)].label
}

export function quantPresetMarket(preset, adx) {
  if (!preset || typeof adx !== 'number' || !Number.isFinite(adx) || adx < 0 || adx > 100) return 'unknown'
  if (adx <= 18) return 'range'
  if (adx >= preset.adx) return 'trend'
  return 'transition'
}

export function quantPresetFitsMarket(templateId, market) {
  const group = strategyGroup(templateId)
  return market === 'unknown' || group === 'adaptive' || group === market
}

export function quantTuningPreset(instId, bar) {
  return Object.hasOwn(profiles, instId) && Object.hasOwn(profiles[instId], bar) ? profiles[instId][bar] : null
}

export function quantTuningParameters(preset, template, bar) {
  if (!preset || !template || !template.allowedBars?.includes(bar)) return null
  const [zscore_window, entry_z] = preset.zscore
  const trend = { momentum_window: preset.momentum }
  const reversion = { zscore_window, entry_z }
  const [entry_window, exit_window] = preset.turtle || (bar === '4H' ? [55, 20] : [20, 10])
  const coefficient = preset.dualThrust?.[1] ?? 0.5
  const values = {
    'adx-regime': { adx_window: 14, adx_lower: 18, adx_upper: preset.adx, ...trend, ...reversion },
    tsmom: trend,
    'zscore-reversion': reversion,
    'ema-cross': { fast_window: preset.ema[0], slow_window: preset.ema[1] },
    'double-ma': { fast_window: preset.ema[0], slow_window: Math.min(99, preset.ema[1]) },
    supertrend: { atr_window: preset.supertrend[0], atr_multiplier: preset.supertrend[1] },
    squeeze: { squeeze_window: 20, boll_dev: 2, atr_window: 20, kc_multiplier: 1.5 },
    'atr-rsi': { atr_length: 14, rsi_length: 14, rsi_entry: 50 - (preset.rsiLower ?? 30) },
    'boll-channel': { boll_window: 20, boll_dev: preset.boll },
    'turtle-signal': { entry_window, exit_window },
    'dual-thrust': { k1: coefficient, k2: coefficient },
  }
  const updates = Object.hasOwn(values, template.id) && values[template.id]
  if (!updates) return null
  const fields = new Map((template.parameters || []).map(field => [field.key, field]))
  return Object.entries(updates).every(([key, value]) => {
    const field = fields.get(key)
    return field && value >= field.min && value <= field.max
      && (field.type !== 'integer' || Number.isInteger(value))
  }) ? updates : null
}
