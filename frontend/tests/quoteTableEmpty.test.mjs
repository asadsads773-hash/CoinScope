import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import * as Vue from 'vue'
import { renderToString } from 'vue/server-renderer'
import { compileScript, parse } from '@vue/compiler-sfc'
import * as format from '../src/utils/format.js'
import * as instruments from '../src/utils/instruments.js'

const descriptor = parse(readFileSync(new URL('../src/components/QuoteTable.vue', import.meta.url), 'utf8')).descriptor
const compiled = compileScript(descriptor, { id: 'quote-table-empty-test', inlineTemplate: true })
const context = {
  ...format, ...instruments,
  useMarketStore: () => ({ turnovers: {}, fundingRates: {}, metricErrors: {} }),
  AppIcon: { render: () => Vue.h('span', { 'aria-hidden': 'true' }) },
  RouterLink: { props: ['to'], setup: (props, { slots }) => () => Vue.h('a', { href: props.to }, slots.default?.()) },
}
let source = compiled.content.replace(/import\s*\{([^}]+)\}\s*from\s*['"]vue['"];?/g, (_, names) => {
  for (const entry of names.split(',')) {
    const [name, alias] = entry.trim().split(/\s+as\s+/)
    context[alias || name] = Vue[name]
  }
  return ''
}).replace(/^import .*$/gm, '').replace('export default', 'globalThis.QuoteTable =')
vm.runInNewContext(source, context)
const render = props => renderToString(Vue.createSSRApp(context.QuoteTable, { instIds: [], tickers: {}, ...props }))

test('empty quotes render readable status outside the wide scroll table', async () => {
  const html = await render({ emptyMessage: '当前没有现货自选，从上方添加一个品种。' })
  assert.match(html, /class="quote-table-empty"/)
  assert.match(html, /role="status"/)
  assert.match(html, /当前没有现货自选，从上方添加一个品种。/)
  assert.doesNotMatch(html, /<table\b|<thead\b/)
})

test('populated quotes retain table headers, links, removal, loading and error feedback', async () => {
  const html = await render({ instIds: ['BTC-USDT'], removable: true, loading: true })
  assert.match(html, /<table\b/)
  assert.match(html, /<thead\b/)
  assert.match(html, /href="\/markets\/BTC-USDT"/)
  assert.match(html, /aria-label="移除 BTC-USDT"/)
  assert.match(html, /正在读取行情…/)
  assert.doesNotMatch(html, /class="quote-table-empty"/)
  const failed = await render({ instIds: ['BTC-USDT'], error: 'OKX 暂不可用' })
  assert.match(failed, /行情源 暂不可用/)
  assert.match(failed, /role="alert"/)
})

test('only the perpetual turnover uses the 96 closed quarter-hour candle window', async () => {
  const spot = await render({ instIds: ['BTC-USDT'] })
  const swap = await render({ instIds: ['BTC-USDT-SWAP'] })
  assert.match(spot, /过去 24 小时真实成交额/)
  assert.doesNotMatch(spot, /15 分钟汇总/)
  assert.match(swap, /最近连续 96 根已收盘的 15 分钟 K 线成交额汇总/)
  assert.match(swap, /15 分钟汇总/)
})
