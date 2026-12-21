export const BACKTEST_TASK_TYPE = 'BACKTEST'
export const BACKTEST_API_PATH = '/quant/research/backtests'
export const BACKTEST_MATCHING_RULE = 'next-bar-open-ohlc-no-intrabar-ordering-v1'
export const BUDGET_REFERENCE_USDT = 200
export type BacktestExecutionMode = 'research' | 'executable'
export const BACKTEST_BARS = { '15m': 900_000, '1H': 3_600_000, '4H': 14_400_000 } as const
export const BACKTEST_SYMBOLS = [
  'BTC-USDT-SWAP', 'ETH-USDT-SWAP', 'XAUT-USDT-SWAP', 'BTC-USDT', 'ETH-USDT', 'XAUT-USDT',
] as const

type UnknownRecord = Record<string, unknown>

export interface BacktestTemplateParameter {
  key: string
  label?: string
  type?: string
  default?: unknown
  min?: number
  max?: number
  step?: number
}

export interface BacktestTemplate {
  id: string
  name?: string
  className?: string
  origin?: string
  allowedBars?: string[]
  minimumBars?: Record<string, number>
  warmupBars?: Record<string, number>
  parameters?: BacktestTemplateParameter[]
  strategyVersion?: string
  version?: string
  versions?: string[]
  codeDigest?: string
  retiredFor?: { instId?: string; bar?: string }[]
}

export interface BacktestEngine {
  name?: string
  version?: string
  ctaVersion?: string
  ctaCommit?: string
}

export interface BacktestCatalog {
  engine: BacktestEngine | null
  templates: BacktestTemplate[]
  symbols: string[]
  maxBars: number
  settings: Record<string, { min?: number; max?: number; default?: number }>
}

export interface BacktestFormValues {
  templateId: string
  instId: string
  bar: string
  bars: number | string
  capital: number | string
  executionMode: BacktestExecutionMode
  leverage: number | string
  maxVolumeParticipationRate: number | string
  ratePercent: number | string
  slippage: number | string
  size: number | string
  priceTick: number | string
  minSize: number | string
  lotSize: number | string
  includeFunding: boolean
  seed: number | string
  strategyVersion?: string
  startAt?: string
  endAt?: string
}

export interface BacktestInput {
  templateId: string
  instId: string
  bar: string
  bars: number
  capital: number
  executionMode: BacktestExecutionMode
  leverage?: number
  maxVolumeParticipationRate?: number
  rate: number
  slippage: number
  size: number
  priceTick: number
  parameters: Record<string, number | boolean>
  strategyVersion: string
  seed: number
  minSize: number
  lotSize: number
  includeFunding: boolean
  matchingRule: string
  startAt?: string
  endAt?: string
}

export interface BacktestJobSnapshot {
  jobId: string
  taskType: string | null
  idempotencyKey: string | null
  status: string
  statusLabel: string | null
  message: string | null
  progress: number | null
  strategyTemplateId: string | null
  inputDigest: string | null
  requestDigest: string | null
  strategyVersion: string | null
  algorithmVersion: string | null
  startingBudget: number | null
  budgetReferenceUsdt: number | null
  terminal: boolean | null
  cancelRequested: boolean | null
  createdAt: string | null
  startedAt: string | null
  finishedAt: string | null
  error: string | null
  input: unknown
  result: unknown
  events: unknown[]
  [key: string]: unknown
}

export interface BacktestTypeState {
  taskType: string
  configured: boolean
  enabled: boolean
  reason: string | null
}

export interface BacktestTypesSnapshot {
  jobsEnabled: boolean
  scheduleEnabled: boolean
  types: BacktestTypeState[]
}

export interface BacktestTrade {
  tradeId: string
  orderId: string
  datetime: string
  submittedAt: string
  barsToFill: number | null
  zeroVolumeBars: number | null
  direction: string
  offset: string
  price: number | null
  volume: number | null
  fee: number | null
  slippage: number | null
  fundingFee: number | null
  netPnl: number | null
  cashFlow: number | null
}

export interface BacktestEquityPoint {
  date: string
  balance: number | null
  drawdown: number | null
  netPnl: number | null
}

export interface BacktestUnfilledOrder {
  datetime: string
  status: string
  reason: string
  reasonCode: string
  detail: string
  side: string
  volume: number | null
  price: number | null
  requestedVolume: number | null
  normalisedVolume: number | null
  fillableVolume: number | null
  liquidityCap: number | null
  requiredFunds: number | null
  availableFunds: number | null
  occupiedFunds: number | null
  reservedFunds: number | null
  liquidityBlockedBars: number | null
}

export interface BacktestReconciliation {
  source: 'backend' | 'derived' | 'none'
  startingEquity: number | null
  endingEquity: number | null
  equityNetPnl: number | null
  tradeNetPnl: number | null
  difference: number | null
  identityError: number | null
  reportedMinusLedger: number | null
  maxDailyError: number | null
  reconciled: boolean | null
  identity: string
}

export interface BacktestExecutionConstraintsView {
  startingCapital: number | null
  leverage: number | null
  maxLeverage: number | null
  spotBuyingPower: number | null
  liquidityPolicy: string
  maxVolumeParticipationRate: number | null
  volumeUnit: string
  quantityRule: string
}

export interface BacktestCapitalUsageView {
  initialCapital: number
  endingOccupiedCapital: number
  endingReservedCapital: number
  endingAvailableCapital: number
  peakOrderNotional: number
}

export interface BacktestExecutionCountsView {
  rejectedOrders: number
  liquidityDeferredOrders: number
  unfilledAtEnd: number
}

export interface BacktestExecutionValidationView {
  mode: BacktestExecutionMode
  capitalConstrained: boolean
  liquidityConstrained: boolean
  fundsModel: string
  constraints: BacktestExecutionConstraintsView
  capitalUsage: BacktestCapitalUsageView
  counts: BacktestExecutionCountsView
  matchingModel: string
  idealizedMatching: boolean
  limitations: string[]
}

export interface BacktestResultView {
  raw: UnknownRecord
  trades: BacktestTrade[]
  equity: BacktestEquityPoint[]
  unfilled: BacktestUnfilledOrder[]
  metrics: Record<string, number | null>
  warnings: string[]
  strategyVersion: string
  algorithmVersion: string
  inputDigest: string
  matchingRule: string
  executionMode: BacktestExecutionMode | null
  executionValidation: BacktestExecutionValidationView | null
  startingBudget: number | null
  budgetReferenceUsdt: number
  seed: number | null
  reconciliation: BacktestReconciliation
  funding: {
    enabled: boolean | null
    configuredEvents: number | null
    chargedEvents: number | null
    pnl: number | null
  }
  dataRange: {
    start: string | null
    end: string | null
    inputStart: string | null
    inputEnd: string | null
    bars: number | null
  }
  contract: UnknownRecord | null
}

export interface BacktestInstrumentSpec {
  instId: string
  marketType: string
  tickSz: number
  lotSz: number
  minSz: number
  ctVal: number
}

export interface BacktestContractDefaults {
  size: number
  priceTick: number
  minSize: number
  lotSize: number
}

export interface PendingBacktestSubmission {
  idempotencyKey: string
  inputSignature: string
  input: BacktestInput
  createdAt: string
}

const isRecord = (value: unknown): value is UnknownRecord => (
  value !== null && typeof value === 'object' && !Array.isArray(value)
)

const finite = (value: unknown): value is number => typeof value === 'number' && Number.isFinite(value)

function optionalNumber(value: unknown): number | null {
  if (finite(value)) return value
  if (typeof value === 'string' && value.trim() !== '') {
    const parsed = Number(value)
    return Number.isFinite(parsed) ? parsed : null
  }
  return null
}

function text(value: unknown): string | null {
  return typeof value === 'string' && value.trim() !== '' ? value : null
}

function instantText(value: unknown): string | null {
  if (typeof value === 'number' && Number.isFinite(value)) return new Date(value).toISOString()
  return text(value)
}

function errorText(value: unknown): string | null {
  const direct = text(value)
  if (direct) return direct
  if (!isRecord(value)) return null
  const code = text(value.code)
  const message = text(value.message) ?? text(value.detail)
  if (code && message) return `${code}: ${message}`
  return message ?? code
}

function numeric(value: unknown): number | null {
  if (value === '' || value === null || value === undefined || typeof value === 'boolean') return null
  const parsed = typeof value === 'number' ? value : Number(value)
  return Number.isFinite(parsed) ? parsed : null
}

function executionModeValue(value: unknown): BacktestExecutionMode | null {
  return value === 'research' || value === 'executable' ? value : null
}

function formExecutionMode(value: unknown): BacktestExecutionMode | null {
  if (value === undefined || value === null || value === '') return 'executable'
  return executionModeValue(value)
}

function parseTemplate(value: unknown): BacktestTemplate | null {
  if (!isRecord(value) || typeof value.id !== 'string' || value.id.trim() === '') return null
  const parameters: BacktestTemplateParameter[] = []
  if (Array.isArray(value.parameters)) {
    for (const item of value.parameters) {
      if (!isRecord(item) || typeof item.key !== 'string' || item.key.trim() === '') continue
      parameters.push({
        key: item.key,
        label: typeof item.label === 'string' ? item.label : undefined,
        type: typeof item.type === 'string' ? item.type : undefined,
        default: item.default,
        min: optionalNumber(item.min) ?? undefined,
        max: optionalNumber(item.max) ?? undefined,
        step: optionalNumber(item.step) ?? undefined,
      })
    }
  }
  const numberMap = (raw: unknown): Record<string, number> => {
    const result: Record<string, number> = {}
    if (!isRecord(raw)) return result
    for (const [key, entry] of Object.entries(raw)) {
      const parsed = optionalNumber(entry)
      if (parsed !== null) result[key] = parsed
    }
    return result
  }
  return {
    id: value.id,
    name: typeof value.name === 'string' ? value.name : undefined,
    className: typeof value.className === 'string' ? value.className : undefined,
    origin: typeof value.origin === 'string' ? value.origin : undefined,
    allowedBars: Array.isArray(value.allowedBars)
      ? value.allowedBars.filter((item): item is string => typeof item === 'string') : undefined,
    minimumBars: numberMap(value.minimumBars),
    warmupBars: numberMap(value.warmupBars),
    parameters,
    strategyVersion: typeof value.strategyVersion === 'string' ? value.strategyVersion : undefined,
    version: typeof value.version === 'string' ? value.version : undefined,
    versions: Array.isArray(value.versions)
      ? value.versions.filter((item): item is string => typeof item === 'string' && item.trim() !== '') : undefined,
    codeDigest: typeof value.codeDigest === 'string' ? value.codeDigest : undefined,
    retiredFor: Array.isArray(value.retiredFor)
      ? value.retiredFor.filter(isRecord).map(item => ({
        instId: typeof item.instId === 'string' ? item.instId : undefined,
        bar: typeof item.bar === 'string' ? item.bar : undefined,
      })) : undefined,
  }
}

export function parseBacktestCatalog(value: unknown): BacktestCatalog | null {
  if (!isRecord(value) || !Array.isArray(value.templates)) return null
  const templates = value.templates.map(parseTemplate).filter((item): item is BacktestTemplate => item !== null)
  if (templates.length === 0) return null
  const engine = isRecord(value.engine) ? {
    name: typeof value.engine.name === 'string' ? value.engine.name : undefined,
    version: typeof value.engine.version === 'string' ? value.engine.version : undefined,
    ctaVersion: typeof value.engine.ctaVersion === 'string' ? value.engine.ctaVersion : undefined,
    ctaCommit: typeof value.engine.ctaCommit === 'string' ? value.engine.ctaCommit : undefined,
  } : null
  const rules = isRecord(value.rules) ? value.rules : {}
  const rawSymbols = Array.isArray(rules.symbols)
    ? rules.symbols.filter((item): item is string => typeof item === 'string' && item.trim() !== '')
    : []
  const rawSwapSymbols = Array.isArray(rules.swapSymbols)
    ? rules.swapSymbols.filter((item): item is string => typeof item === 'string' && item.trim() !== '')
    : []
  const symbols = [...new Set([...rawSwapSymbols, ...rawSymbols])]
  const rawSettings = isRecord(rules.settings) ? rules.settings : {}
  const settings: BacktestCatalog['settings'] = {}
  for (const [key, entry] of Object.entries(rawSettings)) {
    if (!isRecord(entry)) continue
    settings[key] = {
      min: optionalNumber(entry.min) ?? undefined,
      max: optionalNumber(entry.max) ?? undefined,
      default: optionalNumber(entry.default) ?? undefined,
    }
  }
  const maxBars = optionalNumber(rules.maxBars)
  return {
    engine,
    templates,
    symbols: symbols.length > 0 ? symbols : [...BACKTEST_SYMBOLS],
    maxBars: maxBars !== null && maxBars >= 300 ? maxBars : 3000,
    settings,
  }
}

export function strategyVersionOf(template: BacktestTemplate | null | undefined, engine?: BacktestEngine | null): string {
  if (!template) return ''
  const declared = template.versions?.find(item => item.trim() !== '')
  if (declared) return declared.trim()
  if (template.version && template.version.trim() !== '') return template.version.trim()
  if (template.strategyVersion && template.strategyVersion.trim() !== '') return template.strategyVersion.trim()
  const ctaVersion = engine?.ctaVersion || engine?.version || ''
  const commit = typeof engine?.ctaCommit === 'string' ? engine.ctaCommit.slice(0, 12) : ''
  const suffix = [ctaVersion, commit].filter(Boolean).join('+')
  return suffix ? `${template.id}@${suffix}` : `${template.id}@unknown`
}

export function strategyVersionsFor(template: BacktestTemplate | null | undefined): string[] {
  if (!template) return []
  const versions = (template.versions ?? []).filter(item => item.trim() !== '')
  if (versions.length > 0) return versions
  const current = template.version || template.strategyVersion
  return current ? [current] : []
}

export function allowedBarsFor(template: BacktestTemplate | null | undefined): string[] {
  if (!template) return []
  if (Array.isArray(template.allowedBars) && template.allowedBars.length > 0) {
    return template.allowedBars.filter(bar => bar in BACKTEST_BARS)
  }
  return Object.keys(BACKTEST_BARS)
}

export function minimumBarsFor(template: BacktestTemplate | null | undefined, bar: string): number {
  return Math.max(300, optionalNumber(template?.minimumBars?.[bar]) ?? 300)
}

export function isTemplateRetired(template: BacktestTemplate | null | undefined, instId: string, bar: string): boolean {
  return Array.isArray(template?.retiredFor)
    && template.retiredFor.some(scope => scope?.instId === instId && scope?.bar === bar)
}

export function utcIsoFromLocalInput(value: unknown): string {
  if (typeof value !== 'string' || value.trim() === '') return ''
  const normalized = value.trim()
  const candidate = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/.test(normalized) ? `${normalized}:00Z`
    : /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}$/.test(normalized) ? `${normalized}Z` : normalized
  const parsed = Date.parse(candidate)
  return Number.isFinite(parsed) ? new Date(parsed).toISOString() : ''
}

export function barsForUtcRange(startAt: unknown, endAt: unknown, bar: string): number | null {
  const interval = BACKTEST_BARS[bar as keyof typeof BACKTEST_BARS]
  const start = Date.parse(utcIsoFromLocalInput(startAt))
  const end = Date.parse(utcIsoFromLocalInput(endAt))
  if (!interval || !Number.isFinite(start) || !Number.isFinite(end) || start >= end
    || start % interval !== 0 || end % interval !== 0) return null
  return (end - start) / interval + 1
}

export function validateBacktestInput(
  form: BacktestFormValues,
  template: BacktestTemplate | null | undefined,
  catalog: BacktestCatalog | null,
): string {
  if (!template) return '请选择已接入的策略版本。'
  if (!catalog) return '策略目录尚未加载。'
  const versions = strategyVersionsFor(template)
  if (versions.length > 0 && !versions.includes(String(form.strategyVersion ?? ''))) {
    return '请选择策略目录中允许的策略版本。'
  }
  if (!catalog.symbols.includes(form.instId)) return '请选择受支持的回测品种。'
  if (isTemplateRetired(template, form.instId, form.bar)) return '该策略版本已从当前品种和周期下架。'
  if (form.includeFunding && !form.instId.endsWith('-SWAP')) {
    return '现货回测仅支持交易成本口径；如需历史资金费，请选择 USDT 永续合约。'
  }
  if (!allowedBarsFor(template).includes(form.bar)) return '请选择该策略支持的 K 线周期。'
  const bars = numeric(form.bars)
  const minimum = minimumBarsFor(template, form.bar)
  if (!Number.isInteger(bars) || bars === null || bars < minimum || bars > catalog.maxBars) {
    return `K 线根数需为 ${minimum} 至 ${catalog.maxBars} 的整数。`
  }
  const capital = numeric(form.capital)
  if (capital === null || capital < 10 || capital > 100_000_000) {
    return '研究起始预算需为 10 至 100,000,000 USDT；200 USDT 仅作参考，不强制。'
  }
  const executionMode = formExecutionMode(form.executionMode)
  if (executionMode === null) return '执行口径仅支持无资金约束研究回放或资金规模可执行验证。'
  if (executionMode === 'executable') {
    const leverage = numeric(form.leverage ?? 1)
    if (leverage === null || leverage < 1 || leverage > 100) {
      return '可执行验证杠杆倍数需为 1 至 100。'
    }
    if (!form.instId.endsWith('-SWAP') && leverage !== 1) {
      return '现货可执行验证的购买力固定为本金，杠杆倍数必须为 1。'
    }
    const participation = numeric(form.maxVolumeParticipationRate ?? 0.01)
    if (participation === null || participation <= 0 || participation > 1) {
      return '单 K 线最大成交量参与率需大于 0 且不超过 1。'
    }
  }
  const rate = numeric(form.ratePercent)
  if (rate === null || rate < 0 || rate > 1) return '单边手续费率需为 0% 至 1%。'
  const slippage = numeric(form.slippage)
  if (slippage === null || slippage < 0 || slippage > 100_000) return '单边滑点需为 0 至 100,000 的有限数值。'
  const size = numeric(form.size)
  if (size === null || size < 0.000001 || size > 100) return '合约乘数需为 0.000001 至 100。'
  const priceTick = numeric(form.priceTick)
  if (priceTick === null || priceTick < 0.00000001 || priceTick > 10_000) return '最小价格步长需为 0.00000001 至 10,000。'
  const minSize = numeric(form.minSize)
  const lotSize = numeric(form.lotSize)
  if (minSize === null || minSize < 0.000001 || minSize > 100) return '最小下单量需为 0.000001 至 100。'
  if (lotSize === null || lotSize < 0.000001 || lotSize > 100) return '下单步长需为 0.000001 至 100。'
  if (lotSize > minSize) return '下单步长不能大于最小下单量。'
  const ratio = minSize / lotSize
  if (Math.abs(ratio - Math.round(ratio)) > 1e-7 * Math.max(1, Math.abs(ratio))) {
    return '最小下单量必须是下单步长的整数倍。'
  }
  const seed = numeric(form.seed)
  if (!Number.isInteger(seed) || seed === null || seed < 0 || seed > 2_147_483_647) {
    return '随机种子需为 0 至 2,147,483,647 的整数。'
  }
  const startRaw = typeof form.startAt === 'string' ? form.startAt.trim() : ''
  const endRaw = typeof form.endAt === 'string' ? form.endAt.trim() : ''
  if ((startRaw === '') !== (endRaw === '')) return '起止时间需同时填写或同时留空。'
  if (startRaw !== '' && endRaw !== '') {
    const start = Date.parse(utcIsoFromLocalInput(startRaw))
    const end = Date.parse(utcIsoFromLocalInput(endRaw))
    if (!Number.isFinite(start) || !Number.isFinite(end)) return '起止时间格式无效。'
    if (start >= end) return '数据区间起始时间必须早于结束时间。'
    const interval = BACKTEST_BARS[form.bar as keyof typeof BACKTEST_BARS]
    if (interval && (start % interval !== 0 || end % interval !== 0)) {
      return '起止时间必须与所选周期的整点边界对齐。'
    }
    const expectedBars = barsForUtcRange(startRaw, endRaw, form.bar)
    if (expectedBars === null) return '无法按所选周期计算完整输入区间的 K 线根数。'
    if (bars !== expectedBars) {
      return `起止区间（含预热）应为 ${expectedBars} 根 K 线，请同步 K 线根数。`
    }
  }
  return ''
}

export function buildBacktestInput(
  form: BacktestFormValues,
  template: BacktestTemplate,
  engine: BacktestEngine | null | undefined,
  parameters: Record<string, number | boolean>,
): BacktestInput {
  const startAt = utcIsoFromLocalInput(form.startAt)
  const endAt = utcIsoFromLocalInput(form.endAt)
  const executionMode = formExecutionMode(form.executionMode) ?? 'executable'
  return {
    templateId: template.id,
    instId: form.instId,
    bar: form.bar,
    bars: Number(form.bars),
    capital: Number(form.capital),
    executionMode,
    ...(executionMode === 'executable' ? {
      leverage: Number(form.leverage ?? 1),
      maxVolumeParticipationRate: Number(form.maxVolumeParticipationRate ?? 0.01),
    } : {}),
    rate: Number(form.ratePercent) / 100,
    slippage: Number(form.slippage),
    size: Number(form.size),
    priceTick: Number(form.priceTick),
    parameters: Object.fromEntries(Object.entries(parameters).map(([key, value]) => [
      key, typeof value === 'boolean' ? value : Number(value),
    ])),
    strategyVersion: typeof form.strategyVersion === 'string' && form.strategyVersion.trim() !== ''
      ? form.strategyVersion.trim() : strategyVersionOf(template, engine),
    seed: Number(form.seed),
    minSize: Number(form.minSize),
    lotSize: Number(form.lotSize),
    includeFunding: form.includeFunding === true,
    matchingRule: BACKTEST_MATCHING_RULE,
    ...(startAt && endAt ? { startAt, endAt } : {}),
  }
}

export function newIdempotencyKey(): string {
  const cryptoApi = globalThis.crypto
  if (cryptoApi && typeof cryptoApi.randomUUID === 'function') return `backtest-${cryptoApi.randomUUID()}`
  return `backtest-${Date.now()}-${Math.random().toString(36).slice(2, 12)}`
}

export function parseBacktestInstrumentSpec(value: unknown, expectedInstId: string): BacktestInstrumentSpec | null {
  if (!isRecord(value)) return null
  const wrapped = value.spotInstrument ?? value.swapInstrument ?? value.instrument ?? value.spec
  const source = isRecord(wrapped) ? (isRecord(wrapped.spec) ? wrapped.spec : wrapped) : value
  const instId = text(source.instId) ?? text(value.instId) ?? expectedInstId
  const marketType = text(value.marketType) ?? text(value.instType) ?? text(source.marketType)
    ?? (expectedInstId.endsWith('-SWAP') ? 'SWAP' : 'SPOT')
  const tickSz = pickNumber(source, ['tickSz', 'priceTick'])
  const lotSz = pickNumber(source, ['lotSz', 'lotSize'])
  const minSz = pickNumber(source, ['minSz', 'minSize'])
  const ctVal = pickNumber(source, ['ctVal', 'size']) ?? (marketType.toUpperCase() === 'SPOT' ? 1 : null)
  if (instId !== expectedInstId || !tickSz || !lotSz || !minSz || !ctVal
    || tickSz <= 0 || lotSz <= 0 || minSz <= 0 || ctVal <= 0) return null
  return { instId, marketType: marketType.toUpperCase(), tickSz, lotSz, minSz, ctVal }
}

export function defaultBacktestConstraints(spec: BacktestInstrumentSpec): BacktestContractDefaults {
  const minimumStep = 0.000001
  const lotSize = Math.max(spec.lotSz, minimumStep)
  let minSize = Math.max(spec.minSz, minimumStep)
  const ratio = minSize / lotSize
  if (Math.abs(ratio - Math.round(ratio)) > 1e-9 * Math.max(1, ratio)) {
    minSize = Number((Math.ceil(ratio) * lotSize).toFixed(12))
  }
  return {
    size: spec.ctVal,
    priceTick: Math.max(spec.tickSz, 0.00000001),
    minSize: Number(minSize.toFixed(12)),
    lotSize: Number(lotSize.toFixed(12)),
  }
}

export function backtestInputSignature(input: BacktestInput): string {
  return JSON.stringify(input)
}

export function createPendingBacktestSubmission(
  idempotencyKey: string,
  input: BacktestInput,
  createdAt: string,
): PendingBacktestSubmission {
  return {
    idempotencyKey,
    inputSignature: backtestInputSignature(input),
    input,
    createdAt,
  }
}

export function parsePendingBacktestSubmission(value: unknown): PendingBacktestSubmission | null {
  if (!isRecord(value) || !text(value.idempotencyKey) || !text(value.inputSignature)
    || !text(value.createdAt) || !isRecord(value.input)) return null
  const input = value.input
  if (text(input.templateId) === null || text(input.instId) === null || text(input.bar) === null
    || !finite(input.bars) || !finite(input.capital)) return null
  const executionMode = executionModeValue(input.executionMode)
  if (executionMode === null) return null
  if (executionMode === 'executable') {
    if (!finite(input.leverage) || input.leverage < 1 || input.leverage > 100
        || !finite(input.maxVolumeParticipationRate)
        || input.maxVolumeParticipationRate <= 0 || input.maxVolumeParticipationRate > 1) return null
    if (!String(input.instId).endsWith('-SWAP') && input.leverage !== 1) return null
  }
  const candidate = value as unknown as PendingBacktestSubmission
  if (backtestInputSignature(candidate.input) !== candidate.inputSignature) return null
  return candidate
}

export function pendingBacktestStorageKey(accountId: string): string {
  return `coinscope:research-backtest:pending:v1:${accountId}`
}

export function isExplicitBacktestRejection(status: unknown): boolean {
  return typeof status === 'number' && Number.isInteger(status) && status >= 400 && status < 500
    && status !== 408 && status !== 429
}

export function parseJobSnapshot(value: unknown): BacktestJobSnapshot | null {
  if (!isRecord(value)) return null
  const jobId = text(value.jobId) ?? text(value.id)
  const status = text(value.status)
  if (!jobId || !status) return null
  const rawEvents = Array.isArray(value.events) ? value.events : []
  const input = isRecord(value.input) ? value.input : null
  return {
    ...value,
    jobId,
    taskType: text(value.taskType) ?? text(value.jobType),
    idempotencyKey: text(value.idempotencyKey),
    status: status.toUpperCase(),
    statusLabel: text(value.statusLabel) ?? text(value.message),
    message: text(value.message),
    progress: optionalNumber(value.progress),
    strategyTemplateId: text(value.strategyTemplateId) ?? text(input?.templateId),
    inputDigest: text(value.inputDigest) ?? text(input?.inputDigest),
    requestDigest: text(value.requestDigest) ?? text(input?.requestDigest),
    strategyVersion: text(value.strategyVersion) ?? text(input?.strategyVersion),
    algorithmVersion: text(value.algorithmVersion),
    startingBudget: optionalNumber(value.startingBudget) ?? optionalNumber(input?.capital),
    budgetReferenceUsdt: optionalNumber(value.budgetReferenceUsdt),
    terminal: typeof value.terminal === 'boolean' ? value.terminal : null,
    cancelRequested: typeof value.cancelRequested === 'boolean' ? value.cancelRequested : null,
    createdAt: instantText(value.createdAt),
    startedAt: instantText(value.startedAt),
    finishedAt: instantText(value.finishedAt),
    error: errorText(value.error),
    input,
    result: value.result,
    events: rawEvents,
  }
}

export function parseJobList(value: unknown): BacktestJobSnapshot[] | null {
  if (!isRecord(value) || !Array.isArray(value.jobs)) return null
  const jobs: BacktestJobSnapshot[] = []
  for (const item of value.jobs) {
    const parsed = parseJobSnapshot(item)
    if (parsed) jobs.push(parsed)
  }
  return jobs
}

export function parseJobTypes(value: unknown): BacktestTypesSnapshot | null {
  if (!isRecord(value) || typeof value.jobsEnabled !== 'boolean' || typeof value.scheduleEnabled !== 'boolean'
    || !Array.isArray(value.types)) return null
  const types: BacktestTypeState[] = []
  for (const item of value.types) {
    if (!isRecord(item) || typeof item.taskType !== 'string' || item.taskType.trim() === '') continue
    types.push({
      taskType: item.taskType,
      configured: item.configured === true,
      enabled: item.enabled === true,
      reason: text(item.reason),
    })
  }
  return { jobsEnabled: value.jobsEnabled, scheduleEnabled: value.scheduleEnabled, types }
}

export function isTerminalStatus(status: string | null | undefined): boolean {
  return ['SUCCEEDED', 'COMPLETED', 'FAILED', 'CANCELLED', 'CANCELED'].includes((status || '').toUpperCase())
}

export function isFailedStatus(status: string | null | undefined): boolean {
  return ['FAILED', 'CANCELLED', 'CANCELED'].includes((status || '').toUpperCase())
}

function pickNumber(record: UnknownRecord, keys: string[]): number | null {
  for (const key of keys) {
    const parsed = optionalNumber(record[key])
    if (parsed !== null) return parsed
  }
  return null
}

function pickText(record: UnknownRecord, keys: string[]): string {
  for (const key of keys) {
    const parsed = text(record[key])
    if (parsed !== null) return parsed
  }
  return ''
}

function tradeRows(raw: unknown): BacktestTrade[] {
  if (!Array.isArray(raw)) return []
  return raw.filter(isRecord).map(item => ({
    tradeId: pickText(item, ['tradeId', 'id', 'orderId']),
    orderId: pickText(item, ['orderId', 'id']),
    datetime: pickText(item, ['datetime', 'time', 'date']),
    submittedAt: pickText(item, ['submittedAt', 'orderSubmittedAt']),
    barsToFill: pickNumber(item, ['barsToFill', 'delayBars']),
    zeroVolumeBars: pickNumber(item, ['zeroVolumeBars', 'delayedByZeroVolumeBars']),
    direction: pickText(item, ['direction', 'side', 'offset']),
    offset: pickText(item, ['offset', 'tradeOffset']),
    price: pickNumber(item, ['price', 'tradePrice']),
    volume: pickNumber(item, ['volume', 'size', 'quantity']),
    fee: pickNumber(item, ['fee', 'commission']),
    slippage: pickNumber(item, ['slippageCost', 'slippage']),
    fundingFee: pickNumber(item, ['fundingFee', 'funding']),
    netPnl: pickNumber(item, ['netPnl', 'pnl', 'realizedPnl']),
    cashFlow: pickNumber(item, ['cashFlow', 'cashflow']),
  }))
}

function equityRows(raw: unknown): BacktestEquityPoint[] {
  if (!Array.isArray(raw)) return []
  return raw.filter(isRecord).map(item => ({
    date: pickText(item, ['date', 'datetime', 'time']),
    balance: pickNumber(item, ['balance', 'equity', 'value']),
    drawdown: pickNumber(item, ['drawdown', 'dd']),
    netPnl: pickNumber(item, ['netPnl', 'pnl', 'net_pnl']),
  }))
}

function unfilledRows(raw: unknown): BacktestUnfilledOrder[] {
  if (!Array.isArray(raw)) return []
  return raw.filter(isRecord).map(item => {
    const requestedVolume = pickNumber(item, ['requestedVolume', 'volume', 'size', 'quantity'])
    const normalisedVolume = pickNumber(item, ['normalisedVolume', 'normalizedVolume'])
    return {
      datetime: pickText(item, ['datetime', 'time', 'date', 'submittedAt', 'at']),
      status: pickText(item, ['status']),
      reason: pickText(item, ['reason', 'code', 'status']),
      reasonCode: pickText(item, ['reasonCode', 'code', 'reason']),
      detail: pickText(item, ['detail', 'message', 'description'])
        || [
          pickText(item, ['status']), pickText(item, ['kind']), pickText(item, ['lastCheckedAt']),
          optionalNumber(item.zeroVolumeBars) !== null ? `零成交量 K 线 ${optionalNumber(item.zeroVolumeBars)} 根` : '',
        ].filter(Boolean).join(' · '),
      side: pickText(item, ['side', 'direction']),
      volume: normalisedVolume ?? requestedVolume,
      price: pickNumber(item, ['price', 'limitPrice']),
      requestedVolume,
      normalisedVolume,
      fillableVolume: pickNumber(item, ['fillableVolume', 'filledVolume', 'allowedVolume']),
      liquidityCap: pickNumber(item, ['liquidityCap', 'volumeCap', 'maxVolume']),
      requiredFunds: pickNumber(item, ['requiredFunds', 'requiredCapital', 'requiredMargin']),
      availableFunds: pickNumber(item, ['availableFunds', 'availableCapital', 'buyingPower']),
      occupiedFunds: pickNumber(item, ['occupiedFunds', 'occupiedCapital', 'occupiedMargin']),
      reservedFunds: pickNumber(item, ['reservedFunds', 'reservedCapital', 'reservedMargin']),
      liquidityBlockedBars: pickNumber(item, ['liquidityBlockedBars', 'volumeBlockedBars']),
    }
  })
}

export function backtestUnfilledReasonText(item: BacktestUnfilledOrder): string {
  const code = (item.reasonCode || item.reason || item.status).toUpperCase()
  if (code.includes('ZERO_VOLUME_AND_NO_PRICE_CROSS')) return '零成交量且未触及委托价，未成交'
  if (code.includes('ZERO_VOLUME')) return '零成交量 K 线，不成交'
  if (code.includes('LIQUIDITY') || code.includes('PARTICIPATION')) return '流动性受限'
  if (code.includes('INSUFFICIENT_FUNDS') || code.includes('INSUFFICIENT_AVAILABLE_FUNDS')
      || code.includes('INSUFFICIENT_CAPITAL') || code.includes('AVAILABLE_FUNDS_LIMIT')
      || code.includes('INSUFFICIENT_MARGIN') || code.includes('INSUFFICIENT_BUYING_POWER')
      || code.includes('CAPITAL_LIMIT') || code.includes('MARGIN_LIMIT')) return '资金不足'
  if (code.includes('BELOW_MIN_ORDER_SIZE')) return '低于最小下单量'
  if (code.includes('ORDER_ABOVE_MAX_SIZE')) return '超过单笔最大下单量'
  if (code.includes('NO_PRICE_CROSS')) return '未触及委托价'
  if (code.includes('NO_POSITION_TO_CLOSE')) return '无可平仓位'
  if (code.includes('OPEN_AT_END')) return '回测结束仍未成交'
  if (code.includes('CANCELLED_BY_STRATEGY')) return '策略撤单'
  if (code.includes('INVALID_ORDER_VOLUME')) return '委托数量无效'
  if (code.includes('INVALID_ORDER_PRICE')) return '委托价格无效'
  if (code.includes('ORDER_NOT_ACCEPTED')) return '委托未被撮合器接受'
  return item.reason || item.reasonCode || '原因未记录'
}

const METRIC_KEYS = [
  'totalReturn', 'endBalance', 'totalNetPnl', 'maxDrawdown', 'maxDdPercent', 'totalTradeCount',
  'totalCommission', 'totalSlippage', 'totalFunding', 'fundingPnl', 'totalDays', 'sharpeRatio',
  'winRate', 'profitFactor', 'averageTrade', 'closedTradeCount', 'openTradeCount', 'startingEquity',
  'tradeNetPnl', 'endingUnrealizedPnl', 'endingPosition',
] as const

function metricValues(result: UnknownRecord, startingBudget: number | null, equity: BacktestEquityPoint[]): Record<string, number | null> {
  const source = isRecord(result.statistics) ? result.statistics : isRecord(result.metrics) ? result.metrics : {}
  const metrics: Record<string, number | null> = {}
  for (const key of METRIC_KEYS) {
    const value = optionalNumber(source[key]) ?? optionalNumber(result[key])
    if (value !== null) metrics[key] = value
  }
  if (metrics.endBalance === undefined && equity.length > 0) metrics.endBalance = equity.at(-1)?.balance ?? null
  if (metrics.totalNetPnl === undefined) {
    const ending = metrics.endBalance
    if (ending !== null && ending !== undefined && startingBudget !== null) metrics.totalNetPnl = ending - startingBudget
  }
  if (metrics.totalReturn === undefined && startingBudget !== null && startingBudget !== 0) {
    const ending = metrics.endBalance
    if (ending !== null && ending !== undefined) metrics.totalReturn = (ending / startingBudget - 1) * 100
  }
  return metrics
}

function reconciliationFrom(
  result: UnknownRecord,
  startingBudget: number | null,
  equity: BacktestEquityPoint[],
  trades: BacktestTrade[],
): BacktestReconciliation {
  const supplied = isRecord(result.equityReconciliation) ? result.equityReconciliation : null
  if (supplied) {
    const startingEquity = pickNumber(supplied, ['startingEquity', 'startEquity', 'initialEquity', 'startingBudget'])
    const endingEquity = pickNumber(supplied, ['endingEquity', 'endEquity', 'finalEquity', 'endBalance'])
    const declaredEquityNetPnl = pickNumber(supplied, ['equityNetPnl', 'equityNetPnlSum', 'netPnlSum', 'equityPnl'])
    const tradeNetPnl = pickNumber(supplied, ['tradeNetPnl', 'tradeNetPnlSum', 'tradesNetPnl', 'tradePnl'])
    const equityNetPnl = declaredEquityNetPnl
      ?? (startingEquity !== null && endingEquity !== null ? endingEquity - startingEquity : null)
    const identityError = pickNumber(supplied, ['identityError', 'difference', 'mismatch', 'residual'])
    const reportedMinusLedger = pickNumber(supplied, ['reportedMinusLedger', 'ledgerError'])
    const maxDailyError = pickNumber(supplied, ['maxDailyError', 'dailyError'])
    const candidates = [identityError, reportedMinusLedger, maxDailyError].filter((item): item is number => item !== null)
    const difference = candidates.length > 0 ? Math.max(...candidates.map(Math.abs)) : null
    const reconciledRaw = supplied.reconciled ?? supplied.balanced ?? supplied.ok
    const reconciled = typeof reconciledRaw === 'boolean' ? reconciledRaw : null
    return {
      source: 'backend',
      startingEquity,
      endingEquity,
      equityNetPnl,
      tradeNetPnl,
      difference,
      identityError,
      reportedMinusLedger,
      maxDailyError,
      reconciled,
      identity: pickText(supplied, ['identity']),
    }
  }
  if (equity.length === 0 && trades.length === 0) {
    return { source: 'none', startingEquity: startingBudget, endingEquity: null, equityNetPnl: null,
      tradeNetPnl: null, difference: null, identityError: null, reportedMinusLedger: null,
      maxDailyError: null, reconciled: null, identity: '' }
  }
  const first = equity[0]
  const last = equity.at(-1)
  const startingEquity = startingBudget ?? first?.balance ?? null
  const endingEquity = last?.balance ?? null
  const equityPnlValues = equity.map(point => point.netPnl).filter((value): value is number => value !== null)
  const equityNetPnl = equityPnlValues.length > 0 ? equityPnlValues.reduce((sum, value) => sum + value, 0) : null
  const tradePnlValues = trades.map(trade => trade.netPnl)
  const tradeNetPnl = trades.length > 0 && tradePnlValues.every((value): value is number => value !== null)
    ? tradePnlValues.reduce((sum, value) => sum + value, 0) : null
  const difference = startingEquity !== null && endingEquity !== null && equityNetPnl !== null
    ? endingEquity - startingEquity - equityNetPnl : null
  const tolerance = 1e-6 * Math.max(1, Math.abs(endingEquity ?? 0), Math.abs(equityNetPnl ?? 0))
  return {
    source: 'derived',
    startingEquity,
    endingEquity,
    equityNetPnl,
    tradeNetPnl,
    difference,
    identityError: difference,
    reportedMinusLedger: null,
    maxDailyError: null,
    reconciled: difference === null ? null : Math.abs(difference) <= tolerance,
    identity: '',
  }
}

type StrictNullableNumber = { ok: true; value: number | null } | { ok: false }

function strictNullableNumber(record: UnknownRecord, keys: string[]): StrictNullableNumber {
  for (const key of keys) {
    if (!Object.hasOwn(record, key)) continue
    const value = record[key]
    if (value === null) return { ok: true, value: null }
    return finite(value) ? { ok: true, value } : { ok: false }
  }
  return { ok: false }
}

function strictCount(record: UnknownRecord, keys: string[]): number | null {
  for (const key of keys) {
    if (!Object.hasOwn(record, key)) continue
    const value = record[key]
    return typeof value === 'number' && Number.isInteger(value) && value >= 0 ? value : null
  }
  return null
}

function parseExecutionValidation(
  value: unknown,
  topLevelMode: BacktestExecutionMode,
): BacktestExecutionValidationView | null {
  if (!isRecord(value)) return null
  const mode = executionModeValue(value.mode)
  if (mode === null || mode !== topLevelMode) return null
  if (typeof value.capitalConstrained !== 'boolean' || typeof value.liquidityConstrained !== 'boolean'
      || typeof value.idealizedMatching !== 'boolean') return null
  const fundsModel = text(value.fundsModel)
  const matchingModel = text(value.matchingModel)
  if (!fundsModel || !matchingModel || !isRecord(value.constraints) || !isRecord(value.capitalUsage)
      || !isRecord(value.counts) || !Array.isArray(value.limitations)
      || value.limitations.length === 0
      || !value.limitations.every(item => typeof item === 'string' && item.trim() !== '')) return null

  const constraintsRaw = value.constraints
  const startingCapital = strictNullableNumber(constraintsRaw, ['startingCapital'])
  const leverage = strictNullableNumber(constraintsRaw, ['leverage'])
  const maxLeverage = strictNullableNumber(constraintsRaw, ['maxLeverage'])
  const spotBuyingPower = strictNullableNumber(constraintsRaw, ['spotBuyingPower'])
  const maxVolumeParticipationRate = strictNullableNumber(constraintsRaw, ['maxVolumeParticipationRate'])
  const liquidityPolicy = text(constraintsRaw.liquidityPolicy)
  const volumeUnit = text(constraintsRaw.volumeUnit)
  const quantityRule = text(constraintsRaw.quantityRule)
  if (!startingCapital.ok || !leverage.ok || !maxLeverage.ok || !spotBuyingPower.ok
      || !maxVolumeParticipationRate.ok || startingCapital.value === null || leverage.value === null
      || maxLeverage.value === null || maxVolumeParticipationRate.value === null
      || !liquidityPolicy || !volumeUnit || !quantityRule) return null
  const constrained = mode === 'executable'
  if (value.capitalConstrained !== constrained || value.liquidityConstrained !== constrained
      || !value.idealizedMatching || startingCapital.value <= 0 || leverage.value <= 0
      || maxLeverage.value <= 0
      || (constrained
        ? maxVolumeParticipationRate.value <= 0 || maxVolumeParticipationRate.value > 1
        : maxVolumeParticipationRate.value !== 0)) return null

  const usageRaw = value.capitalUsage
  const initialCapital = strictNullableNumber(usageRaw, ['initialCapital'])
  const endingOccupiedCapital = strictNullableNumber(usageRaw, ['endingOccupiedCapital'])
  const endingReservedCapital = strictNullableNumber(usageRaw, ['endingReservedCapital'])
  const endingAvailableCapital = strictNullableNumber(usageRaw, ['endingAvailableCapital'])
  const peakOrderNotional = strictNullableNumber(usageRaw, ['peakOrderNotional'])
  if (!initialCapital.ok || initialCapital.value === null
      || !endingOccupiedCapital.ok || endingOccupiedCapital.value === null
      || !endingReservedCapital.ok || endingReservedCapital.value === null
      || !endingAvailableCapital.ok || endingAvailableCapital.value === null
      || !peakOrderNotional.ok || peakOrderNotional.value === null) return null
  if (initialCapital.value !== startingCapital.value || peakOrderNotional.value < 0) return null

  const countsRaw = value.counts
  const rejectedOrders = strictCount(countsRaw, ['rejectedOrders'])
  const liquidityDeferredOrders = strictCount(countsRaw, ['liquidityDeferredOrders'])
  const unfilledAtEnd = strictCount(countsRaw, ['unfilledAtEnd'])
  if (rejectedOrders === null || liquidityDeferredOrders === null || unfilledAtEnd === null) return null

  return {
    mode,
    capitalConstrained: value.capitalConstrained,
    liquidityConstrained: value.liquidityConstrained,
    fundsModel,
    constraints: {
      startingCapital: startingCapital.value,
      leverage: leverage.value,
      maxLeverage: maxLeverage.value,
      spotBuyingPower: spotBuyingPower.value,
      liquidityPolicy,
      maxVolumeParticipationRate: maxVolumeParticipationRate.value,
      volumeUnit,
      quantityRule,
    },
    capitalUsage: {
      initialCapital: initialCapital.value,
      endingOccupiedCapital: endingOccupiedCapital.value,
      endingReservedCapital: endingReservedCapital.value,
      endingAvailableCapital: endingAvailableCapital.value,
      peakOrderNotional: peakOrderNotional.value,
    },
    counts: { rejectedOrders, liquidityDeferredOrders, unfilledAtEnd },
    matchingModel,
    idealizedMatching: value.idealizedMatching,
    limitations: [...value.limitations],
  }
}

export function normalizeBacktestResult(value: unknown): BacktestResultView | null {
  if (!isRecord(value)) return null
  const raw = isRecord(value.result) && !isRecord(value.trades) ? value.result : value
  const trades = tradeRows(raw.trades)
  const equity = equityRows(raw.equity)
  const unfilled = unfilledRows(raw.unfilledOrders ?? raw.unfilledReasons ?? raw.unfilled ?? raw.rejectedOrders)
  const startingBudget = pickNumber(raw, ['startingBudget', 'initialCapital', 'startingEquity'])
    ?? pickNumber(isRecord(raw.settings) ? raw.settings : {}, ['capital'])
    ?? pickNumber(isRecord(raw.data) ? raw.data : {}, ['startingBudget'])
  const budgetReferenceUsdt = pickNumber(raw, ['budgetReferenceUsdt']) ?? BUDGET_REFERENCE_USDT
  const fundingRaw = isRecord(raw.funding) ? raw.funding : {}
  const fundingEventsRaw = Array.isArray(fundingRaw.events) ? fundingRaw.events : null
  const funding = {
    enabled: typeof fundingRaw.enabled === 'boolean' ? fundingRaw.enabled : null,
    configuredEvents: pickNumber(fundingRaw, ['eventCount', 'configuredEvents', 'count'])
      ?? (Array.isArray(raw.fundingEvents) ? raw.fundingEvents.length : null),
    chargedEvents: pickNumber(fundingRaw, ['chargedCount', 'chargedEvents'])
      ?? (fundingEventsRaw ? fundingEventsRaw.length : null),
    pnl: pickNumber(fundingRaw, ['totalFee', 'pnl', 'totalPnl', 'fundingPnl'])
      ?? pickNumber(raw, ['totalFunding', 'fundingPnl'])
      ?? pickNumber(isRecord(raw.statistics) ? raw.statistics : {}, ['totalFunding']),
  }
  const dataRaw = isRecord(raw.data) ? raw.data : {}
  const engineRaw = isRecord(raw.engine) ? raw.engine : {}
  const warnings = Array.isArray(raw.warnings) ? raw.warnings.filter((item): item is string => typeof item === 'string')
    : Array.isArray(dataRaw.warnings) ? dataRaw.warnings.filter((item): item is string => typeof item === 'string') : []
  const contract = isRecord(raw.contract) ? raw.contract : null
  const executionMode = executionModeValue(raw.executionMode)
  const executionValidation = executionMode === null ? null : parseExecutionValidation(raw.executionValidation, executionMode)
  return {
    raw,
    trades,
    equity,
    unfilled,
    metrics: metricValues(raw, startingBudget, equity),
    warnings,
    strategyVersion: pickText(raw, ['strategyVersion', 'templateVersion']),
    algorithmVersion: pickText(raw, ['algorithmVersion', 'matchingRule'])
      || (typeof engineRaw.ctaCommit === 'string' ? engineRaw.ctaCommit : ''),
    inputDigest: pickText(raw, ['inputDigest']),
    matchingRule: pickText(raw, ['matchingRule']),
    executionMode,
    executionValidation,
    startingBudget,
    budgetReferenceUsdt,
    seed: pickNumber(raw, ['seed']),
    reconciliation: reconciliationFrom(raw, startingBudget, equity, trades),
    funding,
    dataRange: {
      start: pickText(dataRaw, ['start', 'from', 'startAt']) || null,
      end: pickText(dataRaw, ['end', 'to', 'endAt']) || null,
      inputStart: pickText(dataRaw, ['rangeStart']) || null,
      inputEnd: pickText(dataRaw, ['rangeEnd']) || null,
      bars: pickNumber(dataRaw, ['bars', 'actualBars']) ?? pickNumber(raw, ['actualBars']),
    },
    contract: contract ?? null,
  }
}

export function jobStatusLabel(status: string, statusLabel?: string | null): string {
  if (statusLabel && statusLabel.trim() !== '') return statusLabel
  const labels: Record<string, string> = {
    QUEUED: '排队中', PENDING: '等待中', CLAIMED: '已领取', RUNNING: '运行中', RETRYING: '重试中',
    CANCEL_REQUESTED: '已请求取消', SUCCEEDED: '已完成', COMPLETED: '已完成',
    FAILED: '失败', CANCELLED: '已取消', CANCELED: '已取消', DISABLED: '已停用',
  }
  return labels[status.toUpperCase()] ?? status
}

export function csvCell(value: unknown): string {
  if (value === null || value === undefined) return ''
  const raw = String(value)
  return /[",\r\n]/.test(raw) ? `"${raw.replaceAll('"', '""')}"` : raw
}

export function tradesCsv(result: BacktestResultView, job?: BacktestJobSnapshot | null): string {
  const header = ['jobId', 'inputDigest', 'strategyVersion', 'tradeId', 'datetime', 'direction', 'offset',
    'price', 'volume', 'fee', 'slippage', 'fundingFee', 'netPnl', 'cashFlow', 'orderId', 'submittedAt',
    'barsToFill', 'zeroVolumeBars']
  const rows = result.trades.map(trade => [
    job?.jobId ?? '', job?.inputDigest ?? result.inputDigest, job?.strategyVersion ?? result.strategyVersion,
    trade.tradeId, trade.datetime, trade.direction, trade.offset, trade.price, trade.volume,
    trade.fee, trade.slippage, trade.fundingFee, trade.netPnl, trade.cashFlow, trade.orderId,
    trade.submittedAt, trade.barsToFill, trade.zeroVolumeBars,
  ].map(csvCell).join(','))
  return [header.join(','), ...rows].join('\r\n')
}

export function exportUrl(jobId: string, format: 'csv' | 'json'): string {
  return `/api${BACKTEST_API_PATH}/${encodeURIComponent(jobId)}/export?format=${format}`
}
