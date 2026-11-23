import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { historyRanges } from '../src/utils/chartHistory.js'
const selector = readFileSync(new URL('../src/components/HistoryRangeSelect.vue', import.meta.url), 'utf8')
test('history menu shows only unique candle intervals without date range descriptions or 5m', () => {
  assert.deepEqual(historyRanges.map(item => item.bar), ['1H', '4H', '1D'])
  assert.equal(new Set(historyRanges.map(item => item.intervalLabel)).size, historyRanges.length)
  assert.match(selector, /{{ item.intervalLabel }} K 线/)
  assert.doesNotMatch(selector, /近|item\.label|\?\.label|5分钟/)
  assert.match(selector, /role="option"/)
  assert.match(selector, /:aria-selected="modelValue === item.value"/)
})
