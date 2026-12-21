import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import { computed, nextTick, reactive, ref, watch } from 'vue'
import * as quantLive from '../src/utils/quantLive.js'
import * as quantBacktest from '../src/utils/quantBacktest.js'
import * as quantTuning from '../src/utils/quantTuning.js'
import * as quantSelection from '../src/utils/quantSelection.js'
import * as phaseThree from '../src/utils/phaseThree.js'
import * as strategyLifecycle from '../src/utils/strategyLifecycle.js'

const source = readFileSync(new URL('../src/views/QuantStrategiesView.vue', import.meta.url), 'utf8')
  .match(/<script setup>([\s\S]*?)<\/script>/)[1]
  .replace(/^import .*$/gm, '')
const instId = 'BTC-USDT-SWAP'
const template = { id: 'double-ma', name: '双均线', allowedBars: ['15m'], parameters: [
  { key: 'fast_window', type: 'integer', min: 2, max: 98, default: 10 },
  { key: 'slow_window', type: 'integer', min: 3, max: 99, default: 20 },
] }
const instrument = { instId, minSz: 0.01, lotSz: 0.01, tickSz: 0.1, state: 'live', settleCcy: 'USDT' }
const running = sessionId => ({ sessionId, templateId: template.id, strategyName: template.name,
  instId, bar: '15m', status: 'RUNNING', orders: [{ orderId: `order-${sessionId}`, createdAt: '2026-10-18T04:00:00Z' }] })

function fixture(sessions = [], observeOptions = false, selection = null, guest = false, real = false) {
  let serverState = { sessions, connection: { configured: true, connected: true, environment: 'DEMO', posMode: 'net_mode' },
    instruments: [instrument], exchange: { positions: [], trades: [] }, pollSeconds: 5 }
  const endpoint = real ? '/quant/real' : '/quant/live'
  if (real) Object.assign(serverState.connection, { environment: 'REAL', acctLv: '2', tradePermission: true })
  const requests = []
  const confirmations = []
  let confirm = false
  const options = ref([{ instId }])
  const marketResearch = ref(null)
  const context = vm.createContext({
    ref, reactive, computed, AbortController, ...quantLive, ...quantBacktest, ...quantTuning, ...quantSelection, ...phaseThree, ...strategyLifecycle,
    useWatchlistPerpetuals: () => ({ options, status: ref(''), unavailable: ref(false), retry() {} }),
    useStrategyResearch: () => ({ data: marketResearch, loading: ref(false), error: ref('') }),
    useMarketStore: () => ({ watchlist: [] }), paperAccountHeaders: () => ({ 'X-Test-Account': 'test-only' }),
    useRoute: () => ({ query: selection ? quantSelection.quantSelectionQuery(selection) : {} }), defineProps: () => ({ real }),
    getCurrentUser: () => ({ accountId: 'account-1', canTrade: !guest, readOnly: guest, canTradeDemo: true }),
    // The tests exercise the real computed state and actions. Browser polling and
    // lifecycle scheduling are disabled, and every API boundary stays in memory.
    watch: (source, callback, config) => {
      if (Array.isArray(source) && source.includes(options) && !observeOptions) return
      if (typeof source !== 'function') return watch(source, callback, config)
    },
    onMounted() {}, onBeforeUnmount() {},
    window: { clearTimeout() {}, setTimeout() { return 1 }, confirm(text) { confirmations.push(text); return confirm } },
    document: { visibilityState: 'visible' },
    api: {
      async get(path) {
        assert.equal(path, `${endpoint}/state`)
        requests.push({ method: 'GET', path })
        return { data: serverState }
      },
      async post(path, body) {
        if (real && path === `${endpoint}/sessions`) {
          requests.push({ method: 'POST', path, body: { ...body } })
          return { data: { sessionId: 'fixture-real-created', status: 'RUNNING' } }
        }
        if (path === '/quant/live/reconciliation/XAU-USDT-SWAP/confirm-flat') {
          requests.push({ method: 'POST', path, body: { ...body } })
          return { data: { message: '空仓已确认。' } }
        }
        if (path === `${endpoint}/sessions/close-batch/preview`) {
          const sessionIds = [...body.sessionIds]
          requests.push({ method: 'POST', path, body: { ...body, sessionIds } })
          const now = Date.now()
          const items = sessionIds.map(sessionId => {
            const current = serverState.sessions.find(item => item.sessionId === sessionId) || running(sessionId)
            const managed = Number(current.reconciliation?.sessionManagedNetContracts || 0)
            return { sessionId, strategyName: current.strategyName || template.name, instId: current.instId || instId,
              bar: current.bar || '15m', status: current.status || 'RUNNING',
              direction: managed > 0 ? 'LONG' : managed < 0 ? 'SHORT' : 'FLAT', reduceOnly: true,
              managedPosition: managed, closableVolume: Math.abs(managed),
              reconciliationStatus: current.reconciliation?.status || 'MATCHED',
              orders: [], reduceOnlyOrders: [], excluded: false, reason: null }
          })
          return { data: { scope: sessionIds.length === 1 ? 'SINGLE' : 'BATCH',
            previewId: `fixture-preview-${requests.length}`, environment: real ? 'REAL' : 'DEMO',
            accountId: 'account-1', createdAt: now, expiresAt: now + 120000, stateDigest: 'fixture-digest',
            selected: sessionIds, items, manualOrdersExcluded: [], manualPositionsExcluded: [] } }
        }
        if (path === `${endpoint}/sessions/close-batch`) {
          const sessionIds = [...body.sessionIds]
          requests.push({ method: 'POST', path, body: { ...body, sessionIds } })
          serverState = { ...serverState, sessions: serverState.sessions.map(item =>
            sessionIds.includes(item.sessionId) ? { ...item, status: 'STOPPED' } : item) }
          return { data: { previewId: body.previewId, environment: real ? 'REAL' : 'DEMO', at: Date.now(),
            accepted: sessionIds.map(sessionId => ({ sessionId, orderId: `fixture-close-${sessionId}`, fillStatus: 'PENDING' })),
            filled: [], unconfirmed: [], rejected: [], complete: true,
            items: sessionIds.map(sessionId => ({ sessionId, status: 'ACCEPTED', direction: 'FLAT', reduceOnly: true,
              closableVolume: 0, filledVolume: 0, fillStatus: 'PENDING', pendingReconcile: false,
              orderId: `fixture-close-${sessionId}`, reason: null })) } }
        }
        assert.fail(`unexpected POST ${path}`)
      },
    },
  })
  vm.runInContext(`${source}\nglobalThis.view = {
    templates, templateLoading, templateError, liveState, form, parameters, starting, selectedId,
    sessions, activeSessions, selectedSessionId, session, sessionOrders, stoppingId, closeBatch, canCloseBatch,
    connectionHint, validation, canStart, startStrategy, stopStrategy, confirmFlatPosition, actionError, feedback, shortSessionId, instanceActionLabel, applyTuningPreset,
    marketMode, selectedMarket, presetStatus, markParametersEdited, restoreParameters, setupInstrumentOptions,
    closePreview, closeResult, confirmCloseBatch, cancelCloseReview, safetyState,
    lifecycleVersions, lifecycleReady, lifecycleLoading, lifecycleError, lifecycleRequired,
    observingLifecycleVersions, selectedLifecycleVersion, loadLifecycleVersions,
  }`, context, { filename: 'QuantStrategiesView.vue' })
  const view = context.view
  view.templates.value = [real ? { ...template, allowedBars: ['4H', '15m'] } : template]
  view.selectedId.value = template.id
  view.form.instId = instId
  view.templateLoading.value = false
  Object.assign(view.parameters, { fast_window: 10, slow_window: 20 })
  view.liveState.value = serverState
  return { view, requests, options, marketResearch, api: context.api, confirmations, acceptConfirmation() { confirm = true } }
}

test('one-click close previews real scope, then submits once and reports partial rejection', async () => {
  const items = [running('a'), running('b'), { ...running('c'), status: 'FLATTENING' },
    { ...running('d'), status: 'STOPPED', reconciliation: { sessionManagedNetContracts: -1 } }]
  const { view, api } = fixture(items, false, null, false, true)
  let previews = 0, posts = 0
  api.post = async (path, body) => {
    if (path === '/quant/real/sessions/close-batch/preview') {
      previews++
      assert.deepEqual([...body.sessionIds], ['a','b','d'])
      return { data: {
        scope: 'BATCH', selected: ['a','b','d'],
        previewId: 'preview-1', expiresAt: new Date(Date.now() + 120000).toISOString(), stateDigest: 'digest-1',
        environment: 'REAL', accountId: 'account-1', createdAt: new Date().toISOString(),
        items: ['a','b','d'].map(sessionId => ({ sessionId, strategyName: template.name, instId, bar: '15m',
          status: sessionId === 'd' ? 'STOPPED' : 'RUNNING', managedPosition: sessionId === 'd' ? -1 : 0,
          direction: sessionId === 'd' ? 'SHORT' : 'FLAT', reduceOnly: true, reconciliationStatus: 'MATCHED',
          closableVolume: sessionId === 'd' ? 1 : 0, orders: [], reduceOnlyOrders: [], excluded: false, reason: null })),
        manualOrdersExcluded: [], manualPositionsExcluded: [],
      } }
    }
    posts++
    assert.equal(path, '/quant/real/sessions/close-batch')
    assert.deepEqual([...body.sessionIds], ['a','b','d'])
    assert.equal(body.previewId, 'preview-1')
    assert.equal(body.confirmReal && body.confirmClose, true)
    return { data: { environment: 'REAL', complete: false,
      accepted: [{ sessionId: 'a' }, { sessionId: 'd' }],
      filled: [{ sessionId: 'a', filledVolume: 0.5, fillStatus: 'PARTIAL' }], rejected: [],
      unconfirmed: [{ sessionId: 'b', reason: '持仓不一致' }],
      items: [
        { sessionId: 'a', status: 'ACCEPTED', direction: 'FLAT', reduceOnly: true, closableVolume: 0,
          filledVolume: 0.5, fillStatus: 'PARTIAL', pendingReconcile: false, orderId: 'close-a' },
        { sessionId: 'b', status: 'UNCONFIRMED', direction: 'FLAT', reduceOnly: true, closableVolume: 0,
          filledVolume: 0, fillStatus: 'UNKNOWN', pendingReconcile: true, reason: '持仓不一致' },
        { sessionId: 'd', status: 'ACCEPTED', direction: 'SHORT', reduceOnly: true, closableVolume: 1,
          filledVolume: 0, fillStatus: 'PENDING', pendingReconcile: false, orderId: 'close-d' },
      ] } }
  }
  await view.closeBatch()
  assert.equal(previews, 1)
  assert.equal(posts, 0)
  assert.equal(view.closePreview.value.previewId, 'preview-1')
  await Promise.all([view.confirmCloseBatch(), view.confirmCloseBatch()])
  assert.equal(posts, 1)
  assert.match(view.actionError.value, /持仓不一致/)
  assert.match(view.actionError.value, /已核实成交 1 项/)
  assert.equal(view.closeResult.value.items.length, 3)
})

test('confirmed start renders before a slow account refresh and prevents duplicate submission', async () => {
  const { view, api } = fixture()
  await nextTick()
  let release, posts = 0
  api.get = () => new Promise(resolve => { release = resolve })
  api.post = async () => { posts++; return { data: running('new-session') } }
  assert.equal(view.canStart.value, true)
  const first = view.startStrategy()
  await view.startStrategy()
  await first
  assert.equal(view.starting.value, false)
  assert.equal(view.session.value.sessionId, 'new-session')
  assert.equal(view.canStart.value, false)
  assert.equal(posts, 1)
  release({ data: view.liveState.value })
})

test('an incomplete start receipt is never reported as a running strategy', async () => {
  const { view, api } = fixture()
  await nextTick()
  api.post = async () => ({ data: { sessionId: 'incomplete' } })
  await view.startStrategy()
  assert.match(view.actionError.value, /回执不完整/)
  assert.equal(view.sessions.value.length, 0)
})

test('real workbench keeps manual confirmation and sends the selected template and edited parameters', async () => {
  const f = fixture([], true, { templateId: template.id, instId, bar: '4H', parameters: { fast_window: 20, slow_window: 99 } }, false, true)
  await nextTick()
  assert.equal(f.view.form.bar, '4H')
  assert.equal(f.view.form.unitNotionalUsdt, '')
  f.view.templates.value.push({ ...template, id: 'ema-cross', name: 'EMA 双均线', allowedBars: ['4H'] })
  f.view.selectedId.value = 'ema-cross'
  f.view.parameters.fast_window = 8
  f.view.parameters.slow_window = 25
  f.view.markParametersEdited()
  f.view.form.unitNotionalUsdt = 100
  f.view.form.leverage = 1
  assert.equal(f.view.canStart.value, true)
  await f.view.startStrategy()
  assert.match(f.confirmations[0], /实盘策略/)
  assert.deepEqual(f.requests, [])
  f.acceptConfirmation()
  await f.view.startStrategy()
  assert.deepEqual(JSON.parse(JSON.stringify(f.requests[0])), { method: 'POST', path: '/quant/real/sessions',
    body: { templateId: 'ema-cross', instId, bar: '4H', unitNotionalUsdt: 100, priceTick: 0.1, leverage: 1,
      parameters: { fast_window: 8, slow_window: 25 }, confirmReal: true } })
  assert.ok(f.requests.every(request => request.path.startsWith('/quant/real/')))
})

test('real stop and close uses the shared single-element preview and real confirmation', async () => {
  const active = running('fixture-real-active')
  const f = fixture([active], false, '', false, true)
  await f.view.stopStrategy(active)
  assert.equal(f.requests.length, 1)
  assert.equal(f.requests[0].path, '/quant/real/sessions/close-batch/preview')
  assert.deepEqual([...f.requests[0].body.sessionIds], ['fixture-real-active'])
  assert.equal(f.view.closePreview.value.scope, 'SINGLE')
  assert.equal(f.view.closePreview.value.environment, 'REAL')
  await f.view.confirmCloseBatch()
  assert.equal(f.requests[1].path, '/quant/real/sessions/close-batch')
  assert.equal(f.requests[1].body.confirmReal, true)
  assert.equal(f.requests[1].body.confirmClose, true)
  assert.ok(f.requests.every(request => !request.path.endsWith('/stop-and-close')))
  assert.equal(f.view.sessions.value[0].status, 'STOPPED')
})

test('flat confirmation in the instance panel targets its own contract, not the form selection', async () => {
  const stopped = { ...running('external-flat'), instId: 'XAU-USDT-SWAP', status: 'STOPPED',
    reconciliation: { status: 'EXTERNAL_CHANGE', actualNetContracts: 0, managedNetContracts: -2,
      differenceContracts: 2, exchangeFlat: true, canConfirmFlat: true, checkedAt: '2026-11-25T03:00:00Z' } }
  const { view, requests } = fixture([stopped])
  assert.equal(view.form.instId, 'BTC-USDT-SWAP')
  await view.confirmFlatPosition({ ...stopped, reconciliation: { ...stopped.reconciliation, canConfirmFlat: false } })
  assert.equal(requests.length, 0)
  await view.confirmFlatPosition(stopped)
  assert.equal(requests[0].path, '/quant/live/reconciliation/XAU-USDT-SWAP/confirm-flat')
})

test('a guest with demo permission can stop an instance in the shared demo view', async () => {
  const active = running('shared-demo-instance')
  const { view, requests } = fixture([active], false, '', true)
  await view.stopStrategy(active)
  assert.equal(view.closePreview.value.scope, 'SINGLE')
  await view.confirmCloseBatch()
  assert.deepEqual(requests.map(({ method, path }) => [method, path]), [
    ['POST', '/quant/live/sessions/close-batch/preview'],
    ['POST', '/quant/live/sessions/close-batch'],
    ['GET', '/quant/live/state'],
  ])
  assert.equal(view.sessions.value[0].status, 'STOPPED')
})

test('both close entries cancel without confirmation and keep manual-order exclusions in the preview', async () => {
  const active = running('manual-exclusion')
  const { view, api, requests } = fixture([active])
  const originalPost = api.post
  api.post = async (path, body, config) => {
    const response = await originalPost(path, body, config)
    if (path.endsWith('/sessions/close-batch/preview')) {
      response.data.manualOrdersExcluded = [{ instId: 'ETH-USDT-SWAP', clientOrderId: 'manual-1', status: 'NOTTRADED',
        direction: 'LONG', volume: 1, traded: 0 }]
    }
    return response
  }

  await view.closeBatch()
  assert.equal(view.closePreview.value.manualOrdersExcluded.length, 1)
  view.cancelCloseReview()
  assert.equal(view.closePreview.value, null)
  assert.equal(requests.filter(item => item.path.endsWith('/sessions/close-batch')).length, 0)

  await view.stopStrategy(active)
  assert.equal(view.closePreview.value.scope, 'SINGLE')
  assert.equal(view.closePreview.value.manualOrdersExcluded.length, 1)
  view.cancelCloseReview()
  assert.equal(view.closePreview.value, null)
  assert.equal(view.closeResult.value, null)
  assert.equal(requests.filter(item => item.path.endsWith('/sessions/close-batch')).length, 0)
})

test('a research selection fills the current parameters without starting trading', async () => {
  const preset = { templateId: 'dual-thrust', instId: 'XAU-USDT-SWAP', bar: '15m',
    parameters: { k1: 0.35, k2: 0.55, fixed_size: 1 } }
  const { view, requests } = fixture([], true, preset)
  view.templateLoading.value = true
  await nextTick()
  view.templates.value = [{ id: preset.templateId, allowedBars: ['15m'],
    parameters: Object.keys(preset.parameters).map(key => ({ key, default: 0.5 })) }]
  view.templateLoading.value = false
  await nextTick()
  assert.equal(view.selectedId.value, preset.templateId)
  assert.equal(view.form.instId, preset.instId)
  assert.equal(view.form.bar, preset.bar)
  assert.deepEqual({ ...view.parameters }, preset.parameters)
  assert.ok(view.setupInstrumentOptions.value.some(item => item.instId === preset.instId))
  assert.match(view.presetStatus.value, /已填入本次复测参数/)
  assert.equal(view.form.leverage, '')
  assert.equal(requests.length, 0)
})

test('applying the BTC 4H preset selects EMA 20/100 without submitting a strategy', () => {
  const { view, requests } = fixture()
  view.form.bar = '4H'
  view.templates.value.push({ ...template, id: 'ema-cross', allowedBars: ['15m', '4H'],
    parameters: [template.parameters[0], { ...template.parameters[1], max: 120 }] })
  view.applyTuningPreset()
  assert.equal(view.selectedId.value, 'ema-cross')
  assert.deepEqual({ ...view.parameters }, { fast_window: 20, slow_window: 100 })
  assert.equal(view.form.unitNotionalUsdt, 100)
  assert.deepEqual(requests, [])
})

test('compatible defaults follow the contract and period, and ADX changes preserve a hand edit', async () => {
  const { view, marketResearch, requests } = fixture()
  view.templates.value.push({ ...template, id: 'supertrend', allowedBars: ['15m', '4H'], parameters: [
    { key: 'atr_window', type: 'integer', min: 2, max: 100, default: 10 },
    { key: 'atr_multiplier', type: 'number', min: 0.1, max: 10, default: 3 },
  ] })
  view.selectedId.value = 'supertrend'
  assert.equal(view.parameters.atr_multiplier, 3.2)
  view.form.bar = '4H'
  assert.deepEqual({ ...view.parameters }, { atr_window: 14, atr_multiplier: 3.5 })
  marketResearch.value = { regime: { adx: 26 } }
  await nextTick()
  assert.equal(view.selectedMarket.value, 'trend')
  assert.match(view.presetStatus.value, /单边趋势预设/)
  view.parameters.atr_multiplier = 4.1
  view.markParametersEdited()
  marketResearch.value = { regime: { adx: 16 } }
  await nextTick()
  assert.equal(view.selectedMarket.value, 'range')
  assert.equal(view.parameters.atr_multiplier, 4.1)
  view.restoreParameters()
  assert.deepEqual({ ...view.parameters }, { atr_window: 10, atr_multiplier: 3 })
  view.marketMode.value = 'trend'
  assert.deepEqual({ ...view.parameters }, { atr_window: 14, atr_multiplier: 3.5 })
  assert.deepEqual(requests, [])
})

test('removing the selected favourite clears the form and does not stop a running instance', () => {
  const { view, requests, options } = fixture([running('instance-1')], true)
  assert.match(view.connectionHint.value, /已有同一模板的模拟实例/)
  options.value = [{ instId: 'SPY-USDT-SWAP' }]
  assert.equal(view.form.instId, '')
  assert.equal(view.canStart.value, false)
  assert.equal(view.activeSessions.value.length, 1)
  assert.deepEqual(requests, [])
})

test('legacy parallel instances remain visible and block only the same demo template and period', () => {
  const { view, requests } = fixture(Array.from({ length: 100 }, (_, index) => running(`instance-${index}`)))
  view.liveState.value.exchange.positions = [{ instId, volume: 25 }]
  assert.equal(view.validation.value, '')
  assert.match(view.connectionHint.value, /已有同一模板的模拟实例/)
  assert.equal(view.canStart.value, false)
  assert.equal(view.sessions.value.length, 100)
  assert.equal(view.activeSessions.value.length, 100)
  view.templates.value.push({ ...template, id: 'ema-cross' })
  view.selectedId.value = 'ema-cross'
  assert.equal(view.connectionHint.value, '')
  view.selectedSessionId.value = 'instance-99'
  assert.equal(view.session.value.sessionId, 'instance-99')
  assert.equal(requests.length, 0)
})

test('instances of the same template and contract can be selected and stopped individually', async () => {
  const { view, requests } = fixture([running('first'), running('second')])
  view.selectedSessionId.value = 'first'
  assert.equal(view.session.value.sessionId, 'first')
  assert.equal(view.sessionOrders.value[0].orderId, 'order-first')
  view.selectedSessionId.value = 'second'
  assert.equal(view.session.value.sessionId, 'second')
  assert.equal(view.sessionOrders.value[0].orderId, 'order-second')

  await view.stopStrategy(view.session.value)
  assert.deepEqual([...view.closePreview.value.selected], ['second'])
  assert.equal(view.closePreview.value.scope, 'SINGLE')
  await view.confirmCloseBatch()
  assert.deepEqual(requests, [
    { method: 'POST', path: '/quant/live/sessions/close-batch/preview', body: { sessionIds: ['second'] } },
    { method: 'POST', path: '/quant/live/sessions/close-batch', body: {
      previewId: 'fixture-preview-1', sessionIds: ['second'], confirmClose: true, confirmReal: false } },
    { method: 'GET', path: '/quant/live/state' },
  ])
  assert.equal(view.actionError.value, '')
  assert.equal(view.sessions.value.find(item => item.sessionId === 'first').status, 'RUNNING')
  assert.equal(view.sessions.value.find(item => item.sessionId === 'second').status, 'STOPPED')
  assert.equal(view.selectedSessionId.value, 'second')
  assert.equal(view.stoppingId.value, '')
  assert.equal(view.canStart.value, false)
})

test('same-template instances expose their IDs in distinct selection and stop labels', () => {
  const firstId = 'ab12cd34-1111-4444-8888-123456789001'
  const secondId = 'ab12cd34-2222-4444-8888-123456789002'
  const first = running(firstId), second = running(secondId)
  const { view } = fixture([first, second])
  assert.notEqual(view.shortSessionId(firstId), view.shortSessionId(secondId))
  assert.equal(view.shortSessionId('short-id'), 'short-id')
  assert.match(view.instanceActionLabel('选择', first), new RegExp(firstId))
  assert.match(view.instanceActionLabel('选择', second), new RegExp(secondId))
  assert.notEqual(view.instanceActionLabel('选择', first), view.instanceActionLabel('选择', second))
  view.selectedSessionId.value = secondId
  assert.match(view.instanceActionLabel('停止', view.session.value), new RegExp(secondId))
})

test('connection, net mode, parameter and USDT amount checks still prevent invalid starts', () => {
  const { view, requests } = fixture()
  assert.equal(view.canStart.value, true)
  view.liveState.value.connection.connected = false
  assert.equal(view.canStart.value, false)
  assert.match(view.connectionHint.value, /尚未连接/)

  view.liveState.value.connection.connected = true
  view.liveState.value.connection.posMode = 'unknown'
  assert.equal(view.canStart.value, false)
  assert.match(view.connectionHint.value, /单向持仓/)
  view.liveState.value.connection.posMode = 'long_short_mode'
  assert.equal(view.canStart.value, true)
  const live = fixture([],false,null,false,true).view
  live.liveState.value.connection.posMode = 'long_short_mode'
  assert.match(live.connectionHint.value,/单向持仓/)

  view.liveState.value.connection.posMode = 'net_mode'
  view.parameters.fast_window = 30
  assert.equal(view.canStart.value, false)
  assert.match(view.validation.value, /快均线周期/)

  view.parameters.fast_window = 10
  view.form.unitNotionalUsdt = 100000001
  assert.equal(view.canStart.value, false)
  assert.match(view.validation.value, /USDT/)
  view.form.unitNotionalUsdt = 100
  assert.equal(view.canStart.value, true)
  view.starting.value = true
  assert.equal(view.canStart.value, false)
  assert.equal(requests.length, 0)
})

test('unknown risk or active protection blocks new starts while stop and close remain available', async () => {
  const active = running('safety-active')
  const { view, requests } = fixture([active])
  view.safetyState.value = { loaded: true, newRiskAllowed: false, protection: { active: false }, risk: null }
  assert.equal(view.canStart.value, false)
  assert.match(view.connectionHint.value, /风险监控存在未知或阻断项/)
  assert.equal(view.canCloseBatch.value, true)
  await view.stopStrategy(active)
  assert.equal(requests[0].path, '/quant/live/sessions/close-batch/preview')
  await view.confirmCloseBatch()
  assert.equal(view.sessions.value[0].status, 'STOPPED')

  const second = fixture([running('protected-active')])
  second.view.safetyState.value = { loaded: true, newRiskAllowed: true,
    protection: { active: true, reason: '行情断线' }, risk: null }
  assert.equal(second.view.canStart.value, false)
  assert.match(second.view.connectionHint.value, /紧急风险保护已启用/)
  assert.equal(second.view.canCloseBatch.value, true)
  const healthy = fixture([])
  healthy.view.safetyState.value = { loaded: true, newRiskAllowed: true,
    protection: { active: false }, risk: { protection: { active: false } } }
  assert.equal(healthy.view.canStart.value, true)
})

test('demo start requires an observing frozen version and reports its binding result', async () => {
  const f = fixture()
  await nextTick()
  const version = {
    versionId: '11111111-1111-4111-8111-111111111111',
    templateId: template.id, instId, bar: '15m', displayName: '双均线 v1', versionNo: 1,
    contentDigest: 'a'.repeat(64), strategyDigest: 'b'.repeat(64), admissionDigest: 'c'.repeat(64),
    lifecycle: { state: 'OBSERVING', revision: 2, allowedTargets: ['PAUSED'], newRiskAllowed: true },
  }
  f.view.lifecycleVersions.value = [version]
  f.view.lifecycleReady.value = true
  assert.match(f.view.connectionHint.value, /请选择处于“模拟观察”/)
  assert.equal(f.view.canStart.value, false)
  f.view.form.lifecycleVersionId = version.versionId
  assert.equal(f.view.canStart.value, true)
  let posted
  f.api.post = async (path, body) => {
    posted = { path, body: { ...body } }
    return { data: { ...running('managed-session'), lifecycleVersionId: version.versionId,
      lifecycleBindingStatus: 'BOUND', lifecycleManagementClass: 'MANAGED',
      lifecycleBindingDigest: 'd'.repeat(64), lifecycleEffectiveRevision: 2,
      lifecycleGateMessage: '冻结版本绑定已校验，允许新增模拟风险。' } }
  }
  await f.view.startStrategy()
  assert.equal(posted.path, '/quant/live/sessions')
  assert.equal(posted.body.lifecycleVersionId, version.versionId)
  assert.match(f.view.feedback.value, /冻结版本 11111111-1111-4111-8111-111111111111/)
  assert.match(f.view.feedback.value, /绑定 BOUND/)

  const real = fixture([], false, null, false, true)
  await nextTick()
  real.view.form.leverage = 1
  real.view.form.unitNotionalUsdt = 100
  real.acceptConfirmation()
  await real.view.startStrategy()
  assert.ok(real.requests[0].body)
  assert.equal(Object.hasOwn(real.requests[0].body, 'lifecycleVersionId'), false)
})
