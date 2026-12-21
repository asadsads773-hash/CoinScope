<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { authSession } from '../utils/authSession'
import {
  QuantTransportError,
  createQuantRequestClient,
  createQuantScope,
} from '../utils/quantRequest'
import { createTradeCostPanelController } from '../utils/tradeCostPanel'
import type { TradeCostPanelController } from '../utils/tradeCostPanel'
import { tradeCostFormulas } from '../utils/tradeCosts'
import type {
  TradeCostFormulas,
  TradeCostItem,
  TradeCostPanelReport,
  TradingEnvironment,
} from '../types/income'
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
const report = ref<TradeCostPanelReport | null>(null)
const selectedIndex = ref<number>(-1)
const error = ref<string>('')
const loading = ref<boolean>(false)
const currentSession = (): AuthSnapshot => authSession.value as unknown as AuthSnapshot
const controller: TradeCostPanelController = createTradeCostPanelController({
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
    selectedIndex.value = state.selectedIndex
    error.value = state.error
    loading.value = state.loading
  },
})

const items = computed<TradeCostItem[]>(() => (
  report.value?.complete ? report.value.items : []
))
const selected = computed<TradeCostItem | null>(() => {
  if (!items.value.length) return null
  return items.value[selectedIndex.value] ?? items.value[0] ?? null
})
const metrics = computed<TradeCostFormulas | null>(() => (
  tradeCostFormulas(selected.value)
))
const unavailableReason = computed<string>(() => selected.value?.estimateUnavailableReason
  || selected.value?.reference?.reason || '')

const reasonLabels: Record<string, string> = {
  FILL_NOT_MATCHED: '未匹配到唯一成交历史',
  FILL_ALREADY_ALLOCATED: '该成交已分配给同一订单的另一笔账单，本账单不再估算',
  FILL_ASSIGNMENT_AMBIGUOUS: '同一订单存在多笔候选成交，归属不唯一，不估算',
  FILL_BILL_MISMATCH: '成交与账单对账不一致',
  EXECUTION_DETAIL_INVALID: '成交价格或数量无效',
  CONTRACT_SPEC_UNAVAILABLE: '缺少合约规格，无法换算基础数量',
  SIDE_UNKNOWN: '买卖方向未知',
  SIDE_CONFLICT: '账单事件、订单意图与成交方向不一致',
  POSITION_EFFECT_UNKNOWN: '开平含义无法确认',
  POSITION_EFFECT_CONFLICT: '账单事件与订单意图的开平含义不一致',
  ORDER_INTENT_NOT_FOUND: '未找到持久化订单意图',
  QUOTE_NOT_RECORDED: '未持久化到达到盘口，不回退当前行情',
  PASSIVE_ORDER_PLACEMENT_ONLY: '被动挂单不估算，不回退当前行情',
  EXECUTION_POLICY_UNKNOWN: '非 FOK 入场或 IOC 退出策略，不估算',
  REFERENCE_OUTSIDE_EXECUTION_WINDOW: '参考盘口超出 65 秒执行窗口',
}
const reasonName = (value: string): string => reasonLabels[value]
  || (value ? '服务返回的估算不可用原因' : '服务未提供具体原因')
const finite = (value: unknown): value is number => (
  typeof value === 'number' && Number.isFinite(value)
)
const number = (value: unknown, digits = 8): string => {
  if (!finite(value)) return '—'
  const normalized = Object.is(value, -0) ? 0 : value
  return normalized.toLocaleString('en-US', { maximumFractionDigits: digits })
}
const signed = (value: unknown, digits = 8): string => {
  if (!finite(value)) return '—'
  return `${value > 0 ? '+' : ''}${number(value, digits)}`
}
const stamp = (value: number | string | null | undefined): string => {
  const parsed = typeof value === 'number'
    ? value
    : typeof value === 'string' ? Date.parse(value) : Number.NaN
  return Number.isFinite(parsed)
    ? new Date(parsed).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false })
    : '未知'
}
const sideLabel = (value: TradeCostItem['side']): string => (
  value === 'BUY' ? '买入' : value === 'SELL' ? '卖出' : '方向未知'
)
const effectLabel = (value: TradeCostItem['positionEffect']): string => (
  value === 'OPEN' ? '开仓' : value === 'CLOSE' ? '平仓' : '方向未知'
)
const matchLabel = (value: boolean | null): string => (
  value === true ? '一致' : value === false ? '不一致' : '未提供'
)
const reconciledLabel = (value: boolean): string => value === true ? '已核对' : '待核对'
const itemLabel = (item: TradeCostItem, index: number): string => (
  `${index + 1}. ${item.instId} · ${sideLabel(item.side)} · ${stamp(item.billTs)} · 账单 ${item.billId}${item.estimated ? ' · 可估算' : ' · 估算不可用'}`
)

function selectItem(index: number): void {
  if (!Number.isInteger(index) || index < 0 || index >= items.value.length) return
  selectedIndex.value = index
}

function selectFromEvent(event: Event): void {
  const target = event.target
  if (target instanceof HTMLSelectElement) selectItem(Number(target.value))
}

async function load(): Promise<void> {
  const environment: TradingEnvironment = props.real ? 'REAL' : 'DEMO'
  await controller.load({ environment, connected: props.connected })
}

watch([
  () => props.connected,
  () => props.real,
  () => currentSession().user?.accountId,
  () => currentSession().user?.canTrade,
  () => currentSession().user?.canTradeDemo,
  () => currentSession().user?.readOnly,
], () => {
  void load()
}, { immediate: true })
watch(() => props.reloadToken, value => {
  if (value > 0) void load()
})
onBeforeUnmount(() => {
  controller.dispose()
})
</script>

<template>
  <section class="panel trade-costs" aria-label="交易成本分析">
    <div class="cost-heading">
      <div>
        <h2>交易成本 <small>近7天 · {{ real ? 'OKX 实盘' : 'OKX 模拟盘' }} · USDT</small></h2>
        <p v-if="report?.asOf">范围 {{ report.scope || 'TRADE_COST_7D' }} · 起始 {{ stamp(report.from) }} · 截止 {{ stamp(report.asOf) }}</p>
      </div>
      <button type="button" class="text-action" :disabled="loading || !connected" @click="load">
        {{ loading ? '读取中…' : '刷新交易成本' }}
      </button>
    </div>

    <p v-if="!connected" role="status">连接{{ real ? '实盘' : '模拟盘' }}账户后显示交易成本分析。</p>
    <p v-else-if="error" class="negative" role="alert">{{ error }}</p>
    <p v-else-if="loading && !report" role="status">正在读取账单与成交历史…</p>

    <template v-else-if="report?.complete">
      <p class="treatment-note">估算只分析，不再次扣减实际净额；资金费不分配到单笔成交</p>
      <div class="audit-grid" aria-label="审计计数">
        <div><span>成交账单</span><strong>{{ report.tradeBillCount }}</strong></div>
        <div><span>窗口成交</span><strong>{{ report.fillCount }}</strong></div>
        <div><span>返回条目</span><strong>{{ report.itemCount }}</strong></div>
        <div><span>匹配成交</span><strong>{{ report.matchedFillCount }}</strong></div>
        <div><span>可估算条目</span><strong>{{ report.estimatedCount }}</strong></div>
      </div>
      <p v-if="report.truncated" class="truncated-note">成交账单超过返回上限，明细已截断；成交账单数和窗口成交数按完整窗口保留，返回条目、匹配成交和可估算条目仅统计当前返回明细。</p>

      <template v-if="items.length">
        <label class="selector">
          <span>选择一笔成交</span>
          <select :value="selectedIndex" aria-label="选择成交" @change="selectFromEvent">
            <option v-for="(item, index) in items" :key="item.billId" :value="index">{{ itemLabel(item, index) }}</option>
          </select>
        </label>

        <div v-if="selected" class="cost-columns">
          <section class="actual-column" aria-label="实际账单">
            <h3>实际账单 <small>OKX 已入账金额</small></h3>
            <p class="instrument-line">
              <b>{{ selected.instId }}</b>
              <span>{{ stamp(selected.billTs) }}</span>
              <span>{{ sideLabel(selected.side) }} · {{ effectLabel(selected.positionEffect) }}</span>
            </p>
            <div class="value-grid actual-values">
              <div>
                <span>带符号手续费 feeSigned</span>
                <strong :class="selected.actual.feeSigned < 0 ? 'negative' : selected.actual.feeSigned > 0 ? 'positive' : ''">{{ signed(selected.actual.feeSigned) }} USDT</strong>
              </div>
              <div>
                <span>已实现盈亏 realizedPnl</span>
                <strong :class="selected.actual.realizedPnl < 0 ? 'negative' : selected.actual.realizedPnl > 0 ? 'positive' : ''">{{ signed(selected.actual.realizedPnl) }} USDT</strong>
              </div>
              <div>
                <span>扣费后净额 netAfterFee</span>
                <strong :class="selected.actual.netAfterFee < 0 ? 'negative' : selected.actual.netAfterFee > 0 ? 'positive' : ''">{{ signed(selected.actual.netAfterFee) }} USDT</strong>
              </div>
              <div>
                <span>账单余额变动 balChg</span>
                <strong :class="selected.actual.balanceChange < 0 ? 'negative' : selected.actual.balanceChange > 0 ? 'positive' : ''">{{ signed(selected.actual.balanceChange) }} USDT</strong>
              </div>
            </div>
            <p class="formula-caption">实际净额公式：realizedPnl {{ signed(selected.actual.realizedPnl) }} + feeSigned {{ signed(selected.actual.feeSigned) }} = netAfterFee {{ signed(selected.actual.netAfterFee) }} USDT；估算不参与此式。</p>

            <dl class="identifier-grid" aria-label="账单与成交标识">
              <div><dt>账单标识 billId</dt><dd><code>{{ selected.billId }}</code></dd></div>
              <div><dt>订单标识 orderId</dt><dd><code>{{ selected.orderId || '—' }}</code></dd></div>
              <div><dt>客户端订单 clientOrderId</dt><dd><code>{{ selected.clientOrderId || '—' }}</code></dd></div>
              <div><dt>成交标识 fillId</dt><dd><code>{{ selected.fillId || '—' }}</code></dd></div>
              <div><dt>交易所成交 exchangeTradeId</dt><dd><code>{{ selected.exchangeTradeId || '—' }}</code></dd></div>
            </dl>

            <section v-if="selected.execution" class="execution-block" aria-label="成交执行明细">
              <h4>成交执行明细</h4>
              <div class="detail-grid">
                <div><span>成交价</span><strong>{{ number(selected.execution.price) }}</strong></div>
                <div><span>合约张数</span><strong>{{ number(selected.execution.contracts) }}</strong></div>
                <div><span>合约面值</span><strong>{{ number(selected.execution.contractValue) }}</strong></div>
                <div><span>基础数量</span><strong>{{ number(selected.execution.baseQuantity) }}</strong></div>
                <div><span>名义金额</span><strong>{{ number(selected.execution.notionalUsdt) }} USDT</strong></div>
                <div><span>来源</span><strong>{{ selected.execution.source }}</strong></div>
              </div>
            </section>
            <p v-else class="unavailable-inline">成交执行明细不可用，不据此伪造执行价或数量。</p>

            <section class="reconciliation-block" aria-label="逐笔对账">
              <h4>逐笔对账</h4>
              <div class="detail-grid">
                <div><span>成交匹配</span><strong>{{ matchLabel(selected.reconciliation.fillMatched) }}</strong></div>
                <div><span>账单号匹配</span><strong>{{ matchLabel(selected.reconciliation.billIdMatched) }}</strong></div>
                <div><span>手续费匹配</span><strong>{{ matchLabel(selected.reconciliation.feeMatched) }}</strong></div>
                <div><span>已实现盈亏匹配</span><strong>{{ matchLabel(selected.reconciliation.realizedPnlMatched) }}</strong></div>
                <div><span>价格数量匹配</span><strong>{{ matchLabel(selected.reconciliation.priceQuantityMatched) }}</strong></div>
                <div><span>对账结论</span><strong>{{ reconciledLabel(selected.reconciliation.reconciled) }}</strong></div>
              </div>
            </section>
          </section>

          <section class="estimate-column" aria-label="成本估算分析">
            <h3>成本估算分析 <small>仅分析，不入账</small></h3>
            <p class="estimate-notice">估算只分析，不再次扣减实际净额；资金费不分配到单笔成交</p>

            <template v-if="selected.estimated && selected.reference && selected.execution && metrics">
              <p class="estimate-policy-line">
                基准 {{ selected.estimated.benchmark }} · 符号 {{ selected.estimated.costSign }} ·
                includedInActualNet={{ selected.estimated.includedInActualNet }}（不并入实际净额）
              </p>

              <h4>参考盘口 · 持久化订单意图到达时点</h4>
              <div class="detail-grid reference-grid">
                <div><span>参考来源</span><strong>{{ selected.reference.source }}</strong></div>
                <div><span>用于执行估算</span><strong>{{ selected.reference.usedForExecutionEstimate }} <small>{{ selected.reference.reason || '无阻断原因' }}</small></strong></div>
                <div><span>盘口时间</span><strong>{{ stamp(selected.reference.quoteAt) }} <small>毫秒 {{ selected.reference.quoteAtMillis }}</small></strong></div>
                <div><span>成交滞后</span><strong>{{ signed(selected.reference.quoteLagMillis, 0) }} ms</strong></div>
                <div><span>买一 bid</span><strong>{{ number(selected.reference.bid) }}</strong></div>
                <div><span>卖一 ask</span><strong>{{ number(selected.reference.ask) }}</strong></div>
                <div><span>中价 mid</span><strong>{{ number(selected.reference.mid) }}</strong></div>
                <div><span>对手价 nearTouch</span><strong>{{ number(selected.reference.nearTouch) }}</strong></div>
                <div><span>报价价差</span><strong>{{ number(selected.reference.quotedSpreadPrice) }} <small>{{ signed(selected.reference.quotedSpreadBps) }} bps</small></strong></div>
              </div>

              <h4>服务估算记录</h4>
              <div class="value-grid estimate-values">
                <div>
                  <span>半价差</span>
                  <strong>{{ signed(selected.estimated.halfSpreadBps) }} bps</strong>
                  <small>{{ signed(selected.estimated.halfSpreadUsdt) }} USDT</small>
                </div>
                <div>
                  <span>相对对手价滑点</span>
                  <strong>{{ signed(selected.estimated.slippageBps) }} bps</strong>
                  <small>{{ signed(selected.estimated.slippageUsdt) }} USDT</small>
                </div>
                <div>
                  <span>中价偏差合计</span>
                  <strong>{{ signed(selected.estimated.totalDeviationBps) }} bps</strong>
                  <small>{{ signed(selected.estimated.totalDeviationUsdt) }} USDT</small>
                </div>
              </div>

              <h4>按所选成交复算公式</h4>
              <div class="formula-stack">
                <p><b>基础数量</b> = 合约张数 {{ number(selected.execution.contracts) }} × 合约面值 {{ number(selected.execution.contractValue) }} = {{ number(metrics.baseQuantity) }}。</p>
                <p><b>中价</b> = (买一 {{ number(selected.reference.bid) }} + 卖一 {{ number(selected.reference.ask) }}) ÷ 2 = {{ number(selected.reference.mid) }}；<b>报价价差</b> = 卖一 − 买一 = {{ number(selected.reference.quotedSpreadPrice) }}。</p>
                <p><b>半价差</b> = (卖一 − 买一) ÷ 2 = {{ number(metrics.halfSpreadPrice) }}；半价差基点 = 半价差 ÷ 中价 × 10,000 = {{ signed(metrics.halfSpreadBps) }} bps；半价差金额 = 半价差 × 基础数量 = {{ signed(metrics.halfSpreadUsdt) }} USDT。</p>
                <p v-if="selected.side === 'BUY'"><b>相对对手价滑点</b> = (成交价 {{ number(selected.execution.price) }} − 卖一 {{ number(selected.reference.ask) }}) ÷ 中价 × 10,000 = {{ signed(metrics.slippageBps) }} bps；滑点金额 = 相对对手价价差 × 基础数量 = {{ signed(metrics.slippageUsdt) }} USDT。</p>
                <p v-else><b>相对对手价滑点</b> = (买一 {{ number(selected.reference.bid) }} − 成交价 {{ number(selected.execution.price) }}) ÷ 中价 × 10,000 = {{ signed(metrics.slippageBps) }} bps；滑点金额 = 相对对手价价差 × 基础数量 = {{ signed(metrics.slippageUsdt) }} USDT。</p>
                <p><b>中价偏差</b> = 半价差 {{ number(metrics.halfSpreadPrice) }} + 相对对手价滑点 {{ number(metrics.residualPrice) }} = {{ number(metrics.totalDeviationPrice) }}；中价偏差基点 = 中价偏差 ÷ 中价 × 10,000 = {{ signed(metrics.totalDeviationBps) }} bps；中价偏差金额 = 中价偏差 × 基础数量 = {{ signed(metrics.totalDeviationUsdt) }} USDT。</p>
                <p><b>合计复算</b>：半价差 {{ signed(metrics.halfSpreadBps) }} bps + 滑点 {{ signed(metrics.slippageBps) }} bps = 中价偏差 {{ signed(metrics.totalDeviationBps) }} bps；{{ signed(metrics.halfSpreadUsdt) }} USDT + {{ signed(metrics.slippageUsdt) }} USDT = {{ signed(metrics.totalDeviationUsdt) }} USDT。</p>
              </div>
            </template>

            <div v-else class="unavailable" role="status">
              <h4>估算不可用</h4>
              <p>原因：{{ reasonName(unavailableReason) }}<code v-if="unavailableReason"> {{ unavailableReason }}</code></p>
              <p>不以零值替代，也不回退当前行情或实时盘口。</p>
            </div>
          </section>
        </div>
      </template>
      <p v-else class="empty">近7天窗口内没有成交账单。</p>

      <p v-if="report.message" class="report-message">{{ report.message }}</p>
      <details class="policy-details">
        <summary>估算策略与审计范围</summary>
        <p>成本口径 {{ report.costTreatment }} · 资金费口径 {{ report.fundingTreatment }}。</p>
        <p>估算来源 {{ report.estimatePolicy.source }} · 最大盘口年龄 {{ report.estimatePolicy.maxQuoteAgeMillis }} ms · 即时策略 {{ report.estimatePolicy.immediatePolicies.join(' / ') }} · 被动挂单估算 {{ report.estimatePolicy.passiveOrdersEstimated }} · 符号 {{ report.estimatePolicy.positiveSign }}。</p>
        <p>成交扫描完成 {{ report.fillScanComplete }} · 明细截断 {{ report.truncated }} · 账单指纹 <code>{{ report.billSetDigest }}</code> · 成交指纹 <code>{{ report.fillSetDigest }}</code>。</p>
      </details>
    </template>

    <section v-else-if="report && !report.complete" class="incomplete-audit" aria-label="不完整审计范围">
      <h3>交易成本待核对</h3>
      <p>{{ report.message }}</p>
      <p>金额保持隐藏，待账单与成交历史完整读取并核对后显示。</p>
      <div v-if="report.audit" class="audit-grid">
        <div><span>成交账单</span><strong>{{ report.audit.tradeBillCount ?? '未知' }}</strong></div>
        <div><span>窗口成交</span><strong>{{ report.audit.fillCount ?? '未知' }}</strong></div>
        <div><span>返回条目</span><strong>{{ report.audit.itemCount ?? '未知' }}</strong></div>
        <div><span>匹配成交</span><strong>{{ report.audit.matchedFillCount ?? '未知' }}</strong></div>
        <div><span>可估算条目</span><strong>{{ report.audit.estimatedCount ?? '未知' }}</strong></div>
      </div>
      <p v-if="report.audit">成交扫描完成 {{ report.audit.fillScanComplete ?? '未知' }} · 明细截断 {{ report.audit.truncated ?? '未知' }}。</p>
      <p v-if="report.audit?.billSetDigest">账单指纹 <code>{{ report.audit.billSetDigest }}</code></p>
      <p v-if="report.audit?.fillSetDigest">成交指纹 <code>{{ report.audit.fillSetDigest }}</code></p>
    </section>
  </section>
</template>

<style scoped>
.trade-costs { padding: 22px; margin-bottom: 22px; }
.cost-heading { display: flex; align-items: start; justify-content: space-between; gap: 18px; }
h2 { margin: 0 0 8px; font-size: 18px; }
h2 small, h3 small { color: var(--muted); font-size: 12px; font-weight: 400; }
h3 { margin: 0 0 12px; font-size: 15px; }
h4 { margin: 16px 0 8px; font-size: 13px; }
p { margin: 8px 0 0; color: var(--muted); font-size: 12px; line-height: 1.7; }
.treatment-note, .estimate-notice { border-left: 3px solid var(--accent); background: var(--accent-soft); color: var(--accent); padding: 8px 12px; }
.audit-grid { display: grid; grid-template-columns: repeat(5, minmax(0, 1fr)); gap: 10px; margin-top: 14px; }
.audit-grid span, .value-grid span, .detail-grid span, dt { display: block; color: var(--muted); font-size: 11px; }
.audit-grid strong { display: block; margin-top: 4px; font: 600 17px var(--mono); }
.truncated-note { color: var(--red); }
.selector { display: flex; align-items: center; gap: 10px; margin-top: 16px; font-size: 12px; color: var(--muted); }
.selector select { flex: 1; min-width: 0; background: var(--surface); color: inherit; border: 1px solid var(--line); border-radius: 4px; padding: 8px 10px; }
.cost-columns { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 16px; align-items: start; margin-top: 14px; }
.actual-column, .estimate-column { min-width: 0; padding: 16px; border: 1px solid var(--line); border-radius: 6px; background: var(--surface); }
.actual-column { border-top: 3px solid var(--accent); }
.estimate-column { border-top: 3px solid var(--console); }
.instrument-line { display: flex; flex-wrap: wrap; gap: 8px 12px; margin-top: 0; color: var(--muted); }
.instrument-line b { color: var(--text, inherit); }
.value-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; margin-top: 12px; }
.value-grid strong { display: block; margin-top: 5px; font: 600 16px var(--mono); overflow-wrap: anywhere; }
.value-grid small { display: block; margin-top: 3px; color: var(--muted); font: 12px var(--mono); }
.estimate-values { grid-template-columns: repeat(3, minmax(0, 1fr)); }
.formula-caption { margin-top: 12px; }
.identifier-grid, .detail-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; margin: 12px 0 0; }
.identifier-grid div, .detail-grid div { min-width: 0; padding: 8px; border: 1px solid var(--line); border-radius: 4px; }
dd { margin: 4px 0 0; overflow-wrap: anywhere; }
dd code, .detail-grid small { font-size: 11px; color: var(--muted); overflow-wrap: anywhere; }
.detail-grid strong { display: block; margin-top: 4px; font: 600 13px var(--mono); overflow-wrap: anywhere; }
.detail-grid small { display: inline; font-weight: 400; }
.estimate-policy-line { color: var(--muted); overflow-wrap: anywhere; }
.formula-stack { display: grid; gap: 8px; margin-top: 8px; }
.formula-stack p { margin: 0; padding: 8px 10px; background: var(--paper); border-radius: 4px; color: var(--ink); overflow-wrap: anywhere; }
.formula-stack b { color: var(--accent); }
.unavailable { margin-top: 12px; padding: 14px; border: 1px dashed var(--line); border-radius: 4px; }
.unavailable h4 { margin: 0; color: var(--red); }
.unavailable code { overflow-wrap: anywhere; }
.unavailable-inline, .empty { padding: 10px 0; }
.reconciliation-block, .execution-block { border-top: 1px solid var(--line); margin-top: 14px; padding-top: 2px; }
.positive { color: var(--green); }
.negative { color: var(--red); }
.policy-details { margin-top: 14px; }
.policy-details summary { cursor: pointer; font-size: 12px; }
.policy-details code { overflow-wrap: anywhere; }
.incomplete-audit { margin-top: 14px; padding: 14px; border: 1px dashed var(--line); border-radius: 6px; }
.report-message { padding-top: 8px; border-top: 1px solid var(--line); }
@media(max-width: 960px) { .cost-columns { grid-template-columns: 1fr; } }
@media(max-width: 650px) {
  .trade-costs { padding: 14px; }
  .cost-heading { flex-wrap: wrap; }
  .audit-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .estimate-values, .identifier-grid, .detail-grid { grid-template-columns: 1fr; }
  .selector { align-items: stretch; flex-direction: column; }
}
</style>
