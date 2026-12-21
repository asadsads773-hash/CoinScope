<script setup>
import { computed, reactive, ref, watch } from 'vue'
import AppIcon from './AppIcon.vue'
import { useQuantRobustness } from '../composables/useQuantRobustness'
import { robustnessAssessmentLabels, robustnessBars, robustnessCostBps, robustnessDate, robustnessPercent } from '../utils/quantRobustness'

const props = defineProps({ template: Object, form: { type: Object, required: true }, parameters: { type: Object, required: true }, instrument: Object, initialSettings: Object })
const open = ref(false)
const customVolume = ref(null)
watch(() => props.form.instId, () => { customVolume.value = null }, { flush: 'sync' })
const unitVolume = computed({
  get: () => customVolume.value ?? props.initialSettings?.unitVolume ?? props.instrument?.minSz ?? '',
  set: value => { customVolume.value = value },
})
const costs = reactive({ bars: props.initialSettings?.bars ?? robustnessBars, capital: props.initialSettings?.capital ?? 100000,
  ratePercent: props.initialSettings?.ratePercent ?? 0.05, slippageBps: props.initialSettings?.slippageBps ?? 2 })
const { data, loading, error, validation, run } = useQuantRobustness(() => ({
  template: props.template,
  form: { instId: props.form.instId, bar: props.form.bar, unitVolume: unitVolume.value },
  parameters: props.parameters,
  instrument: props.instrument,
}), costs)
const rows = computed(() => data.value ? [{ ...data.value.baseline, label: '全区间', key: 'baseline' }, ...data.value.segments.map(item => ({ ...item, label: `时间段 ${item.number}`, key: item.number }))] : [])
const hasCostDiagnostics = computed(() => rows.value.length > 0 && rows.value.every(row => row.costDiagnostics))
const assessmentLabel = computed(() => robustnessAssessmentLabels[data.value?.assessment?.status] || '验证当前参数')
const tone = value => value > 0 ? 'positive' : value < 0 ? 'negative' : ''
const number = value => typeof value === 'number' && Number.isFinite(value) ? value.toLocaleString('en-US', { maximumFractionDigits: 4 }) : '—'
const drawdown = value => robustnessPercent(Math.abs(value))
</script>

<template>
  <section class="panel quant-robustness" aria-label="策略稳健性验证" :aria-busy="loading">
    <button class="robustness-toggle" type="button" :aria-expanded="open" aria-controls="quant-robustness-body" @click="open = !open">
      <span class="robustness-heading"><AppIcon name="chart" /><span><strong>普通时间分段测试</strong><small>固定参数诊断 · 非独立样本外</small></span></span>
      <span class="robustness-toggle-end"><span v-if="data" :class="['robustness-status', `assessment-${data.assessment.status.toLowerCase()}`]">{{ assessmentLabel }}</span><AppIcon :name="open ? 'arrowUp' : 'arrowDown'" /></span>
    </button>
    <div v-if="open" id="quant-robustness-body" class="robustness-body">
      <p class="robustness-method">使用最近已收盘 K 线，以当前固定参数检查全区间和连续三个时间段。各段独立从空仓开始，只用此前 K 线预热；这里不是先锁定后查看的独立样本外验证。</p>
      <p class="robustness-selection"><strong>{{ template?.name || '等待策略模板' }}</strong><span>{{ form.instId }} · {{ form.bar }}</span></p>
      <div class="robustness-cost-inputs">
        <label><span>验证每单位数量 <small>张</small></span><input v-model="unitVolume" aria-label="验证每单位合约张数" type="number" :min="instrument?.minSz" max="100" :step="instrument?.lotSz || 'any'" /></label>
        <label><span>验证 K 线数量 <small>根</small></span><input v-model="costs.bars" aria-label="验证 K 线数量" type="number" min="300" :max="robustnessBars" step="1" /></label>
        <label><span>验证资金 <small>USDT</small></span><input v-model="costs.capital" aria-label="验证资金" type="number" min="10000" max="100000000" step="any" /></label>
        <label><span>单边手续费 <small>%</small></span><input v-model="costs.ratePercent" aria-label="验证单边手续费百分比" type="number" min="0.0001" max="1" step="0.0001" /></label>
        <label><span>单边滑点 <small>bps</small></span><input v-model="costs.slippageBps" aria-label="验证单边滑点bps" type="number" min="0.01" max="100" step="0.01" /></label>
      </div>
      <div class="robustness-run"><p>1 bps = 0.01%。验证使用公开行情，无需连接账户。</p><button class="outline-action" type="button" :disabled="loading || Boolean(validation)" @click="run"><AppIcon :name="loading ? 'clock' : 'chart'" />{{ loading ? '正在验证…' : '验证当前参数' }}</button></div>
      <p v-if="validation" class="robustness-validation" role="status">{{ validation }}</p>
      <p v-if="error" class="robustness-error" role="alert">{{ error }}</p>
      <p v-if="loading" class="robustness-progress" role="status">正在读取历史行情并逐段复算，完成后显示成本与回撤。</p>
      <template v-if="data">
        <div :class="['robustness-assessment', `assessment-${data.assessment.status.toLowerCase()}`]" role="status"><strong>{{ assessmentLabel }}</strong><ul v-if="data.assessment.reasons.length"><li v-for="reason in data.assessment.reasons" :key="reason">{{ reason }}</li></ul></div>
        <div class="robustness-table-scroll" tabindex="0" role="region" aria-label="各时间段验证结果，可横向滚动">
          <table class="robustness-table"><caption class="robustness-sr-only">当前固定参数的历史收益、交易成本与最大回撤</caption><thead><tr><th scope="col">验证区间</th><th scope="col">净收益</th><th scope="col">双倍成本收益</th><th scope="col" v-if="hasCostDiagnostics">盈亏平衡成本<br /><small>单边手续费 + 滑点</small></th><th scope="col">日末最大回撤<br /><small>基础 / 双倍成本</small></th><th scope="col">成交 / 完整平仓</th></tr></thead><tbody><tr v-for="row in rows" :key="row.key"><th scope="row"><strong>{{ row.label }}</strong><span>{{ robustnessDate(row.start) }}<br />{{ robustnessDate(row.end) }}</span><small>{{ number(row.tradingDays) }} 个交易日</small></th><td :class="tone(row.netReturnPercent)">{{ robustnessPercent(row.netReturnPercent, true) }}</td><td :class="tone(row.stressReturnPercent)">{{ robustnessPercent(row.stressReturnPercent, true) }}</td><td v-if="hasCostDiagnostics">{{ robustnessCostBps(row.costDiagnostics.breakEvenCostBps) }}</td><td>{{ drawdown(row.maxDrawdownPercent) }}<small>{{ drawdown(row.stressMaxDrawdownPercent) }}</small></td><td>{{ row.fillCount }} / {{ row.closedTradeCount }}</td></tr></tbody></table>
        </div>
        <dl class="robustness-cost-summary"><div><dt>全区间成本 · USDT</dt><dd>{{ number(data.baseline.totalCost) }}<small>双倍成本 {{ number(data.baseline.stressTotalCost) }}</small></dd></div><div><dt>期末策略持仓 · 单位</dt><dd>{{ number(data.baseline.terminalPositionUnits) }}<small>已预留退出成本 {{ number(data.baseline.terminalExitCost) }} USDT</small></dd></div></dl>
        <dl v-if="hasCostDiagnostics" class="robustness-cost-summary"><div><dt>全区间成本前收益</dt><dd :class="tone(data.baseline.costDiagnostics.grossReturnPercent)">{{ robustnessPercent(data.baseline.costDiagnostics.grossReturnPercent, true) }}<small>{{ number(data.baseline.costDiagnostics.grossPnl) }} USDT</small></dd></div><div><dt>实际成交额 · USDT</dt><dd>{{ number(data.baseline.costDiagnostics.tradedNotional) }}<small>另计末仓退出名义金额 {{ number(data.baseline.costDiagnostics.terminalExitNotional) }} USDT</small></dd></div></dl>
        <p v-if="hasCostDiagnostics" class="robustness-metadata">当前单边综合成本假设 {{ robustnessCostBps(data.baseline.costDiagnostics.assumedCostBps) }}。盈亏平衡成本按相同成交路径计算，包含末仓退出金额；≤ 0 表示零成本也未盈利。它不是实际费率或执行成本预测。</p>
        <p class="robustness-metadata">{{ data.dataSource || '历史行情' }} · {{ data.bars.toLocaleString('en-US') }} 根 · 每张面值 {{ number(data.settings.contractSize) }} {{ data.instrument?.ctValCcy || instrument?.ctValCcy || '标的' }} · 每单位 {{ number(data.settings.unitVolume) }} 张</p>
        <p v-if="data.dataWarning" class="robustness-data-warning" role="status">{{ data.dataWarning }}</p>
        <ul v-if="data.warnings.length" class="robustness-warnings"><li v-for="warning in data.warnings" :key="warning">{{ warning }}</li></ul>
      </template>
      <p class="robustness-boundary">普通三段测试不能替代独立样本外验证。需要先锁定训练、滚动验证、间隔和未查看的最终保留期时，请前往“量化研究 → 样本外验证”。反复查看同一保留窗口不会生成新的独立样本；结果未计历史资金费率和强平，不能证明未来盈利。</p>
    </div>
  </section>
</template>

<style scoped src="./QuantRobustnessPanel.css"></style>
