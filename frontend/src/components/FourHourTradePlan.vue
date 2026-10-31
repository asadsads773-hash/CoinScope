<script setup>
import { computed } from 'vue'
import { candleOutlookTime } from '../utils/candleOutlook'
import { metricNumber } from '../utils/quantMarketMetrics'
import { instrumentLabel, instrumentMarketType } from '../utils/instruments'

const props = defineProps({
  plan: { type: Object, default: null },
  instId: { type: String, required: true },
  loading: { type: Boolean, default: false },
  error: { type: String, default: '' },
  historical: { type: Boolean, default: false },
  asOf: { type: String, default: '' },
})
const emit = defineEmits(['refresh'])
const ready = computed(() => props.plan?.status === 'READY' && props.plan?.timeframe === '4H')
const isSwap = computed(() => instrumentMarketType(props.instId) === '永续合约')
const quoteCurrency = computed(() => props.instId.split('-')[1] || '')
const expired = computed(() => {
  const cutoff = Date.parse(props.asOf), end = Date.parse(props.plan?.validUntil)
  return Number.isFinite(cutoff) && Number.isFinite(end) ? cutoff >= end : null
})
const dataStatus = computed(() => {
  if (expired.value) return props.historical ? '截至所选时点已过期' : '计划已过期'
  if (expired.value === null) return '有效时间待核对'
  return props.historical ? '历史条件回看' : '最新已收盘 K 线计划'
})
const preferredDirection = computed(() => {
  if (props.plan?.preferredDirection === 'LONG') return '偏多观察'
  if (props.plan?.preferredDirection === 'SHORT') return isSwap.value ? '偏空观察' : '阻力 / 减仓观察'
  return '等待 4H 条件'
})
const columns = computed(() => [
  { direction: 'LONG', title: '做多观察', description: '支撑回踩 · 阻力突破', setups: (props.plan?.setups || []).filter(item => item.direction === 'LONG') },
  { direction: 'SHORT', title: isSwap.value ? '做空观察' : '阻力 / 减仓观察', description: isSwap.value ? '阻力回落 · 支撑跌破' : '现货不能直接做空', setups: (props.plan?.setups || []).filter(item => item.direction === 'SHORT') },
])

function price(value) {
  if (typeof value !== 'number' || !Number.isFinite(value) || value <= 0) return '—'
  if (value < 0.00000001) return value.toExponential(5)
  const digits = value >= 100 ? 2 : value >= 1 ? 4 : 8
  return metricNumber(value, digits).replace(/(\.\d*?)0+$/, '$1').replace(/\.$/, '')
}
function setupLabel(setup) {
  if (setup.direction === 'LONG') return setup.type === 'BREAKOUT' ? '阻力突破做多' : '支撑回踩做多'
  if (!isSwap.value) return setup.type === 'BREAKOUT' ? '支撑跌破观察' : '阻力回落观察'
  return setup.type === 'BREAKOUT' ? '支撑跌破做空' : '阻力回落做空'
}
function setupStatus(setup) {
  const label = { WAITING: '等待条件', CONFIRMED: '该根已确认', BLOCKED: '该根条件不符' }[setup.status] || '状态待核对'
  return expired.value ? `已过期 · ${label}` : label
}
function rewardRisk(value) {
  return typeof value === 'number' && Number.isFinite(value) && value > 0 ? `1 : ${metricNumber(value).replace(/\.00$/, '')}` : '—'
}
</script>

<template>
  <section class="four-hour-trade-plan" aria-label="4 小时做多与做空价位计划" :aria-busy="loading">
    <header class="four-hour-plan-heading">
      <div>
        <div class="eyebrow section-eyebrow">{{ instrumentLabel(instId) }} · 固定 4H</div>
        <h3>4 小时多空点位</h3>
        <p>{{ historical ? '历史条件回看' : '最新已收盘 4 小时 K 线' }} · 北京时间</p>
      </div>
      <button type="button" class="text-action" :disabled="loading" @click="emit('refresh')">{{ loading ? '计算中…' : '刷新点位' }}</button>
    </header>

    <p v-if="loading" class="four-hour-plan-message" role="status">正在读取已收盘的 4 小时 K 线，计算支撑、阻力和条件价位…</p>
    <p v-else-if="error" class="four-hour-plan-message four-hour-plan-error" role="status">{{ error }} 请点击“刷新点位”重试。</p>
    <p v-else-if="!ready" class="four-hour-plan-message" role="status">{{ plan?.reason || '暂时没有足够的 4 小时已收盘数据，无法生成点位。点击“刷新点位”重新读取。' }}</p>

    <template v-else>
      <div class="four-hour-plan-scope">
        <strong :class="{ 'four-hour-plan-expired': expired }">{{ dataStatus }}</strong>
        <span>优先观察：{{ preferredDirection }}</span>
      </div>
      <dl class="four-hour-plan-reference">
        <div><dt>4H 收盘参考价 · {{ quoteCurrency }}</dt><dd>{{ price(plan.referencePrice) }}</dd></div>
        <div><dt>支撑 / 阻力</dt><dd><span class="positive">{{ price(plan.support) }}</span><span class="four-hour-plan-divider">/</span><span class="negative">{{ price(plan.resistance) }}</span></dd></div>
        <div><dt>该根收盘时间 · 北京时间</dt><dd class="four-hour-plan-time">{{ candleOutlookTime(plan.candleCloseTime) }}</dd></div>
        <div><dt>计划有效至 · 北京时间</dt><dd class="four-hour-plan-time">{{ candleOutlookTime(plan.validUntil) }}</dd></div>
      </dl>
      <p v-if="expired" class="four-hour-plan-expiry-note" role="status">该计划已超过有效期，以下仅供回看。请刷新并以新的 4 小时收盘数据重新评估。</p>
      <p v-else-if="historical" class="four-hour-plan-history-note">以下状态仅表示截至所选时间的条件，不代表当前行情信号。</p>

      <div class="four-hour-plan-columns">
        <section v-for="column in columns" :key="column.direction" class="four-hour-plan-side" :class="column.direction === 'LONG' ? 'four-hour-plan-long' : 'four-hour-plan-short'" :aria-label="column.title">
          <header class="four-hour-plan-side-heading"><h4>{{ column.title }}</h4><span>{{ column.description }}</span></header>
          <article v-for="setup in column.setups" :key="setup.id" class="four-hour-plan-setup" :class="{ 'four-hour-plan-blocked': setup.status === 'BLOCKED' || expired }">
            <header class="four-hour-plan-setup-heading"><h5>{{ setupLabel(setup) }}</h5><span class="four-hour-plan-setup-status" :class="{ 'four-hour-plan-confirmed': setup.status === 'CONFIRMED' && !expired }">{{ setupStatus(setup) }}</span></header>
            <div class="four-hour-plan-entry"><span>{{ column.direction === 'SHORT' && !isSwap ? '条件价位区间' : '计划进场区间' }} · {{ quoteCurrency }}</span><strong>{{ price(setup.entryLow) }} <span>—</span> {{ price(setup.entryHigh) }}</strong></div>
            <dl class="four-hour-plan-levels">
              <div><dt>止损 / 失效价</dt><dd>{{ price(setup.stopLoss) }}</dd></div>
              <div><dt>目标 1 <small>1R</small></dt><dd>{{ price(setup.target1) }}</dd></div>
              <div><dt>目标 2 <small>2R</small></dt><dd>{{ price(setup.target2) }}</dd></div>
            </dl>
            <div class="four-hour-plan-conditions"><p><strong>触发条件</strong><span>{{ setup.trigger || '条件数据不足，暂不评估。' }}</span></p><p><strong>失效条件</strong><span>{{ setup.invalidation || '失效条件暂不可用。' }}</span></p></div>
            <p class="four-hour-plan-ratio">目标 2 盈亏比 <span>{{ rewardRisk(setup.rewardRisk) }}</span></p>
          </article>
          <p v-if="!column.setups.length" class="four-hour-plan-message">该方向暂没有完整的条件价位。</p>
        </section>
      </div>
      <details v-if="plan.reason" class="four-hour-plan-reason"><summary>点位计算规则</summary><p>{{ plan.reason }}</p></details>
      <footer class="four-hour-plan-footer"><span>目标为规则计划价位，不是模型必达预测。1R 为按进场区间最不利一端计算的止损距离。</span><span>4H 收盘后更新 · ATR14 {{ price(plan.atr14) }} · 不自动下单</span></footer>
    </template>
  </section>
</template>

<style scoped src="./FourHourTradePlan.css"></style>
