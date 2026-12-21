<script setup>
import { computed } from 'vue'
import { getCurrentUser } from '../utils/authSession.js'
import { useStrategyResearch } from '../composables/useStrategyResearch'
import { metricNumber, metricTime } from '../utils/quantMarketMetrics'
import { researchCheckLabels, researchCheckNames, researchInputRows, researchPercent, researchRegimeLabels, researchSignalLabels, researchSignalValue, researchStrategyNames } from '../utils/strategyResearch'

const props = defineProps({ instId: { type: String, required: true }, bar: { type: String, required: true } })
const { data, loading, error, refresh } = useStrategyResearch(
  () => ({ instId: props.instId, bar: props.bar }), { previewScope: getCurrentUser() })
const candidate = computed(() => researchStrategyNames[data.value?.regime?.selectedStrategy] || data.value?.regime?.selectedStrategy || '等待状态明确')
const tone = value => value === 'long' ? 'positive' : value === 'short' ? 'negative' : ''
</script>

<template>
  <section class="panel strategy-research" aria-label="策略研究与数据检查" :aria-busy="loading">
    <header class="research-heading"><div><span class="research-eyebrow">P0 / P1 信号 · P2 研究</span><h2>市场状态与策略研究</h2><p>{{ instId }} · {{ bar }} · 已收盘 K 线</p></div><button type="button" class="text-action" :disabled="loading" @click="refresh">{{ loading ? '读取中…' : '刷新研究' }}</button></header>
    <p v-if="error" class="research-error" role="status">{{ error }}<button type="button" class="text-action" :disabled="loading" @click="refresh">重试</button></p>
    <p v-else-if="!data" class="research-empty" role="status">正在读取行情、市场状态与研究信号…</p>
    <p v-if="loading && data" class="research-empty" role="status">正在更新，当前显示上次读取的结果。</p>
    <template v-if="data">
      <div class="research-regime" aria-label="ADX 市场状态选择机制">
        <div><span>趋势强度 ADX</span><strong>{{ metricNumber(data.regime.adx, 2) }}</strong><small>+DI {{ metricNumber(data.regime.plusDi) }} · −DI {{ metricNumber(data.regime.minusDi) }}</small></div>
        <span class="research-arrow" aria-hidden="true">→</span>
        <div><span>当前市场状态</span><strong class="research-state">{{ researchRegimeLabels[data.regime.state] }}</strong><small>趋势时参考动量 · 震荡时参考回归</small></div>
        <span class="research-arrow" aria-hidden="true">→</span>
        <div><span>状态对应的候选策略</span><strong class="research-candidate">{{ candidate }}</strong><small>仅供观察和研究</small></div>
      </div>
      <div class="research-signals">
        <div class="research-section-heading"><h3>P0 / P1 候选信号</h3><span>研究默认参数</span></div>
        <div class="research-signal-list"><article v-for="row in data.signals" :key="row.id" class="research-signal"><div class="research-signal-top"><span class="research-priority">{{ row.priority }}</span><h4>{{ row.name }}</h4><span :class="['research-direction', tone(row.signal)]">{{ researchSignalLabels[row.signal] }}</span></div><p>{{ row.detail }}</p><span class="research-signal-value">{{ researchSignalValue(row) }}</span></article></div>
      </div>
      <section class="research-risk" aria-label="相对仓位波动率控制">
        <div class="research-section-heading"><h3>波动率目标与仓位缩放</h3><span>相对策略单位</span></div>
        <dl><div><dt>当前年化波动率</dt><dd>{{ researchPercent(data.risk.annualizedVolatility) }}</dd></div><div><dt>目标年化波动率</dt><dd>{{ researchPercent(data.risk.targetVolatility) }}</dd></div><div><dt>仓位缩放系数</dt><dd>{{ metricNumber(data.risk.positionFactor, 3) }}<small>×</small></dd></div></dl>
        <p>{{ data.risk.detail }}</p><p class="research-muted">诊断使用默认参数，缩放作用于策略单位；实际执行时受合约数量步长与最小委托限制。</p>
      </section>
      <section class="research-p2" aria-label="P2 仅研究信号">
        <div class="research-section-heading"><div><h3>P2 订单流 · 资金费率 · 统计配对</h3><p>研究信号与数据检查，不自动下单</p></div><span class="research-only">仅研究</span></div>
        <article v-for="row in data.research" :key="row.id" class="research-p2-row"><div class="research-signal-top"><h4>{{ row.name }}</h4><span :class="['research-direction', tone(row.signal)]">{{ researchSignalLabels[row.signal] }}</span></div><p>{{ row.detail }}</p><dl v-if="researchInputRows(row.inputs).length" class="research-inputs"><div v-for="input in researchInputRows(row.inputs)" :key="input.key"><dt>{{ input.label }}</dt><dd>{{ input.value }}</dd></div></dl><span class="research-signal-value">{{ researchSignalValue(row) }}<template v-if="row.signal !== 'unsupported'"> · {{ row.dataReady ? '数据可用' : '等待数据补齐' }}</template></span></article>
      </section>
      <section class="research-checks" aria-label="研究数据充分性检查"><div class="research-section-heading"><h3>数据检查</h3><span>每 30 秒读取</span></div><ul><li v-for="check in data.dataChecks" :key="check.key"><span :class="['research-check-status', check.status]"><i></i>{{ researchCheckLabels[check.status] }}</span><div><strong>{{ researchCheckNames[check.key] || check.key }}</strong><p>{{ check.detail }}</p></div></li></ul></section>
      <footer class="research-footer"><span>默认参数研究 · 每 30 秒读取</span><span>信号 K 线 {{ metricTime(data.updatedAt) }} 北京时间</span></footer>
    </template>
  </section>
</template>

<style scoped src="./StrategyResearchPanel.css"></style>
