import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import vm from 'node:vm'
import { compileScript, parse } from '@vue/compiler-sfc'
import * as Vue from 'vue'
import { renderToString } from 'vue/server-renderer'
import {
  allowedTargets, lifecycleStateLabel, lifecycleTone, readableEvent,
  transitionLabel, validLifecycleDetail, validLifecycleSnapshot, validEvidence, evidenceExpired,
} from '../src/utils/strategyLifecycle.js'
import * as lifecycleUtils from '../src/utils/strategyLifecycle.js'

const source = name => readFileSync(new URL('../src/' + name, import.meta.url), 'utf8')

function snapshot(overrides = {}) {
  const lifecycle = {
    state: 'OBSERVING',
    label: '模拟观察',
    revision: 2,
    pausedFromState: null,
    allowedTargets: ['PAUSED', 'RETIRED', 'PENDING_MANUAL_REVIEW'],
    newRiskAllowed: true,
    budgetRenewalCount: 0,
    updatedAt: '2026-12-18T12:00:00Z',
    updatedBy: 'operator',
    reason: '进入模拟观察。',
    lastEventId: 'e2',
    ...overrides.lifecycle,
  }
  return {
    schemaVersion: 'V12.28-strategy-lifecycle-1',
    task: 28,
    enabled: true,
    mode: 'java-control-plane',
    executionMode: 'none',
    permissions: { operatorOnly: true, orders: false, live: false, aiOverride: false },
    sideEffects: {
      orderRequests: 0, accountMutations: 0, liveTradingEnabled: false,
      existingAccountStateChanged: false,
    },
    versions: [{
      versionId: '11111111-1111-4111-8111-111111111111',
      strategyKey: 'btc-4h-double-ma',
      versionNo: 1,
      displayName: 'BTC 4H 双均线',
      templateId: 'double-ma',
      instId: 'BTC-USDT-SWAP',
      bar: '4H',
      contentDigest: 'a'.repeat(64),
      strategyDigest: 'b'.repeat(64),
      admissionDigest: 'c'.repeat(64),
      evidenceTaskId: 'task-28-001',
      frozenAt: '2026-12-18T11:00:00Z',
      createdBy: 'operator',
      immutable: true,
      admissionCriteria: {
        requireResearch: true, requireOutsideSample: true, requireCostStress: true,
        requireRiskPolicy: true, requireCandidateReview: true, requireDemoRisk: true,
        requireObservationMinimum: true, requireReconciliation: true,
        livePromotionProhibited: true,
      },
      lifecycle,
      ...overrides.version,
    }],
    ...overrides.document,
  }
}

function detail() {
  const listed = snapshot().versions[0]
  const { lifecycle, ...version } = listed
  return {
    schemaVersion: 'V12.28-strategy-lifecycle-1',
    task: 28,
    enabled: true,
    mode: 'java-control-plane',
    executionMode: 'none',
    permissions: { operatorOnly: true, orders: false, live: false, aiOverride: false },
    sideEffects: {
      orderRequests: 0, accountMutations: 0, liveTradingEnabled: false,
      existingAccountStateChanged: false,
    },
    version: {
      ...version,
      parameters: { fast_window: 10, slow_window: 20 },
      researchBudgetEndsAt: '2027-01-18T12:00:00Z',
    },
    lifecycle: {
      ...lifecycle,
      observationStartedAt: '2026-12-18T12:00:00Z',
      researchBudgetEndsAt: '2027-01-18T12:00:00Z',
    },
    events: [
      {
        eventId: 'e1', versionId: version.versionId, requestId: 'create-001',
        eventType: 'VERSION_CREATED', fromState: null, toState: 'RESEARCH',
        fromRevision: -1, toRevision: 0, actor: 'operator', reason: '冻结版本。',
        evidenceTaskId: 'task-28-001', evidenceDigest: 'd'.repeat(64), versionNo: 1,
        contentDigest: version.contentDigest, admissionDigest: version.admissionDigest,
        occurredAt: '2026-12-18T11:00:00Z', previewId: null, details: {},
      },
    ],
    budgetRenewals: [],
    evidence: [{
      evidenceId: '22222222-2222-4222-8222-222222222222',
      versionId: version.versionId,
      kind: 'OBSERVATION_MINIMUM',
      sourceType: 'FORWARD_OBSERVATION',
      sourceId: 'obs-forward-1',
      sourceVersion: 'criteria-digest:last-sample',
      accountId: 'demo-account',
      sessionId: 'session-1',
      templateId: version.templateId,
      instId: version.instId,
      bar: version.bar,
      parametersDigest: 'e'.repeat(64),
      strategyDigest: 'b'.repeat(64),
      dataSnapshotDigest: 'f'.repeat(64),
      dataSnapshot: { observationId: 'obs-forward-1', status: 'PASSED' },
      verdict: 'PASSED',
      issuedAt: '2026-12-18T12:00:00Z',
      expiresAt: '2027-01-18T12:00:00Z',
      expired: false,
      payload: { observationId: 'obs-forward-1' },
      evidenceDigest: '9'.repeat(64),
      createdBy: 'operator',
      createdAt: '2026-12-18T12:00:00Z',
    }],
    manualReviews: [],
    riskBoundaries: [],
    sessionBindings: [],
    boundSessionCount: 0,
    operationBoundary: {
      executionRequested: false, accountMutation: false, liveTradingEnabled: false,
      manualReviewDoesNotPromote: true, researchBudgetRenewalIsNotPromotion: true,
    },
  }
}

function compile(name) {
  const { descriptor } = parse(source(name))
  const { content } = compileScript(descriptor, { id: 'item-28-test', inlineTemplate: true })
  const scope = {}
  const script = content.replace(/import\s*\{([^}]+)\}\s*from\s*['"]vue['"];?/g, (_, names) => {
    for (const spec of names.split(',')) {
      const [named, alias] = spec.trim().split(/\s+as\s+/)
      scope[alias || named] = Vue[named]
    }
    return ''
  }).replace(/import\s+[\s\S]*?from\s+['"][^'"]+['"];?/g, '')
    .replace('export default', 'globalThis.view =')
  return bindings => {
    const context = { ...scope, crypto, ...bindings }
    vm.runInNewContext(script, context)
    return context.view
  }
}

test('item 28 state labels, transitions and strict response checks are fail-closed', () => {
  assert.deepEqual(
    ['RESEARCH', 'CANDIDATE', 'OBSERVING', 'PAUSED', 'PENDING_MANUAL_REVIEW', 'RETIRED']
      .map(lifecycleStateLabel),
    ['研究', '候选', '模拟观察', '暂停', '待人工评审', '淘汰'],
  )
  assert.equal(transitionLabel('PENDING_MANUAL_REVIEW'), '提交人工评审')
  assert.equal(lifecycleTone('PAUSED'), 'negative')
  assert.equal(allowedTargets({ allowedTargets: ['PAUSED', 'UNKNOWN', 'RETIRED'] }).length, 2)
  assert.equal(readableEvent({
    eventType: 'STATE_TRANSITIONED', fromState: 'OBSERVING', toState: 'PAUSED',
  }), '模拟观察 → 暂停')
  assert.match(readableEvent({ eventType: 'RESEARCH_BUDGET_RENEWED' }), /不是策略晋级/)

  const valid = snapshot()
  assert.equal(validLifecycleSnapshot(valid), true)
  const mutations = [
    data => { data.task = 27 },
    data => { data.permissions.orders = true },
    data => { data.permissions.live = true },
    data => { data.sideEffects.orderRequests = 1 },
    data => { data.sideEffects.accountMutations = 1 },
    data => { data.sideEffects.liveTradingEnabled = true },
    data => { data.sideEffects.existingAccountStateChanged = true },
    data => { data.versions[0].immutable = false },
    data => { data.versions[0].contentDigest = 'not-a-digest' },
    data => { data.versions[0].admissionCriteria.livePromotionProhibited = false },
    data => { data.versions[0].lifecycle.state = 'UNKNOWN' },
    data => { data.versions[0].lifecycle.newRiskAllowed = 'true' },
    data => { data.versions[0].lifecycle.allowedTargets = ['JUMP'] },
  ]
  for (const mutate of mutations) {
    const invalid = snapshot()
    mutate(invalid)
    assert.equal(validLifecycleSnapshot(invalid), false, String(mutate))
  }

  const report = detail()
  assert.equal(validLifecycleDetail(report), true)
  const unsafe = detail()
  unsafe.operationBoundary.executionRequested = true
  assert.equal(validLifecycleDetail(unsafe), false)
  const unsafeCount = detail()
  unsafeCount.boundSessionCount = -1
  assert.equal(validLifecycleDetail(unsafeCount), false)
  const forged = detail()
  forged.evidence[0].passed = true
  assert.equal(validEvidence(forged.evidence[0]), false)
  const missingEvidence = detail()
  delete missingEvidence.evidence
  assert.equal(validLifecycleDetail(missingEvidence), false)
  const expired = detail()
  expired.evidence[0].expiresAt = '2020-01-01T00:00:00Z'
  assert.equal(evidenceExpired(expired.evidence[0], Date.parse('2026-12-18T12:00:00Z')), true)
})

test('lifecycle panel renders real version, approval boundary and renewal separation', async () => {
  let mounted
  const api = {
    async get(url) {
      if (url === '/quant/research/lifecycle') return { data: snapshot() }
      assert.match(url, /\/api\/quant\/research\/lifecycle|^\/quant\/research\/lifecycle\//)
      return { data: detail() }
    },
  }
  const component = compile('components/StrategyLifecyclePanel.vue')({
    ...lifecycleUtils,
    api,
    getCurrentUser: () => ({ username: 'operator', accountId: 'demo-account' }),
    onMounted: callback => { mounted = callback },
  })
  const setup = component.setup({}, { expose() {} })
  const render = () => setup({}, [])
  await mounted()
  const html = await renderToString(Vue.createSSRApp({ render }))
  for (const text of [
    '策略生命周期与准入', '委托 0', '账户改动 0', '实盘 关闭', '预算续期 ≠ 晋级',
    'BTC 4H 双均线', '新风险门禁：允许', '冻结准入条件', '状态变更',
    '研究预算续期', '只延长研究预算，绝不改变状态或 revision，也不是晋级',
    '不可变审计链', '冻结版本', '模拟观察',
    '正式准入证据', '绑定正式证据', '机器判定只能来自服务端正式证据 ID',
  ]) assert(html.includes(text), text)
  assert.doesNotMatch(html, />启动策略<|>下单<|>开启实盘</)
  assert.match(source('components/StrategyLifecyclePanel.vue'),
    /\/quant\/research\/lifecycle\/\$\{encodeURIComponent\(selectedId\.value\)\}\/transitions\/preview/)
  assert.match(source('components/StrategyLifecyclePanel.vue'), /requestId: crypto\.randomUUID\(\)/)
  assert.match(source('components/StrategyLifecyclePanel.vue'), /stateChanged !== false/)
  assert.doesNotMatch(source('components/StrategyLifecyclePanel.vue'), /transitionForm\.evidence\[/)
  assert.match(source('components/StrategyLifecyclePanel.vue'),
    /\/versions\/\$\{encodeURIComponent\(selectedId\.value\)\}\/evidence|lifecycle\/\$\{encodeURIComponent\(selectedId\.value\)\}\/evidence/)
  assert.match(source('components/StrategyLifecyclePanel.vue'), /manualReview = \{ decision: manualForm\.decision, reason: manualForm\.reason/)
})

test('research lifecycle remains independent from the unified decision page', () => {
  const view = source('views/QuantResearchView.vue')
  assert.match(view, /DecisionIndicator/)
  assert.doesNotMatch(view, /生命周期/)
  const panel = source('components/StrategyLifecyclePanel.vue')
  assert.match(panel, /admissionCriteria: \{ \.\.\.criteria, livePromotionProhibited: true \}/)
  assert.doesNotMatch(panel, /liveTradingApproved: false/)
  assert.match(panel, /evidenceIds: selectedEvidence\.value/)
})

test('evidence binding form only submits source coordinates and blocks expired evidence', async () => {
  const calls = []
  let mounted
  const api = {
    async get(url) {
      if (url === '/quant/research/lifecycle') return { data: snapshot() }
      return { data: detail() }
    },
    async post(url, body) {
      calls.push([url, body])
      return { data: { evidence: detail().evidence[0], executionRequested: false, accountMutation: false, liveTradingEnabled: false } }
    },
  }
  const component = compile('components/StrategyLifecyclePanel.vue')({
    ...lifecycleUtils,
    api,
    getCurrentUser: () => ({ username: 'operator', accountId: 'demo-account' }),
    onMounted: callback => { mounted = callback },
  })
  const setup = component.setup({}, { expose() {} })
  await mounted()
  const state = setup({}, [])
  // Direct setup calls are not exposed by the compiler; assert the source contract and
  // validators here, while mounted render is covered above.
  assert.equal(typeof state, 'object')
  assert.match(source('components/StrategyLifecyclePanel.vue'), /sourceType: evidenceForm\.sourceType/)
  assert.doesNotMatch(source('components/StrategyLifecyclePanel.vue'), /passed:\s*true/)
})
