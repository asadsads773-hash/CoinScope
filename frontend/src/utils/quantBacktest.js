export const quantInstruments = ['BTC-USDT', 'ETH-USDT', 'XAUT-USDT']
export const quantBars = [
  { value: '15m', label: '15 分钟' },
  { value: '1H', label: '1 小时' },
  { value: '4H', label: '4 小时' },
]

export function minimumQuantBars(template, bar) {
  return Math.max(300, Number(template?.minimumBars?.[bar]) || 300)
}

export function allowedQuantBars(template) {
  return quantBars.filter(bar => !template?.allowedBars || template.allowedBars.includes(bar.value))
}

export function quantTemplateRetired(template, instId, bar) {
  return Array.isArray(template?.retiredFor)
    && template.retiredFor.some(scope => scope?.instId === instId && scope.bar === bar)
}

export function quantTemplateGroups(templates) {
  const groups = [
    { label: '趋势跟随', ids: ['double-ma', 'atr-rsi'] },
    { label: '通道突破', ids: ['boll-channel', 'dual-thrust', 'king-keltner', 'turtle-signal'] },
    { label: '组合信号', ids: ['multi-signal', 'multi-timeframe'] },
    { label: '委托测试', ids: ['test-strategy'] },
  ]
  const grouped = new Map([['P0 · 核心策略', []], ['P1 · 趋势与波动', []], ...groups.map(group => [group.label, []])])
  for (const template of templates) {
    const category = template.origin === 'coinscope' && ['P0', 'P1'].includes(template.priority) ? template.priority === 'P0' ? 'P0 · 核心策略' : 'P1 · 趋势与波动' : template.category || groups.find(group => group.ids.includes(template.id))?.label || '其他模板'
    if (!grouped.has(category)) grouped.set(category, [])
    grouped.get(category).push(template)
  }
  return [...grouped].filter(([, items]) => items.length).map(([label, items]) => ({ label, templates: items }))
}

export function quantTemplateOrigin(template) {
  return template?.origin === 'coinscope' ? '自定义策略' : template?.origin === 'vnpy' || ['double-ma', 'atr-rsi', 'boll-channel', 'dual-thrust', 'king-keltner', 'turtle-signal', 'multi-signal', 'multi-timeframe', 'test-strategy'].includes(template?.id) ? 'vn.py 示例' : '策略模板'
}

export function quantParameterGroups(template) {
  const riskKeys = ['target_volatility', 'volatility_window', 'max_position']
  return {
    strategy: (template?.parameters || []).filter(parameter => !riskKeys.includes(parameter.key)),
    risk: (template?.parameters || []).filter(parameter => riskKeys.includes(parameter.key)),
  }
}

export function customQuantParameterValidation(template, parameters) {
  if (template?.origin !== 'coinscope') return ''
  if (template.id === 'donchian-one' && Number(parameters.exit_window) >= Number(parameters.entry_window)) return '离场通道周期必须小于入场通道周期。'
  if (template.id === 'adx-regime' && Number(parameters.adx_lower) >= Number(parameters.adx_upper)) return '震荡 ADX 阈值需小于趋势 ADX 阈值。'
  if (['adx-regime', 'zscore-reversion'].includes(template.id) && Number(parameters.exit_z) >= Number(parameters.entry_z)) return '离场 Z-score 阈值需小于入场阈值。'
  return ''
}

function numeric(value) {
  if (value === '' || value === null || value === undefined || typeof value === 'boolean') return null
  const number = Number(value)
  return Number.isFinite(number) ? number : null
}

export function quantValidation(template, form, parameters) {
  if (!template) return '正在读取策略模板。'
  if (!quantInstruments.includes(form.instId)) return '请选择支持回测的品种。'
  if (!allowedQuantBars(template).some(bar => bar.value === form.bar)) return '请选择该策略支持的 K 线周期。'
  const count = numeric(form.bars)
  const minimum = minimumQuantBars(template, form.bar)
  if (!Number.isInteger(count) || count < minimum || count > 3000) return `K 线数量需为 ${minimum.toLocaleString('en-US')} 至 3,000 的整数。`
  const capital = numeric(form.capital)
  if (!(capital >= 10000 && capital <= 100000000)) return '初始资金需为 10,000 至 100,000,000 USDT。'
  const rate = numeric(form.ratePercent)
  if (!(rate !== null && rate >= 0 && rate <= 1)) return '手续费率需为 0% 至 1%。'
  const slippage = numeric(form.slippage)
  if (!(slippage !== null && slippage >= 0 && slippage <= 100000)) return '每张滑点需为 0 至 100,000 USDT。'
  const size = numeric(form.size)
  if (!(size >= 0.000001 && size <= 100)) return '合约乘数需为 0.000001 至 100。'
  const priceTick = numeric(form.priceTick)
  if (!(priceTick >= 0.00000001 && priceTick <= 10000)) return '最小价格变动需为 0.00000001 至 10,000 USDT。'
  return quantTemplateParametersValidation(template, parameters)
}

export function quantTemplateParametersValidation(template, parameters) {
  for (const parameter of template.parameters || []) {
    if (parameter.type === 'boolean') {
      if (typeof parameters[parameter.key] !== 'boolean') return `${parameter.label || parameter.key}需选择开启或关闭。`
      continue
    }
    const value = numeric(parameters[parameter.key])
    if (value === null || (parameter.type === 'integer' && !Number.isInteger(value)) || (parameter.min != null && value < parameter.min) || (parameter.max != null && value > parameter.max)) {
      return `${parameter.label || parameter.key}需为 ${parameter.min ?? '有效'} 至 ${parameter.max ?? '允许范围内'}${parameter.type === 'integer' ? '的整数' : '的数值'}。`
    }
  }
  if (parameters.fast_window !== undefined && parameters.slow_window !== undefined && Number(parameters.fast_window) >= Number(parameters.slow_window)) return '快均线周期需小于慢均线周期。'
  if (template.id === 'atr-rsi' && Number(parameters.atr_length) + Number(parameters.atr_ma_length) > 100) return 'ATR 周期与 ATR 均值周期之和需不超过 100。'
  return customQuantParameterValidation(template, parameters)
}

export function quantPayload(template, form, parameters) {
  return {
    templateId: template.id, instId: form.instId, bar: form.bar,
    bars: Number(form.bars), capital: Number(form.capital),
    rate: Number(form.ratePercent) / 100, slippage: Number(form.slippage),
    size: Number(form.size), priceTick: Number(form.priceTick),
    parameters: Object.fromEntries((template.parameters || []).map(parameter => [parameter.key, parameter.type === 'boolean' ? parameters[parameter.key] : Number(parameters[parameter.key])])),
  }
}

export function quantSourceUrl(value) {
  try {
    const url = new URL(value)
    return url.protocol === 'https:' && url.hostname === 'github.com' ? url.href : ''
  } catch { return '' }
}
