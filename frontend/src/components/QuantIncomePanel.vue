<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { authSession } from '../utils/authSession'
import {
  attributionDirectionLabel,
  attributionItemsForRow,
  attributionKindLabel,
} from '../utils/incomeAttribution'
import {
  createIncomePanelController,
  type IncomeAuxiliaryStatus,
  type IncomePanelController,
} from '../utils/incomePanel'
import {
  createQuantRequestClient,
  createQuantScope,
} from '../utils/quantRequest'
import type {
  AttributionDimensionKey,
  CompleteIncomeAttribution,
  IncomeCalendarDay,
  IncomeAttribution,
  IncomeAttributionRow,
  IncomePanelIncome,
  StrategyIncome,
  TradingEnvironment,
} from '../types/income'
import type { AuthSnapshot } from '../types/transport'

interface Props {
  connected?: boolean
  real?: boolean
  compact?: boolean
  reloadToken?: number
}

const props = withDefaults(defineProps<Props>(), {
  connected: false,
  real: false,
  compact: false,
  reloadToken: 0,
})
const income = ref<IncomePanelIncome | null>(null)
const strategyIncome = ref<StrategyIncome | null>(null)
const attribution = ref<IncomeAttribution | null>(null)
const attributionDimension = ref<AttributionDimensionKey>('market')
const attributionSelection = ref<string>('')
const date = ref<string>('')
const calendar = computed<IncomeCalendarDay[]>(() => (
  income.value?.complete ? income.value.calendar : []
))
const day = computed<IncomeCalendarDay | null>(() => (
  calendar.value.find(item => item.date === date.value) ?? calendar.value.at(-1) ?? null
))
const attributionReport = computed<CompleteIncomeAttribution | null>(() => (
  attribution.value?.complete ? attribution.value : null
))
const attributionTabs: Array<{ key: AttributionDimensionKey; label: string }> = [
  { key: 'market', label: '市场' },
  { key: 'direction', label: '方向' },
  { key: 'strategy', label: '策略' },
]
const currentAttributionDimension = computed(() => (
  attributionReport.value?.dimensions[attributionDimension.value] ?? null
))
const selectedAttributionRow = computed<IncomeAttributionRow | null>(() => {
  const dimension = currentAttributionDimension.value
  if (!dimension) return null
  return dimension.rows.find(row => row.key === attributionSelection.value)
    ?? dimension.rows[0]
    ?? null
})
const selectedAttributionItems = computed(() => {
  const report = attributionReport.value
  const row = selectedAttributionRow.value
  if (!report || !row) return []
  return attributionItemsForRow(attributionDimension.value, row, report.items)
})
const error = ref<string>('')
const loading = ref<boolean>(false)
const strategyStatus = ref<IncomeAuxiliaryStatus>('idle')
const attributionStatus = ref<IncomeAuxiliaryStatus>('idle')
let timer: ReturnType<typeof setTimeout> | undefined
let loadGeneration = 0
let disposed = false
const currentSession = (): AuthSnapshot => authSession.value as unknown as AuthSnapshot
const controller: IncomePanelController = createIncomePanelController({
  createClient(environment) {
    const scope = createQuantScope(environment, currentSession().user)
    if (!scope) return null
    return createQuantRequestClient({
      scope,
      getSession: currentSession,
    })
  },
  onStateChange(state) {
    income.value = state.income
    strategyIncome.value = state.strategyIncome
    attribution.value = state.attribution
    strategyStatus.value = state.strategyStatus
    attributionStatus.value = state.attributionStatus
    error.value = state.error
    loading.value = state.loading
  },
})
const signed = (value: unknown): string => value == null
  ? '—'
  : `${Number(value) > 0 ? '+' : ''}${Number(value).toLocaleString('en-US', { maximumFractionDigits: 8 })}`
const beijingTime = (value: number | string): string => new Date(value).toLocaleString('zh-CN', {
  timeZone: 'Asia/Shanghai',
  hour12: false,
})
const shortId = (value: string | null): string => (
  value == null || value === '' ? '—' : value.length > 22 ? `${value.slice(0, 22)}…` : value
)
const attributionRowLabel = (row: IncomeAttributionRow): string => (
  row.kind === 'STRATEGY' ? (row.strategyName || row.label || shortId(row.strategyVersionId))
    : attributionKindLabel(row.kind)
)
function selectAttributionDimension(key: AttributionDimensionKey): void {
  attributionDimension.value = key
  attributionSelection.value = ''
}

async function load(): Promise<void> {
  if (timer !== undefined) {
    clearTimeout(timer)
    timer = undefined
  }
  const generation = ++loadGeneration
  if (!props.connected || disposed) {
    controller.reset()
    return
  }
  const venue: TradingEnvironment = props.real ? 'REAL' : 'DEMO'
  try {
    await controller.load({
      connected: props.connected,
      environment: venue,
      compact: props.compact,
    })
  } finally {
    if (generation === loadGeneration && !disposed) {
      if (props.connected) timer = setTimeout(() => { void load() }, 60000)
    }
  }
}
watch([
  () => props.connected,
  () => props.real,
  () => currentSession().user?.accountId,
  () => currentSession().user?.canTrade,
  () => currentSession().user?.canTradeDemo,
  () => currentSession().user?.readOnly,
], () => {
  controller.reset()
  attributionSelection.value = ''
  void load()
}, { immediate: true })
watch(() => props.reloadToken, value => {
  if (value > 0) void load()
})
watch(() => attribution.value, () => {
  attributionSelection.value = ''
})
onBeforeUnmount(() => {
  disposed = true
  loadGeneration++
  if (timer !== undefined) clearTimeout(timer)
  controller.dispose()
})
</script>
<template>
  <div v-if="compact" class="brief" aria-label="实际净收益">
    <span>近 7 天已实现净收益 · USDT</span>
    <strong :class="Number(income?.netRealizedPnl) < 0 ? 'negative' : Number(income?.netRealizedPnl) > 0 ? 'positive' : ''">{{signed(income?.netRealizedPnl)}}</strong>
    <small v-if="income?.complete">含手续费与资金费 · 截止 {{new Date(income.asOf).toLocaleString('zh-CN',{timeZone:'Asia/Shanghai'})}}</small>
    <small v-else>{{error || income?.message || '正在读取账单…'}}</small>
  </div>
  <section v-else class="panel quant-income" aria-label="实际净收益">
    <div class="income-heading"><div><h2>已实现净收益 <small>近7天 · USDT永续账户</small></h2></div><button class="text-action" :disabled="loading || !connected" @click="load">{{ loading ? '读取中…' : '刷新收益' }}</button></div>
    <div class="income-values"><div><span>实际净收益 · USDT</span><strong :class="Number(income?.netRealizedPnl) < 0 ? 'negative' : 'positive'">{{ signed(income?.netRealizedPnl) }}</strong></div><div><span>成交及结算盈亏</span><strong>{{ signed(income?.grossRealizedPnl) }}</strong></div><div><span>手续费收支</span><strong>{{ signed(income?.tradingFees) }}</strong></div><div><span>资金费收支</span><strong>{{ signed(income?.fundingPnl) }}</strong></div></div>
    <p v-if="error" class="negative" role="alert">{{ error }}</p><p v-else>{{ connected ? income?.message || '正在读取实际结算账单。' : `连接${real ? '实盘' : '模拟盘'}账户后显示实际收益。` }}</p>
    <p v-if="income?.asOf">账单截止 {{ new Date(income.asOf).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai' }) }} · 支出为负，返佣及收到的资金费为正</p>
    <section v-if="income?.complete" class="transfer-section" aria-label="账户转入转出">
      <h3>转入转出 · 账户级 USDT 划转</h3>
      <div class="income-values transfer-values">
        <div><span>转入</span><strong>{{ signed(income.transfers.transferIn) }}</strong></div>
        <div><span>转出</span><strong>{{ signed(income.transfers.transferOut) }}</strong></div>
        <div><span>净划转</span><strong>{{ signed(income.transfers.netExternalFlow) }}</strong></div>
      </div>
      <p>划转按账单子类型 11 / 12 与带符号余额变动单列，不进入已实现净收益。</p>
    </section>
    <template v-if="day">
      <h3>盈亏日历 · 北京时间</h3>
      <p>滚动 7 天跨 8 个自然日，首尾只计窗口内的账单；盈亏日历不含转入转出。选择日期查看合约明细。</p>
      <div class="calendar">
        <button v-for="d in calendar" :key="d.date" type="button" :aria-pressed="day.date===d.date" @click="date=d.date">
          <span>{{d.date.slice(5)}}{{d.partial?' · 部分':''}}</span>
          <b :class="d.netRealizedPnl<0?'negative':d.netRealizedPnl>0?'positive':''">{{ signed(d.netRealizedPnl) }}</b>
        </button>
      </div>
      <p v-if="!day.markets.length">{{day.date}} 窗口内无交易或资金费账单。</p>
      <div v-else class="income-table-wrap">
        <table><thead><tr><th>{{day.date}} · 合约</th><th>账单数</th><th>成交及结算</th><th>手续费</th><th>资金费</th><th>已实现净收益</th></tr></thead>
          <tbody><tr v-for="m in day.markets" :key="m.instId"><th>{{m.instId}}</th><td>{{m.billCount}}</td>
            <td>{{signed(m.grossRealizedPnl)}}</td><td>{{signed(m.tradingFees)}}</td><td>{{signed(m.fundingPnl)}}</td><td>{{signed(m.netRealizedPnl)}}</td>
          </tr></tbody>
        </table>
      </div>
    </template>
    <details v-if="income?.complete" class="income-details" aria-label="逐笔对账">
      <summary>逐笔对账与流水去重</summary>
      <div class="reconciliation-grid">
        <div><span>成交账单</span><strong>{{ income.reconciliation.tradeBillCount }}</strong></div>
        <div><span>资金费账单</span><strong>{{ income.reconciliation.fundingBillCount }}</strong></div>
        <div><span>转入账单</span><strong>{{ income.reconciliation.transferInCount }}</strong></div>
        <div><span>转出账单</span><strong>{{ income.reconciliation.transferOutCount }}</strong></div>
        <div><span>未分类账单</span><strong>{{ income.reconciliation.unclassifiedBillCount }}</strong></div>
        <div><span>重复忽略</span><strong>{{ income.reconciliation.duplicateIgnoredCount }}</strong></div>
      </div>
      <p>收益公式：成交及结算盈亏 {{ signed(income.grossRealizedPnl) }} + 手续费 {{ signed(income.tradingFees) }} + 资金费 {{ signed(income.fundingPnl) }} = 实际净收益 {{ signed(income.netRealizedPnl) }}；公式差额 {{ signed(income.reconciliation.difference) }} USDT。</p>
      <p>余额核对：账单余额变动 {{ signed(income.reconciliation.reportedBalanceChange) }} = 实际净收益 {{ signed(income.netRealizedPnl) }} + 净划转 {{ signed(income.reconciliation.netExternalFlow) }} + 未解释差额 {{ signed(income.reconciliation.unexplainedBalanceChange) }} USDT。</p>
      <p>唯一账单 {{ income.reconciliation.uniqueBillCount }} 笔，单笔余额不平 {{ income.reconciliation.rowBalanceDifferenceCount }} 笔，未分类 {{ income.reconciliation.unclassifiedBillCount }} 笔；账单指纹 <code>{{ income.reconciliation.billSetDigest }}</code>。</p>
    </details>
    <details v-if="income && !income.complete && income.audit" class="income-details">
      <summary>待核对账单范围</summary>
      <p>已去重读取 {{ income.audit.uniqueBillCount ?? '未知' }} 笔，重复忽略 {{ income.audit.duplicateIgnoredCount ?? '未知' }} 笔，单笔余额不平 {{ income.audit.rowBalanceDifferenceCount ?? '未知' }} 笔，未分类 {{ income.audit.unclassifiedBillCount ?? '未知' }} 笔。金额保持隐藏，需重新读取或核对原始流水。</p>
      <p v-if="income.audit.billSetDigest">账单指纹 <code>{{ income.audit.billSetDigest }}</code></p>
    </details>
    <p v-if="income?.complete && strategyStatus === 'loading'" role="status">策略明细读取中，账户收益已更新。</p>
    <p v-else-if="income?.complete && strategyStatus === 'error'" class="negative" role="status">策略明细暂未更新，账户收益不受影响，请稍后刷新。</p>
    <p v-else-if="income?.complete && !strategyIncome">策略明细尚未与同一时点的账户账单核对，请稍后刷新。</p>
    <p v-if="strategyIncome?.strategies.some(item => item.reconciled === false)">存在仓位抵消、外部成交或账本未核对的实例。相关净收益暂不分配，账户总额以 OKX 账单为准。</p>
    <details v-if="strategyIncome" class="income-details">
      <summary>按策略实例对账</summary>
      <div class="income-table-wrap">
        <table>
          <thead><tr><th>策略</th><th>成交账单</th><th>已实现盈亏</th><th>手续费</th><th>资金费</th><th>已实现净收益</th></tr></thead>
          <tbody><tr v-for="item in strategyIncome.strategies" :key="item.sessionId">
            <th :title="item.sessionId">{{ item.strategyName }} <small>{{ item.instId }} · {{ item.bar }}</small></th>
            <td>{{ item.tradeBillCount }}</td><td>{{ item.reconciled ? signed(item.grossRealizedPnl) : '待核对' }}</td><td>{{ signed(item.tradingFees) }}</td>
            <td>{{ item.fundingPnl == null ? '待核对' : signed(item.fundingPnl) }}</td>
            <td>{{ item.netRealizedPnl == null ? '待核对' : signed(item.netRealizedPnl) }}</td>
          </tr></tbody>
        </table>
      </div>
      <p v-if="!strategyIncome.strategies.length">当前账单窗口还没有策略记录。</p>
      <p v-if="Number(strategyIncome.unattributedNetRealizedPnl)">账户净收益减去已核定策略净收益的差额为 {{ signed(strategyIncome.unattributedNetRealizedPnl) }} USDT，包含未归属策略的账户账单。</p>
      <p v-if="Number(strategyIncome.unattributedFundingPnl)">归属待核对的资金费 {{ signed(strategyIncome.unattributedFundingPnl) }} USDT。</p>
    </details>
    <p v-if="income?.complete && attributionStatus === 'loading'" role="status">盈利来源归因读取中，账户收益已更新。</p>
    <p v-else-if="income?.complete && attributionStatus === 'error'" class="negative" role="status">盈利来源归因暂未更新，账户收益不受影响，请稍后刷新。</p>
    <details v-if="attributionReport" class="income-details attribution-section" aria-label="盈利来源归因">
      <summary>盈利来源归因 · 市场 / 方向 / 策略</summary>
      <p>三个维度各自独立核对，不能跨维度相加；点击任意一行查看对应账单流水与追溯编号。</p>
      <div class="attribution-tabs" role="tablist" aria-label="归因维度">
        <button
          v-for="tab in attributionTabs"
          :key="tab.key"
          type="button"
          role="tab"
          :aria-selected="attributionDimension === tab.key"
          :aria-pressed="attributionDimension === tab.key"
          @click="selectAttributionDimension(tab.key)"
        >{{ tab.label }}</button>
      </div>
      <template v-if="currentAttributionDimension && selectedAttributionRow">
        <div class="income-table-wrap">
          <table class="attribution-rows">
            <thead><tr>
              <th>维度组成</th><th>笔数</th><th>成交盈亏</th><th>手续费</th><th>资金费</th><th>净收益</th><th>归类</th>
            </tr></thead>
            <tbody>
              <tr
                v-for="row in currentAttributionDimension.rows"
                :key="row.key"
                :class="{ selected: selectedAttributionRow.key === row.key }"
                tabindex="0"
                @click="attributionSelection = row.key"
                @keydown.enter="attributionSelection = row.key"
              >
                <th>
                  {{ attributionRowLabel(row) }}
                  <small v-if="row.kind === 'STRATEGY'">{{ row.instId }} · {{ row.bar }} · 版本 {{ shortId(row.strategyVersionId) }}</small>
                  <small v-else-if="row.instId">{{ row.instId }}</small>
                </th>
                <td>{{ row.billCount }}</td>
                <td>{{ signed(row.grossRealizedPnl) }}</td>
                <td>{{ signed(row.tradingFees) }}</td>
                <td>{{ signed(row.fundingPnl) }}</td>
                <td>{{ signed(row.netRealizedPnl) }}</td>
                <td>{{ row.attributed ? '已归因' : '未归因' }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <p class="attribution-balance">
          当前维度独立核对：已归因 {{ signed(currentAttributionDimension.attributedNet) }}
          + 未归因 {{ signed(currentAttributionDimension.unattributedNet) }}
          = 同窗净收益 {{ signed(currentAttributionDimension.totalNet) }} USDT，差额
          {{ signed(currentAttributionDimension.difference) }}；
          核对结果 {{ currentAttributionDimension.reconciles ? '一致' : '不一致' }}。
        </p>
        <h4>流水明细 · {{ attributionRowLabel(selectedAttributionRow) }}</h4>
        <p v-if="!selectedAttributionItems.length">该组成没有对应账单流水。</p>
        <div v-else class="income-table-wrap">
          <table class="attribution-flows">
            <thead><tr>
              <th>北京时间</th><th>账单</th><th>合约 / 方向</th><th>归因</th><th>策略 / 版本</th>
              <th>委托 / 成交关联</th><th>盈亏</th><th>手续费</th><th>净额</th>
            </tr></thead>
            <tbody>
              <tr v-for="item in selectedAttributionItems" :key="item.billId">
                <td>{{ beijingTime(item.ts) }}</td>
                <td><code>{{ item.billId }}</code><small>{{ item.funding ? '资金费' : '成交' }} · 子类型 {{ item.subType }}</small></td>
                <td>{{ item.instId || '未归属' }}<small>{{ attributionDirectionLabel(item.direction) }}</small></td>
                <td>{{ attributionKindLabel(item.attributionKind) }}<small>{{ item.reason }} · {{ item.matchSource }}</small></td>
                <td>{{ item.strategyName || '—' }}<small v-if="item.strategyVersionId">版本 {{ shortId(item.strategyVersionId) }}</small></td>
                <td>
                  <code>{{ item.orderId || '—' }}</code>
                  <small>{{ item.clientOrderId || '无 clientOrderId' }}</small>
                  <small>{{ item.fillId ? `成交 ${item.fillId}` : '无唯一成交编号' }}</small>
                </td>
                <td>{{ signed(item.pnl) }}</td>
                <td>{{ signed(item.fee) }}</td>
                <td>{{ signed(item.net) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>
      <p v-if="currentAttributionDimension && !currentAttributionDimension.rows.length">当前维度没有收入或资金费账单。</p>
      <template v-if="attributionReport.reasons.length">
        <h4>人工、未唯一匹配与无法拆分资金费</h4>
        <ul class="attribution-reasons">
          <li v-for="reason in attributionReport.reasons" :key="reason.code">
            <span>{{ reason.label || reason.code }}</span>
            <small>{{ attributionKindLabel(reason.kind) }} · {{ reason.billCount }} 笔 · 净额 {{ signed(reason.netRealizedPnl) }} USDT · <code>{{ reason.code }}</code></small>
          </li>
        </ul>
      </template>
      <template v-if="attributionReport.frozenVersions.length">
        <h4>冻结策略版本</h4>
        <ul class="attribution-versions">
          <li v-for="version in attributionReport.frozenVersions" :key="version.versionId">
            <span>{{ version.strategyName }} · {{ version.instId }} · {{ version.bar }}</span>
            <small>版本 <code>{{ shortId(version.versionId) }}</code> · 参数摘要 <code>{{ shortId(version.parametersDigest) }}</code> · 冻结于 {{ beijingTime(version.frozenAt) }}</small>
          </li>
        </ul>
      </template>
      <p class="attribution-meta">
        成交账单 {{ attributionReport.tradeBillCount }} 笔 · 资金费账单 {{ attributionReport.fundingBillCount }} 笔
        · 成交历史 {{ attributionReport.fillScanComplete ? '已读完' : '未读完' }}（重复忽略 {{ attributionReport.fillDuplicateIgnoredCount }} 笔）
        · 账户净收益 {{ signed(attributionReport.netRealizedPnl) }} USDT
      </p>
    </details>
    <p v-else-if="income?.complete && !attributionReport && attributionStatus !== 'loading' && attributionStatus !== 'error'" class="attribution-pending">盈利来源归因尚未与同一时点账单核对，请稍后刷新。</p>
  </section>
</template>
<style scoped>
.brief{display:flex;gap:4px 12px;align-items:center;flex-wrap:wrap;padding:10px 14px;border-left:3px solid var(--accent);background:var(--surface);font-size:13px}
.brief strong{font:600 17px var(--mono)}.brief small{font-size:12px;color:var(--muted)}
.quant-income { padding: 22px; margin-bottom: 22px; }
.calendar {display:grid;grid-template-columns:repeat(8,minmax(0,1fr));gap:5px;margin:12px 0}
.calendar button{display:grid;gap:8px;font-size:12px;background:var(--surface);border:1px solid var(--line);color:var(--muted);padding:10px 4px;cursor:pointer;overflow-wrap:anywhere}
.calendar b{font:600 14px var(--mono)}
.calendar button[aria-pressed=true]{border-color:var(--accent);background:var(--accent-soft);color:var(--accent)}
@media(max-width:1150px){.calendar{grid-template-columns:repeat(4,minmax(0,1fr))}}
@media(max-width:580px){.calendar{grid-template-columns:repeat(2,minmax(0,1fr))}}
.income-heading { display: flex; justify-content: space-between; gap: 18px; align-items: start; }
h2 { font-size: 18px; margin: 0 0 8px; } h2 small { font-size: 12px; font-weight: 400; color: var(--muted); }
p { font-size: 12px; color: var(--muted); margin: 8px 0 0; line-height: 1.7; }
.income-values { display: grid; grid-template-columns: repeat(4, minmax(0,1fr)); gap: 16px; margin: 22px 0; }
.transfer-section { border-top: 1px solid var(--line); padding-top: 14px; margin-top: 14px; }
.transfer-values { grid-template-columns: repeat(3, minmax(0,1fr)); }
.income-values span { display: block; font-size: 12px; color: var(--muted); margin-bottom: 9px; }
.income-values strong { font-size: 21px; overflow-wrap: anywhere; }
.income-details { margin-top: 14px; }
.income-details summary { cursor: pointer; }
.reconciliation-grid { display: grid; grid-template-columns: repeat(6, minmax(0,1fr)); gap: 10px; margin-top: 12px; }
.reconciliation-grid span { display: block; color: var(--muted); font-size: 12px; }
.reconciliation-grid strong { display: block; margin-top: 4px; font-family: var(--mono); }
.income-details code { overflow-wrap: anywhere; }
.income-table-wrap { max-width: 100%; overflow-x: auto; }
.income-table-wrap table { width: 100%; border-collapse: collapse; margin-top: 8px; white-space: nowrap; font-size: 12px; }
.income-table-wrap th, .income-table-wrap td { padding: 8px; text-align: right; border-bottom: 1px solid var(--line); }
.income-table-wrap th:first-child { text-align: left; }
.income-table-wrap small { display: block; color: var(--muted); font-weight: 400; }
.attribution-section h4 { margin: 16px 0 6px; font-size: 13px; }
.attribution-tabs { display: flex; flex-wrap: wrap; gap: 6px; margin: 12px 0 8px; }
.attribution-tabs button { border: 1px solid var(--line); background: var(--surface); color: var(--muted); padding: 7px 14px; cursor: pointer; font-size: 12px; }
.attribution-tabs button[aria-selected=true] { border-color: var(--accent); background: var(--accent-soft); color: var(--accent); }
.attribution-rows tbody tr { cursor: pointer; }
.attribution-rows tbody tr:hover,
.attribution-rows tbody tr.selected { background: var(--surface); }
.attribution-balance { padding: 8px 10px; border-left: 3px solid var(--accent); background: var(--surface); }
.attribution-reasons, .attribution-versions { list-style: none; padding: 0; margin: 6px 0 0; display: grid; gap: 6px; }
.attribution-reasons li, .attribution-versions li { display: grid; gap: 3px; padding: 8px 10px; border-bottom: 1px solid var(--line); font-size: 12px; }
.attribution-reasons small, .attribution-versions small { color: var(--muted); overflow-wrap: anywhere; }
.attribution-meta { overflow-wrap: anywhere; }
.attribution-pending { margin-top: 14px; }
@media(max-width:850px) { .reconciliation-grid { grid-template-columns: repeat(3,minmax(0,1fr)); } }
@media(max-width:650px) { .income-values, .transfer-values { grid-template-columns: repeat(2,minmax(0,1fr)); } .income-heading { flex-wrap: wrap; } }
</style>
