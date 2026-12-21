import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import {
  createPendingSubmission,
  inputWindowOf,
  isTerminalTaskStatus,
  outcomeLabel,
  parseObservation,
  parseObservationList,
  parsePendingSubmission,
  parseStatus,
  parseSummary,
  parseTask,
  pendingSubmissionStorageKey,
  percent,
  priceBehaviorRequestSignature,
  summaryCell,
  PB_INPUT_BARS,
} from '../src/utils/priceBehavior.js'

const status = {
  taskType: 'PRICE_BEHAVIOR',
  readEnabled: true,
  runEnabled: true,
  scheduleEnabled: false,
  typeEnabled: true,
  algorithmVersion: 'price-behavior-v1',
  zoneVersion: 'zones-v1',
  forwardBars: 6,
  limits: { minHorizon: 1, maxHorizon: 24, maxObservations: 200, maxRangeDays: 31 },
  instruments: ['BTC-USDT-SWAP', 'XAU-USDT-SWAP', 'QQQ-USDT-SWAP', 'SPY-USDT-SWAP'],
  typeSetting: { taskType: 'PRICE_BEHAVIOR', enabled: true, updatedBy: 'operator' },
}

const observation = {
  id: 105,
  instId: 'BTC-USDT-SWAP',
  timeframe: '4H',
  dataCutoffAt: '2026-12-18T00:00:00Z',
  observedAt: '2026-12-18T00:01:00Z',
  direction: 'LONG',
  triggerType: 'SUPPORT_RECLAIM_LONG',
  sourceStatus: 'OPPORTUNITY',
  zoneVersion: 'zones-v1',
  evaluationVersion: 'price-behavior-v1',
  horizonBars: 6,
  outcome: 'BREAKOUT',
  outcomeDetail: '窗口内收盘达到目标。',
  windowComplete: true,
  barsAvailable: 6,
  overlapSkipped: false,
  dataSource: 'OKX_PUBLIC',
  sourceObservationId: 98,
  sourceInputDigest: 'a'.repeat(64),
  firstTaskId: 'pb-1',
  lastTaskId: 'pb-2',
  window: {
    startAt: '2026-12-18T00:00:00Z',
    endAt: '2026-12-19T00:00:00Z',
    barsExpected: 6,
    barsAvailable: 6,
    complete: true,
  },
  inputWindow: {
    startAt: '2026-12-07T20:00:00Z',
    endAt: '2026-12-18T00:00:00Z',
    bars: 61,
    digest: 'b'.repeat(64),
    sourceDigest: 'a'.repeat(64),
    rebuildStatus: 'MATCHED',
  },
  performance: {
    maxFavorableExcursion: 0.042,
    maxAdverseExcursion: -0.011,
    forwardReturn: 0.032,
  },
  signalClose: 101.2,
  triggerPrice: 99,
  invalidPrice: 96,
  targetPrice: 108,
  zones: {
    support: { center: 100, lower: 98, upper: 102, count: 5 },
    resistance: { center: 110, lower: 108, upper: 112, count: 4 },
    base: { support: { center: 99, lower: 97, upper: 101, count: 0 }, resistance: { center: 111, lower: 109, upper: 113, count: 0 } },
  },
  plans: [
    { direction: 'LONG', trigger: 99, invalid: 96, target: 108, confirmed: true },
    { direction: 'SHORT', trigger: 109, invalid: 112, target: 101, confirmed: false },
  ],
}

test('status and summary are parsed without inventing missing counts', () => {
  const parsedStatus = parseStatus(status)
  assert.equal(parsedStatus.forwardBars, 6)
  assert.deepEqual(parsedStatus.instruments, status.instruments)
  assert.equal(parsedStatus.limits.maxRangeDays, 31)

  const parsedSummary = parseSummary({
    enabled: true,
    from: '2026-11-18T00:00:00Z',
    to: '2026-12-18T00:00:00Z',
    horizonBars: 6,
    algorithmVersion: 'price-behavior-v1',
    zoneVersion: 'zones-v1',
    markets: [{
      instId: 'BTC-USDT-SWAP',
      directions: [{
        direction: 'LONG', triggered: 4, breakout: 2, invalidated: 1, reversed: 0, unresolved: 1,
        pending: 2, dataGap: 0, overlapSkipped: 1,
        rebuild: { matched: 4, mismatch: 0, unavailable: 0 },
        performance: { resolved: 4, meanFavorableExcursion: 0.02, meanAdverseExcursion: -0.01, meanForwardReturn: 0.015 },
      }],
      noSignal: 3, rejected: 1, rejectedReasons: { '行情暂不可用': 1 },
    }],
    totals: { triggered: 4, resolved: 4, pending: 2, dataGap: 0, observations: 10 },
  })
  assert.equal(summaryCell(parsedSummary, 'BTC-USDT-SWAP', 'LONG').breakout, 2)
  assert.equal(parsedSummary.markets[0].rejectedReasons['行情暂不可用'], 1)
  assert.equal(parsedSummary.totals.observations, 10)
  assert.equal(parseSummary({ enabled: true, markets: [{ instId: 'BTC' }] }), null)
})

test('unverified observations and pending verification counts stay separate from valid results', () => {
  const parsedSummary = parseSummary({
    enabled: true,
    markets: [{
      instId: 'BTC-USDT-SWAP',
      pendingVerification: 2,
      directions: [{
        direction: 'LONG', triggered: 1, breakout: 1, invalidated: 0, reversed: 0, unresolved: 0,
        pending: 0, dataGap: 0, pendingVerification: 2, overlapSkipped: 0,
        rebuild: { matched: 1, mismatch: 1, unavailable: 1, unverified: 0 },
        performance: { resolved: 1, meanFavorableExcursion: 0.02, meanAdverseExcursion: -0.01, meanForwardReturn: 0.02 },
      }],
      noSignal: 0, rejected: 0, rejectedReasons: {},
    }],
    totals: { triggered: 1, resolved: 1, pending: 0, dataGap: 0, pendingVerification: 2, observations: 3 },
  })
  assert.equal(summaryCell(parsedSummary, 'BTC-USDT-SWAP', 'LONG').pendingVerification, 2)
  assert.equal(parsedSummary.totals.pendingVerification, 2)
  assert.equal(parsedSummary.markets[0].directions[0].rebuild.unavailable, 1)

  const parsedObservation = parseObservation({
    ...observation,
    outcome: 'UNVERIFIED',
    outcomeDetail: '原始 61 根摘要不一致，保留观察待核验。',
    evaluationRevision: 3,
    correctionCount: 1,
    revisions: [{
      revision: 3, changeType: 'REJECTED_CORRECTION', applied: false, taskId: 'pb-3',
      attempt: 1, rebuildStatus: 'MISMATCH', outcome: 'UNVERIFIED', reason: '摘要不一致',
    }],
  })
  assert.equal(parsedObservation.outcome, 'UNVERIFIED')
  assert.equal(outcomeLabel(parsedObservation.outcome), '待核验')
  assert.equal(parsedObservation.evaluationRevision, 3)
  assert.equal(parsedObservation.correctionCount, 1)
  assert.equal(parsedObservation.revisions[0].applied, false)
})

test('observation detail exposes the original input window and plan levels', () => {
  const parsed = parseObservation(observation)
  assert.equal(parsed.id, 105)
  assert.equal(parsed.inputWindow.bars, PB_INPUT_BARS)
  assert.equal(parsed.inputWindow.rebuildStatus, 'MATCHED')
  assert.equal(parsed.zones.support.center, 100)
  assert.equal(parsed.plans[0].target, 108)
  const window = inputWindowOf(parsed)
  assert.equal(window.durationHours, 61 * 4)
  assert.equal(window.digest, 'b'.repeat(64))
  assert.equal(outcomeLabel('PENDING'), '未满窗口')
  assert.equal(percent(0.032), '3.20%')
})

test('observation lists accept only valid rows and keep totals', () => {
  const parsed = parseObservationList({ enabled: true, total: 2, limit: 50, offset: 0, items: [observation, { bad: true }] })
  assert.equal(parsed.total, 2)
  assert.equal(parsed.items.length, 1)
  assert.equal(parsed.items[0].outcome, 'BREAKOUT')
})

test('task snapshots keep task number, digest, result and failure reason', () => {
  const parsed = parseTask({
    taskId: 'pb-123',
    taskType: 'PRICE_BEHAVIOR',
    status: 'FAILED',
    progress: 100,
    inputDigest: 'c'.repeat(64),
    algorithmVersion: 'price-behavior-v1',
    failureReason: '行情源不可用',
    parameters: { horizonBars: 6 },
    result: { totals: { triggered: 0 } },
    attempt: 2,
    maxAttempts: 3,
    recoveryCount: 1,
    resultDigest: 'd'.repeat(64),
    events: [{ sequence: 1, type: 'queued' }, { sequence: 2, type: 'running', occurredAt: '2026-12-18T01:00:00Z' }],
  })
  assert.equal(parsed.taskId, 'pb-123')
  assert.equal(parsed.failureReason, '行情源不可用')
  assert.equal(parsed.result.totals.triggered, 0)
  assert.equal(parsed.attempt, 2)
  assert.equal(parsed.recoveryCount, 1)
  assert.equal(parsed.events.length, 2)
  assert.equal(isTerminalTaskStatus(parsed.status), true)
})

test('pending submission records preserve the same key and request across reloads', () => {
  const request = { instIds: ['BTC-USDT-SWAP'], horizonBars: 6, from: '2026-12-01T00:00:00Z' }
  const record = createPendingSubmission('pb-pending-key', request, '2026-12-18T01:00:00Z')
  assert.equal(record.requestSignature, priceBehaviorRequestSignature(request))
  const parsed = parsePendingSubmission(JSON.parse(JSON.stringify(record)))
  assert.equal(parsed.idempotencyKey, 'pb-pending-key')
  assert.deepEqual(parsed.request, request)
  assert.equal(pendingSubmissionStorageKey('account-1'), 'coinscope.price-behavior.pending.account-1')
  assert.equal(parsePendingSubmission({ idempotencyKey: 'bad', request }), null)
})

test('price page wires summary to observation detail and original input window', () => {
  const panel = readFileSync(new URL('../src/components/PriceBehaviorPanel.vue', import.meta.url), 'utf8')
  const page = readFileSync(new URL('../src/views/QuantResearchView.vue', import.meta.url), 'utf8')
  assert.match(panel, /@click="openDirection\(market\.instId, direction\.direction\)"/)
  assert.match(panel, /@click="openObservation\(row\.id\)"/)
  assert.match(panel, /selected\.inputWindow\.startAt/)
  assert.match(panel, /selected\.inputWindow\.endAt/)
  assert.match(panel, /selected\.inputWindow\.bars/)
  assert.match(panel, /selected\.inputWindow\.rebuildStatus/)
  assert.match(panel, /\/quant\/research\/price-behavior\/tasks/)
  assert.match(panel, /idempotencyKey: idempotencyKey \|\| undefined/)
  assert.match(panel, /sessionStorage\.setItem/)
  assert.match(panel, /setInterval\(\(\) => void pollActiveTasks\(\), 3000\)/)
  assert.match(panel, /selected\.revisions/)
  assert.match(panel, /taskDetail\.events/)
  assert.match(page, /DecisionIndicator/)
  assert.match(page, /价格行为/)
})
