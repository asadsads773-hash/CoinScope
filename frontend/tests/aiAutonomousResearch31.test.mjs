import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import vm from 'node:vm'
import { compileScript, parse } from '@vue/compiler-sfc'
import * as Vue from 'vue'
import { renderToString } from 'vue/server-renderer'
import * as actualAiResearch from '../src/utils/aiAutonomousResearch.js'

const source = path => readFileSync(new URL('../src/' + path, import.meta.url), 'utf8')
const clone = value => JSON.parse(JSON.stringify(value))
const deferred = () => {
  let resolve
  let reject
  const promise = new Promise((done, fail) => {
    resolve = done
    reject = fail
  })
  return { promise, resolve, reject }
}
const flush = () => new Promise(resolve => setImmediate(resolve))

function statusFixture() {
  return {
    schemaVersion: 'v12.task31.status.v1',
    enabled: true,
    scheduleEnabled: true,
    providerConfigured: true,
    validatorConfigured: true,
    researchJobsConfigured: true,
    scheduleIntervalMinutes: 15,
    maxCostPerRunUsd: 1.25,
    lastRunAt: '2026-12-18T01:00:00Z',
    nextRunAt: '2026-12-18T01:15:00Z',
    activeRunId: null,
    reason: null,
    budget: {
      dailyLimitUsd: 5,
      spentTodayUsd: 1.2,
      remainingUsd: 3.8,
      blocked: false,
    },
    permissions: {
      orders: false,
      live: false,
      strategyActivation: false,
      aiOverride: false,
    },
  }
}

function runFixture(overrides = {}) {
  return {
    runId: 'run-20261218-001',
    rootTaskId: 'task-root-001',
    parentTaskId: null,
    requestId: 'ai-request-001',
    status: 'CANDIDATE',
    createdAt: '2026-12-18T01:00:00Z',
    startedAt: '2026-12-18T01:00:02Z',
    completedAt: '2026-12-18T01:03:00Z',
    proposalHash: 'a'.repeat(64),
    proposal: {
      proposalId: 'proposal-001',
      title: 'BTC 4H 动量延续',
      hypothesis: '资金费率与已收盘动量同时改善时，下一段趋势更可能延续。',
      mechanism: '先检查训练期，再执行样本外与成本压力测试。',
      symbols: ['BTC'],
      timeframe: '4H',
      direction: 'long',
      ruleStatus: 'PASSED',
      rejectionReasons: [],
      source: { provider: 'local-fixture', model: 'fixture-model' },
    },
    ruleCheck: { status: 'PASSED', rejectionReasons: [] },
    tasks: [
      {
        taskId: 'task-23',
        rootTaskId: 'task-root-001',
        parentTaskId: 'task-root-001',
        itemNumber: 23,
        taskType: 'HISTORICAL_BACKTEST',
        status: 'COMPLETED',
        dependsOn: [],
        resourceUnits: 2.5,
        tokens: 1200,
        costUsd: 0.02,
        candidateConclusion: '同版本重跑交易明细一致。',
        admission: { status: 'ALLOWED', allowed: true, reasons: [] },
        startedAt: '2026-12-18T01:00:05Z',
        completedAt: '2026-12-18T01:01:00Z',
      },
      {
        taskId: 'task-27',
        rootTaskId: 'task-root-001',
        parentTaskId: 'task-root-001',
        itemNumber: 27,
        taskType: 'STRATEGY_COMPETITION',
        status: 'CANDIDATE',
        dependsOn: ['task-23'],
        resourceUnits: 1.5,
        tokens: null,
        costUsd: 0,
        candidateConclusion: '成本压力后仍保留为研究候选。',
        admission: { status: 'ALLOWED', allowed: true, reasons: [] },
      },
    ],
    events: [
      {
        sequence: 1,
        at: '2026-12-18T01:00:00Z',
        type: 'proposal_validated',
        message: '结构化提案通过白名单规则校验。',
        payload: { status: 'PASSED' },
      },
      {
        sequence: 2,
        at: '2026-12-18T01:03:00Z',
        type: 'candidate_selected',
        taskId: 'task-27',
        message: '最高结论为研究候选。',
        payload: { taskId: 'task-27', status: 'CANDIDATE', resourceUnits: 1.5, costUsd: 0 },
      },
    ],
    decision: {
      outcome: 'CANDIDATE',
      summary: '进入研究候选，不授予交易权限。',
      reasons: ['样本外通过', '双倍成本后仍有增量'],
    },
    budget: {
      reservedUsd: 0.5,
      actualCostUsd: 0.02,
      costKnown: true,
      blocked: false,
      modelCallId: 'model-call-001',
      usage: {
        inputTokens: 800,
        outputTokens: 400,
        totalTokens: 1200,
        estimatedCostUsd: 0.02,
        actualCostUsd: 0.02,
      },
    },
    ...overrides,
  }
}

function componentFor(state) {
  const { descriptor } = parse(source('components/AiAutonomousResearch.vue'))
  const { content } = compileScript(descriptor, { id: 'ai-autonomous-31-test', inlineTemplate: true })
  const scope = {}
  for (const match of content.matchAll(/import\s*\{([^}]+)\}\s*from\s*['"]vue['"]/g)) {
    for (const spec of match[1].split(',')) {
      const [name, alias] = spec.trim().split(/\s+as\s+/)
      scope[alias || name] = Vue[name]
    }
  }
  const aiResearch = {
    ...actualAiResearch,
    createAiAutonomousController({ onState }) {
      onState(state)
      return {
        start() {},
        stop() {},
        refresh() {},
        selectRun() {},
        runOnce() {},
      }
    },
  }
  const script = content
    .replace(/^import .*$/gm, '')
    .replace('export default', 'globalThis.view =')
  const context = {
    ...scope,
    AbortController,
    aiResearch,
    api: { get() {}, post() {} },
    authSession: Vue.ref({ user: { accountId: 'account-a' } }),
  }
  vm.runInNewContext(script, context)
  return context.view
}

test('status and run normalization fail closed on permissions, ranges and duplicate events', () => {
  const status = actualAiResearch.normalizeAiResearchStatus(statusFixture())
  assert.deepEqual(status.permissions, {
    orders: false,
    live: false,
    strategyActivation: false,
    aiOverride: false,
  })
  assert.equal(status.budget.remainingUsd, 3.8)

  const list = actualAiResearch.normalizeAiResearchRunList({
    items: [runFixture()],
    total: 1,
  })
  assert.equal(list.total, 1)
  assert.equal(list.items[0].tasks[0].itemNumber, 23)
  assert.equal(list.items[0].events[0].payload.status, 'PASSED')
  assert.equal(list.items[0].budget.usage.totalTokens, 1200)

  const scheduled = runFixture()
  scheduled.tasks[0].nextPollAt = '2026-12-18T01:01:30Z'
  scheduled.tasks[0].deadlineAt = '2026-12-18T01:30:00Z'
  scheduled.tasks[0].failureCode = 'TASK_DEADLINE_EXCEEDED'
  scheduled.tasks[0].failureMessage = '研究任务超过截止时间。'
  const scheduledRun = actualAiResearch.normalizeAiResearchRun(scheduled)
  assert.equal(scheduledRun.tasks[0].nextPollAt, '2026-12-18T01:01:30.000Z')
  assert.equal(scheduledRun.tasks[0].deadlineAt, '2026-12-18T01:30:00.000Z')
  assert.equal(scheduledRun.tasks[0].failureCode, 'TASK_DEADLINE_EXCEEDED')
  assert.equal(scheduledRun.tasks[0].failureMessage, '研究任务超过截止时间。')

  const unsafePermission = statusFixture()
  unsafePermission.permissions.orders = true
  assert.throws(
    () => actualAiResearch.normalizeAiResearchStatus(unsafePermission),
    actualAiResearch.AiAutonomousResearchSchemaError,
  )

  const missingPermission = statusFixture()
  delete missingPermission.permissions.strategyActivation
  assert.throws(
    () => actualAiResearch.normalizeAiResearchStatus(missingPermission),
    actualAiResearch.AiAutonomousResearchSchemaError,
  )

  const badBudget = statusFixture()
  badBudget.budget.blocked = 'false'
  assert.throws(
    () => actualAiResearch.normalizeAiResearchStatus(badBudget),
    actualAiResearch.AiAutonomousResearchSchemaError,
  )

  const badTask = runFixture()
  badTask.tasks[0].itemNumber = 28
  assert.throws(
    () => actualAiResearch.normalizeAiResearchRun(badTask),
    actualAiResearch.AiAutonomousResearchSchemaError,
  )

  const badHash = runFixture({ proposalHash: 'not-a-digest' })
  badHash.proposal.proposalHash = 'not-a-digest'
  assert.throws(
    () => actualAiResearch.normalizeAiResearchRun(badHash),
    actualAiResearch.AiAutonomousResearchSchemaError,
  )

  const oversized = runFixture()
  oversized.proposal.hypothesis = 'x'.repeat(4001)
  assert.throws(
    () => actualAiResearch.normalizeAiResearchRun(oversized),
    actualAiResearch.AiAutonomousResearchSchemaError,
  )

  const duplicateEvents = runFixture()
  duplicateEvents.events.push({ ...duplicateEvents.events[0], message: '冲突内容' })
  assert.throws(
    () => actualAiResearch.normalizeAiResearchRun(duplicateEvents),
    actualAiResearch.AiAutonomousResearchSchemaError,
  )
})

test('controller prevents overlapping polling and preserves the last valid result on failure', async t => {
  const intervalCallbacks = []
  const cleared = []
  const requests = []
  let failReads = false
  const client = {
    get(path) {
      requests.push(path)
      if (failReads) {
        return Promise.reject(Object.assign(new Error('upstream unavailable'), {
          response: { status: 503 },
        }))
      }
      if (path.endsWith('/status')) return Promise.resolve({ data: statusFixture() })
      return Promise.resolve({ data: { items: [runFixture()], total: 1 } })
    },
    post() {
      assert.fail('read polling must not post')
    },
  }
  const controller = actualAiResearch.createAiAutonomousController({
    client,
    pollIntervalMs: 7000,
    setIntervalImpl(callback, delay) {
      intervalCallbacks.push({ callback, delay })
      return { id: intervalCallbacks.length }
    },
    clearIntervalImpl(handle) {
      cleared.push(handle.id)
    },
  })
  t.after(() => controller.stop())

  controller.start()
  controller.start()
  const first = controller.refresh()
  intervalCallbacks[0].callback()
  await flush()
  assert.equal(intervalCallbacks.length, 1)
  assert.equal(intervalCallbacks[0].delay, 7000)
  assert.deepEqual(requests, [
    '/quant/autonomous-research/status',
    '/quant/autonomous-research/runs?limit=20',
  ])
  await first
  assert.equal(requests.length, 2)
  assert.equal(controller.snapshot().runs.length, 1)
  assert.equal(controller.snapshot().stale, false)

  failReads = true
  intervalCallbacks[0].callback()
  const failedRefresh = controller.refresh()
  await failedRefresh
  const afterFailure = controller.snapshot()
  assert.equal(requests.length, 4)
  assert.equal(afterFailure.runs.length, 1)
  assert.equal(afterFailure.status.enabled, true)
  assert.equal(afterFailure.stale, true)
  assert.match(afterFailure.error, /已保留上次结果/)

  controller.stop()
  assert.deepEqual(cleared, [1])
})

test('stale detail responses cannot overwrite a newly selected run and stop aborts reads', async () => {
  const first = deferred()
  const second = deferred()
  const calls = []
  const client = {
    get(path, options) {
      calls.push({ path, signal: options.signal })
      return calls.length === 1 ? first.promise : second.promise
    },
    post() {
      assert.fail('detail reads must not post')
    },
  }
  const controller = actualAiResearch.createAiAutonomousController({ client })
  const firstSelection = controller.selectRun('run-a')
  const secondSelection = controller.selectRun('run-b')
  assert.equal(calls[0].signal.aborted, true)
  second.resolve({ data: runFixture({ runId: 'run-b' }) })
  await secondSelection
  first.resolve({ data: runFixture({ runId: 'run-a' }) })
  await firstSelection
  assert.equal(controller.snapshot().run.runId, 'run-b')
  assert.equal(controller.snapshot().selectedRunId, 'run-b')

  const pending = deferred()
  const abortedSignals = []
  const stopClient = {
    get(path, options) {
      abortedSignals.push(options.signal)
      return pending.promise
    },
    post() {
      assert.fail('stop must not post')
    },
  }
  const stopped = actualAiResearch.createAiAutonomousController({ client: stopClient })
  const selection = stopped.selectRun('run-stop')
  stopped.stop()
  assert.equal(abortedSignals[0].aborted, true)
  pending.resolve({ data: runFixture({ runId: 'run-stop' }) })
  await selection
  assert.equal(stopped.snapshot().run, null)
})

test('manual submission sends only requestId and never retries after an unknown failure', async t => {
  const posts = []
  const submitted = deferred()
  const client = {
    get(path) {
      if (path.endsWith('/status')) return Promise.resolve({ data: statusFixture() })
      return Promise.resolve({ data: { items: [], total: 0 } })
    },
    post(path, body, options) {
      posts.push({ path, body, signal: options.signal })
      return submitted.promise
    },
  }
  const controller = actualAiResearch.createAiAutonomousController({
    client,
    requestIdFactory: () => 'ai-test-request-001',
  })
  t.after(() => controller.stop())
  controller.start()
  await controller.refresh()

  const first = controller.runOnce()
  const duplicate = controller.runOnce()
  assert.equal(posts.length, 1)
  assert.equal(posts[0].path, '/quant/autonomous-research/runs')
  assert.deepEqual(posts[0].body, { requestId: 'ai-test-request-001' })
  assert.deepEqual(Object.keys(posts[0].body), ['requestId'])
  assert.equal((await duplicate).accepted, false)

  submitted.reject(Object.assign(new Error('timeout'), { code: 'ECONNABORTED' }))
  const result = await first
  assert.equal(result.accepted, false)
  assert.equal(controller.snapshot().submitting, false)
  assert.equal(controller.snapshot().submitLocked, true)
  assert.match(controller.snapshot().notice, /不会自动重放/)

  const afterFailure = await controller.runOnce()
  assert.equal(afterFailure.accepted, false)
  assert.equal(posts.length, 1)
  await controller.refresh()
  assert.equal(posts.length, 1)
  assert.equal(controller.snapshot().submitLocked, true)
  controller.stop()
})

test('blocked budget and missing upstreams cannot submit', async t => {
  const blockedStatus = statusFixture()
  blockedStatus.budget.blocked = true
  blockedStatus.budget.remainingUsd = 0
  let posts = 0
  const client = {
    get(path) {
      if (path.endsWith('/status')) return Promise.resolve({ data: blockedStatus })
      return Promise.resolve({ data: { items: [], total: 0 } })
    },
    post() {
      posts += 1
      return Promise.reject(new Error('must not post'))
    },
  }
  const controller = actualAiResearch.createAiAutonomousController({ client })
  t.after(() => controller.stop())
  controller.start()
  await controller.refresh()
  assert.equal(actualAiResearch.canSubmitAiAutonomousRun(controller.snapshot()), false)
  assert.match(actualAiResearch.aiSubmitBlockReason(controller.snapshot()), /预算/)
  const result = await controller.runOnce()
  assert.equal(result.accepted, false)
  assert.equal(posts, 0)
  controller.stop()

  const state = actualAiResearch.initialAiAutonomousState()
  state.status = actualAiResearch.normalizeAiResearchStatus({
    ...statusFixture(),
    researchJobsConfigured: false,
  })
  assert.equal(actualAiResearch.canSubmitAiAutonomousRun(state), false)
  assert.match(actualAiResearch.aiSubmitBlockReason(state), /23–27/)
})

test('SSR escapes model text and page actions contain no trading operation', async () => {
  const injected = '<img src=x onerror="globalThis.__pwned=1"><script>alert(1)</script>'
  const run = runFixture()
  run.proposal.title = injected
  run.proposal.hypothesis = injected
  run.proposal.mechanism = injected
  run.rejectionReasons = [injected]
  run.tasks[0].candidateConclusion = injected
  run.events[0].message = injected
  run.events[0].payload.summary = injected
  run.decision.reasons = [injected]
  const state = {
    ...actualAiResearch.initialAiAutonomousState(),
    status: actualAiResearch.normalizeAiResearchStatus(statusFixture()),
    runs: [actualAiResearch.normalizeAiResearchRun(run)],
    total: 1,
    selectedRunId: run.runId,
    run: actualAiResearch.normalizeAiResearchRun(run),
    loading: false,
    lastUpdatedAt: '2026-12-18T01:04:00Z',
  }

  const component = componentFor(state)
  const html = await renderToString(Vue.createSSRApp(component, { initialRunId: run.runId }))
  assert.match(html, /&lt;img src=x onerror=/)
  assert.match(html, /&lt;script&gt;alert\(1\)&lt;\/script&gt;/)
  assert.doesNotMatch(html, /<img src=x onerror=/)
  assert.doesNotMatch(html, /<script>alert\(1\)<\/script>/)
  assert.match(html, /进入研究候选/)
  assert.match(html, /历史回测/)
  assert.match(html, /拒绝原因/)
  assert.match(html, /订单 否/)

  const buttonLabels = [...html.matchAll(/<button\b[^>]*>([\s\S]*?)<\/button>/g)]
    .map(match => match[1].replace(/<[^>]+>/g, '').trim())
  assert.doesNotMatch(buttonLabels.join('|'), /刷新已有轮次|立即运行一轮/)
  assert.match(html, /服务器自动编排 · 无需手动启动/)
  for (const label of buttonLabels) {
    assert.doesNotMatch(label, /下单|撤单|平仓|调杠杆|晋级|启用策略|实盘授权/)
  }

  const componentSource = source('components/AiAutonomousResearch.vue')
  const utilitySource = source('utils/aiAutonomousResearch.js')
  assert.doesNotMatch(componentSource, /v-html|innerHTML|eval\s*\(|new Function|fetch\s*\(/)
  assert.doesNotMatch(componentSource, /\/orders|\/trade|\/leverage|\/cancel/)
  assert.doesNotMatch(utilitySource, /\/orders|\/trade|\/leverage|\/cancel/)
})

test('disabled, budget-blocked, empty, eliminated and failed states remain explicit', async () => {
  const disabledStatus = statusFixture()
  disabledStatus.enabled = false
  disabledStatus.reason = '维护窗口内暂停自主研究。'
  const disabledState = {
    ...actualAiResearch.initialAiAutonomousState(),
    status: actualAiResearch.normalizeAiResearchStatus(disabledStatus),
    loading: false,
  }
  const disabledHtml = await renderToString(
    Vue.createSSRApp(componentFor(disabledState), { initialRunId: '' }),
  )
  assert.match(disabledHtml, /维护窗口内暂停自主研究/)
  assert.match(disabledHtml, /尚无自主研究轮次/)
  assert.match(disabledHtml, /服务器自动编排 · 无需手动启动/)
  assert.doesNotMatch(disabledHtml, /立即运行一轮|刷新已有轮次/)

  const eliminated = runFixture({
    runId: 'run-eliminated',
    status: 'ELIMINATED',
    decision: {
      outcome: 'ELIMINATED',
      summary: '成本压力测试未通过。',
      reasons: ['双倍成本后收益为负'],
    },
  })
  eliminated.tasks = []
  eliminated.events = []
  eliminated.ruleCheck = { status: 'PASSED', rejectionReasons: [] }
  const eliminatedState = {
    ...actualAiResearch.initialAiAutonomousState(),
    status: actualAiResearch.normalizeAiResearchStatus(statusFixture()),
    runs: [actualAiResearch.normalizeAiResearchRun(eliminated)],
    total: 1,
    selectedRunId: eliminated.runId,
    run: actualAiResearch.normalizeAiResearchRun(eliminated),
    loading: false,
  }
  const eliminatedHtml = await renderToString(
    Vue.createSSRApp(componentFor(eliminatedState), { initialRunId: eliminated.runId }),
  )
  assert.match(eliminatedHtml, /成本压力测试未通过/)
  assert.match(eliminatedHtml, /双倍成本后收益为负/)
  assert.match(eliminatedHtml, /没有子任务/)
  assert.match(eliminatedHtml, /尚无持久化事件/)
})
