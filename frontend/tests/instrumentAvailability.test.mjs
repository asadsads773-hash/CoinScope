import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { computed, effectScope, nextTick, ref, shallowRef, watch } from 'vue'
import vm from 'node:vm'
import { instrumentVariants, isBareInstrument, isValidInstrument, normalizeInstId } from '../src/utils/instruments.js'
import { instrumentTypeOptions } from '../src/utils/instrumentAvailability.js'

function fixture(handler) {
  const requests = []
  const source = readFileSync(new URL('../src/utils/instrumentAvailability.js', import.meta.url), 'utf8')
    .replace(/^import .*$/gm, '').replace(/export /g, '')
  const module = vm.createContext({
    api: { get: (url, config) => {
      requests.push({ url, ...config.params })
      return handler(config.params.instIds)
    } },
    instrumentVariants, isBareInstrument, isValidInstrument, normalizeInstId,
  })
  vm.runInContext(`${source}\nObject.assign(globalThis, {fetchInstrumentAvailability, resolveSearchedInstrument});`, module)
  return { module, requests }
}

test('only confirmed spot and perpetual counterpart controls are shown, independent of base ticker', () => {
  for (const base of ['SPY', 'QQQ', 'NEWETF']) {
    const spot = `${base}-USDT`, swap = `${spot}-SWAP`
    for (const state of [undefined, 'missing', 'loading', 'inactive', 'unavailable']) {
      assert.deepEqual(instrumentTypeOptions(swap, { [spot]: state, [swap]: 'available' }).map(option => option.instId), [swap])
    }
    assert.deepEqual(instrumentTypeOptions(swap, { [spot]: 'available', [swap]: 'available' }).map(option => option.instId), [spot, swap])
  }
  assert.deepEqual(instrumentTypeOptions('BTC-USDT', { 'BTC-USDT': 'available', 'BTC-USDT-SWAP': 'available' }).map(option => option.instId), ['BTC-USDT', 'BTC-USDT-SWAP'])
  assert.deepEqual(instrumentTypeOptions('XAU-USDT-SWAP', { 'XAUT-USDT': 'available', 'XAU-USDT-SWAP': 'available' }).map(option => option.instId), ['XAUT-USDT', 'XAU-USDT-SWAP'])
  assert.deepEqual(instrumentTypeOptions('SPY-USDT', { 'SPY-USDT': 'missing', 'SPY-USDT-SWAP': 'available' }).map(option => option.instId), ['SPY-USDT-SWAP'])
  assert.deepEqual(instrumentVariants('XAUT-USDT-SWAP'), { spot: 'XAUT-USDT', swap: 'XAUT-USDT-SWAP' })
  assert.deepEqual(instrumentVariants('QQQ-USDC-SWAP'), { spot: 'QQQ-USDC', swap: 'QQQ-USDC-SWAP' })
})

test('search honours explicit market codes and only falls back for shorthand with confirmed missing spot', async () => {
  let preferredSpot = 'missing'
  const { module: api, requests } = fixture(async () => ({ data: { 'SPY-USDT': preferredSpot, 'SPY-USDT-SWAP': 'available' } }))
  assert.equal(await api.resolveSearchedInstrument(' SPY '), 'SPY-USDT-SWAP')
  assert.equal(await api.resolveSearchedInstrument('spy_usdt'), 'SPY-USDT')
  assert.equal(await api.resolveSearchedInstrument('spy-usdt-swap'), 'SPY-USDT-SWAP')
  assert.deepEqual(requests.map(request => request.instIds), ['SPY-USDT', 'SPY-USDT-SWAP'])
  preferredSpot = 'unavailable'
  assert.equal(await api.resolveSearchedInstrument('SPY'), 'SPY-USDT')
  preferredSpot = 'available'
  assert.equal(await api.resolveSearchedInstrument('SPY'), 'SPY-USDT')
})

test('lookup batches at 32, handles request failures/malformed results and rejects unexpected IDs', async () => {
  const ids = Array.from({ length: 33 }, (_, i) => `TEST${i}-USDT`)
  const { module: api, requests } = fixture(async raw => {
    if (raw.includes(',')) return { data: { 'TEST0-USDT': 'available', 'TEST1-USDT': 'missing', 'WRONG-USDT': 'available' } }
    throw new Error('upstream unavailable')
  })
  const [a, b] = await Promise.all([api.fetchInstrumentAvailability(ids), api.fetchInstrumentAvailability(ids.slice().reverse())])
  assert.deepEqual(a, b)
  assert.equal(requests.length, 2)
  assert.equal(requests[0].url, '/crypto/instrument-availability')
  assert.equal(requests[0].instIds.split(',').length, 32)
  assert.equal(Object.keys(a).length, 33)
  assert.equal(a['TEST0-USDT'], 'available')
  assert.equal(a['TEST1-USDT'], 'missing')
  assert.equal(a['TEST9-USDT'], 'unavailable')
  assert.equal(a['WRONG-USDT'], undefined)
})

test('late availability results cannot show the preceding symbol’s spot on the active detail', async () => {
  const requests = []
  const source = readFileSync(new URL('../src/composables/useInstrumentAvailability.js', import.meta.url), 'utf8')
    .replace(/^import .*$/gm, '').replace(/export /g, '')
  const context = vm.createContext({
    computed, shallowRef, watch, isValidInstrument,
    fetchInstrumentAvailability: ids => new Promise(resolve => requests.push({ ids, resolve })),
  })
  const scope = effectScope()
  const id = ref('BTC-USDT-SWAP')
  vm.runInContext(`${source}\nglobalThis.useInstrumentAvailability = useInstrumentAvailability`, context)
  const state = scope.run(() => context.useInstrumentAvailability(() => Object.values(instrumentVariants(id.value))))
  try {
    id.value = 'SPY-USDT-SWAP'
    await nextTick()
    requests[1].resolve({ 'SPY-USDT': 'missing', 'SPY-USDT-SWAP': 'available' })
    await Promise.resolve()
    requests[0].resolve({ 'BTC-USDT': 'available', 'BTC-USDT-SWAP': 'available' })
    await Promise.resolve()
    assert.deepEqual(state.availability.value, { 'SPY-USDT': 'missing', 'SPY-USDT-SWAP': 'available' })
  } finally { scope.stop() }
})
