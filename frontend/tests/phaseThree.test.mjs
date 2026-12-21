import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import { computed, nextTick, reactive, ref, watch } from 'vue'
import {
  isAlertEnvelope,
  isClosePreview,
  isCloseResult,
  isEvidence,
  isOrdersEnvelope,
  isProtectionPreview,
  isProtectionState,
  isRiskSnapshot,
  normalizeAlertSeverity,
  protectionActive,
  isProcessingOrderStatus,
  riskStatusLabel,
  safetyBlocked,
  safetyOrderStatusLabels,
} from '../src/utils/phaseThree.js'
import { orderStatusLabel } from '../src/utils/phaseOne.js'
import { instrumentVariants } from '../src/utils/instruments.js'

const risk = (real = false) => ({
  environment: real ? 'REAL' : 'DEMO',
  accountId: 'account-1',
  at: '2026-12-18T04:00:00Z',
  status: 'UNKNOWN',
  newRiskAllowed: false,
  protection: { active: false },
  account: { equity: 200, available: 150, frozen: 10, unrealizedPnl: null, occupiedUsdt: 50, availableBufferRatio: .75 },
  exposure: { positionGrossUsdt: null, pendingOpeningUsdt: 0, pendingReduceOnlyUsdt: 0, grossRiskUsdt: null, netUsdt: null, unknown: true },
  budget: { limitUsdt: 200, remainingUsdt: null, usageRatio: null, minimumAvailableBufferUsdt: 60 },
  freshness: { accountCheckedAt: '2026-12-18T04:00:00Z', oldestMarketTickAt: null, oldestReconciliationAt: null, limits: { marketStaleSeconds: 30 } },
  reconciliation: { matchedSessions: 0, mismatched: [] },
  blockers: [{ code: 'VALUATION_UNKNOWN', severity: 'critical', message: '行情未知。', scope: 'ACCOUNT' }],
})

test('workspace and order page use the same reconciliation label', () => {
  assert.equal(safetyOrderStatusLabels.NEEDS_RECONCILIATION, '待核对')
  assert.equal(orderStatusLabel('NEEDS_RECONCILIATION'), safetyOrderStatusLabels.NEEDS_RECONCILIATION)
})

const alert = (overrides = {}) => ({
  id: 7,
  fingerprint: 'DEMO:ACCOUNT:VALUATION_UNKNOWN',
  code: 'VALUATION_UNKNOWN',
  severity: 'critical',
  status: 'ACTIVE',
  triggeredAt: '2026-12-18T04:00:00Z',
  lastSeenAt: '2026-12-18T04:01:00Z',
  occurrenceCount: 2,
  acknowledgedAt: null,
  acknowledgedBy: null,
  resolvedAt: null,
  message: '行情未知。',
  scope: 'ACCOUNT',
  ...overrides,
})

const protection = (active = false) => ({
  environment: 'DEMO',
  accountId: 'account-1',
  active,
  reason: active ? '行情断线' : null,
  triggeredAt: active ? '2026-12-18T04:00:00Z' : null,
  resumedAt: null,
  reduceOnlyAllowed: true,
  pendingReconciliation: [],
})

const preview = () => ({
  previewId: 'preview-1',
  environment: 'DEMO',
  accountId: 'account-1',
  scope: 'ACCOUNT',
  reason: '行情断线',
  createdAt: Date.now(),
  expiresAt: Date.now() + 120000,
  stateDigest: 'digest-1',
  affectedSessions: [{ sessionId: 's1', instId: 'BTC-USDT-SWAP', status: 'RUNNING', managedPosition: 1 }],
  openingOrders: [{ clientOrderId: 'c1', instId: 'BTC-USDT-SWAP', direction: 'LONG', status: 'NOTTRADED', volume: 1 }],
  reduceOnlyOrders: [{ clientOrderId: 'c2', status: 'NOTTRADED' }],
  manualOrdersExcluded: [{ instId: 'BTC-USDT-SWAP', clientOrderId: 'manual-1', status: 'NOTTRADED' }],
  manualPositionsExcluded: [],
  alreadyActive: false,
})

test('safety validators reject cross-environment data and preserve unknown values as null', () => {
  assert.equal(isRiskSnapshot(risk(), false), true)
  assert.equal(isRiskSnapshot(risk(true), false), false)
  assert.equal(isRiskSnapshot({ ...risk(), exposure: { ...risk().exposure, grossRiskUsdt: 0 } }, false), true)
  assert.equal(safetyBlocked({ loaded: false, newRiskAllowed: false }), false)
  assert.equal(safetyBlocked({ loaded: true, newRiskAllowed: false }), true)
  assert.equal(safetyBlocked({ loaded: true, newRiskAllowed: true, protection: { active: true } }), true)
  assert.equal(safetyBlocked({ loaded: true, newRiskAllowed: true, protection: { active: false } }), false)
  assert.equal(isAlertEnvelope({ environment: 'DEMO', at: Date.now(), total: 1, truncated: false, items: [alert({ id: 'a1' })] }, false), true)
  assert.equal(isAlertEnvelope({ environment: 'DEMO', at: Date.now(), total: 1, truncated: false, items: [alert({ severity: 'ERROR' })] }, false), true)
  assert.equal(normalizeAlertSeverity('CRITICAL'), 'critical')
  assert.equal(normalizeAlertSeverity('ERROR'), 'important')
  assert.equal(isProtectionState(protection(), false), true)
  assert.equal(isProtectionPreview(preview(), false), true)
  assert.equal(isOrdersEnvelope({
    environment: 'DEMO', at: Date.now(), items: [{ clientOrderId: 'c1', instId: 'BTC-USDT-SWAP',
      ownership: 'STRATEGY', status: 'TIMEOUT', direction: 'LONG', events: [] }],
  }, false), true)
  assert.equal(isEvidence({
    environment: 'DEMO', session: { sessionId: 's1', instId: 'BTC-USDT-SWAP' }, requestIds: [],
    orders: [], trades: [], positions: [], exitOrders: [], bills: { complete: false }, complete: false, missing: ['bills'],
    evidenceComplete: false, cycleComplete: false,
    evidenceIds: { requestIds: [], orderIds: [], tradeIds: [], billIds: [], exitOrderIds: [], exitTradeIds: [], fundingBillIds: [] },
    identity: { matched: true, mismatches: [] }, positionCheck: { reconciled: false },
    closure: { complete: false, pending: [] }, funding: { status: 'MISSING', billIds: [] },
  }, false, 's1'), true)
  assert.equal(isEvidence({
    environment: 'DEMO', session: { sessionId: 's1', instId: 'BTC-USDT-SWAP' }, requestIds: [],
    orders: [], trades: [], positions: [], exitOrders: [], bills: { complete: false }, complete: false, missing: ['bills'],
  }, false, 's1'), false)
  assert.equal(isClosePreview({
    scope: 'SINGLE', selected: ['s1'],
    previewId: 'p1', environment: 'DEMO', accountId: 'account-1', createdAt: Date.now(), expiresAt: Date.now() + 1000,
    stateDigest: 'd1', items: [{ sessionId: 's1', instId: 'BTC-USDT-SWAP', managedPosition: null,
      strategyName: '均线', bar: '15m', status: 'RUNNING', direction: 'UNKNOWN', reduceOnly: true,
      reconciliationStatus: 'UNAVAILABLE', closableVolume: null, orders: [], reduceOnlyOrders: [],
      excluded: false, reason: null }], manualOrdersExcluded: [], manualPositionsExcluded: [],
  }, false, 'account-1'), true)
  assert.equal(isCloseResult({ environment: 'DEMO', accepted: [], filled: [], unconfirmed: [], rejected: [],
    complete: true, items: [] }, false), true)
})

const closePreviewResponse = (overrides = {}) => ({
  scope: 'SINGLE', selected: ['s1'], previewId: 'p1', environment: 'DEMO', accountId: 'account-1',
  createdAt: 1000, expiresAt: 121000, stateDigest: 'd1',
  items: [{ sessionId: 's1', strategyName: '均线', instId: 'BTC-USDT-SWAP', bar: '15m', status: 'RUNNING',
    direction: 'LONG', reduceOnly: true, managedPosition: 1, closableVolume: 1, reconciliationStatus: 'MATCHED',
    orders: [{ clientOrderId: 'c1', status: 'NOTTRADED', direction: 'LONG', volume: 1, traded: 0 }],
    reduceOnlyOrders: [], excluded: false, reason: null }],
  manualOrdersExcluded: [{ instId: 'BTC-USDT-SWAP', clientOrderId: 'manual-1', status: 'NOTTRADED' }],
  manualPositionsExcluded: [], ...overrides,
})

test('close preview validators bind account, environment, selection, direction, volume and orders', () => {
  assert.equal(isClosePreview(closePreviewResponse(), false, 'account-1', ['s1']), true)
  assert.equal(isClosePreview(closePreviewResponse(), false, 'account-2', ['s1']), false)
  assert.equal(isClosePreview(closePreviewResponse({ environment: 'REAL' }), false, 'account-1', ['s1']), false)
  assert.equal(isClosePreview(closePreviewResponse(), false, 'account-1', ['s2']), false)
  assert.equal(isClosePreview(closePreviewResponse({ selected: ['s2'] }), false, 'account-1', ['s1']), false)
  assert.equal(isClosePreview(closePreviewResponse({ scope: 'BATCH' }), false, 'account-1', ['s1']), false)
  assert.equal(isClosePreview(closePreviewResponse({ expiresAt: 1000 }), false, 'account-1', ['s1']), false)
  const item = closePreviewResponse().items[0]
  for (const patch of [{ direction: 'SIDEWAYS' }, { reduceOnly: false }, { orders: [{}] },
    { reduceOnlyOrders: null }, { closableVolume: 'invalid' }]) {
    assert.equal(isClosePreview(closePreviewResponse({ items: [{ ...item, ...patch }] }), false, 'account-1', ['s1']), false)
  }
  const result = {
    environment: 'DEMO', complete: false,
    accepted: [{ sessionId: 's1' }], filled: [{ sessionId: 's1', filledVolume: 1, fillStatus: 'FILLED' }],
    unconfirmed: [{ sessionId: 's2' }], rejected: [{ sessionId: 's3' }],
    items: [{ sessionId: 's1', status: 'ACCEPTED', direction: 'LONG', reduceOnly: true, closableVolume: 1,
      filledVolume: 1, fillStatus: 'FILLED', pendingReconcile: false }],
  }
  assert.equal(isCloseResult(result, false), true)
  assert.equal(isCloseResult({ ...result, environment: 'REAL' }, false), false)
  assert.equal(isCloseResult({ ...result, accepted: ['s1'] }, false), false)
  assert.equal(isCloseResult({ ...result, items: [{ ...result.items[0], fillStatus: 'DONE' }] }, false), false)
})

function panelFixture(real = false) {
  let currentRisk = risk(real)
  let currentProtection = { ...protection(false), environment: real ? 'REAL' : 'DEMO' }
  let currentAlerts = [alert()]
  const requests = []
  const emitted = []
  const failing = new Set()
  const props = { real, canOperate: true, mode: 'full', refreshToken: 0 }
  const source = readFileSync(new URL('../src/components/QuantSafetyPanel.vue', import.meta.url), 'utf8')
    .match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import[\s\S]*?from ['"][^'"]+['"]\s*$/gm, '')
  const context = {
    ref, computed, watch, AbortController, onMounted() {}, onBeforeUnmount() {},
    defineProps: () => props,
    defineEmits: () => (name, value) => emitted.push([name, value]),
    paperAccountHeaders: () => ({ 'X-Test-Account': 'account-1' }),
    isAlertEnvelope, isProtectionPreview, isProtectionState, isRiskSnapshot, normalizeAlertSeverity,
    protectionActive, riskStatusLabel, safetyBlocked,
    alertSeverityLabels: { critical: '紧急', important: '重要', info: '提示' },
    alertStatusLabels: { ACTIVE: '活动', ACKNOWLEDGED: '已确认', RESOLVED: '已恢复' },
    window: { clearTimeout() {}, setTimeout() { return 1 } },
    api: {
      async get(path) {
        requests.push({ method: 'GET', path })
        if (path.endsWith('/risk') && !failing.has('risk')) return { data: currentRisk }
        if (path.endsWith('/protection') && !failing.has('protection')) return { data: currentProtection }
        if (path.endsWith('/risk') || path.endsWith('/protection')) throw new Error('request failed')
        if (path.endsWith('/alerts') && failing.has('alerts')) throw new Error('request failed')
        if (path.endsWith('/alerts')) return { data: { environment: real ? 'REAL' : 'DEMO', at: Date.now(), total: currentAlerts.length, truncated: false, items: currentAlerts } }
        throw new Error('unexpected GET ' + path)
      },
      async post(path, body) {
        requests.push({ method: 'POST', path, body: { ...body } })
        if (path.includes('/alerts/')) {
          currentAlerts = currentAlerts.map(item => ({ ...item, status: 'ACKNOWLEDGED', acknowledgedAt: new Date().toISOString() }))
          return { data: currentAlerts[0] }
        }
        if (path.endsWith('/protection/preview')) return { data: { ...preview(), environment: real ? 'REAL' : 'DEMO', reason: body.reason } }
        if (path.endsWith('/protection/confirm')) {
          currentProtection = { ...currentProtection, active: true, reason: body.reason, triggeredAt: new Date().toISOString() }
          return { data: { environment: real ? 'REAL' : 'DEMO', accountId: 'account-1', active: true,
            cancellations: [{ clientOrderId: 'c1', status: 'CANCELLED' }], pendingReconciliation: [] } }
        }
        if (path.endsWith('/protection/resume')) {
          currentProtection = { ...currentProtection, active: false, resumedAt: new Date().toISOString() }
          return { data: { environment: real ? 'REAL' : 'DEMO', accountId: 'account-1', active: false } }
        }
        throw new Error('unexpected POST ' + path)
      },
    },
  }
  vm.createContext(context)
  vm.runInContext(`${source}
    globalThis.panel = { load, acknowledge, previewProtection, confirmProtectionAction, resumeProtection,
      risk, alerts, protection, preview, error, notice, riskFailure, protectionFailure, alertFailure,
      protectionUnknown, effectiveNewRiskAllowed, previewReason, confirmProtection, confirmResume, confirmReal, previewExpired };
  `, context)
  return {
    panel: context.panel, requests, emitted, props,
    setRisk(value) { currentRisk = value },
    setProtection(value) { currentProtection = value },
    fail(path) { failing.add(path) },
    recover(path) { failing.delete(path) },
  }
}

test('safety panel publishes fail-closed risk state, acknowledges alerts and persists protection actions', async () => {
  const f = panelFixture()
  await f.panel.load()
  assert.equal(f.panel.risk.value.newRiskAllowed, false)
  assert.equal(f.emitted.at(-1)[1].loaded, true)
  assert.equal(f.emitted.at(-1)[1].newRiskAllowed, false)
  assert.equal(f.panel.alerts.value.items.length, 1)

  await f.panel.acknowledge(f.panel.alerts.value.items[0])
  assert.ok(f.requests.some(item => item.method === 'POST' && item.path === '/quant/live/alerts/7/acknowledge'))
  assert.equal(f.panel.alerts.value.items[0].status, 'ACKNOWLEDGED')

  f.panel.previewReason.value = '行情断线'
  await f.panel.previewProtection()
  assert.equal(f.panel.preview.value.previewId, 'preview-1')
  assert.equal(f.panel.previewExpired.value, false)
  f.panel.preview.value = { ...f.panel.preview.value, expiresAt: Date.now() - 10000 }
  assert.equal(f.panel.previewExpired.value, true)
  f.panel.preview.value = { ...f.panel.preview.value, expiresAt: Date.now() + 120000 }
  f.panel.confirmProtection.value = true
  await f.panel.confirmProtectionAction()
  const confirmed = f.requests.find(item => item.path === '/quant/live/protection/confirm')
  assert.equal(confirmed.body.previewId, 'preview-1')
  assert.equal(confirmed.body.confirm, true)
  assert.equal(f.panel.protection.value.active, true)
  const states = f.emitted.filter(([name]) => name === 'state')
  assert.equal(states.at(-1)[1].protection.active, true)

  f.setProtection({ ...protection(true), pendingReconciliation: [{ clientOrderId: 'c1' }] })
  await f.panel.load()
  f.panel.confirmResume.value = true
  await f.panel.resumeProtection()
  const resumed = f.requests.findLast(item => item.path === '/quant/live/protection/resume')
  assert.equal(resumed.body.confirmResume, true)
  assert.equal(f.panel.protection.value.active, false)
})

test('safety panel clears secretless stale risk and supports real confirmation without showing zero for unknowns', async () => {
  const f = panelFixture(true)
  await f.panel.load()
  assert.equal(f.panel.risk.value.account.unrealizedPnl, null)
  assert.equal(f.requests.some(item => item.path.includes('/quant/real/')), true)

  f.setRisk({ ...risk(true), environment: 'DEMO' })
  await f.panel.load()
  assert.equal(f.panel.risk.value, null)
  assert.match(f.panel.error.value, /安全数据不可用/)
  assert.equal(f.emitted.at(-1)[1].newRiskAllowed, false)

  f.setRisk(risk(true))
  await f.panel.load()
  f.panel.previewReason.value = '实盘断线'
  await f.panel.previewProtection()
  f.panel.confirmProtection.value = true
  f.panel.confirmReal.value = false
  await f.panel.confirmProtectionAction()
  assert.equal(f.requests.filter(item => item.path.endsWith('/protection/confirm')).length, 0)
  f.panel.confirmReal.value = true
  await f.panel.confirmProtectionAction()
  const post = f.requests.find(item => item.path === '/quant/real/protection/confirm')
  assert.equal(post.body.confirmReal, true)
})

test('safety panel separates protection unknown, risk unknown and alert synchronization failure', async () => {
  const protectionDown = panelFixture()
  protectionDown.fail('protection')
  await protectionDown.panel.load()
  assert.ok(protectionDown.panel.risk.value)
  assert.equal(protectionDown.panel.protection.value, null)
  assert.match(protectionDown.panel.protectionFailure.value, /保护状态查询失败/)
  assert.match(protectionDown.panel.error.value, /保护状态查询失败/)
  assert.equal(protectionDown.panel.protectionUnknown.value, true)
  assert.equal(protectionDown.panel.effectiveNewRiskAllowed.value, false)
  assert.equal(protectionDown.emitted.at(-1)[1].newRiskAllowed, false)

  const riskDown = panelFixture()
  riskDown.fail('risk')
  await riskDown.panel.load()
  assert.equal(riskDown.panel.risk.value, null)
  assert.ok(riskDown.panel.protection.value)
  assert.match(riskDown.panel.riskFailure.value, /安全数据不可用/)
  assert.match(riskDown.panel.error.value, /安全数据不可用/)
  assert.equal(riskDown.panel.effectiveNewRiskAllowed.value, false)
  assert.equal(riskDown.emitted.at(-1)[1].newRiskAllowed, false)

  const alertsDown = panelFixture()
  alertsDown.setRisk({
    ...risk(), status: 'READY', newRiskAllowed: true,
    exposure: { positionGrossUsdt: 100, pendingOpeningUsdt: 0, pendingReduceOnlyUsdt: 0, grossRiskUsdt: 100, netUsdt: 100, unknown: false },
    blockers: [],
  })
  alertsDown.fail('alerts')
  await alertsDown.panel.load()
  assert.ok(alertsDown.panel.risk.value)
  assert.ok(alertsDown.panel.protection.value)
  assert.equal(alertsDown.panel.error.value, '')
  assert.match(alertsDown.panel.alertFailure.value, /告警列表同步失败/)
  assert.equal(alertsDown.panel.protectionUnknown.value, false)
  assert.equal(alertsDown.panel.effectiveNewRiskAllowed.value, true)
  assert.equal(alertsDown.emitted.at(-1)[1].newRiskAllowed, true)
})

test('third-phase components expose risk, alert, order, evidence and preview contracts in page sources', () => {
  const safety = readFileSync(new URL('../src/components/QuantSafetyPanel.vue', import.meta.url), 'utf8')
  for (const text of ['风险状态', '预算占用', '新增风险阻断项', '持久化告警', '确认已读', '生成保护预览',
    '确认启用紧急保护', '减仓 / 平仓通道保留', '确认恢复新增风险', '保护状态未知', '告警列表同步失败']) assert.match(safety, new RegExp(text))
  assert.doesNotMatch(safety, /risk\.newRiskAllowed \? '允许按规则新增风险'/)
  assert.match(safety, /manualOrdersExcluded\.map\(excludedOrder\)/)
  assert.doesNotMatch(safety, /disabled="[^"]*pendingReconciliation\?\.length/)
  const orders = readFileSync(new URL('../src/components/QuantOrdersPanel.vue', import.meta.url), 'utf8')
  for (const text of ['统一订单与对账', '人工 / 无归属', '回执超时', '拒单', '待对账', '已成交',
    '处理中（含提交中）', '查询范围', '最近 100 条历史委托', '事件', '只减仓',
    '当前筛选结果可能被截断']) assert.match(orders, new RegExp(text))
  const evidence = readFileSync(new URL('../src/components/QuantExecutionEvidence.vue', import.meta.url), 'utf8')
  for (const text of ['执行证据链', '请求与交易所编号', '证据缺口', '待闭环项', '完整开平仓闭环',
    '资金费', '不能确认已实现收益']) assert.match(evidence, new RegExp(text))
  const close = readFileSync(new URL('../src/components/QuantClosePreview.vue', import.meta.url), 'utf8')
  for (const text of ['一键平仓范围预览', '本次可平量', '仅减仓单', '排除人工 / 无归属', '确认真实平仓', '预览已过期']) {
    if (text === '排除人工 / 无归属') assert.match(close, /排除人工\/无归属|排除人工 \/ 无归属/)
    else assert.match(close, new RegExp(text))
  }
  for (const text of ['单项平仓预览', '已成交', '无法完全对账，待核对', '查看排除挂单', '成交进度']) {
    assert.match(close, new RegExp(text))
  }
  assert.match(close, /typeof props\.preview\.expiresAt === 'number'/)
  const strategy = readFileSync(new URL('../src/views/QuantStrategiesView.vue', import.meta.url), 'utf8')
  for (const text of ['QuantSafetyPanel', 'QuantOrdersPanel', 'QuantExecutionEvidence', 'close-batch/preview', 'previewId']) {
    assert.match(strategy, new RegExp(text))
  }
  assert.match(strategy, /quant-risk-summary/)
  assert.match(strategy, /统一风险门禁已阻断新增风险/)
  assert.doesNotMatch(strategy, /\/stop-and-close/)
  const system = readFileSync(new URL('../src/views/SystemView.vue', import.meta.url), 'utf8')
  assert.match(system, /QuantSafetyPanel mode="alerts"/)
})

function closePreviewComponentFixture(real, preview) {
  const props = reactive({ real, preview, result: null, busy: false, error: '' })
  const emitted = []
  const source = readFileSync(new URL('../src/components/QuantClosePreview.vue', import.meta.url), 'utf8')
    .match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import[\s\S]*?from ['"][^'"]+['"]\s*$/gm, '')
  const context = {
    ref, computed, watch, onMounted() {}, onBeforeUnmount() {},
    defineProps: () => props, defineEmits: () => name => emitted.push(name),
    window: { setInterval() { return 1 }, clearInterval() {} },
  }
  vm.createContext(context)
  vm.runInContext(`${source}\nglobalThis.previewView={acknowledged,realConfirmed,expired,canConfirm,executableItems,needsReconcile,cancel:()=>emit('cancel')};`, context)
  return { view: context.previewView, props, emitted }
}

test('close preview component fails closed on expiry, requires separate real confirmation and resets on digest change', async () => {
  const expired = closePreviewComponentFixture(false, closePreviewResponse({ expiresAt: Date.now() - 1000 }))
  expired.view.acknowledged.value = true
  assert.equal(expired.view.expired.value, true)
  assert.equal(expired.view.canConfirm.value, false)

  const demo = closePreviewComponentFixture(false, closePreviewResponse({ createdAt: Date.now(), expiresAt: Date.now() + 60000 }))
  assert.equal(demo.view.canConfirm.value, false)
  demo.view.acknowledged.value = true
  assert.equal(demo.view.canConfirm.value, true)
  demo.view.cancel()
  assert.deepEqual(demo.emitted, ['cancel'])
  await nextTick()

  const live = closePreviewComponentFixture(true, closePreviewResponse({
    scope: 'SINGLE', environment: 'REAL', createdAt: Date.now(), expiresAt: Date.now() + 60000,
  }))
  live.view.acknowledged.value = true
  assert.equal(live.view.canConfirm.value, false)
  live.view.realConfirmed.value = true
  assert.equal(live.view.canConfirm.value, true)
  live.props.preview = { ...live.props.preview, stateDigest: 'digest-2' }
  await nextTick()
  assert.equal(live.view.acknowledged.value, false)
  assert.equal(live.view.realConfirmed.value, false)
  assert.equal(live.view.canConfirm.value, false)

  const unavailable = closePreviewResponse({
    createdAt: Date.now(), expiresAt: Date.now() + 60000,
    items: [{ ...closePreviewResponse().items[0], direction: 'UNKNOWN', closableVolume: null,
      managedPosition: null, reconciliationStatus: 'UNAVAILABLE' }],
  })
  const pending = closePreviewComponentFixture(false, unavailable)
  pending.view.acknowledged.value = true
  assert.equal(pending.view.needsReconcile.value, true)
  assert.equal(pending.view.canConfirm.value, true)
})

const settle = async () => {
  await Promise.resolve()
  await Promise.resolve()
  await Promise.resolve()
}

const orderItem = (overrides = {}) => ({
  sessionId: 's1', ownership: 'STRATEGY', instId: 'BTC-USDT-SWAP', clientOrderId: 'c', exchangeOrderId: 'e',
  direction: 'LONG', status: 'PARTTRADED', reduceOnly: false, price: 100, averageFillPrice: 100.5,
  volume: 2, traded: 1, createdAt: '2026-12-18T03:59:00Z', updatedAt: '2026-12-18T04:00:00Z',
  rejectReason: null, timeoutAt: null, reconcileState: 'MATCHED', events: [],
  ...overrides,
})

const ordersDataset = () => [
  orderItem({
    clientOrderId: 'c1', exchangeOrderId: 'e1', reconcileState: 'MATCHED',
    events: [{ at: '2026-12-18T04:00:00Z', status: 'PARTTRADED', source: 'EXCHANGE', message: '部分成交' }],
  }),
  orderItem({ sessionId: null, ownership: 'MANUAL', instId: 'ETH-USDT-SWAP', clientOrderId: '',
    exchangeOrderId: 'e2', direction: 'SHORT', status: 'TIMEOUT', price: 200, averageFillPrice: null,
    volume: 1, traded: 0, timeoutAt: '2026-12-18T04:00:00Z', reconcileState: 'PENDING' }),
  orderItem({ sessionId: 's2', ownership: 'STRATEGY', clientOrderId: 'c3', exchangeOrderId: null,
    direction: 'SHORT', status: 'REJECTED', price: 101, averageFillPrice: null, volume: 1, traded: 0,
    updatedAt: '2026-12-18T03:57:00Z', rejectReason: '保证金不足', reconcileState: 'REJECTED' }),
  orderItem({ sessionId: null, ownership: 'MANUAL', clientOrderId: 'c4', exchangeOrderId: 'e4',
    status: 'NEEDS_RECONCILIATION', price: 102, averageFillPrice: 102.5, volume: 1, traded: 0.5,
    updatedAt: '2026-12-18T03:56:00Z', reconcileState: 'PENDING_RECONCILIATION' }),
]

const largeOrdersDataset = () => [
  ...Array.from({ length: 100 }, (_, index) => orderItem({
    clientOrderId: `fill-${index}`, exchangeOrderId: `ex-${index}`, sessionId: `s-${index % 3}`,
    status: 'ALLTRADED', traded: 1, reconcileState: 'RESOLVED',
    updatedAt: new Date(Date.UTC(2026, 11, 18, 4, 0, 0) + (1000 - index) * 1000).toISOString(),
  })),
  orderItem({ clientOrderId: 'reject-101', exchangeOrderId: null, instId: 'ETH-USDT-SWAP',
    sessionId: 's-reject', status: 'REJECTED', traded: 0, rejectReason: '风控拒单',
    reconcileState: 'REJECTED', updatedAt: '2026-12-18T03:00:00Z' }),
]

function ordersFixture({ real = false, dataset = ordersDataset() } = {}) {
  let current = dataset
  let responder = null
  const requests = []
  const props = { real, canOperate: true, refreshToken: 0 }
  const componentSource = readFileSync(new URL('../src/components/QuantOrdersPanel.vue', import.meta.url), 'utf8')
  const source = componentSource
    .match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import[\s\S]*?from ['"][^'"]+['"]\s*$/gm, '')
  const defaultResponse = ({ params }) => {
    const limit = Number(params.limit) || 100
    const matched = current.filter(order =>
      (!params.instId || order.instId === params.instId)
      && (!params.status || order.status === params.status))
    const items = matched.slice(0, limit)
    return {
      environment: real ? 'REAL' : 'DEMO',
      at: '2026-12-18T04:00:00Z',
      items,
      matchedCount: matched.length,
      returnedCount: items.length,
      filteredTruncated: matched.length > items.length,
      possiblyTruncated: matched.length > items.length,
      pendingLimitReached: false,
      historyLimitReached: false,
    }
  }
  const record = (method, path, params) => {
    requests.push({ method, path, params: { ...(params || {}) } })
  }
  const context = {
    ref, computed, watch, AbortController, onMounted() {}, onBeforeUnmount() {},
    defineProps: () => props,
    instrumentVariants, isProcessingOrderStatus,
    paperAccountHeaders: () => ({}), isOrdersEnvelope,
    window: { setTimeout() { return 1 }, clearTimeout() {} },
    safetyOrderStatusLabels: {
      SIMULATED: '模拟请求', SUBMITTING: '提交中', UNKNOWN: '状态未知', NOTTRADED: '未成交',
      PARTTRADED: '部分成交', ALLTRADED: '已成交', CANCELLED: '已撤单', REJECTED: '已拒绝',
      TIMEOUT: '回执超时', NEEDS_RECONCILIATION: '待核对',
    },
    api: {
      get(path, config) {
        record('GET', path, config?.params)
        const request = { path, params: { ...(config?.params || {}) } }
        return Promise.resolve(responder ? responder(request) : { data: defaultResponse(request) })
      },
      post(path) { record('POST', path); throw new Error('unexpected write request') },
      put(path) { record('PUT', path); throw new Error('unexpected write request') },
      patch(path) { record('PATCH', path); throw new Error('unexpected write request') },
      delete(path) { record('DELETE', path); throw new Error('unexpected write request') },
    },
  }
  vm.createContext(context)
  vm.runInContext(`${source}
    globalThis.orders={load,payload,error,filterError,loading,visible,instFilter,statusFilter,counts,
      filteredTruncated,snapshotRangeNote,normalizedInst};`, context)
  return {
    view: context.orders, requests, props, source, componentSource,
    setDataset(value) { current = value },
    setResponder(value) { responder = value },
  }
}

test('orders panel exposes partial, rejected, timeout and manual orders and clears mismatched responses', async () => {
  const f = ordersFixture()
  await f.view.load()
  assert.equal(f.view.payload.value.items.length, 4)
  assert.equal(f.view.counts.value.processing, 1)
  assert.equal(f.view.counts.value.reconciliation, 1)
  assert.equal(f.view.counts.value.filled, 0)
  assert.equal(f.view.counts.value.timeout, 1)
  assert.equal(f.view.counts.value.rejected, 1)
  f.view.statusFilter.value = 'TIMEOUT'
  await settle()
  assert.deepEqual(f.requests.at(-1).params, { limit: 100, status: 'TIMEOUT' })
  assert.equal(f.view.visible.value.length, 1)
  assert.equal(f.view.visible.value[0].ownership, 'MANUAL')
  f.view.statusFilter.value = 'NEEDS_RECONCILIATION'
  await settle()
  assert.deepEqual(f.requests.at(-1).params, { limit: 100, status: 'NEEDS_RECONCILIATION' })
  assert.equal(f.view.visible.value.length, 1)
  assert.equal(f.view.visible.value[0].status, 'NEEDS_RECONCILIATION')
  f.setResponder(() => ({ data: { environment: 'REAL', at: Date.now(), items: [] } }))
  await f.view.load()
  assert.equal(f.view.payload.value, null)
  assert.match(f.view.error.value, /订单记录暂不可用/)
})

test('orders filters run before the 100-row limit, find the 101st rejected order and reload when cleared', async () => {
  const f = ordersFixture({ dataset: largeOrdersDataset() })
  await f.view.load()
  assert.equal(f.view.payload.value.items.length, 100)
  assert.equal(f.view.payload.value.matchedCount, 101)
  assert.equal(f.view.filteredTruncated.value, true)
  assert.equal(f.view.visible.value.some(order => order.clientOrderId === 'reject-101'), false)
  assert.deepEqual(f.requests.at(-1), { method: 'GET', path: '/quant/live/orders', params: { limit: 100 } })

  f.view.statusFilter.value = 'REJECTED'
  await settle()
  assert.deepEqual(f.requests.at(-1).params, { limit: 100, status: 'REJECTED' })
  assert.equal(f.view.visible.value.length, 1)
  assert.equal(f.view.visible.value[0].clientOrderId, 'reject-101')
  assert.equal(f.view.payload.value.matchedCount, 1)
  assert.equal(f.view.payload.value.possiblyTruncated, false)
  assert.equal(f.view.filteredTruncated.value, false)
  assert.equal(f.view.counts.value.rejected, 1)
  assert.equal(f.view.counts.value.filled, 0)

  f.view.instFilter.value = 'eth'
  await settle()
  assert.deepEqual(f.requests.at(-1).params, { limit: 100, instId: 'ETH-USDT-SWAP', status: 'REJECTED' })
  assert.equal(f.view.visible.value.length, 1)

  f.view.statusFilter.value = 'all'
  await settle()
  assert.deepEqual(f.requests.at(-1).params, { limit: 100, instId: 'ETH-USDT-SWAP' })
  assert.equal(f.view.visible.value.length, 1)

  f.view.instFilter.value = ''
  await settle()
  assert.deepEqual(f.requests.at(-1).params, { limit: 100 })
  assert.equal(f.view.payload.value.matchedCount, 101)
  assert.equal(f.view.visible.value.length, 100)
  assert.equal(f.view.filteredTruncated.value, true)

  const countBeforeInvalid = f.requests.length
  f.view.instFilter.value = 'SOL'
  await settle()
  assert.equal(f.requests.length, countBeforeInvalid)
  assert.equal(f.view.payload.value, null)
  assert.match(f.view.filterError.value, /合约标识无效/)
})

test('orders panel ignores stale responses after fast filter switches and never sends write requests', async () => {
  const f = ordersFixture({ dataset: largeOrdersDataset() })
  const pending = []
  f.setResponder(request => new Promise(resolve => pending.push({ ...request, resolve })))

  f.view.statusFilter.value = 'REJECTED'
  f.view.statusFilter.value = 'ALLTRADED'
  assert.equal(pending.length, 2)
  assert.deepEqual(pending[0].params, { limit: 100, status: 'REJECTED' })
  assert.deepEqual(pending[1].params, { limit: 100, status: 'ALLTRADED' })

  pending[1].resolve({ data: {
    environment: 'DEMO', at: '2026-12-18T04:00:00Z',
    items: [orderItem({ clientOrderId: 'newest', status: 'ALLTRADED', traded: 1, reconcileState: 'RESOLVED' })],
    matchedCount: 1, returnedCount: 1, filteredTruncated: false, possiblyTruncated: false,
  } })
  await settle()
  assert.equal(f.view.visible.value.length, 1)
  assert.equal(f.view.visible.value[0].clientOrderId, 'newest')
  assert.equal(f.view.loading.value, false)

  pending[0].resolve({ data: {
    environment: 'DEMO', at: '2026-12-18T04:00:00Z',
    items: [orderItem({ clientOrderId: 'stale-rejected', status: 'REJECTED' })],
    matchedCount: 1, returnedCount: 1, filteredTruncated: false, possiblyTruncated: false,
  } })
  await settle()
  assert.equal(f.view.visible.value.length, 1)
  assert.equal(f.view.visible.value[0].clientOrderId, 'newest')
  assert.equal(f.view.loading.value, false)
  assert.ok(f.requests.every(request => request.method === 'GET'))
  assert.ok(f.requests.every(request => request.path === '/quant/live/orders'))
  assert.doesNotMatch(f.source, /api\.(post|put|patch|delete)\s*\(/)
})

test('orders panel unifies submitting with processing counts while keeping rejected, reconciliation and filled separate', async () => {
  assert.equal(isProcessingOrderStatus('SUBMITTING'), true)
  assert.equal(isProcessingOrderStatus('UNKNOWN'), true)
  assert.equal(isProcessingOrderStatus('NOTTRADED'), true)
  assert.equal(isProcessingOrderStatus('PARTTRADED'), true)
  assert.equal(isProcessingOrderStatus('NEEDS_RECONCILIATION'), false)
  assert.equal(isProcessingOrderStatus('ALLTRADED'), false)
  const f = ordersFixture({ dataset: [
    orderItem({ clientOrderId: 'sub', status: 'SUBMITTING', traded: 0, reconcileState: 'PENDING_RECONCILIATION' }),
    orderItem({ clientOrderId: 'unk', status: 'UNKNOWN', traded: 0 }),
    orderItem({ clientOrderId: 'not', status: 'NOTTRADED', traded: 0 }),
    orderItem({ clientOrderId: 'part', status: 'PARTTRADED', traded: 0.5 }),
    orderItem({ clientOrderId: 'rec', status: 'NEEDS_RECONCILIATION', traded: 0.5 }),
    orderItem({ clientOrderId: 'rej', status: 'REJECTED', traded: 0 }),
    orderItem({ clientOrderId: 'fill', status: 'ALLTRADED', traded: 1 }),
    orderItem({ clientOrderId: 'to', status: 'TIMEOUT', traded: 0 }),
    orderItem({ clientOrderId: 'sim', status: 'SIMULATED', traded: 0 }),
  ] })
  await f.view.load()
  assert.equal(f.view.counts.value.processing, 4)
  assert.equal(f.view.counts.value.reconciliation, 1)
  assert.equal(f.view.counts.value.filled, 1)
  assert.equal(f.view.counts.value.rejected, 1)
  assert.equal(f.view.counts.value.timeout, 1)
  assert.equal(f.view.counts.value.simulated, 1)
  assert.match(f.componentSource, /处理中（含提交中）/)
  assert.match(f.componentSource, /待对账/)
  assert.match(f.componentSource, /已成交/)
})

test('orders panel reads demo and real endpoints separately and explains the queryable range and snapshot limits', async () => {
  const demo = ordersFixture()
  await demo.view.load()
  assert.equal(demo.requests.at(-1).path, '/quant/live/orders')
  assert.equal(demo.view.payload.value.environment, 'DEMO')
  assert.match(demo.componentSource, /查询范围/)
  assert.match(demo.componentSource, /最近 100 条历史委托/)
  assert.equal(demo.view.snapshotRangeNote.value, '')

  const real = ordersFixture({ real: true })
  await real.view.load()
  assert.equal(real.requests.at(-1).path, '/quant/real/orders')
  assert.equal(real.view.payload.value.environment, 'REAL')

  real.setResponder(() => ({ data: {
    environment: 'REAL', at: '2026-12-18T04:00:00Z', items: [orderItem()],
    matchedCount: 1, returnedCount: 1, filteredTruncated: false, possiblyTruncated: true,
    pendingLimitReached: true, historyLimitReached: true,
  } }))
  await real.view.load()
  assert.match(real.view.snapshotRangeNote.value, /当前挂单达到 100 条读取上限/)
  assert.match(real.view.snapshotRangeNote.value, /历史委托达到 100 条读取上限/)
  for (const f of [demo, real]) {
    assert.ok(f.requests.every(request => request.method === 'GET'))
    assert.doesNotMatch(f.source, /api\.(post|put|patch|delete)\s*\(/)
  }
})

function evidenceFixture() {
  const opening = {
    clientOrderId: 'c1', exchangeOrderId: 'e1', direction: 'LONG', status: 'ALLTRADED',
    volume: 1, traded: 1, reduceOnly: false, tradeIds: ['t1'], updatedAt: '2026-12-18T04:00:00Z',
  }
  const exit = {
    clientOrderId: 'c2', exchangeOrderId: 'e2', direction: 'SHORT', status: 'NOTTRADED',
    volume: 1, traded: 0, reduceOnly: true, tradeIds: [], updatedAt: '2026-12-18T04:00:01Z',
  }
  let response = {
    environment: 'DEMO',
    accountId: 'account-1',
    session: { sessionId: 's1', instId: 'BTC-USDT-SWAP', bar: '4H', status: 'STOPPED', updatedAt: '2026-12-18T04:00:00Z' },
    requestIds: ['c1'],
    orders: [opening, exit],
    trades: [{ tradeId: 't1', instId: 'BTC-USDT-SWAP', volume: 1, datetime: '2026-12-18T04:00:00Z' }],
    positions: [], exitOrders: [exit], bills: { complete: false }, complete: false, missing: ['账单尚未读取完整'],
    evidenceComplete: false, cycleComplete: false,
    evidenceIds: {
      requestIds: ['c1', 'c2'], orderIds: ['e1', 'e2'], tradeIds: ['t1'], billIds: [],
      exitOrderIds: ['e2'], exitTradeIds: [], fundingBillIds: [],
    },
    identity: { matched: true, mismatches: [] },
    positionCheck: { reconciled: false, attributedRemainingContracts: 1, exchangeNetContracts: 1 },
    closure: { complete: false, pending: ['EXIT_FILL_EVIDENCE_MISSING'] },
    funding: { status: 'MISSING', pnl: null, billCount: null, billIds: [] },
  }
  const source = readFileSync(new URL('../src/components/QuantExecutionEvidence.vue', import.meta.url), 'utf8')
    .match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import[\s\S]*?from ['"][^'"]+['"]\s*$/gm, '')
  const context = {
    ref, computed, watch, AbortController, onMounted() {}, onBeforeUnmount() {},
    defineProps: () => ({ real: false, canOperate: true, sessionId: 's1', refreshToken: 0 }),
    paperAccountHeaders: () => ({}), isEvidence,
    safetyOrderStatusLabels: { ALLTRADED: '已成交', NOTTRADED: '未成交' },
    api: { async get() { return { data: response } } },
  }
  vm.createContext(context)
  vm.runInContext(`${source}\nglobalThis.evidence={load,evidence,error,loading,billRows,orderRows,fundingSummary,evidenceLabel,cycleLabel};`, context)
  return { view: context.evidence, setResponse(value) { response = value } }
}

test('execution evidence keeps missing bill and order evidence explicit and clears bad sessions', async () => {
  const f = evidenceFixture()
  await f.view.load()
  assert.equal(f.view.evidence.value.complete, false)
  assert.deepEqual(f.view.evidence.value.missing, ['账单尚未读取完整'])
  assert.equal(f.view.billRows.value.find(([key]) => key === 'complete')[1], false)
  assert.equal(f.view.orderRows.value.length, 2)
  assert.deepEqual(f.view.orderRows.value.map(order => order.clientOrderId), ['c1', 'c2'])
  assert.equal(f.view.evidenceLabel.value, '待补齐')
  assert.equal(f.view.cycleLabel.value, '待闭环')
  assert.equal(f.view.fundingSummary.value.label, '缺失')
  const source = readFileSync(new URL('../src/components/QuantExecutionEvidence.vue', import.meta.url), 'utf8')
  assert.doesNotMatch(source, /\.\.\.evidence\.orders/)

  f.setResponse({
    ...f.view.evidence.value,
    funding: { status: 'NONE_OCCURRED', pnl: 0, billCount: 0, billIds: [] },
  })
  await f.view.load()
  assert.equal(f.view.fundingSummary.value.label, '明确未发生')
  assert.match(f.view.fundingSummary.value.detail, /0 笔 \/ 0 USDT/)

  f.setResponse({ ...f.view.evidence.value, session: { sessionId: 'other', instId: 'BTC-USDT-SWAP' } })
  await f.view.load()
  assert.equal(f.view.evidence.value, null)
  assert.match(f.view.error.value, /执行证据暂不可用/)
})
