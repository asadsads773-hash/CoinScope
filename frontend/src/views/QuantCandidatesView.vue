<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import BtcBreakoutEvents from '../components/BtcBreakoutEvents.vue'
import BtcMonthlyReview from '../components/BtcMonthlyReview.vue'
import FusionExperiment from '../components/LegacyFusionExperiment.vue'
import StrategyCompetitionPanel from '../components/StrategyCompetitionPanel.vue'
import { useMarketStore } from '../stores/market'
import { useWatchlistPerpetuals } from '../composables/useWatchlistPerpetuals'
import { allowedQuantBars, quantBars, quantTemplateParametersValidation, quantTemplateRetired } from '../utils/quantBacktest'
import { executionLink, readQuantSelection } from '../utils/quantSelection'
import { getCurrentUser } from '../utils/authSession'
import api from '../utils/api'

defineProps({ visible: { type: Boolean, default: true } })
const route = useRoute()
const seed = readQuantSelection(route.query) || (route.query.fusion==='btc'
  ? {instId:'BTC-USDT-SWAP',bar:'4H',parameters:{}} : null)
const user = computed(() => getCurrentUser())
const { options, status, unavailable, retry } = useWatchlistPerpetuals(useMarketStore())
const templates = ref([])
const checked = ref([])
const instrument = ref(null)
const instrumentRetry = ref(0)
const catalogLoading = ref(false)
const catalogError = ref('')
const instrumentError = ref('')
const runError = ref('')
const running = ref(false)
const report = ref(null)
const reviewForm = ref(null)
const parameters = reactive({})
const form = reactive({
  instId: seed?.instId || '', bar: seed?.bar || '4H', bars: 600, unitVolume: '',
  capital: 10000, ratePercent: .05, slippageBps: 2, includeFunding: true, useBreakout: false, breakoutWindow: 20,
})
const date = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'short' })
const amount = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 4, signDisplay: 'exceptZero' })
const tone = value => value > 0 ? 'positive' : value < 0 ? 'negative' : ''
const candidateOptions = computed(() => seed && !options.value.some(item => item.instId === seed.instId)
  ? [...options.value, { instId: seed.instId, label: seed.instId }] : options.value)
const available = computed(() => templates.value.filter(item => allowedQuantBars(item).some(bar => bar.value === form.bar)
  && !quantTemplateRetired(item, form.instId, form.bar)))
const retiredPreset = computed(() => seed?.instId === form.instId && seed.bar === form.bar
  && quantTemplateRetired(templates.value.find(item => item.id === seed.templateId), form.instId, form.bar))
const selected = computed(() => available.value.filter(item => checked.value.includes(item.id)))
const competitionCandidates = computed(() => selected.value.map(item => ({ id: item.id, name: item.name })))
const hasDoubleMa = computed(() => selected.value.some(item => item.id === 'double-ma'))
const minimumBars = computed(() => Math.max(300, ...selected.value.map(item =>
  Math.max(item.minimumBars?.[form.bar] || 300, (item.warmupBars?.[form.bar] || 0) + 300))))
const maximumBars = computed(() => form.includeFunding
  ? Math.min(3000, 88 * barsPerDay[form.bar] + Math.max(0, ...selected.value.map(item => item.warmupBars?.[form.bar] || 0)))
  : 3000)
const ready = computed(() => !!instrument.value && selected.value.length > 0)
const payload = computed(() => ({
  instId: form.instId, bar: form.bar, bars: form.bars, unitVolume: form.unitVolume, capital: form.capital,
  rate: form.ratePercent / 100, slippageBps: form.slippageBps, includeFunding: form.includeFunding,
  ...(form.useBreakout && hasDoubleMa.value ? { breakoutWindow: form.breakoutWindow } : {}),
  cases: selected.value.map(item => ({
    templateId: item.id,
    parameters: Object.fromEntries(item.parameters.map(field => [field.key, parameters[item.id][field.key]])),
  })),
}))
const results = computed(() => [...(report.value?.cases || [])].sort((a, b) =>
  (b.stressNetPnl ?? -Infinity) - (a.stressNetPnl ?? -Infinity)))
const control = computed(() => report.value?.cases.find(item => item.id === 'double-ma'))
const experiment = computed(() => report.value?.cases.find(item => item.id === 'breakout-filter'))
const delta = computed(() => Number.isFinite(control.value?.stressNetPnl) && Number.isFinite(experiment.value?.stressNetPnl)
  ? experiment.value.stressNetPnl - control.value.stressNetPnl : null)
const labels = { database: '项目历史库', api: '项目行情接口', mixed: '项目历史库与行情接口' }
const barsPerDay = { '15m': 96, '1H': 24, '4H': 6 }
watch([minimumBars, maximumBars,()=>selected.value.length], ([min,max])=>{
  if(selected.value.length && min<=max)form.bars=Math.min(max,Math.max(min,form.bars))
})
let active, catalogRequest

function clearReport() {
  active?.abort()
  active = undefined
  running.value = false
  report.value = null
  runError.value = ''
}
watch(payload, clearReport, { flush: 'sync' })
watch(candidateOptions, items => {
  if (items.length && !items.some(item => item.instId === form.instId)) form.instId = items[0].instId
}, { immediate: true })
watch(available, items => {
  if (!items.length) { checked.value = []; return }
  const existing = checked.value.filter(id => items.some(item => item.id === id))
  if (existing.length) checked.value = existing
  else checked.value = seed && items.some(item => item.id === seed.templateId)
    ? [seed.templateId] : items.map(item => item.id)
})
watch([() => form.instId, instrumentRetry], async ([instId], _, onCleanup) => {
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  instrument.value = null
  instrumentError.value = ''
  form.unitVolume = ''
  if (!instId) return
  try {
    const { data } = await api.get('/quant/live/instruments/' + encodeURIComponent(instId), { signal: controller.signal })
    if (controller.signal.aborted) return
    if (data?.instId !== instId || !(Number(data.minSz) > 0)) throw new Error()
    instrument.value = data
    form.unitVolume = seed?.instId === instId && seed.unitVolume >= Number(data.minSz) ? seed.unitVolume : Number(data.minSz)
  } catch {
    if (!controller.signal.aborted) instrumentError.value = '暂时无法读取所选合约规格，请切换品种或重试。'
  }
}, { immediate: true })

async function loadCatalog() {
  catalogRequest?.abort()
  const controller = new AbortController()
  catalogRequest = controller
  catalogLoading.value = true
  catalogError.value = ''
  try {
    const { data } = await api.get('/quant/templates', { signal: controller.signal })
    if (controller.signal.aborted) return
    if (!Array.isArray(data?.templates)) throw new Error()
    const entries = data.templates.filter(item => item.id !== 'test-strategy' && Array.isArray(item.parameters))
    for (const item of entries) {
      parameters[item.id] = Object.fromEntries(item.parameters.map(field => [field.key,
        item.id === seed?.templateId && Object.hasOwn(seed.parameters, field.key) ? seed.parameters[field.key] : field.default]))
    }
    templates.value = entries
    if (!entries.length) catalogError.value = '当前策略目录没有可复测的模板。'
  } catch {
    if (!controller.signal.aborted) catalogError.value = '暂时无法读取项目的策略目录。'
  } finally {
    if (!controller.signal.aborted) catalogLoading.value = false
  }
}

function publicError(error) {
  return error?.response?.data?.detail || error?.response?.data?.message || '复测暂未完成，请稍后重试。'
}

async function run() {
  if (running.value || !ready.value) return
  for (const item of selected.value) {
    const error = quantTemplateParametersValidation(item, parameters[item.id])
    if (error) { runError.value = item.name + ' · ' + error; return }
  }
  clearReport()
  const input = payload.value
  const controller = new AbortController()
  active = controller
  running.value = true
  try {
    const { data } = await api.post('/quant/candidates/run', input, { signal: controller.signal, timeout: 150000 })
    if (active !== controller) return
    if (data?.instId !== input.instId || data.bar !== input.bar || !Array.isArray(data.cases)) {
      runError.value = '复测结果与当前选择不匹配。'
      return
    }
    report.value = data
  } catch (error) {
    if (active === controller) runError.value = publicError(error)
  } finally {
    if (active === controller) { active = undefined; running.value = false }
  }
}

function download() {
  const url = URL.createObjectURL(new Blob([JSON.stringify(report.value, null, 2)], { type: 'application/json' }))
  const link = document.createElement('a')
  link.href = url
  link.download = [report.value.instId, report.value.bar, '策略复测.json'].join('-')
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}
function demoLink(row) {
  return executionLink({
    templateId: row.templateId, instId: report.value.instId, bar: report.value.bar, parameters: row.parameters,
  })
}
function reviewFactor(instId, bar) {
  form.instId = instId
  form.bar = bar
  reviewForm.value?.scrollIntoView({ block: 'start' })
  reviewForm.value?.querySelector('select')?.focus({ preventScroll: true })
}
defineExpose({ reviewFactor })
onMounted(loadCatalog)
onBeforeUnmount(() => { catalogRequest?.abort(); clearReport() })
</script>

<template>
  <section class="real-quant" aria-label="候选策略复测">
    <FusionExperiment v-if="visible" id="btc-fusion" compact :candidate="report" @settings="reviewForm?.scrollIntoView({block:'start'})" />
    <RouterLink class="outline-action" :to="{name:'quant-research',query:{...route.query,tab:'factors'},hash:'#factor-scan-title'}">自选因子扫描 →</RouterLink>
    <BtcBreakoutEvents v-if="visible" id="btc-breakout-events" />
    <BtcMonthlyReview v-if="visible" id="btc-monthly-review" :operator="user?.canTrade === true" />

    <form id="candidate-settings" ref="reviewForm" class="panel candidate-result candidate-baseline" @submit.prevent="run">
      <h2>复测设置</h2>
      <p v-if="retiredPreset" role="status">该策略已从 BTC 永续 4 小时候选列表下架。</p>
      <div class="candidate-fields">
        <label>合约<select v-model="form.instId"><option disabled value="">选择自选永续合约</option><option v-for="item in candidateOptions" :key="item.instId" :value="item.instId">{{ item.label }}</option></select></label>
        <label>周期<select v-model="form.bar" aria-label="周期"><option v-for="bar in quantBars" :key="bar.value" :value="bar.value">{{ bar.label }}</option></select></label>
      <label>K 线根数（{{minimumBars}}–{{maximumBars}}，含预热）<input v-model.number="form.bars" type="number" :min="minimumBars" :max="maximumBars" required /></label>
        <label>每单位合约张数<input v-model.number="form.unitVolume" type="number" :min="instrument?.minSz" max="100" :step="instrument?.lotSz || 'any'" required /></label>
        <label>回放资金（USDT）<input v-model.number="form.capital" type="number" min="10000" max="100000000" step="any" required /></label>
        <label>单边手续费（%）<input v-model.number="form.ratePercent" type="number" min="0.0001" max="1" step="any" required /></label>
        <label>单边滑点（bps）<input v-model.number="form.slippageBps" type="number" min="0.01" max="100" step="any" required /></label>
        <label>成本口径<select v-model="form.includeFunding"><option :value="true">交易成本与历史资金费</option><option :value="false">仅交易成本</option></select></label>
      </div>
      <p v-if="status" role="status">{{ status }} <button v-if="unavailable" class="outline-action" type="button" @click="retry">重试同步</button></p>
      <p v-if="instrumentError" role="alert">{{ instrumentError }} <button class="outline-action" type="button" @click="instrumentRetry++">重试读取合约</button></p>
      <p v-if="catalogLoading" role="status">正在读取当前策略目录…</p>
      <p v-if="catalogError" role="alert">{{ catalogError }} <button class="outline-action" type="button" @click="loadCatalog">重试</button></p>
      <fieldset v-if="available.length" class="candidate-template-field">
        <legend>参与复测的策略 <small>已选 {{ selected.length }} / {{ available.length }}</small></legend>
        <button class="outline-action" type="button" @click="checked = selected.length === available.length ? [] : available.map(item => item.id)">{{ selected.length === available.length ? '清空选择' : '全选策略' }}</button>
        <div class="candidate-template-grid">
          <div v-for="item in available" :key="item.id">
            <label><input v-model="checked" type="checkbox" :value="item.id" />{{ item.name }}</label>
            <details v-if="checked.includes(item.id)" class="real-raw">
              <summary>参数</summary>
              <div class="candidate-fields">
                <label v-for="field in item.parameters" :key="field.key">{{ field.label }}
                  <input v-if="field.type === 'boolean'" v-model="parameters[item.id][field.key]" type="checkbox" />
                  <input v-else v-model.number="parameters[item.id][field.key]" type="number" :min="field.min" :max="field.max" :step="field.type === 'integer' ? 1 : 'any'" />
                </label>
              </div>
            </details>
          </div>
        </div>
      </fieldset>
      <div class="candidate-actions">
        <label v-if="hasDoubleMa"><input v-model="form.useBreakout" type="checkbox" />比较双均线突破因子</label>
        <label v-if="hasDoubleMa && form.useBreakout">突破周期 <input v-model.number="form.breakoutWindow" type="number" min="2" max="99" required /> 根</label>
        <button class="outline-action" :disabled="!ready || running">{{ running ? '正在复测…' : '运行复测' }}</button>
      </div>
      <p v-if="running" role="status">正在读取项目历史并回放所选策略。</p>
      <p v-if="runError" class="negative" role="alert">{{ runError }}</p>
    </form>

    <section v-if="report" class="panel candidate-result candidate-baseline" aria-labelledby="candidate-report-title">
      <div class="real-strategy-heading"><h2 id="candidate-report-title">本次复测</h2>
        <a v-if="report.instId==='BTC-USDT-SWAP'&&report.bar==='4H'" class="outline-action" href="#btc-fusion">查看融合对照</a>
        <button class="outline-action" @click="download">下载报告</button></div>
      <p>{{ report.instId }} · {{ report.bar }} · {{ labels[report.dataSource] || report.dataSource }}。{{ date.format(new Date(report.start)) }} 至 {{ date.format(new Date(report.end)) }}（北京时间，末根开盘时间）。{{ report.bars }} 根中前 {{ report.warmupBars }} 根用于统一预热。</p>
      <p>压力成本为单边 {{ amount.format(report.costBps * 2).replace(/^\+/, '') }} bps。<template v-if="report.includesFunding">资金费以 {{ report.fundingEvents }} 次历史结算费率、所在 K 线开盘价与此前持仓估算。</template><template v-else>本次口径为仅交易成本。</template>净收益采用两种 Maker 回放路径的较低值。</p>
      <p v-if="report.dataWarning" role="status">{{ report.dataWarning }}</p>
      <p v-if="delta !== null">突破因子相对双均线对照组的压力净收益变化 <strong :class="tone(delta)">{{ amount.format(delta) }} USDT</strong>。</p>
      <div class="real-table-wrap" role="region" aria-label="候选策略复测结果" tabindex="0">
        <table class="real-table">
          <thead><tr><th scope="col">策略</th><th scope="col">压力净收益 · USDT</th><th scope="col">资金费 · USDT</th><th scope="col">最大日末回撤</th><th scope="col">完整平仓</th><th scope="col">查看与使用</th></tr></thead>
          <tbody>
            <tr v-for="item in results" :key="item.id">
              <th scope="row">{{ item.name }}</th>
              <td v-if="item.error" colspan="5">{{ item.error }}</td>
              <template v-else>
                <td :class="tone(item.stressNetPnl)">{{ amount.format(item.stressNetPnl) }}</td>
                <td>{{ report.includesFunding ? amount.format(item.fundingPnl) : '—' }}</td>
                <td>{{ item.stressMaxDrawdownPercent.toFixed(4) }}%</td>
                <td>{{ item.closedTradeCount }}</td>
                <td>
                  <details class="real-raw"><summary>分段结果</summary><p v-for="segment in item.segments" :key="segment.start">{{ date.format(new Date(segment.start)) }} 至 {{ date.format(new Date(segment.end)) }} · {{ amount.format(segment.stressNetPnl) }} USDT · 平仓 {{ segment.closedTradeCount }} 笔</p><p v-for="reason in item.assessment.reasons" :key="reason">{{ reason }}</p></details>
                  <div v-if="item.id !== 'breakout-filter'" class="candidate-transfer">
                    <RouterLink v-if="(user?.canTrade || user?.canTradeDemo) && demoLink(item)" :to="demoLink(item)">配置模拟自动交易</RouterLink>
                    <span v-if="item.assessment?.status!=='NO_FAILURE_DETECTED'">复测证据不足或表现脆弱，仅作模拟观察</span>
                  </div>
                </td>
              </template>
            </tr>
          </tbody>
        </table>
      </div>
    </section>

    <StrategyCompetitionPanel
      :base-payload="ready ? payload : null"
      :candidates="competitionCandidates"
      :ready="ready"
    />
  </section>
</template>

<style scoped src="./QuantRealView.css"></style>
<style scoped>
.real-quant{max-width:none}
#candidate-settings,#btc-fusion{scroll-margin-top:84px}
</style>
