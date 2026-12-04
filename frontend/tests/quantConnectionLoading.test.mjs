import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import { computed, reactive, ref } from 'vue'
import * as quantLive from '../src/utils/quantLive.js'
import * as quantBacktest from '../src/utils/quantBacktest.js'
import * as quantTuning from '../src/utils/quantTuning.js'
import * as quantSelection from '../src/utils/quantSelection.js'

const script = readFileSync(new URL('../src/views/QuantStrategiesView.vue', import.meta.url), 'utf8')
  .match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')

function fixture(canTrade = true, readOnly = false, canTradeDemo = false) {
  const requests = [], delays = []
  const user = reactive({ canTrade, readOnly, canTradeDemo })
  const document = { visibilityState: 'visible' }
  const context = vm.createContext({
    ref, reactive, computed, AbortController, ...quantLive, ...quantBacktest, ...quantTuning, ...quantSelection,
    useWatchlistPerpetuals: () => ({ options: ref([]), status: ref(''), unavailable: ref(false), retry() {} }),
    useStrategyResearch: () => ({ data: ref(null), loading: ref(false), error: ref('') }),
    useMarketStore: () => ({ watchlist: [] }), paperAccountHeaders: () => ({ 'X-Test-Account': 'test-only' }),
    useRoute: () => ({ query: {} }), defineProps: () => ({ real: false }),
    getCurrentUser: () => user,
    watch() {}, onMounted() {}, onBeforeUnmount() {}, document,
    window: { clearTimeout() {}, setTimeout(callback, delay) { delays.push(delay); return delays.length } },
    api: {
      get(path, config) {
        assert.equal(path, '/quant/live/state')
        return new Promise((resolve, reject) => requests.push({ path, config, resolve: data => resolve({ data }), reject }))
      },
      post() { throw new Error('Connection checks must never send a strategy or order request') },
    },
  })
  vm.runInContext(`${script}\nglobalThis.view = { loadState, stateLoading, stateError, liveState,
    connectionActionLabel, connectionPanelTitle, connectionPanelDescription, connectionHint, canStart,
    startStrategy, stopStrategy, confirmFlatPosition, sessions, account };`, context)
  return { view: context.view, requests, delays, document, user }
}

const unavailable = () => ({ response: { data: { detail: '账户连接暂不可用，请稍后重试。' } } })
const unconfigured = () => ({ sessions: [], instruments: [], connection: { configured: false, connected: false }, pollSeconds: 5 })

test('guests with demo permission read and poll the shared simulation account', async () => {
  const f = fixture(false, true, true)
  const pending = f.view.loadState()
  const session = { sessionId: 'main-strategy', status: 'RUNNING' }
  f.requests[0].resolve({ ...unconfigured(), sessions: [session],
    connection: { configured: true, connected: true, posMode: 'net_mode' },
    exchange: { account: { equity: 1234 } } })
  await pending
  assert.equal(f.view.account.value.equity, 1234)
  assert.equal(f.view.sessions.value[0].sessionId, 'main-strategy')
  assert.equal(f.view.connectionActionLabel.value, '刷新模拟盘')
  assert.equal(f.view.canStart.value, false)
  assert.equal(f.delays.at(-1), 5000)
})

test('initial connection, failed reads and unconfigured accounts have distinct visible states', async () => {
  const f = fixture()
  const pending = f.view.loadState()
  assert.equal(f.view.connectionActionLabel.value, '连接中…')
  assert.equal(f.view.connectionPanelTitle.value, '正在读取模拟盘状态')
  assert.doesNotMatch(f.view.connectionPanelDescription.value, /在服务端配置/)
  f.requests[0].reject(unavailable())
  await pending
  assert.equal(f.view.stateLoading.value, false)
  assert.equal(f.view.connectionActionLabel.value, '重试连接')
  assert.equal(f.view.connectionPanelTitle.value, '模拟盘连接状态尚未确认')
  assert.match(f.view.connectionPanelDescription.value, /连接暂不可用/)
  assert.equal(f.delays.at(-1), 15000)
  assert.equal(f.view.canStart.value, false)

  const retry = f.view.loadState()
  assert.equal(f.view.connectionActionLabel.value, '正在刷新…')
  f.requests[1].resolve(unconfigured())
  await retry
  assert.equal(f.view.stateError.value, '')
  assert.equal(f.view.connectionPanelTitle.value, '连接你的 OKX 模拟盘')
  assert.equal(f.view.connectionActionLabel.value, '重试连接')
  assert.equal(f.view.canStart.value, false)
  assert.equal(f.delays.at(-1), 5000)
})

test('repeated connection failures back off instead of keeping the page in near-continuous loading', async () => {
  const f = fixture()
  for (const delay of [15000, 30000, 60000, 60000, 60000]) {
    const pending = f.view.loadState()
    f.requests.at(-1).reject(unavailable())
    await pending
    assert.equal(f.view.stateLoading.value, false)
    assert.equal(f.delays.at(-1), delay)
  }
  f.document.visibilityState = 'hidden'
  const pending = f.view.loadState()
  f.requests.at(-1).reject(unavailable())
  await pending
  assert.equal(f.delays.length, 5, 'hidden tabs must not schedule another account read')
})

test('late failed account reads cannot overwrite a successful retry or its polling interval', async () => {
  const f = fixture()
  const older = f.view.loadState()
  const newer = f.view.loadState()
  assert.equal(f.requests[0].config.signal.aborted, true)
  f.requests[1].resolve(unconfigured())
  await newer
  f.requests[0].reject(unavailable())
  await older
  assert.equal(f.view.stateError.value, '')
  assert.equal(f.view.connectionPanelTitle.value, '连接你的 OKX 模拟盘')
  assert.equal(f.delays.at(-1), 5000)
})

test('a disconnected demo response backs off even when the API returned HTTP 200', async () => {
  const f = fixture()
  for (const delay of [15000, 30000, 60000, 60000]) {
    const pending = f.view.loadState()
    f.requests.at(-1).resolve({ ...unconfigured(), connection: { configured: true, connected: false, message: '模拟盘网络暂不可用。' } })
    await pending
    assert.equal(f.delays.at(-1), delay)
    assert.equal(f.view.canStart.value, false)
  }
  const recovered = f.view.loadState()
  f.requests.at(-1).resolve({ ...unconfigured(), connection: { configured: true, connected: true, posMode: 'net_mode' } })
  await recovered
  assert.equal(f.delays.at(-1), 5000)
})

test('users without explicit trading permission do not read or operate the shared demo account', async () => {
  for (const canTrade of [false, undefined]) {
    const f = fixture(canTrade)
    if (canTrade === undefined) delete f.user.canTrade
    await f.view.loadState()
    await f.view.startStrategy()
    await f.view.stopStrategy({ sessionId: 'private-session', status: 'RUNNING' })
    assert.equal(f.requests.length, 0)
    assert.equal(f.delays.length, 0)
    assert.equal(f.view.canStart.value, false)
    assert.match(f.view.connectionPanelTitle.value, /没有模拟盘交易权限/)
    assert.match(f.view.connectionPanelDescription.value, /行情研究和策略验证仍可使用/)
    assert.equal(f.view.connectionActionLabel.value, '无交易权限')
  }
})

test('revoked permission clears previous account data and rejects late account snapshots', async () => {
  const f = fixture()
  const older = f.view.loadState()
  f.view.liveState.value = { sessions: [{ sessionId: 'private' }], exchange: { account: { equity: 12345 } }, connection: { connected: true } }
  f.user.canTrade = false
  await f.view.loadState()
  assert.equal(f.requests[0].config.signal.aborted, true)
  f.requests[0].resolve({ sessions: [{ sessionId: 'private' }], connection: { connected: true }, exchange: { account: { equity: 12345 } } })
  await older
  assert.equal(f.view.liveState.value.exchange, null)
  assert.equal(f.view.liveState.value.sessions.length, 0)
  assert.equal(f.delays.length, 0)
})

test('server permission denial removes stale private data', async () => {
  const f = fixture()
  f.view.liveState.value = { sessions: [], exchange: { account: { equity: 12345 } }, connection: { connected: true } }
  const pending = f.view.loadState()
  f.requests[0].reject({ response: { status: 403, data: { detail: '当前账户没有模拟盘交易权限。' } } })
  await pending
  assert.equal(f.view.liveState.value.exchange, null)
  assert.match(f.view.stateError.value, /没有模拟盘交易权限/)
})
