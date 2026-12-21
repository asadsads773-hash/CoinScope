<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import api from '../utils/api'

const names = { volBTC:'BTC 波动率', volOnly:'双币波动率', risk3:'趋势风险', risk3band:'趋势低换手', equal:'双币等权', '28d':'资金费 28 天', '7d':'资金费 7 天' }
const result = ref(null)
const error = ref(false)
const selected = ref('7d')
const report = computed(() => result.value?.report)
const rows = computed(() => report.value?.accounts ?? [])
const fundingDays = { '7d':'7', '28d':'28' }
const fundingAudit = a => report.value?.audit?.[fundingDays[a.name]]
const row = computed(() => rows.value.find(x => x.name === selected.value))
const sum = key => rows.value.reduce((n, a) => n + a[key], 0)
const money = n => n == null ? '—' : n.toLocaleString('zh-CN',{minimumFractionDigits:2, maximumFractionDigits:2})
const date = t => t ? new Date(t*1000).toLocaleString('zh-CN',{timeZone:'Asia/Shanghai',hour12:false}) : '—'
const holdings = computed(() => Object.entries(row.value?.qty ?? {}).filter(([,q]) => Math.abs(q)>1e-10).map(([s,q]) => s+' '+Number(q.toFixed(8))).join(' · ') || '空仓')
const points = computed(() => {
  const curve = row.value?.curve ?? []
  if (curve.length < 2) return ''
  const values = curve.map(p => p[1])
  const lo = Math.min(...values), hi = Math.max(...values)
  const span = curve.at(-1)[0]-curve[0][0]
  return curve.map(([t,v]) => [(t-curve[0][0])*600/(span || 1), 72-(v-lo)*64/(hi-lo || 1)].join(',')).join(' ')
})
let timer
async function refresh() {
  try {
    result.value = (await api.get('/quant/research/accounts')).data
    error.value = false
  } catch { error.value = true }
}
onMounted(() => { refresh(); timer = setInterval(refresh, 60000) })
onUnmounted(() => clearInterval(timer))
</script>

<template>
  <section class="panel research-accounts">
    <header><h2>旧版研究账户</h2>
      <span>{{ error ? '读取失败' : !result ? '正在读取' : !report ? '未接入' : report.archived ? '已归档' : !result.online ? '快照已过期' : report.local ? (report.stale ? '本地数据过期' : '本地观察') : !report.active ? '只读演练' : report.stale || Object.keys(report.errors).length ? '运行异常' : '在线' }}</span>
      <button type="button" @click="refresh">刷新</button>
    </header>
    <template v-if="report && row">
      <p>前向模拟 · 各账户独立投入 10,000 USDT · 每分钟刷新快照。账户采样时间不同，合计为各自最近一次估值。</p>
      <p v-if="!report.archived && (error || !result.online || report.stale)" role="alert">当前显示上次快照，请核对采样时间。</p>
      <p v-for="a in rows.filter(x=>['7d','28d'].includes(x.name))" :key="a.name">
        <b>{{ names[a.name] }}</b> · 模拟成交 {{ fundingAudit(a)?.[3] ?? '—' }} 批 · 最近采样 {{ date(a.received) }} · 净损益 <b :class="a.pnl<0?'negative':'positive'">{{ money(a.pnl) }} USDT</b>
      </p>
      <div class="metrics">
        <span>总权益 <b>{{ money(sum('nav')) }}</b> USDT</span>
        <span>累计净收益 <b>{{ money(sum('pnl')) }}</b></span>
        <span>当日净收益（UTC） <b>{{ rows.every(a=>a.today!=null) ? money(sum('today')) : '—' }}</b></span>
      </div>
      <p>北京时间 · 行情采集 {{ date(report.feed) }} · 账本复核通过于 {{ date(report.at) }}</p>
      <div class="quant-table-scroll">
        <table class="quant-table">
          <thead><tr><th>账户</th><th>权益</th><th>净损益</th><th>最大回撤</th><th>手续费与滑点</th><th>资金费</th><th>缺档</th><th>下次调仓</th></tr></thead>
          <tbody><tr v-for="a in rows" :key="a.name">
            <td><button type="button" :aria-pressed="selected===a.name" @click="selected=a.name">{{ names[a.name] }}</button></td>
            <td>{{ money(a.nav) }}</td><td :class="a.pnl>=0?'positive':'negative'">{{ money(a.pnl) }}</td>
            <td>{{ money(a.drawdown*100) }}%</td><td>{{ money(a.fees+a.slip) }}</td><td>{{ money(a.funding) }}</td>
            <td>{{ (fundingDays[a.name] ? fundingAudit(a)?.[2] : report.audit.gaps) ?? '—' }}</td><td>{{ report.archived?'已结束':date(a.next) }}</td>
          </tr></tbody>
        </table>
      </div>
      <h3>{{ names[row.name] }} · 权益曲线</h3>
      <svg v-if="points" viewBox="0 0 600 80" preserveAspectRatio="none" role="img" aria-label="采样权益变化">
        <polyline :points="points" fill="none" stroke="currentColor" stroke-width="2" vector-effect="non-scaling-stroke"/>
      </svg>
      <p v-else>等待下一次权益采样</p>
      <p>持仓 {{ holdings }} · 多头 {{ money(row.long) }} · 空头 {{ money(row.short) }} USDT</p>
      <p>账户采样 {{ date(row.received) }} · 冻结版本 <code :title="row.version">{{ row.version.slice(0,16) }}</code></p>
      <details><summary>离线任务记录 · {{ Object.values(report.jobs).filter(s=>s==='done').length }} / {{ Object.keys(report.jobs).length }} 完成 · {{ date(report.progress) }}</summary>
        <p v-for="(state,job) in report.jobs" :key="job">{{ job }} · {{ state }}</p>
        <p v-for="(reason,task) in report.errors" :key="task">{{ task }} · {{ reason }}</p>
      </details>
    </template>
  </section>
</template>
<style scoped>
.research-accounts{padding:18px;min-width:0;grid-column:1/-1;font-variant-numeric:tabular-nums}
.quant-table-scroll{max-width:100%;overflow:auto}
.quant-table{width:100%;border-collapse:collapse;text-align:right;font-size:12px;white-space:nowrap}
.quant-table th,.quant-table td{padding:10px 8px;border-bottom:1px solid var(--line)}
.quant-table th:first-child,.quant-table td:first-child{text-align:left}
header,.metrics{display:flex;align-items:center;gap:16px;flex-wrap:wrap}
header button{margin-left:auto}
.metrics{padding:14px 0}
.metrics b{font-size:18px}
p,details{font-size:12px;opacity:.8;line-height:1.8;overflow-wrap:anywhere}
button,summary{cursor:pointer}
button{padding:5px 9px;background:transparent;border:1px solid currentColor;color:inherit;border-radius:5px}
button[aria-pressed=true],svg{color:#139f91}
svg{width:100%;height:90px}
h3{font-size:14px;margin-top:16px}
</style>
