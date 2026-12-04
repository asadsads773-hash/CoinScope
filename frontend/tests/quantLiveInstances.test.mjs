import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import { computed, nextTick, reactive, ref, watch } from 'vue'
import * as quantLive from '../src/utils/quantLive.js'
import * as quantBacktest from '../src/utils/quantBacktest.js'
import * as quantTuning from '../src/utils/quantTuning.js'
import * as quantSelection from '../src/utils/quantSelection.js'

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
  let serverState = { sessions, connection: { configured: true, connected: true, posMode: 'net_mode' },
    instruments: [instrument], exchange: { positions: [], trades: [] }, pollSeconds: 5 }
  const endpoint = real ? '/quant/real' : '/quant/live'
  if (real) Object.assign(serverState.connection, { environment: 'REAL', acctLv: '2', tradePermission: true })
  const requests = []
  const confirmations = []
  let confirm = false
  const options = ref([{ instId }])
  const marketResearch = ref(null)
  const context = vm.createContext({
    ref, reactive, computed, AbortController, ...quantLive, ...quantBacktest, ...quantTuning, ...quantSelection,
    useWatchlistPerpetuals: () => ({ options, status: ref(''), unavailable: ref(false), retry() {} }),
    useStrategyResearch: () => ({ data: marketResearch, loading: ref(false), error: ref('') }),
    useMarketStore: () => ({ watchlist: [] }), paperAccountHeaders: () => ({ 'X-Test-Account': 'test-only' }),
    useRoute: () => ({ query: selection ? quantSelection.quantSelectionQuery(selection) : {} }), defineProps: () => ({ real }),
    getCurrentUser: () => ({ canTrade: !guest, readOnly: guest, canTradeDemo: true }),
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
        const match = /^\/quant\/(live|real)\/sessions\/([^/]+)\/stop-and-close$/.exec(path)
        assert.ok(match && path.startsWith(`${endpoint}/`), 'must stop in the current in-memory environment')
        requests.push({ method: 'POST', path, body: { ...body } })
        const stoppedId = decodeURIComponent(match[2])
        serverState = { ...serverState, sessions: serverState.sessions.map(item => item.sessionId === stoppedId ? { ...item, status: 'STOPPED' } : item) }
        return { data: { sessionId: stoppedId, status: 'STOPPED' } }
      },
    },
  })
  vm.runInContext(`${source}\nglobalThis.view = {
    templates, templateLoading, templateError, liveState, form, parameters, starting, selectedId,
    sessions, activeSessions, selectedSessionId, session, sessionOrders, stoppingId,
    connectionHint, validation, canStart, startStrategy, stopStrategy, confirmFlatPosition, actionError, shortSessionId, instanceActionLabel, applyTuningPreset,
    marketMode, selectedMarket, presetStatus, markParametersEdited, restoreParameters, setupInstrumentOptions,
  }`, context, { filename: 'QuantStrategiesView.vue' })
  const view = context.view
  view.templates.value = [real ? { ...template, allowedBars: ['4H', '15m'] } : template]
  view.selectedId.value = template.id
  view.form.instId = instId
  view.templateLoading.value = false
  Object.assign(view.parameters, { fast_window: 10, slow_window: 20 })
  view.liveState.value = serverState
  return { view, requests, options, marketResearch, confirmations, acceptConfirmation() { confirm = true } }
}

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

test('real stop and close requires confirmation and uses the real endpoint', async () => {
  const active = running('fixture-real-active')
  const f = fixture([active], false, '', false, true)
  await f.view.stopStrategy(active)
  assert.match(f.confirmations[0], /真实持仓/)
  assert.deepEqual(f.requests, [])
  f.acceptConfirmation()
  await f.view.stopStrategy(active)
  assert.deepEqual(f.requests[0], { method: 'POST', path: '/quant/real/sessions/fixture-real-active/stop-and-close', body: { confirmReal: true } })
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
  assert.deepEqual(requests.map(({ method, path }) => [method, path]), [
    ['POST', '/quant/live/sessions/shared-demo-instance/stop-and-close'],
    ['GET', '/quant/live/state'],
  ])
  assert.equal(view.sessions.value[0].status, 'STOPPED')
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
  assert.deepEqual(requests, [
    { method: 'POST', path: '/quant/live/sessions/second/stop-and-close', body: {} },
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
  view.liveState.value.connection.posMode = 'long_short_mode'
  assert.equal(view.canStart.value, false)
  assert.match(view.connectionHint.value, /单向持仓/)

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
