import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import {
  buildMonthGrid,
  daysInMonth,
  formatSigned,
  isIncomeCalendarDayDetail,
  isIncomeCalendarMonth,
  isIncomeCalendarSyncResult,
  latestActivityDay,
  shiftMonth,
} from '../src/utils/incomeCalendar.ts'

const day = (date, overrides = {}) => ({
  date,
  status: 'COMPLETE',
  partial: false,
  gapReason: null,
  partialReason: null,
  activity: 'NO_TRADE',
  amountsAvailable: true,
  billCount: 0,
  incomeBillCount: 0,
  tradeBillCount: 0,
  fundingBillCount: 0,
  transferBillCount: 0,
  unclassifiedBillCount: 0,
  rowBalanceDifferenceCount: 0,
  netRealizedPnl: 0,
  grossRealizedPnl: 0,
  tradingFees: 0,
  fundingPnl: 0,
  transferIn: 0,
  transferOut: 0,
  netExternalFlow: 0,
  markets: [],
  ...overrides,
})

const month = (overrides = {}) => {
  const days = Array.from({ length: 31 }, (_, index) => (
    day(`2026-12-${String(index + 1).padStart(2, '0')}`)
  ))
  days[0] = day('2026-12-01', {
    status: 'GAP', gapReason: 'BEFORE_EARLIEST_VERIFIABLE',
    amountsAvailable: false, netRealizedPnl: null, grossRealizedPnl: null,
    tradingFees: null, fundingPnl: null, transferIn: null, transferOut: null, netExternalFlow: null,
  })
  days[15] = day('2026-12-16', {
    activity: 'TRANSFER_ONLY', billCount: 1, transferBillCount: 1,
    transferIn: 1000, netExternalFlow: 1000,
  })
  days[16] = day('2026-12-17', {
    activity: 'TRADING', billCount: 2, incomeBillCount: 2, tradeBillCount: 1, fundingBillCount: 1,
    grossRealizedPnl: 100, tradingFees: -2, fundingPnl: -3, netRealizedPnl: 95,
  })
  return {
    enabled: true,
    environment: 'DEMO',
    scope: 'ACCOUNT_INCOME_CALENDAR',
    currency: 'USDT',
    timezone: 'Asia/Shanghai',
    month: '2026-12',
    from: '2026-11-30T16:00:00Z',
    to: '2026-12-31T16:00:00Z',
    generatedAt: '2026-12-18T07:00:00Z',
    complete: false,
    days,
    totals: {
      amountsAvailable: true,
      netRealizedPnl: 95,
      grossRealizedPnl: 100,
      tradingFees: -2,
      fundingPnl: -3,
      transferIn: 1000,
      transferOut: 0,
      netExternalFlow: 1000,
      billCount: 3,
      incomeBillCount: 2,
      tradeBillCount: 1,
      fundingBillCount: 1,
      transferBillCount: 1,
    },
    coverage: {
      status: 'COMPLETE',
      earliestVerifiedAt: '2026-12-17T06:00:00Z',
      coveredFrom: '2026-12-17T06:00:00Z',
      coveredTo: '2026-12-18T07:00:00Z',
      lastSuccessAt: '2026-12-18T07:00:00Z',
      lastAttemptAt: '2026-12-18T07:00:00Z',
      lastError: null,
      syncEnabled: true,
      gaps: [{
        from: '2026-11-30T16:00:00Z',
        to: '2026-12-17T06:00:00Z',
        reason: 'BEFORE_EARLIEST_VERIFIABLE',
      }],
    },
    checks: {
      persistedBillCount: 3,
      verifiedBillCount: 3,
      dayTotalBillCount: 3,
      billCountMatches: true,
      unclassifiedBillCount: 0,
      rowBalanceDifferenceCount: 0,
      invalidTransferCount: 0,
      sumMatches: true,
    },
    message: '按北京时间自然日汇总。',
    ...overrides,
  }
}

test('month arithmetic and Monday-first grid handle year and month boundaries', () => {
  assert.equal(daysInMonth('2024-02'), 29)
  assert.equal(daysInMonth('2026-02'), 28)
  assert.equal(shiftMonth('2026-01', -1), '2025-12')
  assert.equal(shiftMonth('2026-12', 1), '2027-01')
  const cells = buildMonthGrid('2026-12', month().days)
  assert.equal(cells.length, 32)
  assert.equal(cells[0].kind, 'blank')
  assert.equal(cells[1].day.date, '2026-12-01')
})

test('month validation accepts a complete Beijing calendar and rejects mixed environments and gaps with amounts', () => {
  assert.equal(isIncomeCalendarMonth(month(), 'DEMO', '2026-12'), true)
  assert.equal(isIncomeCalendarMonth(month(), 'REAL', '2026-12'), false)
  assert.equal(isIncomeCalendarMonth(month({ days: month().days.slice(0, 30) }), 'DEMO', '2026-12'), false)
  const leaky = month()
  leaky.days[0] = { ...leaky.days[0], netRealizedPnl: 0 }
  assert.equal(isIncomeCalendarMonth(leaky, 'DEMO', '2026-12'), false)
})

test('daily detail keeps bill ids, contracts and raw rows, and rejects a date mismatch', () => {
  const detail = {
    enabled: true,
    environment: 'DEMO',
    scope: 'ACCOUNT_INCOME_CALENDAR',
    date: '2026-12-17',
    generatedAt: '2026-12-18T07:00:00Z',
    day: month().days[16],
    bills: [{
      billId: '123', ts: 1797577200000, time: '2026-12-17T07:00:00Z',
      beijingDate: '2026-12-17', type: '2', subType: '3', instId: 'BTC-USDT-SWAP',
      orderId: 'ord-1', marginMode: 'isolated', category: 'TRADE',
      pnl: 100, fee: -2, balanceChange: 98, balance: null, size: 1, price: 100,
      raw: { billId: '123', pnl: '100' },
    }],
    billCount: 1,
    returnedBillCount: 1,
    truncated: false,
  }
  assert.equal(isIncomeCalendarDayDetail(detail, 'DEMO', '2026-12-17'), true)
  assert.equal(isIncomeCalendarDayDetail(detail, 'DEMO', '2026-12-18'), false)
})

test('sync response is environment-scoped and latest activity ignores gaps and blank days', () => {
  assert.equal(isIncomeCalendarSyncResult({
    enabled: true, environment: 'DEMO', scope: 'ACCOUNT_INCOME_CALENDAR',
    status: 'COMPLETE', message: 'ok', readEnabled: true, syncEnabled: true,
    generatedAt: '2026-12-18T07:00:00Z',
  }, 'DEMO'), true)
  assert.equal(isIncomeCalendarSyncResult({
    enabled: true, environment: 'DEMO', scope: 'ACCOUNT_INCOME_CALENDAR',
    status: 'COMPLETE', message: 'ok', readEnabled: true, syncEnabled: true,
    generatedAt: '2026-12-18T07:00:00Z',
  }, 'REAL'), false)
  assert.equal(latestActivityDay(month().days)?.date, '2026-12-17')
})

test('signed formatting never turns a gap into zero', () => {
  assert.equal(formatSigned(null), '—')
  assert.equal(formatSigned(0), '0')
  assert.equal(formatSigned(95), '+95')
})

test('calendar panel is wired to the monthly API and exposes coverage, gaps and raw bills', () => {
  const source = readFileSync(
    new URL('../src/components/QuantIncomeCalendarPanel.vue', import.meta.url),
    'utf8',
  )
  for (const text of ['盈亏日历', '最早可核验', '同步增量', '原始账单 JSON', '不拼接近七天缓存',
    'income-calendar?month=', 'income-calendar/day?date=']) {
    assert.ok(source.includes(text), `missing ${text}`)
  }
})
