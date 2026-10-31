import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { webcrypto } from 'node:crypto'
import { fileURLToPath } from 'node:url'
import vm from 'node:vm'
import test from 'node:test'
import { ref } from 'vue'
import { createPinia, defineStore, setActivePinia } from 'pinia'

const filename = fileURLToPath(new URL('../src/stores/paperTrading.js', import.meta.url))
const source = readFileSync(filename, 'utf8').replace(/^import .*$/gm, '').replace('export const ', 'const ')
const accountFilename = fileURLToPath(new URL('../src/utils/paperAccount.js', import.meta.url))
const accountSource = readFileSync(accountFilename, 'utf8').replace(/^import .*$/gm, '').replace('export function ', 'function ')
const uuidFilename = fileURLToPath(new URL('../src/utils/browserUuid.js', import.meta.url))
const uuidSource = readFileSync(uuidFilename, 'utf8').replace('export function ', 'function ')
const snapshot = balance => ({ account: { balance }, positions: [], orders: [], trades: [], symbols: ['BTC-USDT'], feeRate: 0.001 })
const authenticatedUser = { username: 'admin', accountId: 'abcdef01-2345-4abc-9def-0123456789ab' }

function createStore(api, localStorage = { getItem: () => null, setItem() {} }, user = authenticatedUser) {
  setActivePinia(createPinia())
  const context = vm.createContext({ defineStore, ref, api, localStorage, crypto: webcrypto, AbortController, getCurrentUser: () => user })
  vm.runInContext(uuidSource, context, { filename: uuidFilename })
  vm.runInContext(accountSource, context, { filename: accountFilename })
  vm.runInContext(`${source}\nglobalThis.createStore = usePaperTradingStore`, context, { filename })
  return context.createStore()
}

function deferred() {
  let resolve
  const promise = new Promise(yes => { resolve = yes })
  return { promise, resolve }
}

test('account reads share a pending request and use the authenticated server account', async () => {
  const response = deferred()
  const calls = []
  let saved
  const storage = { getItem: () => saved, setItem: (_, value) => { saved = value } }
  const store = createStore({ get: (_, config) => { calls.push(config); return response.promise } }, storage)
  const first = store.refresh()
  const second = store.refresh()
  assert.equal(calls.length, 1)
  assert.equal(calls[0].headers['X-Paper-Account'], authenticatedUser.accountId)
  response.resolve({ data: snapshot(100000) })
  assert.equal(await first, true)
  assert.equal(await second, true)
  const reopened = createStore({ get: async (_, config) => { calls.push(config); return { data: snapshot(100000) } } }, storage)
  await reopened.refresh()
  assert.equal(calls[1].headers['X-Paper-Account'], authenticatedUser.accountId)
  assert.equal(saved, undefined)
})

test('a read started before a successful order cannot replace its refreshed account', async () => {
  const oldRead = deferred()
  let count = 0
  let signal
  const order = { orderId: 'PAPER-1', status: 'ALLTRADED' }
  const store = createStore({
    get: (_, config) => {
      count += 1
      if (count === 1) { signal = config.signal; return oldRead.promise }
      return Promise.resolve({ data: snapshot(99000) })
    },
    post: async () => ({ data: order }),
  })
  const pending = store.refresh()
  assert.equal(await store.placeOrder({ clientOrderId: webcrypto.randomUUID() }), order)
  assert.equal(signal.aborted, true)
  oldRead.resolve({ data: snapshot(100000) })
  assert.equal(await pending, false)
  assert.equal(store.state.account.balance, 99000)
  assert.equal(store.actionCount, 0)
})

test('an accepted order remains accepted when its follow-up account read fails', async () => {
  const order = { orderId: 'PAPER-2', status: 'NOTTRADED' }
  const store = createStore({
    get: async () => { throw new Error('账户读取失败') },
    post: async () => ({ data: order }),
  })
  assert.equal(await store.placeOrder({ clientOrderId: webcrypto.randomUUID() }), order)
  assert.equal(store.error, '账户读取失败')
  assert.equal(store.actionCount, 0)
})

test('rejected orders surface server validation without rewriting the account', async () => {
  const store = createStore({
    get: async () => ({ data: snapshot(100000) }),
    post: async () => { throw { response: { status: 409, data: { detail: '可用持仓不足。' } } } },
  })
  await store.refresh()
  await assert.rejects(store.placeOrder({}), error => error.message === '可用持仓不足。' && error.uncertain === false)
  assert.equal(store.state.account.balance, 100000)
  assert.equal(store.actionCount, 0)
})

test('a lost order response is marked uncertain so the UI can retry the same id', async () => {
  const store = createStore({ post: async () => { throw new Error('Network Error') } })
  await assert.rejects(store.placeOrder({ clientOrderId: webcrypto.randomUUID() }), error => error.uncertain === true)
  assert.equal(store.actionCount, 0)
})

test('an anonymous session prevents trading requests', async () => {
  let calls = 0
  const store = createStore({ get: async () => { calls += 1 } }, {
    getItem() { throw new Error('blocked') }, setItem() {},
  }, null)
  assert.equal(await store.refresh(), false)
  assert.equal(await store.refresh(), false)
  assert.equal(calls, 0)
  assert.match(store.error, /重新登录/)
  assert.equal(store.loading, false)
})

test('a caller supplied browser owner cannot replace the authenticated account', async () => {
  let saved = 'invalid-owner'
  const storage = { getItem: () => saved, setItem: (_, value) => { saved = value } }
  let requested
  const store = createStore({ get: async (_, config) => { requested = config.headers['X-Paper-Account']; return { data: snapshot(0) } } }, storage)
  assert.equal(await store.refresh(), true)
  assert.equal(saved, 'invalid-owner')
  assert.equal(requested, authenticatedUser.accountId)
})
