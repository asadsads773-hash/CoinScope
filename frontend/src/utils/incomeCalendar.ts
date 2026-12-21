import type {
  IncomeCalendarActivity,
  IncomeCalendarBill,
  IncomeCalendarCell,
  IncomeCalendarChecks,
  IncomeCalendarCoverage,
  IncomeCalendarDay,
  IncomeCalendarDayDetail,
  IncomeCalendarDisabled,
  IncomeCalendarGap,
  IncomeCalendarMarket,
  IncomeCalendarMonth,
  IncomeCalendarStatus,
  IncomeCalendarSyncResult,
  IncomeCalendarTotals,
} from '../types/incomeCalendar.ts'
import type { TradingEnvironment } from '../types/income.ts'

type UnknownRecord = Record<string, unknown>

const isRecord = (value: unknown): value is UnknownRecord => (
  value !== null && typeof value === 'object' && !Array.isArray(value)
)
const finite = (value: unknown): value is number => (
  typeof value === 'number' && Number.isFinite(value)
)
const count = (value: unknown): value is number => (
  typeof value === 'number' && Number.isInteger(value) && value >= 0
)
const nullableNumber = (value: unknown): value is number | null => value === null || finite(value)
const optionalNumber = (value: unknown): value is number | undefined => value === undefined || finite(value)
const STATUSES: IncomeCalendarStatus[] = ['COMPLETE', 'PARTIAL', 'GAP']
const ACTIVITIES: IncomeCalendarActivity[] = [
  'TRADING', 'FUNDING_ONLY', 'TRANSFER_ONLY', 'NO_TRADE', 'UNCLASSIFIED', 'UNRECONCILED', 'UNKNOWN',
]

export function daysInMonth(month: string): number {
  const match = /^(\d{4})-(\d{2})$/.exec(month)
  if (!match) throw new Error('invalid month')
  const year = Number(match[1])
  const monthIndex = Number(match[2])
  if (!Number.isInteger(year) || !Number.isInteger(monthIndex) || monthIndex < 1 || monthIndex > 12) {
    throw new Error('invalid month')
  }
  return new Date(Date.UTC(year, monthIndex, 0)).getUTCDate()
}

export function shiftMonth(month: string, delta: number): string {
  const match = /^(\d{4})-(\d{2})$/.exec(month)
  if (!match) throw new Error('invalid month')
  const date = new Date(Date.UTC(Number(match[1]), Number(match[2]) - 1 + delta, 1))
  return `${date.getUTCFullYear()}-${String(date.getUTCMonth() + 1).padStart(2, '0')}`
}

export function buildMonthGrid(month: string, days: IncomeCalendarDay[]): IncomeCalendarCell[] {
  const total = daysInMonth(month)
  if (days.length !== total) throw new Error('calendar day count mismatch')
  const first = new Date(`${month}-01T00:00:00Z`).getUTCDay()
  const leading = (first + 6) % 7
  const cells: IncomeCalendarCell[] = Array.from({ length: leading }, () => ({ kind: 'blank' as const }))
  days.forEach((day, index) => {
    const expected = `${month}-${String(index + 1).padStart(2, '0')}`
    if (day.date !== expected) throw new Error('calendar day order mismatch')
    cells.push({ kind: 'day', day })
  })
  return cells
}

export function formatSigned(value: number | null | undefined): string {
  if (value === null || value === undefined || !Number.isFinite(value)) return '—'
  const prefix = value > 0 ? '+' : ''
  return `${prefix}${value.toLocaleString('en-US', { maximumFractionDigits: 8 })}`
}

export function activityLabel(activity: IncomeCalendarActivity): string {
  return {
    TRADING: '有交易',
    FUNDING_ONLY: '仅资金费',
    TRANSFER_ONLY: '仅划转',
    NO_TRADE: '无交易',
    UNCLASSIFIED: '含未分类',
    UNRECONCILED: '待核对',
    UNKNOWN: '未核验',
  }[activity]
}

function validGap(value: unknown): value is IncomeCalendarGap {
  if (!isRecord(value) || typeof value.from !== 'string' || typeof value.to !== 'string') return false
  return Number.isFinite(Date.parse(value.from)) && Number.isFinite(Date.parse(value.to))
}

function validCoverage(value: unknown): value is IncomeCalendarCoverage {
  if (!isRecord(value) || typeof value.status !== 'string'
    || !Array.isArray(value.gaps) || !value.gaps.every(validGap)
    || typeof value.syncEnabled !== 'boolean') return false
  for (const key of ['earliestVerifiedAt', 'coveredFrom', 'coveredTo', 'lastSuccessAt', 'lastAttemptAt', 'lastError'] as const) {
    const field = value[key]
    if (field !== null && typeof field !== 'string') return false
  }
  return true
}

function validMarket(value: unknown): value is IncomeCalendarMarket {
  return isRecord(value) && typeof value.instId === 'string'
    && count(value.billCount) && count(value.tradeBillCount) && count(value.fundingBillCount)
    && finite(value.grossRealizedPnl) && finite(value.tradingFees)
    && finite(value.fundingPnl) && finite(value.netRealizedPnl)
    && Math.abs(value.grossRealizedPnl + value.tradingFees + value.fundingPnl - value.netRealizedPnl) <= 1e-9
}

function validTotals(value: unknown): value is IncomeCalendarTotals {
  if (!isRecord(value) || typeof value.amountsAvailable !== 'boolean' || !count(value.billCount)) return false
  for (const key of ['netRealizedPnl', 'grossRealizedPnl', 'tradingFees', 'fundingPnl',
    'transferIn', 'transferOut', 'netExternalFlow'] as const) {
    if (!nullableNumber(value[key])) return false
  }
  for (const key of ['incomeBillCount', 'tradeBillCount', 'fundingBillCount', 'transferBillCount'] as const) {
    if (!optionalNumber(value[key])) return false
  }
  if (!value.amountsAvailable) return true
  const net = value.netRealizedPnl
  const gross = value.grossRealizedPnl
  const fees = value.tradingFees
  const funding = value.fundingPnl
  return finite(net) && finite(gross) && finite(fees) && finite(funding)
    && Math.abs(gross + fees + funding - net) <= 1e-9
}

function validDay(value: unknown): value is IncomeCalendarDay {
  if (!isRecord(value) || typeof value.date !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(value.date)) return false
  if (!STATUSES.includes(value.status as IncomeCalendarStatus)) return false
  if (typeof value.partial !== 'boolean' || !ACTIVITIES.includes(value.activity as IncomeCalendarActivity)) return false
  if (typeof value.amountsAvailable !== 'boolean'
    || !count(value.billCount) || !count(value.incomeBillCount) || !count(value.tradeBillCount)
    || !count(value.fundingBillCount) || !count(value.transferBillCount)
    || !count(value.unclassifiedBillCount) || !count(value.rowBalanceDifferenceCount)) return false
  if (!nullableNumber(value.netRealizedPnl) || !nullableNumber(value.grossRealizedPnl)
    || !nullableNumber(value.tradingFees) || !nullableNumber(value.fundingPnl)
    || !nullableNumber(value.transferIn) || !nullableNumber(value.transferOut)
    || !nullableNumber(value.netExternalFlow)) return false
  if (value.markets !== undefined
    && (!Array.isArray(value.markets) || !value.markets.every(validMarket))) return false
  if (value.status === 'GAP') {
    return value.amountsAvailable === false && value.netRealizedPnl === null
  }
  if (value.amountsAvailable) {
    return finite(value.netRealizedPnl) && finite(value.grossRealizedPnl)
      && finite(value.tradingFees) && finite(value.fundingPnl)
      && Math.abs(value.grossRealizedPnl + value.tradingFees + value.fundingPnl - value.netRealizedPnl) <= 1e-9
  }
  return value.netRealizedPnl === null
}

function validChecks(value: unknown): value is IncomeCalendarChecks {
  return isRecord(value) && count(value.persistedBillCount) && count(value.verifiedBillCount)
    && count(value.dayTotalBillCount) && typeof value.billCountMatches === 'boolean'
    && count(value.unclassifiedBillCount) && count(value.rowBalanceDifferenceCount)
    && count(value.invalidTransferCount) && typeof value.sumMatches === 'boolean'
}

export function isIncomeCalendarDisabled(
  value: unknown,
  environment: TradingEnvironment,
): value is IncomeCalendarDisabled {
  return isRecord(value) && value.enabled === false && value.environment === environment
    && value.scope === 'ACCOUNT_INCOME_CALENDAR' && typeof value.message === 'string'
}

export function isIncomeCalendarMonth(
  value: unknown,
  environment: TradingEnvironment,
  month: string,
): value is IncomeCalendarMonth {
  if (!isRecord(value) || value.enabled !== true || value.environment !== environment
    || value.scope !== 'ACCOUNT_INCOME_CALENDAR' || value.currency !== 'USDT'
    || value.timezone !== 'Asia/Shanghai' || value.month !== month
    || typeof value.from !== 'string' || typeof value.to !== 'string'
    || typeof value.generatedAt !== 'string' || typeof value.complete !== 'boolean'
    || !Array.isArray(value.days) || value.days.length !== daysInMonth(month)
    || !value.days.every(validDay) || !validTotals(value.totals)
    || !validCoverage(value.coverage) || !validChecks(value.checks)
    || typeof value.message !== 'string') return false
  return value.days.every((day, index) => day.date === `${month}-${String(index + 1).padStart(2, '0')}`)
}

function validBill(value: unknown): value is IncomeCalendarBill {
  return isRecord(value) && typeof value.billId === 'string'
    && typeof value.ts === 'number' && Number.isInteger(value.ts)
    && typeof value.time === 'string' && typeof value.beijingDate === 'string'
    && typeof value.type === 'string' && typeof value.subType === 'string'
    && typeof value.instId === 'string' && typeof value.orderId === 'string'
    && typeof value.marginMode === 'string'
    && ['TRADE', 'FUNDING', 'TRANSFER', 'UNCLASSIFIED'].includes(String(value.category))
    && nullableNumber(value.pnl) && nullableNumber(value.fee) && nullableNumber(value.balanceChange)
    && nullableNumber(value.balance) && nullableNumber(value.size) && nullableNumber(value.price)
}

export function isIncomeCalendarDayDetail(
  value: unknown,
  environment: TradingEnvironment,
  date: string,
): value is IncomeCalendarDayDetail {
  return isRecord(value) && value.enabled === true && value.environment === environment
    && value.scope === 'ACCOUNT_INCOME_CALENDAR' && value.date === date
    && typeof value.generatedAt === 'string'
    && isRecord(value.day) && value.day.date === date && validDay(value.day)
    && Array.isArray(value.bills) && value.bills.every(validBill)
    && count(value.billCount) && count(value.returnedBillCount)
    && typeof value.truncated === 'boolean'
}

export function isIncomeCalendarSyncResult(
  value: unknown,
  environment: TradingEnvironment,
): value is IncomeCalendarSyncResult {
  return isRecord(value) && typeof value.enabled === 'boolean' && value.environment === environment
    && value.scope === 'ACCOUNT_INCOME_CALENDAR'
    && ['COMPLETE', 'RUNNING', 'DISABLED'].includes(String(value.status))
    && typeof value.message === 'string' && typeof value.readEnabled === 'boolean'
    && typeof value.syncEnabled === 'boolean' && typeof value.generatedAt === 'string'
}

export function latestActivityDay(days: IncomeCalendarDay[]): IncomeCalendarDay | null {
  for (let index = days.length - 1; index >= 0; index -= 1) {
    const day = days[index]
    if (day && day.status !== 'GAP' && day.activity !== 'NO_TRADE') return day
  }
  return null
}
