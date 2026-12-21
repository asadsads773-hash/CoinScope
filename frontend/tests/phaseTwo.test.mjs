import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import { ref, computed, shallowRef } from 'vue'
import { chartPeriods, marketFrame, periodEnd } from '../src/utils/marketFrame.js'
import { H4, STRUCTURE_VERSION } from '../src/utils/structure4h.js'
import { structurePlans } from '../src/utils/structurePlans.js'

const source = readFileSync(new URL('../src/views/Workbench.vue', import.meta.url), 'utf8')
const script = source.match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')
const fixedNow = Date.parse('2026-12-15T13:00:00+08:00')
const cutoff = periodEnd(fixedNow, '4H')
const weekEnd = periodEnd(fixedNow, '1W')

class FixedDate extends Date {
  constructor(...args) {
    super(...(args.length ? args : [fixedNow]))
  }
  static now() {
    return fixedNow
  }
}

const marketBases = { BTC: 60_000, XAU: 2_500, QQQ: 100, SPY: 500 }

function history(instId = 'QQQ-USDT-SWAP', bar = '4H') {
  const base = marketBases[instId.split('-')[0]] || 100
  const range = base * 0.1
  const step = chartPeriods[bar].step
  const end = periodEnd(fixedNow, bar)
  const bars = Array.from({ length: 70 }, (_, index) => ({
    datetime: new Date(end + (index - 70) * step).toISOString(),
    open: base,
    close: base,
    high: index % 6 === 3 ? base + range : base + range * 0.3,
    low: index % 6 === 2 ? base - range : base - range * 0.3,
    volume: 10,
    confirmed: true,
  }))
  bars.push({
    datetime: new Date(end).toISOString(),
    open: base + 1,
    high: base + range,
    low: base - range,
    close: base + 2,
    volume: 5,
    confirmed: false,
  })
  return {
    candles: bars,
    instId,
    bar,
    source: 'mixed',
    apiCandles: 69,
    databaseCandles: 2,
    nextBefore: Date.parse(bars[0].datetime),
    hasMore: false,
    warning: '实时行情暂不可用，显示已保存的 K 线。',
  }
}

function fixture(initial) {
  const state = { ...initial }
  const requests = []
  const periodWatchers = []
  const context = {
    ref,
    computed,
    shallowRef,
    watch(source, handler) { periodWatchers.push({ source, handler }) },
    onMounted() {},
    onBeforeUnmount() {},
    defineProps: () => ({ factorPanel: false, visible: true }),
    useRoute: () => ({ query: { asset: initial.asset || 'QQQ' }, meta: { variant: 'A', label: '交易工作台' } }),
    useRouter: () => ({ push() {} }),
    authSession: ref({ user: { canTrade: false, readOnly: true } }),
    api: {
      get(path, options) {
        requests.push({ path, params: options?.params, signal: options?.signal })
        if (path === '/crypto/instrument-availability') {
          if (state.availabilityFail) return Promise.reject(Error('unavailable'))
          const ids = options.params.instIds.split(',')
          const data = Object.fromEntries(ids.map((id, index) => [id, index === 2 && !state.allAvailable
            ? 'inactive' : 'available']))
          return Promise.resolve({ data: state.malformedAvailability ? {} : data })
        }
        const historyRequest = path.match(/^\/crypto\/([A-Z]+-USDT-SWAP)\/history\/page$/)
        if (historyRequest) {
          const instId = historyRequest[1]
          const bar = options.params.bar
          const failed = state.historyFail === true
            || typeof state.historyFail === 'function' && state.historyFail(instId)
          if (failed) return Promise.reject(Error('unavailable'))
          const page = history(instId, bar)
          return Promise.resolve({
            data: state.historyTransform ? state.historyTransform(instId, bar, page) : page,
          })
        }
        return Promise.reject(Error('unexpected request'))
      },
    },
    window: { addEventListener() {}, removeEventListener() {} },
    setInterval: () => 1,
    clearInterval() {},
    Date: FixedDate,
    AbortController,
    marketFrame,
    chartPeriods,
    periodEnd,
    STRUCTURE_VERSION,
    structurePlans,
  }
  vm.createContext(context)
  vm.runInContext(`${script}
    globalThis.workbench = { refresh, availability, availabilityLoaded, availabilityError,
      tradable, market, markets, availabilityLabel, sourceLabel,
      delayLabel, ASSET_META, frames, frameErrors, period, busy };`, context)
  return { view: context.workbench, requests, state, context, periodWatchers }
}

async function idle(view) {
  while (view.busy.value) await new Promise(resolve => setTimeout(resolve, 0))
}

test('four-market availability gates plans and source, delay, forming and version stay traceable', async () => {
  const f = fixture({ allAvailable: false })
  await f.view.refresh()
  assert.equal(f.view.availabilityLoaded.value, true)
  assert.equal(f.view.tradable('QQQ'), false)
  assert.equal(f.view.availabilityLabel('QQQ'), '已暂停')
  assert.equal(f.view.availability.value['QQQ-USDT-SWAP'], 'inactive')
  assert.equal(f.view.market.value.source, 'mixed')
  assert.equal(f.view.market.value.apiCandles, 69)
  assert.equal(f.view.market.value.databaseCandles, 2)
  assert.equal(f.view.market.value.warning, '实时行情暂不可用，显示已保存的 K 线。')
  assert.equal(f.view.market.value.forming.confirmed, false)
  assert.equal(f.view.market.value.algorithmVersion, 'zones-v1')
  assert.equal(f.view.market.value.dataCutoff, cutoff)
  assert.equal(f.view.sourceLabel(f.view.market.value), 'OKX + 本地归档')
  assert.match(f.view.delayLabel(f.view.market.value), /1 小时/)
  assert.deepEqual(Object.keys(f.view.frames.value).sort(), ['BTC', 'QQQ', 'SPY', 'XAU'])
  assert.match(f.view.ASSET_META.BTC.relationship, /BTC 永续衍生品（非现货）/)
  assert.match(f.view.ASSET_META.XAU.relationship, /代理/)
  assert.deepEqual(f.view.ASSET_META.QQQ.instId, 'QQQ-USDT-SWAP')
  assert.match(f.view.ASSET_META.QQQ.relationship, /代理/)
  assert.match(f.view.ASSET_META.SPY.relationship, /代理/)
  const historyRequest = f.requests.find(item => item.path.includes('history/page'))
  assert.equal(historyRequest.params.bar, '4H')
  assert.equal(historyRequest.params.limit, 300)
  const availabilityRequest = f.requests.find(item => item.path === '/crypto/instrument-availability')
  assert.equal(availabilityRequest.params.instIds.split(',').length, 4)
  assert.ok(f.requests.every(r=>r.path!=='/crypto/opportunities'))
})

test('availability refreshes independently without local trading plans', async () => {
  const f = fixture({ allAvailable: false })
  await f.view.refresh()
  assert.equal(f.view.tradable('QQQ'), false)
  f.state.allAvailable = true
  await f.view.refresh(true)
  assert.equal(f.view.tradable('QQQ'), true)
  assert.equal(f.view.market.value.algorithmVersion, 'zones-v1')
  assert.equal(f.view.market.value.dataCutoff,cutoff)
  assert.equal(f.view.market.value.plans,undefined)
  f.state.availabilityFail = true
  await f.view.refresh(true)
  assert.equal(Object.keys(f.view.availability.value).length, 0)
  assert.equal(f.view.availabilityLoaded.value, true)
  assert.match(f.view.availabilityError.value, /已停止生成计划/)
  assert.equal(f.view.tradable('QQQ'),false)
  assert.equal(f.view.tradable('QQQ'), false)
  assert.ok(f.requests.every(r=>r.path!=='/crypto/opportunities'))
})

test('malformed availability fails closed', async () => {
  const f = fixture({ allAvailable: true, malformedAvailability: true })
  await f.view.refresh()
  assert.equal(f.view.availabilityLoaded.value, true)
  assert.equal(f.view.tradable('QQQ'), false)
  assert.match(f.view.availabilityError.value, /状态暂不可用/)
  assert.equal(f.view.tradable('QQQ'),false)
})

test('per-request fixtures normalize attribution and preserve full history metadata', async () => {
  const f = fixture({ allAvailable: true })
  f.state.historyTransform = (instId, bar, page) => ({
    ...page,
    instId: ` ${instId.toLowerCase()} `,
    bar: bar.toLowerCase(),
  })
  await f.view.refresh()
  for (const [asset, meta] of Object.entries(f.view.ASSET_META)) {
    const frame = f.view.frames.value[asset]
    assert.equal(frame.instId, meta.instId)
    assert.equal(frame.bar, '4H')
    assert.equal(frame.apiCandles, 69)
    assert.equal(frame.databaseCandles, 2)
    assert.equal(frame.nextBefore, Date.parse(frame.bars[0].datetime))
    assert.equal(frame.hasMore, false)
    assert.equal(f.requests.filter(item => item.path === `/crypto/${meta.instId}/history/page`).length, 1)
  }
})

test('wrong-contract history cannot enter BTC support, resistance or local plans', async () => {
  const f = fixture({ allAvailable: true, asset: 'BTC' })
  await f.view.refresh()
  assert.ok(f.view.market.value.zones.support)
  assert.ok(f.view.market.value.zones.support)
  f.state.historyTransform = (instId, bar, page) => instId === 'BTC-USDT-SWAP'
    ? { ...history('QQQ-USDT-SWAP', bar), instId: 'QQQ-USDT-SWAP' }
    : page
  await f.view.refresh(true)
  assert.equal(f.view.frames.value.BTC, undefined)
  assert.equal(f.view.market.value, undefined)
  assert.equal(f.view.frames.value.BTC?.zones?.support,undefined)
  assert.deepEqual(Object.keys(f.view.markets.value).sort(), ['QQQ', 'SPY', 'XAU'])
})

test('wrong-period history is unavailable without affecting the other markets', async () => {
  const f = fixture({ allAvailable: true, asset: 'XAU' })
  await f.view.refresh()
  f.state.historyTransform = (instId, bar, page) => instId === 'XAU-USDT-SWAP'
    ? { ...page, bar: '1H' }
    : page
  await f.view.refresh(true)
  assert.equal(f.view.frames.value.XAU, undefined)
  assert.equal(f.view.market.value, undefined)
  assert.equal(f.view.frames.value.XAU?.zones?.support,undefined)
  assert.deepEqual(Object.keys(f.view.markets.value).sort(), ['BTC', 'QQQ', 'SPY'])
})

test('missing identifiers or history metadata fail closed for one market', async () => {
  for (const field of ['candles', 'instId', 'bar', 'source', 'apiCandles', 'databaseCandles',
    'nextBefore', 'hasMore', 'warning']) {
    const f = fixture({ allAvailable: true, asset: 'BTC' })
    await f.view.refresh()
    f.state.historyTransform = (instId, bar, page) => {
      if (instId !== 'BTC-USDT-SWAP') return page
      const broken = { ...page }
      delete broken[field]
      return broken
    }
    await f.view.refresh(true)
    assert.equal(f.view.frames.value.BTC, undefined, field)
    assert.equal(Object.values(f.view.frames.value).filter(Boolean).length, 3, field)
  }
  const f = fixture({ allAvailable: true, asset: 'BTC' })
  await f.view.refresh()
  f.state.historyTransform = (instId, bar, page) => instId === 'BTC-USDT-SWAP'
    ? { ...page, databaseCandles: page.databaseCandles + 1 }
    : page
  await f.view.refresh(true)
  assert.equal(f.view.frames.value.BTC, undefined)
  assert.deepEqual(Object.keys(f.view.markets.value).sort(), ['QQQ', 'SPY', 'XAU'])
})

test('one failed market history leaves the other three markets updating', async () => {
  const f = fixture({ allAvailable: true, asset: 'SPY' })
  await f.view.refresh()
  f.state.historyFail = instId => instId === 'SPY-USDT-SWAP'
  f.state.historyTransform = (instId, bar, page) => instId === 'QQQ-USDT-SWAP'
    ? { ...page, warning: 'QQQ 本轮已更新' }
    : page
  await f.view.refresh(true)
  assert.equal(f.view.frames.value.SPY, undefined)
  assert.equal(f.view.market.value, undefined)
  assert.equal(f.view.frames.value.QQQ.warning, 'QQQ 本轮已更新')
  assert.deepEqual(Object.keys(f.view.markets.value).sort(), ['BTC', 'QQQ', 'XAU'])
})

test('a failed history refresh removes the prior market frame instead of showing stale plans', async () => {
  const f = fixture({ allAvailable: true })
  await f.view.refresh()
  assert.equal(f.view.market.value.source, 'mixed')
  f.state.historyFail = true
  await f.view.refresh(true)
  assert.equal(f.view.market.value, undefined)
  assert.equal(f.view.frames.value.QQQ, undefined)
})

test('workbench renders proxy labels and delegates to the shared indicator', () => {
  for (const text of ['实际合约', '可交易状态', '行情来源', '数据延迟', '形成中', 'algorithmVersion',
    'DecisionIndicator compact :asset="sym"', 'STRUCTURE_VERSION']) {
    assert.match(source, new RegExp(text))
  }
  assert.doesNotMatch(source, /range:'1Y'/)
})

test('same-period gap and forming snapshots keep refreshing without changing confirmed signals', async () => {
  const f = fixture({ allAvailable: true })
  f.state.historyTransform = (instId, bar, page) => instId === 'QQQ-USDT-SWAP'
    ? { ...page, candles: page.candles.slice(0, 69), apiCandles: 68, databaseCandles: 1,
        nextBefore: Date.parse(page.candles[0].datetime) }
    : page
  await f.view.refresh()
  const partial = f.view.frames.value.QQQ
  assert.equal(partial.partial, true)
  assert.equal(partial.end, cutoff)
  assert.equal(partial.bars.length, 69)
  assert.deepEqual(partial.zones, {})
  assert.equal(partial.forming, null)
  const firstRequests = f.requests.length

  f.state.historyTransform = (instId, bar, page) => {
    if (instId !== 'QQQ-USDT-SWAP') return page
    const updated = structuredClone(page)
    updated.candles[70] = { ...page.candles.at(-1), close: 115, high: 116, volume: 9 }
    return updated
  }
  await f.view.refresh()
  assert.ok(f.requests.length > firstRequests)
  assert.equal(f.view.frames.value.QQQ.forming.close, 115)
  assert.equal(f.view.frames.value.QQQ.forming.volume, 9)

  f.state.historyTransform = (instId, bar, page) => instId === 'QQQ-USDT-SWAP'
    ? { ...page, apiCandles: 69, databaseCandles: 2 }
    : page
  await f.view.refresh()
  const complete = f.view.frames.value.QQQ
  assert.notEqual(complete.partial, true)
  assert.equal(complete.bars.length, 70)
  assert.equal(complete.forming.close, 102)
  assert.equal(complete.end, cutoff)
  assert.ok(complete.zones.support)
})

test('period cancellation and busy gate prevent stale 4H frames from overwriting weekly data', async () => {
  const f = fixture({ allAvailable: true })
  let pending4h
  f.state.historyTransform = (instId, bar, page) => {
    if (instId !== 'QQQ-USDT-SWAP' || bar !== '4H') return page
    return new Promise(resolve => { pending4h = () => resolve(page) })
  }
  const original = f.view.refresh()
  await Promise.resolve()
  const oldSignal = f.requests.find(item => item.path.endsWith('QQQ-USDT-SWAP/history/page')).signal
  assert.equal(oldSignal.aborted, false)

  const watcher = f.periodWatchers.find(item => item.source === f.view.period)
  f.view.period.value = '1W'
  watcher.handler()
  const duringBusy = f.requests.length
  const refreshDuringBusy = f.view.refresh()
  assert.equal(f.requests.length, duringBusy)
  await refreshDuringBusy
  const weeklyRequests = f.requests.filter(item => item.path.endsWith('QQQ-USDT-SWAP/history/page')
    && item.params.bar === '1W')
  assert.equal(weeklyRequests.length, 1)
  assert.equal(oldSignal.aborted, true)
  await idle(f.view)

  pending4h()
  await original
  assert.equal(f.view.frames.value.QQQ.bar, '1W')
  assert.equal(f.view.frames.value.QQQ.end, weekEnd)
  assert.equal(f.view.frames.value.QQQ.bars.length, 70)
})

test('weekly forming evolution stays display-only while signals use confirmed Monday bars', async () => {
  const f = fixture({ allAvailable: true })
  const toggle = f.periodWatchers.find(item => item.source === f.view.period)
  f.view.period.value = '1W'
  toggle.handler()
  await idle(f.view)
  const weekly = f.view.frames.value.QQQ
  assert.equal(weekly.end, weekEnd)
  assert.equal(weekly.bars.length, 70)
  assert.equal(weekly.forming.datetime, new Date(weekEnd).toISOString())
  assert.equal(weekly.algorithmVersion, STRUCTURE_VERSION)
  assert.ok(weekly.zones.support)

  f.state.historyTransform = (instId, bar, page) => {
    if (instId !== 'QQQ-USDT-SWAP' || bar !== '1W') return page
    const updated = structuredClone(page)
    updated.candles[70] = { ...updated.candles[70], confirmed: false, close: 121, high: 122, volume: 12 }
    return updated
  }
  await f.view.refresh()
  const evolved = f.view.frames.value.QQQ
  assert.equal(evolved.forming.close, 121)
  assert.equal(evolved.forming.volume, 12)
  assert.equal(evolved.atr, weekly.atr)
  assert.equal(evolved.dataCutoff, weekly.dataCutoff)
  assert.equal(evolved.zoneSide, weekly.zoneSide)
  assert.deepEqual(evolved.stats, weekly.stats)
  assert.deepEqual(evolved.zones, weekly.zones)
  assert.deepEqual(evolved.bars, weekly.bars)
  assert.deepEqual(evolved.zones,weekly.zones)
})

test('marketFrame rejects same-page forming and confirmed conflicts while allowing clean promotion', () => {
  const all = history('QQQ-USDT-SWAP', '4H').candles
  const closed = all.slice(0, 70)
  const forming = all.at(-1)
  const confirming = { ...forming, confirmed: true }
  const conflicting = { ...confirming, close: 103 }
  assert.throws(() => marketFrame([...closed, forming, conflicting], cutoff))
  assert.throws(() => marketFrame([...closed, confirming, conflicting], cutoff))
  const frame = marketFrame([...closed, forming, confirming], cutoff)
  assert.equal(frame.forming, null)
  assert.equal(frame.bars.at(-1).confirmed, true)
})
