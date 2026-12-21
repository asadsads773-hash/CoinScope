import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import { onScopeDispose, ref, shallowRef } from 'vue'
import { createPinia, defineStore, setActivePinia } from 'pinia'
import { isRemovedInstrument, isValidInstrument, normalizeInstId } from '../src/utils/instruments.js'

const accountId = 'abcdef01-2345-4abc-9def-0123456789ab'
const user = { username: 'admin', accountId }
const source = name => readFileSync(new URL(`../src/${name}`, import.meta.url), 'utf8').replace(/^import .*$/gm, '').replace(/^export /gm, '')
const snapshot = (account = null, csrfToken = 'csrf-one') => ({ user: account, csrfToken, configured: true })

function runtime() {
  const requests = [], navigations = [], events = []
  let server = snapshot()
  let failure
  const client = {
    async get(path) { requests.push({ method: 'GET', path }); if (failure) throw failure; return { data: server } },
    async post(path, body, config) {
      requests.push({ method: 'POST', path, body, config })
      if (failure) throw failure
      if (path === '/login') server = snapshot(user, 'csrf-two')
      return { data: server }
    },
  }
  const context = vm.createContext({
    shallowRef, URL, Event, axios: { create: config => { client.config = config; return client } },
    window: { dispatchEvent: event => events.push(event.type), location: { pathname: '/quant-strategies', search: '?tab=live', hash: '', replace: path => navigations.push(path) } },
  })
  vm.runInContext(`${source('utils/authSession.js')}\nglobalThis.auth = { authSession, refreshSession, getCurrentUser, getCsrfToken, getSessionGeneration, login, logout, expireSession, finishLogin, safeReturnPath }`, context)
  return { ...context.auth, client, requests, navigations, events, server: value => { server = value }, fail: value => { failure = value } }
}

test('initial session reads share a request and keep Cookie credentials enabled', async () => {
  const auth = runtime()
  assert.equal(auth.client.config.withCredentials, true)
  const first = auth.refreshSession(), second = auth.refreshSession()
  assert.equal(first, second)
  assert.equal((await first).user, null)
  assert.equal(auth.requests.length, 1)
  await auth.refreshSession()
  assert.equal(auth.requests.length, 1)
})

test('login submits the current CSRF token once and retains the rotated token in memory', async () => {
  const auth = runtime()
  await auth.login(' admin ', 'test password')
  assert.equal(auth.requests.length, 2)
  assert.equal(auth.requests[1].body.username, 'admin')
  assert.equal(auth.requests[1].config.headers['X-CSRF-TOKEN'], 'csrf-one')
  assert.equal(auth.getCurrentUser().accountId, accountId)
  assert.equal(auth.getCsrfToken(), 'csrf-two')
})

test('session generations advance on login, same-account re-login and session clearing', async () => {
  const auth = runtime()
  assert.equal(auth.getSessionGeneration(), 0)
  await auth.refreshSession()
  assert.equal(auth.getSessionGeneration(), 0)
  await auth.login('admin', 'test password')
  assert.equal(auth.getSessionGeneration(), 1)
  await auth.refreshSession(true)
  assert.equal(auth.getSessionGeneration(), 1)
  await auth.login('admin', 'test password')
  assert.equal(auth.getSessionGeneration(), 2)
  auth.server(snapshot(user, 'csrf-three'))
  await auth.refreshSession(true)
  assert.equal(auth.getSessionGeneration(), 3)
  auth.server(snapshot())
  await auth.refreshSession(true)
  assert.equal(auth.getSessionGeneration(), 3)
  auth.expireSession()
  assert.equal(auth.getSessionGeneration(), 4)
})

test('a failed login is never retried and does not create an authenticated user', async () => {
  const auth = runtime()
  await auth.refreshSession()
  auth.client.post = async () => { auth.requests.push({ method: 'POST' }); throw { response: { status: 401 } } }
  await assert.rejects(auth.login('admin', 'wrong'))
  assert.equal(auth.requests.filter(request => request.method === 'POST').length, 1)
  assert.equal(auth.getCurrentUser(), null)
})

test('logout clears session memory and queued background tasks before full navigation', async () => {
  const auth = runtime()
  await auth.login('admin', 'test password')
  await auth.logout()
  assert.equal(auth.requests.at(-1).config.headers['X-CSRF-TOKEN'], 'csrf-two')
  assert.equal(auth.getCurrentUser(), null)
  assert.equal(auth.getCsrfToken(), '')
  assert.deepEqual(auth.events, ['coinscope:session-ended'])
  assert.deepEqual(auth.navigations, ['/login'])
})

test('repeated unauthorized failures redirect once and preserve the internal destination', () => {
  const auth = runtime()
  auth.expireSession(); auth.expireSession()
  assert.equal(auth.navigations.length, 1)
  assert.equal(auth.navigations[0], '/login?expired=1&redirect=%2Fquant-strategies%3Ftab%3Dlive')
})

test('logout from an expired CSRF session confirms expiry without replaying the write', async () => {
  const auth = runtime()
  await auth.login('admin', 'test password')
  auth.server(snapshot())
  let posts = 0
  auth.client.post = async () => { posts++; throw { response: { status: 403 } } }
  await auth.logout()
  assert.equal(posts, 1)
  assert.equal(auth.getCurrentUser(), null)
  assert.deepEqual(auth.navigations, ['/login'])
})

test('return paths reject external origins, backslashes and login loops', () => {
  const auth = runtime()
  for (const value of ['https://evil.example', '//evil.example', '/\\evil.example', '/login', '/login?redirect=/', '/a/../login', ['//evil.example'], '/\nevil']) assert.equal(auth.safeReturnPath(value), '/')
  assert.equal(auth.safeReturnPath('/markets/BTC-USDT?bar=4H#chart'), '/markets/BTC-USDT?bar=4H#chart')
})

test('legacy watchlist and pending changes can be claimed by only one authenticated account', () => {
  const values = new Map([['coinscope.watchlist', '["DOGE-USDT"]'], ['coinscope.watchlist.pending', '{"DOGE-USDT":{"operation":"add"}}']])
  let current = user
  const context = vm.createContext({ getCurrentUser: () => current, localStorage: { getItem: key => values.get(key) ?? null, setItem: (key, value) => values.set(key, value) } })
  vm.runInContext(`${source('utils/accountStorage.js')}\nglobalThis.storage = { accountWatchlistKeys, claimLegacyWatchlist }`, context)
  const first = context.storage.accountWatchlistKeys()
  context.storage.claimLegacyWatchlist(first)
  assert.equal(values.get(first.watchlist), '["DOGE-USDT"]')
  assert.ok(values.get(first.pending))
  current = { accountId: '12345678-1234-4abc-9def-0123456789ab' }
  const second = context.storage.accountWatchlistKeys()
  context.storage.claimLegacyWatchlist(second)
  assert.notEqual(first.watchlist, second.watchlist)
  assert.equal(values.has(second.watchlist), false)
  assert.equal(values.has(second.pending), false)
  assert.equal(values.get('coinscope.watchlist.legacy-owner'), accountId)
})

test('protected navigation waits for Cookie session and does not mount a guest view', async () => {
  let guard, finish
  const pending = new Promise(resolve => { finish = resolve })
  const context = vm.createContext({ createWebHistory: () => ({}), createRouter: options => ({ ...options, beforeEach: value => { guard = value } }), refreshSession: () => pending, safeReturnPath: value => value || '/', isRemovedInstrument: () => false, normalizeInstId: value => value })
  vm.runInContext(source('router/index.js').replace('default router', ''), context)
  const navigation = guard({ name: 'quant-strategies', fullPath: '/quant-strategies?tab=live' })
  finish(snapshot())
  const destination = await navigation
  assert.equal(destination.name, 'login')
  assert.equal(destination.query.redirect, '/quant-strategies?tab=live')
})

test('a changed Cookie account stops watchlist migration before sending the old account pending operations', async () => {
  let current = user
  let expired = 0
  const requests = []
  const values = new Map([['coinscope.watchlist', '["DOGE-USDT"]'], ['coinscope.watchlist.pending', '{"DOGE-USDT":{"operation":"add","token":"old"}}']])
  const timers = new Map()
  let nextTimer = 0
  setActivePinia(createPinia())
  const context = vm.createContext({
    defineStore, onScopeDispose, ref, AbortController, isRemovedInstrument, isValidInstrument, normalizeInstId,
    getCurrentUser: () => current, refreshSession: async () => ({ user: current }), expireSession: () => { expired++ }, archiveError: ref(''),
    localStorage: { getItem: key => values.get(key) ?? null, setItem: (key, value) => values.set(key, value) },
    window: { addEventListener() {}, removeEventListener() {}, setTimeout: (fn, delay) => { timers.set(++nextTimer, { fn, delay }); return nextTimer }, clearTimeout: id => timers.delete(id) },
    document: { addEventListener() {}, removeEventListener() {}, visibilityState: 'visible' },
    api: {
      post: async (path, body, config) => { requests.push({ path, body, config }); return { data: { instIds: ['DOGE-USDT'] } } },
      get: async (path, config) => { requests.push({ path, config }); return { data: { instIds: ['DOGE-USDT'] } } },
    },
  })
  vm.runInContext(`${source('utils/accountStorage.js')}\n${source('stores/market.js')}\nglobalThis.market = useMarketStore()`, context)
  await context.market.syncSavedWatchlist()
  assert.equal(requests[0].config.headers['X-Session-Account'], accountId)
  const before = requests.length
  current = { username: 'other', accountId: '12345678-1234-4abc-9def-0123456789ab' }
  assert.equal(await context.market.syncSavedWatchlist(), false)
  assert.equal(requests.length, before)
  assert.equal(expired, 1)
  assert.equal(values.has(`coinscope.watchlist:${current.accountId}`), false)
  context.market.$dispose()
})

test('write CSRF failures check the matching session safely and never replay the failed write', async () => {
  let requestInterceptor, failureInterceptor
  let sessionReads = 0, expired = 0
  let generation = 0
  const context = vm.createContext({
    axios: { create: () => ({ interceptors: { request: { use: value => { requestInterceptor = value } }, response: { use: (_success, value) => { failureInterceptor = value } } } }) },
    getCsrfToken: () => 'csrf-current',
    getCurrentUser: () => user,
    getSessionGeneration: () => generation,
    refreshSession: async () => { sessionReads++; return { user: null } },
    expireSession: () => { generation++; expired++ },
  })
  vm.runInContext(source('utils/api.js').replace('default api', ''), context)
  const headers = new Map()
  requestInterceptor({ method: 'post', headers })
  assert.equal(headers.get('X-Session-Account'), accountId)
  assert.equal(headers.get('X-Session-Generation'), '0')
  assert.equal(headers.get('X-CSRF-TOKEN'), 'csrf-current')
  const failure = { response: { status: 403 }, config: { headers } }
  await assert.rejects(failureInterceptor(failure), error => error === failure)
  assert.equal(sessionReads, 1)
  assert.equal(expired, 1)
})

test('late 401 and 403 only expire the session generation that sent the request', async () => {
  let requestInterceptor, failureInterceptor
  let expired = 0
  let generation = 0
  const context = vm.createContext({
    axios: { create: () => ({ interceptors: { request: { use: value => { requestInterceptor = value } }, response: { use: (_success, value) => { failureInterceptor = value } } } }) },
    getCsrfToken: () => 'csrf-current',
    getCurrentUser: () => ({ accountId }),
    getSessionGeneration: () => generation,
    refreshSession: async () => ({ user: { accountId } }),
    expireSession: () => { generation++; expired++ },
  })
  vm.runInContext(source('utils/api.js').replace('default api', ''), context)
  const headers = new Map()
  requestInterceptor({ method: 'get', headers })

  generation++
  await assert.rejects(failureInterceptor({ response: { status: 401 }, config: { headers } }))
  await assert.rejects(failureInterceptor({ response: { status: 403 }, config: { headers } }))
  assert.equal(expired, 0)
  await assert.rejects(failureInterceptor({ response: { status: 401 }, config: { headers: new Map() } }))
  assert.equal(expired, 0)

  await assert.rejects(failureInterceptor({ response: { status: 401 }, config: { headers: new Map([['X-Session-Generation', String(generation)]]) } }))
  assert.equal(expired, 1)
})

test('a 403 session check cannot expire a different session created while it was awaiting', async () => {
  let requestInterceptor, failureInterceptor
  let expired = 0
  let generation = 0
  const context = vm.createContext({
    axios: { create: () => ({ interceptors: { request: { use: value => { requestInterceptor = value } }, response: { use: (_success, value) => { failureInterceptor = value } } } }) },
    getCsrfToken: () => 'csrf-current',
    getCurrentUser: () => ({ accountId }),
    getSessionGeneration: () => generation,
    refreshSession: async () => {
      generation += 1
      return { user: null }
    },
    expireSession: () => { expired += 1 },
  })
  vm.runInContext(source('utils/api.js').replace('default api', ''), context)
  const headers = new Map()
  requestInterceptor({ method: 'post', headers })
  const failure = { response: { status: 403 }, config: { headers } }
  await assert.rejects(failureInterceptor(failure), error => error === failure)
  assert.equal(generation, 1)
  assert.equal(expired, 0)
})
