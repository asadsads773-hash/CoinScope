<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { authSession } from '../utils/authSession'
import { equityChartSeries } from '../utils/equityHistory'
import {
  createEquityHistoryPanelController,
} from '../utils/equityHistoryPanel'
import type { EquityHistoryPanelController } from '../utils/equityHistoryPanel'
import {
  QuantTransportError,
  createQuantRequestClient,
  createQuantScope,
} from '../utils/quantRequest'
import type {
  EquityHistoryReport,
  TradingEnvironment,
} from '../types/equityHistory'
import type { AuthSnapshot } from '../types/transport'
import QuantEquityChart from './QuantEquityChart.vue'

interface Props {
  real?: boolean
  connected?: boolean
  reloadToken?: number
}

const props = withDefaults(defineProps<Props>(), {
  real: false,
  connected: false,
  reloadToken: 0,
})
const report = ref<EquityHistoryReport | null>(null)
const error = ref<string>('')
const loading = ref<boolean>(false)
const currentSession = (): AuthSnapshot => authSession.value as unknown as AuthSnapshot
const controller: EquityHistoryPanelController = createEquityHistoryPanelController({
  async read(environment, path, options) {
    const scope = createQuantScope(environment, currentSession().user)
    if (!scope) throw new QuantTransportError('STALE_SCOPE', '当前会话无权读取该账户环境。')
    const client = createQuantRequestClient({
      scope,
      getSession: currentSession,
    })
    return client.readUnknown(path, options)
  },
  onStateChange(state) {
    report.value = state.report
    error.value = state.error
    loading.value = state.loading
  },
})

const enabled = computed<boolean>(() => report.value?.enabled === true)
const chartPoints = computed(() => (
  report.value ? equityChartSeries(report.value.points) : []
))
const latest = computed(() => {
  const points = report.value?.points ?? []
  for (let index = points.length - 1; index >= 0; index -= 1) {
    const point = points[index]
    if (point?.recorded) return point
  }
  return null
})
const finite = (value: unknown): value is number => (
  typeof value === 'number' && Number.isFinite(value)
)
const number = (value: unknown, digits = 8): string => {
  if (!finite(value)) return '不可用'
  const normalized = Object.is(value, -0) ? 0 : value
  return normalized.toLocaleString('en-US', { maximumFractionDigits: digits })
}
const signed = (value: unknown, digits = 8): string => {
  if (!finite(value)) return '不可用'
  return `${value > 0 ? '+' : ''}${number(value, digits)}`
}
const stamp = (value: string | number | null | undefined): string => {
  const parsed = typeof value === 'number'
    ? value
    : typeof value === 'string' ? Date.parse(value) : Number.NaN
  return Number.isFinite(parsed)
    ? new Date(parsed).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false })
    : '未知'
}
const reasonLabels: Record<string, string> = {
  NO_SAMPLE: '该时间桶没有采样记录',
  NO_SNAPSHOT: '该时间桶没有采样记录',
  NO_IN_WINDOW_SAMPLE: '该时间桶的采样不在查询区间内，窗内保持缺口',
  ACCOUNT_DISCONNECTED: '采样时账户未连接',
  ACCOUNT_READ_FAILED: '采样时账户读取失败',
  ACCOUNT_ID_UNAVAILABLE: '缺少稳定账户标识',
  VALUATION_INCOMPLETE: '账户权益估值不完整',
  MARGIN_UNAVAILABLE: '保证金占用不可核验',
  FLOW_INCOMPLETE: '资金流未完整读取',
  FLOW_SCAN_INCOMPLETE: '资金流分页未读完',
  FLOW_READ_FAILED: '资金流读取失败',
  FLOW_WINDOW_TOO_LONG: '资金流窗口超出可核验范围',
  FLOW_CLASSIFICATION_FAILED: '资金流类型无法归类',
  FLOW_AMOUNT_INVALID: '资金流金额无效',
  FLOW_RESPONSE_INVALID: '资金流响应格式无效',
  FLOW_CONFLICT: '同一资金流编号内容冲突',
  FLOW_CURSOR_INVALID: '资金流游标无效',
  INVALID_FLOW_WINDOW: '资金流时间窗无效',
  OK: '正常',
}
const reasonName = (value: string | null | undefined): string => {
  if (!value) return '服务未提供具体原因'
  return reasonLabels[value] || value
}
const identityLabel = (): string => (
  report.value?.identityStatus === 'PENDING_VERIFICATION' ? '身份待核实' : '身份已核验'
)

async function load(): Promise<void> {
  const environment: TradingEnvironment = props.real ? 'REAL' : 'DEMO'
  await controller.load({ environment, connected: props.connected })
}

watch([
  () => props.connected,
  () => props.real,
  () => currentSession().user?.accountId,
], () => {
  report.value = null
  error.value = ''
  void load()
}, { immediate: true })
watch(() => props.reloadToken, value => {
  if (value > 0) void load()
})
onBeforeUnmount(() => controller.dispose())
</script>

<template>
  <section v-if="enabled" class="panel quant-equity-history" aria-label="权益曲线">
    <div class="income-heading">
      <div>
        <h2>权益曲线 <small>后台定时采样 · 实际权益与剔除划转后的变化</small></h2>
      </div>
      <button class="text-action" :disabled="loading || !connected" @click="load">
        {{ loading ? '读取中…' : '刷新曲线' }}
      </button>
    </div>
    <p>
      权益曲线由 Java 后台定时只读采样，浏览器关闭后仍继续记录；采样间隔
      {{ report?.bucketSeconds }} 秒，每个时间桶只保留一条记录。
    </p>
    <p>
      账户身份：{{ identityLabel() }}；查询边界含首尾，只有实际 sampledAt 落在查询区间内的采样
      才计入图表与覆盖计数；时间桶仅用于存储与查询对齐。
    </p>
    <p>
 权益曲线与上方「近 7 天已实现净收益」口径不同：已实现净收益只含账单结算的成交盈亏、手续费与资金费；
      权益曲线反映账户实际权益，含未实现浮动盈亏。两者不可直接相减。
    </p>
    <p v-if="error" class="negative" role="alert">{{ error }}</p>
    <p v-else>{{ report?.message }}</p>
    <p v-if="latest?.comparisonAnchorOutsideWindow" class="negative" role="status">
      最新点使用查询窗外锚点 {{ stamp(report?.comparisonAnchor?.sampledAt ?? null) }} 作对比；
      该锚点不计入本次窗内采样数。
    </p>
    <div class="income-values">
      <div><span>已采样桶</span><strong>{{ report?.recordedBucketCount }}</strong></div>
      <div><span>缺失桶</span><strong>{{ report?.missingBucketCount }}</strong></div>
      <div><span>不完整记录</span><strong>{{ report?.incompleteRecordCount }}</strong></div>
      <div><span>缺口段</span><strong>{{ report?.gapCount }}</strong></div>
      <div><span>窗外采样排除</span><strong>{{ report?.excludedSampleCount }}</strong></div>
      <div><span>窗外对比锚点</span><strong>{{ report?.outsideWindowAnchorCount }}</strong></div>
    </div>
    <QuantEquityChart variant="snapshot" :points="chartPoints" />
    <div class="income-values">
      <div><span>最新实际权益 · USDT</span><strong>{{ number(latest?.equity) }}</strong></div>
      <div><span>最新剔除划转后的变化 · USDT</span><strong>{{ signed(latest?.transferAdjustedChangeSincePrevious) }}</strong></div>
      <div><span>最新资金占用 · USDT</span><strong>{{ number(latest?.marginUsed) }}</strong></div>
      <div><span>最新采样时间</span><strong>{{ stamp(latest?.sampledAt ?? null) }}</strong></div>
    </div>
    <p>
      「剔除划转后的变化」= 相邻两次采样之间的实际权益变化，扣除同区间账户级 USDT 转入转出净额；
      入金、转出不算交易盈利，但仍会体现在实际权益曲线上。
    </p>
    <details class="income-details" aria-label="采样覆盖与缺口">
      <summary>采样覆盖与缺口</summary>
      <p>
        覆盖区间 {{ stamp(report?.from ?? null) }} 至 {{ stamp(report?.to ?? null) }}；
        共 {{ report?.pointCount }} 个时间桶，已记录 {{ report?.recordedBucketCount }}，
        缺失 {{ report?.missingBucketCount }}，不完整 {{ report?.incompleteRecordCount }}；
        覆盖完整：{{ report?.coverageComplete ? '是' : '否' }}。
      </p>
      <p v-if="report?.comparisonAnchor">
        对比锚点 {{ stamp(report.comparisonAnchor.sampledAt) }} 位于查询窗外，
        仅供变化量对比；窗外采样排除 {{ report.excludedSampleCount }} 条，窗内记录数不增加。
      </p>
      <p v-if="!report?.gaps.length">区间内没有连续缺口。</p>
      <ul v-else class="gap-list">
        <li v-for="gap in report?.gaps" :key="`${gap.from}-${gap.to}`">
          {{ stamp(gap.from) }} 至 {{ stamp(gap.to) }} · {{ gap.bucketCount }} 个时间桶 · {{ reasonName(gap.reason) }}
        </li>
      </ul>
      <p v-if="latest?.reasonCode && latest.reasonCode !== 'OK'">
        最新采样原因：{{ reasonName(latest.reasonCode) }}
      </p>
      <p v-if="latest?.flowComplete === false">
        该采样点的资金流未完整读取，剔除划转后的变化不作为已核对结论。
      </p>
    </details>
  </section>
  <p v-else-if="error" class="quant-equity-history-error negative" role="alert">
    权益曲线暂未更新：{{ error }}
  </p>
</template>

<style scoped>
.quant-equity-history { padding: 22px; margin-bottom: 22px; }
.income-heading { display: flex; justify-content: space-between; gap: 18px; align-items: start; }
h2 { font-size: 18px; margin: 0 0 8px; }
h2 small { font-size: 12px; font-weight: 400; color: var(--muted); }
p { font-size: 12px; color: var(--muted); margin: 8px 0 0; line-height: 1.7; }
.income-values { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 16px; margin: 22px 0; }
.income-values span { display: block; font-size: 12px; color: var(--muted); margin-bottom: 9px; }
.income-values strong { font-size: 18px; overflow-wrap: anywhere; }
.income-details { margin-top: 14px; }
.income-details summary { cursor: pointer; }
.gap-list { margin: 8px 0 0; padding-left: 18px; font-size: 12px; color: var(--muted); }
.gap-list li { margin: 4px 0; }
.quant-equity-history-error { font-size: 12px; color: var(--muted); margin: 0 0 18px; }
@media (max-width: 850px) { .income-values { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
</style>
