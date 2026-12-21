import type {
  CompleteIncome,
  CompleteIncomeReconciliation,
  IncomeCalendarDay,
  IncomeEnvelope,
  IncomeMarketDay,
  IncomeTransfers,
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
const same = (left: number, right: number): boolean => Math.abs(left - right)
  <= Math.max(1e-9, Math.max(Math.abs(left), Math.abs(right)) * 1e-12)
const SEVEN_DAYS = 7 * 24 * 60 * 60 * 1000
const DIGEST_PATTERN = /^sha256:[0-9a-f]{64}$/
const DATE_PATTERN = /^\d{4}-\d{2}-\d{2}$/
const BEIJING_OFFSET_MILLIS = 8 * 60 * 60 * 1000
const DAY_MILLIS = 24 * 60 * 60 * 1000

export function isIncomeEnvelope(
  data: unknown,
  environment: TradingEnvironment,
): data is IncomeEnvelope {
  if (!isRecord(data)
    || !isTradingEnvironment(environment)
    || data.scope !== 'ACCOUNT_LINEAR_SWAP_7D'
    || data.environment !== environment
    || data.currency !== 'USDT'
    || typeof data.complete !== 'boolean'
    || typeof data.asOf !== 'string'
    || typeof data.from !== 'string') return false
  const asOf = Date.parse(data.asOf)
  const from = Date.parse(data.from)
  return Number.isFinite(asOf)
    && typeof data.asOfMillis === 'number'
    && Number.isInteger(data.asOfMillis)
    && asOf === data.asOfMillis
    && Number.isFinite(from)
    && from === asOf - SEVEN_DAYS
}

function validTransfers(value: unknown): value is IncomeTransfers {
  if (!isRecord(value)
    || value.currency !== 'USDT'
    || !finite(value.transferIn)
    || !finite(value.transferOut)
    || !finite(value.netExternalFlow)
    || value.transferIn < 0
    || value.transferOut > 0
    || !count(value.billCount)
    || !count(value.transferInCount)
    || !count(value.transferOutCount)
    || value.billCount !== value.transferInCount + value.transferOutCount
    || !same(value.transferIn + value.transferOut, value.netExternalFlow)) return false
  return true
}

function validCompleteReconciliation(value: unknown): value is CompleteIncomeReconciliation {
  if (!isRecord(value)
    || value.complete !== true
    || value.incomeScanComplete !== true
    || value.transferScanComplete !== true
    || value.balanceComplete !== true
    || value.balanceReconciled !== true
    || typeof value.formula !== 'string'
    || typeof value.balanceFormula !== 'string'
    || !finite(value.computedNetRealizedPnl)
    || !finite(value.reportedNetRealizedPnl)
    || !finite(value.difference)
    || !finite(value.netExternalFlow)
    || !finite(value.reportedBalanceChange)
    || !finite(value.unexplainedBalanceChange)
    || value.difference !== 0
    || value.unexplainedBalanceChange !== 0
    || typeof value.billSetDigest !== 'string'
    || !DIGEST_PATTERN.test(value.billSetDigest)
    || !count(value.tradeBillCount)
    || !count(value.fundingBillCount)
    || !count(value.transferInCount)
    || !count(value.transferOutCount)
    || !count(value.unclassifiedBillCount)
    || !count(value.uniqueBillCount)
    || !count(value.duplicateIgnoredCount)
    || !count(value.rowBalanceDifferenceCount)
    || value.unclassifiedBillCount !== 0
    || value.rowBalanceDifferenceCount !== 0) return false
  return true
}

function validMarketDay(value: unknown): value is IncomeMarketDay {
  return isRecord(value)
    && typeof value.instId === 'string'
    && count(value.billCount)
    && finite(value.grossRealizedPnl)
    && finite(value.tradingFees)
    && finite(value.fundingPnl)
    && finite(value.netRealizedPnl)
    && same(value.grossRealizedPnl + value.tradingFees + value.fundingPnl, value.netRealizedPnl)
}

function validCalendarDay(value: unknown): value is IncomeCalendarDay {
  if (!isRecord(value)
    || typeof value.date !== 'string'
    || !DATE_PATTERN.test(value.date)
    || typeof value.partial !== 'boolean'
    || !finite(value.netRealizedPnl)
    || !Array.isArray(value.markets)
    || !value.markets.every(validMarketDay)) return false
  if (value.markets.length === 0) return same(value.netRealizedPnl, 0)
  const net = value.markets.reduce((total, market) => total + market.netRealizedPnl, 0)
  return same(net, value.netRealizedPnl)
}

function validCalendar(
  calendar: unknown,
  fromMillis: number,
  asOfMillis: number,
  expectedNet: number,
): calendar is IncomeCalendarDay[] {
  if (!Array.isArray(calendar) || calendar.length !== 8 || !calendar.every(validCalendarDay)) return false
  const firstDate = new Date(fromMillis + BEIJING_OFFSET_MILLIS).toISOString().slice(0, 10)
  const lastDate = new Date(asOfMillis + BEIJING_OFFSET_MILLIS).toISOString().slice(0, 10)
  const firstDay = Date.parse(`${firstDate}T00:00:00Z`)
  const total = calendar.reduce((sum, day, index) => {
    const expectedDate = new Date(firstDay + index * DAY_MILLIS).toISOString().slice(0, 10)
    if (day.date !== expectedDate) return Number.NaN
    if (index === 7 && day.date !== lastDate) return Number.NaN
    if (day.partial !== (index === 0 || index === 7)) return Number.NaN
    return sum + day.netRealizedPnl
  }, 0)
  return Number.isFinite(total) && same(total, expectedNet)
}

export function isCompleteIncome(
  data: unknown,
  environment?: TradingEnvironment,
): data is CompleteIncome {
  const target = environment ?? (
    isRecord(data) && isTradingEnvironment(data.environment) ? data.environment : undefined
  )
  if (target === undefined || !isIncomeEnvelope(data, target) || data.complete !== true) return false
  const gross = data.grossRealizedPnl
  const fees = data.tradingFees
  const funding = data.fundingPnl
  const net = data.netRealizedPnl
  if (!finite(gross) || !finite(fees) || !finite(funding) || !finite(net)) return false
  const transfers = data.transfers
  if (!validTransfers(transfers)) return false
  const reconciliation = data.reconciliation
  if (!validCompleteReconciliation(reconciliation)
    || !same(gross + fees + funding, net)
    || !same(net + reconciliation.netExternalFlow + reconciliation.unexplainedBalanceChange,
      reconciliation.reportedBalanceChange)) return false
  const classified = reconciliation.tradeBillCount + reconciliation.fundingBillCount
    + reconciliation.transferInCount + reconciliation.transferOutCount
  if (classified !== reconciliation.uniqueBillCount
    || !count(data.billCount)
    || !count(data.incomeBillCount)
    || !count(data.transferBillCount)
    || !count(data.totalBillCount)
    || !count(data.duplicateIgnoredCount)
    || data.unclassifiedBillCount !== 0
    || data.totalBillCount !== reconciliation.uniqueBillCount
    || data.billCount !== reconciliation.tradeBillCount + reconciliation.fundingBillCount
    || data.incomeBillCount !== data.billCount
    || data.transferBillCount !== reconciliation.transferInCount + reconciliation.transferOutCount
    || transfers.billCount !== data.transferBillCount
    || transfers.transferInCount !== reconciliation.transferInCount
    || transfers.transferOutCount !== reconciliation.transferOutCount
    || data.duplicateIgnoredCount !== reconciliation.duplicateIgnoredCount
    || reconciliation.reportedNetRealizedPnl !== net
    || reconciliation.computedNetRealizedPnl !== net
    || transfers.netExternalFlow !== reconciliation.netExternalFlow) return false
  if (!validCalendar(data.calendar, Date.parse(data.from), Date.parse(data.asOf), net)
    || typeof data.message !== 'string') return false
  return true
}
