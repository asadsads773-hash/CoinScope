import type { TradingEnvironment } from './income.ts'

export type IncomeCalendarStatus = 'COMPLETE' | 'PARTIAL' | 'GAP'
export type IncomeCalendarActivity =
  | 'TRADING'
  | 'FUNDING_ONLY'
  | 'TRANSFER_ONLY'
  | 'NO_TRADE'
  | 'UNCLASSIFIED'
  | 'UNRECONCILED'
  | 'UNKNOWN'

export interface IncomeCalendarGap {
  from: string
  to: string
  reason: 'NEVER_SYNCED' | 'BEFORE_EARLIEST_VERIFIABLE' | 'NOT_YET_SYNCED' | string
}

export interface IncomeCalendarCoverage {
  status: string
  earliestVerifiedAt: string | null
  coveredFrom: string | null
  coveredTo: string | null
  lastSuccessAt: string | null
  lastAttemptAt: string | null
  lastError: string | null
  syncEnabled: boolean
  complete?: boolean
  amountsAvailable?: boolean
  partialDays?: string[]
  gaps: IncomeCalendarGap[]
}

export interface IncomeCalendarMarket {
  instId: string
  billCount: number
  tradeBillCount: number
  fundingBillCount: number
  grossRealizedPnl: number
  tradingFees: number
  fundingPnl: number
  netRealizedPnl: number
}

export interface IncomeCalendarTotals {
  amountsAvailable: boolean
  netRealizedPnl: number | null
  grossRealizedPnl: number | null
  tradingFees: number | null
  fundingPnl: number | null
  transferIn: number | null
  transferOut: number | null
  netExternalFlow: number | null
  billCount: number
  incomeBillCount?: number
  tradeBillCount?: number
  fundingBillCount?: number
  transferBillCount?: number
}

export interface IncomeCalendarDay {
  date: string
  status: IncomeCalendarStatus
  partial: boolean
  gapReason: string | null
  partialReason: string | null
  activity: IncomeCalendarActivity
  amountsAvailable: boolean
  billCount: number
  incomeBillCount: number
  tradeBillCount: number
  fundingBillCount: number
  transferBillCount: number
  unclassifiedBillCount: number
  rowBalanceDifferenceCount: number
  firstBillAt?: string
  lastBillAt?: string
  netRealizedPnl: number | null
  grossRealizedPnl: number | null
  tradingFees: number | null
  fundingPnl: number | null
  transferIn: number | null
  transferOut: number | null
  netExternalFlow: number | null
  markets?: IncomeCalendarMarket[]
}

export interface IncomeCalendarChecks {
  persistedBillCount: number
  verifiedBillCount: number
  dayTotalBillCount: number
  billCountMatches: boolean
  unclassifiedBillCount: number
  rowBalanceDifferenceCount: number
  invalidTransferCount: number
  sumMatches: boolean
}

export interface IncomeCalendarMonth {
  enabled: true
  environment: TradingEnvironment
  scope: 'ACCOUNT_INCOME_CALENDAR'
  currency: 'USDT'
  timezone: 'Asia/Shanghai'
  month: string
  from: string
  to: string
  generatedAt: string
  complete: boolean
  days: IncomeCalendarDay[]
  totals: IncomeCalendarTotals
  coverage: IncomeCalendarCoverage
  checks: IncomeCalendarChecks
  message: string
  gapDayCount?: number
  partialDayCount?: number
  noTradeDayCount?: number
  transferOnlyDayCount?: number
  fundingOnlyDayCount?: number
}

export interface IncomeCalendarDisabled {
  enabled: false
  environment: TradingEnvironment
  scope: 'ACCOUNT_INCOME_CALENDAR'
  message: string
}

export interface IncomeCalendarBill {
  billId: string
  ts: number
  time: string
  beijingDate: string
  type: string
  subType: string
  instId: string
  orderId: string
  marginMode: string
  category: 'TRADE' | 'FUNDING' | 'TRANSFER' | 'UNCLASSIFIED'
  pnl: number | null
  fee: number | null
  balanceChange: number | null
  balance: number | null
  size: number | null
  price: number | null
  raw: unknown
}

export interface IncomeCalendarDayDetail {
  enabled: true
  environment: TradingEnvironment
  scope: 'ACCOUNT_INCOME_CALENDAR'
  currency?: string
  timezone?: string
  date: string
  generatedAt: string
  day: IncomeCalendarDay
  bills: IncomeCalendarBill[]
  billCount: number
  returnedBillCount: number
  truncated: boolean
}

export interface IncomeCalendarSyncResult {
  enabled: boolean
  environment: TradingEnvironment
  scope: 'ACCOUNT_INCOME_CALENDAR'
  status: 'COMPLETE' | 'RUNNING' | 'DISABLED'
  message: string
  readEnabled: boolean
  syncEnabled: boolean
  generatedAt: string
}

export interface IncomeCalendarCell {
  kind: 'blank' | 'day'
  day?: IncomeCalendarDay
}
