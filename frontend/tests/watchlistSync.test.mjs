import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import { onScopeDispose, ref } from 'vue'
import { createPinia, defineStore, setActivePinia } from 'pinia'
import { isRemovedInstrument, isValidInstrument, normalizeInstId } from '../src/utils/instruments.js'

const source = readFileSync(new URL('../src/stores/market.js', import.meta.url), 'utf8').replace(/^import .*$/gm, '').replace('export const ', 'const ')
const waitFor = async predicate => {
  for (let i = 0; i < 30 && !predicate(); i++) await new Promise(resolve => setImmediate(resolve))
  assert.ok(predicate(), 'expected asynchronous watchlist state')
}

function serverFixture(initial = []) {
  const saved = new Set(initial), removed = new Set(), requests = []
  let offline = false
  const result = () => ({ data: { instIds: [...saved], revision: requests.length, history: { scope: 'ALL_AVAILABLE', bars: ['1m', '15m', '1H', '4H', '1D'], jobs: [] } } })
  const request = async (method, url, body) => {
    requests.push({ method, url, body })
    if (url === '/crypto/tickers') return { data: body.params.instIds.split(',').map(instId => ({ instId, datetime: new Date().toISOString(), last: 100, open24h: 99 })) }
    if (offline) throw new Error('offline')
    if (method === 'POST' && url === '/crypto/watchlist/migrate') {
      if (body.instIds.length > 32) throw new Error('migration limit')
      for (const id of body.instIds) if (!removed.has(id)) saved.add(id)
    } else if (method === 'POST') {
      const id = decodeURIComponent(url.split('/').at(-1))
      if (!saved.has(id) && saved.size >= 32) throw new Error('watchlist limit')
      saved.add(id); removed.delete(id)
    } else if (method === 'DELETE') {
      const id = decodeURIComponent(url.split('/').at(-1))
      saved.delete(id); removed.add(id)
    }
    return result()
  }
  return { saved, requests, api: { get: (url, config) => request('GET', url, config), post: (url, body) => request('POST', url, body), delete: url => request('DELETE', url) }, offline: value => { offline = value } }
}

function browserFixture(server, initial = [], sharedStorage, storageOverrides = {}, readOnly = false) {
  setActivePinia(createPinia())
  const values = sharedStorage || new Map([['coinscope.watchlist', JSON.stringify(initial)]])
  const handlers = new Map()
  const timers = new Map()
  let timerId = 0
  const window = { addEventListener: (event, callback) => handlers.set(event, callback), removeEventListener: event => handlers.delete(event),
    setTimeout: (callback, delay) => { const id = ++timerId; timers.set(id, { callback, delay }); return id }, clearTimeout: id => timers.delete(id) }
  const document = { visibilityState: 'visible', addEventListener() {}, removeEventListener() {} }
  const localStorage = { getItem: key => values.get(key) ?? null, setItem: (key, value) => values.set(key, value), ...storageOverrides }
  const user = { accountId: 'test-account', readOnly }
  const context = vm.createContext({ defineStore, onScopeDispose, ref, AbortController, window, document, localStorage, api: server.api, archiveError: ref(''), isRemovedInstrument, isValidInstrument, normalizeInstId,
    accountWatchlistKeys: () => ({ accountId: 'test-account', watchlist: 'coinscope.watchlist', pending: 'coinscope.watchlist.pending' }), claimLegacyWatchlist() {},
    refreshSession: async () => ({ user }), getCurrentUser: () => user, expireSession() {} })
  vm.runInContext(`${source}\nglobalThis.market = useMarketStore()`, context)
  return { market: context.market, values, handlers, timers, dispose: () => context.market.$dispose(),
    runTimer(delay) {
      const entry = [...timers.entries()].find(([, value]) => value.delay === delay)
      assert.ok(entry, `expected timer ${delay}`)
      timers.delete(entry[0]); entry[1].callback()
    } }
}

test('guest watchlist shows fixed instruments and never migrates, reads, or changes favourites', async () => {
  const server = serverFixture(['XAUT-USDT'])
  const saved = new Map([['coinscope.watchlist', '["DOGE-USDT"]']])
  const browser = browserFixture(server, [], saved, {
    setItem() { assert.fail('guest cannot write watchlist storage') },
  }, true)
  try {
    const expected = ['BTC-USDT', 'ETH-USDT', 'BTC-USDT-SWAP', 'ETH-USDT-SWAP']
    assert.deepEqual(Array.from(browser.market.watchlist), expected)
    assert.equal(await browser.market.syncSavedWatchlist(), false)
    browser.market.syncWatchlist()
    await assert.rejects(browser.market.addInstrument('XAUT-USDT'), /仅可浏览/)
    browser.market.removeInstrument('BTC-USDT')
    assert.deepEqual(Array.from(browser.market.watchlist), expected)
    assert.equal(saved.get('coinscope.watchlist'), '["DOGE-USDT"]')
    assert.equal(server.requests.length, 0)
    assert.equal(await browser.market.fetchTickers(), true)
    assert.ok(browser.market.tickers['BTC-USDT'])
  } finally { browser.dispose() }
})

test('polling and focus share slow in-flight sync without scheduling endless immediate passes', async () => {
  const server = serverFixture(['BTC-USDT'])
  const browser = browserFixture(server, ['BTC-USDT'])
  try {
    await waitFor(() => !browser.market.watchlistSyncing)
    const initialRequests = server.requests.length
    let resolveRead
    server.api.get = url => {
      server.requests.push({ method: 'GET', url })
      return new Promise(resolve => { resolveRead = resolve })
    }
    const pending = browser.market.syncSavedWatchlist()
    await waitFor(() => resolveRead)
    void browser.market.syncSavedWatchlist()
    browser.handlers.get('focus')()
    void browser.market.syncSavedWatchlist()
    assert.equal(server.requests.length, initialRequests + 1)
    resolveRead({ data: { instIds: ['BTC-USDT'], history: null } })
    assert.equal(await pending, true)
    await waitFor(() => !browser.market.watchlistSyncing)
    assert.equal(server.requests.length, initialRequests + 1)
  } finally { browser.dispose() }
})

test('a stalled transport times out, keeps local changes, and late responses cannot replace retry state', async () => {
  const server = serverFixture(['BTC-USDT'])
  const browser = browserFixture(server, ['BTC-USDT'])
  try {
    await waitFor(() => !browser.market.watchlistSyncing)
    const reads = []
    server.api.get = (url, config) => new Promise(resolve => reads.push({ url, config, resolve }))
    const stalled = browser.market.syncSavedWatchlist()
    await waitFor(() => reads.length === 1)
    browser.runTimer(20000)
    assert.equal(await stalled, false)
    assert.equal(browser.market.watchlistSyncing, false)
    assert.match(browser.market.watchlistSyncError, /同步超时/)
    assert.equal(reads[0].config.signal.aborted, true)
    assert.deepEqual(Array.from(browser.market.watchlist), ['BTC-USDT'])
    assert.ok([...browser.timers.values()].some(timer => timer.delay === 30000))
    const retry = browser.market.syncSavedWatchlist()
    await waitFor(() => reads.length === 2)
    reads[0].resolve({ data: { instIds: ['ETH-USDT'], history: null } })
    await new Promise(resolve => setImmediate(resolve))
    assert.equal(browser.market.watchlistSyncing, true)
    assert.deepEqual(Array.from(browser.market.watchlist), ['BTC-USDT'])
    reads[1].resolve({ data: { instIds: ['BTC-USDT', 'DOGE-USDT'], history: null } })
    assert.equal(await retry, true)
    assert.equal(browser.market.watchlistSyncError, '')
    assert.deepEqual(Array.from(browser.market.watchlist), ['BTC-USDT', 'DOGE-USDT'])
  } finally { browser.dispose() }
})

test('an online event retries saved operations after an offline failure', async () => {
  const server = serverFixture(['BTC-USDT'])
  const browser = browserFixture(server, ['BTC-USDT'])
  try {
    await waitFor(() => !browser.market.watchlistSyncing)
    server.offline(true)
    browser.market.removeInstrument('BTC-USDT')
    await waitFor(() => !browser.market.watchlistSyncing)
    assert.ok(browser.market.watchlistSyncError)
    server.offline(false)
    browser.handlers.get('online')()
    await waitFor(() => !browser.market.watchlistSyncing)
    assert.equal(browser.market.watchlistSyncError, '')
    assert.deepEqual([...server.saved], [])
    assert.deepEqual(JSON.parse(browser.values.get('coinscope.watchlist.pending')), {})
  } finally { browser.dispose() }
})

test('different frontend origins merge old favourites through the server and older origins cannot revive deletions', async () => {
  const server = serverFixture()
  const first = browserFixture(server, ['BTC-USDT', 'DOGE-USDT-SWAP'])
  await waitFor(() => !first.market.watchlistSyncing)
  const second = browserFixture(server, ['ETH-USDT', 'ADA-USDT'])
  await waitFor(() => !second.market.watchlistSyncing)
  await first.market.syncSavedWatchlist()
  assert.deepEqual(new Set(first.market.watchlist), new Set(['BTC-USDT', 'DOGE-USDT-SWAP', 'ETH-USDT', 'ADA-USDT']))
  first.market.removeInstrument('DOGE-USDT-SWAP')
  await waitFor(() => !first.market.watchlistSyncing)
  const oldOrigin = browserFixture(server, ['DOGE-USDT-SWAP', 'QQQ-USDT-SWAP'])
  await waitFor(() => !oldOrigin.market.watchlistSyncing)
  assert.ok(!oldOrigin.market.watchlist.includes('DOGE-USDT-SWAP'))
  assert.ok(oldOrigin.market.watchlist.includes('QQQ-USDT-SWAP'))
  assert.ok(!server.saved.has('DOGE-USDT-SWAP'))
  for (const browser of [first, second, oldOrigin]) browser.dispose()
})

test('offline sync preserves local favourites and persists pending item mutations for retries', async () => {
  const server = serverFixture(['BTC-USDT'])
  const browser = browserFixture(server, ['BTC-USDT'])
  await waitFor(() => !browser.market.watchlistSyncing)
  server.offline(true)
  await browser.market.addInstrument('DOGE-USDT-SWAP')
  browser.market.removeInstrument('BTC-USDT')
  await waitFor(() => !browser.market.watchlistSyncing)
  assert.deepEqual(Array.from(browser.market.watchlist), ['DOGE-USDT-SWAP'])
  assert.ok(browser.market.watchlistSyncError)
  assert.equal(JSON.parse(browser.values.get('coinscope.watchlist.pending'))['DOGE-USDT-SWAP'].operation, 'add')
  server.offline(false)
  await browser.market.syncSavedWatchlist()
  await waitFor(() => !browser.market.watchlistSyncing)
  assert.deepEqual([...server.saved], ['DOGE-USDT-SWAP'])
  assert.equal(browser.market.watchlistSyncError, '')
  assert.deepEqual(JSON.parse(browser.values.get('coinscope.watchlist.pending')), {})
  assert.equal(browser.market.watchlistHistory.scope, 'ALL_AVAILABLE')
  browser.dispose()
})

test('storage and focus events refresh the latest favourites while opposite markets stay independent', async () => {
  const server = serverFixture(['BTC-USDT', 'BTC-USDT-SWAP'])
  const browser = browserFixture(server, ['BTC-USDT', 'BTC-USDT-SWAP'])
  await waitFor(() => !browser.market.watchlistSyncing)
  browser.market.removeInstrument('BTC-USDT-SWAP')
  await waitFor(() => !browser.market.watchlistSyncing)
  assert.deepEqual([...server.saved], ['BTC-USDT'])
  server.saved.add('ADA-USDT')
  browser.handlers.get('focus')()
  await waitFor(() => !browser.market.watchlistSyncing)
  assert.deepEqual(Array.from(browser.market.watchlist), ['BTC-USDT', 'ADA-USDT'])
  browser.values.set('coinscope.watchlist', JSON.stringify(['BTC-USDT', 'ADA-USDT', 'DOGE-USDT']))
  browser.values.set('coinscope.watchlist.pending', JSON.stringify({ 'DOGE-USDT': { operation: 'add', token: 'other-tab' } }))
  browser.handlers.get('storage')({ key: 'coinscope.watchlist.pending' })
  await waitFor(() => !browser.market.watchlistSyncing)
  assert.ok(server.saved.has('DOGE-USDT'))
  browser.dispose()
})

test('a read started before adding a favourite cannot remove it even when the transport ignores abort', async () => {
  const server = serverFixture(['BTC-USDT'])
  const browser = browserFixture(server, ['BTC-USDT'])
  await waitFor(() => !browser.market.watchlistSyncing)
  const originalGet = server.api.get
  let resolveOldRead, paused = false
  server.api.get = (url, config) => {
    if (url === '/crypto/watchlist' && !paused) {
      paused = true
      return new Promise(resolve => { resolveOldRead = resolve })
    }
    return originalGet(url, config)
  }
  const oldRead = browser.market.syncSavedWatchlist()
  await browser.market.addInstrument('DOGE-USDT-SWAP')
  assert.ok(browser.market.watchlist.includes('DOGE-USDT-SWAP'))
  resolveOldRead({ data: { instIds: ['BTC-USDT'], revision: 1, history: null } })
  await oldRead
  await waitFor(() => !browser.market.watchlistSyncing)
  assert.ok(browser.market.watchlist.includes('DOGE-USDT-SWAP'))
  assert.ok(server.saved.has('DOGE-USDT-SWAP'))
  browser.dispose()
})

test('pending explicit deletions survive a reload and cannot be restored by the server migration response', async () => {
  const server = serverFixture(['BTC-USDT', 'DOGE-USDT'])
  const browser = browserFixture(server, ['BTC-USDT', 'DOGE-USDT'])
  await waitFor(() => !browser.market.watchlistSyncing)
  server.offline(true)
  browser.market.removeInstrument('DOGE-USDT')
  await waitFor(() => !browser.market.watchlistSyncing)
  browser.dispose()
  server.offline(false)
  const reloaded = browserFixture(server, [], browser.values)
  await waitFor(() => !reloaded.market.watchlistSyncing)
  assert.deepEqual(Array.from(reloaded.market.watchlist), ['BTC-USDT'])
  assert.deepEqual([...server.saved], ['BTC-USDT'])
  reloaded.dispose()
})

test('repairing corrupt storage allows watchlist synchronization to recover without replacing the saved contents', async () => {
  const server = serverFixture()
  const values = new Map([['coinscope.watchlist', '{broken']])
  const browser = browserFixture(server, [], values)
  try {
    await waitFor(() => !browser.market.watchlistSyncing)
    assert.equal(server.requests.length, 0)
    assert.equal(values.get('coinscope.watchlist'), '{broken')
    values.set('coinscope.watchlist', JSON.stringify(['DOGE-USDT']))
    assert.equal(await browser.market.syncSavedWatchlist(), true)
    assert.deepEqual([...server.saved], ['DOGE-USDT'])
    assert.equal(browser.market.watchlistSyncError, '')
  } finally { browser.dispose() }
})

test('a synchronous storage access failure does not lock later watchlist retries', async () => {
  const server = serverFixture()
  const values = new Map([['coinscope.watchlist', JSON.stringify(['ADA-USDT'])]])
  let blocked = true
  const browser = browserFixture(server, [], values, {
    getItem: key => {
      if (blocked) throw new Error('Storage blocked')
      return values.get(key) ?? null
    },
  })
  try {
    await waitFor(() => !browser.market.watchlistSyncing)
    assert.equal(server.requests.length, 0)
    blocked = false
    assert.equal(await browser.market.syncSavedWatchlist(), true)
    assert.deepEqual([...server.saved], ['ADA-USDT'])
  } finally { browser.dispose() }
})

const favourites = count => Array.from({ length: count }, (_, index) => `ASSET${index}-USDT`)

test('a full watchlist rejects the thirty-third favourite before fetching prices or writing pending changes', async () => {
  const initial = favourites(32)
  const server = serverFixture(initial)
  const browser = browserFixture(server, initial)
  try {
    await waitFor(() => !browser.market.watchlistSyncing)
    const requestsBefore = server.requests.length
    const savedBefore = browser.values.get('coinscope.watchlist')
    const pendingBefore = browser.values.get('coinscope.watchlist.pending')
    await assert.rejects(browser.market.addInstrument('DOGE-USDT'), /32/)
    assert.equal(server.requests.length, requestsBefore)
    assert.equal(browser.values.get('coinscope.watchlist'), savedBefore)
    assert.equal(browser.values.get('coinscope.watchlist.pending'), pendingBefore)
    assert.deepEqual([...server.saved], initial)
  } finally { browser.dispose() }
})

test('the capacity check after ticker validation uses another tab latest saved favourites', async () => {
  const initial = favourites(31)
  const server = serverFixture(initial)
  const browser = browserFixture(server, initial)
  try {
    await waitFor(() => !browser.market.watchlistSyncing)
    const originalGet = server.api.get
    let resolveTicker
    server.api.get = (url, config) => url === '/crypto/tickers'
      ? new Promise(resolve => { resolveTicker = resolve }) : originalGet(url, config)
    const adding = browser.market.addInstrument('DOGE-USDT')
    server.saved.add('ADA-USDT')
    const latest = [...server.saved]
    browser.values.set('coinscope.watchlist', JSON.stringify(latest))
    const pendingBefore = browser.values.get('coinscope.watchlist.pending')
    resolveTicker({ data: [{ instId: 'DOGE-USDT', datetime: new Date().toISOString(), last: 100, open24h: 99 }] })
    await assert.rejects(adding, /32/)
    assert.deepEqual(JSON.parse(browser.values.get('coinscope.watchlist')), latest)
    assert.equal(browser.values.get('coinscope.watchlist.pending'), pendingBefore)
    assert.ok(!server.saved.has('DOGE-USDT'))
  } finally { browser.dispose() }
})

test('the thirty-second valid favourite is accepted without discarding hidden saved instruments', async () => {
  const valid = favourites(31)
  const hidden = ['SOL-USDT', 'XRP-USDT-SWAP']
  const server = serverFixture(valid)
  const browser = browserFixture(server, [...valid, ...hidden])
  try {
    await waitFor(() => !browser.market.watchlistSyncing)
    await browser.market.addInstrument('DOGE-USDT')
    await waitFor(() => !browser.market.watchlistSyncing)
    assert.equal(server.saved.size, 32)
    assert.ok(server.saved.has('DOGE-USDT'))
    const saved = JSON.parse(browser.values.get('coinscope.watchlist'))
    for (const id of hidden) assert.ok(saved.includes(id))
    assert.equal(browser.market.watchlist.length, 32)
  } finally { browser.dispose() }
})

test('an existing favourite can be explicitly re-added when the watchlist is full', async () => {
  const initial = favourites(32)
  const server = serverFixture(initial)
  const browser = browserFixture(server, initial)
  try {
    await waitFor(() => !browser.market.watchlistSyncing)
    assert.equal(await browser.market.addInstrument(initial[0]), initial[0])
    await waitFor(() => !browser.market.watchlistSyncing)
    assert.equal(server.saved.size, 32)
    assert.deepEqual(new Set(browser.market.watchlist), new Set(initial))
  } finally { browser.dispose() }
})

test('an over-capacity legacy list stays intact and can synchronize after the user removes an item', async () => {
  const initial = favourites(33)
  const server = serverFixture()
  const browser = browserFixture(server, initial)
  try {
    await waitFor(() => !browser.market.watchlistSyncing)
    assert.match(browser.market.watchlistSyncError, /32/)
    assert.equal(server.requests.length, 0)
    assert.deepEqual(JSON.parse(browser.values.get('coinscope.watchlist')), initial)
    browser.market.removeInstrument(initial[0])
    await waitFor(() => !browser.market.watchlistSyncing)
    assert.equal(server.saved.size, 32)
    assert.ok(!server.saved.has(initial[0]))
    assert.equal(browser.market.watchlistSyncError, '')
    assert.deepEqual(JSON.parse(browser.values.get('coinscope.watchlist')), initial.slice(1))
  } finally { browser.dispose() }
})
