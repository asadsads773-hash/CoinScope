<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { init, use, type ECharts } from 'echarts/core'
import { CandlestickChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, MarkAreaComponent, MarkPointComponent, MarkLineComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import api from '../utils/api'
import { normalizeBoard } from '../utils/decisionSnapshot.js'

use([CandlestickChart,GridComponent,TooltipComponent,MarkAreaComponent,MarkPointComponent,MarkLineComponent,CanvasRenderer])
type Bar={t:number,o:number,c:number,h:number,l:number}
type Stats={n:number,wins:number,lower:number,upper:number,mean:number,stress:number,drawdown:number}
type Study={start:number,valid:number,split:number,end:number,rule:{hours:number,exit:string,filter:number},train:Stats,validation:Stats,holdout:Stats,tested:number,threshold:number}
type Setup={side:number,entry:number,stop:number,target:number,shape:string,reasons:string[],support:number,resistance:number,width:number}
type Snapshot={instId:string,cutoff:number,expires:number,state:string,waiting:string,setup?:Setup,probability?:number,review?:string,outcome?:string}
type Gate={side?:string,passed?:boolean,threshold?:number,baseThreshold?:number,volatilityPenalty?:number,probability?:number|null,holdoutLower?:number,trainSamples?:number,validationSamples?:number,holdoutSamples?:number,trainStress?:number,validationStress?:number,holdoutStress?:number,trainDrawdown?:number,validationDrawdown?:number,holdoutDrawdown?:number,stabilityGap?:number,corePipelineReady?:boolean,failures?:string[]}
type PipelineStage={id:string,label:string,status:string,detail:string}
type Item=Snapshot & {evidence?:{marketJob?:string,regime?:string,factors?:Record<string,number>},bars:number,chart?:Bar[],history:Snapshot[],longStudy?:Study,shortStudy?:Study,aiState?:string,fundingCount?:number,decisionStatus?:string,profitabilityGate?:{long?:Gate,short?:Gate},corePipeline?:PipelineStage[]}
const props=defineProps<{asset?:string,initial?:string,compact?:boolean}>()
const names:Record<string,string>={BTC:'比特币',XAU:'黄金',QQQ:'纳指 100',SPY:'标普 500'}
const rows=ref<Item[]>([]), error=ref(false), now=ref(0), chosen=ref(props.initial||''), selected=ref<number>()
const symbol=(item:Snapshot)=>item.instId.split('-')[0] || ''
const current=computed(()=>rows.value.find(r=>symbol(r)===(props.asset||chosen.value)) || (props.asset?undefined:rows.value[0]))
const focus=computed(()=>current.value?.history.find(h=>h.cutoff===selected.value) || current.value)
const historical=computed(()=>focus.value!==current.value)
const stale=(r:Snapshot)=>r.expires<=now.value || r.cutoff>now.value
const direction=(r:Snapshot,history=false)=>{
  if(!history && stale(r))return '等待更新'
  const decision=(r as Item).decisionStatus
  if(decision==='LONG') return '做多'+(r.state==='REVIEW'?' · 待复核':'')
  if(decision==='SHORT') return '做空'+(r.state==='REVIEW'?' · 待复核':'')
  if(!['REVIEW','OBSERVE'].includes(r.state) || !r.setup || ![1,-1].includes(r.setup.side))return '观望'
  return (r.setup.side===1?'做多':'做空')+(r.state==='REVIEW'?' · 待复核':' · 观察')
}
const price=(n:number)=>n.toLocaleString('zh-CN',{maximumFractionDigits:4})
const pct=(n?:number)=>typeof n==='number' && n>=0 && n<=1 ? Math.round(n*100)+'%':'概率待验证'
const time=(t:number)=>new Date(t).toLocaleString('zh-CN',{timeZone:'Asia/Shanghai',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',hour12:false})
const visible=computed(()=>focus.value && (historical.value||!stale(focus.value)) ? focus.value.setup:undefined)
const active=computed(()=>visible.value?.side && focus.value && ['REVIEW','OBSERVE'].includes(focus.value.state))
const gateFor=(item:Item|undefined,side:number)=>side>0?item?.profitabilityGate?.long:item?.profitabilityGate?.short
const gateLabel=(gate?:Gate)=>gate?.passed?'通过':gate?.corePipelineReady===false?'核心链未完成':'未通过'
const gateTone=(gate?:Gate)=>gate?.passed?'good':gate?.corePipelineReady===false?'muted':'bad'
const chartEl=ref<HTMLDivElement>()
let chart:ECharts|undefined, observer:ResizeObserver|undefined, timer:number, tick:number, start=0, server=0
const abort=new AbortController()
async function load(){
  try{
    const {data}=await api.get('/crypto/decisions',{timeout:12000,signal:abort.signal})
    const validated=normalizeBoard(data)
    server=data.now;start=performance.now();now.value=server
    rows.value=validated
    if(!chosen.value && rows.value[0])chosen.value=symbol(rows.value[0])
    error.value=false
  }catch{error.value=true;rows.value=[]}
}
const green='#00866b',red='#c64450'
function plot(){
  if(!chartEl.value || props.compact)return
  if(!chart){
    chart=init(chartEl.value)
    observer=new ResizeObserver(()=>chart?.resize())
    observer.observe(chartEl.value)
    chart.on('click',p=>{
      if(p.componentType==='markPoint')selected.value=Number(p.name)
    })
  }
  const data=current.value?.chart||[], s=visible.value
  if(!data.length){chart.clear();return}
  const points=[...(current.value?.history||[]),...(current.value&&!stale(current.value)?[current.value]:[])]
    .filter(r=>r.setup?.side && r.state!=='WAIT' && data.some(b=>b.t+900000===r.cutoff))
    .map(r=>({name:String(r.cutoff),coord:[data.findIndex(b=>b.t+900000===r.cutoff),r.setup!.entry],
      symbol:'arrow',symbolSize:17,symbolRotate:r.setup!.side===1?0:180,
      itemStyle:{color:r.cutoff!==focus.value?.cutoff?'#8796a9':r.setup!.side===1?green:red}}))
  const band=(n:number,color:string)=>[{yAxis:n-s!.width,itemStyle:{color}},{yAxis:n+s!.width}]
  const lines=active.value&&s?[['参考',s.entry],['失效',s.stop],['目标',s.target]].map(([name,n])=>
    ({name,yAxis:n,lineStyle:{color:name==='失效'?red:name==='目标'?green:'#5671a2'}})):[]
  const extents=data.flatMap(b=>[b.l,b.h])
  if(s) extents.push(s.support-s.width,s.resistance+s.width)
  if(active.value && s)extents.push(s.stop,s.target)
  const min=Math.min(...extents),max=Math.max(...extents),pad=(max-min)*.09
  chart.setOption({
    animation:false,grid:{top:12,right:74,bottom:28,left:10},
    xAxis:{type:'category',data:data.map(b=>time(b.t)),axisLabel:{color:'#72839c',hideOverlap:true},axisTick:{show:false}},
    yAxis:{type:'value',scale:true,position:'right',min:min-pad,max:max+pad,splitNumber:5,axisLabel:{color:'#72839c',formatter:(v:number)=>price(v)},splitLine:{lineStyle:{color:'#899ab52a'}}},
    tooltip:{trigger:'axis',confine:true,renderMode:'richText'},
    series:[{type:'candlestick',name:'15 分钟',data:data.map(b=>[b.o,b.c,b.l,b.h]),
      itemStyle:{color:green,color0:red,borderColor:green,borderColor0:red},
      markArea:{silent:true,data:s?[band(s.support,'#059e7824'),band(s.resistance,'#da526324')]:[]},
      markLine:{silent:true,symbol:'none',data:lines,label:{position:'insideEndTop',formatter:'{b} {c}'}},
      markPoint:{data:points,label:{show:false}}}]
  },true)
}
watch([current,focus,visible],()=>nextTick(plot))
watch(()=>props.asset,()=>{selected.value=undefined})
onMounted(()=>{void load();timer=window.setInterval(load,30000);tick=window.setInterval(()=>{now.value=server+performance.now()-start},1000)})
onBeforeUnmount(()=>{abort.abort();clearInterval(timer);clearInterval(tick);observer?.disconnect();chart?.dispose()})
</script>
<template>
<section class="decision" :class="{compact}">
  <div class="heading"><h2>多空决策</h2><span>仅研究 · 不下单</span></div>
  <div v-if="error" role="alert">指标暂不可用，已停止显示方向。<button @click="load">重试</button></div>
  <p v-else-if="!current" role="status">正在读取服务器记录…</p>
  <div v-if="!compact && rows.length" class="markets">
    <button v-for="item in rows" :key="item.instId" :aria-pressed="current===item" @click="chosen=symbol(item);selected=undefined">
      <b>{{symbol(item)}} <small>{{names[symbol(item)]}}</small></b>
      <span>{{direction(item)}}</span>
      <small>{{stale(item)?'概率待验证':pct(item.probability)}}</small>
    </button>
  </div>
  <div class="split">
    <div v-if="!compact" v-show="current?.chart?.length" class="plot">
      <div class="caption"><span><b>{{current?.instId}}</b> · 15 分钟收盘</span> <span>4 小时区域　<i>支撑</i> / <em>阻力</em></span></div>
      <div ref="chartEl" class="candles" role="img" aria-label="15 分钟 K 线、4 小时支撑阻力及已记录的确认位置"></div>
    </div>
    <div class="summary" v-if="focus && current" aria-live="polite">
      <button v-if="historical" @click="selected=undefined">历史回看 · 返回当前</button>
      <small>{{symbol(current)}} · {{focus.cutoff?time(focus.cutoff)+' 北京时间':'等待首次扫描'}}</small>
      <div class="headline"><strong :class="active?(visible?.side===1?'long':'short'):''">{{direction(focus,historical)}}</strong>
        <b>{{active?pct(focus.probability):'概率待验证'}}</b></div>
      <template v-if="visible">
        <div v-if="active" class="prices">
          <span>参考入场<b>{{price(visible.entry)}}</b></span>
          <span>失效<b>{{price(visible.stop)}}</b></span>
          <span>目标<b>{{price(visible.target)}}</b></span>
        </div>
        <div v-else class="levels"><i>支撑 {{price(visible.support-visible.width)}} – {{price(visible.support+visible.width)}}</i>
          <em>阻力 {{price(visible.resistance-visible.width)}} – {{price(visible.resistance+visible.width)}}</em></div>
        <p v-for="reason in visible.reasons" :key="reason">{{reason}}</p>
      </template>
      <p v-if="!focus.cutoff">{{focus.waiting}}</p>
      <p v-else-if="!historical && stale(focus)">记录过期，等待下一次扫描。</p>
      <p v-else-if="!visible?.reasons.includes(focus.waiting)">{{focus.waiting}}</p>
      <p v-if="historical">{{focus.outcome || '尚无完整回放结果'}}</p>
      <p v-if="focus.review && (historical || !stale(focus))">AI 复核 · {{focus.review}}</p>
      <small v-if="active">样本外净盈利概率 · {{historical?'已过期':'有效至 '+time(focus.expires)}}</small>
      <RouterLink v-if="compact" :to="{path:'/quant-research',query:{asset:symbol(current)}}">查看指标与验证依据 →</RouterLink>
    </div>
  </div>
  <template v-if="current && !compact">
    <div class="history" v-if="current.history.length">
      <button @click="selected=undefined">当前</button>
      <button v-for="h in current.history" :key="h.cutoff" @click="selected=h.cutoff" :aria-pressed="selected===h.cutoff">{{time(h.cutoff)}} {{direction(h,true)}}</button>
    </div>
    <details>
      <summary>查看当前验证依据与样本</summary>
      <p>已收盘 {{current.bars || 0}} 根 · 已结算资金费率 {{current.fundingCount || 0}} 条 · {{current.aiState==='DONE'?'AI 已复核':current.aiState==='UNCONFIGURED'?'未配置默认 AI 连接':current.aiState?'AI 暂不可用':'本期无 AI 复核'}} </p>
      <p v-if="current.evidence">4 小时研究任务 {{current.evidence.regime==='trend'?'趋势':current.evidence.regime==='range'?'震荡':current.evidence.marketJob==='SUCCEEDED'?'状态未确认':'等待有效结果'}} · 15 分钟因子分位　动量 {{pct(current.evidence.factors?.momentum)}}　偏离 {{pct(current.evidence.factors?.deviation)}}　波动 {{pct(current.evidence.factors?.volatility)}}</p>
      <div v-if="current.profitabilityGate" class="gate-grid" aria-label="动态可盈利门禁">
        <article v-for="side in [1,-1]" :key="side" class="gate-card" :class="gateTone(gateFor(current,side))">
          <div class="gate-head"><b>{{side>0?'多头':'空头'}}动态门禁</b><strong>{{gateLabel(gateFor(current,side))}}</strong></div>
          <p>概率 {{pct(gateFor(current,side)?.probability ?? undefined)}} · 门槛 {{pct(gateFor(current,side)?.threshold ?? undefined)}} · 留出下界 {{pct(gateFor(current,side)?.holdoutLower ?? undefined)}}</p>
          <p>样本 {{gateFor(current,side)?.trainSamples ?? 0}} / {{gateFor(current,side)?.validationSamples ?? 0}} / {{gateFor(current,side)?.holdoutSamples ?? 0}} · 稳定性差 {{pct(gateFor(current,side)?.stabilityGap ?? undefined)}}</p>
          <p>双倍成本 {{(gateFor(current,side)?.holdoutStress ?? 0).toFixed(3)}} USDT · 回撤 {{(gateFor(current,side)?.holdoutDrawdown ?? 0).toFixed(3)}} USDT</p>
          <ul v-if="gateFor(current,side)?.failures?.length && gateFor(current,side)?.failures?.[0] !== '无'"><li v-for="failure in gateFor(current,side)?.failures" :key="failure">{{failure}}</li></ul>
        </article>
      </div>
      <div v-if="current.corePipeline?.length" class="pipeline-grid" aria-label="核心研究流水线">
        <div v-for="stage in current.corePipeline" :key="stage.id" class="pipeline-stage">
          <span :class="stage.status==='READY'?'ready':'waiting'">{{stage.status==='READY'?'已完成':'等待'}}</span>
          <b>{{stage.label}}</b><small>{{stage.detail}}</small>
        </div>
      </div>
      <div class="studies">
        <template v-for="(study,index) in [current.longStudy,current.shortStudy]" :key="index">
          <div v-if="study">
            <b>{{index?'空头':'多头'}} · {{study.tested}} 组候选</b>
            <p>训练 {{study.train.n}} 笔 · 验证 {{study.validation.n}} 笔 · 留出 {{study.holdout.n}} 笔</p>
            <p>留出期 {{time(study.split)}} 至 {{time(study.end)}}</p>
            <p v-if="study.train.n>=15">{{['基础形态','顺势','放量','顺势放量'][study.rule.filter]}} · {{study.rule.hours}} 小时 · {{study.rule.exit==='FIXED'?'固定止盈止损':study.rule.exit==='TRAIL'?'移动止损':'分批止盈'}}</p>
            <p v-else>训练样本不足，保留基准规则。</p>
            <p v-if="study.holdout.n">留出段平均净收益 {{study.holdout.mean.toFixed(3)}} USDT · 双倍成本 {{study.holdout.stress.toFixed(3)}} USDT</p>
            <p v-if="study.holdout.n>=30">历史胜率 95% 区间 {{pct(study.holdout.lower)}} – {{pct(study.holdout.upper)}}</p>
          </div>
        </template>
      </div>
      <p>按市场和方向分别统计，周一 UTC 更新。训练、验证、留出初始各 42、14、21 天，随整周数据累积扩展至合计 52 周，最少 15、10、30 笔不重叠样本。验证与留出胜率相差超过 15 个百分点时暂停显示概率。</p>
      <p>以次根开盘回放，单边假设手续费 5 基点、滑点 2 基点，按历史结算费率估算资金费，同根先计止损。以 200 USDT 为资金上限、1 USDT 为单笔计划风险。概率为留出段净盈利频率的平滑估计，未验证实际成交。</p>
    </details>
  </template>
</section>
</template>
<style scoped>
.decision{min-width:0;display:grid;gap:16px;padding:20px;border:1px solid var(--line);border-radius:14px;background:var(--panel,#fff);font-size:14px;font-variant-numeric:tabular-nums;line-height:1.55}
.heading,.headline,.caption{display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap}
h2,.summary p,.studies p{margin:0}h2{font-size:18px}.heading span,.caption,small,summary,.history{font-size:12px;color:var(--muted)}
.markets,.studies{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:10px}
.decision button,.studies>div{display:grid;gap:4px;padding:12px;text-align:left;border:1px solid var(--line);border-radius:10px;background:transparent;color:inherit;cursor:pointer;font-size:inherit}
.decision button:hover,.decision button[aria-pressed=true]{border-color:var(--accent);background:color-mix(in srgb,var(--accent) 6%,transparent)}
.markets span{font-size:16px;font-weight:600}
.split{display:flex;gap:20px;align-items:center}.plot{flex:1;min-width:0}.candles{height:320px;width:100%}
.summary{flex:0 1 330px;display:grid;gap:12px;overflow-wrap:anywhere}.compact .summary{flex:1}
.headline strong{font-size:23px}.headline b{font-size:16px}.prices{display:flex;gap:12px;flex-wrap:wrap}
.prices span{font-size:12px;color:var(--muted)}.prices b{display:block;font-size:15px}
.levels{display:grid;gap:4px}i,.long{font-style:normal;color:#00866b}em,.short{font-style:normal;color:#c64450}
.studies{grid-template-columns:repeat(2,minmax(0,1fr))}.studies>div{cursor:default}.history{display:flex;gap:6px;overflow:auto}.history button{white-space:nowrap;padding:7px}
.gate-grid,.pipeline-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:10px;margin-top:12px}.gate-card,.pipeline-stage{padding:10px;border:1px solid var(--line);border-radius:9px;background:color-mix(in srgb,var(--panel,#fff) 88%,var(--accent) 12%)}.gate-card.bad{border-color:#c64450}.gate-card.muted{border-color:#b17b16}.gate-head{display:flex;justify-content:space-between;gap:8px}.gate-card.good strong,.pipeline-stage .ready{color:#00866b}.gate-card.bad strong,.pipeline-stage .waiting{color:#c64450}.gate-card.muted strong{color:#a56d00}.gate-card p{margin:5px 0 0;font-size:12px}.gate-card ul{margin:6px 0 0;padding-left:18px;font-size:12px}.pipeline-grid{grid-template-columns:repeat(3,minmax(0,1fr))}.pipeline-stage{display:grid;gap:3px;background:transparent}.pipeline-stage span{font-size:11px}.pipeline-stage small{color:var(--muted);line-height:1.4}
details{padding-top:12px;border-top:1px solid var(--line);font-size:13px}summary{cursor:pointer;font-size:14px}
@media(max-width:940px){.split{display:grid;grid-template-columns:minmax(0,1fr)}.summary{grid-row:1}.markets{grid-template-columns:repeat(2,minmax(0,1fr))}.decision{padding:12px;gap:12px}.candles{height:250px}.studies,.gate-grid,.pipeline-grid{grid-template-columns:1fr}}
</style>
