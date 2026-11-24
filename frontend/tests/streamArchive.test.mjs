import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import { ref } from 'vue'
import { isValidInstrument } from '../src/utils/instruments.js'

const source = readFileSync(new URL('../src/utils/streamArchive.js', import.meta.url), 'utf8')
  .replace(/^import .*$/gm, '').replace(/export (?=(?:function|const))/g, '')
const settle = async () => { for (let i = 0; i < 8; i++) await Promise.resolve() }

function fixture() {
  const timers = new Map(), requests = []
  let nextId = 0
  const context = vm.createContext({ ref, isValidInstrument,
    window: { setTimeout: (callback, delay) => { const id = ++nextId; timers.set(id, { callback, delay }); return id }, clearTimeout: id => timers.delete(id) },
    api: { post: (path, body) => new Promise((resolve, reject) => requests.push({ path, body, resolve, reject })) },
  })
  vm.runInContext(`${source}\nglobalThis.archive = { queueStreamTickers, queueStreamCandles, archiveError, stopStreamArchive }`, context)
  return { ...context.archive, requests, timers, runNext() {
    const entry = timers.entries().next().value
    assert.ok(entry, 'expected archive retry timer')
    timers.delete(entry[0]); entry[1].callback()
    return entry[1].delay
  } }
}

const ticker = (timestamp, last = '100') => ({ instId: 'BTC-USDT', ts: String(timestamp), last })

test('the archive never queues one-minute candles but still persists supported intervals', async () => {
  const archive = fixture()
  const closed = ['1000', '100', '102', '99', '101', '4', '0', '404', '1']
  archive.queueStreamCandles('BTC-USDT', '1m', [closed])
  assert.equal(archive.timers.size, 0)
  for (const bar of ['15m', '1H', '4H', '1W']) archive.queueStreamCandles('BTC-USDT', bar, [closed])
  archive.queueStreamCandles('BTC-USDT', '1m', [closed])
  archive.runNext()
  assert.deepEqual(Array.from(archive.requests[0].body.candles, row => row.bar), ['15m', '1H', '4H', '1W'])
  archive.requests[0].resolve({ data: { candles: 4 } })
  await settle()
  assert.equal(archive.timers.size, 0)
})

test('session end cancels queued writes and prevents late failures from retrying', async () => {
  const archive = fixture()
  archive.queueStreamTickers([ticker(1000)])
  archive.runNext()
  archive.queueStreamTickers([ticker(2000)])
  archive.stopStreamArchive()
  archive.requests[0].reject({ response: { status: 401 } })
  await settle()
  archive.queueStreamTickers([ticker(3000)])
  assert.equal(archive.timers.size, 0)
  assert.equal(archive.requests.length, 1)
  assert.equal(archive.archiveError.value, '')
})

test('archive service recovery clears its error only after successfully saving the latest queued quote', async () => {
  const archive = fixture()
  archive.queueStreamTickers([ticker(1000)])
  assert.equal(archive.runNext(), 500)
  assert.equal(archive.requests[0].path, '/crypto/stream/archive')
  archive.requests[0].reject(new Error('storage unavailable'))
  await settle()
  assert.match(archive.archiveError.value, /正在自动重试/)
  archive.queueStreamTickers([ticker(2000, '101')])
  assert.equal(archive.runNext(), 1000)
  assert.equal(archive.requests[1].body.tickers[0].ts, '2000')
  assert.ok(archive.archiveError.value, 'failure remains visible until confirmed success')
  archive.requests[1].resolve({ data: { tickers: 1, candles: 0 } })
  await settle()
  assert.equal(archive.archiveError.value, '')
  assert.equal(archive.timers.size, 0)
})

test('an older successful archive cannot remove a newer in-flight quote or downgrade a confirmed candle', async () => {
  const archive = fixture()
  const closed = ['1000', '100', '102', '99', '101', '4', '0', '404', '1']
  const provisional = ['1000', '100', '102', '99', '101', '5', '0', '505', '0']
  archive.queueStreamTickers([ticker(1000)])
  archive.queueStreamCandles('BTC-USDT', '15m', [closed])
  archive.runNext()
  archive.queueStreamTickers([ticker(2000, '101')])
  archive.queueStreamCandles('BTC-USDT', '15m', [provisional])
  archive.requests[0].resolve({ data: { tickers: 1, candles: 1 } })
  await settle()
  archive.runNext()
  const next = archive.requests[1].body
  assert.equal(next.tickers[0].ts, '2000')
  assert.equal(next.candles.length, 0, 'acknowledged closed candle is not replaced by an unfinished version')
  archive.requests[1].resolve({ data: { tickers: 1, candles: 0 } })
  await settle()
  assert.equal(archive.timers.size, 0)
})
