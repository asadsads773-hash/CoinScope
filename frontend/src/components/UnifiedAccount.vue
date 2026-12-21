<script setup>
import {computed, onMounted, onBeforeUnmount, shallowRef, ref} from 'vue'
import api from '../utils/api'
defineProps({compact:Boolean,income:Boolean})
const d=shallowRef(null),failed=ref(false),clock=ref(Date.now())
const stale=computed(()=>failed.value||!d.value||(!d.value.ended && Math.abs(clock.value-d.value.at)>180000))
const money=v=>Number.isFinite(v)?v.toFixed(3):'—'
const pct=v=>Number.isFinite(v)?(v*100).toFixed(2)+'%':'—'
const stamp=t=>new Date(t).toLocaleString('zh-CN',{timeZone:'Asia/Shanghai',hour12:false})
const direction=s=>s===1?'多':s===-1?'空':'等待'
const status=computed(()=>failed.value?'读取失败':!d.value?'正在读取':d.value.ended?'观察已结束':stale.value?'快照过期':d.value.error?'数据异常':!d.value.active?'只读演练':d.value.paused?'暂停开仓':'影子观察中')
const review=computed(()=>d.value?.review)
const rules={trend:'趋势',reverse:'反转',breakout:'20 根突破',volume:'放量趋势'}
const selected=ref('BTC')
const results=computed(()=>d.value?.screens?.[selected.value])
const checks=computed(()=>{
 const r=review.value
 if(!r)return []
 const positive=r.windows.filter(w=>w.n>0 && w.net>0).length
 return [
  ['观察期',Math.floor(r.elapsed)+' / 90 天',r.elapsed>=90],
  ['完整平仓',d.value.trades+' / 20 笔',d.value.trades>=20],
  ['末段平仓',r.windows[2].n+' / 5 笔',r.windows[2].n>=5],
  ['压力盈利窗口',positive+' / 3 段',positive===3],
  ['剔除最佳笔后',money(r.exBest)+' USDT',r.exBest>0],
 ]
})
function minimum(r,q){
 if(![r.minimum,r.unit,r.lot].every(n=>Number.isFinite(n)&&n>0))return '—'
 const amount=Math.ceil(r.minimum/r.lot-1e-9)*r.lot*r.unit
 return money(amount*q.ask)+' / '+money(amount*q.bid)
}
const spread=q=>q?.bid>0&&q.ask>=q.bid?((q.ask/q.bid-1)*10000).toFixed(2)+' bp':'—'
const curve=computed(()=>{
 const samples=review.value?.curve
 if(!samples || samples.length<2)return null
 const values=samples.map(([,v])=>v)
 const min=Math.min(...values),max=Math.max(...values)
 const start=samples[0][0], end=samples.at(-1)[0]
 const y=v=>max===min?50:94-88*(v-min)/(max-min)
 const path=samples.map(([t,v],i)=>{
  const command=!i||t-samples[i-1][0]>300000?'M':'L'
  return command+1000*(t-start)/(end-start)+' '+y(v)
 }).join(' ')
 return {start,end,min,max,path,count:samples.length}
})
let timer,controller
async function refresh(){
 if(document.hidden)return
 controller?.abort()
 const c=controller=new AbortController()
 try{
  const {data}=await api.get('/quant/research/unified',{signal:c.signal,timeout:12000})
  if(c.signal.aborted)return
  if(data?.version!=='V12-shadow-1'||!Number.isFinite(data.at))throw Error()
  clock.value=Date.now()
  d.value=data
  failed.value=false
 }catch{if(!c.signal.aborted){failed.value=true;d.value=null}}
}
onMounted(()=>{
 refresh()
 timer=setInterval(()=>{clock.value=Date.now();refresh()},30000)
 document.addEventListener('visibilitychange',refresh)
})
onBeforeUnmount(()=>{controller?.abort();clearInterval(timer);document.removeEventListener('visibilitychange',refresh)})
</script>
<template>
<section class="unified panel" aria-label="统一影子账户">
 <div class="top"><strong>V12 · 统一影子账户</strong><b role="status" :class="{warning:stale||d?.error||d?.paused||d?.ended}">{{status}}</b>
  <span v-if="d">{{stamp(d.at)}} 北京时间</span>
  <RouterLink v-if="compact" to="/quant-research?tab=forward">收益与决策记录 ↗</RouterLink>
  <button v-else type="button" class="outline-action" @click="refresh">刷新</button>
 </div>
 <p v-if="d?.error || failed || (d && stale)" role="alert">当前数据不可用或已过期，请勿据此交易。{{d?.error}}</p>
 <p v-if="d?.alerts?.length" role="alert">{{d.alerts.join(' · ')}}</p>
 <template v-if="d?.rows">
  <div class="numbers">
   <div v-for="(v,k) in {'权益 USDT':money(d.nav),'今日净损益':money(d.today),'累计净损益':money(d.net),'当前回撤':pct(d.drawdown),'总敞口':money(d.gross),'平仓次数':d.trades}" :key="k">
    <small>{{k}}</small><strong>{{v}}</strong>
   </div>
  </div>
  <template v-if="!compact && review">
   <figure v-if="curve" class="curve">
    <figcaption>权益曲线 · USDT <small>最近 {{curve.count}} 次采样 · 最大回撤 {{pct(d.maxDrawdown)}}</small></figcaption>
    <div class="plot">
     <div class="scale"><span>{{money(curve.max)}}</span><span v-if="curve.min!==curve.max">{{money(curve.min)}}</span></div>
     <svg viewBox="0 0 1000 100" preserveAspectRatio="none" role="img" :aria-label="'采样权益最低 '+money(curve.min)+'，最高 '+money(curve.max)+' USDT'">
      <path d="M0 6H1000 M0 50H1000 M0 94H1000" stroke="var(--line)" vector-effect="non-scaling-stroke"/>
      <path :d="curve.path" fill="none" stroke="var(--accent)" stroke-width="2" vector-effect="non-scaling-stroke"/>
     </svg>
    </div>
    <div class="axis"><small>{{stamp(curve.start)}}</small><small>{{stamp(curve.end)}}</small></div>
   </figure>
   <p v-else>等待更多权益采样后显示曲线</p>
  </template>
  <template v-if="income">
   <p>本金收益率 {{pct(Number.isFinite(d.net)?d.net/200:null)}} · 总名义敞口占初始本金 {{pct(Number.isFinite(d.gross)?d.gross/200:null)}} · 最大回撤 {{pct(d.maxDrawdown)}}</p>
   <h3>影子盈亏日历 · 北京时间</h3>
   <p v-if="!d.days?.length">暂无已结算自然日。</p>
   <div v-else class="daily">
    <div v-for="[day,nav,pnl] in d.days" :key="day">
     <small>{{new Date(day*86400000).toISOString().slice(0,10)}}</small>
     <b :class="pnl<0?'negative':pnl>0?'positive':''">{{money(pnl)}}</b>
     <small>权益 {{money(nav)}}</small>
    </div>
   </div>
  </template>
  <div v-if="!income" class="markets">
   <article v-for="(r,s) in d.rows" :key="s">
    <div class="heading"><strong>{{s}} · {{direction(r.side)}}</strong>
     <RouterLink v-if="!stale && d.active && !d.ended && !d.error" :to="{path:'/system/llm',query:{unified:s}}" :aria-label="s+' AI 预览'">AI 预览 ↗</RouterLink>
    </div>
    <span>买 {{money(d.quotes[s].bid)}} / 卖 {{money(d.quotes[s].ask)}}</span>
    <span>{{r.reason}}</span>
    <template v-if="!compact">
     <span>价差 {{spread(d.quotes[s])}} · 最低 {{r.minimum}} 张</span>
     <span>最小名义（多 / 空）{{minimum(r,d.quotes[s])}} USDT</span>
     <span>15m / 1H / 日 / 周　{{['15m','1H','1D','1W'].map(k=>direction(r.context[k])).join(' / ')}}</span>
     <span>触区 {{direction(r.zone)}} · ATR {{pct(r.atr)}}</span>
     <span>趋势样本 {{r.n}} · 压力均值 {{pct(r.stress)}}</span>
    </template>
   </article>
  </div>
  <p>本金 200 USDT · {{stamp(d.end)}} 4H 收盘研究方向 · 仅内部估算，不发交易所订单。</p>
  <template v-if="!compact">
   <h3>持仓与成本 · USDT</h3>
   <p v-if="!Object.keys(d.positions).length">{{stale?"上次快照为空仓":"当前空仓"}}</p>
   <p v-for="(p,s) in d.positions" :key="s">{{s}} {{direction(p.side)}} {{p.contracts}} 张 · 入场 {{money(p.price)}} · 失效 {{money(p.stop)}} · 计划风险 {{money(p.risk)}}</p>
   <p>已实现价差 {{money(d.realized)}} · 浮盈亏 {{money(d.floating)}} · 成本 {{money(d.fees)}} · 预计退出费 {{money(d.exitReserve)}} · 估算资金费 {{money(d.funding)}}</p>
   <p>年化机会成本情景　<span v-for="(v,k) in d.capitalCosts" :key="k">{{k}}% → {{money(v)}} USDT　</span></p>
   <details v-if="review" class="review">
    <summary>盈利复核门槛 · {{stale?'等待最新快照':checks.every(c=>c[2])?'可申请人工复核':'证据不足'}}</summary>
    <div class="checks">
     <div v-for="[name,value,pass] in checks" :key="name">
      <small>{{name}}</small><b>{{value}}</b><span :class="{pass}">{{pass?'已满足':'未满足'}}</span>
     </div>
    </div>
    <p>已平仓净损益 {{money(review.closed)}} USDT · 双倍成本后 {{money(review.stress)}} USDT · 历史最高权益 {{money(review.peak)}} USDT</p>
    <p>按观察时间三等分，按退出时间归段。<span v-for="(w,i) in review.windows" :key="i">第 {{i+1}} 段 {{w.n}} 笔，压力净损益 {{w.n?money(w.net):'—'}} USDT　</span></p>
    <p>需三段均盈利，剔除压力收益最高的一笔后仍为正。还须核验缺档、通过独立终测与人工审批，不自动晋级。</p>
   </details>
   <details v-if="review" class="decisions">
    <summary>历史决策 · 最近 {{review.recent.length}} 个 4H 收盘</summary>
    <p v-if="review.lastError">最近异常 {{stamp(review.lastError[0])}} · {{review.lastError[1]}}</p>
    <div v-for="item in review.recent" :key="item.end" class="decision">
     <strong>{{stamp(item.end)}}</strong>
     <span v-for="(text,s) in item.why" :key="s">{{s}} · {{text}}</span>
    </div>
   </details>
   <details v-if="d.screens" class="screens">
    <summary>四种规则 · 内部时间验证</summary>
    <div class="assets" role="group" aria-label="规则对照品种">
     <button v-for="(_,s) in d.screens" :key="s" type="button" :aria-pressed="selected===s" @click="selected=s">{{s}}</button>
    </div>
    <div v-if="results" class="scroll">
     <table>
      <thead><tr><th>规则</th><th>开发压力</th><th>验证样本</th><th>验证基础</th><th>验证压力</th><th>压力盈利起点</th></tr></thead>
      <tbody>
       <tr v-for="(label,key) in rules" :key="key">
        <th>{{label}}</th><td>{{pct(results[key].train)}}</td><td>{{results[key].n}}</td>
        <td>{{pct(results[key].normal)}}</td><td>{{pct(results[key].stress)}}</td>
        <td>{{results[key].n?results[key].positive+' / 4':'—'}}</td>
       </tr>
      </tbody>
     </table>
    </div>
    <p>最近最多 300 根连续 4H 收盘线，前 2/3 开发，后 1/3 内部验证，剔除跨界样本。延迟一根、持有三根。四种起点的样本有重叠。</p>
    <p>展示扣费后价格变化均值。基础和压力单边分别 14 和 28 基点，未计盘口与资金费。起点按压力均值为正计数。仅供研究，禁止据此交易。</p>
   </details>
   <details><summary>最近流水与每日净损益</summary>
    <p v-if="!d.events.length">尚无交易流水</p>
    <p v-for="e in d.events">{{stamp(e.at)}} · {{e.sym}} · {{e.type}} · 现金变动 {{money(e.cash)}}</p>
    <p v-for="day in income?[]:d.days">{{new Date(day[0]*86400000).toISOString().slice(0,10)}} · 权益 {{money(day[1])}} · 净损益 {{money(day[2])}}</p>
   </details>
   <details><summary>规则、证据与局限</summary>
    <p>4H 近 6 根与前 24 根同向，其他周期一致，排除反向触区。压力均值仅为延迟一根、持有三根的历史趋势样本价格变化减去双边各 28 基点，未含资金费，不能当作组合预期收益。</p>
    <p>影子开平使用采样时对手价，单边另扣 14 基点，资金费按历史结算率和入场名义额估算。每分钟采样可能错过价格跳跃，止损不保证成交。单产品最多一笔，QQQ 和 SPY 不同时持有。尚未通过盈利验证。</p>
    <p>{{d.version}} · 修订 {{d.revision??1}} · 异常记录 {{d.gaps}} · 首次观察 {{stamp(d.first)}}<br>代码 {{d.code}}<br>账本 {{d.digest}}</p>
   </details>
  </template>
 </template>
</section>
</template>
<style scoped>
.unified{padding:16px 18px;margin:12px 0;min-width:0;scroll-margin-top:90px;font-size:13px;color:var(--ink);overflow-wrap:anywhere;container-type:inline-size;font-variant-numeric:tabular-nums}
.top{display:flex;align-items:center;gap:10px;flex-wrap:wrap}
.top strong{font-size:16px}
.top b{color:var(--accent);background:var(--green-soft);padding:4px 8px;border-radius:4px}
.top span,small,p,article span{color:var(--muted);font-size:12px;line-height:1.7}
.top b.warning,p[role=alert]{color:var(--red);background:var(--paper)}
.top a,.top button{margin-left:auto}
.daily{display:grid;grid-template-columns:repeat(auto-fit,minmax(120px,1fr));gap:5px}
.daily div{display:grid;padding:8px;background:var(--paper)}
.curve{margin:16px 0}
.axis,figcaption,.heading{display:flex;justify-content:space-between;align-items:center;flex-wrap:wrap;gap:6px}
figcaption{font-weight:600}figcaption small{font-weight:400}
.plot{display:grid;grid-template-columns:auto minmax(0,1fr);gap:10px;margin:8px 0}
svg{display:block;width:100%;height:110px}
.scale{display:flex;flex-direction:column;justify-content:space-between;font:12px var(--mono);color:var(--muted)}
.scale span:only-child{margin-block:auto}
a{font-size:12px;color:var(--accent)}
.checks,.decision{display:grid;grid-template-columns:repeat(5,minmax(0,1fr));gap:8px;font-size:12px}
.checks div{display:grid;gap:4px;padding:10px;background:var(--paper);border-radius:6px}
.checks span,.decision span{color:var(--muted)}.checks .pass{color:var(--green)}
.decision{line-height:1.6;padding:10px 0;border-top:1px solid var(--line)}
.scroll{overflow-x:auto;max-width:100%}
.assets{display:flex;gap:6px;flex-wrap:wrap;margin:8px 0}
.assets button{background:var(--paper);border-radius:4px;color:var(--ink);font-size:12px;border:0;padding:8px 12px;cursor:pointer}
.assets [aria-pressed=true]{background:var(--accent);color:white}
table{width:100%;border-collapse:collapse;font-size:12px}
th,td{padding:10px 6px;text-align:right;white-space:nowrap;border-bottom:1px solid var(--line)}
th:first-child{text-align:left}
.unified h3{font-size:14px}
.numbers,.markets{display:grid;gap:10px;margin:14px 0;grid-template-columns:repeat(6,minmax(0,1fr))}
.numbers strong{display:block;font:600 18px/1.6 Consolas,monospace}
.markets{grid-template-columns:repeat(4,minmax(0,1fr))}
article{display:grid;gap:3px;padding:10px;border:1px solid var(--line);border-radius:6px}
details{border-top:1px solid var(--line)}
summary{cursor:pointer;padding:12px 0}
@container(max-width:930px){.numbers{grid-template-columns:repeat(3,minmax(0,1fr))}.markets{grid-template-columns:repeat(2,minmax(0,1fr))}.decision,.checks{grid-template-columns:repeat(2,minmax(0,1fr))}.decision strong{grid-column:1/-1}}
@container(max-width:480px){.numbers{grid-template-columns:repeat(2,minmax(0,1fr))}.markets,.decision{grid-template-columns:1fr}.top a,.top button{margin-left:0}}
</style>
