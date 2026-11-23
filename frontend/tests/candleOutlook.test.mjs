import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import vm from 'node:vm'
import test from 'node:test'
import { ref } from 'vue'
import { beijingDateTimeInput, beijingInputToIso, candleOutlookBar, candleOutlookBars, candleSelectionError, validCandleOutlook } from '../src/utils/candleOutlook.js'

const filename = fileURLToPath(new URL('../src/composables/useCandleOutlook.js', import.meta.url))
const source = readFileSync(filename, 'utf8').replace(/^import .*$/gm, '').replace('export function ', 'function ')
const settle = () => new Promise(resolve => setImmediate(resolve))
const cutoff = '2025-10-12T16:00:00.000Z'
function sample(instId = 'BTC-USDT', bar = '1D', asOf = cutoff) {
  const interval = candleOutlookBars.find(item => item.value === bar).milliseconds
  const candles = Array.from({ length: 120 }, (_, index) => ({ datetime: new Date(Date.parse(asOf) - (120 - index) * interval).toISOString(), open: index + 1, high: index + 2, low: index + .5, close: index + 1, volume: '100.25', quoteVolume: '10000', confirmed: true }))
  const last = candles.at(-1)
  return { instId, timeframe: bar, asOf, status: 'READY', bias: 'NEUTRAL', label: '中性震荡', price: last.close, priceTime: asOf, candleCloseTime: asOf, candleOpenTime: last.datetime,
    barCount: candles.length, dataStartTime: candles[0].datetime, updatedAt: cutoff, source: 'OKX_PUBLIC', summary: '选定窗口摘要', maSummary: '选定窗口均线摘要',
    indicators: { ma50: 95, ma120: 60.5, rsi14: 50, macdDif: 1, macdDea: .8, macdHistogram: .4, bbMiddle: 110, bbUpper: 130, bbLower: 90 }, candles,
  }
}
function fixture() {
  let selected = { instId: 'BTC-USDT', bar: '1D', asOf: '' }
  let mounted, unmount, watched, watchStopped = false, nextTimer = 0
  const timers = new Map(), listeners = new Map(), requests = []
  const document = { visibilityState: 'visible', addEventListener: (name, callback) => listeners.set(name, callback), removeEventListener: name => listeners.delete(name) }
  const window = { setTimeout: (callback, delay) => { const id = ++nextTimer; timers.set(id, { callback, delay }); return id }, clearTimeout: id => timers.delete(id) }
  const api = { get: (path, config) => new Promise((resolve, reject) => requests.push({ path, config, resolve: data => resolve({ data }), reject })) }
  const context = vm.createContext({ ref, api, candleSelectionError, validCandleOutlook, AbortController, document, window, onMounted: callback => { mounted = callback }, onBeforeUnmount: callback => { unmount = callback }, watch: (_, callback) => { watched = callback; return () => { watchStopped = true } } })
  vm.runInContext(`${source}\nglobalThis.useFeed = useCandleOutlook`, context, { filename })
  const feed = context.useFeed(() => selected)
  mounted()
  return { feed, requests, timers, listeners, unmount: () => unmount(), watchStopped: () => watchStopped,
    change(next) { selected = { ...selected, ...next }; watched() },
    visibility(value) { document.visibilityState = value; listeners.get('visibilitychange')?.() },
  }
}

test('Beijing datetime inputs convert independently of host timezone and reject rollover or invalid dates', () => {
  assert.equal(beijingDateTimeInput(cutoff), '2025-10-13T00:00')
  assert.equal(beijingInputToIso('2025-10-13T00:00'), cutoff)
  assert.equal(beijingInputToIso('2024-02-29T08:00'), '2024-02-29T00:00:00.000Z')
  for (const value of ['', 'invalid', '2025-02-29T08:00', '2025-10-13T24:00', '2025-10-13T00:00Z', '2025-10-13']) assert.equal(beijingInputToIso(value), null)
  assert.equal(candleOutlookBar('5m'), '1D')
  assert.equal(candleOutlookBars.some(item => item.value === '5m'), false)
  assert.equal(candleOutlookBar('1W'), '1W')
  assert.equal(candleOutlookBar('1m'), '1D')
  assert.equal(candleOutlookBars.some(item => item.value === '1m'), false)
  assert.equal(candleOutlookBar('invalid'), '1D')
  assert.match(candleSelectionError({ bar: '1D', asOf: '2025-10-13T08:00:00Z' }, Date.parse(cutoff)), /不能晚于/)
})

test('weekly research uses real seven-day closed bars and never treats a lookback week as hourly candles', async () => {
  const f = fixture()
  const asOf = '2026-10-11T16:00:00.000Z'
  f.change({ bar: '1W', asOf })
  assert.equal(f.requests[0].config.signal.aborted, true)
  assert.deepEqual({ ...f.requests[1].config.params }, { bar: '1W', asOf })
  const weekly = sample('BTC-USDT', '1W', asOf)
  assert.equal(validCandleOutlook(weekly, { instId: 'BTC-USDT', bar: '1W', asOf }), true)
  f.requests[1].resolve(weekly)
  await settle()
  assert.equal(f.feed.data.value.timeframe, '1W')
  assert.equal(f.timers.size, 0)
  const hourly = sample('BTC-USDT', '1H', asOf)
  assert.equal(validCandleOutlook({ ...hourly, timeframe: '1W' }, { instId: 'BTC-USDT', bar: '1W', asOf }), false)
  f.unmount()
})

test('the default latest daily outlook reads only the detail instrument and polls without using the ticker price', async () => {
  const f = fixture()
  assert.equal(f.requests[0].path, '/crypto/BTC-USDT/candle-outlook')
  assert.deepEqual({ ...f.requests[0].config.params }, { bar: '1D' })
  f.requests[0].resolve(sample())
  await settle()
  assert.equal(f.feed.data.value.price, 120)
  assert.equal(f.feed.data.value.priceTime, cutoff)
  assert.equal(f.feed.loading.value, false)
  assert.equal([...f.timers.values()][0].delay, 60000)
  f.unmount()
})

test('selected past dates and chart-selected 15m closes send exact cutoffs and never poll or fall back to latest data', async () => {
  const f = fixture()
  f.change({ bar: '15m', asOf: cutoff })
  assert.equal(f.requests[0].config.signal.aborted, true)
  assert.deepEqual({ ...f.requests[1].config.params }, { bar: '15m', asOf: cutoff })
  f.requests[1].resolve(sample('BTC-USDT', '15m'))
  await settle()
  assert.equal(f.feed.data.value.timeframe, '15m')
  assert.equal(f.timers.size, 0)
  f.requests[0].resolve(sample())
  await settle()
  assert.equal(f.feed.data.value.timeframe, '15m')
  const refresh = f.feed.refresh()
  assert.equal(f.feed.data.value, null)
  f.requests[2].reject({ response: { data: { detail: '该日期暂时没有历史 K 线。' } } })
  assert.equal(await refresh, false)
  assert.equal(f.feed.data.value, null)
  assert.equal(f.feed.error.value, '该日期暂时没有历史 K 线。')
  assert.equal(f.timers.size, 0)
  f.unmount()
})

test('changing instrument, bar and historical cutoff aborts old reads and prevents mixed current or other-market results', async () => {
  const f = fixture()
  f.change({ instId: 'BTC-USDT-SWAP', bar: '15m', asOf: cutoff })
  assert.equal(f.requests[0].config.signal.aborted, true)
  const earlier = '2025-10-11T16:00:00.000Z'
  f.change({ instId: 'ETH-USDT', bar: '1H', asOf: earlier })
  assert.equal(f.requests[1].config.signal.aborted, true)
  assert.equal(f.requests[2].path, '/crypto/ETH-USDT/candle-outlook')
  f.requests[2].resolve(sample('ETH-USDT', '1H', earlier))
  await settle()
  f.requests[1].resolve(sample('BTC-USDT-SWAP', '15m'))
  f.requests[0].resolve(sample())
  await settle()
  assert.equal(f.feed.data.value.instId, 'ETH-USDT')
  assert.equal(f.feed.data.value.asOf, earlier)
  f.unmount()
})

test('invalid or future cutoffs clear existing results and do not issue an implicit latest request', async () => {
  const f = fixture()
  f.requests[0].resolve(sample())
  await settle()
  for (const asOf of ['invalid', new Date(Date.now() + 86400000).toISOString()]) {
    f.change({ asOf })
    assert.equal(f.feed.data.value, null)
    assert.ok(f.feed.error.value)
    assert.equal(f.requests.length, 1)
    assert.equal(f.timers.size, 0)
  }
  f.unmount()
})

test('hidden tabs and disposal abort requests, stop polling and discard late responses', async () => {
  const f = fixture()
  f.visibility('hidden')
  assert.equal(f.requests[0].config.signal.aborted, true)
  f.requests[0].resolve(sample())
  await settle()
  assert.equal(f.feed.data.value, null)
  assert.equal(f.timers.size, 0)
  f.visibility('visible')
  assert.equal(f.requests.length, 2)
  f.unmount()
  assert.equal(f.requests[1].config.signal.aborted, true)
  f.requests[1].resolve(sample())
  await settle()
  assert.equal(f.feed.data.value, null)
  assert.equal(f.timers.size, 0)
  assert.equal(f.listeners.size, 0)
  assert.equal(f.watchStopped(), true)
})

test('outlook validation requires the selected closed-price boundary and coherent historical indicators', () => {
  const selected = { instId: 'BTC-USDT', bar: '1D', asOf: cutoff }
  const data = sample()
  assert.equal(validCandleOutlook(data, selected), true)
  const cases = [
    { instId: 'BTC-USDT-SWAP' }, { timeframe: '1m' }, { asOf: '2025-10-13T16:00:00Z' }, { price: 999 },
    { priceTime: '2025-10-12T16:01:00Z' }, { candleCloseTime: '2025-10-13T16:00:00Z' }, { barCount: 0 },
    { indicators: {} }, { indicators: { ...data.indicators, ma120: null } },
    { candles: [{ ...data.candles[0], confirmed: false }, ...data.candles.slice(1)] },
    { candles: [data.candles[0], ...data.candles.slice(2)] },
    { candles: [{ ...data.candles[0], volume: '' }, ...data.candles.slice(1)] },
  ]
  for (const change of cases) assert.equal(validCandleOutlook({ ...data, ...change }, selected), false)
  assert.equal(validCandleOutlook({ ...data, status: 'INSUFFICIENT_DATA', indicators: null, barCount: 119, candles: [data.candles[0], ...data.candles.slice(2)], warning: '历史窗口缺少一根 K 线。' }, selected), true)
})

test('a disabled fixed-four-hour feed aborts its read and does not poll until enabled again', async () => {
  const f = fixture()
  f.change({ bar: '4H', enabled: false })
  assert.equal(f.requests[0].config.signal.aborted, true)
  assert.equal(f.requests.length, 1)
  assert.equal(f.timers.size, 0)
  f.requests[0].resolve(sample())
  await settle()
  assert.equal(f.feed.data.value, null)
  f.change({ enabled: true })
  assert.equal(f.requests.length, 2)
  assert.deepEqual({ ...f.requests[1].config.params }, { bar: '4H' })
  f.requests[1].resolve(sample('BTC-USDT', '4H'))
  await settle()
  assert.equal(f.feed.data.value.timeframe, '4H')
  assert.equal(f.timers.size, 1)
  f.change({ enabled: false })
  assert.equal(f.feed.data.value, null)
  assert.equal(f.timers.size, 0)
  f.visibility('hidden')
  f.visibility('visible')
  assert.equal(f.requests.length, 2)
  f.unmount()
})
