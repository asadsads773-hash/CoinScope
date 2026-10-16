import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import vm from 'node:vm'
import test from 'node:test'
import { ref } from 'vue'
import { advancedMetricSourceUrl, validAdvancedMarketMetrics } from '../src/utils/advancedMarketMetrics.js'

const filename = fileURLToPath(new URL('../src/composables/useAdvancedMarketMetrics.js', import.meta.url))
const source = readFileSync(filename, 'utf8').replace(/^import .*$/gm, '').replace('export function ', 'function ')
const settle = () => new Promise(resolve => setImmediate(resolve))
const timestamp = '2026-10-14T08:00:00Z'
function sample(instId = 'BTC-USDT-SWAP') {
  return { instId, coinSymbol: instId.split('-')[0], updatedAt: timestamp,
    elr: { status: 'UNAVAILABLE', value: null, unit: 'ratio', source: 'OKX_PUBLIC', sourceUrl: 'https://www.okx.com/docs-v5/en/', scope: '未取得同口径储备量', observedAt: null, sourceUpdatedAt: null, reason: '没有可核验的免费交易所储备量，无法计算 ELR。' },
    globalLiquidations: { status: 'READY', period: '24h', unit: 'USD', totalUsd: 14370000, longUsd: 13000000, shortUsd: 1370000, complete: false, approximated: true, source: 'COINALYZE_PUBLIC', sourceUrl: 'https://coinalyze.net/category-all/liquidations/', scope: '提供方覆盖交易所、合约的全部币种汇总', observedAt: timestamp, sourceUpdatedAt: null, warning: '页面显示值经过舍入，并非所有交易所的完整总量。', reason: null },
  }
}
function reference(instId = 'ETH-USDT-SWAP') {
  return { ...sample(instId), elr: { status: 'REFERENCE', canonicalStatus: 'UNAVAILABLE', asset: 'BTC', value: .0936, unit: 'ratio', openInterestBtc: 162239, reserveBtc: 1733337, dataDate: '2026-10-12', asOf: '2026-10-13T00:00:00Z', buildAt: '2026-10-14T06:33:00Z', sourceUpdatedAt: '2026-10-14T06:33:00Z', observedAt: timestamp, source: 'ASKTHETAPE_PUBLIC', sourceUrl: 'https://askthetape.com/m/estimated-leverage-ratio/', scope: 'BTC 独立覆盖参考', venueCoverage: '五个持仓交易场所', reserveCoverage: '六十九个储备钱包口径', warning: '两侧覆盖不同，仅作参考。', reason: '标准 ELR 缺少同覆盖范围的免费储备数据。' } }
}
function fixture() {
  let symbol = 'BTC-USDT-SWAP', mounted, unmount, watched, watchStopped = false, timerIndex = 0
  const requests = [], timers = new Map(), listeners = new Map()
  const document = { visibilityState: 'visible', addEventListener: (name, callback) => listeners.set(name, callback), removeEventListener: name => listeners.delete(name) }
  const window = { setTimeout: (callback, delay) => { const id = ++timerIndex; timers.set(id, { callback, delay }); return id }, clearTimeout: id => timers.delete(id) }
  const api = { get: (path, config) => new Promise((resolve, reject) => requests.push({ path, config, resolve: data => resolve({ data }), reject })) }
  const context = vm.createContext({ ref, api, validAdvancedMarketMetrics, AbortController, document, window, onMounted: callback => { mounted = callback }, onBeforeUnmount: callback => { unmount = callback }, watch: (_, callback) => { watched = callback; return () => { watchStopped = true } } })
  vm.runInContext(`${source}\nglobalThis.useFeed = useAdvancedMarketMetrics`, context, { filename })
  const feed = context.useFeed(() => symbol)
  mounted()
  return { feed, requests, timers, listeners, unmount: () => unmount(), watchStopped: () => watchStopped,
    change(value) { symbol = value; watched() },
    visibility(value) { document.visibilityState = value; listeners.get('visibilitychange')?.() },
  }
}

test('advanced metrics have an independent public poll and retain missing ELR as absent instead of a fabricated zero', async () => {
  const f = fixture()
  assert.equal(f.requests[0].path, '/crypto/BTC-USDT-SWAP/advanced-metrics')
  assert.equal(f.requests[0].config.headers, undefined)
  f.requests[0].resolve(sample())
  await settle()
  assert.equal(f.feed.data.value.elr.value, null)
  assert.equal(f.feed.data.value.elr.status, 'UNAVAILABLE')
  assert.equal(f.feed.data.value.globalLiquidations.complete, false)
  assert.equal(f.feed.data.value.globalLiquidations.approximated, true)
  assert.equal([...f.timers.values()][0].delay, 60000)
  f.unmount()
})

test('symbol changes abort prior advanced reads and cannot mix old coin scope with the new instrument', async () => {
  const f = fixture()
  f.change('ETH-USDT-SWAP')
  assert.equal(f.requests[0].config.signal.aborted, true)
  assert.equal(f.feed.data.value, null)
  f.requests[1].resolve(sample('ETH-USDT-SWAP'))
  await settle()
  f.requests[0].resolve(sample())
  await settle()
  assert.equal(f.feed.data.value.instId, 'ETH-USDT-SWAP')
  assert.equal(f.feed.data.value.coinSymbol, 'ETH')
  f.unmount()
})

test('advanced reads pause with hidden pages and disposal rejects late data and removes every timer', async () => {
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
  f.requests[1].resolve(sample())
  await settle()
  assert.equal(f.feed.data.value, null)
  assert.equal(f.listeners.size, 0)
  assert.equal(f.timers.size, 0)
  assert.equal(f.watchStopped(), true)
})

test('an unavailable provider response preserves explicit reasons and never reuses older ready amounts', async () => {
  const f = fixture()
  f.requests[0].resolve(sample())
  await settle()
  const unavailable = sample()
  unavailable.globalLiquidations = { ...unavailable.globalLiquidations, status: 'UNAVAILABLE', totalUsd: null, longUsd: null, shortUsd: null, observedAt: null, reason: '公开汇总暂时无法读取。' }
  const reading = f.feed.refresh()
  f.requests[1].resolve(unavailable)
  assert.equal(await reading, true)
  assert.equal(f.feed.data.value.globalLiquidations.totalUsd, null)
  assert.equal(f.feed.data.value.globalLiquidations.reason, '公开汇总暂时无法读取。')
  const failed = f.feed.refresh()
  f.requests[2].reject(new Error('Network Error'))
  assert.equal(await failed, false)
  assert.equal(f.feed.data.value, null)
  assert.match(f.feed.error.value, /暂时无法读取/)
  f.unmount()
})

test('advanced schema rejects fake reserve values, complete-world claims and source-less ready amounts', () => {
  const data = sample(), instId = data.instId
  assert.equal(validAdvancedMarketMetrics(data, instId), true)
  assert.equal(validAdvancedMarketMetrics({ ...data, elr: { ...data.elr, value: 0 } }, instId), false)
  assert.equal(validAdvancedMarketMetrics({ ...data, globalLiquidations: { ...data.globalLiquidations, complete: true } }, instId), false)
  assert.equal(validAdvancedMarketMetrics({ ...data, globalLiquidations: { ...data.globalLiquidations, approximated: false } }, instId), false)
  assert.equal(validAdvancedMarketMetrics({ ...data, globalLiquidations: { ...data.globalLiquidations, observedAt: null } }, instId), false)
  assert.equal(validAdvancedMarketMetrics({ ...data, globalLiquidations: { ...data.globalLiquidations, totalUsd: -1 } }, instId), false)
  assert.equal(validAdvancedMarketMetrics({ ...data, globalLiquidations: { ...data.globalLiquidations, status: 'STALE' } }, instId), true)
  // Rounded provider values need not exactly sum after their display precision is lost.
  assert.equal(validAdvancedMarketMetrics({ ...data, globalLiquidations: { ...data.globalLiquidations, shortUsd: 1375000 } }, instId), true)
})

test('source attribution links accept the verified public providers and reject executable or lookalike URLs', () => {
  assert.equal(advancedMetricSourceUrl('https://coinalyze.net/category-all/liquidations/'), 'https://coinalyze.net/category-all/liquidations/')
  for (const value of ['javascript:alert(1)', 'http://coinalyze.net/', 'https://coinalyze.net.evil.example/', undefined]) assert.equal(advancedMetricSourceUrl(value), '')
})

test('BTC independent ELR stays BTC context on an ETH page and audits its ratio and published input dates', () => {
  const data = reference(), instId = data.instId
  assert.equal(validAdvancedMarketMetrics(data, instId), true)
  assert.equal(data.elr.asset, 'BTC')
  assert.equal(validAdvancedMarketMetrics({ ...data, elr: { ...data.elr, asset: 'ETH' } }, instId), false)
  assert.equal(validAdvancedMarketMetrics({ ...data, elr: { ...data.elr, canonicalStatus: 'READY' } }, instId), false)
  assert.equal(validAdvancedMarketMetrics({ ...data, elr: { ...data.elr, value: 1 } }, instId), false)
  assert.equal(validAdvancedMarketMetrics({ ...data, elr: { ...data.elr, reserveBtc: 0 } }, instId), false)
  assert.equal(validAdvancedMarketMetrics({ ...data, elr: { ...data.elr, dataDate: '2026-02-30' } }, instId), false)
  assert.equal(validAdvancedMarketMetrics({ ...data, elr: { ...data.elr, buildAt: null } }, instId), false)
  assert.equal(validAdvancedMarketMetrics({ ...data, elr: { ...data.elr, source: 'UNKNOWN' } }, instId), false)
  assert.equal(advancedMetricSourceUrl(data.elr.sourceUrl), data.elr.sourceUrl)
})
