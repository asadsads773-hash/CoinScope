<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import api from '../utils/api'
import { quantBars } from '../utils/quantBacktest'

const props = defineProps({
  options: { type: Array, required: true },
  status: { type: String, default: '' },
  unavailable: Boolean,
})
const emit = defineEmits(['retry', 'review'])
const factors = [
  { id: 'momentum', label: '价格动量' },
  { id: 'deviation', label: '价格偏离' },
  { id: 'volatility', label: '实现波动率' },
]
const instIds = ref([])
const bar = ref('4H')
const bars = ref(300)
const horizon = ref(3)
const factor = ref('momentum')
const report = ref(null)
const loading = ref(false)
const error = ref('')
const date = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'short' })
const percentile = new Intl.NumberFormat('zh-CN', { style: 'percent', maximumFractionDigits: 1 })
const ic = new Intl.NumberFormat('zh-CN', { minimumFractionDigits: 3, maximumFractionDigits: 3, signDisplay: 'exceptZero' })
let active
let initialized = false

const rows = computed(() => (report.value?.results || []).map(row => ({
  instId: row.instId,
  ...row.factors.find(item => item.id === factor.value),
})).sort((a, b) => (b.latestPercentile ?? -1) - (a.latestPercentile ?? -1)))

watch(() => props.options, options => {
  if (!initialized && options.length) {
    instIds.value = options.slice(0, 2).map(item => item.instId)
    initialized = true
    return
  }
  const remaining = instIds.value.filter(id => options.some(option => option.instId === id))
  if (remaining.length !== instIds.value.length) instIds.value = remaining
}, { immediate: true })
watch([instIds, bar, bars, horizon], clear, { flush: 'sync' })
onBeforeUnmount(clear)

function clear() {
  active?.abort()
  active = undefined
  loading.value = false
  error.value = ''
  report.value = null
}

async function scan() {
  if (loading.value || !instIds.value.length) return
  clear()
  const controller = new AbortController()
  active = controller
  loading.value = true
  try {
    const { data } = await api.post('/quant/factors/scan', {
      instIds: instIds.value, bar: bar.value, bars: bars.value, horizon: horizon.value,
    }, { signal: controller.signal, timeout: 150000 })
    if (active !== controller) return
    if (!Array.isArray(data?.results) || !Array.isArray(data?.unavailable) || !data?.snapshot) {
      throw new Error('因子报告不完整，请重新扫描。')
    }
    report.value = data
  } catch (failure) {
    if (active === controller) error.value = failure?.response?.data?.detail
      || '因子扫描暂未完成，请重试。'
  } finally {
    if (active === controller) {
      active = undefined
      loading.value = false
    }
  }
}

function download() {
  const url = URL.createObjectURL(new Blob([JSON.stringify(report.value, null, 2)], { type: 'application/json' }))
  const link = document.createElement('a')
  link.href = url
  link.download = `因子扫描-${report.value.snapshot.bar}-${report.value.snapshot.closedThrough}.json`
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}
</script>

<template>
  <section class="panel candidate-result factor-scan" aria-labelledby="factor-scan-title">
    <header>
      <h2 id="factor-scan-title">自选因子扫描</h2>
      <p>比较自选合约的动量、价格偏离和波动率，再选择合约进入策略复测。</p>
    </header>
    <form @submit.prevent="scan">
      <fieldset class="factor-contracts" :disabled="loading">
        <legend>永续合约（{{ instIds.length }} / 4）</legend>
        <label v-for="item in options" :key="item.instId">
          <input v-model="instIds" type="checkbox" :value="item.instId"
                 :disabled="instIds.length >= 4 && !instIds.includes(item.instId)" />
          {{ item.label }}
        </label>
        <p v-if="status" role="status">
          {{ status }} <button v-if="unavailable" type="button" class="outline-action" @click="emit('retry')">重试同步</button>
        </p>
      </fieldset>
      <div class="factor-controls">
        <label>扫描周期<select v-model="bar" :disabled="loading">
          <option v-for="item in quantBars" :key="item.value" :value="item.value">{{ item.label }}</option>
        </select></label>
        <label>K 线根数<input v-model.number="bars" type="number" min="300" max="600" required :disabled="loading" /></label>
        <label>收益观察期<select v-model.number="horizon" :disabled="loading">
          <option v-for="step in [1, 3, 6]" :key="step" :value="step">{{ step }} 根 K 线</option>
        </select></label>
        <button class="primary-action" type="submit" :disabled="loading || !instIds.length">
          {{ loading ? '正在扫描…' : '扫描自选' }}
        </button>
      </div>
      <p v-if="loading" role="status">正在读取同一时间窗口的已收盘 K 线。</p>
      <p v-if="error" role="alert">{{ error }}</p>
    </form>

    <div v-if="report" class="factor-results">
      <div class="factor-result-header">
        <h3>扫描结果</h3>
        <button v-if="rows.length" class="outline-action" type="button" @click="download">下载报告与快照</button>
      </div>
      <p>共同收盘 {{ date.format(report.snapshot.closedThrough) }} · 留出时段起点 {{ date.format(report.holdoutFrom) }}（北京时间）</p>
      <ul v-if="report.unavailable.length" class="factor-unavailable">
        <li v-for="item in report.unavailable" :key="item.instId">{{ item.instId }} · {{ item.detail }}</li>
      </ul>
      <template v-if="rows.length">
        <div class="factor-tabs" role="group" aria-label="显示因子">
          <button v-for="item in factors" :key="item.id" class="outline-action" type="button"
                  :aria-pressed="factor === item.id" @click="factor = item.id">{{ item.label }}</button>
        </div>
        <div class="factor-table" tabindex="0" role="region" aria-label="因子扫描结果表">
          <table>
            <thead><tr><th scope="col">合约</th><th scope="col" aria-sort="descending">当前分位</th>
              <th scope="col">前段 IC · 样本数</th><th scope="col">留出段 IC · 样本数</th><th scope="col">复测</th></tr></thead>
            <tbody>
              <tr v-for="row in rows" :key="row.instId">
                <th scope="row">{{ row.instId }}</th>
                <td class="factor-percentile">
                  <span class="factor-mobile-label" aria-hidden="true">当前分位</span>
                  <span>{{ row.latestPercentile == null ? '—' : percentile.format(row.latestPercentile) }}</span>
                  <meter v-if="row.latestPercentile != null" :value="row.latestPercentile" min="0" max="1" aria-hidden="true" />
                </td>
                <td v-for="(segment, index) in [row.development, row.holdout]" :key="index">
                  <span class="factor-mobile-label" aria-hidden="true">{{ index === 0 ? '前段' : '留出段' }} IC · 样本数</span>
                  {{ segment.rankIc == null ? '—' : ic.format(segment.rankIc) }} · {{ segment.samples }}
                </td>
                <td class="factor-review"><button class="outline-action" type="button" :aria-label="`复测 ${row.instId}`"
                            @click="emit('review', row.instId, report.snapshot.bar)">带入复测</button></td>
              </tr>
            </tbody>
          </table>
        </div>
        <p>当前分位以各合约自身前段为参照。IC 衡量因子与后续收益的秩相关，观察窗口不重叠；短横线表示样本不足或序列恒定。</p>
      </template>
    </div>
  </section>
</template>

<style scoped>
.factor-scan { min-width: 0; }
.factor-contracts { display: flex; gap: 8px 16px; flex-wrap: wrap; margin: 14px 0 0; border: 1px solid var(--line); padding: 10px 12px; min-width: 0; }
.factor-contracts legend { padding: 0 4px; font-size: 13px; font-weight: 600; }
.factor-contracts label { display: inline-flex; align-items: center; gap: 5px; font-size: 13px; }
.factor-contracts p { flex-basis: 100%; margin-top: 0; }
.factor-controls { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 130px), 1fr)); align-items: end; gap: 10px; margin-top: 12px; }
.factor-controls label { display: grid; gap: 5px; font-size: 12px; color: var(--muted); }
.factor-controls :is(input, select) { min-height: 38px; width: 100%; padding: 6px 8px; color: var(--ink); background: var(--surface); border: 1px solid var(--control-edge); border-radius: 4px; }
.factor-controls button { justify-self: start; }
.factor-results { margin-top: 18px; padding-top: 10px; border-top: 1px solid var(--line); }
.factor-result-header, .factor-tabs { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.factor-result-header { justify-content: space-between; }
.factor-result-header h3 { font-size: 15px; margin: 0; }
.factor-tabs { margin: 12px 0 4px; }
.factor-tabs [aria-pressed='true'] { background: var(--accent-soft); border-color: var(--accent); color: var(--accent-strong); }
.factor-table { overflow-x: auto; }
.factor-table table { width: 100%; border-collapse: collapse; font-size: 12px; }
.factor-table :is(th, td) { padding: 8px; text-align: right; white-space: nowrap; border-bottom: 1px solid var(--line); }
.factor-table :is(th, td):first-child { text-align: left; }
.factor-table thead { color: var(--muted); }
.factor-table tbody :is(th, td) { font-family: var(--mono); }
.factor-percentile span:not(.factor-mobile-label) { display: inline-block; min-width: 6ch; }
.factor-mobile-label { display: none; }
.factor-percentile meter { width: 62px; height: 8px; margin-inline-start: 8px; accent-color: var(--accent); }
.factor-percentile meter::-webkit-meter-optimum-value { background: var(--accent); }
.factor-unavailable { margin: 8px 0; padding-inline-start: 20px; color: var(--muted); font-size: 12px; }
@media (max-width: 640px) {
  .factor-table thead { clip-path: inset(50%); position: absolute; width: 1px; height: 1px; overflow: hidden; }
  .factor-table :is(table, tbody) { display: block; }
  .factor-table tbody tr { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); align-items: center; border-bottom: 1px solid var(--line); padding-block: 6px; }
  .factor-table tbody :is(th, td) { padding: 4px 0; text-align: left; border: 0; white-space: normal; }
  .factor-table tbody th { overflow-wrap: anywhere; }
  .factor-table td.factor-review { grid-area: 1 / 2; justify-self: end; }
  .factor-percentile { grid-column: 1 / -1; }
  .factor-mobile-label { display: block; color: var(--muted); font-family: var(--sans); font-size: 11px; }
}
</style>
