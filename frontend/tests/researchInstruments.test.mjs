import assert from 'node:assert/strict'
import test from 'node:test'
import { isResearchInstrument, researchInstrumentOptions } from '../src/utils/researchInstruments.js'
import { quantLiveValidation } from '../src/utils/quantLive.js'

test('research and live selection include actual favourite perpetuals and explicit spot counterparts without changing favourites', () => {
  const saved = ['DOGE-USDT', 'DOGE-USDT-SWAP', 'ADA-USDT', 'QQQ-USDT-SWAP', 'XAUT-USDT', 'BTC-USDT']
  const copy = [...saved]
  const options = researchInstrumentOptions(saved)
  assert.deepEqual(options.map(item => item.instId), ['BTC-USDT-SWAP', 'ETH-USDT-SWAP', 'DOGE-USDT-SWAP', 'ADA-USDT-SWAP', 'QQQ-USDT-SWAP', 'XAU-USDT-SWAP'])
  assert.equal(options.find(item => item.instId === 'DOGE-USDT-SWAP').mappedFromSpot, false)
  assert.equal(options.find(item => item.instId === 'ADA-USDT-SWAP').mappedFromSpot, true)
  assert.match(options.find(item => item.instId === 'XAU-USDT-SWAP').label, /现货对应/)
  assert.deepEqual(saved, copy)
})

test('selected route and verified backend contracts remain selectable while invalid or removed IDs cannot enter selections', () => {
  const options = researchInstrumentOptions(['SOL-USDT', 'XRP-USDT-SWAP', 'ETH-BTC', 'BAD?TOKEN'], ['AVAX-USDT-SWAP'], 'LINK-USDT-SWAP')
  assert.deepEqual(options.map(item => item.instId), ['BTC-USDT-SWAP', 'ETH-USDT-SWAP', 'AVAX-USDT-SWAP', 'LINK-USDT-SWAP'])
  for (const id of ['DOGE-USDT', 'SOL-USDT-SWAP', 'XRP-USDT-SWAP', 'DOGE-USD-SWAP', 'DOGE-USDT-SWAP?']) assert.equal(isResearchInstrument(id), false)
  assert.equal(isResearchInstrument('DOGE-USDT-SWAP'), true)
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
