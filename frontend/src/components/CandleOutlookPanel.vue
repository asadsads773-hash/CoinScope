<script setup>
import { computed, ref, watch } from 'vue'
import { useCandleOutlook } from '../composables/useCandleOutlook'
import { beijingDateTimeInput, beijingInputToIso, candleOutlookBars, candleOutlookTime } from '../utils/candleOutlook'
import { metricNumber } from '../utils/quantMarketMetrics'
import { instrumentLabel, instrumentMarketType } from '../utils/instruments'
import FourHourTradePlan from './FourHourTradePlan.vue'

const props = defineProps({ instId: { type: String, required: true }, bar: { type: String, default: '1D' }, asOf: { type: String, default: '' } })
const emit = defineEmits(['selection-change'])
const { data, loading, error, refresh: refreshOutlook } = useCandleOutlook(() => ({ instId: props.instId, bar: props.bar, asOf: props.asOf }))
// The entry plans always use four-hour candles, even when the chart uses a different interval.
// Reuse the main snapshot when it already represents four hours.
const fourHour = useCandleOutlook(() => ({ instId: props.instId, bar: '4H', asOf: props.asOf, enabled: props.bar !== '4H' }))
const fourHourSnapshot = computed(() => props.bar === '4H' ? data.value : fourHour.data.value)
const planLoading = computed(() => props.bar === '4H' ? loading.value : fourHour.loading.value)
const planError = computed(() => props.bar === '4H' ? error.value : fourHour.error.value)
const plan = computed(() => inputError.value ? null : fourHourSnapshot.value?.tradePlan)
const draftDate = ref(beijingDateTimeInput(props.asOf || Date.now()))
const inputError = ref('')
const maxDate = ref(beijingDateTimeInput(Date.now()))
const visibleData = computed(() => inputError.value ? null : data.value)
const ready = computed(() => visibleData.value?.status === 'READY')
const barLabel = computed(() => candleOutlookBars.find(item => item.value === props.bar)?.label || props.bar)
const indicator = computed(() => visibleData.value?.indicators || {})
const tone = computed(() => ready.value ? { BULLISH: 'positive', BEARISH: 'negative', NEUTRAL: 'neutral' }[visibleData.value.bias] : 'neutral')
const cutoff = computed(() => props.asOf ? `${candleOutlookTime(props.asOf)} 前已收盘` : '最新已收盘 K 线')
const closeTrend = computed(() => {
  const candles = visibleData.value?.candles || []
  if (candles.length < 2) return null
  const low = Math.min(...candles.map(row => row.close)), high = Math.max(...candles.map(row => row.close))
  return candles.map((row, index) => `${index / (candles.length - 1) * 600},${high === low ? 50 : 88 - (row.close - low) / (high - low) * 76}`).join(' ')
})

watch(() => [props.instId, props.bar, props.asOf], () => {
  draftDate.value = beijingDateTimeInput(props.asOf || Date.now())
  inputError.value = ''
})
function selectBar(event) {
  inputError.value = ''
  emit('selection-change', { bar: event.target.value, asOf: props.asOf })
}
function applyDate() {
  const value = beijingInputToIso(draftDate.value)
  if (!value) { inputError.value = '请选择有效的北京时间。'; return }
  if (Date.parse(value) > Date.now()) { inputError.value = '研判时间不能晚于当前北京时间。'; return }
  inputError.value = ''
  if (value === props.asOf) void refresh()
  else emit('selection-change', { bar: props.bar, asOf: value })
}
function latest() {
  inputError.value = ''
  draftDate.value = beijingDateTimeInput(Date.now())
  if (!props.asOf) void refresh()
  else emit('selection-change', { bar: props.bar, asOf: '' })
}
function refreshPlan() { return props.bar === '4H' ? refreshOutlook() : fourHour.refresh() }
function refresh() { return props.bar === '4H' ? refreshOutlook() : Promise.all([refreshOutlook(), fourHour.refresh()]) }
</script>

<template>
  <section class="panel candle-outlook" aria-label="单品种 K 线研判" :aria-busy="loading">
    <header class="candle-outlook-heading"><div><div class="eyebrow section-eyebrow">{{ instrumentLabel(instId) }} · {{ instrumentMarketType(instId) }}</div><h2>K 线研判</h2><p>选择周期和北京时间，或点击上方已收盘 K 线。</p></div><button type="button" class="text-action" :disabled="loading || Boolean(inputError)" @click="refresh">{{ loading ? '计算中…' : '刷新研判' }}</button></header>
    <form class="candle-outlook-controls" novalidate @submit.prevent="applyDate"><label><span>研判周期</span><select :value="bar" aria-label="研判 K 线周期" @change="selectBar"><option v-for="item in candleOutlookBars" :key="item.value" :value="item.value">{{ item.label }}</option></select></label><label class="candle-outlook-date"><span>研判截止时间 · 北京时间</span><input v-model="draftDate" type="datetime-local" :max="maxDate" aria-label="研判截止时间（北京时间）" :aria-invalid="Boolean(inputError)" @focus="maxDate = beijingDateTimeInput(Date.now())" /></label><button type="submit" class="outline-action">按时间研判</button><button type="button" class="text-action" @click="latest">最新已收盘</button></form>
    <p v-if="inputError" class="candle-outlook-error" role="alert">{{ inputError }}</p>
    <FourHourTradePlan v-if="!inputError" :plan="plan" :inst-id="instId" :loading="planLoading" :error="planError" :historical="Boolean(asOf)" :as-of="fourHourSnapshot?.asOf || asOf" @refresh="refreshPlan" />
    <div class="candle-outlook-scope"><strong>{{ barLabel }} · {{ cutoff }}</strong><span>价格与指标均取该时点前已收盘的 K 线</span></div>
    <p v-if="error && !inputError" class="candle-outlook-error" role="status">{{ error }}<button type="button" class="text-action" :disabled="loading" @click="refresh">重试</button></p>
    <p v-else-if="loading && !inputError" class="candle-outlook-empty" role="status">正在读取选定窗口，计算 MA、RSI、MACD 与布林带…</p>
    <template v-if="visibleData">
      <div class="candle-outlook-result"><div><span>行情倾向</span><strong :class="tone">{{ ready ? visibleData.label : '数据不足' }}</strong></div><div><span>选定收盘价</span><strong>{{ metricNumber(visibleData.price) }} <small>{{ instId.split('-')[1] }}</small></strong><p>{{ candleOutlookTime(visibleData.candleCloseTime) }} 北京时间</p></div></div>
      <p class="candle-outlook-summary">{{ visibleData.summary || visibleData.warning || '该时点前的已收盘 K 线不足，暂不输出方向判断。' }}</p>
      <div v-if="closeTrend" class="candle-outlook-window"><div><span>选定窗口收盘走势</span><small>{{ visibleData.candles.length }} 根 {{ barLabel }}</small></div><svg viewBox="0 0 600 100" preserveAspectRatio="none" role="img" :aria-label="`${visibleData.candles.length} 根已收盘 ${barLabel}的收盘价格走势`"><line x1="0" x2="600" y1="50" y2="50" /><polyline :points="closeTrend" /></svg><div class="candle-outlook-window-times"><span>{{ candleOutlookTime(visibleData.dataStartTime) }}</span><span>{{ candleOutlookTime(visibleData.candleCloseTime) }}</span></div></div>
      <template v-if="ready"><p class="candle-outlook-ma">{{ visibleData.maSummary }}</p><dl class="candle-outlook-indicators"><div><dt>MA50 / MA120</dt><dd>{{ metricNumber(indicator.ma50) }} / {{ metricNumber(indicator.ma120) }}</dd></div><div><dt>RSI14</dt><dd>{{ metricNumber(indicator.rsi14) }}</dd></div><div><dt>MACD · DIF / DEA</dt><dd>{{ metricNumber(indicator.macdDif, 5) }} / {{ metricNumber(indicator.macdDea, 5) }}</dd></div><div><dt>布林带中轨</dt><dd>{{ metricNumber(indicator.bbMiddle) }}</dd></div></dl><details class="candle-outlook-explanation"><summary>指标说明与更多数值</summary><p>MA 使用 50 / 120 根 {{ barLabel }}；RSI 使用 14 根；MACD 参数为 12 / 26 / 9，柱值为 2 × (DIF − DEA)；布林带使用 20 根、2 倍标准差。所有指标只使用截止时间前已收盘的数据。</p><p>MACD 柱值 {{ metricNumber(indicator.macdHistogram, 5) }} · 布林上轨 {{ metricNumber(indicator.bbUpper) }} / 下轨 {{ metricNumber(indicator.bbLower) }}</p></details></template>
      <p v-if="visibleData.warning" class="candle-outlook-warning">{{ visibleData.warning }}</p>
      <footer class="candle-outlook-footer"><span>使用 {{ visibleData.barCount }} 根 {{ barLabel }} · {{ candleOutlookTime(visibleData.dataStartTime) }} — {{ candleOutlookTime(visibleData.candleCloseTime) }}</span><span>依据选定窗口的技术面倾向，不包含当前实时报价</span></footer>
    </template>
  </section>
</template>

<style scoped src="./CandleOutlookPanel.css"></style>
