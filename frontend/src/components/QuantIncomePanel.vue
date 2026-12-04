<script setup>
import { ref, watch, onBeforeUnmount } from 'vue'
import api from '../utils/api'
const props = defineProps({ connected: Boolean, real: Boolean })
const income = ref(null)
const strategyIncome = ref(null)
const error = ref('')
const loading = ref(false)
let timer, controller, generation = 0, disposed = false
const signed = value => value == null ? '—' : `${Number(value) > 0 ? '+' : ''}${Number(value).toLocaleString('en-US', { maximumFractionDigits: 8 })}`
async function load() {
  clearTimeout(timer)
  controller?.abort()
  const current = ++generation
  if (!props.connected || disposed) { income.value = null; strategyIncome.value = null; error.value = ''; loading.value = false; return }
  controller = new AbortController(); loading.value = true
  const venue = props.real ? 'REAL' : 'DEMO'
  const path = props.real ? '/quant/real' : '/quant/live'
  try {
    const options = { signal: controller.signal, timeout: 45000 }
    const [account, strategies] = await Promise.allSettled([
      api.get(`${path}/income`, options), api.get(`${path}/strategy-income`, options),
    ])
    if (current !== generation || disposed) return
    const details = strategies.value?.data
    strategyIncome.value = details?.scope === `${venue}_STRATEGIES_7D` && Array.isArray(details.strategies) ? details : null
    const response = account.value
    if (response?.data?.scope !== 'ACCOUNT_LINEAR_SWAP_7D' || response.data.environment !== venue || typeof response.data?.complete !== 'boolean') throw Error('收益响应不完整')
    income.value = response.data; error.value = ''
  } catch (e) {
    if (current !== generation || disposed) return
    income.value = null; error.value = '实际收益暂未更新，请重试。'
  } finally {
    if (current === generation && !disposed) { loading.value = false; if (props.connected) timer = setTimeout(load, 60000) }
  }
}
watch([() => props.connected, () => props.real], load, { immediate: true })
onBeforeUnmount(() => { disposed = true; ++generation; clearTimeout(timer); controller?.abort() })
</script>
<template>
  <section class="panel quant-income" aria-label="实际净收益">
    <div class="income-heading"><div><h2>已实现净收益 <small>近7天 · USDT永续账户</small></h2></div><button class="text-action" :disabled="loading || !connected" @click="load">{{ loading ? '读取中…' : '刷新收益' }}</button></div>
    <div class="income-values"><div><span>实际净收益 · USDT</span><strong :class="Number(income?.netRealizedPnl) < 0 ? 'negative' : 'positive'">{{ signed(income?.netRealizedPnl) }}</strong></div><div><span>成交及结算盈亏</span><strong>{{ signed(income?.grossRealizedPnl) }}</strong></div><div><span>手续费收支</span><strong>{{ signed(income?.tradingFees) }}</strong></div><div><span>资金费收支</span><strong>{{ signed(income?.fundingPnl) }}</strong></div></div>
    <p v-if="error" class="negative" role="alert">{{ error }}</p><p v-else>{{ connected ? income?.message || '正在读取实际结算账单。' : `连接${real ? '实盘' : '模拟盘'}账户后显示实际收益。` }}</p>
    <p v-if="income?.asOf">账单截止 {{ new Date(income.asOf).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai' }) }} · 支出为负，返佣及收到的资金费为正</p>
    <details v-if="strategyIncome" class="income-details">
      <summary>按策略实例对账</summary>
      <div class="income-table-wrap">
        <table>
          <thead><tr><th>策略</th><th>成交账单</th><th>已实现盈亏</th><th>手续费</th><th>资金费</th><th>已实现净收益</th></tr></thead>
          <tbody><tr v-for="item in strategyIncome.strategies" :key="item.sessionId">
            <th :title="item.sessionId">{{ item.strategyName }} <small>{{ item.instId }} · {{ item.bar }}</small></th>
            <td>{{ item.tradeBillCount }}</td><td>{{ signed(item.grossRealizedPnl) }}</td><td>{{ signed(item.tradingFees) }}</td>
            <td>{{ item.fundingPnl == null ? '待核对' : signed(item.fundingPnl) }}</td>
            <td>{{ item.netRealizedPnl == null ? '待核对' : signed(item.netRealizedPnl) }}</td>
          </tr></tbody>
        </table>
      </div>
      <p v-if="!strategyIncome.strategies.length">当前账单窗口还没有策略记录。</p>
      <p v-if="Number(strategyIncome.unattributedNetRealizedPnl)">账户净收益减去已核定策略净收益的差额为 {{ signed(strategyIncome.unattributedNetRealizedPnl) }} USDT，包含未归属策略的账户账单。</p>
      <p v-if="Number(strategyIncome.unattributedFundingPnl)">归属待核对的资金费 {{ signed(strategyIncome.unattributedFundingPnl) }} USDT。</p>
    </details>
  </section>
</template>
<style scoped>
.quant-income { padding: 22px; margin-bottom: 22px; }
.income-heading { display: flex; justify-content: space-between; gap: 18px; align-items: start; }
h2 { font-size: 18px; margin: 0 0 8px; } h2 small { font-size: 12px; font-weight: 400; color: var(--muted); }
p { font-size: 12px; color: var(--muted); margin: 8px 0 0; line-height: 1.7; }
.income-values { display: grid; grid-template-columns: repeat(4, minmax(0,1fr)); gap: 16px; margin: 22px 0; }
.income-values span { display: block; font-size: 12px; color: var(--muted); margin-bottom: 9px; }
.income-values strong { font-size: 21px; overflow-wrap: anywhere; }
.income-details { margin-top: 14px; }
.income-details summary { cursor: pointer; }
.income-table-wrap { max-width: 100%; overflow-x: auto; }
.income-table-wrap table { width: 100%; border-collapse: collapse; margin-top: 8px; white-space: nowrap; font-size: 12px; }
.income-table-wrap th, .income-table-wrap td { padding: 8px; text-align: right; border-bottom: 1px solid var(--line); }
.income-table-wrap th:first-child { text-align: left; }
.income-table-wrap small { display: block; color: var(--muted); font-weight: 400; }
@media(max-width:650px) { .income-values { grid-template-columns: repeat(2,minmax(0,1fr)); } .income-heading { flex-wrap: wrap; } }
</style>
