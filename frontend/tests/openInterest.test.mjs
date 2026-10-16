import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import vm from 'node:vm'
import test from 'node:test'
import { ref } from 'vue'

const filename = fileURLToPath(new URL('../src/composables/useOpenInterest.js', import.meta.url))
const source = readFileSync(filename, 'utf8').replace(/^import .*$/gm, '').replace('export function ', 'function ')
const settle = () => new Promise(resolve => setImmediate(resolve))
const sample = (instId, contracts = 1234) => ({ instId, contracts, coinVolume: 12.34, coinSymbol: instId.split('-')[0], usdValue: 1000000, updatedAt: '2026-10-10T14:20:00Z', source: 'OKX' })

function fixture() {
  let symbol = 'BTC-USDT-SWAP'
  let mounted
  let unmount
  let watched
  let watchStopped = false
  let timerId = 0
  const timers = new Map()
  const listeners = new Map()
  const requests = []
  const document = { visibilityState: 'visible', addEventListener: (name, callback) => listeners.set(name, callback), removeEventListener: name => listeners.delete(name) }
  const window = { setTimeout: (callback, delay) => { const id = ++timerId; timers.set(id, { callback, delay }); return id }, clearTimeout: id => timers.delete(id) }
  const api = { get: (path, config) => new Promise((resolve, reject) => requests.push({ path, config, resolve: data => resolve({ data }), reject })) }
  const context = vm.createContext({ ref, api, AbortController, document, window, onMounted: callback => { mounted = callback }, onBeforeUnmount: callback => { unmount = callback }, watch: (_, callback) => { watched = callback; return () => { watchStopped = true } } })
  vm.runInContext(`${source}\nglobalThis.useFeed = useOpenInterest`, context, { filename })
  const feed = context.useFeed(() => symbol)
  mounted()
  return { feed, requests, timers, listeners, document, window, unmount: () => unmount(), watchStopped: () => watchStopped,
    changeSymbol(value) { symbol = value; watched() },
    visibility(value) { document.visibilityState = value; listeners.get('visibilitychange')?.() },
    poll() { const [id, timer] = timers.entries().next().value; timers.delete(id); timer.callback() },
  }
}

test('public OI uses selected contract and a separate 10-second read-only poll', async () => {
  const f = fixture()
  assert.equal(f.requests[0].path, '/crypto/BTC-USDT-SWAP/open-interest')
  assert.equal(f.requests[0].config.headers, undefined)
  f.requests[0].resolve(sample('BTC-USDT-SWAP'))
  await settle()
  assert.equal(f.feed.data.value.contracts, 1234)
  assert.equal(f.feed.loading.value, false)
  assert.equal([...f.timers.values()][0].delay, 10000)
  f.poll()
  assert.equal(f.requests.length, 2)
  assert.equal(f.requests[1].path, '/crypto/BTC-USDT-SWAP/open-interest')
  f.unmount()
})

test('changing contract aborts prior read and ignores its response even if the transport ignores abort', async () => {
  const f = fixture()
  f.changeSymbol('ETH-USDT-SWAP')
  assert.equal(f.requests[0].config.signal.aborted, true)
  assert.equal(f.requests[1].path, '/crypto/ETH-USDT-SWAP/open-interest')
  assert.equal(f.feed.data.value, null)
  f.requests[1].resolve(sample('ETH-USDT-SWAP', 5678))
  await settle()
  f.requests[0].resolve(sample('BTC-USDT-SWAP'))
  await settle()
  assert.equal(f.feed.data.value.instId, 'ETH-USDT-SWAP')
  assert.equal(f.feed.data.value.contracts, 5678)
  assert.equal(f.timers.size, 1)
  f.unmount()
})

test('a missing exchange metric stays null and failed refresh clears old values until retry', async () => {
  const f = fixture()
  f.requests[0].resolve({ ...sample('BTC-USDT-SWAP'), coinVolume: null, usdValue: null })
  await settle()
  assert.equal(f.feed.data.value.coinVolume, null)
  assert.equal(f.feed.data.value.usdValue, null)
  const failed = f.feed.refresh()
  f.requests[1].reject({ response: { data: { detail: '公开持仓数据暂时不可用。' } } })
  assert.equal(await failed, false)
  assert.equal(f.feed.data.value, null)
  assert.equal(f.feed.error.value, '公开持仓数据暂时不可用。')
  assert.equal(f.timers.size, 1)
  const retried = f.feed.refresh()
  f.requests[2].resolve(sample('BTC-USDT-SWAP', 0))
  assert.equal(await retried, true)
  assert.equal(f.feed.data.value.contracts, 0)
  assert.equal(f.feed.error.value, '')
  f.unmount()
})

test('hiding page aborts read and polling; resuming refreshes; unmount rejects late data', async () => {
  const f = fixture()
  f.visibility('hidden')
  assert.equal(f.requests[0].config.signal.aborted, true)
  f.requests[0].resolve(sample('BTC-USDT-SWAP'))
  await settle()
  assert.equal(f.feed.data.value, null)
  assert.equal(f.timers.size, 0)
  f.visibility('visible')
  assert.equal(f.requests.length, 2)
  f.unmount()
  assert.equal(f.requests[1].config.signal.aborted, true)
  f.requests[1].resolve(sample('BTC-USDT-SWAP'))
  await settle()
  assert.equal(f.feed.data.value, null)
  assert.equal(f.timers.size, 0)
  assert.equal(f.listeners.size, 0)
  assert.equal(f.watchStopped(), true)
})

test('wrong contract, invalid timestamp and invalid metric responses cannot become displayed OI', async () => {
  for (const data of [sample('ETH-USDT-SWAP'), { ...sample('BTC-USDT-SWAP'), updatedAt: 'invalid' }, { ...sample('BTC-USDT-SWAP'), contracts: -1 }, { ...sample('BTC-USDT-SWAP'), contracts: undefined }]) {
    const f = fixture()
    f.requests[0].resolve(data)
    await settle()
    assert.equal(f.feed.data.value, null)
    assert.match(f.feed.error.value, /响应不完整/)
    f.unmount()
  }
})

test('same-contract older exchange timestamp cannot replace a newer snapshot', async () => {
  const f = fixture()
  f.requests[0].resolve(sample('BTC-USDT-SWAP', 2000))
  await settle()
  const read = f.feed.refresh()
  f.requests[1].resolve({ ...sample('BTC-USDT-SWAP', 1000), updatedAt: '2026-10-10T14:19:50Z' })
  assert.equal(await read, false)
  assert.equal(f.feed.data.value.contracts, 2000)
  assert.equal(f.feed.data.value.updatedAt, '2026-10-10T14:20:00Z')
  assert.equal(f.feed.error.value, '')
  f.unmount()
})
