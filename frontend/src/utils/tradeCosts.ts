import type {
  CompleteTradeCosts,
  TradeCostAudit,
  TradeCostEnvelope,
  TradeCostEstimate,
  TradeCostEstimatePolicy,
  TradeCostExecution,
  TradeCostFormulas,
  TradeCostItem,
  TradeCostReconciliation,
  TradeCostReference,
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
const nullableBoolean = (value: unknown): value is boolean | null => (
  value === null || typeof value === 'boolean'
)
const nullableText = (value: unknown): value is string | null => (
  value === null || typeof value === 'string'
)
const digest = (value: unknown): value is string => (
  typeof value === 'string' && /^sha256:[0-9a-f]{64}$/.test(value)
)
const same = (left: number, right: number): boolean => Math.abs(left - right)
  <= Math.max(1e-9, Math.max(Math.abs(left), Math.abs(right)) * 1e-12)
const SEVEN_DAYS = 7 * 24 * 60 * 60 * 1000

export function isTradeCostEnvelope(
  data: unknown,
  environment: TradingEnvironment,
): data is TradeCostEnvelope {
  if (!isRecord(data)
    || !isTradingEnvironment(environment)
    || !isTradingEnvironment(data.environment)
    || data.environment !== environment
    || data.currency !== 'USDT'
    || data.scope !== 'TRADE_COST_7D'
    || data.costTreatment !== 'BILL_ACTUAL_PLUS_ANALYSIS_ONLY_ESTIMATE'
    || data.fundingTreatment !== 'ACCOUNT_FUNDING_NOT_ALLOCATED_TO_FILL'
    || typeof data.complete !== 'boolean'
    || typeof data.asOf !== 'string'
    || typeof data.from !== 'string') return false
  const asOf = Date.parse(data.asOf)
  const from = Date.parse(data.from)
  return Number.isFinite(asOf)
    && typeof data.asOfMillis === 'number'
    && Number.isInteger(data.asOfMillis)
    && data.asOfMillis === asOf
    && Number.isFinite(from)
    && from === asOf - SEVEN_DAYS
}

function validPolicy(value: unknown): value is TradeCostEstimatePolicy {
  if (!isRecord(value)) return false
  const immediate = value.immediatePolicies
  return value.source === 'PERSISTED_ORDER_INTENT_ARRIVAL_BOOK'
    && value.maxQuoteAgeMillis === 65000
    && Array.isArray(immediate)
    && immediate.length === 2
    && immediate.includes('FOK_ENTRY')
    && immediate.includes('IOC_EXIT')
    && value.passiveOrdersEstimated === false
    && value.positiveSign === 'ADVERSE'
}

function validExecution(value: unknown): value is TradeCostExecution {
  if (!isRecord(value)
    || !finite(value.price) || value.price <= 0
    || !finite(value.contracts) || value.contracts <= 0
    || !finite(value.contractValue) || value.contractValue <= 0
    || !finite(value.baseQuantity) || value.baseQuantity <= 0
    || !finite(value.notionalUsdt) || value.notionalUsdt <= 0
    || value.source !== 'FILL_HISTORY') return false
  const baseQuantity = value.contracts * value.contractValue
  return same(value.baseQuantity, baseQuantity)
    && same(value.notionalUsdt, value.price * baseQuantity)
}

function validReference(value: unknown): value is TradeCostReference {
  if (!isRecord(value)
    || value.source !== 'ARRIVAL_BOOK'
    || typeof value.usedForExecutionEstimate !== 'boolean'
    || !nullableText(value.reason)
    || typeof value.quoteAt !== 'string'
    || !finite(value.bid) || value.bid <= 0
    || !finite(value.ask) || value.ask <= value.bid
    || !finite(value.mid) || value.mid <= 0
    || !finite(value.nearTouch) || value.nearTouch <= 0
    || !finite(value.quotedSpreadPrice) || value.quotedSpreadPrice < 0
    || !finite(value.quotedSpreadBps) || value.quotedSpreadBps < 0
    || typeof value.quoteAtMillis !== 'number'
    || !Number.isInteger(value.quoteAtMillis)
    || typeof value.quoteLagMillis !== 'number'
    || !Number.isInteger(value.quoteLagMillis)) return false
  const quoteAt = Date.parse(value.quoteAt)
  if (!Number.isFinite(quoteAt)
    || value.quoteAtMillis !== quoteAt
    || !same(value.mid, (value.bid + value.ask) / 2)
    || !same(value.quotedSpreadPrice, value.ask - value.bid)
    || !same(value.quotedSpreadBps, value.quotedSpreadPrice / value.mid * 10000)
    || (value.usedForExecutionEstimate
      && (value.quoteLagMillis < 0 || value.quoteLagMillis > 65000))) return false
  return !value.usedForExecutionEstimate || value.reason === null
}

function validEstimated(value: unknown): value is TradeCostEstimate {
  if (!isRecord(value)
    || value.benchmark !== 'ORDER_INTENT_QUOTE_MID'
    || value.costSign !== 'POSITIVE_ADVERSE'
    || value.includedInActualNet !== false
    || !finite(value.halfSpreadBps)
    || !finite(value.halfSpreadUsdt)
    || !finite(value.slippageBps)
    || !finite(value.slippageUsdt)
    || !finite(value.totalDeviationBps)
    || !finite(value.totalDeviationUsdt)) return false
  return same(value.halfSpreadBps + value.slippageBps, value.totalDeviationBps)
    && same(value.halfSpreadUsdt + value.slippageUsdt, value.totalDeviationUsdt)
}

function validReconciliation(value: unknown): value is TradeCostReconciliation {
  if (!isRecord(value)
    || typeof value.fillMatched !== 'boolean'
    || !nullableBoolean(value.billIdMatched)
    || !nullableBoolean(value.feeMatched)
    || !nullableBoolean(value.realizedPnlMatched)
    || !nullableBoolean(value.priceQuantityMatched)
    || typeof value.reconciled !== 'boolean') return false
  return !value.reconciled || (
    value.fillMatched
    && value.billIdMatched !== false
    && value.feeMatched === true
    && value.realizedPnlMatched === true
    && value.priceQuantityMatched !== false
  )
}

function validItem(value: unknown, fromMillis: number, asOfMillis: number): value is TradeCostItem {
  if (!isRecord(value)
    || typeof value.billId !== 'string'
    || value.billId.length === 0
    || typeof value.billTs !== 'number'
    || !Number.isInteger(value.billTs)
    || value.billTs < fromMillis
    || value.billTs > asOfMillis
    || typeof value.instId !== 'string'
    || typeof value.orderId !== 'string'
    || !nullableText(value.clientOrderId)
    || !nullableText(value.exchangeTradeId)
    || !nullableText(value.fillId)
    || typeof value.positionEffect !== 'string'
    || !['OPEN', 'CLOSE', 'UNKNOWN'].includes(value.positionEffect)
    || typeof value.side !== 'string'
    || !['BUY', 'SELL', 'UNKNOWN'].includes(value.side)) return false
  const side = value.side
  if (side !== 'BUY' && side !== 'SELL' && side !== 'UNKNOWN') return false
  const actual = value.actual
  if (!isRecord(actual)
    || !finite(actual.realizedPnl)
    || !finite(actual.feeSigned)
    || !finite(actual.balanceChange)
    || !finite(actual.netAfterFee)
    || !same(actual.realizedPnl + actual.feeSigned, actual.netAfterFee)
    || !same(actual.balanceChange, actual.netAfterFee)) return false
  const execution = value.execution
  const reference = value.reference
  const estimated = value.estimated
  const reconciliation = value.reconciliation
  if ((execution !== null && !validExecution(execution))
    || (reference !== null && !validReference(reference))
    || (estimated !== null && !validEstimated(estimated))
    || !nullableText(value.estimateUnavailableReason)
    || !validReconciliation(reconciliation)) return false
  if (reconciliation.reconciled
    && (value.side === 'UNKNOWN' || value.positionEffect === 'UNKNOWN')) return false
  if (!reconciliation.fillMatched
    && (execution !== null || reference !== null || estimated !== null)) return false
  if (reference !== null
    && validReference(reference)
    && reference.quoteLagMillis !== value.billTs - reference.quoteAtMillis) return false
  if (estimated !== null) {
    if ((side !== 'BUY' && side !== 'SELL')
      || execution === null
      || reference === null
      || !validExecution(execution)
      || !validReference(reference)
      || !validEstimated(estimated)) return false
    const formulas = tradeCostFormulas({ side, execution, reference, estimated })
    const validFormulas = formulas !== null
      && same(formulas.halfSpreadBps, estimated.halfSpreadBps)
      && same(formulas.halfSpreadUsdt, estimated.halfSpreadUsdt)
      && same(formulas.slippageBps, estimated.slippageBps)
      && same(formulas.slippageUsdt, estimated.slippageUsdt)
      && same(formulas.totalDeviationBps, estimated.totalDeviationBps)
      && same(formulas.totalDeviationUsdt, estimated.totalDeviationUsdt)
      && same(reference.nearTouch, side === 'BUY' ? reference.ask : reference.bid)
    return validFormulas
      && reference.usedForExecutionEstimate === true
      && reference.reason === null
      && value.estimateUnavailableReason === null
      && reconciliation.reconciled === true
  }
  if (reference !== null && validReference(reference) && reference.usedForExecutionEstimate) return false
  const reason = value.estimateUnavailableReason
    ?? (reference !== null && validReference(reference) ? reference.reason : null)
  return typeof reason === 'string' && reason.trim().length > 0
}

export function isCompleteTradeCosts(
  data: unknown,
  environment?: TradingEnvironment,
): data is CompleteTradeCosts {
  const target = environment ?? (
    isRecord(data) && isTradingEnvironment(data.environment) ? data.environment : undefined
  )
  if (target === undefined || !isTradeCostEnvelope(data, target) || data.complete !== true) return false
  const fromMillis = Date.parse(data.from)
  const asOfMillis = Date.parse(data.asOf)
  const policy = data.estimatePolicy
  const billDigest = data.billSetDigest
  const fillDigest = data.fillSetDigest
  if (!validPolicy(policy)
    || !digest(billDigest)
    || !digest(fillDigest)
    || data.fillScanComplete !== true
    || typeof data.truncated !== 'boolean'
    || typeof data.message !== 'string'
    || !count(data.fillDuplicateIgnoredCount)
    || !count(data.tradeBillCount)
    || !count(data.fillCount)
    || !count(data.itemCount)
    || !count(data.matchedFillCount)
    || !count(data.estimatedCount)
    || !Array.isArray(data.items)
    || !data.items.every(item => validItem(item, fromMillis, asOfMillis))) return false
  const billIds = new Set(data.items.map(item => item.billId))
  if (billIds.size !== data.items.length) return false
  if (data.itemCount !== data.items.length
    || data.itemCount > data.tradeBillCount
    || (!data.truncated && data.itemCount !== data.tradeBillCount)
    || data.estimatedCount > data.matchedFillCount) return false
  const matched = data.items.filter(item => item.reconciliation.fillMatched).length
  const estimated = data.items.filter(item => item.estimated !== null).length
  return data.matchedFillCount === matched && data.estimatedCount === estimated
}

export function tradeCostAudit(data: unknown): TradeCostAudit {
  const source = isRecord(data) ? data : {}
  const safeCount = (value: unknown): number | null => count(value) ? value : null
  const billDigest = source.billSetDigest
  const fillDigest = source.fillSetDigest
  return {
    tradeBillCount: safeCount(source.tradeBillCount),
    fillCount: safeCount(source.fillCount),
    itemCount: safeCount(source.itemCount),
    matchedFillCount: safeCount(source.matchedFillCount),
    estimatedCount: safeCount(source.estimatedCount),
    fillScanComplete: typeof source.fillScanComplete === 'boolean' ? source.fillScanComplete : null,
    truncated: typeof source.truncated === 'boolean' ? source.truncated : null,
    billSetDigest: digest(billDigest) ? billDigest : null,
    fillSetDigest: digest(fillDigest) ? fillDigest : null,
  }
}

export function defaultTradeCostIndex(items: readonly TradeCostItem[] | null | undefined): number {
  if (!Array.isArray(items) || items.length === 0) return -1
  const estimated = items.findIndex(item => item?.estimated !== null && item?.estimated !== undefined)
  return estimated >= 0 ? estimated : 0
}

export function tradeCostFormulas(
  item: Pick<TradeCostItem, 'side' | 'execution' | 'reference' | 'estimated'> | null | undefined,
): TradeCostFormulas | null {
  const execution = item?.execution
  const reference = item?.reference
  const estimated = item?.estimated
  if (!execution || !reference || !estimated || !['BUY', 'SELL'].includes(item.side)) return null
  if (!finite(execution.price)
    || !finite(execution.contracts)
    || !finite(execution.contractValue)
    || !finite(reference.bid)
    || !finite(reference.ask)
    || !finite(reference.mid)
    || !finite(reference.nearTouch)
    || reference.mid <= 0) return null
  const baseQuantity = execution.contracts * execution.contractValue
  const halfSpreadPrice = (reference.ask - reference.bid) / 2
  const residualPrice = item.side === 'BUY'
    ? execution.price - reference.ask
    : reference.bid - execution.price
  const totalPrice = halfSpreadPrice + residualPrice
  return {
    baseQuantity,
    halfSpreadPrice,
    residualPrice,
    totalPrice,
    totalDeviationPrice: totalPrice,
    counterpartyPrice: item.side === 'BUY' ? reference.ask : reference.bid,
    halfSpreadBps: halfSpreadPrice / reference.mid * 10000,
    halfSpreadUsdt: halfSpreadPrice * baseQuantity,
    slippageBps: residualPrice / reference.mid * 10000,
    slippageUsdt: residualPrice * baseQuantity,
    totalDeviationBps: totalPrice / reference.mid * 10000,
    totalDeviationUsdt: totalPrice * baseQuantity,
  }
}
