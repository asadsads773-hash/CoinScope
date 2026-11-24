import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import { computed, reactive, ref, watch } from 'vue'
import * as quantLive from '../src/utils/quantLive.js'
import * as quantBacktest from '../src/utils/quantBacktest.js'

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

function fixture(sessions = [], observeOptions = false) {
  let serverState = { sessions, connection: { configured: true, connected: true, posMode: 'net_mode' },
    instruments: [instrument], exchange: { positions: [], trades: [] }, pollSeconds: 5 }
  const requests = []
  const options = ref([{ instId }])
  const context = vm.createContext({
    ref, reactive, computed, AbortController, ...quantLive, ...quantBacktest,
    useWatchlistPerpetuals: () => ({ options, status: ref(''), unavailable: ref(false), retry() {} }),
    useMarketStore: () => ({ watchlist: [] }), paperAccountHeaders: () => ({ 'X-Test-Account': 'test-only' }),
    getCurrentUser: () => ({ canTrade: true }),
    // The tests exercise the real computed state and actions. Browser polling and
    // lifecycle scheduling are disabled, and every API boundary stays in memory.
    watch: (source, callback, config) => { if (observeOptions && source === options) watch(source, callback, config) },
    onMounted() {}, onBeforeUnmount() {},
    window: { clearTimeout() {}, setTimeout() { return 1 } },
    document: { visibilityState: 'visible' },
    api: {
      async get(path) {
        assert.equal(path, '/quant/live/state')
        requests.push({ method: 'GET', path })
        return { data: serverState }
      },
      async post(path, body) {
        const match = /^\/quant\/live\/sessions\/([^/]+)\/stop$/.exec(path)
        assert.ok(match, 'only an in-memory stop action is allowed; no strategy creation or orders')
        requests.push({ method: 'POST', path, body: { ...body } })
        const stoppedId = decodeURIComponent(match[1])
        serverState = { ...serverState, sessions: serverState.sessions.map(item => item.sessionId === stoppedId ? { ...item, status: 'STOPPED' } : item) }
        return { data: { sessionId: stoppedId, status: 'STOPPED' } }
      },
    },
  })
  vm.runInContext(`${source}\nglobalThis.view = {
    templates, templateLoading, templateError, liveState, form, parameters, starting,
    sessions, activeSessions, selectedSessionId, session, sessionOrders, stoppingId,
    connectionHint, validation, canStart, stopStrategy, actionError, shortSessionId, instanceActionLabel,
  }`, context, { filename: 'QuantStrategiesView.vue' })
  const view = context.view
  view.templates.value = [template]
  view.form.instId = instId
  view.templateLoading.value = false
  Object.assign(view.parameters, { fast_window: 10, slow_window: 20 })
  view.liveState.value = serverState
  return { view, requests, options }
}

test('removing the selected favourite clears the form and does not stop a running instance', () => {
  const { view, requests, options } = fixture([running('instance-1')], true)
  assert.equal(view.canStart.value, true)
  options.value = [{ instId: 'SPY-USDT-SWAP' }]
  assert.equal(view.form.instId, '')
  assert.equal(view.canStart.value, false)
  assert.equal(view.activeSessions.value.length, 1)
  assert.deepEqual(requests, [])
})

test('one hundred running instances of the selected contract stay visible and do not prevent another instance', () => {
  const { view, requests } = fixture(Array.from({ length: 100 }, (_, index) => running(`instance-${index}`)))
  // Account net positions are aggregated across instances; they cannot determine
  // ownership or be used by the browser to reject another instance.
  view.liveState.value.exchange.positions = [{ instId, volume: 25 }]
  assert.equal(view.validation.value, '')
  assert.equal(view.connectionHint.value, '')
  assert.equal(view.canStart.value, true)
  assert.equal(view.sessions.value.length, 100)
  assert.equal(view.activeSessions.value.length, 100)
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
    { method: 'POST', path: '/quant/live/sessions/second/stop', body: {} },
    { method: 'GET', path: '/quant/live/state' },
  ])
  assert.equal(view.actionError.value, '')
  assert.equal(view.sessions.value.find(item => item.sessionId === 'first').status, 'RUNNING')
  assert.equal(view.sessions.value.find(item => item.sessionId === 'second').status, 'STOPPED')
  assert.equal(view.selectedSessionId.value, 'second')
  assert.equal(view.stoppingId.value, '')
  assert.equal(view.canStart.value, true)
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
  const { view, requests } = fixture([running('existing')])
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
