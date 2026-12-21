import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import vm from 'node:vm'
import test from 'node:test'
import { computed, defineAsyncComponent, effectScope, nextTick, reactive, ref, watch } from 'vue'
import { researchInputRows, researchPercent, researchSignalValue, validStrategyResearch } from '../src/utils/strategyResearch.js'
import { isResearchInstrument } from '../src/utils/researchInstruments.js'

const filename = fileURLToPath(new URL('../src/composables/useStrategyResearch.js', import.meta.url))
const source = readFileSync(filename, 'utf8').replace(/^import .*$/gm, '').replace('export function ', 'function ')
const settle = () => new Promise(resolve => setImmediate(resolve))
const timestamp = '2026-10-12T05:00:00Z'
function sample(instId = 'BTC-USDT-SWAP', bar = '15m') {
  const candidate = (id, priority, executionMode) => ({ id, priority, executionMode, name: id, signal: 'flat', value: 0, detail: '默认参数观察', dataReady: true })
  return { instId, bar, updatedAt: timestamp, regime: { state: 'trend', adx: 27.3, plusDi: 31, minusDi: 12, selectedStrategy: 'tsmom' },
    signals: ['adx-regime', 'tsmom', 'zscore-reversion', 'supertrend', 'squeeze'].map((id, index) => candidate(id, index < 3 ? 'P0' : 'P1', 'live')),
    risk: { annualizedVolatility: .5, targetVolatility: .2, positionFactor: .4, maxPosition: 1, mode: 'relative-units', detail: '按相对单位缩放' },
    research: ['order-flow', 'funding', 'stat-arb'].map(id => candidate(id, 'P2', 'research')),
    dataChecks: [{ key: 'candles', status: 'ready', detail: '连续已收盘行情' }, { key: 'orderFlow', status: 'stale', detail: '统计有延迟' }],
  }
}

function fixture(options, clock = { now: Date.now }) {
  let selected = { instId: 'BTC-USDT-SWAP', bar: '15m' }
  let mounted, unmount, watched, watchStopped = false, nextTimer = 0
  const timers = new Map(), listeners = new Map(), requests = []
  const document = { visibilityState: 'visible', addEventListener: (name, callback) => listeners.set(name, callback), removeEventListener: name => listeners.delete(name) }
  const window = { setTimeout: (callback, delay) => { const id = ++nextTimer; timers.set(id, { callback, delay }); return id }, clearTimeout: id => timers.delete(id) }
  const api = { get: (path, config) => new Promise((resolve, reject) => requests.push({ path, config, resolve: data => resolve({ data }), reject })) }
  const context = vm.createContext({ ref, api, validStrategyResearch, isResearchInstrument, AbortController, document, window, onMounted: callback => { mounted = callback }, onBeforeUnmount: callback => { unmount = callback }, watch: (_, callback) => { watched = callback; return () => { watchStopped = true } } })
  context.performance = clock
  vm.runInContext(`${source}\nglobalThis.useFeed = useStrategyResearch`, context, { filename })
  const feed = context.useFeed(() => selected, options)
  mounted()
  return { feed, requests, timers, listeners, unmount: () => unmount(), watchStopped: () => watchStopped,
    change(instId, bar) { selected = { instId, bar }; watched() },
    visibility(value) { document.visibilityState = value; listeners.get('visibilitychange')?.() },
  }
}

test('research reads only the selected instrument and bar without execution or private account headers', async () => {
  const f = fixture()
  assert.equal(f.requests[0].path, '/quant/research')
  assert.deepEqual({ ...f.requests[0].config.params }, { instId: 'BTC-USDT-SWAP', bar: '15m' })
  assert.equal(f.requests[0].config.headers, undefined)
  f.requests[0].resolve(sample())
  await settle()
  assert.equal(f.feed.data.value.regime.selectedStrategy, 'tsmom')
  assert.equal(f.feed.loading.value, false)
  assert.equal([...f.timers.values()][0].delay, 30000)
  assert.equal(f.requests.length, 1)
  f.unmount()
})

test('instrument and timeframe changes clear the old panel and reject late responses even if transport ignores abort', async () => {
  const f = fixture()
  f.change('ETH-USDT-SWAP', '4H')
  assert.equal(f.requests[0].config.signal.aborted, true)
  assert.equal(f.feed.data.value, null)
  assert.deepEqual({ ...f.requests[1].config.params }, { instId: 'ETH-USDT-SWAP', bar: '4H' })
  f.requests[1].resolve(sample('ETH-USDT-SWAP', '4H'))
  await settle()
  f.requests[0].resolve(sample())
  await settle()
  assert.equal(f.feed.data.value.instId, 'ETH-USDT-SWAP')
  assert.equal(f.feed.data.value.bar, '4H')
  f.change('ETH-USDT-SWAP', '1H')
  assert.equal(f.feed.data.value, null)
  f.requests[2].resolve(sample('ETH-USDT-SWAP', '1H'))
  await settle()
  assert.equal(f.feed.data.value.bar, '1H')
  f.unmount()
})

test('hidden tabs and disposal stop research polling and ignore pending responses', async () => {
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

test('unavailable reads clear prior diagnostics and allow a read-only retry', async () => {
  const f = fixture()
  f.requests[0].resolve(sample())
  await settle()
  const failed = f.feed.refresh()
  f.requests[1].reject({ response: { data: { detail: '历史不足，等待行情补齐。' } } })
  assert.equal(await failed, false)
  assert.equal(f.feed.data.value, null)
  assert.equal(f.feed.error.value, '历史不足，等待行情补齐。')
  const retry = f.feed.refresh()
  f.requests[2].resolve(sample())
  assert.equal(await retry, true)
  assert.equal(f.feed.error.value, '')
  f.unmount()
})

test('older closed-bar diagnostics cannot replace current diagnostics and invalid selections make no request', async () => {
  const f = fixture()
  f.requests[0].resolve(sample())
  await settle()
  const older = f.feed.refresh()
  f.requests[1].resolve({ ...sample(), updatedAt: '2026-10-12T04:45:00Z' })
  assert.equal(await older, false)
  assert.equal(f.feed.data.value.updatedAt, timestamp)
  f.change('SOL-USDT-SWAP', '15m')
  assert.equal(f.requests.length, 2)
  f.change('BTC-USDT-SWAP', '1m')
  assert.equal(f.requests.length, 2)
  assert.equal(f.feed.data.value, null)
  assert.equal(f.timers.size, 0)
  f.unmount()
})

test('research removes minute selection and normalizes old links without losing instrument or query', async () => {
  const view = readFileSync(new URL('../src/views/MarketResearchView.vue', import.meta.url), 'utf8')
    .match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')
  const route = reactive({ query: { instId: 'ETH-USDT-SWAP', bar: '1m', source: 'saved-link' } })
  const replacements = []
  const context = vm.createContext({ computed, defineAsyncComponent, ref, watch, isResearchInstrument,
    useWatchlistPerpetuals: () => ({ options: ref([{ instId: 'ETH-USDT-SWAP' }]), status: ref(''), unavailable: ref(false), retry() {} }),
    useRoute: () => route, useRouter: () => ({ replace: target => { replacements.push(target); route.query = { ...target.query }; return Promise.resolve() } }),
    useMarketStore: () => ({ watchlist: [] }),
  })
  const scope = effectScope()
  try {
    scope.run(() => vm.runInContext(`${view}\nglobalThis.view = { bars, bar, instId, fusion, section, updateSelection }`, context))
    await nextTick()
    assert.deepEqual(Array.from(context.view.bars, item => item.value), ['15m', '1H', '4H'])
    assert.equal(context.view.bar.value, '15m')
    assert.equal(context.view.instId.value, 'ETH-USDT-SWAP')
    assert.equal(route.query.bar, '15m')
    assert.equal(route.query.source, 'saved-link')
    route.query = context.view.section('fusion').query
    assert.equal(context.view.fusion.value, true)
    assert.equal(route.query.instId, 'ETH-USDT-SWAP')
    route.query = context.view.section(undefined).query
    assert.equal(context.view.fusion.value, false)
    assert.equal(route.query.source, 'saved-link')
    assert.equal(replacements.length, 1)
    assert.equal(route.query.tab, 'market')
    assert.equal(context.view.section('fusion').name, 'quant-research')
    route.query = { ...route.query, marketBar: '4H', bar: '1H', templateId: 'sample' }
    await nextTick()
    assert.equal(context.view.bar.value, '4H')
    await context.view.updateSelection('BTC-USDT-SWAP')
    assert.equal(route.query.instId, 'ETH-USDT-SWAP')
    assert.equal(route.query.bar, '1H')
    assert.equal(route.query.marketInstId, 'BTC-USDT-SWAP')
    assert.equal(route.query.marketBar, '4H')
    route.query = { instId: 'ETH-USDT-SWAP', bar: '4H' }
    await nextTick()
    assert.equal(context.view.bar.value, '4H')
  } finally { scope.stop() }
})

test('research schema keeps P2 read-only and rejects mixed instruments, missing signals and impossible risk factors', () => {
  const data = sample()
  const valid = value => validStrategyResearch(value, data.instId, data.bar)
  assert.equal(valid(data), true)
  for (const update of [{ instId: 'ETH-USDT-SWAP' }, { bar: '1H' }, { updatedAt: 'invalid' }, { signals: data.signals.slice(1) }, { research: data.research.slice(1) }, { regime: { ...data.regime, adx: 101 } }, { risk: { ...data.risk, positionFactor: 1.1 } }, { research: [{ ...data.research[0], executionMode: 'live' }, ...data.research.slice(1)] }, { research: [{ ...data.research[0], dataReady: false, signal: 'long' }, ...data.research.slice(1)] }]) assert.equal(valid({ ...data, ...update }), false)
  const unavailable = data.research.map(row => ({ ...row, signal: 'unavailable', value: null, dataReady: false }))
  assert.equal(valid({ ...data, research: unavailable }), true)
})

test('ratio percentages and research input diagnostics remain explicit without inventing missing values', () => {
  assert.equal(researchPercent(.2), '20.00%')
  assert.equal(researchPercent(null), '—')
  assert.equal(researchSignalValue({ id: 'funding', value: -.0001 }), '预估费率 -0.01%')
  assert.equal(researchSignalValue({ id: 'tsmom', value: .035 }), '窗口收益 3.50%')
  const rows = researchInputRows({ hedgeRatio: 1.2, returnCorrelation: .42, halfLifeBars: null, diagnosticPass: false, cointegrationValidated: false, executionReady: false })
  assert.deepEqual(rows.map(row => row.label), ['对冲系数', '收益相关系数', '残差半衰期（K 线）', '相关性与回归诊断', '正式协整检验'])
  assert.deepEqual(rows.map(row => row.value), ['1.2', '0.42', '—', '未通过', '未验证'])
})

test('new favourite contracts request real candles and preserve unsupported P2 without rejecting the available P0/P1 report', async () => {
  const f = fixture()
  f.change('DOGE-USDT-SWAP', '15m')
  assert.equal(f.requests.length, 2)
  const data = sample('DOGE-USDT-SWAP')
  data.research = data.research.map(row => ({ ...row, signal: 'unsupported', value: null, dataReady: false }))
  data.dataChecks.push({ key: 'pairedCandles', status: 'unsupported', detail: '配对模型仅适用于 BTC / ETH。' })
  f.requests[1].resolve(data)
  await settle()
  assert.equal(f.feed.data.value.instId, 'DOGE-USDT-SWAP')
  assert.equal(f.feed.data.value.signals.length, 5)
  assert.equal(f.feed.data.value.research[2].signal, 'unsupported')
  assert.equal(researchSignalValue(data.research[2]), '暂无适用数据')
  assert.equal(validStrategyResearch({ ...data, signals: [{ ...data.signals[0], signal: 'unsupported', dataReady: false, value: null }, ...data.signals.slice(1)] }, data.instId, data.bar), false)
  f.unmount()
})

test('read-only preview is revalidated, isolated by selection, invalidated on failure and expires', async () => {
  let elapsed = 0
  const f = fixture({previewScope:{}}, {now:()=>elapsed})
  const current = () => ({...sample(),dataRange:{end:new Date((Math.floor(Date.now()/900000)-1)*900000).toISOString()}})
  f.requests[0].resolve(current())
  await settle()
  f.change('ETH-USDT-SWAP','15m')
  assert.equal(f.feed.data.value,null)
  f.change('BTC-USDT-SWAP','4H')
  assert.equal(f.feed.data.value,null)
  f.change('BTC-USDT-SWAP','15m')
  assert.equal(f.feed.data.value.instId,'BTC-USDT-SWAP')
  assert.equal(f.feed.loading.value,true)
  f.requests.at(-1).reject(new Error())
  await settle()
  f.change('BTC-USDT-SWAP','15m')
  assert.equal(f.feed.data.value,null)
  f.requests.at(-1).resolve(current())
  await settle()
  elapsed = 15001
  f.change('BTC-USDT-SWAP','15m')
  assert.equal(f.feed.data.value,null)
  f.requests.at(-1).resolve({...sample(),dataRange:{end:new Date(Date.now()-3600000).toISOString()}})
  await settle()
  f.change('BTC-USDT-SWAP','15m')
  assert.equal(f.feed.data.value,null)
  f.unmount()
})
