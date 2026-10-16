import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import { ref } from 'vue'
import { liquidationSocketUrl, LIQUIDATION_WINDOW_MS, mergeLiquidations, parseLiquidations } from '../src/utils/liquidations.js'

const btc = 'BTC-USDT-SWAP'
const eth = 'ETH-USDT-SWAP'
const now = Date.now()
const detail = (overrides = {}) => ({ side: 'sell', posSide: 'long', sz: '12.5', bkPx: '61000.125', ts: String(now - 1000), ...overrides })
const message = (details = [detail()], instId = btc) => ({ arg: { channel: 'liquidation-orders', instType: 'SWAP' }, data: [{ instId, instType: 'SWAP', details }] })

test('sample parsing keeps venue contract units and liquidation mark price without estimating totals', () => {
  const [row] = parseLiquidations(message(), btc, now)
  assert.equal(row.contracts, 12.5)
  assert.equal(row.markPrice, 61000.125)
  assert.equal(row.liquidatedSide, 'long')
  assert.equal(row.updatedAt, new Date(now - 1000).toISOString())
  assert.equal(row.usdTotal, undefined)
  assert.equal(parseLiquidations(message(), eth, now).length, 0)
  assert.equal(parseLiquidations({ ...message(), arg: { channel: 'orders', instType: 'SWAP' } }, btc, now).length, 0)
})

test('net position liquidation direction comes from the close side; hedge side stays explicit', () => {
  assert.equal(parseLiquidations(message([detail({ posSide: 'net', side: 'buy' })]), btc, now)[0].liquidatedSide, 'short')
  assert.equal(parseLiquidations(message([detail({ posSide: 'net', side: 'sell' })]), btc, now)[0].liquidatedSide, 'long')
  assert.equal(parseLiquidations(message([detail({ posSide: 'short', side: 'buy' })]), btc, now)[0].liquidatedSide, 'short')
})

test('bad values, wrong instrument types and unreasonable event times are excluded', () => {
  for (const override of [{ sz: '' }, { sz: null }, { sz: -1 }, { sz: 'Infinity' }, { bkPx: false }, { bkPx: 'NaN' }, { bkPx: 0 }, { ts: now + 5001 }, { ts: now - LIQUIDATION_WINDOW_MS - 1 }, { ts: 'junk' }, { ts: now + 0.5 }, { side: 'other' }, { posSide: '' }]) {
    assert.equal(parseLiquidations(message([detail(override)]), btc, now).length, 0, JSON.stringify(override))
  }
  const data = message()
  data.data[0].instType = 'FUTURES'
  assert.equal(parseLiquidations(data, btc, now).length, 0)
})

test('out-of-order samples are sorted, repeated pushes deduplicated and memory stays bounded', () => {
  const older = parseLiquidations(message([detail({ ts: now - 2000 })]), btc, now)
  const newer = parseLiquidations(message(), btc, now)
  assert.equal(mergeLiquidations(newer, [...older, ...newer], now).length, 2)
  assert.equal(mergeLiquidations(newer, older, now)[0].timestamp, now - 1000)
  const hundred = parseLiquidations(message(Array.from({ length: 100 }, (_, i) => detail({ ts: now - i }))), btc, now)
  assert.equal(mergeLiquidations([], hundred, now).length, 50)
  assert.equal(mergeLiquidations(newer, [], now + LIQUIDATION_WINDOW_MS).length, 0)
})

test('public websocket uses existing same-origin proxy and follows HTTPS', () => {
  assert.equal(liquidationSocketUrl('/okx-ws/ws/v5/public', { protocol: 'http:', host: 'localhost:5173' }), 'ws://localhost:5173/okx-ws/ws/v5/public')
  assert.equal(liquidationSocketUrl('/okx-ws/ws/v5/public', { protocol: 'https:', host: 'coinscope.test' }), 'wss://coinscope.test/okx-ws/ws/v5/public')
  assert.equal(liquidationSocketUrl('wss://ws.okx.com/ws/v5/public', {}), 'wss://ws.okx.com/ws/v5/public')
})

const filename = new URL('../src/composables/useLiquidations.js', import.meta.url)
const source = readFileSync(filename, 'utf8').replace(/^import .*$/gm, '').replace('export function ', 'function ').replace('import.meta.env.VITE_OKX_WS_URL', 'undefined')
function fixture() {
  let symbol = btc
  let mounted, unmount, watched, stopped = false, timerId = 0
  const sockets = [], timers = new Map(), intervals = new Map(), listeners = new Map()
  class Socket {
    static OPEN = 1
    static CLOSING = 2
    constructor(url) { this.url = url; this.readyState = 0; this.events = new Map(); this.sent = []; sockets.push(this) }
    addEventListener(name, callback) { this.events.set(name, callback) }
    send(value) { this.sent.push(value) }
    emit(name, data) { if (name === 'open') this.readyState = 1; this.events.get(name)?.(data) }
    close() { this.readyState = 3; this.emit('close') }
  }
  const window = {
    location: { protocol: 'http:', host: 'localhost:5173' },
    setTimeout: (callback, delay) => { const id = ++timerId; timers.set(id, { callback, delay }); return id },
    clearTimeout: id => timers.delete(id),
    setInterval: (callback, delay) => { const id = ++timerId; intervals.set(id, { callback, delay }); return id },
    clearInterval: id => intervals.delete(id),
  }
  const document = { visibilityState: 'visible', addEventListener: (name, callback) => listeners.set(name, callback), removeEventListener: name => listeners.delete(name) }
  const context = vm.createContext({ ref, watch: (_, callback) => { watched = callback; return () => { stopped = true } }, onMounted: callback => { mounted = callback }, onBeforeUnmount: callback => { unmount = callback }, window, document, WebSocket: Socket, parseLiquidations, mergeLiquidations, liquidationSocketUrl })
  vm.runInContext(`${source}\nglobalThis.feed = useLiquidations`, context)
  const feed = context.feed(() => symbol)
  mounted()
  return { feed, sockets, timers, intervals, listeners, stopped: () => stopped, unmount: () => unmount(),
    change(value) { symbol = value; watched() },
    visibility(value) { document.visibilityState = value; listeners.get('visibilitychange')?.() },
    fire(delay) { const [id, timer] = [...timers].find(([, value]) => value.delay === delay); timers.delete(id); timer.callback() },
    subscribe(socket = sockets.at(-1)) { socket.emit('open'); socket.emit('message', { data: JSON.stringify({ event: 'subscribe', arg: { channel: 'liquidation-orders', instType: 'SWAP' } }) }); return socket },
    push(data, socket = sockets.at(-1)) { socket.emit('message', { data: JSON.stringify(data) }) },
  }
}

test('connected status waits for acknowledgement and subscribes publicly without login or credentials', () => {
  const f = fixture(), socket = f.sockets[0]
  socket.emit('open')
  assert.equal(f.feed.status.value, 'connecting')
  assert.deepEqual(JSON.parse(socket.sent[0]), { op: 'subscribe', args: [{ channel: 'liquidation-orders', instType: 'SWAP' }] })
  f.push(message())
  assert.equal(f.feed.records.value.length, 0)
  f.push({ event: 'subscribe', arg: { channel: 'liquidation-orders', instType: 'SWAP' } })
  assert.equal(f.feed.status.value, 'connected')
  f.push(message())
  assert.equal(f.feed.records.value.length, 1)
  assert.ok(f.feed.lastReceivedAt.value)
  f.unmount()
})

test('symbol changes clear samples, and callbacks from an old connection cannot populate new selection', () => {
  const f = fixture(), old = f.subscribe()
  f.push(message())
  f.change(eth)
  assert.equal(old.readyState, 3)
  assert.equal(f.feed.records.value.length, 0)
  assert.equal(f.feed.lastReceivedAt.value, null)
  f.push(message([detail()], eth), old)
  assert.equal(f.feed.records.value.length, 0)
  f.subscribe()
  f.push(message())
  assert.equal(f.feed.records.value.length, 0)
  f.push(message([detail()], eth))
  assert.equal(f.feed.records.value[0].instId, eth)
  f.unmount()
})

test('outages retain clearly timestamped samples, reconnect and clean up every timer on disposal', () => {
  const f = fixture(), socket = f.subscribe()
  f.push(message())
  socket.close()
  assert.equal(f.feed.status.value, 'disconnected')
  assert.match(f.feed.error.value, /断开/)
  assert.equal(f.feed.records.value.length, 1)
  f.fire(1000)
  f.subscribe()
  assert.equal(f.feed.status.value, 'connected')
  assert.equal(f.feed.error.value, '')
  f.unmount()
  assert.equal(f.timers.size, 0)
  assert.equal(f.intervals.size, 0)
  assert.equal(f.listeners.size, 0)
  assert.equal(f.stopped(), true)
})

test('hidden pages close socket without background reconnect; returning resubscribes', () => {
  const f = fixture(), socket = f.subscribe()
  f.visibility('hidden')
  assert.equal(socket.readyState, 3)
  assert.equal(f.feed.status.value, 'paused')
  assert.equal(f.timers.size, 0)
  f.push(message(), socket)
  assert.equal(f.feed.records.value.length, 0)
  f.visibility('visible')
  assert.equal(f.sockets.length, 2)
  f.subscribe()
  assert.equal(f.feed.status.value, 'connected')
  f.unmount()
})

test('subscription errors and stalled connections cannot stay silently connected', () => {
  const f = fixture()
  f.sockets[0].emit('open')
  f.push({ event: 'error', code: '60012', msg: 'raw upstream detail' })
  assert.equal(f.feed.status.value, 'disconnected')
  assert.match(f.feed.error.value, /订阅失败/)
  assert.doesNotMatch(f.feed.error.value, /raw/)
  f.fire(1000)
  f.fire(12000)
  assert.equal(f.feed.status.value, 'disconnected')
  assert.match(f.feed.error.value, /订阅超时/)
  f.unmount()
})

test('heartbeat sends public ping and closes an unresponsive connection', () => {
  const f = fixture(), socket = f.subscribe()
  f.fire(25000)
  assert.equal(socket.sent.at(-1), 'ping')
  socket.emit('message', { data: 'pong' })
  assert.equal([...f.timers.values()].some(timer => timer.delay === 10000), false)
  f.fire(25000)
  f.fire(10000)
  assert.equal(f.feed.status.value, 'disconnected')
  f.unmount()
})
