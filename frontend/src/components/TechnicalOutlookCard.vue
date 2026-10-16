<script setup>
import { computed } from 'vue'
import { RouterLink } from 'vue-router'
import AppIcon from './AppIcon.vue'
import { instrumentLabel, instrumentMarketType } from '../utils/instruments'

const props = defineProps({
  instId: { type: String, required: true },
  state: { type: Object, default: () => ({}) },
})
defineEmits(['retry'])
const data = computed(() => props.state?.data)
const ready = computed(() => data.value?.status === 'READY')
const tone = computed(() => ready.value && !props.state?.error
  ? ({ BULLISH: 'bullish', BEARISH: 'bearish', NEUTRAL: 'neutral' }[data.value.bias] || 'neutral') : 'pending')
const indicator = computed(() => data.value?.indicators || {})
const biasLabel = computed(() => {
  if (props.state?.error && !data.value) return '暂未取得分析'
  if (!data.value) return '正在计算'
  if (!ready.value) return data.value.status === 'INSUFFICIENT_DATA' ? '数据暂缺' : '暂未取得分析'
  return data.value.label || '中性震荡'
})

function value(number, digits = 2) {
  if (number === null || number === undefined || number === '' || !Number.isFinite(Number(number))) return '—'
  const numeric = Number(number)
  const magnitude = Math.abs(numeric)
  const precision = magnitude > 0 && magnitude < 1
    ? Math.min(16, Math.max(digits, Math.ceil(-Math.log10(magnitude)) + 4)) : digits
  return new Intl.NumberFormat('en-US', { maximumFractionDigits: precision, minimumFractionDigits: 2 }).format(numeric)
}

function timestamp(input) {
  if (!input) return '—'
  const date = new Date(input)
  if (Number.isNaN(date.getTime())) return '—'
  return new Intl.DateTimeFormat('zh-CN', {
    timeZone: 'Asia/Shanghai', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false,
  }).format(date)
}
</script>

<template>
  <article class="technical-card" :class="tone" :aria-busy="state?.loading" :aria-label="`${instrumentLabel(instId)} 日线技术面`">
    <div class="technical-card-head">
      <div class="technical-instrument">
        <RouterLink :to="`/markets/${instId}`">{{ instrumentLabel(instId) }}<AppIcon name="arrowRight" /></RouterLink>
        <span>{{ instrumentMarketType(instId) }}</span>
      </div>
      <span class="technical-timeframe">1D</span>
    </div>
    <div class="technical-judgment">
      <span class="technical-caption">技术面</span>
      <strong>{{ biasLabel }}</strong>
      <span v-if="state?.loading && data" class="technical-refreshing">更新中</span>
      <span v-else-if="state?.error && data" class="technical-refreshing">上次结果</span>
      <span v-if="data?.price !== null && data?.price !== undefined" class="technical-price">{{ value(data.price) }} USDT</span>
    </div>
    <template v-if="ready">
      <p class="technical-summary">{{ data.summary }}</p>
      <div class="technical-ma-heading"><strong>MA</strong><span>1D</span></div>
      <p class="technical-ma-summary">{{ data.maSummary }}</p>
      <dl class="technical-indicators">
        <div><dt>MA50 / MA120</dt><dd>{{ value(indicator.ma50) }} <span>/</span> {{ value(indicator.ma120) }}</dd></div>
        <div><dt>RSI14</dt><dd>{{ value(indicator.rsi14) }}</dd></div>
        <div><dt>MACD · DIF / DEA</dt><dd>{{ value(indicator.macdDif, 5) }} <span>/</span> {{ value(indicator.macdDea, 5) }}</dd></div>
        <div><dt>布林带中轨</dt><dd>{{ value(indicator.bbMiddle) }}</dd></div>
      </dl>
      <details class="technical-details">
        <summary>指标说明与更多数值</summary>
        <p>MA 为 50 / 120 日简单移动均线；RSI 为 14 日强弱指标；MACD 使用 12 / 26 / 9，柱值 = 2 × (DIF − DEA)；布林带使用 20 日、2 倍标准差。</p>
        <div><span>MACD 柱值</span><strong>{{ value(indicator.macdHistogram, 5) }}</strong></div>
        <div><span>布林带上轨 / 下轨</span><strong>{{ value(indicator.bbUpper) }} / {{ value(indicator.bbLower) }}</strong></div>
      </details>
    </template>
    <p v-else-if="data" class="technical-unavailable">{{ data.summary || data.warning || '可用的已收盘日线不足，暂不输出方向判断。' }}<span v-if="data.barCount !== null && data.barCount !== undefined">已取得 {{ data.barCount }} 根日线。</span></p>
    <p v-else-if="!state?.error" class="technical-unavailable">正在读取日线并自动计算 MA、RSI、MACD 与布林带…</p>
    <p v-if="state?.error" class="technical-error" role="status">{{ state.error }}<button type="button" :disabled="state?.loading" @click="$emit('retry')">重试</button></p>
    <p v-if="data?.warning && ready" class="technical-warning">{{ data.warning }}</p>
    <div v-if="data" class="technical-timestamps">
      <span v-if="data.priceTime">价格 {{ timestamp(data.priceTime) }}</span>
      <span v-if="data.candleCloseTime">日线截止 {{ timestamp(data.candleCloseTime) }}</span>
      <span>北京时间</span>
    </div>
  </article>
</template>

<style scoped>
.technical-card { min-width: 0; padding: 20px; border: 1px solid var(--line); border-radius: 8px; background: var(--surface); }
.technical-card-head { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-bottom: 17px; }
.technical-instrument { display: flex; align-items: center; flex-wrap: wrap; gap: 9px; }
.technical-instrument a { display: inline-flex; align-items: center; gap: 7px; color: var(--ink); text-decoration: none; font-size: 17px; font-weight: 650; }
.technical-instrument svg { width: 14px; height: 14px; color: var(--muted); }
.technical-instrument > span { color: var(--muted); font-size: 11px; }
.technical-timeframe { padding: 4px 7px; background: var(--paper); border: 1px solid var(--line); border-radius: 4px; color: var(--muted); font: 11px var(--mono); }
.technical-judgment { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.technical-caption { color: var(--muted); font-size: 12px; }
.technical-judgment > strong { padding: 4px 8px; border-radius: 4px; background: var(--paper); color: var(--ink); font-size: 13px; line-height: 1.3; }
.bullish .technical-judgment > strong { color: var(--green); background: var(--green-soft); }
.bearish .technical-judgment > strong { color: var(--red); background: var(--red-soft); }
.technical-refreshing { color: var(--muted); font-size: 10px; }
.technical-price { margin-left: auto; color: var(--ink); font: 12px var(--mono); }
.technical-summary { margin: 13px 0 18px; color: var(--ink); font-size: 13px; line-height: 1.85; }
.technical-ma-heading { display: flex; gap: 8px; align-items: center; padding-top: 14px; border-top: 1px solid var(--line); }
.technical-ma-heading strong { font-size: 12px; font-weight: 600; }
.technical-ma-heading span { color: var(--muted); font: 10px var(--mono); }
.technical-ma-summary { margin: 8px 0 16px; color: var(--muted); font-size: 12px; line-height: 1.85; }
.technical-indicators { display: grid; grid-template-columns: minmax(0, 1.4fr) minmax(0, 1fr); gap: 13px 15px; margin: 0; padding: 13px 0; border-top: 1px solid var(--line); border-bottom: 1px solid var(--line); }
.technical-indicators > div { min-width: 0; }
.technical-indicators dt { margin-bottom: 5px; color: var(--muted); font-size: 10px; }
.technical-indicators dd { margin: 0; color: var(--ink); font: 11px var(--mono); line-height: 1.65; overflow-wrap: anywhere; }
.technical-indicators dd span { color: var(--faint); }
.technical-details { margin-top: 12px; color: var(--muted); font-size: 11px; line-height: 1.7; }
.technical-details summary { width: fit-content; cursor: pointer; }
.technical-details p { margin: 9px 0; }
.technical-details > div { display: flex; justify-content: space-between; gap: 12px; margin-top: 5px; }
.technical-details strong { color: var(--ink); text-align: right; font: 11px var(--mono); overflow-wrap: anywhere; }
.technical-unavailable { margin: 14px 0 0; color: var(--muted); font-size: 12px; line-height: 1.85; }
.technical-unavailable > span { display: block; margin-top: 5px; }
.technical-error { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin: 14px 0 0; color: var(--red); font-size: 12px; line-height: 1.7; }
.technical-error button { flex: 0 0 auto; padding: 4px 8px; background: transparent; color: var(--red); border: 1px solid var(--line); border-radius: 4px; font-size: 11px; cursor: pointer; }
.technical-error button:disabled { opacity: .55; cursor: wait; }
.technical-warning { margin: 12px 0 0; color: var(--muted); font-size: 11px; line-height: 1.7; }
.technical-timestamps { display: flex; flex-wrap: wrap; gap: 5px 12px; padding-top: 13px; color: var(--faint); font-size: 10px; }
.technical-timestamps > span:last-child { margin-left: auto; }
@media(max-width:600px) { .technical-card { padding: 17px; }.technical-price { width: 100%; margin: 3px 0 0; }.technical-summary { font-size: 12px; }.technical-indicators { grid-template-columns: minmax(0, 1.4fr) minmax(0, 1fr); gap: 12px; }.technical-indicators dd { font-size: 10px; }.technical-timestamps > span:last-child { margin-left: 0; }.technical-details > div { flex-direction: column; gap: 2px; }.technical-details strong { text-align: left; } }
</style>
