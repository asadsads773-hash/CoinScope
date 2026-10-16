export const predictionDefaults = {
  horizon: 4, moveThreshold: 0.005, emaFast: 20, emaSlow: 60, rsiPeriod: 14,
  rsiLongMin: 45, rsiLongMax: 72, rsiShortMin: 28, rsiShortMax: 55,
  minProbability: 0.62, minProbabilityGap: 0.18, useTrendFilter: true,
  useRsiFilter: true, useVolumeFilter: true, minVolumeRatio: 1.1,
  maxAtrRatio: 0.025, riskFraction: 0.005, stopAtr: 1.5, rewardRisk: 2,
  maxHoldingBars: 8, initialCapital: 10000, feeRate: 0.0005,
  slippageRate: 0.0002, allowShort: true,
}

export const pendingTask = task => ['QUEUED', 'RUNNING'].includes(task?.status)
export const compatibleModels = (models, strategyId) => (models || []).filter(model => String(model.strategyId) === String(strategyId))
export const forecastLabels = { UP: '上涨', DOWN: '下跌', SIDEWAYS: '横盘', LONG: '看多', SHORT: '看空', WAIT: '等待' }
export const taskLabels = { SYNC: '同步 K 线', TRAIN: '训练模型', BACKTEST: '历史回测' }
export const taskStatusLabels = { QUEUED: '排队中', RUNNING: '运行中', SUCCEEDED: '已完成', FAILED: '未完成' }
export const predictionIntegerBounds = { horizon: [1, 24], emaFast: [2, 120], emaSlow: [3, 240], rsiPeriod: [2, 100], maxHoldingBars: [1, 120] }
export const predictionNumberBounds = {
  moveThreshold: [0.0001, 0.1], rsiLongMin: [0, 100], rsiLongMax: [0, 100], rsiShortMin: [0, 100], rsiShortMax: [0, 100],
  minProbability: [0.34, 0.99], minProbabilityGap: [0, 0.9], minVolumeRatio: [0, 10], maxAtrRatio: [0.0001, 0.2],
  riskFraction: [0.0001, 0.05], stopAtr: [0.1, 10], rewardRisk: [0.1, 10], initialCapital: [100, 100000000], feeRate: [0, 0.01], slippageRate: [0, 0.02],
}
const fieldNames = {
  horizon: '预测未来小时数', emaFast: '快 EMA 周期', emaSlow: '慢 EMA 周期', rsiPeriod: 'RSI 周期', maxHoldingBars: '最长持仓小时数',
  moveThreshold: '涨跌分类阈值', rsiLongMin: '看多 RSI 下限', rsiLongMax: '看多 RSI 上限', rsiShortMin: '看空 RSI 下限', rsiShortMax: '看空 RSI 上限',
  minProbability: '方向估计值门槛', minProbabilityGap: '多空估计值差距', minVolumeRatio: '最低量比', maxAtrRatio: '最高 ATR / 价格',
  riskFraction: '每笔计划风险', stopAtr: '止损 ATR 倍数', rewardRisk: '目标盈亏比', initialCapital: '回测初始资金', feeRate: '单边手续费率', slippageRate: '单边滑点',
}
const percentageFields = new Set(['moveThreshold', 'minProbability', 'minProbabilityGap', 'maxAtrRatio', 'riskFraction', 'feeRate', 'slippageRate'])

export function backtestTasks(tasks, strategyId) {
  return (tasks || []).filter(task => task.kind === 'BACKTEST' && task.status === 'SUCCEEDED'
    && String(task.strategyId) === String(strategyId) && task.result?.metrics)
}

export function availableBacktests(state, strategyId) {
  return backtestTasks(state.backtests ?? state.tasks, strategyId)
}

export function validatePredictionConfig(name, config) {
  if (!String(name || '').trim()) return '请填写规则版本名称。'
  if (String(name).trim().length > 100 || /[\u0000-\u001f\u007f-\u009f]/.test(String(name))) return '规则版本名称最多 100 个字符，不能包含控制字符。'
  if (Object.keys(config).some(key => !(key in predictionDefaults))) return '规则包含不支持的参数，请恢复已保存参数。'
  for (const [key, value] of Object.entries(predictionDefaults)) {
    if (typeof value === 'boolean' && typeof config[key] !== 'boolean') return '筛选规则需选择开启或关闭。'
    if (typeof value === 'number' && (typeof config[key] !== 'number' || !Number.isFinite(config[key]))) return '请完整填写有效的规则参数。'
  }
  for (const [key, [lower, upper]] of Object.entries(predictionIntegerBounds)) {
    if (!Number.isInteger(config[key]) || config[key] < lower || config[key] > upper) return `${fieldNames[key]}需为 ${lower} 至 ${upper} 的整数。`
  }
  for (const [key, [lower, upper]] of Object.entries(predictionNumberBounds)) {
    if (config[key] < lower || config[key] > upper) {
      const bound = value => percentageFields.has(key) ? `${Number((value * 100).toFixed(8))}%` : value
      return `${fieldNames[key]}需在 ${bound(lower)} 至 ${bound(upper)} 之间。`
    }
  }
  if (Number(config.emaFast) >= Number(config.emaSlow)) return '快均线周期需小于慢均线周期。'
  if (Number(config.rsiLongMin) > Number(config.rsiLongMax) || Number(config.rsiShortMin) > Number(config.rsiShortMax)) return 'RSI 下限不能超过上限。'
  return ''
}

export function equityDrawdowns(points) {
  let peak = 0
  return (points || []).map(point => {
    peak = Math.max(peak, Number(point.equity))
    return peak > 0 ? (Number(point.equity) / peak - 1) * 100 : 0
  })
}

export function emaValues(candles, period) {
  let previous
  const alpha = 2 / (Number(period) + 1)
  return (candles || []).map(candle => {
    const close = Number(candle.close)
    previous = previous == null ? close : previous + alpha * (close - previous)
    return previous
  })
}
