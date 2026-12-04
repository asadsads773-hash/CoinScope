import { quantLiveValidation } from './quantLive.js'

export const robustnessBars = 3000
export const robustnessAssessmentLabels = {
  INSUFFICIENT_EVIDENCE: '历史证据不足',
  FRAGILE: '表现存在脆弱性',
  NO_FAILURE_DETECTED: '本次检查未发现失败',
}

function numeric(value) {
  if (value === '' || value === null || value === undefined || typeof value === 'boolean') return null
  const number = Number(value)
  return Number.isFinite(number) ? number : null
}

export function robustnessValidation({ template, form, parameters, instrument }, costs) {
  if (template?.id === 'test-strategy') return '委托测试模板仅用于检查交易流程，不参与收益稳健性验证。'
  const validation = quantLiveValidation(template, form, parameters, instrument)
  if (validation) return validation
  if (!(numeric(instrument.ctVal) > 0)) return '合约乘数暂不可用，请重新读取合约规格。'
  const warmup = numeric(template.warmupBars?.[form.bar])
  if (warmup === null || !Number.isInteger(warmup) || warmup < 0) return '策略预热信息暂不可用，请重新读取模板。'
  const barCount = costs.bars === undefined ? robustnessBars : numeric(costs.bars)
  const minimum = Math.max(warmup + 300, template.minimumBars?.[form.bar] ?? 300)
  if (!Number.isInteger(barCount) || barCount < minimum || barCount > robustnessBars) {
    return `验证 K 线数量需为 ${minimum.toLocaleString('en-US')} 至 3,000 的整数，预热后每段至少 100 根。`
  }
  const capital = numeric(costs.capital)
  if (!(capital >= 10000 && capital <= 100000000)) return '验证资金需为 10,000 至 100,000,000 USDT。'
  const rate = numeric(costs.ratePercent)
  if (!(rate !== null && rate >= 0.0001 && rate <= 1)) return '单边手续费率需为 0.0001% 至 1%。'
  const slippage = numeric(costs.slippageBps)
  if (!(slippage !== null && slippage >= 0.01 && slippage <= 100)) return '单边滑点需为 0.01 至 100 bps。'
  return ''
}

export function robustnessPayload({ template, form, parameters }, costs) {
  return {
    templateId: template.id, instId: form.instId, bar: form.bar, bars: Number(costs.bars ?? robustnessBars),
    unitVolume: Number(form.unitVolume), capital: Number(costs.capital),
    rate: Number(costs.ratePercent) / 100, slippageBps: Number(costs.slippageBps),
    parameters: Object.fromEntries((template.parameters || []).map(parameter => [parameter.key,
      parameter.type === 'boolean' ? parameters[parameter.key] : Number(parameters[parameter.key])])),
  }
}

export function robustnessIdentity(selection, costs) {
  const { template, form, parameters, instrument } = selection
  return JSON.stringify({
    templateId: template?.id, instId: form.instId, bar: form.bar, unitVolume: form.unitVolume,
    parameters: (template?.parameters || []).map(parameter => [parameter.key, parameters[parameter.key]]),
    warmup: template?.warmupBars?.[form.bar],
    contract: instrument && ['instId', 'ctVal', 'ctValCcy', 'ctType', 'minSz', 'lotSz', 'tickSz', 'state', 'settleCcy'].map(key => instrument[key]),
    bars: costs.bars ?? robustnessBars, capital: costs.capital, ratePercent: costs.ratePercent, slippageBps: costs.slippageBps,
  })
}

function validCostDiagnostics(value) {
  if (!value || typeof value !== 'object') return false
  const finite = key => typeof value[key] === 'number' && Number.isFinite(value[key])
  if (!['grossPnl', 'grossReturnPercent', 'tradedNotional', 'terminalExitNotional', 'evaluatedNotional', 'assumedCostBps'].every(finite)) return false
  if (['tradedNotional', 'terminalExitNotional', 'evaluatedNotional'].some(key => value[key] < 0) || value.assumedCostBps <= 0) return false
  return value.evaluatedNotional === 0 ? value.breakEvenCostBps === null : finite('breakEvenCostBps')
}

function validPeriod(value) {
  if (!value || !Number.isFinite(Date.parse(value.start)) || !Number.isFinite(Date.parse(value.end)) || Date.parse(value.start) > Date.parse(value.end)) return false
  const metrics = ['tradingDays', 'netReturnPercent', 'stressReturnPercent', 'maxDrawdownPercent',
    'stressMaxDrawdownPercent', 'totalCost', 'stressTotalCost', 'terminalPositionUnits', 'terminalExitCost']
  if (!metrics.every(key => typeof value[key] === 'number' && Number.isFinite(value[key]))) return false
  if (value.tradingDays < 0 || value.totalCost < 0 || value.stressTotalCost < 0 || value.terminalExitCost < 0) return false
  // Older reports remain readable while frontend and quant are deployed separately.
  if (Object.hasOwn(value, 'costDiagnostics') && !validCostDiagnostics(value.costDiagnostics)) return false
  return ['fillCount', 'closedTradeCount'].every(key => Number.isInteger(value[key]) && value[key] >= 0)
}

export function validRobustnessResult(value, payload) {
  if (!value || value.method !== 'fixed-parameter-chronological' || value.templateId !== payload.templateId || value.instId !== payload.instId || value.bar !== payload.bar || value.bars !== payload.bars) return false
  if (!['capital', 'rate', 'slippageBps', 'unitVolume'].every(key =>
    typeof value.settings?.[key] === 'number' && Number.isFinite(value.settings[key]) && Math.abs(value.settings[key] - payload[key]) < 1e-10)) return false
  if (!Object.entries(payload.parameters).every(([key, expected]) => value.settings?.parameters?.[key] === expected)) return false
  if (!(typeof value.settings?.contractSize === 'number' && Number.isFinite(value.settings.contractSize) && value.settings.contractSize > 0) || !validPeriod(value.baseline) || !Array.isArray(value.segments) || value.segments.length !== 3) return false
  if (!value.segments.every((segment, index) => segment.number === index + 1 && validPeriod(segment))) return false
  if (!Object.hasOwn(robustnessAssessmentLabels, value.assessment?.status) || !Array.isArray(value.assessment?.reasons) || !value.assessment.reasons.every(reason => typeof reason === 'string')) return false
  return Array.isArray(value.warnings) && value.warnings.every(warning => typeof warning === 'string')
}

export function robustnessPercent(value, signed = false) {
  if (typeof value !== 'number' || !Number.isFinite(value)) return '—'
  return `${signed && value > 0 ? '+' : ''}${value.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: Math.abs(value) > 0 && Math.abs(value) < 0.1 ? 6 : 2 })}%`
}

export function robustnessCostBps(value) {
  if (value === null) return '无成交'
  if (typeof value !== 'number' || !Number.isFinite(value)) return '—'
  return `${value.toLocaleString('en-US', { maximumFractionDigits: 4 })} bps`
}

export function robustnessDate(value) {
  if (!Number.isFinite(Date.parse(value))) return '—'
  return new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' }).format(new Date(value))
}
