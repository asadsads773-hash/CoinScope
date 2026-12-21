<script setup>
import {computed,onMounted,onBeforeUnmount,ref,shallowRef,watch} from 'vue'
import api from '../utils/api'
import {authSession} from '../utils/authSession'
import {H4} from '../utils/structure4h'
import {closedTrend,candidateSummary} from '../utils/fusionPulse'
import {fusionNames} from '../utils/fusionReport'
import {newIdempotencyKey,requestMeta} from '../utils/aiAudit'

const props=defineProps({report:Object,candidate:Object,compact:Boolean,valid:Boolean,scenario:String})
defineEmits(['settings'])
const symbol='BTC-USDT-SWAP'
const now=ref(Date.now()),ticker=shallowRef(null),trend=shallowRef(null)
const cutoff=computed(()=>Math.floor(now.value/H4)*H4)
const current=computed(()=>trend.value?.end===cutoff.value?trend.value:null)
const live=computed(()=>Math.abs(now.value-Date.parse(ticker.value?.datetime))<60000?ticker.value:null)
const remaining=computed(()=>new Date(cutoff.value+H4-now.value).toISOString().slice(11,19))
const fmt=n=>Number.isFinite(n)?n.toLocaleString('zh-CN',{maximumFractionDigits:4}):'—'
const time=t=>new Date(t).toLocaleTimeString('zh-CN',{timeZone:'Asia/Shanghai',hour12:false})
const batch=computed(()=>candidateSummary(props.candidate))
const ranking=computed(()=>Object.entries(props.report?.runs||{}).sort((a,b)=>b[1].vnStress-a[1].vnStress))
const change=ref(null)
watch(()=>props.report,(next,prev)=>{
 if(!next||!prev||next.plan!==prev.plan||next.mode!==prev.mode){change.value=null;return}
 if(Date.parse(next.to)>Date.parse(prev.to)){
  change.value={from:prev.to,delta:next.runs.baseline.vnStress-prev.runs.baseline.vnStress,
    signals:Number.isFinite(next.matched)&&Number.isFinite(prev.matched)?next.matched-prev.matched:null}
 }
})
const leaders=computed(()=>ranking.value.filter(([,r])=>r.vnStress===ranking.value[0][1].vnStress).map(([k])=>fusionNames[k]).join('、'))
const canAnalyze=computed(()=>authSession.value.user?.canTrade===true)
const reportReady=computed(()=>props.valid&&props.report&&props.report.workerStatus?.phase!=='RETRY'&&
 (props.report.mode==='replay'||Date.parse(props.report.to)>=cutoff.value))
const controller=new AbortController()
let poll,clock,reading=false,lastCheck=0
async function update(){
 if(reading||document.hidden)return
 reading=true
 const signal=controller.signal
 const tasks=[api.get('/crypto/tickers',{params:{instIds:symbol},signal}).then(({data})=>{
   const t=data.find(item=>item.instId===symbol)
   ticker.value=Number.isFinite(+t?.last)&&+t.last>0?{last:+t.last,datetime:t.datetime}:null
 }).catch(()=>{ticker.value=null})]
 if(!current.value&&Date.now()-lastCheck>=30000){
  lastCheck=Date.now()
  tasks.push(api.get('/crypto/'+symbol+'/history/page',{params:{bar:'4H',limit:105},signal})
   .then(({data})=>{trend.value=closedTrend(data.candles,Date.now())}).catch(()=>{trend.value=null}))
 }
 await Promise.allSettled(tasks)
 reading=false
}
function resume(){now.value=Date.now();void update()}
onMounted(()=>{
 resume()
 poll=setInterval(update,10000)
 clock=setInterval(()=>{now.value=Date.now()},1000)
 document.addEventListener('visibilitychange',resume)
})
onBeforeUnmount(()=>{
 clearInterval(clock);clearInterval(poll);controller.abort();request?.abort()
 document.removeEventListener('visibilitychange',resume)
})
const busy=ref(false),failure=ref(''),answer=shallowRef(null)
let request,requestKey=newIdempotencyKey('fusion')
const evidence=computed(()=>JSON.stringify({report:props.report,scenario:props.scenario,closed:current.value,candidate:batch.value}))
watch([evidence,reportReady,canAnalyze],()=>{
 request?.abort();request=null;busy.value=false;answer.value=null;failure.value=''
 requestKey=newIdempotencyKey('fusion')
})
async function explain(){
 if(busy.value||!canAnalyze.value||!reportReady.value)return
 const job=request=new AbortController()
 const capturedAt=new Date().toISOString()
 const context={capturedAt,instId:symbol,bar:'4H',modules:{...JSON.parse(evidence.value),ticker:live.value}}
 busy.value=true;failure.value='';answer.value=null
 try{
  const {data:config}=await api.get('/system/llm',{signal:job.signal})
  const id=config.defaultProfileId
  if(!id||!config.profiles?.some(p=>p.id===id)){
   if(request===job)failure.value='请在 AI 服务中设置默认模型。'
   return
  }
  if(request!==job)return
  const question='用中文总结最近已收盘均线交叉、压力收益与剔除最佳交易后的差异、前向样本缺口。区分历史、模拟及即时价格。候选复测如存在，请先检查时间、费用和资金口径，禁止跨口径排名。提出一项可证伪的复测建议。不生成订单或实盘建议。'
  const {data}=await api.post('/system/llm/analyze',{id,question,context},
    {signal:job.signal,timeout:35000,headers:{'Idempotency-Key':requestKey}})
  if(!data?.text?.trim())throw Error()
  if(request===job)answer.value={text:data.text,model:data.model,capturedAt,meta:requestMeta(data)}
 }catch(cause){
  const data=cause.response?.data
  if(request===job)failure.value='AI 解读未完成，请检查默认模型和服务连接。'+
    (data?.requestId?' 请求标识：'+data.requestId:'')
 }
 finally{if(request===job)busy.value=false}
}
</script>
<template>
<div class="pulse">
 <div class="metrics">
  <div><small>BTC 永续 · 10 秒读取</small><strong>{{fmt(live?.last)}}</strong><span>{{live?time(live.datetime)+' 北京时间':'等待有效报价'}}</span></div>
  <div><small>距下次 4H 收盘</small><strong>{{remaining}}</strong><span>{{time(cutoff+H4)}} 北京时间</span></div>
  <div><small>最近收盘 · MA20 / MA99</small><strong>{{current?.cross||'等待连续行情'}}</strong><span>{{fmt(current?.fast)}} / {{fmt(current?.slow)}}</span></div>
  <div><small>历史压力净收益最高 · USDT</small><strong>{{fmt(ranking[0]?.[1].vnStress)}}</strong><span>{{leaders||'暂无报告'}}</span></div>
 </div>
 <p v-if="change" role="status">较上一份 {{time(change.from)}} 报告，原版滚动压力净收益变化 {{fmt(change.delta)}} USDT，窗口内交叉数变化 {{fmt(change.signals)}}。窗口变化不计为新增盈利。</p>
 <p v-if="report?.forward">前向已观察 {{report.forward.observedBars??'—'}} 根 · 错过 {{report.forward.missed??'—'}} 根 · 原版完整平仓 {{report.forward.accounts.baseline?.closedTrades??'—'}} 笔。实时价格不改变收盘信号。</p>
 <p v-if="batch">本次 BTC 4H 候选复测 · 有效 {{batch.cases.length}} 组，未计入 {{batch.excluded}} 组。<template v-if="batch.cases.length">压力净收益最高 {{batch.cases[0].id}}　{{fmt(batch.cases[0].stressNetPnl)}} USDT。不同窗口和仓位不与融合组混排。</template></p>
 <p v-else-if="compact">仅 BTC 永续 4H 复测结果参与本页联合解读。修改复测设置会清空上次结果。</p>
 <div class="actions">
  <RouterLink class="outline-action" v-if="compact" to="/quant-research?tab=fusion">查看完整融合报告</RouterLink>
  <RouterLink v-else class="outline-action" to="/quant-research?tab=candidates&fusion=btc#btc-fusion">带入 BTC 4H 候选复测</RouterLink>
  <button v-if="compact" type="button" class="outline-action" @click="$emit('settings')">前往复测设置</button>
  <button v-if="canAnalyze" type="button" class="primary-action" :disabled="busy||!reportReady" @click="explain">{{busy?'分析中…':batch?'AI 联合解读':'AI 解读报告'}}</button>
 </div>
 <p v-if="canAnalyze">{{reportReady?'点击后将行情、融合和匹配的复测摘要发送给默认模型，可能产生费用。结果随证据变更失效。':'等待有效报告后可使用 AI 解读。'}}</p>
 <p v-if="failure" role="alert">{{failure}} <RouterLink to="/system/llm">AI 服务</RouterLink></p>
 <article v-if="answer"><b>{{answer.model}} · {{time(answer.capturedAt)}} 快照 · 仅供研究</b>
   <div v-if="answer.meta" class="answer-meta"><span>请求 {{answer.meta.requestId}}</span><span>{{answer.meta.cost}}</span>
     <span v-if="answer.meta.cacheHit">缓存命中</span><span v-if="answer.meta.degraded">降级返回</span>
     <RouterLink :to="{path:'/system/llm',query:{requestId:answer.meta.requestId}}">查看调用记录</RouterLink></div>
   <p>{{answer.text}}</p></article>
</div>
</template>
<style scoped>
.pulse{min-width:0;display:grid;gap:12px}
.metrics{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(205px,100%),1fr));gap:10px}
.metrics div,article{padding:14px;background:#f3f7fd;border-radius:8px;display:grid;gap:6px;align-content:start}
strong{font-size:20px;font-variant-numeric:tabular-nums}
span,small,p{font-size:13px;color:var(--muted);margin:0;line-height:1.6}
.actions{display:flex;flex-wrap:wrap;gap:10px}
article p{white-space:pre-wrap;overflow-wrap:anywhere;color:var(--ink)}
.answer-meta{display:flex;flex-wrap:wrap;gap:6px;font-size:12px}
</style>
