import assert from 'node:assert/strict'
import test from 'node:test'
import { effectScope, reactive } from 'vue'
import { isResearchInstrument, researchInstrumentCandidates, researchInstrumentOptions } from '../src/utils/researchInstruments.js'
import { useWatchlistPerpetuals } from '../src/composables/useWatchlistPerpetuals.js'
import { quantLiveValidation } from '../src/utils/quantLive.js'

test('research and live selection include actual favourite perpetuals and explicit spot counterparts without changing favourites', () => {
  const saved = ['DOGE-USDT', 'DOGE-USDT-SWAP', 'ADA-USDT', 'QQQ-USDT-SWAP', 'XAUT-USDT', 'BTC-USDT']
  const copy = [...saved]
  const candidates = researchInstrumentCandidates(saved)
  assert.deepEqual(candidates, ['DOGE-USDT-SWAP', 'ADA-USDT-SWAP', 'QQQ-USDT-SWAP', 'XAU-USDT-SWAP', 'BTC-USDT-SWAP'])
  const options = researchInstrumentOptions(saved, Object.fromEntries(candidates.map(id => [id, 'available'])))
  assert.deepEqual(options.map(item => item.instId), candidates)
  assert.equal(options.find(item => item.instId === 'DOGE-USDT-SWAP').mappedFromSpot, false)
  assert.equal(options.find(item => item.instId === 'ADA-USDT-SWAP').mappedFromSpot, true)
  assert.match(options.find(item => item.instId === 'XAU-USDT-SWAP').label, /现货对应/)
  assert.deepEqual(saved, copy)
})

test('verified contracts must also be in favourites; missing and unconfirmed markets are not selectable', () => {
  const options = researchInstrumentOptions(['SOL-USDT', 'XRP-USDT-SWAP', 'ETH-BTC', 'BAD?TOKEN', 'AAA-USDT', 'BBB-USDT-SWAP', 'CCC-USDT'], {
    'AVAX-USDT-SWAP': 'available', 'AAA-USDT-SWAP': 'missing', 'BBB-USDT-SWAP': 'available', 'CCC-USDT-SWAP': 'unavailable',
  })
  assert.deepEqual(options.map(item => item.instId), ['BBB-USDT-SWAP'])
  for (const id of ['DOGE-USDT', 'SOL-USDT-SWAP', 'XRP-USDT-SWAP', 'DOGE-USD-SWAP', 'DOGE-USDT-SWAP?']) assert.equal(isResearchInstrument(id), false)
  assert.equal(isResearchInstrument('DOGE-USDT-SWAP'), true)
})

test('adding and removing favourites reacts immediately and late metadata cannot revive removed options', async () => {
  const market = reactive({ watchlist: ['QQQ-USDT-SWAP'] })
  const pending = []
  const scope = effectScope()
  const selection = scope.run(() => useWatchlistPerpetuals(market, ids => new Promise(resolve => pending.push({ ids, resolve }))))
  try {
    assert.match(selection.status.value, /同步/)
    assert.deepEqual(pending[0].ids, ['QQQ-USDT-SWAP'])
    market.watchlist.push('SPY-USDT-SWAP')
    pending[1].resolve({ 'QQQ-USDT-SWAP': 'available', 'SPY-USDT-SWAP': 'available' })
    await Promise.resolve()
    assert.deepEqual(selection.options.value.map(item => item.instId), ['QQQ-USDT-SWAP', 'SPY-USDT-SWAP'])
    market.watchlist.shift()
    assert.deepEqual(selection.options.value.map(item => item.instId), ['SPY-USDT-SWAP'])
    pending[2].resolve({ 'SPY-USDT-SWAP': 'available' })
    pending[0].resolve({ 'QQQ-USDT-SWAP': 'available' })
    await Promise.resolve()
    assert.deepEqual(selection.options.value.map(item => item.instId), ['SPY-USDT-SWAP'])
    market.watchlist = []
    assert.deepEqual(selection.options.value, [])
    assert.match(selection.status.value, /添加自选/)
  } finally { scope.stop() }
})

test('new favourite live contracts require their own active USDT specification, never another instrument metadata', () => {
  const template = { id: 'tsmom', allowedBars: ['15m'], parameters: [] }
  const form = { instId: 'DOGE-USDT-SWAP', bar: '15m', unitVolume: 1 }
  const spec = { instId: form.instId, state: 'live', settleCcy: 'USDT', minSz: 1, lotSz: 1, tickSz: 0.00001 }
  assert.equal(quantLiveValidation(template, form, {}, spec), '')
  assert.match(quantLiveValidation(template, form, {}, undefined), /读取合约规格/)
  assert.match(quantLiveValidation(template, form, {}, { ...spec, instId: 'BTC-USDT-SWAP' }), /不一致/)
  assert.match(quantLiveValidation(template, form, {}, { ...spec, state: 'suspend' }), /不支持/)
  assert.match(quantLiveValidation(template, form, {}, { ...spec, settleCcy: 'BTC' }), /不支持/)
})
