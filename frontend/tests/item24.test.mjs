import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { parse } from '@vue/compiler-sfc'
import {
  FACTOR_SCAN_JOBS_PATH,
  FACTOR_SCAN_SCHEDULE_PATH,
  FACTOR_TASK_SUBMIT_TIMEOUT_MILLIS,
  canCancelFactorTask,
  canDisableFactorTask,
  canEnableFactorTask,
  canManageFactorTasks,
  canToggleFactorSchedule,
  classifyFactorTrial,
  collectFactorCandidates,
  createFactorTaskPanelController,
  factorTaskStatusLabel,
  factorTaskTriggerLabel,
  isBudgetExhaustedTask,
  isTerminalFactorTask,
  isTerminalFactorTaskStatus,
  normalizeFactorTaskDetail,
  normalizeFactorTaskList,
  summarizeFactorTrials,
} from '../src/utils/factorTaskPanel.ts'

const settle = () => new Promise(resolve => setImmediate(resolve))
const SCAN_REQUEST = { instIds: ['BTC-USDT-SWAP', 'ETH-USDT-SWAP'], bar: '4H', bars: 300, horizon: 3 }
const SHA = 'a'.repeat(64)

function task(overrides = {}) {
  return {
    id: 'task-1',
    triggerType: 'SCHEDULE',
    status: 'QUEUED',
    enabled: true,
    requestSha256: SHA,
    inputSha256: `sha256:${'b'.repeat(64)}`,
    planSha256: `sha256:${'c'.repeat(64)}`,
    idempotencyKey: 'idem-1',
    methodVersion: 'factor-scan-v1',
    codeRevision: 'rev-24',
    closedThrough: 1790000000000,
    request: SCAN_REQUEST,
    progress: { completed: 0, total: 6 },
    createdAt: '2026-12-18T01:00:00Z',
    startedAt: null,
    finishedAt: null,
    failureCode: null,
    failureReason: null,
    resultSummary: null,
    result: null,
    ...overrides,
  }
}

function trial(overrides = {}) {
  return {
    evaluationKey: 'eval-1',
    hypothesisKey: 'hyp-1',
    rawMetricsKey: `raw-${'d'.repeat(64)}`,
    formulaId: 'momentum',
    formula: 'ln(close[t]) - ln(close[t-20])',
    formulaVersion: '1',
    instId: 'BTC-USDT-SWAP',
    source: 'OKX public closed 4H candles',
    applicableMarket: 'BTC-USDT-SWAP',
    predictionTarget: 'forward 6-bar log return',
    direction: 'long',
    lookbackBars: 20,
    costBps: 5,
    status: 'ACCEPTED',
    score: null,
    stage: 'HOLDOUT',
    reason: '通过留出段与成本门槛',
    pValue: 0.01,
    adjustedPValue: 0.02,
    costAdjustedContribution: 0.004,
    invalidationCondition: '连续两个窗口的成本后秩相关为负',
    duplicateOf: null,
    development: { samples: 32, rankIc: 0.4 },
    holdout: { samples: 13, rankIc: 0.3 },
    selectionPolicy: {
      familySize: 24,
      alpha: 0.05,
      decisionPolicyVersion: 1,
      minimumSelectionSamples: 8,
      bucketRule: { method: 'disjoint_equal_count_tertiles_v1', orderDependent: false },
    },
    evidenceSummary: { status: 'CANDIDATE', independentHoldout: true, decisionSha256: 'e'.repeat(64) },
    independentHoldout: true,
    evidenceUse: 'CURRENT_RUN',
    result: { status: 'CANDIDATE', independentHoldout: true },
    ...overrides,
  }
}

function detail(overrides = {}) {
  return {
    ...task(),
    trials: [trial()],
    events: [{ sequence: 1, type: 'STARTED', at: '2026-12-18T01:00:01Z', message: 'worker claimed' }],
    leakageCheck: { passed: true, reason: 'holdout rows never read during development', checkedAt: '2026-12-18T01:00:05Z' },
    result: {
      resultSummary: {
        familySize: 24,
        alpha: 0.05,
        decisionPolicyVersion: 1,
        independentCandidateCount: 1,
        duplicateReuseCount: 0,
        bucketRule: { method: 'disjoint_equal_count_tertiles_v1', orderDependent: false },
        decisionSha256: 'f'.repeat(64),
      },
    },
    ...overrides,
  }
}

function list(tasks = [task()], schedule = { enabled: false, workerEnabled: true }) {
  return { tasks, schedule }
}

function fixture(handler) {
  const calls = []
  return {
    calls,
    transport: {
      async request(method, path, body, options) {
        const call = { method, path, body, options }
        calls.push(call)
        return handler(call, calls.length)
      },
    },
  }
}

function timers() {
  let nextId = 0
  const pending = new Map()
  return {
    pending,
    setTimeout(callback, delay) {
      const handle = { id: ++nextId, callback, delay, cancelled: false }
      pending.set(handle.id, handle)
      return handle
    },
    clearTimeout(handle) {
      if (handle) handle.cancelled = true
      pending.delete(handle.id)
    },
    runNext() {
      const handle = pending.values().next().value
      pending.delete(handle.id)
      handle.callback()
    },
  }
}

function deferred() {
  let resolve
  let reject
  const promise = new Promise((done, fail) => {
    resolve = done
    reject = fail
  })
  return { promise, resolve, reject }
}

test('list and detail responses are validated strictly, including trial identity and finite numbers', () => {
  const normalizedList = normalizeFactorTaskList(list())
  assert.equal(normalizedList.tasks.length, 1)
  assert.deepEqual(normalizedList.schedule, { enabled: false, workerEnabled: true })
  assert.equal(normalizeFactorTaskDetail(detail()).trials.length, 1)
  assert.equal(normalizeFactorTaskDetail(detail()).leakageCheck.passed, true)

  assert.throws(() => normalizeFactorTaskList({ tasks: [], schedule: { enabled: false } }), /schedule/)
  assert.throws(() => normalizeFactorTaskList({ tasks: 'bad', schedule: { enabled: false, workerEnabled: false } }), /tasks/)
  assert.throws(() => normalizeFactorTaskList(list([task({ status: 'DONE' })])), /状态/)
  assert.throws(() => normalizeFactorTaskList(list([task({ id: '' })])), /id/)
  assert.throws(() => normalizeFactorTaskList(list([task({ request: { ...SCAN_REQUEST, bars: '300' } })])), /bars/)
  assert.throws(() => normalizeFactorTaskList(list([task({ request: { instIds: ['BTC-USDT-SWAP'], bar: '4H', bars: 300 } })])), /观察期/)
  assert.throws(() => normalizeFactorTaskList(list([task({ progress: { completed: 1 } })])), /progress/)
  assert.throws(() => normalizeFactorTaskList(list([task({ progress: { completed: 1.5, total: 2 } })])), /progress/)
  const numericVersion = normalizeFactorTaskList(list([task({ methodVersion: 2, codeRevision: 24 })])).tasks[0]
  assert.equal(numericVersion.methodVersion, '2')
  assert.equal(numericVersion.codeRevision, '24')
  assert.throws(() => normalizeFactorTaskDetail(detail({ trials: 'none' })), /trials/)
  assert.throws(() => normalizeFactorTaskDetail(detail({ trials: [trial({ evaluationKey: '' })] })), /evaluationKey/)
  assert.throws(() => normalizeFactorTaskDetail(detail({ trials: [trial({ pValue: Number.POSITIVE_INFINITY })] })), /pValue/)
  assert.throws(() => normalizeFactorTaskDetail(detail({ trials: [trial({ development: 'bad' })] })), /development/)
  assert.equal(normalizeFactorTaskDetail(detail({ trials: [trial({ formulaVersion: 3 })] })).trials[0].formulaVersion, '3')
})

test('task and trial normalization preserves bucket, sample, summary and reuse evidence', () => {
  const costEvidence = {
    bucketRule: {
      version: 1,
      method: 'disjoint_equal_count_tertiles_v1',
      tiePolicy: 'reject_when_tie_group_crosses_either_bucket_boundary',
      orderDependent: false,
    },
    totalSamples: 32,
    effectiveSamples: 0,
    resultSummary: {
      status: 'INDETERMINATE_BOUNDARY_TIE',
      reason: 'TERTILE_BOUNDARY_TIE_LOWER',
      lowerBoundaryTie: true,
      costAdjustedContribution: null,
    },
    resultSha256: '1'.repeat(64),
  }
  const development = {
    samples: 32,
    rankIc: 0.42,
    effectiveSamples: 0,
    sampleIndices: [20, 26, 32],
    sampleWindow: {
      bar: '4H',
      firstBarIndex: 20,
      lastBarIndex: 32,
      firstOutcomeAtMs: 1000,
      lastOutcomeAtMs: 2000,
    },
    costAdjustedContribution: null,
    costEvidence,
  }
  const normalized = normalizeFactorTaskDetail(detail({
    trials: [trial({
      status: 'DUPLICATE_REUSED',
      costAdjustedContribution: null,
      independentHoldout: false,
      evidenceUse: 'REUSED_NOT_INDEPENDENT',
      development,
      holdout: null,
      result: {
        status: 'DUPLICATE_REUSED',
        evidenceUse: 'REUSED_NOT_INDEPENDENT',
        independentHoldout: false,
        sourceTaskId: 'source-task',
        sourceResult: { status: 'CANDIDATE', adjustedPValue: 0.03, holdout: { samples: 13 } },
      },
    })],
  }))
  const parsedTrial = normalized.trials[0]
  assert.equal(normalized.planSha256, `sha256:${'c'.repeat(64)}`)
  assert.equal(normalized.resultSummary.bucketRule.method, 'disjoint_equal_count_tertiles_v1')
  assert.equal(parsedTrial.rawMetricsKey, `raw-${'d'.repeat(64)}`)
  assert.equal(parsedTrial.evidenceUse, 'REUSED_NOT_INDEPENDENT')
  assert.equal(parsedTrial.independentHoldout, false)
  assert.deepEqual(parsedTrial.selectionPolicy.bucketRule, {
    method: 'disjoint_equal_count_tertiles_v1',
    orderDependent: false,
  })
  assert.deepEqual(parsedTrial.development.costEvidence, costEvidence)
  assert.deepEqual(parsedTrial.development.sampleWindow, development.sampleWindow)
  assert.deepEqual(parsedTrial.development.raw.costEvidence, costEvidence)
  assert.deepEqual(parsedTrial.result.sourceResult, {
    status: 'CANDIDATE',
    adjustedPValue: 0.03,
    holdout: { samples: 13 },
  })
  assert.deepEqual(parsedTrial.evidenceSummary, {
    status: 'CANDIDATE',
    independentHoldout: true,
    decisionSha256: 'e'.repeat(64),
  })
})

test('duplicate, boundary-tie and non-positive cost trials never enter the candidate list', () => {
  const duplicate = trial({
    evaluationKey: 'duplicate',
    status: 'DUPLICATE_REUSED',
    independentHoldout: false,
    evidenceUse: 'RECOMPUTED_OVERLAP_NOT_INDEPENDENT',
    result: { holdoutOverlap: true, overlapSourceTaskId: 'prior-task' },
  })
  const boundaryTie = trial({
    evaluationKey: 'boundary',
    status: 'ELIMINATED',
    stage: 'DEVELOPMENT',
    reason: 'DEVELOPMENT_TERTILE_BOUNDARY_TIE',
    costAdjustedContribution: null,
    development: {
      samples: 32,
      rankIc: 0.4,
      effectiveSamples: 0,
      costEvidence: {
        bucketRule: { method: 'disjoint_equal_count_tertiles_v1' },
        totalSamples: 32,
        effectiveSamples: 0,
        resultSummary: { status: 'INDETERMINATE_BOUNDARY_TIE', reason: 'TERTILE_BOUNDARY_TIE_LOWER' },
        resultSha256: '2'.repeat(64),
      },
    },
    holdout: null,
  })
  const noIncrement = trial({
    evaluationKey: 'no-increment',
    status: 'ELIMINATED',
    stage: 'HOLDOUT',
    reason: 'HOLDOUT_COST_NOT_POSITIVE',
    costAdjustedContribution: 4.2,
    holdout: { samples: 13, rankIc: 0.3, costAdjustedContribution: -2.5 },
  })
  const normalized = normalizeFactorTaskDetail(detail({ trials: [duplicate, boundaryTie, noIncrement] }))
  assert.deepEqual(collectFactorCandidates(normalized.trials), [])
  assert.equal(normalized.trials[0].category, 'DUPLICATE')
  assert.equal(normalized.trials[1].category, 'ELIMINATED')
  assert.equal(normalized.trials[1].costAdjustedContribution, null)
  assert.equal(normalized.trials[1].development.costEvidence.resultSummary.reason, 'TERTILE_BOUNDARY_TIE_LOWER')
  assert.equal(normalized.trials[2].category, 'ELIMINATED')
  assert.ok(normalized.trials[2].holdout.costAdjustedContribution <= 0)
})

test('every failed, eliminated, timed-out, budget-exhausted and duplicate trial is retained and classified', () => {
  const trials = [
    trial({ evaluationKey: 'ok', status: 'ACCEPTED' }),
    trial({ evaluationKey: 'eliminated', status: 'ELIMINATED' }),
    trial({ evaluationKey: 'failed', status: 'FAILED', reason: 'insufficient samples' }),
    trial({ evaluationKey: 'timeout', status: 'TIMED_OUT' }),
    trial({ evaluationKey: 'budget', status: 'BUDGET_EXHAUSTED' }),
    trial({ evaluationKey: 'duplicate', status: 'REUSED_DUPLICATE', duplicateOf: 'ok' }),
    trial({ evaluationKey: 'other', status: 'PENDING_SCORE' }),
  ]
  const normalized = normalizeFactorTaskDetail(detail({ trials })).trials
  assert.equal(normalized.length, 7)
  assert.equal(classifyFactorTrial('REUSED_DUPLICATE'), 'DUPLICATE')
  assert.deepEqual(summarizeFactorTrials(normalized), {
    total: 7,
    accepted: 1,
    eliminated: 1,
    failed: 1,
    timedOut: 1,
    budgetExhausted: 1,
    duplicate: 1,
    other: 1,
  })
  assert.deepEqual(collectFactorCandidates(normalized).map(item => item.id), ['ok'])
  for (const key of ['eliminated', 'failed', 'timeout', 'budget', 'duplicate']) {
    assert.ok(normalized.some(item => item.evaluationKey === key), `${key} trial must remain visible`)
  }
  assert.equal(normalized.find(item => item.evaluationKey === 'duplicate').duplicateOf, 'ok')
  assert.equal(normalized.find(item => item.evaluationKey === 'other').category, 'OTHER')
})

test('terminal states, budget exhaustion and allowed actions are explicit', () => {
  for (const status of ['COMPLETED', 'FAILED', 'CANCELLED', 'DISABLED']) {
    assert.equal(isTerminalFactorTaskStatus(status), true)
    assert.equal(isTerminalFactorTask(task({ status })), true)
  }
  assert.equal(isTerminalFactorTaskStatus('QUEUED'), false)
  assert.equal(isTerminalFactorTaskStatus('RUNNING'), false)
  const budget = task({ status: 'FAILED', failureCode: 'BUDGET_EXHAUSTED', failureReason: 'trial budget exhausted' })
  assert.equal(isBudgetExhaustedTask(budget), true)
  assert.equal(isTerminalFactorTask(budget), true)

  assert.equal(canCancelFactorTask(task({ status: 'RUNNING' })), true)
  assert.equal(canCancelFactorTask(task({ status: 'QUEUED' })), false)
  assert.equal(canCancelFactorTask(task({ status: 'COMPLETED' })), false)
  assert.equal(canDisableFactorTask(task({ status: 'QUEUED', enabled: true })), true)
  assert.equal(canDisableFactorTask(task({ status: 'RUNNING', enabled: true })), false)
  assert.equal(canDisableFactorTask(task({ status: 'QUEUED', enabled: false })), false)
  assert.equal(canEnableFactorTask(task({ status: 'QUEUED', enabled: false })), true)
  assert.equal(canEnableFactorTask(task({ status: 'QUEUED', enabled: true })), false)
  assert.equal(canEnableFactorTask(task({ status: 'DISABLED', enabled: false })), true)

  assert.equal(canToggleFactorSchedule({ canTrade: true, readOnly: false }), true)
  assert.equal(canToggleFactorSchedule({ canTrade: true, readOnly: true }), false)
  assert.equal(canToggleFactorSchedule({ canTrade: false, readOnly: false }), false)
  assert.equal(canToggleFactorSchedule(null), false)
  assert.equal(canManageFactorTasks({ canTrade: false, canTradeDemo: true, readOnly: true }), false)
  assert.equal(canManageFactorTasks({ canTrade: false, canTradeDemo: false, readOnly: false }), false)
  assert.equal(canManageFactorTasks({ canTrade: true, readOnly: false }), true)
  assert.equal(factorTaskTriggerLabel('SCHEDULED'), '定时触发')
  assert.equal(factorTaskTriggerLabel('MANUAL'), '人工触发')
  assert.equal(factorTaskStatusLabel('RUNNING'), '运行中')
})

test('submit sends one idempotent POST, then reloads persisted list and detail', async () => {
  assert.equal(FACTOR_SCAN_JOBS_PATH, '/quant/research/factor-scan/jobs')
  assert.equal(FACTOR_SCAN_SCHEDULE_PATH, '/quant/research/factor-scan/schedule')
  const f = fixture(call => {
    if (call.method === 'POST' && call.path === '/quant/research/factor-scan/jobs') return { status: 202, data: { taskId: 'task-1', id: 'task-1' } }
    if (call.method === 'GET' && call.path === '/quant/research/factor-scan/jobs') return { status: 200, data: list() }
    if (call.method === 'GET' && call.path === '/quant/research/factor-scan/jobs/task-1') return { status: 200, data: detail() }
    throw new Error(`unexpected ${call.method} ${call.path}`)
  })
  const clock = timers()
  const controller = createFactorTaskPanelController({
    transport: f.transport,
    setTimeout: clock.setTimeout,
    clearTimeout: clock.clearTimeout,
  })
  const result = await controller.submit(SCAN_REQUEST)
  assert.deepEqual(result, { accepted: true, taskId: 'task-1', pending: false })
  assert.deepEqual(f.calls.map(call => `${call.method} ${call.path}`), [
    'POST /quant/research/factor-scan/jobs',
    'GET /quant/research/factor-scan/jobs',
    'GET /quant/research/factor-scan/jobs/task-1',
  ])
  assert.ok(f.calls[0].options.headers['Idempotency-Key'])
  assert.deepEqual(f.calls[0].body, SCAN_REQUEST)
  assert.ok(f.calls[0].options.timeout <= FACTOR_TASK_SUBMIT_TIMEOUT_MILLIS)
  assert.equal(controller.getState().selectedId, 'task-1')
  assert.equal(controller.getState().detail.id, 'task-1')
  assert.equal(controller.getState().pendingSubmission, null)
  controller.dispose()
})

test('numeric backend direction is accepted and normalized without rejecting real task details', () => {
  const parsed = normalizeFactorTaskDetail(detail({
    trials: [trial({ direction: -1, status: 'CANDIDATE' })],
  }))
  assert.equal(parsed.trials[0].direction, '-1')
  assert.equal(parsed.trials[0].category, 'ACCEPTED')
})

test('account reset invalidates a late submit response and never republishes it', async () => {
  const gate = deferred()
  const f = fixture(call => {
    if (call.method === 'POST' && call.path === '/quant/research/factor-scan/jobs') return gate.promise
    throw new Error(`unexpected ${call.method} ${call.path}`)
  })
  const controller = createFactorTaskPanelController({ transport: f.transport })
  const pending = controller.submit(SCAN_REQUEST)
  assert.equal(f.calls[0].options.signal.aborted, false)
  controller.reset()
  assert.equal(f.calls[0].options.signal.aborted, true)
  gate.resolve({ status: 202, data: { taskId: 'old-account-task' } })
  const result = await pending
  assert.deepEqual(result, { accepted: false, taskId: null, pending: false })
  assert.equal(controller.getState().selectedId, null)
  assert.equal(controller.getState().detail, null)
  assert.equal(controller.getState().pendingSubmission, null)
  assert.equal(f.calls.length, 1)
  controller.dispose()
})

test('submit timeout never auto-replays and preserves the same key for an explicit lookup or retry', async () => {
  let postAttempts = 0
  const f = fixture(call => {
    if (call.method === 'POST' && call.path === '/quant/research/factor-scan/jobs') {
      postAttempts += 1
      if (postAttempts === 1) {
        const error = new Error('timeout')
        error.code = 'ECONNABORTED'
        throw error
      }
      return { status: 202, data: { taskId: 'task-1' } }
    }
    if (call.method === 'GET' && call.path === '/quant/research/factor-scan/jobs') return { status: 200, data: list() }
    if (call.method === 'GET' && call.path === '/quant/research/factor-scan/jobs/task-1') return { status: 200, data: detail() }
    throw new Error(`unexpected ${call.method} ${call.path}`)
  })
  const controller = createFactorTaskPanelController({ transport: f.transport })
  const unknown = await controller.submit(SCAN_REQUEST)
  assert.deepEqual(unknown, { accepted: false, taskId: null, pending: true })
  assert.equal(postAttempts, 1)
  assert.equal(f.calls.filter(call => call.method === 'POST').length, 1)
  const key = f.calls[0].options.headers['Idempotency-Key']
  assert.equal(controller.getState().pendingSubmission.idempotencyKey, key)
  assert.match(controller.getState().error, /未自动重发/)
  assert.match(controller.getState().error, /幂等键/)

  const retried = await controller.submit(SCAN_REQUEST)
  assert.equal(retried.accepted, true)
  assert.equal(postAttempts, 2)
  assert.equal(f.calls.filter(call => call.method === 'POST').at(-1).options.headers['Idempotency-Key'], key)
  assert.equal(f.calls.some(call => call.path === '/quant/factors/scan'), false)
  controller.dispose()
})

test('a known 4xx rejection is reported without claiming an unknown pending write', async () => {
  const f = fixture(() => {
    const error = new Error('forbidden')
    error.response = { status: 403, data: { detail: '当前账号无权提交任务。' } }
    throw error
  })
  const controller = createFactorTaskPanelController({ transport: f.transport })
  const result = await controller.submit(SCAN_REQUEST)
  assert.deepEqual(result, { accepted: false, taskId: null, pending: false })
  assert.equal(controller.getState().pendingSubmission, null)
  assert.equal(controller.getState().error, '当前账号无权提交任务。')
  assert.equal(f.calls.length, 1)
})

test('polling runs only while active and stops on terminal detail', async () => {
  let detailCalls = 0
  const f = fixture(call => {
    if (call.method === 'GET' && call.path === '/quant/research/factor-scan/jobs/task-1') {
      detailCalls += 1
      return {
        status: 200,
        data: detail(detailCalls === 1
          ? { status: 'RUNNING', startedAt: '2026-12-18T01:00:01Z', progress: { completed: 1, total: 4 } }
          : { status: 'COMPLETED', finishedAt: '2026-12-18T01:01:00Z', progress: { completed: 4, total: 4 } }),
      }
    }
    throw new Error(`unexpected ${call.method} ${call.path}`)
  })
  const clock = timers()
  const controller = createFactorTaskPanelController({
    transport: f.transport,
    setTimeout: clock.setTimeout,
    clearTimeout: clock.clearTimeout,
    pollIntervalMillis: 5000,
  })
  controller.setActive(true)
  await controller.loadDetail('task-1')
  assert.equal(controller.getState().detail.status, 'RUNNING')
  assert.equal(clock.pending.size, 1)
  assert.equal([...clock.pending.values()][0].delay, 5000)
  clock.runNext()
  await settle()
  assert.equal(detailCalls, 2)
  assert.equal(controller.getState().detail.status, 'COMPLETED')
  assert.equal(clock.pending.size, 0)
  controller.dispose()
})

test('deactivating the page aborts in-flight reads and stops polling without cancelling server tasks', async () => {
  const gate = deferred()
  const f = fixture(call => {
    if (call.method === 'GET' && call.path === '/quant/research/factor-scan/jobs/task-1') {
      return gate.promise
    }
    throw new Error(`unexpected ${call.method} ${call.path}`)
  })
  const clock = timers()
  const controller = createFactorTaskPanelController({
    transport: f.transport,
    setTimeout: clock.setTimeout,
    clearTimeout: clock.clearTimeout,
  })
  controller.setActive(true)
  const read = controller.loadDetail('task-1')
  assert.equal(f.calls[0].options.signal.aborted, false)
  controller.setActive(false)
  assert.equal(f.calls[0].options.signal.aborted, true)
  assert.equal(clock.pending.size, 0)
  gate.resolve({ status: 200, data: detail() })
  await read
  assert.equal(controller.getState().detail, null)
  assert.equal(f.calls.some(call => call.path.endsWith('/cancel')), false)
  controller.dispose()
})

test('a fresh page load restores the persisted task by URL task id without creating a duplicate', async () => {
  const f = fixture(call => {
    if (call.method === 'GET' && call.path === '/quant/research/factor-scan/jobs/reopened-task') {
      return {
        status: 200,
        data: detail({
          id: 'reopened-task',
          triggerType: 'SCHEDULED',
          status: 'COMPLETED',
          finishedAt: '2026-12-18T01:05:00Z',
          progress: { completed: 4, total: 4 },
          trials: [
            trial({ evaluationKey: 'accepted', hypothesisKey: 'h1' }),
            trial({ evaluationKey: 'failed', hypothesisKey: 'h2', status: 'FAILED', reason: 'timeout' }),
          ],
        }),
      }
    }
    throw new Error(`unexpected ${call.method} ${call.path}`)
  })
  const controller = createFactorTaskPanelController({ transport: f.transport })
  controller.setActive(true)
  await controller.loadDetail('reopened-task')
  assert.equal(f.calls.length, 1)
  assert.equal(f.calls.some(call => call.method === 'POST'), false)
  assert.equal(controller.getState().detail.id, 'reopened-task')
  assert.equal(controller.getState().detail.status, 'COMPLETED')
  assert.equal(controller.getState().detail.trials.length, 2)
  assert.equal(controller.getState().detail.trials[1].status, 'FAILED')
  controller.dispose()
})

test('dispose during a pending detail read only aborts reads and never issues a cancel write', async () => {
  const gate = deferred()
  const f = fixture(() => gate.promise)
  const controller = createFactorTaskPanelController({ transport: f.transport })
  controller.setActive(true)
  const read = controller.loadDetail('task-1')
  controller.dispose()
  assert.equal(f.calls.every(call => call.method === 'GET'), true)
  assert.equal(f.calls[0].options.signal.aborted, true)
  gate.resolve({ status: 200, data: detail() })
  await read
  assert.equal(controller.getState().detail, null)
  assert.equal(controller.getState().tasks.length, 0)
  assert.equal(f.calls.some(call => call.path.endsWith('/cancel')), false)
})

test('late list and detail responses from another selection or account cannot overwrite current state', async () => {
  const oldDetail = deferred()
  const newDetail = deferred()
  const oldList = deferred()
  const f = fixture(call => {
    if (call.path === '/quant/research/factor-scan/jobs/a') return oldDetail.promise
    if (call.path === '/quant/research/factor-scan/jobs/b') return newDetail.promise
    if (call.path === '/quant/research/factor-scan/jobs') return oldList.promise
    throw new Error(`unexpected ${call.method} ${call.path}`)
  })
  const controller = createFactorTaskPanelController({ transport: f.transport })
  controller.setActive(true)
  const first = controller.loadDetail('a')
  const second = controller.loadDetail('b')
  newDetail.resolve({ status: 200, data: detail({ id: 'b' }) })
  await second
  assert.equal(controller.getState().detail.id, 'b')
  oldDetail.resolve({ status: 200, data: detail({ id: 'a' }) })
  await first
  assert.equal(controller.getState().detail.id, 'b')

  const lateList = controller.loadList()
  controller.reset()
  assert.equal(f.calls.at(-1).options.signal.aborted, true)
  oldList.resolve({ status: 200, data: list([task({ id: 'stale' })]) })
  await lateList
  assert.deepEqual(controller.getState().tasks, [])
  assert.deepEqual(controller.getState().schedule, { enabled: false, workerEnabled: false })
  controller.dispose()
})

test('single-task cancel, queued disable/enable and operator schedule updates preserve old state on failure', async () => {
  let failSchedule = true
  let scheduleEnabled = false
  const f = fixture(call => {
    if (call.method === 'GET' && call.path === '/quant/research/factor-scan/jobs') {
      return { status: 200, data: list([task({ enabled: scheduleEnabled })], { enabled: scheduleEnabled, workerEnabled: true }) }
    }
    if (call.method === 'GET' && call.path === '/quant/research/factor-scan/jobs/task-1') return { status: 200, data: detail() }
    if (call.method === 'POST' && call.path === '/quant/research/factor-scan/schedule') {
      if (failSchedule) {
        const error = new Error('conflict')
        error.response = { status: 409 }
        throw error
      }
      scheduleEnabled = call.body.enabled
      return { status: 202, data: { enabled: scheduleEnabled } }
    }
    if (call.method === 'POST' && call.path.startsWith('/quant/research/factor-scan/jobs/task-1/')) {
      return { status: 202, data: {} }
    }
    throw new Error(`unexpected ${call.method} ${call.path}`)
  })
  const clock = timers()
  const controller = createFactorTaskPanelController({
    transport: f.transport,
    setTimeout: clock.setTimeout,
    clearTimeout: clock.clearTimeout,
  })
  controller.setActive(true)
  await controller.loadList()
  assert.equal(controller.getState().schedule.enabled, false)

  assert.equal(await controller.setSchedule(true), false)
  assert.equal(controller.getState().schedule.enabled, false)
  assert.match(controller.getState().actionError, /保留原状态/)

  failSchedule = false
  assert.equal(await controller.setSchedule(true), true)
  assert.equal(controller.getState().schedule.enabled, true)

  assert.equal(await controller.cancel('task-1'), true)
  assert.equal(await controller.disable('task-1'), true)
  assert.equal(await controller.enable('task-1'), true)
  assert.deepEqual(
    f.calls.filter(call => call.method === 'POST').map(call => call.path),
    [
      '/quant/research/factor-scan/schedule',
      '/quant/research/factor-scan/schedule',
      '/quant/research/factor-scan/jobs/task-1/cancel',
      '/quant/research/factor-scan/jobs/task-1/disable',
      '/quant/research/factor-scan/jobs/task-1/enable',
    ],
  )
  controller.dispose()
})

test('a timed-out submission can be resolved from the persisted list by its idempotency key', async () => {
  let attempts = 0
  const f = fixture(call => {
    if (call.method === 'POST' && call.path === '/quant/research/factor-scan/jobs') {
      attempts += 1
      throw new Error('network timeout')
    }
    if (call.method === 'GET' && call.path === '/quant/research/factor-scan/jobs') {
      return { status: 200, data: list([task({ id: 'found-task', idempotencyKey: 'key-24' })]) }
    }
    throw new Error(`unexpected ${call.method} ${call.path}`)
  })
  const controller = createFactorTaskPanelController({ transport: f.transport, randomKey: () => 'key-24' })
  await controller.submit(SCAN_REQUEST)
  assert.equal(attempts, 1)
  await controller.loadList()
  assert.equal(controller.resolvePending().id, 'found-task')
  controller.dispose()
})

test('QuantFactorScan keeps immediate scan and wires background task list, all trials, reopen and read-only guards', () => {
  const componentSource = readFileSync(new URL('../src/components/QuantFactorScan.vue', import.meta.url), 'utf8')
  const descriptor = parse(componentSource, { filename: 'QuantFactorScan.vue' }).descriptor
  assert.equal(descriptor.scriptSetup.lang, 'ts')
  const script = descriptor.scriptSetup.content
  const template = descriptor.template.ast
  const elements = []
  const walk = node => {
    if (!node || typeof node !== 'object') return
    if (node.type === 1) elements.push(node)
    for (const child of node.children ?? []) walk(child)
    for (const branch of node.branches ?? []) walk(branch)
  }
  walk(template)
  const element = (tag, testId) => elements.find(node => node.tag === tag
    && node.props?.some(prop => prop.type === 6 && prop.name === 'data-testid' && prop.value?.content === testId))
  const directive = (node, name) => node?.props?.find(prop => prop.type === 7 && prop.name === name)?.exp?.content
  const listTable = element('table', 'factor-task-list')
  const trialTable = element('table', 'factor-trial-table')
  assert.ok(listTable)
  assert.ok(trialTable)
  assert.ok(elements.some(node => node.tag === 'tr' && directive(node, 'for') === 'task in taskState.tasks'))
  assert.ok(elements.some(node => node.tag === 'tr' && directive(node, 'for') === 'trial in trials'))
  assert.ok(element('div', 'factor-task-detail'))
  assert.ok(element('div', 'factor-trial-summary'))
  assert.ok(element('button', 'factor-task-download'))
  assert.ok(element('button', 'factor-task-copy-link'))
  assert.ok(element('p', 'factor-task-permalink'))
  assert.ok(element('details', 'factor-task-evidence'))
  assert.ok(element('details', 'factor-trial-evidence'))
  assert.ok(element('button', 'factor-schedule-toggle'))
  assert.equal(directive(element('button', 'factor-schedule-toggle'), 'if'), 'operator')
  assert.ok(element('p', 'factor-pending-submission'))

  const submitButton = element('button', 'factor-task-submit')
  assert.ok(submitButton)
  assert.match(directive(submitButton, 'on') ?? '', /submitTask/)
  assert.match(submitButton.props.find(prop => prop.type === 7 && prop.name === 'bind' && prop.arg?.content === 'disabled')?.exp?.content ?? '', /canManageTasks/)
  const actionButtons = elements.filter(node => node.tag === 'button' && directive(node, 'on')?.includes('runTaskAction'))
  assert.ok(actionButtons.some(node => directive(node, 'if')?.includes('canCancelFactorTask')))
  assert.ok(actionButtons.some(node => directive(node, 'if')?.includes('canDisableFactorTask')))
  assert.ok(actionButtons.some(node => directive(node, 'if')?.includes('canEnableFactorTask')))
  assert.ok(actionButtons.every(node => directive(node, 'if')?.includes('canManageTasks')))

  assert.match(script, /createFactorTaskPanelController\(/)
  assert.match(script, /canManageFactorTasks\(user\.value\)/)
  assert.match(script, /watch\(\[\(\) => props\.visible !== false, documentVisible, canManageTasks\]/)
  assert.match(script, /if \(!allowed\) \{\s*taskController\.reset\(\)/)
  assert.match(script, /watch\(currentJobId/)
  assert.match(script, /const pendingMatch = computed/)
  assert.match(script, /taskLocation\(result\.taskId\)/)
  assert.match(script, /downloadTaskEvidence/)
  assert.match(componentSource, /trialIndependence\(trial\)/)
  assert.match(componentSource, /prettyEvidence\(trialEvidencePayload\(trial\)\)/)
  assert.match(componentSource, /segmentEvidenceText\(trial\.development\)/)
  assert.match(componentSource, /独立候选 \{\{ selectedIndependentCandidates \}\}/)
  assert.match(componentSource, /成本后贡献 \{\{ formatNumber\(candidate\.costAdjustedContribution\) \}\} bps/)
  assert.match(componentSource, /不输出 · \{\{ contributionUndefinedReason\(trial\) \}\}/)
  assert.match(script, /taskController\.reset\(\)/)
  assert.match(script, /document\.visibilityState/)
  assert.match(script, /document\.addEventListener\('visibilitychange'/)
  assert.match(script, /document\.removeEventListener\('visibilitychange'/)
  assert.match(script, /onBeforeUnmount\(\(\) => \{[\s\S]*?taskController\.dispose\(\)[\s\S]*?\}\)/)
  const unmountBlock = script.match(/onBeforeUnmount\(\(\) => \{([\s\S]*?)\n\}\)/)?.[1] ?? ''
  assert.doesNotMatch(unmountBlock, /taskController\.(?:cancel|disable|enable)\(/)

  const submitBody = script.match(/async function submitTask\(\) \{([\s\S]*?)\n\}/)?.[1] ?? ''
  assert.match(submitBody, /if \(!canManageTasks\.value/)
  assert.match(submitBody, /taskController\.submit\(taskRequest\(\)\)/)
  assert.doesNotMatch(submitBody, /scan\(|factors\/scan/)
  const actionBody = script.match(/async function runTaskAction\([^)]*\) \{([\s\S]*?)\n\}/)?.[1] ?? ''
  assert.match(actionBody, /if \(!canManageTasks\.value/)
  const toggleBody = script.match(/async function toggleSchedule\(\) \{([\s\S]*?)\n\}/)?.[1] ?? ''
  assert.match(toggleBody, /if \(!operator\.value/)
  const immediateBody = script.match(/async function scan\(\) \{([\s\S]*?)\n\}/)?.[1] ?? ''
  assert.match(immediateBody, /api\.post\('\/quant\/factors\/scan'/)
  assert.match(componentSource, /type="submit"[\s\S]*?即时扫描/)
  assert.match(componentSource, /仅操作员可查看和操作后台任务/)
})

test('FactorResearch passes tab visibility so hidden pages stop task polling', () => {
  const source = readFileSync(new URL('../src/views/FactorResearch.vue', import.meta.url), 'utf8')
  const descriptor = parse(source, { filename: 'FactorResearch.vue' }).descriptor
  assert.match(descriptor.template.content, /<QuantFactorScan\b[^>]*:visible="visible"/)
  assert.match(descriptor.scriptSetup.content, /visible: \{ type: Boolean, default: true \}/)
  const router = readFileSync(new URL('../src/router/index.js', import.meta.url), 'utf8')
  assert.match(router, /path: '\/factors'[^\n]*redirect: to =>/)
  assert.match(router, /unifiedResearchQuery/)
})
