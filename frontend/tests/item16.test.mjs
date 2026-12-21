import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import {
  createTradeCostPanelController,
  normalizeTradeCostData,
  normalizeTradeCostResponse,
  TRADE_COST_TIMEOUT_MILLIS,
} from '../src/utils/tradeCostPanel.ts'
import {
  defaultTradeCostIndex,
  isCompleteTradeCosts,
  isTradeCostEnvelope,
  tradeCostAudit,
  tradeCostFormulas,
} from '../src/utils/tradeCosts.ts'

const asOfMillis = Date.parse('2026-12-18T07:00:00Z')
const asOf = new Date(asOfMillis).toISOString()
const from = new Date(asOfMillis - 7 * 24 * 60 * 60 * 1000).toISOString()
const billDigest = `sha256:${'a'.repeat(64)}`
const fillDigest = `sha256:${'b'.repeat(64)}`
const baseline = JSON.parse(readFileSync(
  new URL('./fixtures/incomeMigrationBaseline.json', import.meta.url),
  'utf8',
))

const execution = ({ price = 101, contracts = 2, contractValue = 0.5 } = {}) => {
  const baseQuantity = contracts * contractValue
  return {
    price,
    contracts,
    contractValue,
    baseQuantity,
    notionalUsdt: price * baseQuantity,
    source: 'FILL_HISTORY',
  }
}

const reference = ({
  bid = 99.5,
  ask = 100.5,
  side = 'BUY',
  billTs = asOfMillis - 5000,
  quoteAtMillis = billTs - 2000,
  usedForExecutionEstimate = true,
  reason = null,
} = {}) => {
  const mid = (bid + ask) / 2
  const quotedSpreadPrice = ask - bid
  return {
    source: 'ARRIVAL_BOOK',
    usedForExecutionEstimate,
    reason,
    quoteAt: new Date(quoteAtMillis).toISOString(),
    quoteAtMillis,
    quoteLagMillis: billTs - quoteAtMillis,
    bid,
    ask,
    mid,
    nearTouch: side === 'BUY' ? ask : bid,
    quotedSpreadPrice,
    quotedSpreadBps: quotedSpreadPrice / mid * 10000,
  }
}

const estimate = (item) => {
  const baseQuantity = item.execution.contracts * item.execution.contractValue
  const halfSpreadPrice = (item.reference.ask - item.reference.bid) / 2
  const residualPrice = item.side === 'BUY'
    ? item.execution.price - item.reference.ask
    : item.reference.bid - item.execution.price
  const totalDeviationPrice = halfSpreadPrice + residualPrice
  return {
    benchmark: 'ORDER_INTENT_QUOTE_MID',
    costSign: 'POSITIVE_ADVERSE',
    includedInActualNet: false,
    halfSpreadBps: halfSpreadPrice / item.reference.mid * 10000,
    halfSpreadUsdt: halfSpreadPrice * baseQuantity,
    slippageBps: residualPrice / item.reference.mid * 10000,
    slippageUsdt: residualPrice * baseQuantity,
    totalDeviationBps: totalDeviationPrice / item.reference.mid * 10000,
    totalDeviationUsdt: totalDeviationPrice * baseQuantity,
  }
}

const estimatedItem = ({
  billId = '102',
  side = 'BUY',
  price = 101,
  bid = 99.5,
  ask = 100.5,
  contracts = 2,
  contractValue = 0.5,
  realizedPnl = 0.5,
  feeSigned = -0.1,
} = {}) => {
  const billTs = asOfMillis - 5000
  const item = {
    billId,
    billTs,
    instId: 'BTC-USDT-SWAP',
    orderId: `order-${billId}`,
    clientOrderId: `client-${billId}`,
    exchangeTradeId: `exchange-${billId}`,
    fillId: `fill-${billId}`,
    positionEffect: 'OPEN',
    side,
    actual: {
      realizedPnl,
      feeSigned,
      balanceChange: realizedPnl + feeSigned,
      netAfterFee: realizedPnl + feeSigned,
    },
    execution: execution({ price, contracts, contractValue }),
    reference: reference({ bid, ask, side, billTs }),
    estimated: null,
    estimateUnavailableReason: null,
    reconciliation: {
      fillMatched: true,
      billIdMatched: true,
      feeMatched: true,
      realizedPnlMatched: true,
      priceQuantityMatched: true,
      reconciled: true,
    },
  }
  item.estimated = estimate(item)
  return item
}

const unavailableItem = ({
  billId = '101',
  reason = 'PASSIVE_ORDER_PLACEMENT_ONLY',
  withReference = true,
} = {}) => {
  const billTs = asOfMillis - 6000
  return {
    billId,
    billTs,
    instId: 'BTC-USDT-SWAP',
    orderId: `order-${billId}`,
    clientOrderId: `client-${billId}`,
    exchangeTradeId: null,
    fillId: `fill-${billId}`,
    positionEffect: 'CLOSE',
    side: 'SELL',
    actual: {
      realizedPnl: -1,
      feeSigned: -0.05,
      balanceChange: -1.05,
      netAfterFee: -1.05,
    },
    execution: execution({ price: 99.8, contracts: 1, contractValue: 0.5 }),
    reference: withReference ? reference({
      bid: 99.8,
      ask: 100,
      side: 'SELL',
      billTs,
      usedForExecutionEstimate: false,
      reason,
    }) : null,
    estimated: null,
    estimateUnavailableReason: reason,
    reconciliation: {
      fillMatched: true,
      billIdMatched: true,
      feeMatched: true,
      realizedPnlMatched: true,
      priceQuantityMatched: true,
      reconciled: true,
    },
  }
}

const completeCosts = (overrides = {}) => {
  const items = overrides.items ?? [unavailableItem(), estimatedItem()]
  return {
    environment: 'DEMO',
    currency: 'USDT',
    scope: 'TRADE_COST_7D',
    from,
    asOf,
    asOfMillis,
    complete: true,
    costTreatment: 'BILL_ACTUAL_PLUS_ANALYSIS_ONLY_ESTIMATE',
    fundingTreatment: 'ACCOUNT_FUNDING_NOT_ALLOCATED_TO_FILL',
    estimatePolicy: {
      source: 'PERSISTED_ORDER_INTENT_ARRIVAL_BOOK',
      maxQuoteAgeMillis: 65000,
      immediatePolicies: ['FOK_ENTRY', 'IOC_EXIT'],
      passiveOrdersEstimated: false,
      positiveSign: 'ADVERSE',
    },
    billSetDigest: billDigest,
    fillSetDigest: fillDigest,
    fillScanComplete: true,
    fillDuplicateIgnoredCount: 0,
    tradeBillCount: items.length,
    fillCount: items.length,
    itemCount: items.length,
    matchedFillCount: items.filter(item => item?.reconciliation?.fillMatched).length,
    estimatedCount: items.filter(item => item?.estimated != null).length,
    truncated: false,
    items,
    message: '近7天成交账单已与成交历史核对，估算仅用于分析。',
    ...overrides,
  }
}

test('trade cost validator rejects scope, window, arithmetic, finite and required-field violations', () => {
  const valid = completeCosts()
  assert.equal(isTradeCostEnvelope(valid, 'DEMO'), true)
  assert.equal(isCompleteTradeCosts(valid, 'DEMO'), true)
  assert.equal(isCompleteTradeCosts(valid, 'REAL'), false)
  assert.equal(isCompleteTradeCosts(completeCosts({ environment: undefined })), false)
  assert.equal(isCompleteTradeCosts(completeCosts({ environment: 'REAL' }), 'DEMO'), false)
  assert.equal(isCompleteTradeCosts(completeCosts({ currency: 'USD' }), 'DEMO'), false)
  assert.equal(isCompleteTradeCosts(completeCosts({ scope: 'TRADE_COST_30D' }), 'DEMO'), false)
  assert.equal(isCompleteTradeCosts(completeCosts({ from: new Date(asOfMillis - 6 * 86400000).toISOString() }), 'DEMO'), false)
  assert.equal(isCompleteTradeCosts(completeCosts({ asOfMillis: asOfMillis + 1 }), 'DEMO'), false)
  assert.equal(isCompleteTradeCosts(completeCosts({ asOfMillis: Number.NaN }), 'DEMO'), false)
  assert.equal(isCompleteTradeCosts(completeCosts({ costTreatment: 'OTHER' }), 'DEMO'), false)
  assert.equal(isCompleteTradeCosts(completeCosts({ fundingTreatment: 'OTHER' }), 'DEMO'), false)

  const nonFinite = completeCosts()
  nonFinite.items[1].actual.realizedPnl = Number.POSITIVE_INFINITY
  assert.equal(isCompleteTradeCosts(nonFinite, 'DEMO'), false)
  nonFinite.items[1].actual.realizedPnl = 0.5
  nonFinite.items[1].execution.price = Number.NaN
  assert.equal(isCompleteTradeCosts(nonFinite, 'DEMO'), false)
  nonFinite.items[1].execution.price = 101
  nonFinite.items[1].execution.baseQuantity += 0.01
  assert.equal(isCompleteTradeCosts(nonFinite, 'DEMO'), false)
  nonFinite.items[1].execution = execution({ price: 101, contracts: 2, contractValue: 0.5 })
  nonFinite.items[1].reference.mid = Number.NaN
  assert.equal(isCompleteTradeCosts(nonFinite, 'DEMO'), false)
  nonFinite.items[1].reference.mid = 100
  nonFinite.items[1].reference.quotedSpreadPrice = 0.9
  assert.equal(isCompleteTradeCosts(nonFinite, 'DEMO'), false)
  nonFinite.items[1].reference = reference({ side: 'BUY', billTs: nonFinite.items[1].billTs })
  nonFinite.items[1].estimated.totalDeviationUsdt = Number.POSITIVE_INFINITY
  assert.equal(isCompleteTradeCosts(nonFinite, 'DEMO'), false)
  nonFinite.items[1].estimated = estimate(nonFinite.items[1])

  const badNet = completeCosts()
  badNet.items[1].actual.netAfterFee += 0.01
  assert.equal(isCompleteTradeCosts(badNet, 'DEMO'), false)

  const badBpsSum = completeCosts()
  badBpsSum.items[1].estimated.totalDeviationBps += 0.1
  assert.equal(isCompleteTradeCosts(badBpsSum, 'DEMO'), false)

  const badUsdtSum = completeCosts()
  badUsdtSum.items[1].estimated.totalDeviationUsdt += 0.01
  assert.equal(isCompleteTradeCosts(badUsdtSum, 'DEMO'), false)

  const included = completeCosts()
  included.items[1].estimated.includedInActualNet = true
  assert.equal(isCompleteTradeCosts(included, 'DEMO'), false)

  const wrongFormula = completeCosts()
  wrongFormula.items[1].estimated.halfSpreadUsdt += 0.01
  wrongFormula.items[1].estimated.slippageUsdt -= 0.01
  assert.equal(isCompleteTradeCosts(wrongFormula, 'DEMO'), false)

  const staleEstimate = completeCosts()
  staleEstimate.items[1].reference.quoteAtMillis = staleEstimate.items[1].billTs - 66000
  staleEstimate.items[1].reference.quoteAt = new Date(staleEstimate.items[1].reference.quoteAtMillis).toISOString()
  staleEstimate.items[1].reference.quoteLagMillis = 66000
  assert.equal(isCompleteTradeCosts(staleEstimate, 'DEMO'), false)

  const wrongLag = completeCosts()
  wrongLag.items[1].reference.quoteLagMillis += 1
  assert.equal(isCompleteTradeCosts(wrongLag, 'DEMO'), false)

  const outsideWindow = completeCosts()
  outsideWindow.items[1].billTs = asOfMillis + 1
  outsideWindow.items[1].reference.quoteAtMillis = outsideWindow.items[1].billTs - 2000
  outsideWindow.items[1].reference.quoteAt = new Date(outsideWindow.items[1].reference.quoteAtMillis).toISOString()
  outsideWindow.items[1].reference.quoteLagMillis = 2000
  assert.equal(isCompleteTradeCosts(outsideWindow, 'DEMO'), false)

  const duplicateBill = completeCosts()
  duplicateBill.items[0].billId = duplicateBill.items[1].billId
  assert.equal(isCompleteTradeCosts(duplicateBill, 'DEMO'), false)

  const contradictory = completeCosts()
  contradictory.items[1].reconciliation.reconciled = false
  assert.equal(isCompleteTradeCosts(contradictory, 'DEMO'), false)

  const missingPolicy = completeCosts({ estimatePolicy: null })
  assert.equal(isCompleteTradeCosts(missingPolicy, 'DEMO'), false)

  const wrongPolicy = completeCosts()
  wrongPolicy.estimatePolicy.passiveOrdersEstimated = true
  assert.equal(isCompleteTradeCosts(wrongPolicy, 'DEMO'), false)

  const missingReconciliation = completeCosts()
  delete missingReconciliation.items[1].reconciliation.feeMatched
  assert.equal(isCompleteTradeCosts(missingReconciliation, 'DEMO'), false)

  const missingReason = completeCosts()
  missingReason.items[0].estimateUnavailableReason = null
  missingReason.items[0].reference.reason = null
  assert.equal(isCompleteTradeCosts(missingReason, 'DEMO'), false)

  const wrongCounts = completeCosts()
  wrongCounts.estimatedCount = 0
  assert.equal(isCompleteTradeCosts(wrongCounts, 'DEMO'), false)

  const missingDigest = completeCosts({ fillSetDigest: null })
  assert.equal(isCompleteTradeCosts(missingDigest, 'DEMO'), false)

  const compatible = completeCosts()
  compatible.items[1].reconciliation.billIdMatched = null
  compatible.items[1].reconciliation.priceQuantityMatched = null
  assert.equal(isCompleteTradeCosts(compatible, 'DEMO'), true)

  const lateQuote = completeCosts()
  lateQuote.items[1].reference.quoteAtMillis = lateQuote.items[1].billTs + 500
  lateQuote.items[1].reference.quoteAt = new Date(lateQuote.items[1].reference.quoteAtMillis).toISOString()
  lateQuote.items[1].reference.quoteLagMillis = -500
  assert.equal(isCompleteTradeCosts(lateQuote, 'DEMO'), false)

  const rounded = completeCosts()
  rounded.items[1].reference = {
    ...rounded.items[1].reference,
    bid: 100,
    ask: 100.1,
    mid: 100.05,
    nearTouch: 100.1,
    quotedSpreadPrice: 0.1,
    quotedSpreadBps: 9.995002498751,
  }
  rounded.items[1].execution = execution({ price: 100.12, contracts: 2, contractValue: 0.01 })
  rounded.items[1].estimated = {
    benchmark: 'ORDER_INTENT_QUOTE_MID',
    costSign: 'POSITIVE_ADVERSE',
    includedInActualNet: false,
    halfSpreadBps: 4.997501249375,
    halfSpreadUsdt: 0.001,
    slippageBps: 1.99900049975,
    slippageUsdt: 0.0004,
    totalDeviationBps: 6.996501749125,
    totalDeviationUsdt: 0.0014,
  }
  assert.equal(isCompleteTradeCosts(rounded, 'DEMO'), true)

  const truncated = completeCosts({ tradeBillCount: 51, truncated: true })
  assert.equal(isCompleteTradeCosts(truncated, 'DEMO'), true)

  const sharedFill = completeCosts({ fillCount: 1, fillDuplicateIgnoredCount: 0 })
  assert.equal(isCompleteTradeCosts(sharedFill, 'DEMO'), true)
  assert.equal(isCompleteTradeCosts({ ...sharedFill, fillDuplicateIgnoredCount: -1 }, 'DEMO'), false)
  assert.equal(isCompleteTradeCosts({ ...sharedFill, fillDuplicateIgnoredCount: undefined }, 'DEMO'), false)
  assert.equal(isCompleteTradeCosts(null, 'DEMO'), false)
})

test('frozen trade cost baseline preserves actual netAfterFee and all three estimate rows', () => {
  const report = normalizeTradeCostResponse(
    { data: baseline.tradeCost.input },
    'DEMO',
  )
  assert.equal(report.complete, true)
  const selected = report.items[defaultTradeCostIndex(report.items)]
  assert.equal(selected.actual.netAfterFee, baseline.tradeCost.normalized.actual.netAfterFee)
  assert.deepEqual({
    selectedBillId: selected.billId,
    actual: {
      realizedPnl: selected.actual.realizedPnl,
      feeSigned: selected.actual.feeSigned,
      balanceChange: selected.actual.balanceChange,
      netAfterFee: selected.actual.netAfterFee,
    },
    estimated: {
      halfSpreadBps: selected.estimated.halfSpreadBps,
      halfSpreadUsdt: selected.estimated.halfSpreadUsdt,
      slippageBps: selected.estimated.slippageBps,
      slippageUsdt: selected.estimated.slippageUsdt,
      totalDeviationBps: selected.estimated.totalDeviationBps,
      totalDeviationUsdt: selected.estimated.totalDeviationUsdt,
    },
    formulas: tradeCostFormulas(selected),
    audit: tradeCostAudit(report),
  }, baseline.tradeCost.normalized)
})

test('trade cost audit keeps counts only for incomplete responses', () => {
  const incomplete = completeCosts({
    complete: false,
    estimatePolicy: null,
    billSetDigest: null,
    fillSetDigest: null,
    fillScanComplete: false,
    tradeBillCount: 7,
    fillCount: 9,
    itemCount: 0,
    matchedFillCount: 0,
    estimatedCount: 0,
    truncated: true,
    items: [estimatedItem()],
    message: '成交历史尚未扫描完整。',
  })
  assert.equal(isTradeCostEnvelope(incomplete, 'DEMO'), true)
  assert.equal(isCompleteTradeCosts(incomplete, 'DEMO'), false)
  assert.deepEqual(tradeCostAudit(incomplete), {
    tradeBillCount: 7,
    fillCount: 9,
    itemCount: 0,
    matchedFillCount: 0,
    estimatedCount: 0,
    fillScanComplete: false,
    truncated: true,
    billSetDigest: null,
    fillSetDigest: null,
  })
  assert.deepEqual(tradeCostAudit(null), {
    tradeBillCount: null,
    fillCount: null,
    itemCount: null,
    matchedFillCount: null,
    estimatedCount: null,
    fillScanComplete: null,
    truncated: null,
    billSetDigest: null,
    fillSetDigest: null,
  })
  assert.equal(defaultTradeCostIndex([unavailableItem(), estimatedItem()]), 1)
  assert.equal(defaultTradeCostIndex([unavailableItem()]), 0)
  assert.equal(defaultTradeCostIndex([]), -1)
})

function controllerFixture(response = completeCosts()) {
  let responder = null
  let currentResponse = response
  const requests = []
  const timers = []
  const states = []
  const controller = createTradeCostPanelController({
    api: {
      get(path, options) {
        requests.push({ path, options })
        if (responder) return responder(path, options)
        const data = typeof currentResponse === 'function'
          ? currentResponse(path, options)
          : currentResponse
        return Promise.resolve({ data })
      },
    },
    setTimeout(callback, delay) {
      const entry = { callback, delay, cleared: false }
      timers.push(entry)
      return entry
    },
    clearTimeout(entry) {
      if (entry) entry.cleared = true
    },
    onStateChange(state) {
      states.push(state)
    },
  })
  return {
    controller,
    requests,
    timers,
    states,
    setResponse(value) {
      currentResponse = value
    },
    setResponder(value) {
      responder = value
    },
  }
}

const flush = () => new Promise(resolve => setImmediate(resolve))

test('trade cost controller aborts stale generation on environment switch and clears on disconnect', async () => {
  const fixture = controllerFixture()
  await fixture.controller.load({ environment: 'DEMO', connected: true })
  assert.equal(fixture.controller.getState().report.environment, 'DEMO')
  assert.equal(fixture.controller.getState().selectedIndex, 1)
  assert.deepEqual(fixture.requests.map(request => request.path), ['/quant/live/trade-costs'])

  const pending = []
  fixture.setResponder((path, options) => new Promise((resolve, reject) => {
    pending.push({ path, options, resolve, reject })
  }))
  const stale = fixture.controller.load({ environment: 'DEMO', connected: true })
  const staleRequest = pending[0]
  assert.equal(staleRequest.path, '/quant/live/trade-costs')

  const current = fixture.controller.load({ environment: 'REAL', connected: true })
  assert.equal(staleRequest.options.signal.aborted, true)
  assert.equal(fixture.controller.getState().report, null)
  assert.equal(fixture.controller.getState().selectedIndex, -1)
  const currentRequest = pending[1]
  assert.equal(currentRequest.path, '/quant/real/trade-costs')

  currentRequest.resolve({ data: completeCosts({ environment: 'REAL' }) })
  await current
  assert.equal(fixture.controller.getState().report.environment, 'REAL')
  const selected = fixture.controller.getState().report.items[
    fixture.controller.getState().selectedIndex
  ]
  assert.equal(selected.estimated !== null, true)

  staleRequest.resolve({ data: completeCosts({ environment: 'DEMO' }) })
  await stale
  await flush()
  assert.equal(fixture.controller.getState().report.environment, 'REAL')
  assert.equal(fixture.requests.length, 3)

  await fixture.controller.load({ environment: 'REAL', connected: false })
  assert.equal(fixture.controller.getState().report, null)
  assert.equal(fixture.controller.getState().selectedIndex, -1)
  assert.equal(fixture.controller.getState().loading, false)
  assert.equal(fixture.requests.length, 3)

  const disconnected = controllerFixture()
  await disconnected.controller.load({ environment: 'DEMO', connected: false })
  assert.equal(disconnected.requests.length, 0)
  assert.deepEqual(disconnected.controller.getState(), {
    report: null,
    selectedIndex: -1,
    error: '',
    loading: false,
  })
})

test('trade cost controller aborts timed-out requests without race leakage', async () => {
  const fixture = controllerFixture()
  let resolvePending = null
  fixture.setResponder((path, options) => new Promise(resolve => {
    resolvePending = resolve
    assert.equal(options.signal.aborted, false)
  }))
  const request = fixture.controller.load({ environment: 'DEMO', connected: true })
  const timeout = fixture.timers.find(entry => entry.delay === TRADE_COST_TIMEOUT_MILLIS)
  assert.ok(timeout)
  assert.equal(TRADE_COST_TIMEOUT_MILLIS, 45000)
  timeout.callback()
  assert.equal(fixture.requests[0].options.signal.aborted, true)
  resolvePending({ data: completeCosts() })
  await request
  assert.equal(fixture.controller.getState().report, null)
  assert.equal(fixture.controller.getState().loading, false)
  assert.match(fixture.controller.getState().error, /超时/)
})

test('trade cost controller defaults to an estimated fill and formulas recompute for buy and sell', async () => {
  const buy = estimatedItem({
    billId: '201',
    side: 'BUY',
    price: 101,
    bid: 99.5,
    ask: 100.5,
    contracts: 2,
    contractValue: 0.5,
  })
  const sell = estimatedItem({
    billId: '202',
    side: 'SELL',
    price: 198,
    bid: 199,
    ask: 201,
    contracts: 3,
    contractValue: 2,
  })
  const fixture = controllerFixture(completeCosts({ items: [buy, sell] }))
  await fixture.controller.load({ environment: 'DEMO', connected: true })
  const state = fixture.controller.getState()
  assert.equal(state.selectedIndex, 0)
  const selected = state.report.items[state.selectedIndex]
  assert.equal(selected.billId, '201')
  assert.deepEqual(
    {
      baseQuantity: tradeCostFormulas(selected).baseQuantity,
      halfSpreadBps: tradeCostFormulas(selected).halfSpreadBps,
      halfSpreadUsdt: tradeCostFormulas(selected).halfSpreadUsdt,
      slippageBps: tradeCostFormulas(selected).slippageBps,
      slippageUsdt: tradeCostFormulas(selected).slippageUsdt,
      totalDeviationBps: tradeCostFormulas(selected).totalDeviationBps,
      totalDeviationUsdt: tradeCostFormulas(selected).totalDeviationUsdt,
    },
    {
      baseQuantity: 1,
      halfSpreadBps: 50,
      halfSpreadUsdt: 0.5,
      slippageBps: 50,
      slippageUsdt: 0.5,
      totalDeviationBps: 100,
      totalDeviationUsdt: 1,
    },
  )

  const sellFormulas = tradeCostFormulas(state.report.items[1])
  assert.equal(sellFormulas.baseQuantity, 6)
  assert.equal(sellFormulas.halfSpreadBps, 50)
  assert.equal(sellFormulas.halfSpreadUsdt, 6)
  assert.equal(sellFormulas.slippageBps, 50)
  assert.equal(sellFormulas.slippageUsdt, 6)
  assert.equal(sellFormulas.totalDeviationBps, 100)
  assert.equal(sellFormulas.totalDeviationUsdt, 12)

  const defaultEstimated = controllerFixture(completeCosts({ items: [unavailableItem(), buy] }))
  await defaultEstimated.controller.load({ environment: 'DEMO', connected: true })
  const defaultState = defaultEstimated.controller.getState()
  assert.equal(defaultState.selectedIndex, 1)
  assert.equal(defaultState.report.items[defaultState.selectedIndex].billId, '201')

  const unavailable = unavailableItem()
  const fallback = controllerFixture(completeCosts({ items: [unavailable] }))
  await fallback.controller.load({ environment: 'DEMO', connected: true })
  const fallbackState = fallback.controller.getState()
  const fallbackItem = fallbackState.report.items[fallbackState.selectedIndex]
  assert.equal(fallbackState.selectedIndex, 0)
  assert.equal(fallbackItem.billId, '101')
  assert.equal(tradeCostFormulas(fallbackItem), null)
  assert.equal(
    fallbackItem.estimateUnavailableReason || fallbackItem.reference?.reason || '',
    'PASSIVE_ORDER_PLACEMENT_ONLY',
  )
})

test('trade cost controller hides all amounts for incomplete responses', async () => {
  const incomplete = completeCosts({
    complete: false,
    estimatePolicy: null,
    billSetDigest: null,
    fillSetDigest: null,
    fillScanComplete: false,
    tradeBillCount: 7,
    fillCount: 9,
    itemCount: 0,
    matchedFillCount: 0,
    estimatedCount: 0,
    truncated: true,
    items: [estimatedItem()],
    message: '成交历史尚未扫描完整。',
  })
  const fixture = controllerFixture(incomplete)
  await fixture.controller.load({ environment: 'DEMO', connected: true })
  const state = fixture.controller.getState()
  assert.equal(state.report.complete, false)
  assert.deepEqual(state.report.audit, {
    tradeBillCount: 7,
    fillCount: 9,
    itemCount: 0,
    matchedFillCount: 0,
    estimatedCount: 0,
    fillScanComplete: false,
    truncated: true,
    billSetDigest: null,
    fillSetDigest: null,
  })
  assert.equal(state.report.items, undefined)
  assert.equal(state.selectedIndex, -1)
  const serialized = JSON.stringify(state.report)
  assert.doesNotMatch(serialized, /"actual"|"estimated"|"execution"|"items"/)
  assert.doesNotMatch(serialized, /0\.4|-1\.05|101/)
  assert.deepEqual(fixture.requests.map(request => request.path), ['/quant/live/trade-costs'])
  assert.deepEqual(normalizeTradeCostData(incomplete, 'DEMO'), state.report)
})

test('trade cost controller rejects malformed or cross-environment payloads and never fills missing estimates with zero', async () => {
  const missingPolicy = completeCosts({ estimatePolicy: null })
  assert.throws(() => normalizeTradeCostData(missingPolicy, 'DEMO'), /交易成本响应/)
  const malformed = controllerFixture(missingPolicy)
  await malformed.controller.load({ environment: 'DEMO', connected: true })
  assert.equal(malformed.controller.getState().report, null)
  assert.match(malformed.controller.getState().error, /暂未更新/)

  const crossEnvironment = controllerFixture(completeCosts({ environment: 'DEMO' }))
  await crossEnvironment.controller.load({ environment: 'REAL', connected: true })
  assert.equal(crossEnvironment.controller.getState().report, null)
  assert.match(crossEnvironment.controller.getState().error, /暂未更新/)

  const noQuote = unavailableItem({ reason: 'QUOTE_NOT_RECORDED', withReference: false })
  const passive = unavailableItem({
    billId: '103',
    reason: 'PASSIVE_ORDER_PLACEMENT_ONLY',
    withReference: true,
  })
  const noEstimates = controllerFixture(completeCosts({ items: [noQuote, passive] }))
  await noEstimates.controller.load({ environment: 'DEMO', connected: true })
  const state = noEstimates.controller.getState()
  assert.equal(state.report.complete, true)
  assert.equal(state.report.estimatedCount, 0)
  assert.equal(state.selectedIndex, 0)
  for (const item of state.report.items) {
    assert.equal(item.estimated, null)
    assert.equal(tradeCostFormulas(item), null)
    assert.ok(item.estimateUnavailableReason)
  }
  assert.equal(state.report.items[0].estimateUnavailableReason, 'QUOTE_NOT_RECORDED')
  assert.equal(state.report.items[1].estimateUnavailableReason, 'PASSIVE_ORDER_PLACEMENT_ONLY')
  assert.notEqual(tradeCostFormulas(state.report.items[0]), 0)
  assert.deepEqual(noEstimates.requests.map(request => request.path), ['/quant/live/trade-costs'])
})

test('trade cost template separates actual and estimate columns with required disclosures', () => {
  const source = readFileSync(new URL('../src/components/QuantCostAnalysisPanel.vue', import.meta.url), 'utf8')
  for (const text of [
    '交易成本', '近7天', '实际账单', '成本估算分析',
    '估算只分析，不再次扣减实际净额；资金费不分配到单笔成交',
    '带符号手续费 feeSigned', 'realizedPnl', 'netAfterFee', 'balChg',
    '账单标识 billId', '订单标识 orderId', '成交标识 fillId', 'exchangeTradeId',
    '参考盘口', '半价差', '相对对手价滑点', '中价偏差', '× 10,000', '基础数量',
    '估算不可用', 'estimateUnavailableReason', '不回退当前行情',
    'FILL_ALREADY_ALLOCATED', 'FILL_ASSIGNMENT_AMBIGUOUS', 'SIDE_CONFLICT',
    'POSITION_EFFECT_UNKNOWN', 'POSITION_EFFECT_CONFLICT',
    '金额保持隐藏', 'estimatePolicy', 'fillScanComplete', 'billSetDigest', 'fillSetDigest',
  ]) assert.match(source, new RegExp(text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')))
  assert.match(source, /<script setup lang="ts">/)
  assert.match(source, /import type \{/)
  assert.match(source, /createTradeCostPanelController/)
  assert.match(source, /createQuantRequestClient/)
  assert.match(source, /createQuantScope/)
  assert.match(source, /const controller: TradeCostPanelController/)
  assert.match(source, /defineProps<Props>/)
  assert.match(source, /class="cost-columns"/)
  assert.match(source, /<section class="actual-column" aria-label="实际账单">/)
  assert.match(source, /<section class="estimate-column" aria-label="成本估算分析">/)
  assert.match(source, /v-if="selected\.estimated && selected\.reference && selected\.execution && metrics"/)
  assert.match(source, /v-else class="unavailable" role="status"/)
  assert.match(source, /@change="selectFromEvent"/)
  assert.match(source, /watch\(\[/)
  assert.match(source, /\(\) => props\.connected/)
  assert.match(source, /\(\) => props\.real/)
  assert.match(source, /currentSession\(\)\.user\?\.accountId/)
  assert.match(source, /watch\(\(\) => props\.reloadToken/)
  assert.match(source, /report && !report\.complete/)
  assert.doesNotMatch(source, /api\.get\([^)]*(?:order-book|ticker|instruments|market)/)
  assert.doesNotMatch(source, /estimated[\s\S]{0,80}\?\?\s*0/)
  assert.doesNotMatch(source, /\bvm\b|createContext|runInContext/)

  const panelSource = readFileSync(new URL('../src/utils/tradeCostPanel.ts', import.meta.url), 'utf8')
  assert.match(panelSource, /TRADE_COST_TIMEOUT_MILLIS = 45000/)
  assert.match(panelSource, /AbortController/)
  assert.match(panelSource, /defaultTradeCostIndex/)
  assert.match(panelSource, /normalizeTradeCostResponse/)
  assert.match(panelSource, /quantPath\(target, 'trade-costs'\)/)
})

test('account desk mounts trade costs only in full income mode with shared identity and refresh token', () => {
  const source = readFileSync(new URL('../src/components/AccountDesk.vue', import.meta.url), 'utf8')
  assert.match(source, /import QuantCostAnalysisPanel from '\.\/QuantCostAnalysisPanel\.vue'/)
  const mounts = source.match(/<QuantCostAnalysisPanel\b[^>]*\/>/g) || []
  assert.equal(mounts.length, 1)
  assert.match(mounts[0], /v-if="income"/)
  assert.match(mounts[0], /:key="identity"/)
  assert.match(mounts[0], /:real="env==='real'"/)
  assert.match(mounts[0], /:connected="!!snapshot"/)
  assert.match(mounts[0], /:reload-token="requestId"/)
  assert.doesNotMatch(mounts[0], /income \|\| snapshot/)
})

test('trade cost validator rejects reconciled items whose direction or position effect is unconfirmed', () => {
  const unknownEffect = completeCosts()
  unknownEffect.items[1].positionEffect = 'UNKNOWN'
  assert.equal(isCompleteTradeCosts(unknownEffect, 'DEMO'), false)

  const unknownSide = completeCosts()
  unknownSide.items[0].side = 'UNKNOWN'
  assert.equal(isCompleteTradeCosts(unknownSide, 'DEMO'), false)
})

test('trade cost validator keeps unallocated fills visible as actual-only rows with a reason', () => {
  const allocated = completeCosts()
  allocated.items[0].execution = null
  allocated.items[0].reference = null
  allocated.items[0].estimated = null
  allocated.items[0].estimateUnavailableReason = 'FILL_ALREADY_ALLOCATED'
  allocated.items[0].reconciliation = {
    fillMatched: false,
    billIdMatched: null,
    feeMatched: null,
    realizedPnlMatched: null,
    priceQuantityMatched: null,
    reconciled: false,
  }
  allocated.matchedFillCount = 1
  allocated.estimatedCount = 1
  assert.equal(isCompleteTradeCosts(allocated, 'DEMO'), true)

  const missingReason = structuredClone(allocated)
  missingReason.items[0].estimateUnavailableReason = null
  assert.equal(isCompleteTradeCosts(missingReason, 'DEMO'), false)
})
