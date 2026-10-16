import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import vm from 'node:vm'
import test from 'node:test'
import { reactive } from 'vue'
import { metricIv, metricNumber, metricQuantity, metricSigned, orderFlowCoverage, quantMetricError, quantMetricFeeds, quantMetricInstId, quantMetricTimestamp, validQuantMetric } from '../src/utils/quantMarketMetrics.js'

const filename = fileURLToPath(new URL('../src/composables/useQuantMarketMetrics.js', import.meta.url))
const source = readFileSync(filename, 'utf8').replace(/^import .*$/gm, '').replace('export function ', 'function ')
const settle = () => new Promise(resolve => setImmediate(resolve))
const keys = Object.keys(quantMetricFeeds)
const timestamp = '2026-10-11T01:20:00Z'
function sample(key, instId = 'BTC-USDT-SWAP') {
  const coin = instId.split('-')[0]
  const base = { instId, source: 'OKX', updatedAt: timestamp }
  const values = {
    openInterest: { coinSymbol: coin, contracts: 120000, coinVolume: 1200, usdValue: 120000000 },
    funding: { fundingRate: -0.00005, settlementRate: null, fundingTime: '2026-10-11T08:00:00Z', nextFundingTime: '2026-10-11T16:00:00Z', datetime: timestamp, stale: false, warning: null },
    orderFlow: { coinSymbol: coin, marketType: instId.endsWith('-SWAP') ? 'CONTRACTS' : 'SPOT', unit: coin, period: '5m', scope: instId.endsWith('-SWAP') ? '当前永续合约' : '币种全部现货交易对汇总', windowStart: '2026-10-11T01:10:00Z', windowEnd: '2026-10-11T01:20:00Z', buyVolume: 30, sellVolume: 25, delta: 5, cvd: 5, points: [{ timestamp: '2026-10-11T01:10:00Z', buyVolume: 20, sellVolume: 10, delta: 10, cvd: 10 }, { timestamp: '2026-10-11T01:15:00Z', buyVolume: 10, sellVolume: 15, delta: -5, cvd: 5 }], warning: null },
    longShort: { coinSymbol: coin, ratio: 2.125, period: '5m' },
    basis: { spotInstId: `${coin}-USDT`, spotPrice: 100000, swapPrice: 99980, basis: -20, basisPercent: -0.02 },
    orderBook: { depth: 20, bidSize: 60.5, askSize: 39.5, imbalance: 0.21 },
    volume: { coinSymbol: coin, contracts24h: 25000.5, coinVolume24h: 250.005, turnover24h: 25000000, quoteCcy: 'USDT', turnoverComplete: true, turnoverStale: false, warning: null },
    options: { coinSymbol: coin, instFamily: `${coin}-USD`, totalInstrumentCount: 640, totalContracts: 1000.5, totalCoinVolume: 10.005, totalUsdValue: 1000500, referenceExpiry: '2026-10-12T08:00:00Z', referenceStrike: 100000, underlyingPrice: 100005, call: { instId: `${coin}-USD-261012-100000-C`, markIv: 0.4567, bidIv: 0.44, askIv: 0.47, contracts: 50 }, put: { instId: `${coin}-USD-261012-100000-P`, markIv: 0.48, bidIv: 0.47, askIv: 0.49, contracts: 40 }, warning: null },
  }
  return { ...base, ...values[key] }
}

function fixture() {
  let symbol = 'BTC-USDT-SWAP'
  let mounted, unmount, watched
  let watchStopped = false
  let timerId = 0
  const timers = new Map()
  const listeners = new Map()
  const requests = []
  const document = { visibilityState: 'visible', addEventListener: (name, callback) => listeners.set(name, callback), removeEventListener: name => listeners.delete(name) }
  const window = { setTimeout: (callback, delay) => { const id = ++timerId; timers.set(id, { callback, delay }); return id }, clearTimeout: id => timers.delete(id) }
  const api = { get: (path, config) => new Promise((resolve, reject) => requests.push({ path, config, resolve: data => resolve({ data }), reject })) }
  const context = vm.createContext({ reactive, api, quantMetricError, quantMetricFeeds, quantMetricInstId, quantMetricTimestamp, validQuantMetric, AbortController, document, window, onMounted: callback => { mounted = callback }, onBeforeUnmount: callback => { unmount = callback }, watch: (_, callback) => { watched = callback; return () => { watchStopped = true } } })
  vm.runInContext(`${source}\nglobalThis.useFeed = useQuantMarketMetrics`, context, { filename })
  const feed = context.useFeed(() => symbol)
  mounted()
  return { feed, requests, timers, listeners, document, unmount: () => unmount(), watchStopped: () => watchStopped,
    changeSymbol(value) { symbol = value; watched() },
    visibility(value) { document.visibilityState = value; listeners.get('visibilitychange')?.() },
  }
}

test('each market metric reads a separate public endpoint with its own cadence', async () => {
  const f = fixture()
  assert.equal(f.requests.length, keys.length)
  for (const [index, key] of keys.entries()) {
    assert.equal(f.requests[index].path, `/crypto/BTC-USDT-SWAP/${quantMetricFeeds[key].path}`)
    assert.equal(f.requests[index].config.headers, undefined)
    f.requests[index].resolve(sample(key))
  }
  await settle()
  assert.equal(f.timers.size, keys.length)
  assert.deepEqual([...f.timers.values()].map(timer => timer.delay).sort(), keys.map(key => quantMetricFeeds[key].refreshMs).sort())
  for (const key of keys) { assert.equal(f.feed.metrics[key].data.instId, 'BTC-USDT-SWAP'); assert.equal(f.feed.metrics[key].loading, false) }
  f.unmount()
})

test('one unavailable metric clears only its own snapshot and can be retried', async () => {
  const f = fixture()
  keys.forEach((key, index) => f.requests[index].resolve(sample(key)))
  await settle()
  const failed = f.feed.refresh('basis')
  f.requests[keys.length].reject({ response: { data: { detail: '基差行情暂时无法读取。' } } })
  assert.equal(await failed, false)
  assert.equal(f.feed.metrics.basis.data, null)
  assert.equal(f.feed.metrics.basis.error, '基差行情暂时无法读取。')
  assert.equal(f.feed.metrics.longShort.data.ratio, 2.125)
  assert.equal(f.feed.metrics.options.data.call.markIv, 0.4567)
  assert.equal(f.timers.size, keys.length)
  const retry = f.feed.refresh('basis')
  f.requests[keys.length + 1].resolve(sample('basis'))
  assert.equal(await retry, true)
  assert.equal(f.feed.metrics.basis.data.basis, -20)
  assert.equal(f.feed.metrics.basis.error, '')
  f.unmount()
})

test('contract changes clear every metric and ignore every late prior-contract response', async () => {
  const f = fixture()
  f.changeSymbol('ETH-USDT-SWAP')
  for (const [index, key] of keys.entries()) {
    assert.equal(f.requests[index].config.signal.aborted, true)
    assert.equal(f.requests[index + keys.length].path, `/crypto/ETH-USDT-SWAP/${quantMetricFeeds[key].path}`)
    assert.equal(f.feed.metrics[key].data, null)
    f.requests[index + keys.length].resolve(sample(key, 'ETH-USDT-SWAP'))
  }
  await settle()
  keys.forEach((key, index) => f.requests[index].resolve(sample(key)))
  await settle()
  for (const key of keys) assert.equal(f.feed.metrics[key].data.instId, 'ETH-USDT-SWAP')
  assert.equal(f.timers.size, keys.length)
  f.unmount()
})

test('hidden tabs stop all polling and reads; unmount rejects late data and removes listeners', async () => {
  const f = fixture()
  f.visibility('hidden')
  f.requests.forEach(request => assert.equal(request.config.signal.aborted, true))
  keys.forEach((key, index) => f.requests[index].resolve(sample(key)))
  await settle()
  assert.equal(f.timers.size, 0)
  for (const key of keys) assert.equal(f.feed.metrics[key].data, null)
  f.visibility('visible')
  assert.equal(f.requests.length, keys.length * 2)
  f.unmount()
  f.requests.slice(keys.length).forEach(request => assert.equal(request.config.signal.aborted, true))
  keys.forEach((key, index) => f.requests[index + keys.length].resolve(sample(key)))
  await settle()
  for (const key of keys) assert.equal(f.feed.metrics[key].data, null)
  assert.equal(f.timers.size, 0)
  assert.equal(f.listeners.size, 0)
  assert.equal(f.watchStopped(), true)
})

test('new refresh aborts only its prior feed request and older exchange timestamps stay rejected', async () => {
  const f = fixture()
  const newest = f.feed.refresh('orderBook')
  assert.equal(f.requests[keys.indexOf('orderBook')].config.signal.aborted, true)
  assert.equal(f.requests[0].config.signal.aborted, false)
  f.requests[keys.length].resolve(sample('orderBook'))
  assert.equal(await newest, true)
  f.requests[keys.indexOf('orderBook')].resolve({ ...sample('orderBook'), imbalance: -0.3 })
  await settle()
  assert.equal(f.feed.metrics.orderBook.data.imbalance, 0.21)
  const older = f.feed.refresh('orderBook')
  f.requests[keys.length + 1].resolve({ ...sample('orderBook'), imbalance: -0.3, updatedAt: '2026-10-11T01:19:00Z' })
  assert.equal(await older, false)
  assert.equal(f.feed.metrics.orderBook.data.imbalance, 0.21)
  f.unmount()
})

test('invalid metric bounds, missing fields and mismatched instrument units are rejected', () => {
  const instId = 'BTC-USDT-SWAP'
  for (const key of keys) {
    assert.equal(validQuantMetric(key, sample(key), instId), true)
    assert.equal(validQuantMetric(key, sample(key, 'ETH-USDT-SWAP'), instId), false)
    assert.equal(validQuantMetric(key, { ...sample(key), [key === 'funding' ? 'datetime' : 'updatedAt']: 'invalid' }, instId), false)
    if (key !== 'funding') assert.equal(validQuantMetric(key, { ...sample(key), source: 'LOCAL' }, instId), false)
  }
  assert.equal(validQuantMetric('longShort', { ...sample('longShort'), ratio: -1 }, instId), false)
  assert.equal(validQuantMetric('longShort', { ...sample('longShort'), period: '1H' }, instId), false)
  assert.equal(validQuantMetric('basis', { ...sample('basis'), spotPrice: 0 }, instId), false)
  assert.equal(validQuantMetric('basis', { ...sample('basis'), spotInstId: 'BTC-USD' }, instId), false)
  assert.equal(validQuantMetric('orderBook', { ...sample('orderBook'), imbalance: 1.01 }, instId), false)
  assert.equal(validQuantMetric('orderBook', { ...sample('orderBook'), bidSize: 0, askSize: 0 }, instId), false)
  assert.equal(validQuantMetric('volume', { ...sample('volume'), turnover24h: undefined }, instId), false)
  assert.equal(validQuantMetric('volume', { ...sample('volume'), quoteCcy: 'BTC' }, instId), false)
  assert.equal(validQuantMetric('options', { ...sample('options'), call: { ...sample('options').call, markIv: undefined } }, instId), false)
})

test('null provider metrics stay absent, valid zero stays zero, and incomplete turnover remains explicit', () => {
  const instId = 'BTC-USDT-SWAP'
  assert.equal(validQuantMetric('longShort', { ...sample('longShort'), ratio: 0 }, instId), true)
  assert.equal(validQuantMetric('volume', { ...sample('volume'), turnover24h: null, turnoverComplete: false, warning: '成交额窗口尚未完整。' }, instId), true)
  assert.equal(validQuantMetric('options', { ...sample('options'), totalContracts: 0, totalCoinVolume: null, totalUsdValue: null, referenceExpiry: null, referenceStrike: null, underlyingPrice: null, call: null, put: null }, instId), true)
  assert.equal(metricNumber(null), '—')
  assert.equal(metricNumber(undefined), '—')
  assert.equal(metricNumber(0), '0.00')
  assert.equal(metricQuantity(1000.5001), '1,000.5001')
  assert.equal(metricQuantity(null), '—')
})

test('IV fractions convert once to percentage; signed basis and OBI keep their direction', () => {
  assert.equal(metricIv(0.4567), '45.67%')
  assert.equal(metricIv(0), '0.00%')
  assert.equal(metricIv(null), '—')
  assert.equal(metricSigned(-20), '-20.00')
  assert.equal(metricSigned(0.21, 4), '+0.2100')
  assert.equal(metricSigned(0), '0.00')
  assert.equal(metricSigned(undefined), '—')
})

test('spot pages map derivative feeds to the related perpetual and keep their own spot order flow', async () => {
  const f = fixture()
  f.changeSymbol('ETH-USDT')
  for (const [index, key] of keys.entries()) {
    const instId = key === 'orderFlow' ? 'ETH-USDT' : 'ETH-USDT-SWAP'
    assert.equal(f.requests[index + keys.length].path, `/crypto/${instId}/${quantMetricFeeds[key].path}`)
    f.requests[index + keys.length].resolve(sample(key, instId))
  }
  await settle()
  assert.equal(f.feed.metrics.openInterest.data.instId, 'ETH-USDT-SWAP')
  assert.equal(f.feed.metrics.orderFlow.data.instId, 'ETH-USDT')
  assert.equal(f.feed.metrics.orderFlow.data.marketType, 'SPOT')
  keys.forEach((key, index) => f.requests[index].resolve(sample(key)))
  await settle()
  assert.equal(f.feed.metrics.orderFlow.data.coinSymbol, 'ETH')
  f.unmount()
})

test('unsupported and removed currencies stop research polling without requesting unavailable feeds', async () => {
  const f = fixture()
  keys.forEach((key, index) => f.requests[index].resolve(sample(key)))
  await settle()
  for (const instId of ['SOL-USDT-SWAP', 'XRP-USDT', 'QQQ-USDT-SWAP', 'XAUT-USDT', 'XAU-USDT-SWAP']) {
    f.changeSymbol(instId)
    await settle()
    assert.equal(f.requests.length, keys.length)
    assert.equal(f.timers.size, 0)
    for (const key of keys) { assert.equal(f.feed.metrics[key].data, null); assert.equal(quantMetricInstId(key, instId), null) }
  }
  f.unmount()
})

test('CVD requires consistent signed bucket deltas, accumulation, totals and ordered window timestamps', () => {
  const instId = 'BTC-USDT-SWAP'
  const snapshot = sample('orderFlow')
  assert.equal(validQuantMetric('orderFlow', snapshot, instId), true)
  for (const change of [
    { unit: 'USDT' }, { marketType: 'SPOT' }, { buyVolume: 31 }, { cvd: 6 }, { delta: 6 },
    { windowEnd: snapshot.windowStart }, { points: [] },
    { points: [snapshot.points[1], snapshot.points[0]] },
    { points: [{ ...snapshot.points[0], delta: -10 }, snapshot.points[1]] },
    { points: [snapshot.points[0], { ...snapshot.points[1], cvd: 15 }] },
    { points: [snapshot.points[0], { ...snapshot.points[1], timestamp: snapshot.windowEnd }] },
  ]) assert.equal(validQuantMetric('orderFlow', { ...snapshot, ...change }, instId), false)
  assert.equal(validQuantMetric('orderFlow', sample('orderFlow', 'BTC-USDT'), 'BTC-USDT'), true)
})

test('funding percentages accept negative rates and reject malformed timestamps or nonfinite values', () => {
  const instId = 'BTC-USDT-SWAP'
  const snapshot = sample('funding')
  assert.equal(validQuantMetric('funding', snapshot, instId), true)
  assert.equal(metricSigned(snapshot.fundingRate * 100, 4), '-0.0050')
  assert.equal(validQuantMetric('funding', { ...snapshot, fundingRate: NaN }, instId), false)
  assert.equal(validQuantMetric('funding', { ...snapshot, fundingTime: '' }, instId), false)
  assert.equal(validQuantMetric('funding', { instId, fundingRate: 0, datetime: timestamp, stale: false }, instId), true)
  assert.equal(validQuantMetric('openInterest', { ...sample('openInterest'), coinVolume: null, usdValue: null }, instId), true)
})

test('CVD keeps a shortened contiguous suffix explicit and does not count discarded valid buckets as missing', () => {
  const full = sample('orderFlow')
  const suffix = { ...full, windowStart: full.points[1].timestamp, buyVolume: 10, sellVolume: 15, delta: -5, cvd: -5,
    points: [{ ...full.points[1], cvd: -5 }], expectedBuckets: 5, availableBuckets: 1, missingBuckets: 1, complete: false,
  }
  assert.equal(validQuantMetric('orderFlow', suffix, full.instId), true)
  assert.deepEqual(orderFlowCoverage(suffix), { available: 1, expected: 5, missing: 1, complete: false })
  assert.equal(validQuantMetric('orderFlow', { ...suffix, points: [full.points[1]] }, full.instId), false)
  assert.equal(validQuantMetric('orderFlow', { ...suffix, complete: true }, full.instId), false)
  assert.equal(validQuantMetric('orderFlow', { ...suffix, availableBuckets: 2 }, full.instId), false)
  assert.equal(validQuantMetric('orderFlow', { ...suffix, missingBuckets: 5 }, full.instId), false)
  assert.equal(validQuantMetric('orderFlow', { ...full, expectedBuckets: 2, availableBuckets: 2, missingBuckets: 0, complete: true }, full.instId), true)
  assert.deepEqual(orderFlowCoverage(full), { available: 2, expected: 2, missing: 0, complete: true })
})

test('unmarked interior gaps cannot become a complete CVD chart and gap failures explain the missing window', async () => {
  const full = sample('orderFlow')
  assert.equal(validQuantMetric('orderFlow', { ...full, windowEnd: '2026-10-11T01:25:00Z', points: [full.points[0], { ...full.points[1], timestamp: '2026-10-11T01:20:00Z' }] }, full.instId), false)
  const f = fixture()
  keys.forEach((key, index) => f.requests[index].resolve(sample(key)))
  await settle()
  const reading = f.feed.refresh('orderFlow')
  f.requests[keys.length].reject({ response: { data: { detail: 'OKX 主动成交量窗口存在缺失桶，CVD 暂不展示。' } } })
  assert.equal(await reading, false)
  assert.equal(f.feed.metrics.orderFlow.data, null)
  assert.match(f.feed.metrics.orderFlow.error, /缺桶.*连续 CVD/)
  assert.match(f.feed.metrics.orderFlow.error, /不会按 0/)
  assert.ok(f.feed.metrics.openInterest.data)
  f.unmount()
})
