import { allowedQuantBars, customQuantParameterValidation, quantTemplateRetired } from './quantBacktest.js'
import { isResearchInstrument } from './researchInstruments.js'

export const quantLiveInstruments = ['BTC-USDT-SWAP', 'ETH-USDT-SWAP']
export const MAX_STRATEGY_LEVERAGE = 20
export const liveStatusLabels = { STARTING: '正在启动', RUNNING: '运行中', RECOVERING: '重启核对中', STOPPING: '正在停止', FLATTENING: '正在平仓', STOPPED: '已停止', ERROR: '运行异常', FAILED: '启动失败', RECOVERY_REQUIRED: '等待恢复' }
export const liveOrderStatusLabels = { SUBMITTING: '提交中', NOTTRADED: '未成交', PARTTRADED: '部分成交', ALLTRADED: '已成交', CANCELLED: '已撤单', REJECTED: '已拒绝' }

export function activeLiveSession(session) {
  return ['STARTING', 'RUNNING', 'RECOVERING', 'STOPPING', 'FLATTENING'].includes(session?.status)
}

export function quantLiveReconciliation(session, current = true) {
  const input = session?.reconciliation || {}
  const actual = current ? numeric(input.actualNetContracts) : null
  const managed = numeric(input.managedNetContracts)
  const sessionManaged = numeric(input.sessionManagedNetContracts)
  const difference = numeric(input.differenceContracts)
  const checkedAt = current && typeof input.checkedAt === 'string' && Number.isFinite(Date.parse(input.checkedAt)) ? input.checkedAt : null
  const available = current && ['MATCHED', 'EXTERNAL_CHANGE'].includes(input.status)
    && actual !== null && managed !== null && difference !== null && checkedAt !== null
  if (!available) return {
    status: 'UNAVAILABLE', actualNetContracts: checkedAt ? actual : null, managedNetContracts: null,
    differenceContracts: null, sessionManagedNetContracts: sessionManaged, checkedAt, externalFlat: false, canConfirmFlat: false,
    message: current && input.message ? input.message : '账户持仓暂未核对，实际净仓等待更新。',
  }
  const externalFlat = input.status === 'EXTERNAL_CHANGE' && actual === 0
    && (input.canConfirmFlat === true || input.exchangeFlat === true && managed !== 0
      || input.exchangeFlat == null && managed !== 0 && difference !== 0)
  return {
    status: input.status, actualNetContracts: actual, managedNetContracts: managed,
    differenceContracts: difference, sessionManagedNetContracts: sessionManaged, checkedAt, externalFlat, canConfirmFlat: externalFlat && input.canConfirmFlat === true,
    message: input.message || (externalFlat
      ? '交易所已显示空仓，策略账本仍有历史归属。暂停新交易并等待核对。'
      : input.status === 'EXTERNAL_CHANGE' ? '交易所净仓与策略账本存在差异，暂停新交易并等待核对。' : '账户持仓核对一致。'),
  }
}

export function quantLiveSignalVariables(session) {
  return Object.entries(session?.variables || {}).filter(([key, value]) => key !== 'pos' && value !== null && typeof value !== 'object')
}

export function liveSessionDisplayStatus(session, current = true) {
  const status = session?.status
  if (['RUNNING', 'RECOVERING'].includes(status)) {
    const reconciliation = quantLiveReconciliation(session, current)
    if (reconciliation.status === 'EXTERNAL_CHANGE') return { label: '待核对', className: 'reconciliation' }
    if (reconciliation.status === 'UNAVAILABLE') return { label: '等待更新', className: 'waiting' }
  }
  return { label: liveStatusLabels[status] || status || '等待更新', className: String(status || 'waiting').toLowerCase() }
}

function numeric(value) {
  if (value === '' || value === null || value === undefined || typeof value === 'boolean') return null
  const number = Number(value)
  return Number.isFinite(number) ? number : null
}

export function quantLeverageLimit(instrument) {
  const exchangeLimit = numeric(instrument?.maxLeverage)
  return exchangeLimit >= 1 ? Math.min(exchangeLimit, MAX_STRATEGY_LEVERAGE) : MAX_STRATEGY_LEVERAGE
}

export function quantLiveValidation(template, form, parameters, instrument, currentLeverage) {
  if (!template) return '正在读取策略模板。'
  if (!isResearchInstrument(form.instId)) return '请选择有效的 USDT 永续合约。'
  if (quantTemplateRetired(template, form.instId, form.bar)) return '该策略已从 BTC 永续 4 小时下架，请选择其他策略或周期。'
  if (!allowedQuantBars(template).some(bar => bar.value === form.bar)) return '请选择该策略支持的 K 线周期。'
  const usesUsdt = Object.hasOwn(form, 'unitNotionalUsdt')
  const notional = numeric(form.unitNotionalUsdt)
  if (usesUsdt && (!(notional >= 0.00000001 && notional <= 100000000) || Math.abs(notional * 1e8 - Math.round(notional * 1e8)) > 0.000001)) return '每策略单位金额需为 0.00000001 至 100000000 USDT，最多 8 位小数。'
  const unitVolume = usesUsdt ? null : numeric(form.unitVolume)
  if (!usesUsdt && !(unitVolume >= 0.00000001 && unitVolume <= 100)) return '每策略单位数量需为 0.00000001 至 100 张。'
  if (!usesUsdt && !Number.isInteger(unitVolume * 100000000) && Math.abs(unitVolume * 100000000 - Math.round(unitVolume * 100000000)) > 0.000001) return '每策略单位数量最多保留 8 位小数。'
  if (!instrument) return '正在读取合约规格，请稍后重试连接。'
  if (instrument.instId !== form.instId) return '合约规格与所选品种不一致，请重新读取。'
  if (instrument.state && instrument.state !== 'live' || instrument.settleCcy && instrument.settleCcy !== 'USDT') return '所选合约暂不支持模拟交易。'
  const maxLeverage = quantLeverageLimit(instrument)
  if (form.leverage != null && form.leverage !== '') {
    const leverage = numeric(form.leverage)
    if (!(leverage >= 1 && leverage <= maxLeverage) || Number(leverage.toFixed(8)) !== leverage) {
      return `逐仓杠杆需在 1 至 ${maxLeverage} 倍之间，最多保留 8 位小数。`
    }
  } else if (numeric(currentLeverage) > maxLeverage) {
    return `当前逐仓杠杆为 ${currentLeverage} 倍，启动前请填写 1 至 ${maxLeverage} 倍。`
  }
  const minSize = numeric(instrument.minSz)
  const lotSize = numeric(instrument.lotSz)
  if (!usesUsdt && minSize !== null && unitVolume < minSize) return `每策略单位数量至少为 ${minSize} 张。`
  if (!usesUsdt && lotSize > 0 && Math.abs(unitVolume / lotSize - Math.round(unitVolume / lotSize)) > 0.0000001) return `每策略单位数量需按 ${lotSize} 张递增。`
  const priceTick = numeric(instrument.tickSz)
  if (!(priceTick > 0 && priceTick <= 10000)) return '合约价格规格暂不可用，请重试连接。'
  for (const parameter of template.parameters || []) {
    const value = parameters[parameter.key]
    if (parameter.type === 'boolean') {
      if (typeof value !== 'boolean') return `${parameter.label || parameter.key}需选择开启或关闭。`
      continue
    }
    const number = numeric(value)
    if (number === null || (parameter.type === 'integer' && !Number.isInteger(number)) || (parameter.min != null && number < parameter.min) || (parameter.max != null && number > parameter.max)) return `${parameter.label || parameter.key}需为 ${parameter.min ?? '有效'} 至 ${parameter.max ?? '允许范围内'}${parameter.type === 'integer' ? '的整数' : '的数值'}。`
  }
  if (parameters.fast_window !== undefined && parameters.slow_window !== undefined && Number(parameters.fast_window) >= Number(parameters.slow_window)) return '快均线周期需小于慢均线周期。'
  if (template.id === 'atr-rsi' && Number(parameters.atr_length) + Number(parameters.atr_ma_length) > 100) return 'ATR 周期与 ATR 均值周期之和需不超过 100。'
  return customQuantParameterValidation(template, parameters)
}

export function quantLivePayload(template, form, parameters, instrument) {
  return {
    templateId: template.id, instId: form.instId, bar: form.bar,
    ...(Object.hasOwn(form, 'unitNotionalUsdt') ? { unitNotionalUsdt: Number(form.unitNotionalUsdt) } : { unitVolume: Number(form.unitVolume) }), priceTick: Number(instrument.tickSz),
    ...(form.leverage != null && form.leverage !== '' ? { leverage: Number(form.leverage) } : {}),
    parameters: Object.fromEntries((template.parameters || []).map(parameter => [parameter.key, parameter.type === 'boolean' ? parameters[parameter.key] : Number(parameters[parameter.key])])),
  }
}

export function liveLogText(line) {
  if (typeof line === 'string') return line
  return line?.message || line?.text || JSON.stringify(line)
}

export function quantLiveVariableLabel(key) {
  return {
    inited: '预热完成', trading: '允许交易', pos: '策略持仓（单位）',
    fast_ma0: '当前快均线', fast_ma1: '前一根快均线', slow_ma0: '当前慢均线', slow_ma1: '前一根慢均线',
    fast_ema: '当前快 EMA', slow_ema: '当前慢 EMA',
    atr_value: 'ATR 波动幅度', atr_ma: 'ATR 平均值', rsi_value: 'RSI 指标', rsi_buy: 'RSI 买入阈值', rsi_sell: 'RSI 卖出阈值',
    boll_up: '布林上轨', boll_down: '布林下轨', cci_value: 'CCI 指标',
    intra_trade_high: '持仓期间最高价', intra_trade_low: '持仓期间最低价', long_stop: '多头止损价', short_stop: '空头止损价',
    buy_line: '买入突破价', sell_line: '卖出突破价', day_open: '当日开盘价', day_high: '当日最高价', day_low: '当日最低价',
    kk_up: 'Keltner 上轨', kk_down: 'Keltner 下轨', target_pos: '目标持仓（单位）',
    entry_up: '入场上轨', entry_down: '入场下轨', exit_up: '离场上轨', exit_down: '离场下轨',
    tick_count: '实时报价计数', test_all_done: '委托测试完成', ma_value: '均线信号',
    adx: 'ADX 趋势强度', regime: '市场状态', momentum: '时间序列动量', zscore: 'Z-score', annualized_volatility: '年化波动率', risk_factor: '仓位缩放系数', target_units: '目标策略单位',
  }[key] || key
}

export function quantLiveParameterLabel(templateId, parameter) {
  if (templateId === 'test-strategy' && parameter.key === 'test_trigger') return '每项测试间隔（次报价）'
  if (parameter.key === 'fixed_size') return '每次交易单位数'
  if (parameter.key === 'target_volatility') return '目标年化波动率（%）'
  if (parameter.key === 'volatility_window') return '波动率观察周期'
  if (parameter.key === 'max_position') return '最大策略单位数'
  return parameter.label
}
