import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { compileScript, parse } from '@vue/compiler-sfc'
import {
  BACKTEST_API_PATH,
  BACKTEST_MATCHING_RULE,
  BACKTEST_TASK_TYPE,
  BUDGET_REFERENCE_USDT,
  allowedBarsFor,
  backtestUnfilledReasonText,
  backtestInputSignature,
  barsForUtcRange,
  buildBacktestInput,
  createPendingBacktestSubmission,
  defaultBacktestConstraints,
  exportUrl,
  isFailedStatus,
  isExplicitBacktestRejection,
  isTerminalStatus,
  jobStatusLabel,
  minimumBarsFor,
  normalizeBacktestResult,
  parseBacktestCatalog,
  parseBacktestInstrumentSpec,
  parseJobList,
  parseJobSnapshot,
  parseJobTypes,
  parsePendingBacktestSubmission,
  pendingBacktestStorageKey,
  strategyVersionOf,
  strategyVersionsFor,
  tradesCsv,
  utcIsoFromLocalInput,
  validateBacktestInput,
} from '../src/utils/researchBacktest.ts'
import { createResearchJobSubscription } from '../src/utils/researchSubscription.ts'

const catalogPayload = {
  engine: { name: 'vn.py CTA', version: '0.9.0', ctaVersion: '0.4.0', ctaCommit: '7a8768de9784dda35a7b261a7ade1dbfbff50919' },
  templates: [{
    id: 'double-ma', name: '双均线策略', version: '1.0.0', versions: ['1.0.0', '1.0.1'],
    codeDigest: 'abc123', allowedBars: ['15m', '1H', '4H'], minimumBars: { '4H': 300 },
    warmupBars: { '4H': 100 },
    parameters: [{ key: 'fast_window', label: '快均线', type: 'integer', default: 10, min: 2, max: 98 }],
  }, {
    id: 'broken-template',
  }],
  rules: {
    maxBars: 3000,
    symbols: ['BTC-USDT'],
    swapSymbols: ['BTC-USDT-SWAP', 'ETH-USDT-SWAP'],
    settings: { capital: { min: 10, max: 100_000_000, default: 100_000 } },
  },
}
const catalog = parseBacktestCatalog(catalogPayload)

const validForm = {
  templateId: 'double-ma', strategyVersion: '1.0.1', instId: 'BTC-USDT-SWAP', bar: '4H', bars: 355,
  capital: 200, executionMode: 'executable', leverage: 2, maxVolumeParticipationRate: 0.01,
  ratePercent: 0.05, slippage: 0.01, size: 0.01, priceTick: 0.1,
  minSize: 0.1, lotSize: 0.1, includeFunding: true, seed: 42,
  startAt: '2025-01-01T00:00', endAt: '2025-03-01T00:00',
}

test('catalog parser preserves strategy versions, constraints and symbols', () => {
  assert.ok(catalog)
  assert.equal(catalog.templates.length, 2)
  assert.deepEqual(catalog.symbols, ['BTC-USDT-SWAP', 'ETH-USDT-SWAP', 'BTC-USDT'])
  assert.equal(catalog.maxBars, 3000)
  assert.equal(catalog.settings.capital.min, 10)
  const template = catalog.templates[0]
  assert.equal(strategyVersionOf(template, catalog.engine), '1.0.0')
  assert.deepEqual(strategyVersionsFor(template), ['1.0.0', '1.0.1'])
  assert.deepEqual(allowedBarsFor(template), ['15m', '1H', '4H'])
  assert.equal(minimumBarsFor(template, '4H'), 300)
  assert.equal(minimumBarsFor(template, '1H'), 300)
  assert.equal(parseBacktestCatalog({ templates: [] }), null)
  assert.equal(parseBacktestCatalog(null), null)
})

test('backtest input freezes execution mode, selected version, data window, budget, costs, constraints, seed and matching rule', () => {
  assert.equal(validateBacktestInput(validForm, catalog.templates[0], catalog), '')
  const input = buildBacktestInput(validForm, catalog.templates[0], catalog.engine, {
    fast_window: 12, accidental: 99,
  })
  assert.deepEqual(input, {
    templateId: 'double-ma',
    instId: 'BTC-USDT-SWAP',
    bar: '4H',
    bars: 355,
    capital: 200,
    executionMode: 'executable',
    leverage: 2,
    maxVolumeParticipationRate: 0.01,
    rate: 0.0005,
    slippage: 0.01,
    size: 0.01,
    priceTick: 0.1,
    parameters: { fast_window: 12, accidental: 99 },
    strategyVersion: '1.0.1',
    seed: 42,
    minSize: 0.1,
    lotSize: 0.1,
    includeFunding: true,
    matchingRule: BACKTEST_MATCHING_RULE,
    startAt: '2025-01-01T00:00:00.000Z',
    endAt: '2025-03-01T00:00:00.000Z',
  })
  assert.equal(barsForUtcRange('2025-01-01T00:00', '2025-03-01T00:00', '4H'), 355)
  assert.equal(barsForUtcRange('2025-01-01T00:01', '2025-03-01T00:00', '4H'), null)
  assert.equal(input.capital, BUDGET_REFERENCE_USDT)
  assert.equal(input.executionMode, 'executable')
  assert.equal(input.leverage, 2)
  assert.equal(input.maxVolumeParticipationRate, 0.01)
  assert.equal(utcIsoFromLocalInput('2025-01-01T04:30:15'), '2025-01-01T04:30:15.000Z')
  assert.equal(utcIsoFromLocalInput('not-a-time'), '')
})

test('form validation rejects unwhitelisted versions, unsafe constraints, funding on spot and misaligned windows', () => {
  const template = catalog.templates[0]
  const invalidCases = [
    [{ executionMode: 'live' }, /执行口径/],
    [{ strategyVersion: '9.9.9' }, /允许的策略版本/],
    [{ capital: 9.99 }, /起始预算/],
    [{ capital: 100_000_001 }, /起始预算/],
    [{ leverage: 0.5 }, /杠杆倍数/],
    [{ leverage: 101 }, /杠杆倍数/],
    [{ maxVolumeParticipationRate: 0 }, /参与率/],
    [{ maxVolumeParticipationRate: 1.01 }, /参与率/],
    [{ instId: 'BTC-USDT', includeFunding: false, leverage: 2 }, /必须为 1/],
    [{ bars: 299 }, /K 线根数/],
    [{ bars: 300.5 }, /K 线根数/],
    [{ ratePercent: 1.1 }, /手续费率/],
    [{ slippage: -0.01 }, /滑点/],
    [{ size: 0 }, /合约乘数/],
    [{ priceTick: 0 }, /最小价格步长/],
    [{ minSize: 0.2, lotSize: 0.3 }, /步长不能大于/],
    [{ minSize: 0.25, lotSize: 0.1 }, /整数倍/],
    [{ seed: 1.5 }, /随机种子/],
    [{ startAt: '2025-01-01T00:00', endAt: '' }, /同时填写/],
    [{ startAt: '2025-02-01T00:00', endAt: '2025-01-01T00:00' }, /早于/],
    [{ startAt: '2025-01-01T00:01', endAt: '2025-02-01T00:00' }, /整点边界/],
    [{ bars: 600 }, /含预热.*应为 355 根/],
    [{ instId: 'BTC-USDT', includeFunding: true }, /现货回测仅支持交易成本/],
    [{ instId: 'SOL-USDT-SWAP' }, /受支持的/],
  ]
  for (const [patch, pattern] of invalidCases) {
    assert.match(validateBacktestInput({ ...validForm, ...patch }, template, catalog), pattern)
  }
  assert.equal(validateBacktestInput({ ...validForm, startAt: '', endAt: '' }, template, catalog), '')
  assert.equal(validateBacktestInput({ ...validForm, minSize: 1, lotSize: 0.1 }, template, catalog), '')
  assert.match(validateBacktestInput(validForm, {
    ...template, retiredFor: [{ instId: 'BTC-USDT-SWAP', bar: '4H' }],
  }, catalog), /下架/)
})

test('execution mode defaults to executable, ignores constraints during research replay and freezes mode changes', () => {
  const defaulted = { ...validForm }
  delete defaulted.executionMode
  delete defaulted.leverage
  delete defaulted.maxVolumeParticipationRate
  assert.equal(validateBacktestInput(defaulted, catalog.templates[0], catalog), '')
  const executable = buildBacktestInput(defaulted, catalog.templates[0], catalog.engine, { fast_window: 12 })
  assert.equal(executable.executionMode, 'executable')
  assert.equal(executable.leverage, 1)
  assert.equal(executable.maxVolumeParticipationRate, 0.01)

  const researchForm = {
    ...validForm, executionMode: 'research', leverage: 0, maxVolumeParticipationRate: 2,
  }
  assert.equal(validateBacktestInput(researchForm, catalog.templates[0], catalog), '')
  const research = buildBacktestInput(researchForm, catalog.templates[0], catalog.engine, { fast_window: 12 })
  assert.equal(research.executionMode, 'research')
  assert.equal(Object.hasOwn(research, 'leverage'), false)
  assert.equal(Object.hasOwn(research, 'maxVolumeParticipationRate'), false)
  assert.notEqual(backtestInputSignature(research), backtestInputSignature(executable))
})

test('job snapshots accept backend failure objects, list envelopes and type switches', () => {
  const snapshot = parseJobSnapshot({
    jobId: 'job-23', taskType: 'BACKTEST', idempotencyKey: 'backtest-key-23', status: 'failed', progress: 70,
    inputDigest: 'a'.repeat(64), strategyVersion: '1.0.0', algorithmVersion: 'match-v1',
    input: { strategyVersion: '1.0.0' }, error: { code: 'UPSTREAM_TIMEOUT', message: '研究服务超时' },
    createdAt: '2025-01-01T00:00:00Z', result: null,
  })
  assert.equal(snapshot.status, 'FAILED')
  assert.equal(snapshot.error, 'UPSTREAM_TIMEOUT: 研究服务超时')
  assert.equal(isFailedStatus(snapshot.status), true)
  assert.equal(isTerminalStatus(snapshot.status), true)
  assert.equal(snapshot.progress, 70)
  assert.equal(snapshot.idempotencyKey, 'backtest-key-23')
  const legacy = parseJobSnapshot({ id: 'legacy', jobType: 'BACKTEST', status: 'queued', error: 'quota' })
  assert.equal(legacy.taskType, 'BACKTEST')
  assert.equal(legacy.error, 'quota')
  assert.equal(parseJobSnapshot({ jobId: 'missing-status' }), null)
  assert.equal(parseJobList({ jobs: [snapshot] })[0].jobId, 'job-23')
  assert.equal(parseJobList({ jobs: 'invalid' }), null)
  const types = parseJobTypes({
    jobsEnabled: true, scheduleEnabled: false,
    types: [{ taskType: 'BACKTEST', configured: true, enabled: false, reason: 'disabled-by-operator' }],
  })
  assert.deepEqual(types.types[0], {
    taskType: 'BACKTEST', configured: true, enabled: false, reason: 'disabled-by-operator',
  })
  assert.equal(parseJobTypes({ jobsEnabled: true }), null)
  assert.equal(BACKTEST_TASK_TYPE, 'BACKTEST')
  assert.equal(BACKTEST_API_PATH, '/quant/research/backtests')
  assert.equal(jobStatusLabel('RUNNING'), '运行中')
})

test('23 instrument endpoint accepts spot and swap specifications without falling back to live swap-only API', () => {
  assert.deepEqual(parseBacktestInstrumentSpec({
    instId: 'BTC-USDT', marketType: 'SPOT', tickSz: 0.1, lotSz: 0.00001, minSz: 0.0001, ctVal: 1,
  }, 'BTC-USDT'), {
    instId: 'BTC-USDT', marketType: 'SPOT', tickSz: 0.1, lotSz: 0.00001, minSz: 0.0001, ctVal: 1,
  })
  assert.deepEqual(parseBacktestInstrumentSpec({
    marketType: 'SWAP',
    swapInstrument: { spec: { instId: 'BTC-USDT-SWAP', tickSz: 0.1, lotSz: 0.1, minSz: 0.01, ctVal: 0.01 } },
  }, 'BTC-USDT-SWAP'), {
    instId: 'BTC-USDT-SWAP', marketType: 'SWAP', tickSz: 0.1, lotSz: 0.1, minSz: 0.01, ctVal: 0.01,
  })
  assert.equal(parseBacktestInstrumentSpec({ instId: 'ETH-USDT', tickSz: 0.01, lotSz: 0.01, minSz: 0.01 }, 'BTC-USDT'), null)
  assert.equal(parseBacktestInstrumentSpec({ instId: 'BTC-USDT', tickSz: 0, lotSz: 1, minSz: 1 }, 'BTC-USDT'), null)
  assert.deepEqual(defaultBacktestConstraints({
    instId: 'BTC-USDT', marketType: 'SPOT', tickSz: 0.1, lotSz: 0.00000001, minSz: 0.00001, ctVal: 1,
  }), { size: 1, priceTick: 0.1, minSize: 0.00001, lotSize: 0.000001 })
  assert.deepEqual(defaultBacktestConstraints({
    instId: 'BTC-USDT', marketType: 'SPOT', tickSz: 0.1, lotSz: 0.001, minSz: 0.0025, ctVal: 1,
  }), { size: 1, priceTick: 0.1, minSize: 0.003, lotSize: 0.001 })
})

test('pending submission helpers persist the exact key and input signature across reloads', () => {
  const input = buildBacktestInput(validForm, catalog.templates[0], catalog.engine, { fast_window: 12 })
  const record = createPendingBacktestSubmission('backtest-key-1', input, '2025-03-01T00:00:00.000Z')
  const restored = parsePendingBacktestSubmission(JSON.parse(JSON.stringify(record)))
  assert.deepEqual(restored, record)
  assert.equal(restored.inputSignature, backtestInputSignature(input))
  assert.equal(pendingBacktestStorageKey('acct-1'), 'coinscope:research-backtest:pending:v1:acct-1')
  const tampered = { ...record, input: { ...input, capital: input.capital + 1 } }
  assert.equal(parsePendingBacktestSubmission(tampered), null)
  assert.equal(parsePendingBacktestSubmission({ ...record, idempotencyKey: '' }), null)
  const legacyInput = { ...input }
  delete legacyInput.executionMode
  const legacyRecord = createPendingBacktestSubmission('legacy-key', legacyInput, '2025-03-01T00:00:00.000Z')
  assert.equal(parsePendingBacktestSubmission(legacyRecord), null)
  const missingConstraints = { ...input }
  delete missingConstraints.leverage
  const invalidRecord = createPendingBacktestSubmission('invalid-key', missingConstraints, '2025-03-01T00:00:00.000Z')
  assert.equal(parsePendingBacktestSubmission(invalidRecord), null)
  for (const status of [400, 401, 403, 404, 409, 422]) assert.equal(isExplicitBacktestRejection(status), true)
  for (const status of [408, 429, 500, 502, undefined, '400']) assert.equal(isExplicitBacktestRejection(status), false)
})

test('shared research subscription supports the dedicated backtests path without changing the jobs default', async () => {
  const calls = []
  const user = { accountId: 'acct-a', username: 'operator', canTrade: true, readOnly: false }
  const subscription = createResearchJobSubscription({
    jobId: 'job-1',
    jobPath: BACKTEST_API_PATH,
    environment: 'REAL',
    accountId: 'acct-a',
    getSession: () => ({ user }),
    scopeWatcher: () => () => {},
    pollIntervalMillis: 1,
    fetchImpl: async url => {
      calls.push(url)
      if (calls.length === 1) return new Response(null, { status: 404 })
      return new Response(JSON.stringify({ jobId: 'job-1', status: 'SUCCEEDED', result: { ok: true } }), {
        status: 200, headers: { 'content-type': 'application/json' },
      })
    },
    onEvent() {},
  })
  subscription.start()
  await subscription.done
  assert.deepEqual(calls, [
    '/api/quant/research/backtests/job-1/events',
    '/api/quant/research/backtests/job-1',
  ])
})

test('result parser reconciles equity, trades, costs, funding, unfilled orders and frozen contract', () => {
  const result = normalizeBacktestResult({
    strategyVersion: '1.0.0', seed: 42, inputDigest: 'b'.repeat(64),
    startingBudget: 200, budgetReferenceUsdt: 200, matchingRule: BACKTEST_MATCHING_RULE,
    executionMode: 'executable',
    executionValidation: {
      mode: 'executable', capitalConstrained: true, liquidityConstrained: true,
      fundsModel: 'MARGIN_WITH_FROZEN_LIQUIDITY',
      constraints: {
        startingCapital: 200, leverage: 2, maxLeverage: 10, spotBuyingPower: null,
        liquidityPolicy: 'BAR_VOLUME_PARTICIPATION', maxVolumeParticipationRate: 0.01,
        volumeUnit: 'CONTRACT', quantityRule: 'MIN_SIZE_AND_LOT_STEP',
      },
      capitalUsage: {
        initialCapital: 200, endingOccupiedCapital: 60, endingReservedCapital: 10,
        endingAvailableCapital: 130, peakOrderNotional: 10703,
      },
      counts: {
        rejectedOrders: 1, liquidityDeferredOrders: 0, unfilledAtEnd: 1,
      },
      matchingModel: 'NEXT_BAR_OPEN_OHLC_IDEALIZED',
      idealizedMatching: true,
      limitations: ['不模拟盘口深度', '不判定强平'],
    },
    contract: { instId: 'BTC-USDT-SWAP', ctVal: 0.01, minSz: 0.1, lotSz: 0.1, tickSz: 0.1 },
    funding: { enabled: true, totalFee: -0.25, eventCount: 3, chargedCount: 2, events: [{}, {}] },
    statistics: {
      startingBudget: 200, totalReturn: -0.5, endBalance: 199, totalNetPnl: -1,
      totalTradeCount: 1, totalCommission: 0.005, totalSlippage: 0.001, totalFunding: -0.25,
      tradeNetPnl: -1, endingUnrealizedPnl: 0.25, endingPosition: 0.1, maxDdPercent: -1.25,
    },
    data: { start: '2025-01-02T04:00:00Z', end: '2025-01-03T00:00:00Z', bars: 600 },
    equity: [
      { date: '2025-01-02', openingBalance: 200, balance: 199.5, drawdown: -0.5, netPnl: -0.5 },
      { date: '2025-01-03', openingBalance: 199.5, balance: 199, drawdown: -1, netPnl: -0.5 },
    ],
    trades: [{
      tradeId: 't-1', orderId: 'o-1', datetime: '2025-01-02T04:00:00+00:00', direction: 'LONG',
      offset: 'OPEN', price: 100000, volume: 0.1, fee: 0.005, slippageCost: 0.001, fundingFee: 0,
      netPnl: -0.006, cashFlow: -0.006,
    }],
    unfilledOrders: [{
      orderId: 'o-2', kind: 'limit', submittedAt: '2025-01-02T08:00:00+00:00', direction: 'SHORT',
      offset: 'OPEN', requestedVolume: 0.05, normalisedVolume: 0.1, status: 'OPEN_AT_END',
      reasonCode: 'ZERO_VOLUME', reason: 'ZERO_VOLUME', zeroVolumeBars: 2, fillableVolume: 0,
      liquidityCap: 0, requiredFunds: 45, availableFunds: 130, occupiedFunds: 60, reservedFunds: 10,
      liquidityBlockedBars: 2, lastCheckedAt: '2025-01-02T12:00:00+00:00',
    }],
    equityReconciliation: {
      startingEquity: 200, endingEquity: 199, tradeNetPnl: -1, fundingFee: -0.25,
      endingUnrealizedPnl: 0.25, identityError: 0, reportedMinusLedger: 0, maxDailyError: 0,
      balanced: true, identity: 'startingEquity + tradeNetPnl + fundingFee + unrealizedPnl = endingEquity',
    },
    warnings: ['示例告警'],
    engine: { name: 'vn.py CTA', ctaCommit: '7a8768de9784' },
  })
  assert.ok(result)
  assert.equal(result.inputDigest, 'b'.repeat(64))
  assert.equal(result.startingBudget, 200)
  assert.equal(result.budgetReferenceUsdt, 200)
  assert.equal(result.seed, 42)
  assert.equal(result.matchingRule, BACKTEST_MATCHING_RULE)
  assert.equal(result.executionMode, 'executable')
  assert.equal(result.executionValidation.mode, 'executable')
  assert.equal(result.executionValidation.capitalConstrained, true)
  assert.equal(result.executionValidation.liquidityConstrained, true)
  assert.equal(result.executionValidation.constraints.startingCapital, 200)
  assert.equal(result.executionValidation.constraints.leverage, 2)
  assert.equal(result.executionValidation.constraints.maxVolumeParticipationRate, 0.01)
  assert.equal(result.executionValidation.capitalUsage.initialCapital, 200)
  assert.equal(result.executionValidation.capitalUsage.endingOccupiedCapital, 60)
  assert.equal(result.executionValidation.capitalUsage.endingReservedCapital, 10)
  assert.equal(result.executionValidation.capitalUsage.endingAvailableCapital, 130)
  assert.equal(result.executionValidation.capitalUsage.peakOrderNotional, 10703)
  assert.equal(result.executionValidation.counts.rejectedOrders, 1)
  assert.equal(result.executionValidation.counts.liquidityDeferredOrders, 0)
  assert.equal(result.executionValidation.counts.unfilledAtEnd, 1)
  assert.equal(result.executionValidation.idealizedMatching, true)
  assert.deepEqual(result.executionValidation.limitations, ['不模拟盘口深度', '不判定强平'])
  assert.equal(result.dataRange.bars, 600)
  assert.equal(result.contract.ctVal, 0.01)
  assert.equal(result.trades[0].slippage, 0.001)
  assert.equal(result.trades[0].netPnl, -0.006)
  assert.equal(result.equity[1].balance, 199)
  assert.equal(result.unfilled[0].datetime, '2025-01-02T08:00:00+00:00')
  assert.equal(result.unfilled[0].reason, 'ZERO_VOLUME')
  assert.equal(result.unfilled[0].reasonCode, 'ZERO_VOLUME')
  assert.equal(result.unfilled[0].status, 'OPEN_AT_END')
  assert.equal(result.unfilled[0].requestedVolume, 0.05)
  assert.equal(result.unfilled[0].normalisedVolume, 0.1)
  assert.equal(result.unfilled[0].fillableVolume, 0)
  assert.equal(result.unfilled[0].liquidityCap, 0)
  assert.equal(result.unfilled[0].requiredFunds, 45)
  assert.equal(result.unfilled[0].availableFunds, 130)
  assert.equal(result.unfilled[0].occupiedFunds, 60)
  assert.equal(result.unfilled[0].reservedFunds, 10)
  assert.equal(result.unfilled[0].liquidityBlockedBars, 2)
  assert.match(result.unfilled[0].detail, /OPEN_AT_END/)
  assert.match(result.unfilled[0].detail, /零成交量 K 线 2 根/)
  assert.equal(result.funding.enabled, true)
  assert.equal(result.funding.configuredEvents, 3)
  assert.equal(result.funding.chargedEvents, 2)
  assert.equal(result.funding.pnl, -0.25)
  assert.equal(result.metrics.endBalance, 199)
  assert.equal(result.metrics.endingUnrealizedPnl, 0.25)
  assert.equal(result.reconciliation.source, 'backend')
  assert.equal(result.reconciliation.equityNetPnl, -1)
  assert.equal(result.reconciliation.tradeNetPnl, -1)
  assert.equal(result.reconciliation.difference, 0)
  assert.equal(result.reconciliation.identityError, 0)
  assert.equal(result.reconciliation.reportedMinusLedger, 0)
  assert.equal(result.reconciliation.reconciled, true)
  assert.match(result.reconciliation.identity, /endingEquity/)
  assert.deepEqual(result.warnings, ['示例告警'])
})

test('execution validation parser is strict, preserves research replay semantics and fails closed when incomplete', () => {
  const validation = mode => ({
    mode,
    capitalConstrained: mode === 'executable',
    liquidityConstrained: mode === 'executable',
    fundsModel: mode === 'executable' ? 'MARGIN_WITH_FROZEN_LIQUIDITY' : 'UNCONSTRAINED_RESEARCH_EQUITY',
    constraints: {
      startingCapital: 200,
      leverage: mode === 'executable' ? 2 : 1,
      maxLeverage: 10,
      spotBuyingPower: null,
      liquidityPolicy: mode === 'executable' ? 'BAR_VOLUME_PARTICIPATION' : 'UNCONSTRAINED',
      maxVolumeParticipationRate: mode === 'executable' ? 0.01 : 0,
      volumeUnit: mode === 'executable' ? 'CONTRACT' : 'NONE',
      quantityRule: 'MIN_SIZE_AND_LOT_STEP',
    },
    capitalUsage: {
      initialCapital: 200, endingOccupiedCapital: mode === 'executable' ? 60 : 0,
      endingReservedCapital: mode === 'executable' ? 10 : 0,
      endingAvailableCapital: mode === 'executable' ? 130 : 200,
      peakOrderNotional: 10703,
    },
    counts: {
      rejectedOrders: mode === 'executable' ? 1 : 0,
      liquidityDeferredOrders: 0,
      unfilledAtEnd: mode === 'executable' ? 1 : 0,
    },
    matchingModel: 'NEXT_BAR_OPEN_OHLC_IDEALIZED',
    idealizedMatching: true,
    limitations: ['不模拟盘口深度', '不判定强平'],
  })

  const research = normalizeBacktestResult({
    executionMode: 'research', executionValidation: validation('research'), trades: [], equity: [], unfilledOrders: [],
  })
  assert.equal(research.executionMode, 'research')
  assert.equal(research.executionValidation.mode, 'research')
  assert.equal(research.executionValidation.capitalConstrained, false)
  assert.equal(research.executionValidation.constraints.maxVolumeParticipationRate, 0)

  const missing = normalizeBacktestResult({ executionMode: 'executable' })
  assert.equal(missing.executionMode, 'executable')
  assert.equal(missing.executionValidation, null)

  const malformed = validation('executable')
  delete malformed.constraints.quantityRule
  assert.equal(normalizeBacktestResult({
    executionMode: 'executable', executionValidation: malformed,
  }).executionValidation, null)

  assert.equal(normalizeBacktestResult({
    executionMode: 'research', executionValidation: validation('executable'),
  }).executionValidation, null)
  assert.equal(normalizeBacktestResult({
    executionMode: 'executable', executionValidation: {
      ...validation('executable'), idealizedMatching: 'yes',
    },
  }).executionValidation, null)
  assert.equal(normalizeBacktestResult({
    executionMode: 'research', executionValidation: {
      ...validation('research'), capitalConstrained: true,
    },
  }).executionValidation, null)
  assert.equal(normalizeBacktestResult({
    executionMode: 'executable', executionValidation: {
      ...validation('executable'), constraints: {
        ...validation('executable').constraints, maxVolumeParticipationRate: 0,
      },
    },
  }).executionValidation, null)
  assert.equal(normalizeBacktestResult({
    executionMode: 'executable', executionValidation: {
      ...validation('executable'), capitalUsage: {
        ...validation('executable').capitalUsage, initialCapital: 199,
      },
    },
  }).executionValidation, null)
})

test('unfilled audit records retain funding, liquidity, quantity and status details', () => {
  const result = normalizeBacktestResult({
    executionMode: 'executable',
    executionValidation: {
      mode: 'executable', capitalConstrained: true, liquidityConstrained: true,
      fundsModel: 'MARGIN_WITH_FROZEN_LIQUIDITY',
      constraints: {
        startingCapital: 200, leverage: 2, maxLeverage: 10, spotBuyingPower: null,
        liquidityPolicy: 'BAR_VOLUME_PARTICIPATION', maxVolumeParticipationRate: 0.01,
        volumeUnit: 'CONTRACT', quantityRule: 'MIN_SIZE_AND_LOT_STEP',
      },
      capitalUsage: {
        initialCapital: 200, endingOccupiedCapital: 60, endingReservedCapital: 10,
        endingAvailableCapital: 130, peakOrderNotional: 10703,
      },
      counts: { rejectedOrders: 1, liquidityDeferredOrders: 1, unfilledAtEnd: 2 },
      matchingModel: 'NEXT_BAR_OPEN_OHLC_IDEALIZED',
      idealizedMatching: true,
      limitations: ['不模拟盘口深度'],
    },
    unfilledOrders: [
      {
        datetime: '2025-01-02T00:00:00Z', status: 'REJECTED', reasonCode: 'INSUFFICIENT_AVAILABLE_FUNDS',
        requestedVolume: 10, normalisedVolume: 10, fillableVolume: 0, liquidityCap: 0.5,
        requiredFunds: 190, availableFunds: 130, occupiedFunds: 60, reservedFunds: 10,
        liquidityBlockedBars: 3, zeroVolumeBars: 2,
      },
      {
        datetime: '2025-01-02T04:00:00Z', status: 'OPEN_AT_END', reasonCode: 'LIQUIDITY_LIMIT',
        requestedVolume: 3, normalisedVolume: 3, fillableVolume: 0.5, liquidityCap: 0.5,
        liquidityBlockedBars: 4,
      },
      {
        datetime: '2025-01-02T08:00:00Z', status: 'OPEN_AT_END', reasonCode: 'ZERO_VOLUME',
        zeroVolumeBars: 2,
      },
    ],
  })
  const [capital, liquidity, zero] = result.unfilled
  assert.equal(capital.status, 'REJECTED')
  assert.equal(capital.reasonCode, 'INSUFFICIENT_AVAILABLE_FUNDS')
  assert.equal(capital.requestedVolume, 10)
  assert.equal(capital.normalisedVolume, 10)
  assert.equal(capital.fillableVolume, 0)
  assert.equal(capital.liquidityCap, 0.5)
  assert.equal(capital.requiredFunds, 190)
  assert.equal(capital.availableFunds, 130)
  assert.equal(capital.occupiedFunds, 60)
  assert.equal(capital.reservedFunds, 10)
  assert.equal(capital.liquidityBlockedBars, 3)
  assert.equal(backtestUnfilledReasonText(capital), '资金不足')
  assert.equal(backtestUnfilledReasonText(liquidity), '流动性受限')
  assert.equal(backtestUnfilledReasonText(zero), '零成交量 K 线，不成交')
})

test('result parser derives a reconciliation from equity when the backend omits it', () => {
  const result = normalizeBacktestResult({
    settings: { capital: 100 }, strategyVersion: '1.0.0', inputDigest: 'c'.repeat(64),
    equity: [
      { date: '2025-01-01', balance: 101, netPnl: 1 },
      { date: '2025-01-02', balance: 102, netPnl: 1 },
    ],
    trades: [{ tradeId: 't1', netPnl: 2 }],
  })
  assert.equal(result.reconciliation.source, 'derived')
  assert.equal(result.reconciliation.startingEquity, 100)
  assert.equal(result.reconciliation.endingEquity, 102)
  assert.equal(result.reconciliation.equityNetPnl, 2)
  assert.equal(result.reconciliation.tradeNetPnl, 2)
  assert.equal(result.reconciliation.difference, 0)
  assert.equal(result.reconciliation.reconciled, true)
  assert.equal(normalizeBacktestResult('not-an-object'), null)
})

test('CSV export includes task binding, escapes commas or quotes, and server export URL encodes ids', () => {
  const result = normalizeBacktestResult({
    inputDigest: 'd'.repeat(64), strategyVersion: '1.0.0',
    trades: [{
      tradeId: 'trade,"1"', datetime: '2025-01-01T00:00:00Z', direction: 'LONG', offset: 'OPEN',
      price: 100, volume: 1, fee: 0.1, slippageCost: 0.01, fundingFee: -0.02, netPnl: 0.5, cashFlow: 0.5,
    }],
  })
  const csv = tradesCsv(result, { jobId: 'job-23', inputDigest: 'e'.repeat(64), strategyVersion: '1.0.1' })
  const [header, row] = csv.split('\r\n')
  assert.match(header, /^jobId,inputDigest,strategyVersion,tradeId/)
  assert.match(row, /^job-23,e{64},1\.0\.1,"trade,""1"""/)
  assert.match(row, /-0\.02/)
  assert.equal(exportUrl('job/23 x', 'csv'), '/api/quant/research/backtests/job%2F23%20x/export?format=csv')
})

test('backtest panel wires the full task form, operator guard, live tracking, export and task-type switch', () => {
  const source = readFileSync(new URL('../src/components/ResearchBacktestPanel.vue', import.meta.url), 'utf8')
  const { descriptor, errors } = parse(source, { filename: 'ResearchBacktestPanel.vue' })
  assert.deepEqual(errors, [])
  const compiled = compileScript(descriptor, { id: 'research-backtest-test', inlineTemplate: true })
  assert.ok(compiled.content.length > 0)
  const script = descriptor.scriptSetup.content
  const template = descriptor.template.content
  for (const field of ['form.templateId', 'form.strategyVersion', 'form.instId', 'form.bar', 'form.bars',
    'form.capital', 'form.executionMode', 'form.leverage', 'form.maxVolumeParticipationRate',
    'form.ratePercent', 'form.slippage', 'form.size', 'form.priceTick',
    'form.minSize', 'form.lotSize', 'form.seed', 'form.startAt', 'form.endAt', 'form.includeFunding']) {
    assert.ok(template.includes(field), `missing form binding ${field}`)
  }
  for (const label of ['策略版本', '版本', '执行口径', '资金规模可执行验证', '无资金约束研究回放',
    '杠杆倍数', '单 K 线最大成交量参与率', '研究起始预算', '可执行本金', '区间开始', '单边手续费',
    '最小下单量', '下单步长', '随机种子', '交易成本与历史资金费', '资金模型', '冻结本金',
    '杠杆 / 现货购买力', '初始资金 / 期末占用 / 期末预留 / 期末可用', '峰值单笔名义额',
    '拒绝 / 流动性顺延 / 期末未成交', '执行验证边界', '数量规格口径',
    '成交明细', '净值', '未成交原因', '申请数量', '规格化数量', '可成交数量', '流动性上限',
    '所需资金', '可用资金', '已占用资金', '预留资金', '流动性受限 K 线',
    '导出 JSON', '导出 CSV', '停用该任务类型']) {
    assert.ok(template.includes(label), `missing UI label ${label}`)
  }
  for (const boundary of [
    '无资金约束研究回放', '名义成交可超过本金', '不得据此判断可执行性',
    '执行口径未知，不能视为资金可执行验证',
    '下一根 K 线开盘 OHLC，无盘口深度/部分成交/盘中路径/强平',
  ]) {
    assert.ok(template.includes(boundary), `missing execution boundary ${boundary}`)
  }
  assert.match(script, /executionMode: 'executable'/)
  assert.match(script, /leverage: 1/)
  assert.match(script, /maxVolumeParticipationRate: 0\.01/)
  assert.match(script, /executionMode: view\.executionMode/)
  assert.match(script, /executionValidation: view\.executionValidation/)
  assert.match(script, /const operator = computed\(\(\) => authSession\.value\.user\?\.canTrade === true && !authSession\.value\.user\?\.readOnly\)/)
  assert.match(script, /api\.post\(BACKTEST_API_PATH, \{[\s\S]*?taskType: BACKTEST_TASK_TYPE, idempotencyKey: key, input/)
  assert.match(script, /api\.get\(BACKTEST_API_PATH, \{[\s\S]*?params: \{ taskType: BACKTEST_TASK_TYPE, limit: 50 \}/)
  assert.match(script, /createResearchJobSubscription\(/)
  assert.match(script, /jobPath: BACKTEST_API_PATH/)
  assert.match(script, /api\.post\(`\$\{BACKTEST_API_PATH\}\/\$\{encodeURIComponent\(jobId\)\}\/cancel`/)
  assert.match(script, /api\.post\(`\$\{BACKTEST_API_PATH\}\/types\/\$\{BACKTEST_TASK_TYPE\}\/\$\{enabled \? 'enable' : 'disable'\}`/)
  assert.match(script, /api\.get\(`\$\{BACKTEST_API_PATH\}\/instruments\/\$\{encodeURIComponent\(instId\)\}`/)
  assert.match(script, /api\.get\(`\$\{BACKTEST_API_PATH\}\/types`\)/)
  assert.match(script, /api\.get\(`\$\{BACKTEST_API_PATH\}\/\$\{encodeURIComponent\(normalized\)\}`/)
  assert.match(script, /route\?\.query\?\.backtestJob/)
  assert.match(script, /barsForUtcRange\(form\.startAt, form\.endAt, form\.bar\)/)
  assert.match(script, /sessionStorage\.setItem\(key, JSON\.stringify\(record\)\)/)
  assert.match(script, /createPendingBacktestSubmission\(key, input, new Date\(\)\.toISOString\(\)\)/)
  assert.match(script, /explicitBusinessRejection\(error\)/)
  assert.match(script, /item\.idempotencyKey === pendingSubmission\.value\.idempotencyKey/)
  assert.match(script, /async function recoverPending\(/)
  assert.match(script, /async function retryPending\(/)
  assert.match(template, /data-testid="backtest-pending"/)
  assert.match(template, /按幂等键查询/)
  assert.match(template, /复用同一键重试提交/)
  assert.match(template, /:disabled="barsLocked"/)
  assert.match(template, /含预热/)
  assert.match(script, /normalizeBacktestResult\(/)
  assert.match(template, /v-for="trade in result\.trades"/)
  assert.match(template, /data-testid="backtest-research-form-warning"/)
  assert.match(template, /data-testid="backtest-executable-result-boundary"/)
  assert.match(template, /data-testid="backtest-execution-unknown"/)
  assert.match(template, /data-testid="backtest-matching-result-boundary"/)
  assert.match(template, /data-testid="backtest-unfilled-audit"/)
  assert.doesNotMatch(source, /\/quant\/research\/jobs|\/quant\/live\/instruments/)
})

test('research page is the unified multi-direction decision surface', () => {
  const source = readFileSync(new URL('../src/views/QuantResearchView.vue', import.meta.url), 'utf8')
  assert.match(source, /DecisionIndicator/)
  assert.match(source, /所有研究能力已融合到多空决策/)
  assert.doesNotMatch(source, /ResearchBacktestPanel|active==='history'/)
})
