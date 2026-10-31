import assert from 'node:assert/strict'
import test from 'node:test'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import { computed, reactive, ref, watch } from 'vue'
import { beijingDateTimeInput, candleOutlookBars } from '../src/utils/candleOutlook.js'
import { validFourHourTradePlan } from '../src/utils/fourHourTradePlan.js'

const snapshot = { timeframe: '4H', status: 'READY', price: 105, candleCloseTime: '2026-10-18T04:00:00Z' }
const long = { direction: 'LONG', label: '回踩做多', status: 'WAITING', entryLow: 100, entryHigh: 101, stopLoss: 98, target1: 104, target2: 107, rewardRisk: 2, trigger: '回踩后收盘确认', invalidation: '跌破止损位' }
const short = { direction: 'SHORT', label: '反弹做空', status: 'WAITING', entryLow: 109, entryHigh: 110, stopLoss: 112, target1: 106, target2: 103, rewardRisk: 2, trigger: '反弹后收盘确认', invalidation: '突破止损位' }
const sample = () => ({ timeframe: '4H', status: 'READY', reason: '4小时规则点位', referencePrice: 105, candleCloseTime: snapshot.candleCloseTime,
  validUntil: '2026-10-18T08:00:00Z', atr14: 2, support: 100, resistance: 110, preferredDirection: 'WAIT', setups: [
    { ...long, id: 'SUPPORT_PULLBACK_LONG', type: 'PULLBACK' },
    { ...short, id: 'RESISTANCE_PULLBACK_SHORT', type: 'PULLBACK' },
    { ...long, id: 'RESISTANCE_BREAKOUT_LONG', type: 'BREAKOUT', entryLow: 111, entryHigh: 112, stopLoss: 109, target1: 115, target2: 118 },
    { ...short, id: 'SUPPORT_BREAKOUT_SHORT', type: 'BREAKOUT', entryLow: 98, entryHigh: 99, stopLoss: 101, target1: 95, target2: 92 },
  ] })

test('four-hour plans require the same closed price, time and next four-hour expiry', () => {
  assert.equal(validFourHourTradePlan(sample(), snapshot), true)
  for (const patch of [{ timeframe: '1H' }, { referencePrice: 999 }, { candleCloseTime: '2026-10-18T00:00:00Z' },
    { validUntil: '2026-10-18T09:00:00Z' }, { atr14: 0 }, { support: -1 }, { resistance: 100 }, { preferredDirection: 'LONG' }]) {
    assert.equal(validFourHourTradePlan({ ...sample(), ...patch }, snapshot), false)
  }
  assert.equal(validFourHourTradePlan(sample(), { ...snapshot, timeframe: '1D' }), false)
  assert.equal(validFourHourTradePlan(sample(), { ...snapshot, status: 'INSUFFICIENT_DATA' }), false)
})

test('malformed entries, stops, targets and confirmations never become displayed trade levels', () => {
  for (const patch of [{ entryLow: 102 }, { entryHigh: null }, { stopLoss: 102 }, { target1: 100 }, { target2: NaN },
    { target2: 108 }, { rewardRisk: 3 }, { status: 'CONFIRMED' }, { direction: 'SHORT' }, { id: 'invented' }]) {
    const plan = sample()
    plan.setups[0] = { ...plan.setups[0], ...patch }
    assert.equal(validFourHourTradePlan(plan, snapshot), false)
  }
  const duplicate = sample()
  duplicate.setups[1] = duplicate.setups[0]
  assert.equal(validFourHourTradePlan(duplicate, snapshot), false)
})

test('unavailable history and blocked invalid setups cannot expose incomplete trade prices', () => {
  assert.equal(validFourHourTradePlan({ timeframe: '4H', status: 'UNAVAILABLE', reason: '连续历史不足', setups: [] }, snapshot), true)
  assert.equal(validFourHourTradePlan({ ...sample(), status: 'UNAVAILABLE' }, snapshot), false)
  const blocked = sample()
  blocked.setups[0] = { ...blocked.setups[0], status: 'BLOCKED', entryLow: null, entryHigh: null, stopLoss: null, target1: null, target2: null }
  assert.equal(validFourHourTradePlan(blocked, snapshot), true)
  blocked.setups[0].entryLow = 100
  assert.equal(validFourHourTradePlan(blocked, snapshot), false)
})

test('a confirmed scenario must still contain the reference close and match preferred direction', () => {
  const plan = sample()
  plan.referencePrice = 100.5
  plan.setups[0].status = 'CONFIRMED'
  plan.preferredDirection = 'LONG'
  assert.equal(validFourHourTradePlan(plan, { ...snapshot, price: 100.5 }), true)
  plan.preferredDirection = 'WAIT'
  assert.equal(validFourHourTradePlan(plan, { ...snapshot, price: 100.5 }), false)
})

test('the detail panel keeps entry plans on 4H while sharing the selected instrument and historical cutoff', async () => {
  const props = reactive({ instId: 'BTC-USDT-SWAP', bar: '15m', asOf: '2026-10-18T04:00:00Z' })
  const feeds = []
  const source = readFileSync(new URL('../src/components/CandleOutlookPanel.vue', import.meta.url), 'utf8')
    .match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')
  const context = vm.createContext({ computed, reactive, ref, watch, defineProps: () => props, defineEmits: () => () => {},
    beijingDateTimeInput, candleOutlookBars,
    useCandleOutlook: resolve => {
      const feed = { data: ref(null), loading: ref(false), error: ref(''), resolve, refreshes: 0, refresh() { feed.refreshes += 1 } }
      feeds.push(feed)
      return feed
    },
  })
  vm.runInContext(`${source}\nglobalThis.panel = { plan, fourHourSnapshot, refresh, refreshPlan }`, context)
  assert.equal(feeds.length, 2)
  assert.equal(feeds[0].resolve().bar, '15m')
  assert.deepEqual({ ...feeds[1].resolve() }, { instId: props.instId, bar: '4H', asOf: props.asOf, enabled: true })
  feeds[0].data.value = { timeframe: '15m', tradePlan: null }
  feeds[1].data.value = { timeframe: '4H', tradePlan: sample() }
  assert.equal(context.panel.plan.value.timeframe, '4H')
  await context.panel.refresh()
  assert.equal(feeds[0].refreshes, 1)
  assert.equal(feeds[1].refreshes, 1)
  props.bar = '4H'
  feeds[0].data.value = { timeframe: '4H', tradePlan: { ...sample(), preferredDirection: 'LONG' } }
  assert.equal(feeds[1].resolve().enabled, false)
  assert.equal(context.panel.plan.value.preferredDirection, 'LONG')
  await context.panel.refreshPlan()
  assert.equal(feeds[0].refreshes, 2)
  assert.equal(feeds[1].refreshes, 1)
  props.instId = 'ETH-USDT'
  props.asOf = '2026-10-17T08:00:00Z'
  assert.equal(feeds[1].resolve().instId, 'ETH-USDT')
  assert.equal(feeds[1].resolve().asOf, props.asOf)
})
