<script setup>
import { onBeforeUnmount, onMounted, ref } from 'vue'
import api from '../utils/api'

const account = ref(null)
const loading = ref(false)
const error = ref('')
let controller
let timer
const currency = new Intl.NumberFormat('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
const price = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 8 })
const time = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' })
const format = (value, formatter = currency) => value != null && Number.isFinite(Number(value)) ? formatter.format(value) : '—'

async function refresh() {
  if (loading.value) return
  clearTimeout(timer)
  controller = new AbortController()
  const { signal } = controller
  loading.value = true
  error.value = ''
  try {
    const { data } = await api.get('/quant/real/account', { signal, timeout: 32000 })
    if (signal.aborted) return
    if (data?.environment !== 'REAL' || !Array.isArray(data.positions)) throw new Error('实盘数据格式错误')
    account.value = data
  } catch {
    if (!signal.aborted) {
      account.value = null
      error.value = '实盘账户暂未更新，请重试。'
    }
  } finally {
    if (!signal.aborted) {
      loading.value = false
      timer = setTimeout(() => { if (!document.hidden) void refresh() }, 30000)
    }
  }
}

function onVisibilityChange() {
  if (!document.hidden) void refresh()
}

onMounted(() => {
  void refresh()
  document.addEventListener('visibilitychange', onVisibilityChange)
})
onBeforeUnmount(() => {
  clearTimeout(timer)
  controller?.abort()
  document.removeEventListener('visibilitychange', onVisibilityChange)
})
</script>

<template>
  <section class="panel real-account" aria-labelledby="real-account-title">
    <header class="account-head">
      <div>
        <h2 id="real-account-title">OKX 实盘账户</h2>
        <p v-if="account?.connected" class="account-status"><span></span>已连接 <time :datetime="account.asOf">{{ time.format(new Date(account.asOf)) }} 更新</time></p>
        <p v-else role="status">{{ error || account?.message || '正在读取实盘账户…' }}</p>
      </div>
      <button class="outline-action" type="button" :disabled="loading" @click="refresh">{{ loading ? '读取中…' : '刷新账户' }}</button>
    </header>
    <template v-if="account?.connected">
      <dl class="account-figures">
        <div><dt>交易账户总权益 · USD</dt><dd>{{ format(account.account.totalEquityUsd) }}</dd></div>
        <div><dt>USDT 权益</dt><dd>{{ format(account.account.equityUsdt) }}</dd></div>
        <div><dt>可用 USDT</dt><dd>{{ format(account.account.availableUsdt) }}</dd></div>
        <div><dt>USDT 浮动盈亏</dt><dd>{{ format(account.account.unrealizedPnlUsdt) }}</dd></div>
      </dl>
      <div class="account-positions">
        <div class="account-head">
          <h3>合约持仓</h3>
          <span>{{ account.openOrders === 100 ? '100+' : account.openOrders }} 笔挂单</span>
        </div>
        <div v-if="account.positions.length" class="account-table" role="region" tabindex="0" aria-label="实盘持仓明细">
          <table>
            <thead><tr><th scope="col">合约</th><th scope="col">方向</th><th scope="col">仓位</th><th scope="col">张数</th><th scope="col">均价</th><th scope="col">浮动盈亏</th></tr></thead>
            <tbody><tr v-for="row in account.positions" :key="[row.instId, row.direction, row.marginMode].join('/')">
              <th scope="row">{{ row.instId }}</th><td>{{ row.direction === 'LONG' ? '多头' : '空头' }}</td>
              <td>{{ row.marginMode === 'isolated' ? '逐仓' : row.marginMode === 'cross' ? '全仓' : '—' }}<small v-if="row.leverage"> · {{ row.leverage }} 倍</small></td>
              <td>{{ format(row.size, price) }}</td><td>{{ format(row.averagePrice, price) }}</td><td>{{ format(row.unrealizedPnl) }}</td>
            </tr></tbody>
          </table>
        </div>
        <p v-else>当前无合约持仓。</p>
      </div>
    </template>
  </section>
</template>

<style scoped>
.real-account { min-width: 0; padding: 18px 20px; }
.account-head { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 8px 16px; }
.account-head h2, .account-head h3 { margin: 0; font: 650 16px/1.4 var(--display); }
.account-head p, .account-head span, .account-positions p, .account-figures dt { color: var(--muted); font-size: 12px; }
.account-head p, .account-positions p { margin: 5px 0 0; }
.account-status { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; }
.account-status span { width: 7px; height: 7px; border-radius: 50%; background: var(--green); }
.account-status time { margin-left: 3px; font-family: var(--mono); }
.account-figures { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 10px 15px; margin: 15px 0; padding: 12px 14px; background: var(--green-soft); border-inline-start: 3px solid var(--green); }
.account-figures dd { margin: 4px 0 0; font: 600 18px/1.4 var(--mono); overflow-wrap: anywhere; }
.account-positions { border-top: 1px solid var(--line); padding-top: 12px; }
.account-positions h3 { font-size: 13px; }
.account-table { overflow-x: auto; margin-top: 6px; }
.account-table table { width: 100%; border-collapse: collapse; font-size: 12px; }
.account-table th, .account-table td { border-bottom: 1px solid var(--line); padding: 8px; text-align: right; white-space: nowrap; }
.account-table th:first-child { text-align: left; }
@media (max-width: 620px) { .real-account { padding: 14px; } .account-figures { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
</style>
