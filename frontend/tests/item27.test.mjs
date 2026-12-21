import assert from 'node:assert/strict'
import test from 'node:test'
import {
  STRATEGY_COMPETITION_TASK_TYPE,
  buildCompetitionInput,
  parseCompetitionJob,
  parseCompetitionJobs,
  parseCompetitionResult,
  parseCompetitionTypes,
} from '../src/utils/strategyCompetition.ts'

const digest = 'a'.repeat(64)
const metrics = (net, stress, drawdown = 1, trades = 20, days = 60) => ({
  netUsdt: net,
  stressNetUsdt: stress,
  stressNetFromPathUsdt: stress,
  baseMaxDrawdownPercent: drawdown,
  maxDrawdownPercent: drawdown,
  fundingUsdt: 0,
  baseCostUsdt: 1,
  stressCostUsdt: 2,
  closedTradeCount: trades,
  tradingDays: days,
  segments: 3,
  segmentClosedTrades: [7, 7, 6],
})

function candidate(id, status, rank, net, stress, extra = {}) {
  return {
    candidateId: id,
    templateId: extra.templateId ?? id,
    name: id,
    candidateVersion: `cand-${id}`,
    strategyVersion: `cand-${id}`,
    registered: true,
    status,
    rank,
    tied: false,
    tiedWith: [],
    metrics: metrics(net, stress),
    benchmarkDelta: status === 'BENCHMARK' ? null : {
      netUsdt: net - 5,
      stressNetUsdt: stress - 4,
      maxDrawdownPercentagePoints: 0,
    },
    eliminationReasons: [],
    dataComplete: true,
    eligible: status === 'QUALIFIED' || status === 'REPLAY_RANKED',
    ...extra,
  }
}

function competitionResult(overrides = {}) {
  return {
    schemaVersion: 1,
    taskType: STRATEGY_COMPETITION_TASK_TYPE,
    algorithmVersion: 'v12-strategy-competition-2',
    taskId: 'job-1',
    executionMode: 'research',
    promotion: false,
    strategyStarted: false,
    ordersSubmitted: 0,
    paperFillsConfirmedByExchange: false,
    engine: { name: 'local-double' },
    instId: 'BTC-USDT-SWAP',
    bar: '4H',
    inputDigest: digest,
    engineInputDigest: digest,
    referenceDigest: digest,
    references: [],
    capital: { amountUsdt: 10000, scope: 'PER_CANDIDATE_INDEPENDENT', merged: false, aggregateCapitalUsdt: null },
    cost: { rate: 0.0005, slippageBps: 2, baseBps: 7, stressMultiplier: 2, stressBps: 14, fundingIncluded: true },
    risk: { minClosedTrades: 10, minTradingDays: 30, maxDrawdownPercent: 10 },
    selection: {
      window: 'ORDINARY_REPLAY_COMPARISON',
      from: '2026-01-01T00:00:00+00:00',
      to: '2026-03-01T00:00:00+00:00',
      holdoutUsedForComparison: false,
      holdoutConsumed: false,
      holdoutWindow: { from: '2026-03-01T00:00:00+00:00', to: '2026-04-01T00:00:00+00:00' },
      method: 'ordinary-replay-comparison',
      independentValidationChampion: false,
    },
    registration: null,
    registrationStatus: 'ABSENT',
    ordinaryReplayOnly: true,
    budget: {
      scope: 'PER_CANDIDATE_INDEPENDENT', amountUsdt: 10000, smallCapital: false,
      deployedCapitalUsdt: 0, ordersSubmitted: 0, limited: true, reason: '研究回放',
    },
    dataIntegrity: {
      status: 'COMPLETE',
      instId: 'BTC-USDT-SWAP',
      bar: '4H',
      bars: 600,
      warmupBars: 200,
      start: '2026-01-01T00:00:00+00:00',
      end: '2026-03-01T00:00:00+00:00',
      fundingEvents: 12,
      candidateCount: 2,
      computedCount: 2,
      segmentsPerCandidate: 3,
    },
    baselineId: 'double-ma',
    candidates: [
      candidate('double-ma', 'BENCHMARK', null, 5, 4),
      candidate('ema-cross', 'REPLAY_RANKED', 1, 20, 10),
    ],
    ranking: ['ema-cross'],
    champion: null,
    allEliminated: false,
    noQualifiedStrategy: true,
    candidateRecord: null,
    warnings: ['本次仅作普通回放比较。'],
    outputDigest: digest,
    ...overrides,
  }
}

function registeredResult(overrides = {}) {
  const base = competitionResult()
  return competitionResult({
    selection: {
      ...base.selection,
      window: 'REGISTERED_VALIDATION',
      method: 'verified-registration-validation-ranking',
      independentValidationChampion: true,
    },
    registrationStatus: 'VERIFIED',
    ordinaryReplayOnly: false,
    registration: {
      validationWindow: { from: '2026-01-01T00:00:00+00:00', to: '2026-03-01T00:00:00+00:00' },
      holdoutWindow: { from: '2026-03-01T00:00:00+00:00', to: '2026-04-01T00:00:00+00:00' },
      candidates: [
        { candidateId: 'double-ma', templateId: 'double-ma', parameters: {}, strategyVersion: 'v-double' },
        { candidateId: 'ema-cross', templateId: 'ema-cross', parameters: {}, strategyVersion: 'oos-v1' },
      ],
      evidence: [{
        taskType: 'OUT_OF_SAMPLE', taskId: 'oos-1', versionNumber: 1,
        candidateId: 'ema-cross', strategyVersion: 'oos-v1',
        window: { from: '2026-01-01T00:00:00+00:00', to: '2026-03-01T00:00:00+00:00' },
        inputDigest: digest, resultDigest: digest, verified: true,
      }],
      registrationVerified: true,
    },
    candidates: [
      candidate('double-ma', 'BENCHMARK', null, 5, 4, { strategyVersion: 'v-double' }),
      candidate('ema-cross', 'QUALIFIED', 1, 20, 10, { strategyVersion: 'oos-v1' }),
    ],
    champion: 'ema-cross',
    noQualifiedStrategy: false,
    candidateRecord: {
      state: 'CANDIDATE_ONLY',
      candidateId: 'ema-cross',
      promotion: false,
      executionStarted: false,
      requiresIndependentObservation: true,
    },
    ...overrides,
  })
}

function job(result, overrides = {}) {
  return {
    jobId: 'job-1',
    taskType: STRATEGY_COMPETITION_TASK_TYPE,
    status: 'SUCCEEDED',
    statusLabel: '已完成',
    message: '策略竞争完成，仅形成候选记录。',
    inputDigest: digest,
    requestDigest: digest,
    submissionDigest: digest,
    strategyTemplateId: 'double-ma',
    strategyVersion: 'competition-1234567890abcdef',
    algorithmVersion: 'v12-strategy-competition-2',
    startingBudget: 10000,
    attempt: 1,
    cancelRequested: false,
    terminal: true,
    createdAt: '2026-12-18T12:00:00Z',
    updatedAt: '2026-12-18T12:00:01Z',
    finishedAt: '2026-12-18T12:00:01Z',
    result,
    ...overrides,
  }
}

test('ordinary replay parses without champion or candidate record', () => {
  const parsed = parseCompetitionResult(competitionResult())
  assert.equal(parsed.champion, null)
  assert.equal(parsed.allEliminated, false)
  assert.equal(parsed.selectionWindow, 'ORDINARY_REPLAY_COMPARISON')
  assert.equal(parsed.holdoutUsedForComparison, false)
  assert.equal(parsed.registrationStatus, 'ABSENT')
  assert.equal(parsed.ordinaryReplayOnly, true)
  assert.equal(parsed.noQualifiedStrategy, true)
  assert.equal(parsed.candidateOnly, false)
  assert.equal(parsed.candidates[1].status, 'REPLAY_RANKED')
  assert.equal(parsed.budgetLimited, true)
})

test('verified registration can produce candidate-only research record', () => {
  const parsed = parseCompetitionResult(registeredResult())
  assert.equal(parsed.champion, 'ema-cross')
  assert.equal(parsed.selectionWindow, 'REGISTERED_VALIDATION')
  assert.equal(parsed.independentValidationChampion, true)
  assert.equal(parsed.registrationStatus, 'VERIFIED')
  assert.equal(parsed.candidateOnly, true)
  assert.equal(parsed.noQualifiedStrategy, false)
})

test('all eliminated retains reasons and no champion', () => {
  const failed = candidate('ema-cross', 'ELIMINATED', 1, 20, -1, {
    eliminationReasons: [{ code: 'COST_STRESS_FAILED', message: '双倍成本后不盈利。' }],
  })
  const parsed = parseCompetitionResult(competitionResult({
    candidates: [candidate('double-ma', 'BENCHMARK', null, 5, 4), failed],
    champion: null, allEliminated: true, noQualifiedStrategy: true, candidateRecord: null,
  }))
  assert.equal(parsed.allEliminated, true)
  assert.equal(parsed.champion, null)
  assert.equal(parsed.noQualifiedStrategy, true)
  assert.equal(parsed.candidates[1].eliminationReasons[0].code, 'COST_STRESS_FAILED')
})

test('ties keep shared rank and deterministic display candidate ids', () => {
  const tied = [
    candidate('double-ma', 'BENCHMARK', null, 5, 4),
    candidate('alpha', 'REPLAY_RANKED', 1, 20, 10, { tied: true, tiedWith: ['beta'] }),
    candidate('beta', 'REPLAY_RANKED', 1, 20, 10, { tied: true, tiedWith: ['alpha'] }),
  ]
  const parsed = parseCompetitionResult(competitionResult({
    candidates: tied, ranking: ['alpha', 'beta'], champion: null,
    noQualifiedStrategy: true, candidateRecord: null,
  }))
  assert.equal(parsed.candidates[1].rank, 1)
  assert.equal(parsed.candidates[2].rank, 1)
  assert.equal(parsed.candidates[1].tied, true)
  assert.deepEqual(parsed.ranking, ['alpha', 'beta'])
})

test('ordinary replay rejects qualified strategy and registered mode requires evidence', () => {
  assert.throws(() => parseCompetitionResult(competitionResult({
    candidates: [candidate('double-ma', 'BENCHMARK', null, 5, 4), candidate('ema-cross', 'QUALIFIED', 1, 20, 10)],
    noQualifiedStrategy: false,
  })), /普通回放/)
  const missingEvidence = registeredResult()
  missingEvidence.registration.evidence = []
  assert.throws(() => parseCompetitionResult(missingEvidence), /证据/)
  const wrongVersion = registeredResult()
  wrongVersion.registration.evidence[0].strategyVersion = 'wrong-version'
  assert.throws(() => parseCompetitionResult(wrongVersion), /绑定/)
})

test('merged capital, unsealed holdout and deployed budget are rejected', () => {
  assert.throws(() => parseCompetitionResult(competitionResult({
    capital: { amountUsdt: 20000, scope: 'PER_CANDIDATE_INDEPENDENT', merged: true, aggregateCapitalUsdt: 20000 },
  })), /不得合并/)
  assert.throws(() => parseCompetitionResult(competitionResult({
    selection: {
      window: 'HOLDOUT', holdoutUsedForComparison: true, holdoutConsumed: true,
      holdoutWindow: null, independentValidationChampion: false,
    },
  })), /普通回放|保留期/)
  assert.throws(() => parseCompetitionResult(competitionResult({
    budget: { ...competitionResult().budget, deployedCapitalUsdt: 100 },
  })), /受限/)
  assert.throws(() => parseCompetitionResult(competitionResult({
    budget: { ...competitionResult().budget, limited: false },
  })), /受限/)
})

test('results claiming strategy start, orders or exchange paper fills are rejected', () => {
  assert.throws(() => parseCompetitionResult(competitionResult({ strategyStarted: true })), /只读/)
  assert.throws(() => parseCompetitionResult(competitionResult({ ordersSubmitted: 1 })), /只读/)
  assert.throws(() => parseCompetitionResult(competitionResult({ paperFillsConfirmedByExchange: true })), /只读/)
  assert.throws(() => parseCompetitionResult(registeredResult({
    candidateRecord: { state: 'CANDIDATE_ONLY', candidateId: 'ema-cross', promotion: false, executionStarted: true },
  })), /只读/)
})

test('all eliminated flag, champion and ranking must agree', () => {
  assert.throws(() => parseCompetitionResult(registeredResult({
    allEliminated: true, champion: 'ema-cross',
  })), /全部淘汰/)
  assert.throws(() => parseCompetitionResult(competitionResult({
    ranking: ['unknown'],
  })), /排名/)
})

test('task reopen parser keeps failure reason and rejects unfinished result payloads', () => {
  const failed = parseCompetitionJob(job(null, {
    status: 'FAILED', statusLabel: '失败', terminal: true, result: null,
    error: '量化服务未完成策略竞争。',
  }))
  assert.equal(failed.status, 'FAILED')
  assert.equal(failed.error, '量化服务未完成策略竞争。')
  assert.equal(failed.result, null)
  assert.throws(() => parseCompetitionJob(job(null, { status: 'SUCCEEDED' })), /缺少竞争结果/)
  assert.throws(() => parseCompetitionJob(job(competitionResult(), { status: 'RUNNING' })), /不得携带结果/)
})

test('job list and type toggle parsing enforce scoped competition task type', () => {
  const jobs = parseCompetitionJobs({ jobs: [job(competitionResult())] })
  assert.equal(jobs.length, 1)
  assert.equal(jobs[0].taskType, STRATEGY_COMPETITION_TASK_TYPE)
  const types = parseCompetitionTypes({
    jobsEnabled: true,
    types: [{
      taskType: STRATEGY_COMPETITION_TASK_TYPE, configured: true, enabled: false,
      effectiveEnabled: false, reason: 'TASK_TYPE_DISABLED',
    }],
  })
  assert.equal(types.enabled, false)
  assert.equal(types.effectiveEnabled, false)
  assert.equal(types.reason, 'TASK_TYPE_DISABLED')
})

test('competition input allows same template versions with unique candidate ids', () => {
  const base = {
    instId: 'BTC-USDT-SWAP', bar: '4H',
    cases: [
      { candidateId: 'double-ma-fast', templateId: 'double-ma', parameters: { fast_window: 8, slow_window: 21 } },
      { candidateId: 'double-ma-slow', templateId: 'double-ma', parameters: { fast_window: 12, slow_window: 34 } },
    ],
  }
  const built = buildCompetitionInput(base, 'double-ma-fast')
  assert.equal(built.baselineId, 'double-ma-fast')
  assert.equal(Object.hasOwn(base, 'baselineId'), false)
  assert.throws(() => buildCompetitionInput(base, 'absent'), /基准/)
  assert.throws(() => buildCompetitionInput({
    ...base, cases: [base.cases[0], { ...base.cases[1], candidateId: 'double-ma-fast' }],
  }, 'double-ma-fast'), /唯一 ID/)
  assert.throws(() => buildCompetitionInput({ ...base, cases: base.cases.slice(0, 1) }, 'double-ma-fast'), /至少需要两套/)
})
