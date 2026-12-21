<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import api from '../utils/api'
import { paperAccountHeaders } from '../utils/paperAccount'
import { isEvidence, safetyOrderStatusLabels } from '../utils/phaseThree'

const props = defineProps({
  real: Boolean,
  canOperate: Boolean,
  sessionId: { type: String, required: true },
  refreshToken: { type: Number, default: 0 },
})
const base = computed(() => props.real ? '/quant/real' : '/quant/live')
const evidence = ref(null)
const loading = ref(false)
const error = ref('')
let controller
let disposed = false

const stamp = value => {
  const time = typeof value === 'number' ? value : Date.parse(value)
  return Number.isFinite(time)
    ? new Date(time).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false })
    : '未知'
}
const number = (value, digits = 8) => value === null || value === undefined || !Number.isFinite(Number(value))
  ? '未知'
  : Number(value).toLocaleString('en-US', { maximumFractionDigits: digits })
const billRows = computed(() => {
  const bills = evidence.value?.bills || {}
  const account = bills.account && typeof bills.account === 'object' ? bills.account : bills
  return ['asOf', 'complete', 'billCount', 'netRealizedPnl', 'grossRealizedPnl', 'tradingFees', 'fundingPnl']
    .filter(key => Object.hasOwn(account, key))
    .map(key => [key, account[key]])
})
const orderRows = computed(() => evidence.value?.orders || [])
const evidenceLabel = computed(() => !evidence.value ? '未知' : evidence.value.evidenceComplete ? '已具备' : '待补齐')
const cycleLabel = computed(() => !evidence.value ? '未知' : evidence.value.cycleComplete ? '已闭环' : '待闭环')
const fundingSummary = computed(() => {
  const funding = evidence.value?.funding || {}
  if (funding.status === 'NONE_OCCURRED') {
    return { tone: 'ready', label: '明确未发生', detail: `0 笔 / 0 USDT` }
  }
  if (funding.status === 'ATTRIBUTED') {
    return {
      tone: 'ready',
      label: '已归属',
      detail: `${funding.billCount ?? '未知'} 笔 / ${number(funding.pnl)} USDT`,
    }
  }
  return { tone: 'pending', label: '缺失', detail: '账单未完整或无法归属，不能当作 0' }
})
const evidenceIdRows = computed(() => {
  const ids = evidence.value?.evidenceIds || {}
  return [
    ['请求标识', ids.requestIds],
    ['交易所委托号', ids.orderIds],
    ['逐笔成交号', ids.tradeIds],
    ['账单号', ids.billIds],
    ['退出成交号', ids.exitTradeIds],
    ['资金费账单号', ids.fundingBillIds],
  ].filter(([, values]) => Array.isArray(values) && values.length)
})

async function load() {
  if (!props.canOperate || disposed || !props.sessionId) return
  controller?.abort()
  controller = new AbortController()
  const { signal } = controller
  loading.value = true
  error.value = ''
  evidence.value = null
  try {
    const { data } = await api.get(`${base.value}/sessions/${encodeURIComponent(props.sessionId)}/evidence`, {
      headers: paperAccountHeaders(), signal, timeout: 30000,
    })
    if (!isEvidence(data, props.real, props.sessionId)) throw new Error('执行证据响应不完整')
    evidence.value = data
  } catch (problem) {
    if (!signal.aborted) {
      evidence.value = null
      error.value = problem.response?.data?.detail || problem.response?.data?.message || '执行证据暂不可用，旧证据已清除。'
    }
  } finally {
    if (!signal.aborted) loading.value = false
  }
}

watch(() => props.sessionId, () => { void load() })
watch(() => props.canOperate, allowed => {
  if (!allowed) {
    controller?.abort()
    evidence.value = null
    error.value = ''
  } else void load()
})
watch(() => props.refreshToken, () => { void load() })
onMounted(() => { void load() })
onBeforeUnmount(() => {
  disposed = true
  controller?.abort()
})
</script>

<template>
  <details class="panel evidence" open>
    <summary>执行证据链 <small>{{ real ? 'OKX 实盘 · 真钱' : 'OKX 模拟盘' }} · 请求 → 委托 → 成交 → 持仓 → 退出 → 账单</small></summary>
    <div class="evidence-head">
      <div class="state-row">
        <span :class="['state', evidence?.evidenceComplete ? 'ready' : 'pending']">已具备证据：<b>{{ evidenceLabel }}</b></span>
        <span :class="['state', evidence?.cycleComplete ? 'ready' : 'pending']">完整开平仓闭环：<b>{{ cycleLabel }}</b></span>
      </div>
      <button type="button" class="outline-action" :disabled="loading" @click.prevent="load">{{ loading ? '读取中…' : '刷新证据' }}</button>
    </div>
    <p v-if="error" class="negative" role="alert">{{ error }}</p>
    <p v-else-if="!evidence && !loading" class="unknown">证据状态未知，不能据此认定已有成交或盈利。</p>
    <template v-else-if="evidence">
      <p>{{ evidence.environment }} · 账户 {{ evidence.accountId }} · 会话 {{ evidence.session.sessionId }} · {{ evidence.session.instId }} · {{ evidence.session.bar }} · {{ evidence.session.status }} · {{ stamp(evidence.session.updatedAt) }}</p>
      <p v-if="evidence.identity?.mismatches?.length" class="negative">{{ evidence.identity.mismatches.map(item => `${item.code} (${item.detail})`).join('；') }}</p>
      <div class="evidence-grid">
        <span>请求标识 <b>{{ evidence.requestIds.length }}</b></span>
        <span>委托 <b>{{ evidence.orders.length }}</b></span>
        <span>成交 <b>{{ evidence.trades.length }}</b></span>
        <span>退出委托 <b>{{ evidence.exitOrders.length }}</b></span>
        <span>持仓证据 <b>{{ evidence.positions.length }}</b></span>
        <span>账单完整 <b>{{ evidence.bills.complete === true ? '是' : evidence.bills.complete === false ? '否' : '未知' }}</b></span>
      </div>
      <p>归属剩余 {{ number(evidence.positionCheck?.attributedRemainingContracts) }} 张 · 仓位核对 {{ evidence.positionCheck?.reconciled ? '已核对' : '待核对' }} · 交易所净仓 {{ number(evidence.positionCheck?.exchangeNetContracts) }} 张</p>
      <div v-if="evidence.missing?.length" class="missing" role="status"><b>证据缺口</b><ul><li v-for="item in evidence.missing" :key="item">{{ item }}</li></ul></div>
      <div v-if="evidence.closure?.pending?.length" class="missing" role="status"><b>待闭环项</b><ul><li v-for="item in evidence.closure.pending" :key="item">{{ item }}</li></ul></div>
      <h4>请求与交易所编号</h4>
      <div v-if="evidenceIdRows.length" class="id-groups">
        <div v-for="[label, ids] in evidenceIdRows" :key="label" class="id-list"><b>{{ label }}</b><code v-for="id in ids" :key="id">{{ id }}</code></div>
      </div>
      <p v-else>尚无请求标识。</p>
      <h4>委托与退出委托</h4>
      <div v-if="orderRows.length" class="table-wrap"><table>
        <thead><tr><th>类型</th><th>请求号</th><th>交易所单号</th><th>方向</th><th>状态</th><th>数量 / 成交</th><th>匹配成交号</th><th>更新时间</th></tr></thead>
        <tbody><tr v-for="order in orderRows" :key="`${order.clientOrderId}:${order.orderId || order.exchangeOrderId || ''}`">
          <td>{{ order.reduceOnly || order.offset === 'CLOSE' ? '退出 / 只减仓' : '策略委托' }}</td><td><code>{{ order.clientOrderId || '未知' }}</code></td>
          <td><code>{{ order.orderId || order.exchangeOrderId || '未返回' }}</code></td><td>{{ order.direction === 'LONG' ? '买入' : order.direction === 'SHORT' ? '卖出' : '未知' }}</td>
          <td>{{ safetyOrderStatusLabels[order.status] || order.status || '未知' }}</td><td>{{ number(order.volume) }} / {{ number(order.traded) }}</td>
          <td><code v-for="id in order.tradeIds || []" :key="id">{{ id }}</code><span v-if="!order.tradeIds?.length">无</span></td><td>{{ stamp(order.updatedAt) }}</td>
        </tr></tbody>
      </table></div><p v-else>尚无委托证据。</p>
      <h4>成交与持仓</h4>
      <p>成交 {{ evidence.trades.length }} 笔<template v-if="evidence.trades.length">：{{ evidence.trades.map(trade => `${trade.tradeId} · 订单 ${trade.orderId || trade.clientOrderId || '未知'} · 账单 ${trade.billId || '缺失'} · ${number(trade.volume)} 张 · ${stamp(trade.datetime)}`).join('；') }}</template></p>
      <p>同合约账户持仓 {{ evidence.positions.length }} 条<template v-if="evidence.positions.length">：{{ evidence.positions.map(position => `${position.instId} · ${number(position.volume)} 张 · 均价 ${number(position.averagePrice)} · 浮盈亏 ${number(position.unrealizedPnl)}`).join('；') }}</template></p>
      <h4>账单与收益核对</h4>
      <p class="funding" :class="fundingSummary.tone">资金费：{{ fundingSummary.label }} · {{ fundingSummary.detail }}</p>
      <dl v-if="billRows.length"><template v-for="[key, value] in billRows" :key="key"><dt>{{ key }}</dt><dd>{{ typeof value === 'boolean' ? value ? '是' : '否' : typeof value === 'number' ? number(value) : String(value ?? '未知') }}</dd></template></dl>
      <p v-else>账单汇总未返回，不能确认已实现收益。</p>
      <p v-if="evidence.bills.strategy" class="strategy-bill">策略归因：成交账单 {{ evidence.bills.strategy.tradeBillCount ?? '未知' }} · 已实现净收益 {{ number(evidence.bills.strategy.netRealizedPnl) }} USDT · 对账 {{ evidence.bills.strategy.reconciled === true ? '已核对' : '待核对' }}</p>
    </template>
  </details>
</template>

<style scoped>
.evidence{padding:14px 18px;min-width:0;margin-top:14px}
summary{cursor:pointer;font-size:13px;font-weight:600}summary small{margin-left:8px;font-size:11px;font-weight:400;color:var(--muted)}
.evidence-head{display:flex;align-items:center;justify-content:space-between;gap:10px;margin-top:12px}.state-row{display:flex;align-items:center;gap:7px;flex-wrap:wrap}.state{padding:5px 8px;border:1px solid var(--line);border-radius:999px;font-size:10px}.state.ready{color:var(--green);border-color:currentColor}.state.pending{color:#9a6a18;border-color:currentColor}.state b{font-size:10px}
.evidence p,.evidence li,.evidence small{font-size:11px;line-height:1.7;color:var(--muted)}.negative{color:var(--red)}.unknown{padding:9px;border:1px dashed var(--line);border-radius:5px}
.evidence-grid{display:grid;grid-template-columns:repeat(6,minmax(0,1fr));gap:7px;margin:10px 0}.evidence-grid span{display:grid;gap:3px;padding:8px;border:1px solid var(--line);border-radius:5px;font-size:10px;color:var(--muted)}.evidence-grid b{font:600 12px var(--mono);color:var(--ink)}
.missing{padding:9px;border:1px solid #d6b46e;border-radius:5px;background:#fff8e7}.missing ul{margin:4px 0 0;padding-left:17px}
h4{margin:12px 0 5px;font-size:12px}.id-groups{display:grid;gap:6px}.id-list{display:flex;gap:5px;align-items:center;flex-wrap:wrap}.id-list b{font-size:10px;color:var(--muted)}.id-list code{padding:3px 5px;border-radius:3px;background:var(--paper);font-size:10px;overflow-wrap:anywhere}
.table-wrap{max-width:100%;overflow-x:auto}table{width:100%;min-width:980px;border-collapse:collapse;font-size:10px}th,td{padding:7px;border-bottom:1px solid var(--line);text-align:left}th{color:var(--muted);background:var(--paper)}td code{display:inline-block;margin:1px 3px 1px 0}
dl{display:grid;grid-template-columns:auto 1fr;gap:5px 12px;margin:0}dt{color:var(--muted);font-size:11px}dd{margin:0;text-align:right;font:11px var(--mono)}.strategy-bill{padding:8px;background:var(--paper);border-radius:5px}
.funding{padding:8px;border-radius:5px;background:var(--paper)}.funding.pending{color:#9a6a18}.funding.ready{color:var(--green)}
@media(max-width:900px){.evidence-grid{grid-template-columns:repeat(3,minmax(0,1fr))}}
@media(max-width:560px){.evidence-grid{grid-template-columns:repeat(2,minmax(0,1fr))}dl{grid-template-columns:1fr}dd{text-align:left}}
</style>
