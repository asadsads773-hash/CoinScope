import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import { ref } from 'vue'
import { createPinia, defineStore, setActivePinia } from 'pinia'
import { isRemovedInstrument, isValidInstrument, normalizeInstId } from '../src/utils/instruments.js'
import { watchlistMarketInstId, watchlistMarketRows } from '../src/utils/watchlistMarkets.js'

const saved = ['BTC-USDT', 'QQQ-USDT-SWAP', 'XAUT-USDT', 'ETH-USDT-SWAP', 'BTC-USDT-SWAP']

test('spot and swap tabs show only their exact saved market IDs without creating counterpart favourites', () => {
  const unchanged = [...saved]
  assert.deepEqual(watchlistMarketRows(saved, 'spot'), { rows: [{ instId: 'BTC-USDT', sourceIds: ['BTC-USDT'] }, { instId: 'XAUT-USDT', sourceIds: ['XAUT-USDT'] }], unavailable: [] })
  assert.deepEqual(watchlistMarketRows(saved, 'swap'), { rows: [{ instId: 'QQQ-USDT-SWAP', sourceIds: ['QQQ-USDT-SWAP'] }, { instId: 'ETH-USDT-SWAP', sourceIds: ['ETH-USDT-SWAP'] }, { instId: 'BTC-USDT-SWAP', sourceIds: ['BTC-USDT-SWAP'] }], unavailable: [] })
  assert.deepEqual(saved, unchanged)
  assert.deepEqual(watchlistMarketRows(['BTC-USDT'], 'swap'), { rows: [], unavailable: [] })
  assert.deepEqual(watchlistMarketRows(['ETH-USDT-SWAP'], 'spot'), { rows: [], unavailable: [] })
})

test('exact duplicates produce one row with one removable ID and never merge spot and swap sources', () => {
  const ids = ['BTC-USDT', 'BTC-USDT-SWAP', 'BTC-USDT', 'BTC-USDT-SWAP']
  assert.deepEqual(watchlistMarketRows(ids, 'spot').rows, [{ instId: 'BTC-USDT', sourceIds: ['BTC-USDT'] }])
  assert.deepEqual(watchlistMarketRows(ids, 'swap').rows, [{ instId: 'BTC-USDT-SWAP', sourceIds: ['BTC-USDT-SWAP'] }])
  const removeSpot = watchlistMarketRows(ids, 'spot').rows[0].sourceIds
  assert.deepEqual(watchlistMarketRows(ids.filter(id => !removeSpot.includes(id)), 'swap').rows, [{ instId: 'BTC-USDT-SWAP', sourceIds: ['BTC-USDT-SWAP'] }])
})

test('gold variants are added through aliases but remain independent exact saved rows', () => {
  for (const id of ['XAUT', 'XAUT-USDT', 'XAU-USDT-SWAP']) {
    assert.equal(watchlistMarketInstId(id, 'spot'), 'XAUT-USDT')
    assert.equal(watchlistMarketInstId(id, 'swap'), 'XAU-USDT-SWAP')
  }
  assert.deepEqual(watchlistMarketRows(['XAUT-USDT'], 'swap'), { rows: [], unavailable: [] })
  assert.deepEqual(watchlistMarketRows(['XAU-USDT-SWAP'], 'spot'), { rows: [], unavailable: [] })
  const both = ['XAUT-USDT', 'XAU-USDT-SWAP']
  assert.deepEqual(watchlistMarketRows(both, 'spot').rows, [{ instId: 'XAUT-USDT', sourceIds: ['XAUT-USDT'] }])
  assert.deepEqual(watchlistMarketRows(both, 'swap').rows, [{ instId: 'XAU-USDT-SWAP', sourceIds: ['XAU-USDT-SWAP'] }])
  assert.equal(watchlistMarketInstId('QQQ', 'spot'), 'QQQ-USDT') // Candidate; the provider must confirm availability.
  assert.equal(watchlistMarketInstId('QQQ', 'swap'), 'QQQ-USDT-SWAP')
  assert.deepEqual(watchlistMarketRows(['QQQ-USDT-SWAP'], 'spot'), { rows: [], unavailable: [] })
})

test('adding normalization follows the selected market while invalid or removed instruments stay rejected', () => {
  assert.equal(watchlistMarketInstId(' eth/usdt ', 'swap'), 'ETH-USDT-SWAP')
  assert.equal(watchlistMarketInstId('btc-usdt-swap', 'spot'), 'BTC-USDT')
  for (const id of ['', 'BTC-USDT?secret=value', 'SOL-USDT', 'XRP-USDT-SWAP']) assert.equal(watchlistMarketInstId(id, 'swap'), null)
  assert.equal(watchlistMarketInstId('BTC', 'unsupported'), null)
  assert.deepEqual(watchlistMarketRows([], 'spot'), { rows: [], unavailable: [] })
  assert.deepEqual(watchlistMarketRows(['SOL-USDT', 'XRP-USDT-SWAP', 'BTC-USDT?secret=value'], 'swap'), { rows: [], unavailable: [] })
})

const actualTicker = instId => ({ instId, datetime: '2026-10-12T06:00:00Z', last: 100, open24h: 99, baseCcy: instId.split('-')[0], quoteCcy: 'USDT' })
function marketFixture(initial = saved, apiHandler) {
  setActivePinia(createPinia())
  const writes = [], requests = []
  let blocked = false, persisted = JSON.stringify(initial), market
  const localStorage = {
    getItem: key => key === 'coinscope.watchlist' ? persisted : null,
    setItem: (key, value) => {
      if (blocked) throw new Error('Storage blocked')
      writes.push({ key, value, before: market ? Array.from(market.watchlist) : null })
      persisted = value
    },
  }
  const api = { get: async (url, config) => {
    requests.push({ url, config })
    return apiHandler ? apiHandler(url, config) : { data: config.params.instIds.split(',').map(actualTicker) }
  } }
  const filename = new URL('../src/stores/market.js', import.meta.url)
  const source = readFileSync(filename, 'utf8').replace(/^import .*$/gm, '').replace('export const ', 'const ')
  const context = vm.createContext({ defineStore, ref, localStorage, api, archiveError: ref(''), isRemovedInstrument, isValidInstrument, normalizeInstId,
    accountWatchlistKeys: () => ({ watchlist: 'coinscope.watchlist', pending: 'coinscope.watchlist.pending' }), claimLegacyWatchlist() {}, getCurrentUser: () => null })
  vm.runInContext(`${source}\nglobalThis.market = useMarketStore()`, context)
  market = context.market
  const initialWrites = [...writes]
  writes.length = 0
  return { market, writes, initialWrites, requests, persisted: () => JSON.parse(persisted), overwrite: value => { persisted = typeof value === 'string' ? value : JSON.stringify(value) }, block: () => { blocked = true }, unblock: () => { blocked = false } }
}

test('removing either BTC or gold market saves only that ID and preserves the opposite market in both directions', () => {
  for (const [spot, swap] of [['BTC-USDT', 'BTC-USDT-SWAP'], ['XAUT-USDT', 'XAU-USDT-SWAP']]) {
    for (const [selected, counterpart, type] of [[spot, swap, 'spot'], [swap, spot, 'swap']]) {
      const f = marketFixture([spot, swap, 'ETH-USDT'])
      const row = watchlistMarketRows(f.market.watchlist, type).rows.find(item => item.instId === selected)
      assert.deepEqual(row.sourceIds, [selected])
      f.market.removeInstrument(row.instId)
      assert.ok(!f.market.watchlist.includes(selected))
      assert.ok(f.market.watchlist.includes(counterpart))
      assert.ok(f.market.watchlist.includes('ETH-USDT'))
      assert.deepEqual(f.persisted(), Array.from(f.market.watchlist))
      assert.equal(f.writes.length, 1)
      assert.equal(f.writes[0].key, 'coinscope.watchlist')
      assert.ok(watchlistMarketRows(f.market.watchlist, type === 'spot' ? 'swap' : 'spot').rows.some(item => item.instId === counterpart))
    }
  }
})

test('source ID removal from the visible market does not remove the counterpart favourite', () => {
  const f = marketFixture(['BTC-USDT', 'BTC-USDT-SWAP', 'XAUT-USDT', 'XAU-USDT-SWAP'])
  f.market.removeInstruments(watchlistMarketRows(f.market.watchlist, 'swap').rows.find(row => row.instId === 'BTC-USDT-SWAP').sourceIds)
  assert.deepEqual(Array.from(f.market.watchlist), ['BTC-USDT', 'XAUT-USDT', 'XAU-USDT-SWAP'])
  assert.deepEqual(f.persisted(), Array.from(f.market.watchlist))
})

test('adding spot and swap independently validates each actual ticker and duplicate additions save no second favourite', async () => {
  const f = marketFixture([])
  for (const [raw, type, exact] of [['BTC', 'spot', 'BTC-USDT'], ['BTC', 'swap', 'BTC-USDT-SWAP'], ['XAUT', 'spot', 'XAUT-USDT'], ['XAUT', 'swap', 'XAU-USDT-SWAP']]) {
    assert.equal(await f.market.addInstrument(watchlistMarketInstId(raw, type)), exact)
    assert.ok(f.market.watchlist.includes(exact))
    assert.equal(f.market.tickers[exact].instId, exact)
  }
  assert.deepEqual(Array.from(f.market.watchlist), ['BTC-USDT', 'BTC-USDT-SWAP', 'XAUT-USDT', 'XAU-USDT-SWAP'])
  assert.equal(f.writes.length, 4)
  assert.deepEqual(f.persisted(), Array.from(f.market.watchlist))
  for (const id of ['BTC-USDT', 'BTC-USDT-SWAP', 'XAUT-USDT', 'XAU-USDT-SWAP']) await f.market.addInstrument(id)
  assert.equal(f.writes.length, 4)
  assert.equal(f.market.watchlist.length, 4)
  assert.ok(f.requests.every(request => request.url === '/crypto/tickers'))
  assert.deepEqual(f.requests.slice(0, 4).map(request => request.config.params.instIds), ['BTC-USDT', 'BTC-USDT-SWAP', 'XAUT-USDT', 'XAU-USDT-SWAP'])
})

test('adding one market cannot use the opposite market ticker as proof that the requested instrument exists', async () => {
  for (const [existing, requested] of [['BTC-USDT', 'BTC-USDT-SWAP'], ['XAU-USDT-SWAP', 'XAUT-USDT']]) {
    const f = marketFixture([existing], async () => ({ data: [actualTicker(existing)] }))
    await assert.rejects(f.market.addInstrument(requested), /行情/)
    assert.deepEqual(Array.from(f.market.watchlist), [existing])
    assert.deepEqual(f.persisted(), [existing])
    assert.equal(f.writes.length, 0)
  }
})

test('failed storage leaves both markets unchanged during an add or a removal, and retry persists before state changes', async () => {
  for (const [existing, requested] of [['BTC-USDT', 'BTC-USDT-SWAP'], ['XAU-USDT-SWAP', 'XAUT-USDT']]) {
    const f = marketFixture([existing])
    f.block()
    await assert.rejects(f.market.addInstrument(requested), /Storage blocked/)
    assert.deepEqual(Array.from(f.market.watchlist), [existing])
    assert.deepEqual(f.persisted(), [existing])
    assert.equal(f.writes.length, 0)
    f.unblock()
    await f.market.addInstrument(requested)
    assert.deepEqual(f.writes[0].before, [existing])
    assert.deepEqual(Array.from(f.market.watchlist), [existing, requested])
    f.block()
    assert.throws(() => f.market.removeInstrument(requested), /Storage blocked/)
    assert.deepEqual(Array.from(f.market.watchlist), [existing, requested])
    assert.deepEqual(f.persisted(), [existing, requested])
    assert.equal(f.writes.length, 1)
    f.unblock()
    f.market.removeInstrument(requested)
    assert.deepEqual(Array.from(f.market.watchlist), [existing])
    assert.deepEqual(f.persisted(), [existing])
  }
})

test('a stale tab adds and removes against latest storage instead of deleting another tab favourites', async () => {
  const f = marketFixture(['BTC-USDT'])
  f.overwrite(['BTC-USDT', 'DOGE-USDT-SWAP'])
  await f.market.addInstrument('ETH-USDT')
  assert.deepEqual(f.persisted(), ['BTC-USDT', 'DOGE-USDT-SWAP', 'ETH-USDT'])
  f.overwrite(['BTC-USDT', 'DOGE-USDT-SWAP', 'ETH-USDT', 'ADA-USDT'])
  f.market.removeInstrument('BTC-USDT')
  assert.deepEqual(f.persisted(), ['DOGE-USDT-SWAP', 'ETH-USDT', 'ADA-USDT'])
  assert.deepEqual(Array.from(f.market.watchlist), f.persisted())
})

test('ticker validation delay cannot revive another tab deletion or overwrite its additions', async () => {
  let resolve
  const pending = new Promise(yes => { resolve = yes })
  const f = marketFixture(['BTC-USDT', 'ETH-USDT'], () => pending)
  const adding = f.market.addInstrument('DOGE-USDT-SWAP')
  f.overwrite(['BTC-USDT', 'ADA-USDT'])
  resolve({ data: [actualTicker('DOGE-USDT-SWAP')] })
  await adding
  assert.deepEqual(f.persisted(), ['BTC-USDT', 'ADA-USDT', 'DOGE-USDT-SWAP'])
})

test('initial load never rewrites storage and mutations retain currently hidden saved IDs', async () => {
  const f = marketFixture(['BTC-USDT', 'SOL-USDT', 'XRP-USDT-SWAP'])
  assert.equal(f.initialWrites.length, 0)
  assert.deepEqual(Array.from(f.market.watchlist), ['BTC-USDT'])
  assert.deepEqual(f.persisted(), ['BTC-USDT', 'SOL-USDT', 'XRP-USDT-SWAP'])
  await f.market.addInstrument('DOGE-USDT')
  assert.deepEqual(f.persisted(), ['BTC-USDT', 'SOL-USDT', 'XRP-USDT-SWAP', 'DOGE-USDT'])
})

test('corrupt storage is never replaced by the fallback list during an add', async () => {
  const f = marketFixture(['BTC-USDT'])
  f.overwrite('{broken')
  await assert.rejects(f.market.addInstrument('DOGE-USDT'), /JSON|Unexpected|Expected/)
  assert.equal(f.writes.length, 0)
  assert.deepEqual(Array.from(f.market.watchlist), ['BTC-USDT'])
})
