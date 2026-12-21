<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { authSession } from '../utils/authSession'
import { orderStatusLabel } from '../utils/phaseOne'
import { createAccountDeskController } from '../utils/accountDeskController'
import QuantIncomePanel from './QuantIncomePanel.vue'
import QuantCostAnalysisPanel from './QuantCostAnalysisPanel.vue'
import QuantEquityHistoryPanel from './QuantEquityHistoryPanel.vue'
import QuantCapitalEfficiencyPanel from './QuantCapitalEfficiencyPanel.vue'

defineProps({ income:Boolean })
const route = useRoute()
const operator = computed(() => authSession.value.user?.canTrade === true && !authSession.value.user?.readOnly)
const environments = computed(() => operator.value
  ? { demo:'OKX 模拟盘', real:'OKX 实盘 · 真钱' } : { demo:'OKX 模拟盘' })
const env = computed(() => typeof route.query.env === 'string' && Object.hasOwn(environments.value,route.query.env)
  ? route.query.env : 'demo')
const snapshot = ref(null)
const failure = ref('')
const loading = ref(false)
const amount = n => Number.isFinite(n) ? n.toLocaleString('zh-CN',{ maximumFractionDigits:6 }) : '—'
const stamp = t => {
  const value = typeof t === 'number' ? t : Date.parse(t)
  return Number.isFinite(value) ? new Date(value).toLocaleString('zh-CN',{ timeZone:'Asia/Shanghai',hour12:false }) : '未知'
}
const demoBudget = computed(() => {
  const a = snapshot.value?.account
  if (!a?.valuationComplete || ![a.equity,a.available].every(Number.isFinite)) return null
  return Math.max(0,Math.min(200,a.equity,a.available))
})
const positions = computed(() => snapshot.value?.positions.filter(p => Number(p.volume) !== 0) ?? [])
const pending = computed(() => snapshot.value?.pending.filter(o => o.status !== 'NEEDS_RECONCILIATION') ?? [])
const needsReconciliation = computed(() => snapshot.value?.pending.filter(o => o.status === 'NEEDS_RECONCILIATION') ?? [])
const truncationNote = computed(() => {
  if (!snapshot.value?.possiblyTruncated) return ''
  const ranges = []
  if (snapshot.value.pendingLimitReached) ranges.push('活动委托列表可能超过 100 条')
  if (snapshot.value.historyLimitReached) ranges.push('历史委托列表可能超过 100 条')
  const scope = ranges.length ? ranges.join('、') : '订单快照可能截断'
  return `${scope}；剩余委托未显示，不能视为空委托。`
})
const activeOrderCount = computed(() => pending.value.length + needsReconciliation.value.length)
const requestId = ref(0)
const identity = computed(() => [authSession.value.user?.accountId,env.value].join(':'))
const controller = createAccountDeskController({
  getSession: () => authSession.value,
  onChange(state) {
    snapshot.value = state.snapshot
    failure.value = state.failure
    loading.value = state.loading
  },
})
watch([
  env,
  () => authSession.value.user?.accountId,
  () => authSession.value.user?.canTrade,
  () => authSession.value.user?.canTradeDemo,
  () => authSession.value.user?.readOnly,
  requestId,
], ([mode]) => {
  void controller.load(mode === 'real' ? 'REAL' : 'DEMO')
},{ immediate:true })
onBeforeUnmount(() => controller.dispose())
</script>
<template>
  <div class="account-desk" :class="{money:env==='real'}">
    <div class="desk-tabs" role="group" aria-label="查看账户">
      <RouterLink v-for="(label,key) in environments" :key="key" :to="{path:route.path,query:{...route.query,env:key}}"
        :aria-current="env===key?'true':undefined" :class="{cash:key==='real'}">{{label}}</RouterLink>
      <RouterLink v-if="!income" class="next" :to="{name:'income',query:{env}}">收益分析 ↗</RouterLink>
      <RouterLink v-else class="next" :to="{name:env==='real'?'quant-real':'quant-strategies'}">自动交易 ↗</RouterLink>
    </div>
    <div class="panel exchange">
      <div class="status"><b>{{ environments[env] }} · 只读</b>
        <span role="status">{{ failure || (snapshot ? stamp(snapshot.at)+' 北京时间' : loading ? '正在读取账户…' : '等待账户同步…') }}</span>
        <button type="button" class="text-action" @click="requestId++">刷新</button>
      </div>
      <template v-if="snapshot">
        <dl>
          <div><dt>权益 · USDT</dt><dd>{{snapshot.account.valuationComplete ? amount(snapshot.account.equity) : '待核对'}}</dd></div>
          <div><dt>可用资金</dt><dd>{{amount(snapshot.account.available)}}</dd></div>
          <div><dt>浮动盈亏</dt><dd>{{amount(snapshot.account.unrealizedPnl)}}</dd></div>
          <div><dt>冻结资金</dt><dd>{{amount(snapshot.account.frozen)}}</dd></div>
        </dl>
        <p v-if="env==='demo'" class="budget">模拟研究预算上限 200 USDT · 受当前权益和可用资金限制，参考上限 {{amount(demoBudget)}} USDT。下单前还需核对持仓、挂单和风险。</p>
        <p v-if="truncationNote" class="notice" role="status">{{truncationNote}}</p>
        <p v-if="!income && !positions.length && !activeOrderCount && !snapshot.possiblyTruncated" class="empty" role="status">当前无持仓、无活动委托。</p>
        <p v-else-if="!income && !positions.length && !activeOrderCount" class="notice" role="status">当前可见快照无持仓、无活动委托；但快照已截断，不能确认账户为空。</p>
        <details v-if="!income && (positions.length || activeOrderCount)" open>
          <summary>当前持仓 {{positions.length}}　活动委托 {{pending.length}}　待核对 {{needsReconciliation.length}}{{snapshot.possiblyTruncated?'+（快照可能截断）':''}}</summary>
          <article v-for="p in positions" :key="[p.instId,p.posSide,p.marginMode].join('/')" class="record">
            <div><b>{{p.instId}} · {{p.posSide==='short'||p.volume<0?'空':'多'}}</b><span class="tag">{{p.marginMode || '逐仓'}}</span></div>
            <small>数量 {{amount(Math.abs(p.volume))}} 张 · 均价 {{amount(p.averagePrice)}} · 浮盈亏 {{amount(p.unrealizedPnl)}} · 更新时间 {{stamp(p.quoteTime)}}</small>
          </article>
          <article v-for="o in pending" :key="`${o.instId}:${o.orderId}`" class="record">
            <div><b>{{o.instId}} · {{o.direction==='LONG'?'买':'卖'}} {{o.reduceOnly?'只减仓':''}}</b><span class="tag" :class="o.status">{{orderStatusLabel(o.status)}}</span></div>
            <small>订单 {{o.orderId || '未知'}} · {{o.type==='MARKET'?'市价':'限价'}} · 委托价 {{amount(o.price)}} · 成交均价 {{amount(o.averageFillPrice)}}</small>
            <small>已成交 {{amount(o.traded)}} / {{amount(o.volume)}} 张 · 更新时间 {{stamp(o.updatedAt)}}</small>
          </article>
          <article v-for="o in needsReconciliation" :key="`reconcile-${o.instId}:${o.orderId}`" class="record" role="status">
            <div><b>{{o.instId}} · 状态待核对，不能当作已成交或空委托</b><span class="tag NEEDS_RECONCILIATION">{{orderStatusLabel(o.status)}}</span></div>
            <small>订单 {{o.orderId || '未知'}} · 买卖 {{o.direction==='LONG'?'买':o.direction==='SHORT'?'卖':'未知'}} · 更新时间 {{stamp(o.updatedAt)}}</small>
            <small v-if="o.conflictReason">冲突原因 {{o.conflictReason}} · 请以交易所原始记录核对</small>
          </article>
          <RouterLink :to="env==='real'?'/quant-real':'/quant-strategies'">查看策略、对账与平仓 →</RouterLink>
        </details>
      </template>
    </div>
    <QuantIncomePanel v-if="income || snapshot" :key="identity" :real="env==='real'" connected :compact="!income" :reload-token="requestId" />
    <QuantCostAnalysisPanel v-if="income" :key="identity" :real="env==='real'" :connected="!!snapshot" :reload-token="requestId" />
    <QuantEquityHistoryPanel v-if="income" :key="identity" :real="env==='real'" :connected="!!snapshot" :reload-token="requestId" />
    <QuantCapitalEfficiencyPanel v-if="income && route.query.capital !== 'off'" :key="identity" :real="env==='real'" :connected="!!snapshot" :reload-token="requestId" />
  </div>
</template>
<style scoped>
.account-desk{min-width:0;margin-bottom:18px;font-variant-numeric:tabular-nums}
.desk-tabs,.status{display:flex;align-items:center;gap:8px;flex-wrap:wrap;font-size:13px}
.desk-tabs{margin-bottom:10px}.desk-tabs a{padding:7px 10px;border-radius:4px;color:var(--muted)}
.desk-tabs .cash,.money .status b{color:var(--red)}
.desk-tabs a[aria-current]{background:var(--console);color:white}
.desk-tabs .cash[aria-current]{background:var(--red)}
.desk-tabs .next,.status button{margin-left:auto;color:var(--accent)}
.exchange{padding:16px;margin-bottom:12px}.money .exchange{border-left:4px solid var(--red)}
.status span,dt{font-size:12px;color:var(--muted)}
dl{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:12px}
dd{margin:4px 0 0;font:600 19px var(--mono);overflow-wrap:anywhere}
details{border-top:1px solid var(--line);padding-top:10px;font-size:13px}
.budget{color:var(--muted);font-size:12px}summary{cursor:pointer}details a{display:inline-block;color:var(--accent);margin-top:8px}
.notice{margin:8px 0;color:var(--red);font-size:12px}
.empty{margin:8px 0;color:var(--muted)}
.record{display:grid;gap:3px;padding:9px 0;border-bottom:1px solid var(--line)}
.record:last-of-type{border-bottom:0}.record>div{display:flex;gap:8px;align-items:center;flex-wrap:wrap}
.record small{color:var(--muted);font-size:12px}.tag{padding:1px 6px;border:1px solid var(--line);border-radius:4px;color:var(--muted);font-size:11px}
.tag.PARTTRADED{border-color:var(--accent);color:var(--accent)}.tag.CANCELLED,.tag.DOWN{color:var(--red)}
.tag.NEEDS_RECONCILIATION{border-color:var(--red);color:var(--red)}
@media(max-width:620px){dl{grid-template-columns:1fr 1fr}.desk-tabs{gap:2px}.desk-tabs a{font-size:12px;padding:6px}.desk-tabs .next{margin-left:0}.exchange{padding:10px}.status{gap:4px;font-size:12px}.status span{font-size:11px}.status button{padding:0}}
</style>
