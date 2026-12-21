import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import vm from 'node:vm'
import test from 'node:test'
import { ref, unref } from 'vue'
import { createPinia, defineStore, setActivePinia } from 'pinia'
import { isRemovedInstrument, isValidInstrument, normalizeInstId } from '../src/utils/instruments.js'

// Execute actual source bodies with real Vue/Pinia. Only module imports/exports
// and browser/API boundaries are replaced; DOM rendering and browser WebSocket
// behavior require separate integration checks.
function loadSource(relativePath, globals, names) {
  const filename = fileURLToPath(new URL(`../src/${relativePath}`, import.meta.url))
  const source = readFileSync(filename, 'utf8')
    .replace(/^import .*$/gm, '')
    .replace(/import\.meta\.env/g, 'env')
    .replace(/export (?=(?:async )?(?:function|const))/g, '')
    .replace(/export default router/, '')
  const context = vm.createContext({ AbortController, console, ...globals })
  vm.runInContext(`${source}\nglobalThis.result = { ${names.join(', ')} }`, context, { filename })
  return context.result
}

function deferred() {
  let resolve
  let reject
  const promise = new Promise((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}

function createMarket(api) {
  setActivePinia(createPinia())
  const { useMarketStore } = loadSource('stores/market.js', {
    defineStore, ref, api, isRemovedInstrument, isValidInstrument, normalizeInstId,
    accountWatchlistKeys: () => ({ watchlist: 'coinscope.watchlist', pending: 'coinscope.watchlist.pending' }), claimLegacyWatchlist() {}, getCurrentUser: () => null,
    archiveError: ref(''), localStorage: { getItem: () => null, setItem() {} },
  }, ['useMarketStore'])
  return useMarketStore()
}

const timestamp = Date.parse('2026-10-09T08:00:00+08:00')
const rawTicker = (ts, last = 100) => ({ instId: 'BTC-USDT', ts: String(ts), last: String(last), open24h: '90' })
const restTicker = (ts, last = 100, instId = 'BTC-USDT') => ({ instId, datetime: new Date(ts).toISOString(), last, open24h: 90 })
const candle = (ts, volume = '1', confirmed = false) => ({
  datetime: new Date(ts).toISOString(), open: 10, high: 12, low: 9, close: 11, volume, quoteVolume: '11', confirmed,
})

test('late REST response cannot replace a newer WebSocket ticker', async () => {
  const response = deferred()
  const market = createMarket({ get: () => response.promise })
  const pending = market.fetchTickers(['BTC-USDT'])
  market.applyStreamTicker(rawTicker(timestamp + 1000, 200))
  response.resolve({ data: [restTicker(timestamp, 100)] })
  assert.equal(await pending, true)
  assert.equal(market.tickers['BTC-USDT'].last, 200)
  assert.equal(market.tickers['BTC-USDT'].datetime, new Date(timestamp + 1000).toISOString())
})

test('WebSocket tickers reject older or invalid timestamps', () => {
  const market = createMarket({ get: async () => ({ data: [] }) })
  assert.equal(market.applyStreamTicker(rawTicker(timestamp + 1000, 200)), true)
  assert.equal(market.applyStreamTicker(rawTicker(timestamp, 100)), false)
  for (const ts of ['invalid', 'Infinity', '1e30', '', '0']) assert.equal(market.applyStreamTicker({ ...rawTicker(timestamp), ts }), false)
  assert.equal(market.tickers['BTC-USDT'].last, 200)
})

test('same normalized instrument set shares its pending request', async () => {
  const response = deferred()
  const requests = []
  const market = createMarket({ get: (url, config) => { requests.push({ url, config }); return response.promise } })
  const first = market.fetchTickers(['eth_usdt', 'btc', 'BTC-USDT'])
  const second = market.fetchTickers(['BTC-USDT', 'ETH-USDT'])
  assert.equal(first, second)
  assert.equal(requests.length, 1)
  assert.equal(requests[0].config.params.instIds, 'BTC-USDT,ETH-USDT')
  response.resolve({ data: [] })
  assert.deepEqual(await Promise.all([first, second]), [true, true])
  assert.equal(market.loading, false)
  console.log('REQUEST_DEDUP_METRIC', JSON.stringify({ concurrentCalls: 2, apiCallsBefore: 2, apiCallsAfter: requests.length }))
})

test('loading remains true until distinct requests have both settled', async () => {
  const responses = [deferred(), deferred()]
  let index = 0
  const market = createMarket({ get: () => responses[index++].promise })
  const first = market.fetchTickers(['BTC-USDT'])
  const second = market.fetchTickers(['ETH-USDT'])
  responses[0].resolve({ data: [] })
  await first
  assert.equal(market.loading, true)
  responses[1].resolve({ data: [] })
  await second
  assert.equal(market.loading, false)
})

test('large instrument sets are split into requests of at most 32', async () => {
  const requests = []
  const market = createMarket({ get: async (_, config) => { requests.push(config.params.instIds.split(',')); return { data: [] } } })
  const ids = Array.from({ length: 65 }, (_, index) => `C${String(index).padStart(2, '0')}-USDT`)
  assert.equal(await market.fetchTickers(ids), true)
  assert.deepEqual(requests.map(items => items.length), [32, 32, 1])
  assert.deepEqual(requests.flat(), ids)
})

test('spot prices paint while the parallel swap request is still pending or fails', async () => {
  const spot=deferred(), swap=deferred(), requests=[]
  const market=createMarket({get:(_,config)=>{
    requests.push(config.params.instIds)
    return config.params.instIds.includes('-SWAP') ? swap.promise : spot.promise
  }})
  const pending=market.fetchTickers(['BTC-USDT','QQQ-USDT-SWAP','XAUT-USDT'])
  assert.deepEqual(requests,['BTC-USDT,XAUT-USDT','QQQ-USDT-SWAP'])
  spot.resolve({data:[restTicker(timestamp,100)]})
  await settle()
  assert.equal(market.tickers['BTC-USDT'].last,100)
  assert.equal(market.loading,true)
  swap.reject(new Error('swap temporarily unavailable'))
  assert.equal(await pending,false)
  assert.equal(market.tickers['BTC-USDT'].last,100)
  assert.equal(market.loading,false)
})

test('a rejected batch does not end loading while another batch is pending', async () => {
  const response = deferred()
  let calls = 0
  const market = createMarket({ get: () => ++calls === 1 ? Promise.reject({ response: { data: { detail: 'temporary failure' } } }) : response.promise })
  const ids = Array.from({ length: 33 }, (_, index) => `C${String(index).padStart(2, '0')}-USDT`)
  const pending = market.fetchTickers(ids)
  await settle()
  assert.equal(market.loading, true)
  response.resolve({ data: [restTicker(timestamp, 100, 'C32-USDT')] })
  assert.equal(await pending, false)
  assert.equal(market.loading, false)
  assert.equal(market.tickers['C32-USDT'].last, 100)
  assert.equal(market.error, 'temporary failure')
})

test('REST candles preserve newer data and confirmed candles', () => {
  const market = createMarket({ get: async () => ({ data: [] }) })
  market.applyRestCandles('BTC-USDT', '15m', [candle(timestamp, '1'), candle(timestamp + 900_000, '2', true)])
  market.applyRestCandles('BTC-USDT', '15m', [candle(timestamp, '9', true), candle(timestamp + 900_000, '3', false)])
  assert.equal(market.streamCandles['BTC-USDT|15m'].volume, 2)
  assert.equal(market.streamCandles['BTC-USDT|15m'].confirmed, true)
  assert.equal(market.streamCandles['BTC-USDT|15m'].datetime, new Date(timestamp + 900_000).toISOString())
})

test('REST and WebSocket candles use the same volume and OHLC safeguards', () => {
  const market = createMarket({ get: async () => ({ data: [] }) })
  market.applyStreamCandle('BTC-USDT', '15m', [String(timestamp), '10', '12', '9', '11', '5', '0', '55', '0'])
  market.applyRestCandles('BTC-USDT', '15m', [candle(timestamp, '4'), { ...candle(timestamp + 900_000), high: 8 }, candle(timestamp + 900_000, '-1')])
  assert.equal(market.streamCandles['BTC-USDT|15m'].volume, 5)
  assert.equal(market.streamCandles['BTC-USDT|15m'].datetime, new Date(timestamp).toISOString())
})

function browserRuntime() {
  const mounted = []
  const unmount = []
  const watchers = []
  const timers = new Map()
  const listeners = new Map()
  let nextTimer = 0
  const schedule = (kind, fn, delay) => { const id = ++nextTimer; timers.set(id, { kind, fn, delay }); return id }
  class Socket {
    static CONNECTING = 0
    static OPEN = 1
    static CLOSING = 2
    static CLOSED = 3
    static instances = []
    constructor(url) { this.url = url; this.readyState = Socket.CONNECTING; this.listeners = new Map(); this.sent = []; Socket.instances.push(this) }
    addEventListener(type, callback) { this.listeners.set(type, callback) }
    send(data) { this.sent.push(data) }
    emit(type, event = {}) {
      if (type === 'open') this.readyState = Socket.OPEN
      if (type === 'close') this.readyState = Socket.CLOSED
      this.listeners.get(type)?.(event)
    }
    close() { if (this.readyState !== Socket.CLOSED) this.emit('close') }
  }
  const globals = {
    env: {}, unref, isValidInstrument,
    onMounted: fn => mounted.push(fn), onBeforeUnmount: fn => unmount.push(fn),
    watch: (getter, handler) => { watchers.push({ getter, handler }); return () => {} },
    window: {
      location: { protocol: 'http:', host: 'localhost' },
      setTimeout: (fn, delay) => schedule('timeout', fn, delay),
      setInterval: (fn, delay) => schedule('interval', fn, delay),
      clearTimeout: id => timers.delete(id), clearInterval: id => timers.delete(id),
    },
    document: { visibilityState: 'visible', addEventListener: (type, fn) => listeners.set(type, fn), removeEventListener: type => listeners.delete(type) },
    WebSocket: Socket,
  }
  return {
    globals, timers, watchers, listeners, Socket,
    mount: () => mounted.forEach(fn => fn()), unmount: () => unmount.forEach(fn => fn()),
    run(kind, delay) {
      const entry = [...timers.entries()].find(([, value]) => value.kind === kind && value.delay === delay)
      assert.ok(entry, `missing ${kind} timer ${delay}`)
      if (kind === 'timeout') timers.delete(entry[0])
      entry[1].fn()
    },
    has: (kind, delay) => [...timers.values()].some(value => value.kind === kind && value.delay === delay),
  }
}

function tickerFeed(acceptTicker = true) {
  const runtime = browserRuntime()
  let refreshes = 0
  let committed = 0
  const market = {
    loading: false, feedMode: 'connecting',
    fetchTickers: () => { refreshes++; return Promise.resolve(true) },
    applyStreamTicker: () => acceptTicker,
    commitStreamUpdate: () => committed++,
  }
  const { useTickerPolling } = loadSource('composables/useTickerPolling.js', {
    ...runtime.globals, useMarketStore: () => market,
    useCandleArchive() {}, useMarketMetrics() {},
  }, ['useTickerPolling'])
  useTickerPolling(() => ['BTC-USDT'])
  runtime.mount()
  return { runtime, market, refreshes: () => refreshes, committed: () => committed }
}

test('REST ticker fallback starts while WebSocket is connecting and times out stalled handshakes', () => {
  const { runtime, refreshes } = tickerFeed()
  assert.ok(refreshes() >= 1)
  assert.equal(runtime.has('interval', 5000), true)
  assert.equal(runtime.has('interval', 200), false)
  assert.equal(runtime.has('timeout', 10_000), true)
  runtime.run('timeout', 10_000)
  assert.equal(runtime.Socket.instances[0].readyState, runtime.Socket.CLOSED)
  assert.equal(runtime.has('interval', 5000), true)
  assert.equal(runtime.has('timeout', 1000), true)
  runtime.unmount()
})

test('opening a socket keeps REST active until an accepted quote reaches the UI', () => {
  const { runtime, market, committed } = tickerFeed()
  const socket = runtime.Socket.instances[0]
  socket.emit('open')
  assert.equal(runtime.has('timeout', 10_000), false)
  assert.equal(runtime.has('interval', 5000), true)
  socket.emit('message', { data: JSON.stringify({ data: [rawTicker(timestamp)] }) })
  runtime.run('timeout', 200)
  assert.equal(runtime.has('interval', 5000), false)
  assert.equal(market.feedMode, 'websocket')
  assert.equal(committed(), 1)
  runtime.unmount()
})

test('rejected WebSocket quotes do not disable REST fallback', () => {
  const { runtime, committed } = tickerFeed(false)
  const socket = runtime.Socket.instances[0]
  socket.emit('open')
  socket.emit('message', { data: JSON.stringify({ data: [rawTicker(timestamp)] }) })
  runtime.run('timeout', 200)
  assert.equal(runtime.has('interval', 5000), true)
  assert.equal(committed(), 0)
  runtime.unmount()
})

test('ticker feed unmount clears connections, timers and visibility listeners', () => {
  const { runtime } = tickerFeed()
  runtime.unmount()
  assert.equal(runtime.timers.size, 0)
  assert.equal(runtime.listeners.size, 0)
  assert.equal(runtime.Socket.instances[0].readyState, runtime.Socket.CLOSED)
})

function candleFeed(get, initialIds = ['BTC-USDT']) {
  const runtime = browserRuntime()
  const committed = []
  const streamed = []
  let ids = initialIds
  const { useCandleArchive } = loadSource('composables/useCandleArchive.js', {
    ...runtime.globals, api: { get },
    useMarketStore: () => ({ applyRestCandles: (instId, bar, values) => committed.push({ instId, bar, values }), applyStreamCandle: (_instId, bar) => streamed.push(bar) }),
  }, ['useCandleArchive'])
  useCandleArchive(() => ids)
  runtime.mount()
  return { runtime, committed, streamed, changeIds(value) { ids = value; runtime.watchers[0].handler() } }
}

async function settle() {
  for (let count = 0; count < 12; count++) await Promise.resolve()
}

test('candle REST fallback submits official responses for every supported bar', async () => {
  const calls = []
  const values = [candle(timestamp)]
  const feed = candleFeed(async (url, config) => { calls.push({ url, config }); return { data: { candles: values } } })
  await settle()
  assert.deepEqual(calls.map(call => call.config.params.bar), ['15m', '1H', '4H', '1W'])
  assert.deepEqual(feed.committed.map(item => item.bar), ['15m', '1H', '4H', '1W'])
  assert.ok(feed.committed.every(item => item.instId === 'BTC-USDT' && item.values === values))
  feed.runtime.unmount()
})

test('chart streaming subscribes to weekly candles instead of the removed one-minute option', () => {
  const feed = candleFeed(async () => ({ data: { candles: [] } }))
  const socket = feed.runtime.Socket.instances[0]
  socket.emit('open')
  const subscription = socket.sent.map(value => JSON.parse(value)).find(value => value.op === 'subscribe')
  assert.deepEqual(subscription.args.map(value => value.channel), ['candle15m', 'candle1H', 'candle4H', 'candle1W'])
  assert.ok(subscription.args.every(value => value.instId === 'BTC-USDT'))
  feed.runtime.unmount()
})

test('unsolicited one-minute candles do not update the chart', () => {
  const feed = candleFeed(async () => ({ data: { candles: [] } }))
  const socket = feed.runtime.Socket.instances[0]
  socket.emit('open')
  const data = [[String(timestamp), '10', '12', '9', '11', '5', '0', '55', '1']]
  for (const channel of ['candle1m', 'candle15m']) {
    socket.emit('message', { data: JSON.stringify({ arg: { instId: 'BTC-USDT', channel }, data }) })
  }
  assert.deepEqual(feed.streamed, ['15m'])
  feed.runtime.unmount()
})

test('pair change ignores old REST response without unlocking the new request', async () => {
  const calls = []
  const feed = candleFeed((url, config) => { const reply = deferred(); calls.push({ url, config, reply }); return reply.promise })
  feed.changeIds(['ETH-USDT'])
  assert.equal(calls.length, 2)
  assert.equal(calls[0].config.signal.aborted, true)
  calls[0].reply.resolve({ data: { candles: [candle(timestamp)] } })
  await settle()
  assert.equal(feed.committed.length, 0)
  feed.runtime.run('interval', 15_000)
  assert.equal(calls.length, 2)
  calls[1].reply.resolve({ data: { candles: [candle(timestamp)] } })
  await settle()
  assert.equal(feed.committed[0].instId, 'ETH-USDT')
  feed.runtime.unmount()
})

test('unmounted candle feed ignores late REST responses even when the API ignores abort', async () => {
  const response = deferred()
  const feed = candleFeed(() => response.promise)
  feed.runtime.unmount()
  response.resolve({ data: { candles: [candle(timestamp)] } })
  await settle()
  assert.equal(feed.committed.length, 0)
  assert.equal(feed.runtime.timers.size, 0)
})

test('opening candle WebSocket aborts fallback and ignores its late response', async () => {
  const response = deferred()
  let signal
  const feed = candleFeed((_, config) => { signal = config.signal; return response.promise })
  feed.runtime.Socket.instances[0].emit('open')
  assert.equal(signal.aborted, true)
  response.resolve({ data: { candles: [candle(timestamp)] } })
  await settle()
  assert.equal(feed.committed.length, 0)
  feed.runtime.unmount()
})

test('page routes load lazily and the removed market list redirects to the dashboard', async () => {
  let beforeEach
  let user = { username: 'admin', canTrade: true }
  const { router } = loadSource('router/index.js', {
    createWebHistory: () => ({}), createRouter: options => ({ ...options, beforeEach(guard) { beforeEach = guard } }),
    isRemovedInstrument, normalizeInstId,
    refreshSession: async () => ({ user }), safeReturnPath: value => value || '/',
  }, ['router'])
  assert.deepEqual(Array.from(router.routes, route => route.path), ['/login', '/', '/comparison', '/factors', '/overview', '/markets', '/markets/:instId', '/watchlist', '/quant-research', '/round-five', '/round-six', '/round-seven', '/market-research', '/paper-trading', '/system', '/income', '/shadow', '/quant-strategies', '/quant-real', '/quant-candidates', '/quant-fusion', '/news', '/system/llm', '/system/okx', '/profile'])
  const legacy=router.routes.find(route=>route.path==='/shadow').redirect({query:{env:'real'}})
  assert.equal(legacy.name,'quant-strategies')
  assert.equal(Object.keys(legacy.query).length,0)
  const marketRoute = router.routes.find(route => route.path === '/markets')
  const roundFiveRoute = router.routes.find(route => route.path === '/round-five')
  assert.equal(roundFiveRoute.redirect.name, 'quant-research')
  assert.deepEqual({ ...roundFiveRoute.redirect.query }, { tab: 'round-five' })
  const roundSixRoute = router.routes.find(route => route.path === '/round-six')
  assert.equal(roundSixRoute.redirect.name, 'quant-research')
  assert.deepEqual({ ...roundSixRoute.redirect.query }, { tab: 'round-six' })
  const roundSevenRoute = router.routes.find(route => route.path === '/round-seven')
  assert.equal(roundSevenRoute.redirect.name, 'quant-research')
  assert.deepEqual({ ...roundSevenRoute.redirect.query }, { tab: 'round-seven' })
  const legacyCandidates = router.routes.find(route => route.path === '/quant-candidates')
  const preset = { templateId: 'double-ma', parameters: '{"fast_window":20}', instId: 'BTC-USDT-SWAP', bar: '4H' }
  const destination = legacyCandidates.redirect({ query: preset, hash: '#btc-fusion' })
  assert.equal(destination.name, 'quant-research')
  assert.deepEqual({ ...destination.query }, {})
  assert.equal(destination.hash, '#btc-fusion')
  assert.equal(legacyCandidates.component, undefined)
  assert.equal(marketRoute.redirect.name, 'dashboard')
  assert.equal(marketRoute.component, undefined)
  const retiredForecastRoute = router.routes.find(route => route.path === '/paper-trading')
  assert.equal(retiredForecastRoute.redirect.name, 'watchlist')
  assert.equal(retiredForecastRoute.component, undefined)
  assert.ok(router.routes.filter(route => !route.redirect).every(route => typeof route.component === 'function'))
  assert.equal((await beforeEach({ name: 'crypto-detail', params: { instId: 'SOL-USDT' } })).name, 'dashboard')
  assert.equal(await beforeEach({ name: 'quant-real' }), undefined)
  assert.equal((await beforeEach({ name:'quant-strategies',hash:'#plan-shadow' })).name,'quant-strategies')
  assert.equal(await beforeEach({ name:'income' }),undefined)
  const aiRoute = router.routes.find(route => route.name === 'ai-connections')
  assert.equal(await beforeEach(aiRoute), undefined)
  user = { username: 'guest', readOnly: true, canTradeDemo: true }
  const redirect = await beforeEach({ name: 'quant-real' })
  assert.equal(redirect.name, 'quant-strategies')
  assert.equal(redirect.replace, true)
  assert.equal(await beforeEach({ name: 'quant-strategies' }), undefined)
  assert.equal((await beforeEach(aiRoute)).name, 'dashboard')
  assert.equal(await beforeEach({name:'income'}),undefined)
  for (const name of ['system']) {
    assert.equal((await beforeEach(router.routes.find(route=>route.name===name))).name,'dashboard')
  }
  user = { username:'reader', readOnly:true }
  assert.equal((await beforeEach({name:'income'})).name,'dashboard')
})
