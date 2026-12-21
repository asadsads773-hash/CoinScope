import type {
  AttributionDimensionKey,
  AttributionKind,
  CompleteIncomeAttribution,
  IncomeAttribution,
  IncomeAttributionDimension,
  IncomeAttributionItem,
  IncomeAttributionReason,
  IncomeAttributionRow,
  FrozenStrategyVersion,
  TradingEnvironment,
} from '../types/income.ts'

type UnknownRecord = Record<string, unknown>

const isRecord = (value: unknown): value is UnknownRecord => (
  value !== null && typeof value === 'object' && !Array.isArray(value)
)
const isTradingEnvironment = (value: unknown): value is TradingEnvironment => (
  value === 'DEMO' || value === 'REAL'
)
const finite = (value: unknown): value is number => (
  typeof value === 'number' && Number.isFinite(value)
)
const count = (value: unknown): value is number => (
  typeof value === 'number' && Number.isInteger(value) && value >= 0
)
const digest = (value: unknown): value is string => (
  typeof value === 'string' && /^sha256:[0-9a-f]{64}$/.test(value)
)
const same = (left: number, right: number): boolean => Math.abs(left - right)
  <= Math.max(1e-9, Math.max(Math.abs(left), Math.abs(right)) * 1e-12)
const SEVEN_DAYS = 7 * 24 * 60 * 60 * 1000
const KINDS: AttributionKind[] = ['STRATEGY', 'MANUAL', 'UNMATCHED', 'FUNDING_UNALLOCATED']
const DIRECTION_VALUES = ['LONG', 'SHORT', 'UNATTRIBUTED']

const isKind = (value: unknown): value is AttributionKind => (
  typeof value === 'string' && KINDS.includes(value as AttributionKind)
)
const nullableString = (value: unknown): value is string | null => (
  value === null || typeof value === 'string'
)
const nullableDigest = (value: unknown): value is string | null => (
  value === null || digest(value)
)
const validDirection = (value: unknown): boolean => (
  value === null || (typeof value === 'string' && DIRECTION_VALUES.includes(value))
)

function validRow(value: unknown): value is IncomeAttributionRow {
  if (!isRecord(value)
    || typeof value.key !== 'string'
    || typeof value.label !== 'string'
    || !isKind(value.kind)
    || typeof value.instId !== 'string'
    || !validDirection(value.direction)
    || !count(value.billCount)
    || !finite(value.grossRealizedPnl)
    || !finite(value.tradingFees)
    || !finite(value.fundingPnl)
    || !finite(value.netRealizedPnl)
    || typeof value.attributed !== 'boolean'
    || !nullableString(value.sessionId)
    || !nullableString(value.strategyVersionId)
    || !nullableString(value.strategyName)
    || !nullableString(value.templateId)
    || !nullableString(value.bar)
    || !nullableDigest(value.parametersDigest)
    || !nullableString(value.frozenAt)) return false
  if (!same(value.grossRealizedPnl + value.tradingFees + value.fundingPnl, value.netRealizedPnl)) return false
  if (value.kind === 'STRATEGY' && (typeof value.strategyVersionId !== 'string' || !value.strategyVersionId)) return false
  return true
}

function validDimension(
  value: unknown,
  expected: IncomeAttributionDimension['dimension'],
): value is IncomeAttributionDimension {
  if (!isRecord(value)
    || value.dimension !== expected
    || !finite(value.attributedNet)
    || !finite(value.unattributedNet)
    || !finite(value.totalNet)
    || !finite(value.difference)
    || value.reconciles !== true
    || value.difference !== 0
    || !Array.isArray(value.rows)
    || !value.rows.every(validRow)) return false
  const rows = value.rows as IncomeAttributionRow[]
  if (!same(value.attributedNet + value.unattributedNet, value.totalNet)) return false
  const net = rows.reduce((sum, row) => sum + row.netRealizedPnl, 0)
  const attributed = rows.filter(row => row.attributed).reduce((sum, row) => sum + row.netRealizedPnl, 0)
  const unattributed = rows.filter(row => !row.attributed).reduce((sum, row) => sum + row.netRealizedPnl, 0)
  return same(net, value.totalNet) && same(attributed, value.attributedNet) && same(unattributed, value.unattributedNet)
}

function validItem(value: unknown): value is IncomeAttributionItem {
  if (!isRecord(value)
    || typeof value.billId !== 'string' || !value.billId
    || !finite(value.ts) || !Number.isInteger(value.ts)
    || typeof value.instId !== 'string'
    || typeof value.subType !== 'string'
    || typeof value.trade !== 'boolean'
    || typeof value.funding !== 'boolean'
    || value.trade === value.funding
    || !finite(value.pnl)
    || !finite(value.fee)
    || !finite(value.net)
    || !finite(value.balanceChange)
    || !isKind(value.attributionKind)
    || typeof value.reason !== 'string' || !value.reason
    || typeof value.matchSource !== 'string'
    || !nullableString(value.sessionId)
    || !nullableString(value.strategyVersionId)
    || !nullableString(value.strategyName)
    || !nullableString(value.templateId)
    || !nullableString(value.bar)
    || !validDirection(value.direction)
    || !nullableString(value.orderId)
    || !nullableString(value.clientOrderId)
    || !nullableString(value.fillId)
    || (value.price !== null && !finite(value.price))
    || (value.volume !== null && !finite(value.volume))) return false
  if (!same(value.pnl + value.fee, value.net)) return false
  if (value.attributionKind === 'STRATEGY'
    && (typeof value.strategyVersionId !== 'string' || !value.strategyVersionId)) return false
  return true
}

function validReason(value: unknown): value is IncomeAttributionReason {
  return isRecord(value)
    && typeof value.code === 'string' && value.code.length > 0
    && typeof value.label === 'string'
    && isKind(value.kind)
    && count(value.billCount)
    && finite(value.netRealizedPnl)
}

function validVersion(value: unknown): value is FrozenStrategyVersion {
  return isRecord(value)
    && typeof value.versionId === 'string' && value.versionId.length > 0
    && typeof value.sessionId === 'string'
    && typeof value.strategyName === 'string'
    && typeof value.templateId === 'string'
    && typeof value.instId === 'string'
    && typeof value.bar === 'string'
    && digest(value.parametersDigest)
    && typeof value.frozenAt === 'string'
    && typeof value.snapshotSource === 'string'
}

export function isIncomeAttribution(
  data: unknown,
  environment: TradingEnvironment,
  asOf?: string,
): data is IncomeAttribution {
  if (!isRecord(data)
    || !isTradingEnvironment(environment)
    || data.currency !== 'USDT'
    || data.scope !== 'INCOME_ATTRIBUTION_7D'
    || data.environment !== environment
    || typeof data.from !== 'string'
    || typeof data.asOf !== 'string'
    || !finite(data.asOfMillis)
    || !Number.isInteger(data.asOfMillis)) return false
  const from = Date.parse(data.from)
  const parsedAsOf = Date.parse(data.asOf)
  if (!Number.isFinite(from)
    || !Number.isFinite(parsedAsOf)
    || parsedAsOf !== data.asOfMillis
    || from !== parsedAsOf - SEVEN_DAYS
    || (asOf !== undefined && data.asOf !== asOf)) return false
  if (data.complete === false) return typeof data.message === 'string'
  if (data.complete !== true
    || !count(data.billCount)
    || !count(data.tradeBillCount)
    || !count(data.fundingBillCount)
    || !finite(data.netRealizedPnl)
    || !finite(data.grossRealizedPnl)
    || !finite(data.tradingFees)
    || !finite(data.fundingPnl)
    || !count(data.fillCount)
    || !count(data.fillDuplicateIgnoredCount)
    || data.fillScanComplete !== true
    || !nullableDigest(data.fillSetDigest)
    || !nullableDigest(data.billSetDigest)
    || typeof data.accountId !== 'string' || !data.accountId
    || !same(data.grossRealizedPnl + data.tradingFees + data.fundingPnl, data.netRealizedPnl)
    || !Array.isArray(data.items)
    || !data.items.every(validItem)
    || !Array.isArray(data.reasons)
    || !data.reasons.every(validReason)
    || !Array.isArray(data.frozenVersions)
    || !data.frozenVersions.every(validVersion)
    || typeof data.message !== 'string'
    || !isRecord(data.dimensions)) return false
  const dimensions = data.dimensions
  if (!validDimension(dimensions.market, 'MARKET')
    || !validDimension(dimensions.direction, 'DIRECTION')
    || !validDimension(dimensions.strategy, 'STRATEGY')) return false
  const items = data.items as IncomeAttributionItem[]
  const billIds = new Set(items.map(item => item.billId))
  if (billIds.size !== items.length) return false
  if (items.length !== data.billCount
    || items.filter(item => item.trade).length !== data.tradeBillCount
    || items.filter(item => item.funding).length !== data.fundingBillCount) return false
  const itemNet = items.reduce((sum, item) => sum + item.net, 0)
  const net = data.netRealizedPnl
  if (!finite(net) || !same(itemNet, net)) return false
  return [dimensions.market, dimensions.direction, dimensions.strategy]
    .every(dimension => same(dimension.totalNet, net))
}

export function normalizeIncomeAttribution(
  data: unknown,
  environment: TradingEnvironment,
  asOf?: string,
): CompleteIncomeAttribution | null {
  if (!isIncomeAttribution(data, environment, asOf) || !data.complete) return null
  return data
}

export function attributionItemsForRow(
  dimension: AttributionDimensionKey,
  row: IncomeAttributionRow,
  items: IncomeAttributionItem[],
): IncomeAttributionItem[] {
  if (dimension === 'market') {
    return row.key === 'UNKNOWN'
      ? items.filter(item => !item.instId)
      : items.filter(item => item.instId === row.key)
  }
  if (dimension === 'direction') {
    return row.key === 'UNATTRIBUTED'
      ? items.filter(item => item.direction === null || item.direction === 'UNATTRIBUTED')
      : items.filter(item => item.direction === row.key)
  }
  if (row.kind === 'STRATEGY') {
    return items.filter(item => (
      item.attributionKind === 'STRATEGY' && item.strategyVersionId === row.strategyVersionId
    ))
  }
  return items.filter(item => item.attributionKind === row.kind)
}

export function attributionKindLabel(kind: AttributionKind): string {
  switch (kind) {
    case 'STRATEGY':
      return '策略版本'
    case 'MANUAL':
      return '人工交易'
    case 'UNMATCHED':
      return '未唯一匹配'
    case 'FUNDING_UNALLOCATED':
      return '无法拆分资金费'
  }
}

export function attributionDirectionLabel(value: string | null): string {
  if (value === 'LONG') return '多头 / 买入'
  if (value === 'SHORT') return '空头 / 卖出'
  return '无方向或未归属'
}
