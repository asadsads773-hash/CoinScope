import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import {
  createForwardValidationController,
  forwardSealedResultPath,
  forwardValidationPath,
  isForwardObservation,
  normalizeForwardSealedLookup,
  normalizeForwardValidationResponse,
} from '../src/utils/forwardValidation.ts'

const START = '2026-01-01T00:00:00.000Z'
const END = '2026-04-01T00:00:00.000Z'
const DIGEST = 'a'.repeat(64)
const SESSION = 'session-1'
const VERSION = '33333333-3333-3333-3333-333333333333'

function fills() {
  return Array.from({ length: 20 }, (_, index) => [
    {
      fillId: `open-${index}`,
      billId: String(1000 + index * 2),
      orderId: `open-order-${index}`,
      clientOrderId: `open-client-${index}`,
      instId: 'BTC-USDT-SWAP',
      side: 'BUY',
      posSide: 'LONG',
      ts: new Date(Date.parse(START) + 100_000 + index * 2000).toISOString(),
      executionKind: 'OPEN',
      roundTripId: `trip-${index}`,
      size: 1,
      pnl: 0,
      fee: -0.15,
      net: -0.15,
    },
    {
      fillId: `close-${index}`,
      billId: String(1001 + index * 2),
      orderId: `close-order-${index}`,
      clientOrderId: `close-client-${index}`,
      instId: 'BTC-USDT-SWAP',
      side: 'SELL',
      posSide: 'LONG',
      ts: new Date(Date.parse(START) + 101_000 + index * 2000).toISOString(),
      executionKind: 'CLOSE',
      roundTripId: `trip-${index}`,
      size: 1,
      pnl: 3,
      fee: -0.4,
      net: 2.6,
    },
  ]).flat()
}

function roundTrips() {
  return Array.from({ length: 20 }, (_, index) => ({
    roundTripId: `trip-${index}`,
    instId: 'BTC-USDT-SWAP',
    direction: 'LONG',
    openedAt: new Date(Date.parse(START) + 100_000 + index * 2000).toISOString(),
    closedAt: new Date(Date.parse(START) + 101_000 + index * 2000).toISOString(),
    openQuantity: 1,
    closedQuantity: 1,
    openFillCount: 1,
    closeFillCount: 1,
    grossPnl: 3,
    fees: -0.55,
    funding: 0,
    net: 2.45,
    status: 'CLOSED',
    fillIds: [`open-${index}`, `close-${index}`],
    billIds: [String(1000 + index * 2), String(1001 + index * 2)],
  }))
}

function samples() {
  return Array.from({ length: 91 }, (_, day) => {
    const sampledAt = new Date(Date.parse(START) + day * 86_400_000).toISOString()
    return {
      sampledAt,
      samplingKey: `seed-${day}`,
      sessionStatus: 'RUNNING',
      ledgerStatus: 'COMPLETE',
      ledgerCoveredFrom: START,
      ledgerCoveredTo: sampledAt,
      versionId: VERSION,
      eventCount: 0,
      fillCount: 40,
      billCount: 40,
      fillScanComplete: true,
      evidenceDigest: DIGEST,
    }
  })
}

function sealedResult(overrides = {}) {
  return {
    acceptanceId: 'acceptance-29-1',
    resultId: 'acceptance-29-1',
    observationId: 'obs-forward-1',
    cutoffAt: END,
    windowEndAt: END,
    requiredEndAt: END,
    modelVersion: 'V12-FORWARD-MODEL-2',
    criteriaDigest: 'c'.repeat(64),
    sourceDigest: 'd'.repeat(64),
    baselineDigest: 'e'.repeat(64),
    eventDigest: 'f'.repeat(64),
    orderDigest: '1'.repeat(64),
    fillDigest: '2'.repeat(64),
    billDigest: '3'.repeat(64),
    conclusion: 'PASSED',
    passed: true,
    netProfitUsdt: 49,
    feeUsdt: 11,
    fundingFeeUsdt: 0,
    closedRoundTripCount: 20,
    reconciliationVerdict: 'RECONCILED',
    sealedAt: '2026-04-01T00:00:01.000Z',
    sealedBy: 'forward-worker',
    evidence: { status: 'sealed' },
    ...overrides,
  }
}

const excluded = () => ({
  preStart: 0,
  preStartPosition: 0,
  preStartPendingOrder: 0,
  preStartPositionClose: 0,
  preStartPositionPnl: 0,
  lateRecord: 0,
  manual: 0,
  otherVersion: 0,
  otherInstance: 0,
  otherInstrument: 0,
  real: 0,
  otherAccount: 0,
  transfer: 0,
  duplicateIgnored: 0,
  ambiguousMatch: 0,
  unattributedSettlement: 0,
  fundingUnattributed: 0,
  fundingExcludedUsdt: 0,
  unverifiedOrder: 0,
  unverifiedFill: 0,
  missingFill: 0,
  missingBill: 0,
  reverseFill: 0,
  multiCurrency: 0,
  unclassified: 0,
})

const baseReport = (overrides = {}) => ({
  enabled: true,
  environment: 'DEMO',
  scope: 'FORWARD_OBSERVATION',
  asOf: END,
  observationId: 'obs-forward-1',
  accountId: 'demo-account',
  startAt: START,
  frozenAt: '2025-12-31T23:59:00.000Z',
  frozenBy: 'operator',
  requiredEndAt: END,
  cutoffAt: END,
  status: 'PASSED',
  runHealth: 'HEALTHY',
  passed: true,
  historicalPassed: true,
  requiresNewObservation: false,
  currentPassBlockedByStale: false,
  durationSatisfied: true,
  sampleSatisfied: true,
  windowReadyToSeal: true,
  validObservationSeconds: 90 * 86_400,
  requiredObservationSeconds: 90 * 86_400,
  validObservationDays: 90,
  requiredObservationDays: 90,
  interruptionCount: 0,
  restartCount: 0,
  faultCount: 0,
  sessionEventCount: 0,
  lastSampledAt: END,
  identityStatus: 'VERIFIED',
  evidenceModelVersion: 'V12-FORWARD-EVIDENCE-2',
  strategy: {
    sessionId: SESSION,
    versionId: VERSION,
    lifecycleVersionId: VERSION,
    templateId: 'double-ma',
    strategyName: '双均线',
    instId: 'BTC-USDT-SWAP',
    bar: '4H',
    parametersDigest: 'b'.repeat(64),
    strategyDigest: 'b'.repeat(64),
    contentDigest: 'c'.repeat(64),
    lifecycleBoundAtMs: Date.parse(START) - 60_000,
    identityStatus: 'VERIFIED',
  },
  criteria: {
    minDurationDays: 90,
    minClosedTrades: 20,
    minNetProfitUsdt: 49,
    maxTradingCostUsdt: 11,
    maxRealizedDrawdownUsdt: 8,
    maxEvidenceGapSeconds: 86_400,
    criteriaDigest: 'c'.repeat(64),
  },
  metrics: {
    matchedBillCount: 40,
    matchedFillCount: 40,
    openingBillCount: 20,
    closingFillCount: 20,
    closedTradeCount: 20,
    roundTripCount: 20,
    grossRealizedPnl: 60,
    tradingFees: -11,
    fundingPnl: 0,
    tradingCostsUsdt: 11,
    netAfterCostUsdt: 49,
    realizedDrawdownUsdt: 8,
    settlementCcy: 'USDT',
  },
  excluded: excluded(),
  currentHealth: {
    status: 'HEALTHY',
    asOf: END,
    lastSampledAt: END,
    fresh: true,
    gapCount: 0,
    faultCount: 0,
    interruptionCount: 0,
    restartCount: 0,
  },
  currentEvaluation: {
    status: 'PASSED',
    passed: true,
    blocked: false,
    reason: 'CURRENT_AND_SEALED_EVIDENCE_HEALTHY',
  },
  sealedResult: sealedResult(),
  baseline: {
    status: 'SEALED',
    frozenAt: START,
    preStartPositionCount: 0,
    preStartPendingOrderCount: 0,
    preStartOrderCount: 0,
    positionDigest: '4'.repeat(64),
    orderDigest: '5'.repeat(64),
    pendingOrderDigest: '6'.repeat(64),
    ledgerDigest: '7'.repeat(64),
    sourceDigest: '8'.repeat(64),
  },
  integrityFailures: [],
  passFailures: [],
  warnings: [],
  gaps: [],
  samples: samples(),
  matchedTrades: fills(),
  roundTrips: roundTrips(),
  complete: true,
  sampling: {
    enabled: true,
    sampleDelaySeconds: 300,
    nextDueAt: '2026-04-01T00:05:00.000Z',
    lastAttemptAt: END,
  },
  message: '已满足冻结门槛。',
  ...overrides,
})

const overview = observation => ({
  enabled: true,
  environment: 'DEMO',
  scope: 'FORWARD_PROFIT_VALIDATION',
  asOf: END,
  readEnabled: true,
  freezeEnabled: true,
  samplingEnabled: true,
  sealedLookupEnabled: true,
  accountAvailable: true,
  message: '独立观察统计。',
  observations: [observation],
  eligibleSessions: [{
    sessionId: SESSION,
    lifecycleVersionId: VERSION,
    versionId: VERSION,
    accountId: 'demo-account',
    environment: 'DEMO',
    templateId: 'double-ma',
    strategyName: '双均线',
    instId: 'BTC-USDT-SWAP',
    bar: '4H',
    status: 'RUNNING',
    strategyDigest: 'b'.repeat(64),
    contentDigest: 'c'.repeat(64),
    bindingStatus: 'BOUND',
    lifecycleState: 'OBSERVING',
    createdAt: '2025-12-31T23:00:00.000Z',
    existingOrderCount: 0,
    canFreezeNewObservation: true,
  }],
})

test('validator separates current pass from historical sealed evidence', () => {
  assert.equal(isForwardObservation(baseReport()), true)

  const stale = baseReport({
    status: 'OBSERVING',
    runHealth: 'STALE',
    passed: false,
    currentPassBlockedByStale: true,
    currentHealth: {
      ...baseReport().currentHealth,
      status: 'STALE',
      fresh: false,
    },
    currentEvaluation: {
      status: 'EVIDENCE_STALE',
      passed: false,
      blocked: true,
      reason: 'CURRENT_EVIDENCE_NOT_HEALTHY',
    },
  })
  assert.equal(isForwardObservation(stale), true)
  assert.equal(stale.historicalPassed, true)
  assert.equal(stale.sealedResult.passed, true)
  assert.equal(stale.passed, false)
  assert.equal(isForwardObservation({ ...stale, passed: true }), false)
  assert.equal(isForwardObservation({ ...stale, status: 'PASSED' }), false)

  const unverified = baseReport({
    identityStatus: 'UNVERIFIED',
    strategy: { ...baseReport().strategy, identityStatus: 'UNVERIFIED' },
  })
  assert.equal(isForwardObservation({ ...unverified, passed: false }), false)
  assert.equal(isForwardObservation(unverified), false)
})

test('one partial-close cycle never counts as twenty closed trades', () => {
  const partial = baseReport({
    status: 'INSUFFICIENT_SAMPLE',
    passed: false,
    historicalPassed: false,
    sampleSatisfied: false,
    currentEvaluation: {
      status: 'INSUFFICIENT_SAMPLE',
      passed: false,
      blocked: true,
      reason: 'HISTORICAL_ACCEPTANCE_NOT_PASSED',
    },
    sealedResult: null,
    roundTrips: [{
      ...roundTrips()[0],
      status: 'PARTIALLY_CLOSED',
      closedQuantity: 0.5,
      closeFillCount: 20,
      closedAt: null,
    }],
    matchedTrades: fills().slice(0, 21),
    metrics: {
      ...baseReport().metrics,
      matchedBillCount: 21,
      matchedFillCount: 21,
      closingFillCount: 20,
      closedTradeCount: 0,
      roundTripCount: 1,
      grossRealizedPnl: 3,
      tradingFees: -8.15,
      tradingCostsUsdt: 8.15,
      netAfterCostUsdt: -5.15,
    },
  })
  assert.equal(isForwardObservation(partial), true)
  assert.equal(partial.metrics.closedTradeCount, 0)
})

test('overview and sealed lookup remain strictly GET-only and validate forged evidence', async () => {
  const report = baseReport()
  const lookup = {
    enabled: true,
    environment: 'DEMO',
    scope: 'FORWARD_SEALED_RESULT',
    asOf: END,
    readOnly: true,
    acceptanceId: report.sealedResult.acceptanceId,
    observationId: report.observationId,
    accountId: report.accountId,
    sessionId: SESSION,
    lifecycleVersionId: VERSION,
    strategyDigest: 'b'.repeat(64),
    message: '只读查验。',
    acceptance: report.sealedResult,
  }
  const calls = []
  assert.equal(normalizeForwardSealedLookup(lookup).acceptance.acceptanceId, 'acceptance-29-1')
  const client = {
    async get(path) {
      calls.push(['GET', path])
      return { data: path.includes('forward-sealed-results') ? lookup
        : path.endsWith('/obs-forward-1') ? report : overview(report) }
    },
    async post(path) {
      calls.push(['POST', path])
      return { data: report }
    },
  }
  const controller = createForwardValidationController(client)
  await controller.load('obs-forward-1')
  await controller.lookupSealed(report.sealedResult.acceptanceId)
  await controller.sample('obs-forward-1')
  await controller.freeze({ sessionId: SESSION, lifecycleVersionId: VERSION })

  assert.equal(controller.getState().sealedLookup.acceptance.acceptanceId, 'acceptance-29-1')
  const gets = calls.filter(([method]) => method === 'GET')
  assert.deepEqual(gets.slice(0, 3), [
    ['GET', '/quant/live/forward-observations'],
    ['GET', '/quant/live/forward-observations/obs-forward-1'],
    ['GET', '/quant/live/forward-sealed-results/acceptance-29-1'],
  ])
  assert.equal(gets.filter(([, path]) => path.includes('forward-sealed-results')).length, 1)
  assert.ok(calls.some(([method, path]) => method === 'POST'
    && path === '/quant/live/forward-observations/obs-forward-1/sample'))
  assert.equal(forwardValidationPath(), '/quant/live/forward-observations')
  assert.equal(forwardSealedResultPath('acceptance-29-1'),
    '/quant/live/forward-sealed-results/acceptance-29-1')
  assert.throws(() => normalizeForwardValidationResponse({
    ...overview(report),
    observations: [baseReport({ passed: true, runHealth: 'STALE' })],
  }))
})

test('UI renders baseline, round trips, sealed id and stale current block', () => {
  const panel = readFileSync(
    new URL('../src/components/QuantForwardValidationPanel.vue', import.meta.url), 'utf8')
  const view = readFileSync(new URL('../src/views/QuantResearchView.vue', import.meta.url), 'utf8')
  assert.match(panel, /当前健康/)
  assert.match(panel, /历史封存凭证/)
  assert.match(panel, /完整闭合往返交易/)
  assert.match(panel, /起点基线与迟到控制/)
  assert.match(panel, /当前采样过期、账本断档或证据发生变化/)
  assert.match(panel, /acceptanceId/)
  assert.match(panel, /preStartPendingOrder/)
  assert.match(panel, /fundingUnattributed/)
  assert.match(panel, /按验收 ID 只读查验/)
  assert.match(view, /DecisionIndicator/)
  assert.doesNotMatch(view, /前向验证/)

  const security = readFileSync(new URL(
    '../../backend/src/main/java/com/stockvision/auth/AuthSecurityConfiguration.java',
    import.meta.url,
  ), 'utf8')
  assert.match(security, /\/api\/quant\/live\/forward-observations/)
  assert.match(security, /\/api\/quant\/live\/forward-observations\/\*\/sample/)
  assert.match(security, /\/api\/quant\/live\/forward-sealed-results\/\*/)
  assert.doesNotMatch(security, /\/api\/quant\/real\/forward-observations/)
})
