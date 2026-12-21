import type { ResearchMarketSettings } from '../types/researchJobs.ts'

export type MarketStateName = 'trend' | 'range' | 'unknown'

export interface MarketStateEffectiveSamples {
  closedCandles: number
  requiredCandles: number
  warmupCandles: number
  pairedCandles: number
  pairing: string
}

export interface MarketStateOutcome {
  market: string
  code: string | null
  timeframe: string
  cutoff: string
  observedAt: string | null
  state: MarketStateName
  stateSource: string | null
  unknown: boolean
  evidence: Record<string, unknown>
  effectiveSamples: MarketStateEffectiveSamples
  dataQuality: Record<string, unknown>
  dataQualityStatus: MarketStateQuality
  resultDataQuality: Record<string, unknown> | null
  dataRange: { start: string; end: string } | null
  inputDigest: string | null
  algorithmVersion: string | null
}

type UnknownRecord = Record<string, unknown>
type MarketStateQualityStatus = 'ready' | 'stale' | 'unavailable' | 'unsupported' | 'unknown'

export interface MarketStateQuality {
  candles: MarketStateQualityStatus
  pairedCandles: MarketStateQualityStatus
  orderFlow: MarketStateQualityStatus
  funding: MarketStateQualityStatus
  source: string | null
}

const isRecord = (value: unknown): value is UnknownRecord => (
  value !== null && typeof value === 'object' && !Array.isArray(value)
)

const invalid = (message: string): never => {
  throw new Error(message)
}

const text = (value: unknown, field: string): string => (
  typeof value === 'string' && value.trim() !== '' ? value : invalid(`市场状态缺少 ${field}`)
)

const optionalText = (value: unknown, field: string): string | null => {
  if (value === null || value === undefined) return null
  return typeof value === 'string' ? value : invalid(`市场状态字段 ${field} 无效`)
}

const optionalInstant = (value: unknown, field: string): string | null => {
  const valueText = optionalText(value, field)
  if (valueText === null || valueText === '') return null
  return Number.isFinite(Date.parse(valueText)) ? valueText : invalid(`市场状态时间 ${field} 无效`)
}

const nonNegativeInteger = (value: unknown, field: string): number => (
  typeof value === 'number' && Number.isInteger(value) && value >= 0
    ? value : invalid(`市场状态字段 ${field} 无效`)
)

const stateName = (value: unknown): MarketStateName => {
  if (value === null || value === undefined || value === '') return 'unknown'
  if (value === 'trend' || value === 'range' || value === 'unknown') return value
  if (value === 'transition') return 'unknown'
  return invalid('市场状态值无效，不会默认填充为趋势')
}

const QUALITY_STATUSES: readonly MarketStateQualityStatus[] = [
  'ready', 'stale', 'unavailable', 'unsupported', 'unknown',
]

const qualityStatus = (
  quality: UnknownRecord,
  key: keyof Omit<MarketStateQuality, 'source'>,
): MarketStateQualityStatus => {
  const value = quality[key]
  if (typeof value === 'string' && (QUALITY_STATUSES as readonly string[]).includes(value)) {
    return value as MarketStateQualityStatus
  }
  if (value === null || value === undefined) return 'unknown'
  return invalid(`市场状态数据质量字段 ${key} 无效`)
}

export const marketStateQuality = (value: unknown, field: string): MarketStateQuality => {
  if (!isRecord(value)) return invalid(`市场状态缺少 ${field}`)
  const source = value.source
  if (source !== undefined && source !== null && typeof source !== 'string') {
    return invalid(`市场状态字段 ${field}.source 无效`)
  }
  return {
    candles: qualityStatus(value, 'candles'),
    pairedCandles: qualityStatus(value, 'pairedCandles'),
    orderFlow: qualityStatus(value, 'orderFlow'),
    funding: qualityStatus(value, 'funding'),
    source: source ?? null,
  }
}

export const marketStateLabel = (state: string): string => {
  if (state === 'trend') return '趋势'
  if (state === 'range') return '震荡'
  return '未知'
}

export const marketStateTone = (state: string): string => {
  if (state === 'trend') return 'positive'
  if (state === 'range') return 'active'
  return ''
}

export function normalizeMarketStateOutcome(result: unknown): MarketStateOutcome {
  if (!isRecord(result)) return invalid('市场状态结果无效')
  const output = isRecord(result.output) ? result.output : result
  const summary = output.marketState
  if (!isRecord(summary)) return invalid('结果中没有市场状态摘要')
  const state = stateName(summary.state)
  const samples = summary.effectiveSamples
  if (!isRecord(samples)) return invalid('市场状态缺少有效样本数')
  const effectiveSamples: MarketStateEffectiveSamples = {
    closedCandles: nonNegativeInteger(samples.closedCandles, 'effectiveSamples.closedCandles'),
    requiredCandles: nonNegativeInteger(samples.requiredCandles, 'effectiveSamples.requiredCandles'),
    warmupCandles: nonNegativeInteger(samples.warmupCandles, 'effectiveSamples.warmupCandles'),
    pairedCandles: nonNegativeInteger(samples.pairedCandles, 'effectiveSamples.pairedCandles'),
    pairing: text(samples.pairing, 'effectiveSamples.pairing'),
  }
  if (!isRecord(summary.evidence)) return invalid('市场状态缺少指标依据')
  if (!isRecord(summary.dataQuality)) return invalid('市场状态缺少数据质量')
  const dataQualityStatus = marketStateQuality(summary.dataQuality, 'dataQuality')
  const rangeValue = summary.dataRange
  const dataRange = isRecord(rangeValue)
    ? { start: text(rangeValue.start, 'dataRange.start'), end: text(rangeValue.end, 'dataRange.end') }
    : null
  const resultQuality = isRecord(result.dataQuality) ? result.dataQuality : null
  return {
    market: text(summary.market, 'market'),
    code: optionalText(summary.code, 'code'),
    timeframe: text(summary.timeframe, 'timeframe'),
    cutoff: text(summary.cutoff, 'cutoff'),
    observedAt: optionalInstant(summary.observedAt, 'observedAt'),
    state,
    stateSource: optionalText(summary.stateSource, 'stateSource'),
    unknown: state === 'unknown' || summary.unknown === true,
    evidence: summary.evidence,
    effectiveSamples,
    dataQuality: summary.dataQuality,
    dataQualityStatus,
    resultDataQuality: resultQuality,
    dataRange,
    inputDigest: optionalText(result.inputDigest, 'inputDigest') ?? optionalText(output.inputDigest, 'inputDigest'),
    algorithmVersion: optionalText(result.algorithmVersion, 'algorithmVersion')
      ?? optionalText(output.algorithmVersion, 'algorithmVersion'),
  }
}

export function safeMarketStateOutcome(result: unknown): MarketStateOutcome | null {
  try {
    return normalizeMarketStateOutcome(result)
  } catch {
    return null
  }
}

export function marketStateQuery(filters: { market?: string; from?: string; to?: string } = {}): string {
  const query = new URLSearchParams()
  if (filters.market) query.set('market', filters.market)
  if (filters.from) query.set('from', filters.from)
  if (filters.to) query.set('to', filters.to)
  return query.toString()
}

export function marketSetting(settings: ResearchMarketSettings | null, instId: string): boolean {
  return settings?.markets.find(item => item.instId === instId)?.enabled ?? false
}
