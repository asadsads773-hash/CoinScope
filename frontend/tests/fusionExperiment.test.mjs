import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import {
  FusionSchemaError,
  FUSION_CURRENT_ALGORITHM_VERSION,
  FUSION_LEGACY_ALGORITHM_VERSION,
  formatReturn,
  groupLabel,
  newIdempotencyKey,
  normalizeFusionDetail,
  normalizeFusionList,
  normalizeFusionReport,
  taskIdParam,
  withTaskQuery,
} from '../src/utils/fusionExperiment.js'

const tasks = [
  {
    taskId: '11111111-1111-4111-8111-111111111111',
    taskType: 'FUSION_EXPERIMENT',
    status: 'QUEUED',
    progress: 0,
    message: '等待研究 Worker',
    requestDigest: 'a'.repeat(64),
    inputDigest: 'b'.repeat(64),
    strategyVersion: 'multi-factor-fusion-v2',
    algorithmVersion: 'multi-factor-fusion-v2',
    createdAt: '2026-12-18T10:00:00Z',
    startedAt: null,
    finishedAt: null,
    updatedAt: '2026-12-18T10:00:00Z',
    failureCode: null,
    failureReason: null,
    request: { instIds: ['BTC-USDT-SWAP', 'ETH-USDT-SWAP'], bar: '4H', bars: 300, horizon: 6 },
  },
]
const settings = {
  configuredEnabled: true,
  operatorEnabled: true,
  enabled: true,
  updatedBy: 'admin',
  updatedAt: '2026-12-18T09:00:00Z',
}
const conditions = {
  costBpsPerSide: 10,
  openCostBps: 10,
  closeCostBps: 10,
  costBasis: 'OPEN_AND_CLOSE_NOTIONAL',
  costSource: 'FIXED_RESEARCH_ASSUMPTION',
  costScope: 'ALL_STRATEGY_BENCHMARK_SINGLE_FACTOR_AND_LEAVE_ONE_OUT_GROUPS',
  fundingIncluded: false,
  grossExposure: 1,
  longExposure: 0.5,
  shortExposure: 0.5,
  maxInstrumentWeight: 0.5,
  trainingRatioPpm: 700000,
  correlationThreshold: 0.9,
  minimumCorrelationObservations: 8,
  minimumTrainingIcSamples: 3,
  signalTiming: 'BAR_CLOSE',
  entryTiming: 'NEXT_BAR_OPEN',
  exitTiming: 'OPEN_AFTER_HORIZON',
  missingPolicy: 'DROP_WITHOUT_INTERPOLATION',
  tiePolicy: 'INSTRUMENT_ID_LEXICOGRAPHIC',
}
const comparability = {
  instrumentIds: ['BTC-USDT-SWAP', 'ETH-USDT-SWAP'],
  bar: '4H',
  bars: 300,
  horizon: 6,
  ...conditions,
}
function period(index, delta = 0.001) {
  return {
    sampleIndex: 216 + index,
    signalAt: 1_700_000_000_000 + index * 1000,
    entryAt: 1_700_000_000_000 + index * 1000,
    exitAt: 1_700_000_000_000 + index * 1000 + 86_400_000,
    weights: { 'BTC-USDT-SWAP': 0.5, 'ETH-USDT-SWAP': -0.5 },
    returns: { 'BTC-USDT-SWAP': 0.01, 'ETH-USDT-SWAP': -0.002 },
    directions: { 'BTC-USDT-SWAP': 'LONG', 'ETH-USDT-SWAP': 'SHORT' },
    scores: { 'BTC-USDT-SWAP': 0.5, 'ETH-USDT-SWAP': -0.5 },
    longExposure: 0.5,
    shortExposure: 0.5,
    grossExposure: 1,
    signedExposure: 0,
    marketReturn: 0.004,
    grossPnl: 0.006,
    cost: 0.002,
    net: 0.004,
    benchmarkGrossPnl: 0,
    benchmarkCost: 0.002,
    benchmarkNet: -0.002,
    deltaVsBaseline: 0.006,
    benchmarkExposure: { longExposure: 0.5, shortExposure: 0.5, grossExposure: 1, signedExposure: 0 },
    missingFactors: index === 0 ? ['volatility'] : [],
  }
}
function group(id, kind, factorIds, removedFactorId = null, net = 0.004) {
  return {
    id,
    kind,
    factorIds,
    removedFactorId,
    weights: Object.fromEntries(factorIds.map(id => [id, 1 / factorIds.length])),
    orientation: Object.fromEntries(factorIds.map(id => [id, 1])),
    weightMethod: 'TRAIN_RANK_IC_CLUSTER_STRENGTH_V1',
    clusters: [],
    summary: {
      net,
      grossPnl: 0.006,
      cost: 0.002,
      benchmarkNet: -0.002,
      deltaVsBaseline: 0.006,
      periods: 1,
      tradeLegs: 2,
      positivePeriods: 1,
      maxDrawdown: 0,
      skippedPeriods: 0,
    },
    benchmarkMethod: 'SAME_SIGNED_AND_GROSS_EQUAL_MARKET_BASKET_V1',
    periods: [period(0)],
    skipped: [],
    comparability,
  }
}
function report() {
  const factors = [
    {
      id: 'momentum', version: 1, formula: 'm', lookback: 20, trainIc: 0.5, trainIcSamples: 32,
      orientation: 1, weight: 0.5, clusterId: 'cluster-1', missingTraining: 0, missingEvaluation: 1,
      leaveOneOutDelta: 0.004, negativeIncrement: false, noIncrement: false,
      groupStrategyDelta: 0.004, coverageAndSkipDelta: 0, matchedSamples: 13,
      recomputedSamples: 13, comparable: true,
      leaveOneOutMethod: 'SAME_SAMPLE_INDEX_EQUAL_EXPOSURE_NET_DIFFERENCE_V2',
      leaveOneOutGroup: 'without:momentum',
    },
    {
      id: 'deviation', version: 1, formula: 'd', lookback: 20, trainIc: -0.2, trainIcSamples: 32,
      orientation: -1, weight: 0.5, clusterId: 'cluster-2', missingTraining: 1, missingEvaluation: 2,
      leaveOneOutDelta: -0.001, negativeIncrement: true, noIncrement: false,
      groupStrategyDelta: -0.001, coverageAndSkipDelta: 0, matchedSamples: 13,
      recomputedSamples: 13, comparable: true,
      leaveOneOutMethod: 'SAME_SAMPLE_INDEX_EQUAL_EXPOSURE_NET_DIFFERENCE_V2',
      leaveOneOutGroup: 'without:deviation',
    },
  ]
  return {
    experimentType: 'MULTI_FACTOR_FUSION_V1',
    algorithmVersion: FUSION_CURRENT_ALGORITHM_VERSION,
    inputSha256: 'c'.repeat(64),
    normalizedInputSha256: 'd'.repeat(64),
    experimentSha256: 'e'.repeat(64),
    registryDigest: 'f'.repeat(64),
    factorScan: { module: 'factor_scan.py', methodVersion: 1, inputSha256: '1'.repeat(64) },
    registry: { factors: factors.map(({ id, version, formula, lookback }) => ({ id, version, formula, lookback })) },
    conditions,
    costModel: {
      version: FUSION_CURRENT_ALGORITHM_VERSION,
      source: 'FIXED_RESEARCH_ASSUMPTION',
      basis: 'OPEN_AND_CLOSE_NOTIONAL',
      openBps: 10,
      closeBps: 10,
      fundingIncluded: false,
      scope: 'ALL_STRATEGY_BENCHMARK_SINGLE_FACTOR_AND_LEAVE_ONE_OUT_GROUPS',
    },
    training: { samples: 32, fromAt: 1, toAt: 2 },
    evaluation: { samples: 13, fromAt: 3, toAt: 4 },
    factors,
    correlations: {
      factorIds: ['momentum', 'deviation'],
      matrix: [[1, 0.1], [0.1, 1]],
      observations: [[128, 128], [128, 128]],
      threshold: 0.9,
    },
    clusters: [],
    contribution: {
      momentum: { factorId: 'momentum', delta: 0.004, subsetContribution: 0.004,
        coverageAndSkipDelta: 0, matchedSamples: 13, recomputedSamples: 13,
        comparable: true,
        method: 'SAME_SAMPLE_INDEX_EQUAL_EXPOSURE_NET_DIFFERENCE_V2',
        negativeIncrement: false, noIncrement: false },
      deviation: { factorId: 'deviation', delta: -0.001, subsetContribution: -0.001,
        coverageAndSkipDelta: 0, matchedSamples: 13, recomputedSamples: 13,
        comparable: true,
        method: 'SAME_SAMPLE_INDEX_EQUAL_EXPOSURE_NET_DIFFERENCE_V2',
        negativeIncrement: true, noIncrement: false },
    },
    groups: [
      group('single:momentum', 'SINGLE_FACTOR', ['momentum'], null, 0.004),
      group('single:deviation', 'SINGLE_FACTOR', ['deviation'], null, 0.001),
      group('fusion', 'FUSION', ['momentum', 'deviation'], null, 0.004),
      group('without:momentum', 'LEAVE_ONE_OUT', ['deviation'], 'momentum', 0),
      group('without:deviation', 'LEAVE_ONE_OUT', ['momentum'], 'deviation', 0.005),
    ],
  }
}

test('fusion report normalization keeps repeat, negative and benchmark evidence', () => {
  const normalized = normalizeFusionReport(report())
  assert.equal(normalized.factors[1].negativeIncrement, true)
  assert.equal(normalized.factors[1].noIncrement, false)
  assert.equal(normalized.groups.length, 5)
  assert.equal(normalized.groups[2].summary.benchmarkNet, -0.002)
  assert.deepEqual(normalized.groups[2].periods[0].benchmarkExposure, {
    longExposure: 0.5, shortExposure: 0.5, grossExposure: 1, signedExposure: 0,
  })
  assert.equal(normalized.groups[2].periods[0].missingFactors[0], 'volatility')
  assert.equal(groupLabel(normalized.groups[3]), '移除 · 价格动量')
})

test('fusion report rejects missing groups, wrong versions and non-finite values', () => {
  const missing = report()
  missing.groups = missing.groups.filter(item => item.id !== 'without:deviation')
  assert.throws(() => normalizeFusionReport(missing), FusionSchemaError)
  const wrong = report()
  wrong.algorithmVersion = 'unknown'
  assert.throws(() => normalizeFusionReport(wrong), FusionSchemaError)
  const invalid = report()
  invalid.groups[2].summary.net = null
  assert.throws(() => normalizeFusionReport(invalid), FusionSchemaError)
  const incomplete = report()
  delete incomplete.costModel
  assert.throws(() => normalizeFusionReport(incomplete), FusionSchemaError)
  const legacy = report()
  legacy.algorithmVersion = FUSION_LEGACY_ALGORITHM_VERSION
  legacy.conditions = { ...legacy.conditions, costBasis: 'EXIT_NOTIONAL_ONLY' }
  legacy.legacyLimitations = ['STRATEGY_CHARGES_EXIT_NOTIONAL_ONLY']
  delete legacy.costModel
  const normalizedLegacy = normalizeFusionReport(legacy)
  assert.equal(normalizedLegacy.algorithmVersion, FUSION_LEGACY_ALGORITHM_VERSION)
  assert.deepEqual(normalizedLegacy.legacyLimitations, ['STRATEGY_CHARGES_EXIT_NOTIONAL_ONLY'])
})

test('fusion page exposes both cost basis and two attribution measures', () => {
  const component = readFileSync(new URL('../src/components/FusionExperiment.vue', import.meta.url), 'utf8')
  assert.match(component, /FUSION_CURRENT_ALGORITHM_VERSION/)
  assert.match(component, /整组策略差额/)
  assert.match(component, /跳过 \/ 覆盖差额/)
  assert.match(component, /无可比子集/)
  assert.match(component, /固定研究假设/)
  assert.doesNotMatch(component, /未含资金费（输入未提供资金费）/)
})

test('persisted task, settings and reopen query survive reload normalization', () => {
  const list = normalizeFusionList({ tasks, settings })
  assert.equal(list.settings.enabled, true)
  assert.equal(list.tasks[0].taskId, tasks[0].taskId)
  const detail = normalizeFusionDetail({
    ...tasks[0],
    status: 'SUCCEEDED',
    progress: 100,
    result: report(),
    events: [
      { sequence: 2, kind: 'completed', at: '2026-12-18T10:01:00Z', payload: { message: '完成' } },
      { sequence: 1, kind: 'queued', at: '2026-12-18T10:00:00Z', payload: { message: '排队' } },
    ],
  })
  assert.equal(detail.result.groups.length, 5)
  assert.equal(detail.result.algorithmVersion, FUSION_CURRENT_ALGORITHM_VERSION)
  assert.deepEqual(detail.events.map(item => item.sequence), [1, 2])
  assert.equal(taskIdParam(tasks[0].taskId), tasks[0].taskId)
  assert.equal(taskIdParam('../bad'), '')
  assert.deepEqual(withTaskQuery({ tab: 'fusion', x: 1 }, tasks[0].taskId), {
    tab: 'fusion', x: 1, fusionTask: tasks[0].taskId,
  })
  assert.deepEqual(withTaskQuery({ tab: 'fusion', fusionTask: tasks[0].taskId }, 'bad'), { tab: 'fusion' })
  assert.throws(() => normalizeFusionDetail({
    ...tasks[0], status: 'SUCCEEDED', progress: 100, result: report(), events: [],
    algorithmVersion: 'multi-factor-fusion-v1',
  }), FusionSchemaError)
})

test('idempotency keys are printable and output formatting stays explicit', () => {
  const key = newIdempotencyKey({ randomUUID: () => '11111111-1111-4111-8111-111111111111' })
  assert.equal(key, '11111111-1111-4111-8111-111111111111')
  assert.match(key, /^[0-9a-f-]{36}$/)
  assert.equal(formatReturn(-0.001), '-0.1000%')
  assert.equal(formatReturn(Number.NaN), '—')
})

test('new fusion page is wired while the old report stays accessible', () => {
  const view = readFileSync(new URL('../src/views/QuantResearchView.vue', import.meta.url), 'utf8')
  const component = readFileSync(new URL('../src/components/FusionExperiment.vue', import.meta.url), 'utf8')
  assert.match(view, /DecisionIndicator/)
  assert.match(view, /所有研究能力已融合到多空决策/)
  assert.match(component, /Idempotency-Key/)
  assert.match(component, /按原任务键重试/)
  assert.match(component, /同向同敞口基准/)
})
