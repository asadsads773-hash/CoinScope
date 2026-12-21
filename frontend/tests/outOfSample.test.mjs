import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import vm from 'node:vm'
import { compileScript, parse } from '@vue/compiler-sfc'
import * as Vue from 'vue'
import { renderToString } from 'vue/server-renderer'
import * as oos from '../src/utils/outOfSample.js'

const source = name => readFileSync(new URL('../src/' + name, import.meta.url), 'utf8')
const digest = character => character.repeat(64)
const period = start => ({
  start: new Date(start).toISOString(), end: new Date(start + 3600000).toISOString(),
  tradingDays: 30, fillCount: 20, closedTradeCount: 12,
  netReturnPercent: 1.2, stressReturnPercent: 0.4, maxDrawdownPercent: 2.3,
  stressMaxDrawdownPercent: 2.8, truncatedBoundaryBars: 1,
  labelBoundary: { decisionAt: new Date(start + 3000000).toISOString(),
    labelEndAt: new Date(start + 3600000).toISOString(), windowEnd: new Date(start + 3600000).toISOString() },
})
function form(overrides = {}) {
  return { idempotencyKey: 'key-1', dataset: oos.OUT_OF_SAMPLE_DATASET,
    observationType: 'HISTORICAL_BLIND', anchorEndMs: '', templateId: 'double-ma', instId: 'BTC-USDT-SWAP', bar: '15m',
    warmupBars: 100, initialTrainBars: 602, validationBars: 302, validationFolds: 2,
    embargoBars: 8, labelHorizonBars: 1, holdoutBars: 302, capital: 100000,
    ratePercent: 0.05, slippageBps: 2, unitVolume: 1, ...overrides }
}
const candidateText = JSON.stringify([{ parameters: { fast_window: 5, slow_window: 20 } }])

function snapshot(status = 'READY_FOR_HOLDOUT') {
  const planDigest = digest('a')
  const holdoutKey = digest('b')
  const inputDigest = digest('c')
  const parameterDigest = digest('d')
  const executionLockDigest = digest('7')
  const costs = { capital: '100000', rate: '0.0005', slippageBps: '2', unitVolume: '1' }
  const executionLock = {
    algorithmVersion: oos.OUT_OF_SAMPLE_ALGORITHM, templateId: 'double-ma',
    strategyVersion: '1.0.0', strategyCodeDigest: digest('8'),
    engine: { name: 'vn.py CTA', version: '4.0.0', ctaVersion: '1.4.0', ctaCommit: 'abc123' },
    matchingRule: 'next-bar-open-ohlc-no-intrabar-ordering-v1',
    contract: { instId: 'BTC-USDT-SWAP', ctType: 'linear', settleCcy: 'USDT', ctValCcy: 'BTC',
      state: 'live', ctVal: '0.01', lotSz: '0.01', minSz: '0.01', tickSz: '0.01' },
    execution: { capital: '100000', rate: '0.0005', slippageBps: '2', unitVolume: '1',
      priceTick: '0.01', includeFunding: false, seed: 0 },
  }
  const plan = { schemaVersion: 2, algorithmVersion: oos.OUT_OF_SAMPLE_ALGORITHM,
    dataset: oos.OUT_OF_SAMPLE_DATASET, observationType: 'HISTORICAL_BLIND',
    templateId: 'double-ma',
    instId: 'BTC-USDT-SWAP', bar: '15m', warmupBars: 100, initialTrainBars: 602, validationBars: 302,
    validationFolds: 2, embargoBars: 8, labelHorizonBars: 1, holdoutBars: 302,
    inputStartMs: 1760000000000, trainStartMs: 1760090000000, developmentEndMs: 1761189800000,
    holdoutStartMs: 1761197000000, holdoutEndMs: 1761468800000,
    costs, executionLock, executionLockDigest, planDigest, holdoutKey }
  const result = { mode: 'development', status: 'READY_FOR_HOLDOUT', planDigest, holdoutKey,
    algorithmVersion: oos.OUT_OF_SAMPLE_ALGORITHM, evidenceVersion: oos.OUT_OF_SAMPLE_EVIDENCE,
    executionLockDigest, parameterDigest, inputDigest, selectedParameters: { fast_window: 5, slow_window: 20 },
    standardization: { meanDailyReturn: 0.01, scaleDailyReturn: 0.02, sampleCount: 50,
      maxObservedAt: plan.trainStartMs + 602 * 900000, fitDigest: digest('e'), trainingObjective: 0.5 },
    folds: [{ number: 1, training: period(plan.trainStartMs), validation: period(prop(plan, 'developmentEndMs') - 302 * 900000),
      selectedParameters: { fast_window: 5, slow_window: 20 }, parameterDigest }],
    holdout: { state: 'SEALED', result: null, inputDigest: null } }
  const base = { taskId: 'task-1', status, taskEnabled: true, createdBy: 'operator',
    createdAtMs: 1771500000000, updatedAtMs: 1771500001000, disabledAtMs: null,
    planDigest, holdoutKey, latestVersion: 1, failureReason: null, plan,
    versions: [{ number: 1, version: 'oos-0123456789abcdef', status: 'READY_FOR_HOLDOUT',
      candidateDigest: digest('f'), parameterDigest, inputDigest, resultDigest: digest('1'),
      selectedParameters: result.selectedParameters, result, failureReason: null,
      createdAtMs: 1771500000000, updatedAtMs: 1771500001000 }],
    viewLog: [{ id: 17, eventType: 'PLAN_LOCKED', actor: 'operator', version: null,
      occurredAtMs: 1771500000000, detail: { planDigest } }],
    holdout: { status: 'UNSEEN' } }
  if (status === 'COMPLETED') {
    base.holdout = { status: 'COMPLETED', taskId: 'task-1', version: 1, claimId: 7,
      dataset: oos.OUT_OF_SAMPLE_DATASET, instId: 'BTC-USDT-SWAP', bar: '15m', intervalMs: 900000,
      windowStartMs: plan.holdoutStartMs, windowEndMs: plan.holdoutEndMs,
      observationType: plan.observationType, retryable: false, claimedAtMs: 1771500000000,
      openedAtMs: 1771500000100, completedAtMs: 1771500001000, inputDigest, resultDigest: digest('2'),
      result: { mode: 'holdout', status: 'COMPLETED', planDigest, holdoutKey, inputDigest,
        algorithmVersion: oos.OUT_OF_SAMPLE_ALGORITHM, evidenceVersion: oos.OUT_OF_SAMPLE_EVIDENCE,
        executionLockDigest, holdout: { independent: true, observationType: plan.observationType } } }
  }
  return base
}
const prop = (value, key) => value[key]

test('plan payload binds idempotency, costs and immutable windows without candidates', () => {
  assert.equal(oos.outOfSampleValidation(form({capital:200}),candidateText), '')
  assert.match(oos.outOfSampleValidation(form({capital:199}),candidateText), /200/)
  const input = form()
  assert.equal(oos.outOfSampleValidation(input, candidateText), '')
  assert.deepEqual(oos.outOfSampleCreatePayload(input), {
    idempotencyKey: 'key-1', dataset: oos.OUT_OF_SAMPLE_DATASET,
    observationType: 'HISTORICAL_BLIND', templateId: 'double-ma', instId: 'BTC-USDT-SWAP', bar: '15m',
    warmupBars: 100, initialTrainBars: 602, validationBars: 302, validationFolds: 2,
    embargoBars: 8, labelHorizonBars: 1, holdoutBars: 302,
    costs: { capital: 100000, rate: 0.0005, slippageBps: 2, unitVolume: 1 },
  })
  assert.equal(oos.outOfSampleValidation(
    form({ observationType: 'PREREGISTERED_FORWARD', anchorEndMs: 1761469200000 }), candidateText), '')
  assert.match(oos.outOfSampleValidation(
    form({ observationType: 'PREREGISTERED_FORWARD', anchorEndMs: '' }), candidateText), /截止时间/)
  assert.match(oos.outOfSampleValidation(
    form({ observationType: 'PREREGISTERED_FORWARD', anchorEndMs: 1761468800001 }), candidateText), /对齐/)
  assert.match(oos.outOfSampleValidation(form({ observationType: 'UNKNOWN' }), candidateText), /观察/)
  assert.match(oos.outOfSampleValidation(form({ embargoBars: 0 }), candidateText), /间隔/)
  assert.match(oos.outOfSampleValidation(form({ validationBars: 300, labelHorizonBars: 1 }), candidateText), /标签完整/)
  assert.match(oos.outOfSampleValidation(form({ validationFolds: 1 }), candidateText), /整数/)
  assert.match(oos.outOfSampleValidation(form({ initialTrainBars: 3000, holdoutBars: 1000 }), candidateText), /3,000/)
  assert.match(oos.outOfSampleValidation(form({ ratePercent: 0 }), candidateText), /手续费/)
  assert.match(oos.parseCandidates('[]').error, /1 至 12/)
  assert.match(oos.parseCandidates('[{"parameters":{"fast_window":true}}]').error, /有限数值/)
})

test('snapshot validation binds task, plan, digest, fold evidence and label boundaries', () => {
  assert.equal(oos.validOutOfSampleSnapshot(snapshot('REGISTERED')), true)
  assert.equal(oos.validOutOfSampleSnapshot(snapshot('COMPLETED')), true)
  for (const mutate of [
    data => { data.planDigest = digest('9') },
    data => { data.holdoutKey = digest('9') },
    data => { data.plan.dataset = 'other-dataset' },
    data => { data.plan.observationType = 'UNKNOWN' },
    data => { data.plan.algorithmVersion = 'oos-walk-forward-1' },
    data => { data.plan.executionLock.execution.priceTick = '0.02' },
    data => { data.plan.executionLock.strategyVersion = '' },
    data => { data.plan.executionLock.contract.ctVal = '0' },
    data => { data.plan.executionLockDigest = digest('9') },
    data => { data.versions[0].result.executionLockDigest = digest('9') },
    data => { data.versions[0].result.evidenceVersion = 'oos-evidence-v1' },
    data => { data.plan.holdoutEndMs = data.plan.holdoutStartMs },
    data => { data.versions[0].parameterDigest = digest('9') },
    data => { data.versions[0].result.holdout.state = 'OPENED' },
    data => { data.versions[0].result.holdout.result = { netReturnPercent: 99 } },
    data => { data.versions[0].result.folds = [] },
    data => { data.versions[0].result.folds[0].training.labelBoundary.labelEndAt =
      new Date(Date.parse(data.versions[0].result.folds[0].training.labelBoundary.windowEnd) + 1).toISOString() },
    data => { data.versions[0].result.standardization.fitDigest = 'bad' },
    data => { data.viewLog[0].id = 0 },
    data => { const completed = snapshot('COMPLETED'); data.holdout = completed.holdout;
      data.holdout.status = 'VIEWED' },
    data => { const completed = snapshot('COMPLETED'); data.holdout = completed.holdout;
      data.holdout.result.executionLockDigest = digest('9') },
    data => { const completed = snapshot('COMPLETED'); data.holdout = completed.holdout;
      data.holdout.result.holdout.observationType = 'PREREGISTERED_FORWARD' },
  ]) {
    const data = snapshot()
    mutate(data)
    assert.equal(oos.validOutOfSampleSnapshot(data), false, String(mutate))
  }
})

test('holdout reveal and run gates fail closed until the explicit ready state', () => {
  const ready = snapshot()
  assert.equal(oos.canRevealOutOfSample(ready), true)
  assert.equal(oos.canRunOutOfSample(ready), true)
  const waitingForData = snapshot('WAITING_FOR_DATA')
  waitingForData.holdout = { status: 'WAITING_FOR_DATA', taskId: 'task-1', version: 1,
    claimId: 8, retryable: true, claimedAtMs: 1771500000000,
    dataset: oos.OUT_OF_SAMPLE_DATASET, instId: 'BTC-USDT-SWAP', bar: '15m', intervalMs: 900000,
    windowStartMs: waitingForData.plan.holdoutStartMs, windowEndMs: waitingForData.plan.holdoutEndMs,
    observationType: 'HISTORICAL_BLIND' }
  assert.equal(oos.validOutOfSampleSnapshot(waitingForData), true)
  assert.equal(oos.canRevealOutOfSample(waitingForData), true)
  for (const mutate of [
    data => { data.taskEnabled = false; data.status = 'DISABLED' },
    data => { data.holdout.status = 'FAILED_CONSUMED' },
    data => { data.holdout.status = 'CLAIMED' },
    data => { data.holdout.status = 'OPENED' },
    data => { data.holdout.status = 'COMPLETED' },
    data => { data.holdout.status = 'INTERRUPTED' },
    data => { data.holdout.status = 'OVERLAP_BLOCKED' },
    data => { data.holdout.status = 'WAITING_FOR_DATA'; data.holdout.retryable = false;
      data.status = 'WAITING_FOR_DATA' },
    data => { data.status = 'NEEDS_PLAN_REBUILD' },
    data => { data.status = 'WAITING_FOR_NEW_SAMPLE' },
    data => { data.versions[0].result.holdout.state = 'OPENED' },
  ]) {
    const data = structuredClone(ready)
    mutate(data)
    assert.equal(oos.canRevealOutOfSample(data), false)
  }
  const waiting = snapshot('WAITING_FOR_NEW_SAMPLE')
  waiting.versions = []
  waiting.failureReason = '合格数据不足，等待新样本。'
  assert.equal(oos.validOutOfSampleSnapshot(waiting), true)
  assert.equal(oos.canRevealOutOfSample(waiting), false)
  assert.equal(oos.canRunOutOfSample(waiting, false), false)
  const rebuild = snapshot('NEEDS_PLAN_REBUILD')
  assert.equal(oos.canRevealOutOfSample(rebuild), false)
  assert.equal(oos.canRunOutOfSample(rebuild), false)
})

test('repeated cached views, consumed failures and sealed periods never claim fresh independence', () => {
  const repeated = snapshot('COMPLETED')
  repeated.viewDisposition = 'REPEATED_CACHED_VIEW'
  assert.match(oos.holdoutDisposition(repeated), /不是新的独立样本/)
  assert.match(oos.holdoutDisposition(snapshot('COMPLETED')), /已经查看并得出结论/)
  const failed = snapshot('WAITING_FOR_NEW_SAMPLE')
  failed.holdout = { status: 'FAILED_CONSUMED', taskId: 'task-1', version: 1,
    claimedAtMs: 1771500000000, completedAtMs: 1771500001000, failureReason: '不足' }
  assert.match(oos.holdoutDisposition(failed), /永久消耗/)
  const waiting = snapshot('WAITING_FOR_DATA')
  waiting.holdout = { status: 'WAITING_FOR_DATA', taskId: 'task-1', version: 1,
    claimedAtMs: 1771500000000, retryable: true }
  assert.match(oos.holdoutDisposition(waiting), /未打开任何留出数据.*原版本重试/)
  const opened = snapshot('READY_FOR_HOLDOUT')
  opened.holdout = { status: 'OPENED', taskId: 'task-1', version: 1,
    claimedAtMs: 1771500000000, openedAtMs: 1771500000100, retryable: false }
  assert.match(oos.holdoutDisposition(opened), /已打开并进入计算.*不可重新独立使用/)
  const interrupted = snapshot('INTERRUPTED')
  interrupted.holdout = { status: 'INTERRUPTED', taskId: 'task-1', version: 1,
    claimedAtMs: 1771500000000, failureReason: '进程中断' }
  assert.match(oos.holdoutDisposition(interrupted), /进程.*中断.*不能同版重试/)
  const blocked = snapshot('FAILED')
  blocked.holdout = { status: 'OVERLAP_BLOCKED', taskId: 'task-1', version: 1,
    claimedAtMs: 1771500000000, completedAtMs: 1771500001000, retryable: false,
    failureReason: '相交窗口已占用' }
  assert.match(oos.holdoutDisposition(blocked), /相交保留期/)
  const rebuild = snapshot('NEEDS_PLAN_REBUILD')
  assert.match(oos.holdoutDisposition(rebuild), /需要重建计划/)
  const rebuildConsumed = snapshot('COMPLETED')
  rebuildConsumed.viewDisposition = 'NEEDS_PLAN_REBUILD_CONSUMED'
  assert.match(oos.holdoutDisposition(rebuildConsumed), /需要重建计划.*永久消耗/)
  assert.match(oos.holdoutDisposition(snapshot()), /保持封存/)
})

function compile(name) {
  const { descriptor } = parse(source(name))
  const { content } = compileScript(descriptor, { id: 'out-of-sample-test', inlineTemplate: true })
  const scope = {}
  const script = content.replace(/import\s*\{([^}]+)\}\s*from\s*['"]vue['"];?/g, (_, names) => {
    for (const spec of names.split(',')) {
      const [named, alias] = spec.trim().split(/\s+as\s+/)
      scope[alias || named] = Vue[named]
    }
    return ''
  }).replace(/^import .*$/gm, '').replace('export default', 'globalThis.view =')
  return bindings => {
    const context = { ...scope, ...bindings }
    vm.runInNewContext(script, context)
    return context.view
  }
}

test('Vue panel renders locked plan and explicit confirmation copy without opening holdout', async () => {
  const compiles = compile('components/QuantOutOfSamplePanel.vue')
  const AppIcon = { setup: () => () => Vue.h('i') }
  const View = compiles({ api: { get: () => new Promise(() => {}), post: () => new Promise(() => {}) },
    AppIcon, ...oos })
  const html = await renderToString(Vue.createSSRApp(View))
  assert.match(html, /最终保留期默认封存/)
  assert.match(html, /锁定计划/)
  assert.match(html, /调参前锁定/)
  assert.match(html, /研究数据集/)
  assert.match(html, /历史盲测/)
  assert.match(html, /预注册前向观察/)
  assert.match(html, /数据未备齐时不打开样本/)
  assert.doesNotMatch(html, /保留期净收益/)

  const panel = source('components/QuantOutOfSamplePanel.vue')
  assert.match(panel, /confirmingHoldout = ref\(false\)/)
  assert.match(panel, /confirmingHoldout\.value = true/)
  assert.match(panel, /if \(!selected\.value \|\| !canReveal\.value \|\| !confirmingHoldout\.value\) return false/)
  assert.match(panel, /已按任务编号恢复持久化版本、结果和查看日志/)
  assert.match(panel, /仅停用本项任务/)
  assert.match(panel, /样本一旦打开或进程中断，窗口不得重新独立使用/)
  assert.match(panel, /数据备齐后重试原版本/)
  const page = source('views/QuantResearchView.vue')
  assert.match(page, /DecisionIndicator/)
  assert.match(page, /样本外验证/)
  const ordinary = source('components/QuantRobustnessPanel.vue')
  assert.match(ordinary, /普通时间分段测试/)
  assert.match(ordinary, /不是先锁定后查看的独立样本外验证/)
})
