import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { webcrypto } from 'node:crypto'
import { fileURLToPath } from 'node:url'
import vm from 'node:vm'
import test from 'node:test'
import { computed, nextTick, reactive, ref, watch } from 'vue'
import { createPinia, defineStore, setActivePinia } from 'pinia'
import { availableBacktests, backtestTasks, compatibleModels, emaValues, equityDrawdowns, forecastLabels, pendingTask, predictionDefaults,
  predictionIntegerBounds, predictionNumberBounds, taskLabels, taskStatusLabels, validatePredictionConfig } from '../src/utils/prediction.js'

const filename = fileURLToPath(new URL('../src/stores/prediction.js', import.meta.url))
const source = readFileSync(filename, 'utf8').replace(/^import .*$/gm, '').replace('export const ', 'const ')
const accountFilename = fileURLToPath(new URL('../src/utils/paperAccount.js', import.meta.url))
const accountSource = readFileSync(accountFilename, 'utf8').replace(/^import .*$/gm, '').replace('export function ', 'function ')
const uuidFilename = fileURLToPath(new URL('../src/utils/browserUuid.js', import.meta.url))
const uuidSource = readFileSync(uuidFilename, 'utf8').replace('export function ', 'function ')
const authenticatedUser = { username: 'admin', accountId: 'abcdef01-2345-4abc-9def-0123456789ab' }
const snapshot = overrides => ({ instrument: 'BTC-USDT-SWAP', bar: '1H', defaults: predictionDefaults,
  data: { count: 2000, contiguousCount: 2000, gaps: 0, latestCandles: [] }, strategies: [], models: [], predictions: [], tasks: [],
  service: { available: true }, ...overrides })
function createStore(api, localStorage = { getItem: () => null, setItem() {} }, user = authenticatedUser) {
  setActivePinia(createPinia())
  const context = vm.createContext({ defineStore, ref, api, localStorage, crypto: webcrypto, AbortController, compatibleModels, predictionDefaults, getCurrentUser: () => user })
  vm.runInContext(uuidSource, context, { filename: uuidFilename })
  vm.runInContext(accountSource, context, { filename: accountFilename })
  vm.runInContext(`${source}\nglobalThis.createStore = usePredictionStore`, context, { filename })
  return context.createStore()
}
function deferred() { let resolve; const promise = new Promise(yes => { resolve = yes }); return { promise, resolve } }

function createView() {
  const viewFilename = fileURLToPath(new URL('../src/views/PredictionWorkbenchView.vue', import.meta.url))
  const viewSource = readFileSync(viewFilename, 'utf8').match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')
  const workbench = reactive({ state: snapshot({ data: { count: 0, latestCandles: [] } }), loading: false, actionCount: 0 })
  const context = vm.createContext({ computed, nextTick, reactive, ref, watch,
    onMounted() {}, onBeforeUnmount() {}, usePredictionStore: () => workbench,
    availableBacktests, compatibleModels, forecastLabels, pendingTask, predictionDefaults, taskLabels, taskStatusLabels, validatePredictionConfig })
  vm.runInContext(`${viewSource}\nglobalThis.view = { strategyId, modelId, reportId, prediction, selectedModel, report, viewTask, actual }`, context, { filename: viewFilename })
  return { workbench, view: context.view }
}

test('prediction reads and async tasks share the authenticated server owner identifier', async () => {
  let owner
  const calls = []
  const storage = { getItem: () => owner, setItem: (_, value) => { owner = value } }
  const task = { id: 'sync-1', kind: 'SYNC', status: 'QUEUED' }
  const store = createStore({ get: async (path, config) => { calls.push({ path, config }); return { data: snapshot() } },
    post: async (path, payload, config) => { calls.push({ path, payload, config }); return { data: task } } }, storage)
  await store.refresh()
  assert.equal(await store.syncData(2000), task)
  assert.equal(calls[1].path, '/prediction/data/sync')
  assert.equal(calls[1].payload.count, 2000)
  assert.ok(calls.every(call => call.config.headers['X-Paper-Account'] === authenticatedUser.accountId))
  assert.equal(owner, undefined)
})

test('a stale prediction read cannot overwrite an accepted strategy version', async () => {
  const old = deferred()
  let reads = 0
  let oldSignal
  const version = { id: 'rules-2', name: '规则二', config: predictionDefaults }
  const store = createStore({ get: (_, config) => {
    if (++reads === 1) { oldSignal = config.signal; return old.promise }
    return Promise.resolve({ data: snapshot({ strategies: [version] }) })
  }, post: async () => ({ data: version }) })
  const pending = store.refresh()
  await store.saveStrategy({ name: version.name, config: version.config })
  assert.equal(oldSignal.aborted, true)
  old.resolve({ data: snapshot() })
  assert.equal(await pending, false)
  assert.equal(store.state.strategies[0].id, version.id)
})

test('an accepted task stays visible if its follow-up state request fails', async () => {
  const task = { id: 'train-1', kind: 'TRAIN', status: 'QUEUED', strategyId: 'strategy-1' }
  const store = createStore({ get: async () => { throw new Error('状态暂不可用') }, post: async () => ({ data: task }) })
  assert.equal(await store.train('strategy-1'), task)
  assert.equal(store.state.tasks[0].id, task.id)
  assert.equal(pendingTask(store.state.tasks[0]), true)
  assert.equal(store.error, '状态暂不可用')
  assert.equal(store.actionCount, 0)
})

test('predict rejects another rule version model before making a request', async () => {
  let posts = 0
  const store = createStore({ get: async () => ({ data: snapshot({ models: [{ id: 'model-a', strategyId: 'rules-a' }] }) }),
    post: async () => { posts += 1; return { data: {} } } })
  await store.refresh()
  await assert.rejects(store.predict('rules-b', 'model-a'), /当前规则版本/)
  await assert.rejects(store.predict('rules-a', 'missing'), /当前规则版本/)
  assert.equal(posts, 0)
})

test('successful prediction keeps exact immutable strategy and model references', async () => {
  let submitted
  const row = { id: 'prediction-1', modelId: 'model-a', strategyId: 'rules-a', result: { signal: 'WAIT' }, outcome: { status: 'PENDING' } }
  const state = snapshot({ models: [{ id: 'model-a', strategyId: 'rules-a' }] })
  const store = createStore({ get: async () => ({ data: state }), post: async (path, payload) => {
    submitted = { path, payload }; state.predictions = [row]; return { data: row }
  } })
  await store.refresh()
  assert.equal(await store.predict('rules-a', 'model-a'), row)
  assert.equal(submitted.path, '/prediction/predict')
  assert.equal(submitted.payload.strategyId, 'rules-a')
  assert.equal(submitted.payload.modelId, 'model-a')
  assert.equal(store.state.predictions[0].outcome.status, 'PENDING')
})

test('anonymous sessions prevent prediction API requests', async () => {
  let reads = 0
  const store = createStore({ get: async () => { reads += 1 } }, { getItem() { throw new Error('denied') }, setItem() {} }, null)
  assert.equal(await store.refresh(), false)
  assert.equal(await store.refresh(), false)
  assert.equal(reads, 0)
  assert.match(store.error, /重新登录/)
})

test('saved rules reject nonfinite values, numeric booleans, inverted ranges and fractional periods', () => {
  assert.equal(validatePredictionConfig('BTC 1H', predictionDefaults), '')
  for (const value of ['', NaN, Infinity, true, '4']) assert.notEqual(validatePredictionConfig('BTC', { ...predictionDefaults, horizon: value }), '')
  assert.match(validatePredictionConfig('BTC', { ...predictionDefaults, emaFast: 60 }), /快均线/)
  assert.match(validatePredictionConfig('BTC', { ...predictionDefaults, rsiLongMin: 80 }), /RSI/)
  assert.equal(validatePredictionConfig('BTC', { ...predictionDefaults, rsiLongMin: 72 }), '')
  assert.match(validatePredictionConfig('BTC', { ...predictionDefaults, horizon: 4.5 }), /整数/)
  assert.match(validatePredictionConfig('BTC', { ...predictionDefaults, useTrendFilter: 1 }), /开启或关闭/)
})

test('client rule bounds match every supported server parameter range', () => {
  for (const [key, [lower, upper]] of Object.entries(predictionIntegerBounds)) {
    assert.notEqual(validatePredictionConfig('BTC', { ...predictionDefaults, [key]: lower - 1 }), '', key)
    assert.notEqual(validatePredictionConfig('BTC', { ...predictionDefaults, [key]: upper + 1 }), '', key)
  }
  for (const [key, [lower, upper]] of Object.entries(predictionNumberBounds)) {
    assert.notEqual(validatePredictionConfig('BTC', { ...predictionDefaults, [key]: lower - 0.00001 }), '', key)
    assert.notEqual(validatePredictionConfig('BTC', { ...predictionDefaults, [key]: upper + 0.00001 }), '', key)
  }
  assert.match(validatePredictionConfig('', predictionDefaults), /名称/)
  assert.match(validatePredictionConfig('BTC\n训练', predictionDefaults), /控制字符/)
  assert.match(validatePredictionConfig('x'.repeat(101), predictionDefaults), /100/)
  assert.match(validatePredictionConfig('BTC', { ...predictionDefaults, script: 'hello' }), /不支持/)
})

test('report and model selection exclude other rule versions and unfinished jobs', () => {
  const models = [{ id: 'a', strategyId: 'r1' }, { id: 'b', strategyId: 'r2' }]
  assert.deepEqual(compatibleModels(models, 'r1'), [models[0]])
  const tasks = [{ id: 'report-a', kind: 'BACKTEST', status: 'SUCCEEDED', strategyId: 'r1', result: { metrics: {} } },
    { id: 'report-b', kind: 'BACKTEST', status: 'RUNNING', strategyId: 'r1' },
    { id: 'report-c', kind: 'BACKTEST', status: 'SUCCEEDED', strategyId: 'r2', result: { metrics: {} } }]
  assert.deepEqual(backtestTasks(tasks, 'r1'), [tasks[0]])
})

test('persisted reports remain selectable after newer train tasks fill the recent task window', async () => {
  const saved = { id: 'historical-report', kind: 'BACKTEST', status: 'SUCCEEDED', strategyId: 'r1', result: { metrics: { totalReturn: .02 } } }
  const recent = Array.from({ length: 20 }, (_, index) => ({ id: `train-${index}`, kind: 'TRAIN', status: 'SUCCEEDED', strategyId: 'r1' }))
  const store = createStore({ get: async () => ({ data: snapshot({ tasks: recent, backtests: [saved] }) }) })
  await store.refresh()
  assert.equal(availableBacktests(store.state, 'r1')[0].id, saved.id)
  assert.equal(availableBacktests(store.state, 'r2').length, 0)
  assert.equal(backtestTasks(store.state.tasks, 'r1').length, 0)
  assert.equal(availableBacktests({ tasks: [saved] }, 'r1')[0].id, saved.id)
})

test('the first loaded state immediately selects its compatible model/report and displays the stored forecast', async () => {
  const { workbench, view } = createView()
  workbench.state = snapshot({ strategies: [{ id: 'rules-a', name: 'BTC 默认规则', config: predictionDefaults }],
    models: [{ id: 'model-a', strategyId: 'rules-a' }],
    predictions: [{ id: 'prediction-a', strategyId: 'rules-a', modelId: 'model-a', result: { signal: 'WAIT', mlClass: 'SIDEWAYS' } }],
    backtests: [{ id: 'report-a', strategyId: 'rules-a', kind: 'BACKTEST', status: 'SUCCEEDED', result: { metrics: {} } }] })
  await nextTick()
  assert.equal(view.strategyId.value, 'rules-a')
  assert.equal(view.modelId.value, 'model-a')
  assert.equal(view.reportId.value, 'report-a')
  assert.equal(view.prediction.value.signal, 'WAIT')
  assert.equal(view.selectedModel.value.id, 'model-a')
  assert.ok(view.report.value.metrics)
})

test('opening an older completed task preserves its exact version after strategy watchers settle', async () => {
  const { workbench, view } = createView()
  const report = id => ({ id, strategyId: 'rules-b', kind: 'BACKTEST', status: 'SUCCEEDED', result: { metrics: { marker: id } } })
  workbench.state = snapshot({ strategies: [{ id: 'rules-a', name: 'A', config: predictionDefaults }, { id: 'rules-b', name: 'B', config: predictionDefaults }],
    models: [{ id: 'model-a', strategyId: 'rules-a' }, { id: 'model-b-new', strategyId: 'rules-b' }, { id: 'model-b-old', strategyId: 'rules-b' }],
    backtests: [report('report-b-new'), report('report-b-old')] })
  await nextTick()
  await view.viewTask({ id: 'train-old', kind: 'TRAIN', strategyId: 'rules-b', result: { id: 'model-b-old' } })
  await nextTick()
  assert.equal(view.strategyId.value, 'rules-b')
  assert.equal(view.modelId.value, 'model-b-old')
  view.strategyId.value = 'rules-a'
  await nextTick()
  await view.viewTask(report('report-b-old'))
  await nextTick()
  assert.equal(view.reportId.value, 'report-b-old')
  assert.equal(view.report.value.metrics.marker, 'report-b-old')
})

test('EMA rule details use rounded prices and named periods instead of raw object fields', () => {
  const { view } = createView()
  const result = view.actual({ close: 82974.4, emaFast: 82939.784223011, emaSlow: 82885.73067510633 })
  assert.equal(result, '收盘 82,974.4 · EMA 20 82,939.78 · EMA 60 82,885.73')
  assert.doesNotMatch(result, /emaFast|[{}]|784223011/)
})

test('displayed EMA is causal and does not change earlier points when future prices change', () => {
  const candles = [100, 104, 103, 108].map(close => ({ close }))
  const original = emaValues(candles, 3)
  const changed = emaValues([...candles.slice(0, 3), { close: 999 }], 3)
  assert.deepEqual(changed.slice(0, 3), original.slice(0, 3))
  assert.deepEqual(original, [100, 102, 102.5, 105.25])
})

test('equity chart drawdowns use the running peak and preserve negative-equity losses', () => {
  const result = equityDrawdowns([100, 120, 90, 130, -10].map(equity => ({ equity })))
  assert.equal(result[0], 0)
  assert.equal(result[1], 0)
  assert.equal(result[2], -25)
  assert.equal(result[3], 0)
  assert.ok(result[4] < -100)
})
