import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import { ref, unref } from 'vue'

function deferred() {
  let resolve, reject
  const promise = new Promise((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}

const sample = instId => ({ instId, timeframe: '1D', status: 'READY', bias: 'NEUTRAL', price: 100, summary: '真实指标摘要' })
const settle = async () => { for (let i = 0; i < 8; i += 1) await Promise.resolve() }

function runtime(ids) {
  const mounted = [], cleanup = [], watchers = [], requests = []
  const timers = new Map(), listeners = new Map()
  let timerIndex = 0
  const document = {
    visibilityState: 'visible',
    addEventListener: (type, callback) => listeners.set(type, callback),
    removeEventListener: type => listeners.delete(type),
  }
  const source = readFileSync(new URL('../src/composables/useTechnicalOutlooks.js', import.meta.url), 'utf8')
    .replace(/^import .*$/gm, '').replace(/export function/g, 'function')
  const context = vm.createContext({
    ref, unref, AbortController, document,
    api: { get: (url, options) => {
      const response = deferred()
      requests.push({ url, options, ...response })
      return response.promise
    } },
    onMounted: fn => mounted.push(fn),
    onBeforeUnmount: fn => cleanup.push(fn),
    watch: (getter, callback) => { const record = { getter, callback, stopped: false }; watchers.push(record); return () => { record.stopped = true } },
    window: {
      setInterval: (callback, delay) => { const id = ++timerIndex; timers.set(id, { callback, delay }); return id },
      clearInterval: id => timers.delete(id),
    },
  })
  vm.runInContext(`${source}\nglobalThis.useTechnicalOutlooks = useTechnicalOutlooks`, context)
  const instruments = ref(ids)
  const state = context.useTechnicalOutlooks(() => instruments.value)
  for (const fn of mounted) fn()
  return {
    state, requests, timers, document, watchers,
    setIds(next) { instruments.value = next; for (const watcher of watchers) if (!watcher.stopped) watcher.callback() },
    hide() { document.visibilityState = 'hidden'; listeners.get('visibilitychange')() },
    show() { document.visibilityState = 'visible'; listeners.get('visibilitychange')() },
    unmount() { for (const fn of cleanup) fn() },
  }
}

test('technical outlook loads automatically with at most two simultaneous instruments', async () => {
  const browser = runtime(['BTC-USDT', 'ETH-USDT', 'SOL-USDT', 'XRP-USDT'])
  assert.equal(browser.requests.length, 2)
  assert.equal(browser.state.outlooks.value['BTC-USDT'].loading, true)
  browser.requests[0].resolve({ data: sample('BTC-USDT') })
  await settle()
  assert.equal(browser.requests.length, 3)
  assert.equal(browser.state.outlooks.value['BTC-USDT'].loading, false)
  browser.requests[1].resolve({ data: sample('ETH-USDT') })
  await settle()
  assert.equal(browser.requests.length, 4)
  browser.unmount()
})

test('a market switch aborts old requests and ignores delayed spot responses', async () => {
  const browser = runtime(['BTC-USDT', 'ETH-USDT'])
  browser.setIds(['BTC-USDT-SWAP', 'ETH-USDT-SWAP'])
  assert.equal(browser.requests.length, 4)
  assert.equal(browser.requests[0].options.signal.aborted, true)
  assert.equal(browser.requests[1].options.signal.aborted, true)
  browser.requests[0].resolve({ data: sample('BTC-USDT') })
  browser.requests[1].reject(new Error('old market error'))
  await settle()
  assert.equal(browser.state.outlooks.value['BTC-USDT'], undefined)
  assert.equal(browser.state.outlooks.value['BTC-USDT-SWAP'].data, null)
  assert.equal(browser.state.outlooks.value['ETH-USDT-SWAP'].error, '')
  browser.requests[2].resolve({ data: sample('BTC-USDT-SWAP') })
  await settle()
  assert.equal(browser.state.outlooks.value['BTC-USDT-SWAP'].data.instId, 'BTC-USDT-SWAP')
  browser.unmount()
})

test('an error in one instrument allows the queue and other analysis to finish', async () => {
  const browser = runtime(['BTC-USDT', 'ETH-USDT', 'SOL-USDT'])
  browser.requests[0].reject({ response: { data: { detail: 'OKX public data temporarily unavailable' } } })
  browser.requests[1].resolve({ data: sample('ETH-USDT') })
  await settle()
  assert.equal(browser.requests.length, 3)
  assert.match(browser.state.outlooks.value['BTC-USDT'].error, /行情源/)
  assert.equal(browser.state.outlooks.value['ETH-USDT'].data.status, 'READY')
  assert.equal(browser.state.outlooks.value['SOL-USDT'].loading, true)
  browser.state.refresh('BTC-USDT')
  assert.equal(browser.requests.length, 4)
  assert.equal(browser.state.outlooks.value['BTC-USDT'].loading, true)
  browser.unmount()
})

test('removing an instrument cancels it and never resurrects it on completion', async () => {
  const browser = runtime(['BTC-USDT', 'ETH-USDT'])
  browser.setIds(['ETH-USDT'])
  assert.equal(browser.requests[0].options.signal.aborted, true)
  browser.requests[0].resolve({ data: sample('BTC-USDT') })
  await settle()
  assert.deepEqual(Object.keys(browser.state.outlooks.value), ['ETH-USDT'])
  browser.unmount()
})

test('refresh retains the previous coherent result when new data fails', async () => {
  const browser = runtime(['BTC-USDT'])
  browser.requests[0].resolve({ data: sample('BTC-USDT') })
  await settle()
  browser.state.refresh()
  assert.equal(browser.state.outlooks.value['BTC-USDT'].data.price, 100)
  assert.equal(browser.state.outlooks.value['BTC-USDT'].loading, true)
  browser.requests[1].reject(new Error('Network Error'))
  await settle()
  assert.equal(browser.state.outlooks.value['BTC-USDT'].data.price, 100)
  assert.match(browser.state.outlooks.value['BTC-USDT'].error, /稍后自动重试/)
  browser.unmount()
})

test('hidden pages cancel work, skip polling and refresh automatically when visible', async () => {
  const browser = runtime(['BTC-USDT', 'ETH-USDT', 'SOL-USDT'])
  const timer = [...browser.timers.values()][0]
  assert.equal(timer.delay, 60_000)
  browser.hide()
  assert.equal(browser.requests[0].options.signal.aborted, true)
  timer.callback()
  browser.state.refresh()
  assert.equal(browser.requests.length, 2)
  browser.show()
  assert.equal(browser.requests.length, 4)
  browser.unmount()
  assert.equal(browser.timers.size, 0)
  assert.equal(browser.watchers[0].stopped, true)
  browser.requests[2].resolve({ data: sample('BTC-USDT') })
  await settle()
  assert.equal(browser.state.outlooks.value['BTC-USDT'].data, null)
})

test('duplicate refreshes do not duplicate work and foreign response identities are rejected', async () => {
  const browser = runtime(['BTC-USDT', 'BTC-USDT'])
  browser.state.refresh()
  browser.state.refresh('BTC-USDT')
  assert.equal(browser.requests.length, 1)
  browser.requests[0].resolve({ data: sample('ETH-USDT') })
  await settle()
  assert.equal(browser.state.outlooks.value['BTC-USDT'].data, null)
  assert.match(browser.state.outlooks.value['BTC-USDT'].error, /数据不完整/)
  browser.unmount()
})

test('insufficient history is retained honestly rather than replaced with a bullish default', async () => {
  const browser = runtime(['QQQ-USDT-SWAP'])
  browser.requests[0].resolve({ data: {
    instId: 'QQQ-USDT-SWAP', timeframe: '1D', status: 'INSUFFICIENT_DATA', bias: null,
    price: 200, barCount: 24, indicators: { ma50: null, ma120: null }, summary: '日线历史不足。',
  } })
  await settle()
  assert.equal(browser.state.outlooks.value['QQQ-USDT-SWAP'].data.bias, null)
  assert.equal(browser.state.outlooks.value['QQQ-USDT-SWAP'].data.indicators.ma120, null)
  assert.equal(browser.state.outlooks.value['QQQ-USDT-SWAP'].error, '')
  browser.unmount()
})
