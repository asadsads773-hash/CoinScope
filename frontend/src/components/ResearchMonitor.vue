<script setup>
import {computed,ref,onMounted,onUnmounted} from 'vue'
import api from '../utils/api'
import {structurePlans} from '../utils/structurePlans.js'
const data=ref(null), failed=ref(false), scenario=ref('normal'), sort=ref('net')
const report=computed(()=>data.value?.report)
const pct=x=>Number.isFinite(x)?(100*x).toFixed(3)+'%':'—'
const stamp=t=>new Date(t).toLocaleString('zh-CN',{timeZone:'Asia/Shanghai',hour12:false})
const formula=r=>r?(r[0]/6)+' 日'+(r[1]>0?'动量':'反转')+(r[2]?' + 放量':''):'滚动选择'
const rows=computed(()=>[
  {name:'空仓',net:0,drawdownAtExit:0,activeDays:0,price:0,carry:0,cost:0},
  ...report.value.ranking.map(r=>({name:formula(r.rule),...r[scenario.value]}))
].sort((a,b)=>sort.value==='net'?b.net-a.net:a.drawdownAtExit-b.drawdownAtExit))
const messages={INVALID:'快照与当前算法不一致',MISSING:'未收到完整快照',LATE:'迟到，跳过模拟',GAP:'结算缺档',DAILY:'每日实验已过期',ERROR:'复算失败'}
const alerts=computed(()=>data.value?.alerts.map(x=>x.split(' ').map(s=>messages[s]||s).join(' '))||[])
const stale=ref(true)
const num=n=>Number(n.toPrecision(6)).toLocaleString('zh-CN',{maximumSignificantDigits:6})
function zone(a,key){
  const p=a.zones[key]
  return p==null?'无确认区间':num(p-.175*a.atr)+' – '+num(p+.175*a.atr)
}
let timer,controller
async function refresh(){
  controller?.abort()
  const current=controller=new AbortController()
  try{
    const {data:d}=await api.get('/quant/research/monitor',{signal:current.signal})
    if(current.signal.aborted)return
    data.value=d
    stale.value=!Number.isFinite(d.at)||Math.abs(Date.now()-d.at)>180000||Date.now()>=d.end+14400000
    failed.value=false
  }catch{if(!current.signal.aborted)failed.value=true}
}
onMounted(()=>{refresh();timer=setInterval(refresh,60000)})
onUnmounted(()=>{controller?.abort();clearInterval(timer)})
</script>
<template>
  <section class="panel monitor">
    <header><h2>三市场研究 · V10.6</h2>
      <span role="status">{{ failed?'读取失败':!data?'读取中':!report?'复算失败':stale?'快照过期':'研究快照' }}<template v-if="data"> · {{ stamp(data.at) }} 北京时间</template></span>
      <button @click="refresh">刷新</button>
    </header>
    <p v-if="failed||stale&&data" role="alert" class="negative">当前数据不可用于决策。已保留的结果仅供回看。</p>
    <p v-if="alerts.length" role="alert" class="negative">{{ alerts.join(' · ') }}</p>
    <template v-if="report">
      <p>旧影子账本已冻结<template v-if="data.archivedAt">于 {{ stamp(data.archivedAt) }}</template>，未结记录保持原状。后续行情和因子复算不计入 V12 收益。</p>
      <p>OKX USDT 永续 · {{ stamp(data.end) }} 收盘 · 条件观察，不执行委托</p>
      <div class="assets">
        <article v-for="(m,s) in report.coverage" :key="s">
          <RouterLink :to="'/markets/'+s+'-USDT-SWAP'">{{ s }} · 4H ↗</RouterLink>
          <p>{{ m.count }} 根连续 K 线 · {{ m.rates }} 次结算 · 日检状态 {{ m.state }} · 最小 {{ m.minimum }} 张</p>
          <template v-if="!failed&&!stale&&data.live[s]&&!data.live[s].late">
            <b>{{ num(data.live[s].close) }} · {{ ['阻力回落','等待','支撑反弹'][1+data.live[s].zoneSide] }}</b>
            <p>支撑 {{ zone(data.live[s],'support') }}<br>阻力 {{ zone(data.live[s],'resistance') }}</p>
            <p v-for="p in structurePlans(data.live[s])" :key="p.side">{{ p.side }} · {{ p.confirmed?'已确认':'等待' }}<br>触发边界 {{ num(p.trigger) }} · 失效 {{ num(p.invalid) }} · 目标 {{ num(p.target) }}</p>
            <p v-if="!structurePlans(data.live[s]).length">缺少有效的双侧区域，暂不生成计划。</p>
          </template>
          <p v-else>暂无有效信号</p>
          <p>归档净收益 {{ pct(data.paper[s].net) }} · 已结 {{ data.paper[s].trades }} 笔 · 冻结时未结 {{ data.paper[s].pending }} 笔</p>
        </article>
      </div>
      <RouterLink to="/system/llm">打开 AI 服务，手动预览 4H 诊断 ↗</RouterLink>
      <details><summary>多空条件与模拟口径</summary>
        <p>收阳且下探后收回支撑上沿才观察多头，收阴且上探后跌回阻力下沿才观察空头。两区重叠或无触发则等待。仅作条件诊断。</p>
        <p>各品种独立，迟到超过 15 分钟的记录跳过。信号后等一根再以开盘价估算，持有三根，半仓不叠加。单边 14 基点，按实际费率与同期价格估算资金费。每日延后结算，未还原真实盘口。无已结交易显示 —。</p>
      </details>
      <header><h3>滚动验证 · {{ report.days }} 天</h3>
        <select v-model="scenario" aria-label="因子交易成本"><option value="normal">单边 14 基点</option><option value="stress">双倍 28 基点</option></select>
        <select v-model="sort" aria-label="因子排名"><option value="net">净收益优先</option><option value="risk">低回撤优先</option></select>
      </header>
      <p>{{ stamp(report.first) }} 至 {{ stamp(report.last) }} 决策 · 已复核 {{ report.ranking.length-1 }} 个公式、{{ report.folds.length }} 个滚动窗口。历史开发验证，未经独立终测。</p>
      <div class="scroll"><table>
        <thead><tr><th>组合</th><th>净收益</th><th>平仓回撤</th><th>价格损益</th><th>资金费</th><th>交易成本</th><th>交易天数</th></tr></thead>
        <tbody><tr v-for="r in rows" :key="r.name"><th>{{ r.name }}</th><td :class="r.net<0?'negative':r.net>0?'positive':''">{{ pct(r.net) }}</td><td>{{ pct(r.drawdownAtExit) }}</td><td>{{ pct(r.price) }}</td><td>{{ pct(r.carry) }}</td><td>{{ pct(-r.cost) }}</td><td>{{ r.activeDays }}</td></tr></tbody>
      </table></div>
      <details><summary>公式与每轮训练结果</summary>
        <p>动量取 sign(ln(收盘价 / N 日前收盘价))，反转取相反数。放量要求本根成交量高于此前 20 根均值。按 42 天双倍成本净收益选优，间隔一天，每周重选，全部非正则空仓。</p>
        <p v-for="f in report.folds" :key="f.start">{{ stamp(f.start) }} · {{ f.winner==null?'空仓':formula(report.ranking[f.winner].rule) }} · 训练最佳 {{ pct(Math.max(...f.training)) }} · 随后 {{ f.days }} 天基础成本 {{ pct(f.result.net) }}</p>
        <p>数据覆盖 {{ stamp(report.coverage.BTC.first) }} 至 {{ stamp(report.coverage.BTC.end) }} · 实验 SHA-256 {{ report.digest }}</p>
      </details>
    </template>
  </section>
</template>
<style scoped>
.monitor{padding:18px;min-width:0;font-size:13px}
header{display:flex;gap:10px;flex-wrap:wrap;align-items:center}
h2,h3{margin:0 auto 0 0;font-size:17px}
h3{font-size:15px}
.assets{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(260px,100%),1fr));gap:12px}
article{background:var(--paper);padding:14px;border-radius:8px}
a{color:var(--accent);font-weight:600}
p,summary,header span{color:var(--muted);font-size:12px;line-height:1.7;overflow-wrap:anywhere}
details{margin:14px 0}
summary,select,button{cursor:pointer}
select,button{border:1px solid var(--line);background:var(--surface);color:var(--ink);border-radius:6px;padding:7px;font-size:12px}
.scroll{overflow-x:auto}
table{border-collapse:collapse;width:100%;font-variant-numeric:tabular-nums}
td,th{text-align:right;padding:9px;white-space:nowrap;border-bottom:1px solid var(--line)}
th:first-child{text-align:left}
.negative{color:var(--red)}
.positive{color:var(--green)}
</style>
