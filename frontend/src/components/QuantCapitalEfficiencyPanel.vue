<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { authSession } from '../utils/authSession'
import { createCapitalEfficiencyPanelController } from '../utils/capitalEfficiencyPanel'
import {
  QuantTransportError,
  createQuantRequestClient,
  createQuantScope,
} from '../utils/quantRequest'
import type {
  CapitalEfficiencyPanelState,
  CapitalEfficiencyReport,
  TradingEnvironment,
} from '../types/capitalEfficiency'
import type { AuthSnapshot } from '../types/transport'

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
const route = useRoute()
const report = ref<CapitalEfficiencyReport | null>(null)
const error = ref('')
const loading = ref(false)
const currentSession = (): AuthSnapshot => authSession.value as unknown as AuthSnapshot
const controller = createCapitalEfficiencyPanelController({
  async read(environment, path, options) {
    const scope = createQuantScope(environment, currentSession().user)
    if (!scope) throw new QuantTransportError('STALE_SCOPE', '当前会话无权读取该账户环境。')
    const client = createQuantRequestClient({
      scope,
      getSession: currentSession,
    })
    return client.readUnknown(path, options)
  },
  onStateChange(state: CapitalEfficiencyPanelState) {
    report.value = state.report
    error.value = state.error
    loading.value = state.loading
  },
})

const enabled = computed<boolean>(() => report.value?.enabled === true)
const fallbackLink = computed(() => ({
  path: route.path,
  query: { ...route.query, capital: 'off' },
}))
const finite = (value: unknown): value is number => (
  typeof value === 'number' && Number.isFinite(value)
)
const number = (value: unknown, digits = 8): string => {
  if (!finite(value)) return '不可计算'
  const normalized = Object.is(value, -0) ? 0 : value
  return normalized.toLocaleString('en-US', { maximumFractionDigits: digits })
}
const signed = (value: unknown, digits = 8): string => {
  if (!finite(value)) return '待核对'
  return `${value > 0 ? '+' : ''}${number(value, digits)}`
}
const percent = (value: unknown): string => {
  if (!finite(value)) return '不可计算'
  return `${value > 0 ? '+' : ''}${number(value, 6)}%`
}
const instant = (value: string | null | undefined): string => {
  const parsed = value ? Date.parse(value) : Number.NaN
  return Number.isFinite(parsed)
    ? new Date(parsed).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false })
    : '未知'
}
const coverageRatio = computed<number | null>(() => (
  report.value ? report.value.coverage.coverageRatio * 100 : null
))
const duration = (seconds: unknown): string => {
  if (!finite(seconds) || seconds < 0) return '不可计算'
  if (seconds >= 86400) return `${number(seconds / 86400, 4)} 天=${number(seconds, 3)} 秒`
  if (seconds >= 3600) return `${number(seconds / 3600, 4)} 小时=${number(seconds, 3)} 秒`
  if (seconds >= 60) return `${number(seconds / 60, 4)} 分钟=${number(seconds, 3)} 秒`
  return `${number(seconds, 3)} 秒`
}
const windowTitle = computed(() => (
  report.value ? duration(report.value.windowSeconds) : '不可计算'
))
const accountLabel = computed(() => {
  const value = report.value?.accountId
  if (!value) return '未核验'
  return value.length <= 4 ? value : `…${value.slice(-4)}`
})
const efficiencyTone = computed(() => {
  const value = report.value?.efficiency.percent
  if (!finite(value) || value === 0) return ''
  return value > 0 ? 'positive' : 'negative'
})
const reasonLabels: Record<string, string> = {
  CAPITAL_EFFICIENCY_DISABLED: '资本使用效率读取开关未启用',
  ACCOUNT_ID_UNAVAILABLE: '缺少可验证的稳定账户标识',
  ACCOUNT_IDENTITY_CHANGED: '查询期间账户身份或凭证版本发生变化',
  SNAPSHOT_SCOPE_MISMATCH: '快照环境、账户或币种与当前范围不一致',
  CONFLICTING_DUPLICATE_SNAPSHOT: '同一采样桶存在内容冲突的重复记录',
  NO_LEFT_ANCHOR: '窗口起点没有可用保证金锚点',
  LEFT_EDGE_GAP: '窗口起点锚点超过最大允许间隔',
  MARGIN_UNAVAILABLE: '保证金占用缺失，未按零处理',
  LONG_GAP: '相邻快照间隔超过最大允许间隔',
  TAIL_GAP: '窗口终点缺少足够新的快照',
  SAMPLE_EXPIRED: '样本超过最大允许时效，超出部分已标记为过期段',
  NO_SNAPSHOT: '时间窗内没有保证金快照',
  COVERAGE_PARTITION_INVALID: '覆盖段与缺口不能完整划分时间窗',
  DENOMINATOR_COVERAGE_INCOMPLETE: '保证金快照有效覆盖不足',
  NO_VALID_MARGIN_INTERVAL: '没有有效的保证金持续时间区间',
  INSUFFICIENT_SAMPLES: '有效样本不足',
  ZERO_AVERAGE_OCCUPIED_CAPITAL: '平均占用保证金为零，不能作为除数',
  INCOME_LEDGER_NOT_SYNCED: '净收益流水尚未同步',
  INCOME_SYNC_INCOMPLETE: '净收益流水同步尚未完成',
  INCOME_SYNC_IN_PROGRESS: '账单同步窗口与查询区间重叠，不读取运行中的部分页',
  INCOME_COVERAGE_START_GAP: '净收益流水未覆盖时间窗起点',
  INCOME_COVERAGE_END_GAP: '净收益流水未覆盖时间窗终点',
  INCOME_RANGE_MISMATCH: '净收益流水与保证金快照的时间范围不一致',
  INCOME_ROW_INCOMPLETE: '净收益流水字段不完整',
  INCOME_ROW_RECONCILIATION_FAILED: '净收益单笔余额变动无法对账',
  INCOME_TRANSFER_SIGN_INVALID: '划转入账方向与金额符号不一致',
  INCOME_UNCLASSIFIED_BILL: '净收益流水含未分类账单',
  INCOME_CURRENCY_MISMATCH: '净收益流水币种不一致',
  INCOME_READING_UNAVAILABLE: '未能读取同期净收益流水',
  INCOME_INCOMPLETE: '同期净收益流水不完整',
  OK: '正常',
}
const reasonName = (value: string): string => reasonLabels[value] || value
const gapReason = (value: string): string => reasonName(value)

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
  <section
    v-if="enabled"
    class="panel quant-capital-efficiency"
    aria-label="资本使用效率"
    data-testid="capital-efficiency"
  >
    <div class="capital-heading">
      <div>
        <h2>资本使用效率 <small>时间加权保证金占用 · 区间口径，不做年化</small></h2>
        <p class="window-line">
          {{ real ? 'OKX 实盘' : 'OKX 模拟盘' }} · 币种 USDT · 时间窗
          {{ instant(report?.from) }} 至 {{ instant(report?.to) }}
        </p>
      </div>
      <div class="heading-actions">
        <RouterLink class="fallback-link" :to="fallbackLink">回退到原收益页</RouterLink>
        <button class="text-action" :disabled="loading || !connected" @click="load">
          {{ loading ? '读取中…' : '刷新效率' }}
        </button>
      </div>
    </div>

    <p v-if="error" class="negative" role="alert">{{ error }}</p>
    <p v-else>{{ report?.message || '正在读取保证金快照与同期净收益流水。' }}</p>

    <template v-if="report">
      <div class="capital-metrics">
        <div>
          <span>时间窗</span>
          <strong>{{ windowTitle }}</strong>
          <small>{{ instant(report.from) }} 至 {{ instant(report.to) }}</small>
        </div>
        <div>
          <span>有效覆盖时长</span>
          <strong data-testid="capital-coverage">{{ duration(report.coverage.coverageSeconds) }}</strong>
          <small>
            覆盖 {{ percent(coverageRatio) }} · {{ report.coverage.gapCount }} 个缺口
          </small>
        </div>
        <div>
          <span>资金占用时间</span>
          <strong data-testid="capital-time">
            {{ number(report.denominator.capitalTimeUsdtHours, 8) }} USDT·小时
          </strong>
          <small>{{ number(report.denominator.capitalTimeUsdtSeconds, 6) }} USDT·秒</small>
        </div>
        <div>
          <span>
            平均占用保证金 · USDT{{ report.coverageComplete ? '' : '（仅有效覆盖区间）' }}
          </span>
          <strong data-testid="capital-average">
            {{ report.denominator.available ? number(report.denominator.averageOccupiedUsdt) : '不可计算' }}
          </strong>
          <small>Σ(占用额 × 持续时间) ÷ 有效时长</small>
        </div>
        <div>
          <span>同期净收益 · USDT</span>
          <strong
            data-testid="capital-net"
            :class="Number(report.numerator.netRealizedPnl) < 0 ? 'negative' : Number(report.numerator.netRealizedPnl) > 0 ? 'positive' : ''"
          >
            {{ signed(report.numerator.netRealizedPnl) }}
          </strong>
          <small>转入转出单列，不进入净收益</small>
        </div>
        <div>
          <span>区间效率</span>
          <strong
            data-testid="capital-efficiency-value"
            :class="efficiencyTone"
          >
            {{ report.efficiency.available ? percent(report.efficiency.percent) : '不可计算' }}
          </strong>
          <small>同期净收益 ÷ 平均占用 · 不年化</small>
        </div>
      </div>

      <div v-if="!report.efficiency.available" class="reason-box" data-testid="capital-reasons">
        <strong>未计算区间效率的原因</strong>
        <ul>
          <li v-for="reason in report.reasonCodes" :key="reason">
            {{ reasonName(reason) }} <code>{{ reason }}</code>
          </li>
        </ul>
      </div>

      <p v-if="report.zeroDenominator" class="negative">
        有效覆盖区间内平均占用保证金为零；零占用是有效数值，但分母为零，因此不计算效率。
      </p>
      <p v-if="report.numerator.complete && report.numerator.transferBillCount > 0 && report.numerator.netRealizedPnl === 0">
        本窗口只有账户划转，净收益为 0；转入 {{ signed(report.numerator.transferIn) }} USDT、
        转出 {{ signed(report.numerator.transferOut) }} USDT 均不计作交易盈利。
      </p>

      <div class="formula-grid" aria-label="分子分母与公式">
        <div>
          <span>分母 · 时间加权平均占用保证金</span>
          <strong>{{ number(report.denominator.averageOccupiedUsdt) }} USDT</strong>
          <small>
            {{ number(report.denominator.capitalTimeUsdtSeconds, 6) }} USDT·秒
            ÷ {{ number(report.coverage.coverageSeconds, 3) }} 秒
          </small>
        </div>
        <div>
          <span>分子 · 同期已实现净收益</span>
          <strong>{{ signed(report.numerator.netRealizedPnl) }} USDT</strong>
          <small>
            成交及结算 {{ signed(report.numerator.grossRealizedPnl) }} +
            手续费 {{ signed(report.numerator.tradingFees) }} +
            资金费 {{ signed(report.numerator.fundingPnl) }}
          </small>
        </div>
        <div>
          <span>区间效率</span>
          <strong>{{ report.efficiency.available ? `${percent(report.efficiency.percent)}（比率 ${number(report.efficiency.ratio, 8)}）` : '不可计算' }}</strong>
          <small>区间结果，不做年化；不得由短窗外推。</small>
        </div>
      </div>
      <p class="formula-text">{{ report.formula }}；{{ report.efficiencyFormula }}。</p>
      <p class="definition-text">{{ report.definition }} {{ report.intervalRule }}</p>

      <details class="capital-details" open>
        <summary>覆盖、样本与缺口原因</summary>
        <p>
          账户 {{ accountLabel }} · 请求截止 {{ instant(report.requestedTo) }} ·
          计算截止 {{ instant(report.to) }} · 样本最大时效/相邻间隔上限 {{ report.maxGapSeconds }} 秒 ·
          采样桶 {{ report.bucketSeconds }} 秒。
        </p>
        <div class="detail-grid">
          <div><span>输入快照</span><strong>{{ report.samples.inputCount }}</strong></div>
          <div><span>去重后</span><strong>{{ report.samples.uniqueCount }}</strong></div>
          <div><span>有效保证金样本</span><strong>{{ report.samples.validMarginCount }}</strong></div>
          <div><span>重复忽略</span><strong>{{ report.samples.duplicateIgnoredCount }}</strong></div>
          <div><span>有效持续区间</span><strong>{{ report.samples.validIntervalCount }}</strong></div>
          <div><span>零占用区间</span><strong>{{ report.samples.zeroMarginIntervalCount }}</strong></div>
          <div><span>冲突重复</span><strong>{{ report.samples.conflictingDuplicateCount }}</strong></div>
          <div><span>窗口时长</span><strong>{{ number(report.windowSeconds, 3) }} 秒</strong></div>
        </div>
        <template
          v-if="report.coverage.coveredSegments?.length || report.coverage.gaps.length"
        >
          <div
            v-if="report.coverage.coveredSegments?.length"
            class="covered-segments"
            data-testid="capital-covered-segments"
          >
            <strong>已覆盖段</strong>
            <ul class="gap-list">
              <li
                v-for="segment in report.coverage.coveredSegments"
                :key="`${segment.from}-${segment.to}`"
              >
                {{ instant(segment.from) }} 至 {{ instant(segment.to) }} ·
                {{ duration(segment.durationMilliseconds / 1000) }}
              </li>
            </ul>
          </div>
          <p v-if="!report.coverage.gaps.length">有效区间内没有保证金缺口。</p>
          <ul v-else class="gap-list" data-testid="capital-gap-list">
            <li v-for="gap in report.coverage.gaps" :key="`${gap.from}-${gap.to}-${gap.reason}`">
              {{ instant(gap.from) }} 至 {{ instant(gap.to) }} ·
              {{ duration(gap.durationMilliseconds / 1000) }} ·
              {{ gapReason(gap.reason) }} <code>{{ gap.reason }}</code>
            </li>
          </ul>
        </template>
        <p v-else-if="report.coverageComplete">有效区间内没有保证金缺口。</p>
        <p v-else class="negative">未取得可核验的覆盖分析；不把未分析窗口写成无缺口。</p>
        <p v-if="report.numerator.complete">
          净收益流水范围 {{ instant(report.numerator.from) }} 至 {{ instant(report.numerator.to) }}；
          成交账单 {{ report.numerator.tradeBillCount }} 笔，资金费 {{ report.numerator.fundingBillCount }} 笔，
          划转 {{ report.numerator.transferBillCount }} 笔；转入 {{ signed(report.numerator.transferIn) }}、
          转出 {{ signed(report.numerator.transferOut) }}、净划转 {{ signed(report.numerator.netExternalFlow) }} USDT。
        </p>
        <p v-else class="negative">
          同期净收益流水未完整核对：{{ report.numerator.reasonCode ? reasonName(report.numerator.reasonCode) : '原因未知' }}。
        </p>
        <p v-if="report.numerator.watermark" data-testid="capital-watermark">
          账单同步 {{ report.numerator.watermark.syncStatus }} ·
          <template v-if="report.numerator.watermark.committed">
            已提交覆盖水位 {{ instant(report.numerator.watermark.coveredFrom) }} 至
            {{ instant(report.numerator.watermark.coveredTo) }}
          </template>
          <template v-else>尚无已提交覆盖水位</template>
          ·
          {{ report.numerator.watermark.reused
            ? '本次沿用该已提交水位'
            : report.numerator.watermark.queryCovered ? '水位覆盖当前查询区间' : '水位未覆盖当前查询区间' }}
          <template v-if="report.numerator.watermark.windowFrom">
            · 当前同步窗口 {{ instant(report.numerator.watermark.windowFrom) }} 至
            {{ instant(report.numerator.watermark.windowTo) }}
          </template>
          <template v-if="report.numerator.watermark.runId">
            · 当前同步运行 {{ report.numerator.watermark.runId.slice(0, 8) }}
          </template>
        </p>
        <p v-if="report.numerator.billSetDigest">
          流水指纹 <code>{{ report.numerator.billSetDigest }}</code>
        </p>
      </details>
    </template>
  </section>
</template>

<style scoped>
.quant-capital-efficiency { padding: 22px; margin-bottom: 22px; min-width: 0; }
.capital-heading { display: flex; justify-content: space-between; gap: 18px; align-items: start; }
.heading-actions { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; justify-content: flex-end; }
.fallback-link { color: var(--accent); font-size: 12px; white-space: nowrap; }
h2 { font-size: 18px; margin: 0 0 8px; }
h2 small { font-size: 12px; font-weight: 400; color: var(--muted); }
p { font-size: 12px; color: var(--muted); margin: 8px 0 0; line-height: 1.7; }
.window-line { color: var(--ink); }
.capital-metrics, .formula-grid { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 16px; margin: 18px 0; }
.capital-metrics > div, .formula-grid > div { min-width: 0; padding-top: 12px; border-top: 1px solid var(--line); }
.capital-metrics span, .formula-grid span { display: block; font-size: 12px; color: var(--muted); margin-bottom: 7px; }
.capital-metrics strong { display: block; font-size: 18px; overflow-wrap: anywhere; }
.formula-grid strong { display: block; font-size: 14px; overflow-wrap: anywhere; }
.capital-metrics small, .formula-grid small { display: block; margin-top: 5px; color: var(--muted); font-size: 11px; line-height: 1.6; }
.reason-box { border: 1px solid var(--line); background: var(--paper); padding: 12px 14px; margin: 12px 0; font-size: 12px; }
.reason-box ul { margin: 8px 0 0; padding-left: 18px; line-height: 1.8; }
code { overflow-wrap: anywhere; font-family: var(--mono); }
.formula-text, .definition-text { overflow-wrap: anywhere; }
.capital-details { margin-top: 14px; border-top: 1px solid var(--line); padding-top: 12px; }
.capital-details summary { cursor: pointer; font-size: 13px; }
.detail-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 10px; margin: 12px 0; }
.detail-grid span { display: block; color: var(--muted); font-size: 12px; }
.detail-grid strong { display: block; margin-top: 4px; font-family: var(--mono); }
.gap-list { margin: 8px 0 0; padding-left: 18px; font-size: 12px; color: var(--muted); }
.gap-list li { margin: 4px 0; line-height: 1.7; }
.covered-segments { margin-top: 10px; }
.covered-segments > strong { font-size: 12px; }
@media (max-width: 900px) {
  .capital-metrics, .formula-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .detail-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
@media (max-width: 600px) {
  .quant-capital-efficiency { padding: 14px 12px; }
  .capital-heading { flex-wrap: wrap; }
  .heading-actions { justify-content: flex-start; }
  .capital-metrics, .formula-grid { grid-template-columns: 1fr; }
}
</style>
