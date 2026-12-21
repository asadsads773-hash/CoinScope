<script setup>
import {computed,onMounted,onBeforeUnmount,shallowRef} from 'vue'
import api from '../utils/api'
const props=defineProps({snapshot:Object,embedded:Boolean})
const loaded=shallowRef(null)
const data=computed(()=>props.embedded?props.snapshot:loaded.value)
const labels={WAIT:'等收盘确认',QUEUED:'已登记',OVERLAP:'窗口重叠，跳过',MISSED:'迟到，跳过',STOP:'失效退出',TARGET:'目标退出',TIME:'到期退出',SKIPPED:'开盘越界，跳过'}
const pct=n=>Number.isFinite(n)?(n*100).toFixed(3)+'%':'—'
const time=t=>new Date(t).toLocaleString('zh-CN',{timeZone:'Asia/Shanghai',hour12:false})
const controller=new AbortController()
let timer
async function refresh(){
 if(document.hidden)return
 try{loaded.value=(await api.get('/quant/research/monitor',{signal:controller.signal})).data}
 catch{loaded.value=null}
}
onMounted(()=>{if(!props.embedded){refresh();timer=setInterval(refresh,60000)}})
onBeforeUnmount(()=>{controller.abort();clearInterval(timer)})
</script>
<template>
<section id="plan-shadow" class="panel plan-shadow" aria-label="4H 计划独立模拟">
 <header><strong>旧版 4H 计划 · 历史对照</strong><RouterLink v-if="!embedded" to="/">查看工作台 ↗</RouterLink></header>
 <p v-if="!data?.plans">等待服务器同步独立计划账本</p>
 <template v-else>
  <p>{{time(data.archivedAt || data.at)}} 北京时间 · {{Math.abs(Date.now()-data.at)>180000?'快照已过期':'旧版研究账本'}} · 不下交易所订单</p>
  <div class="cards">
   <div v-for="s in ['BTC','XAU','QQQ']" :key="s">
    <strong>{{s}}</strong>
    <template v-if="data.plans[s]">
     <b>{{['空 · ','','多 · '][1+data.plans[s].current?.side]}}{{labels[data.plans[s].current?.state]||'等待本期数据'}}</b>
     <span>待结 {{data.plans[s].pending}} · 已结 {{data.plans[s].trades}} · 缺档 {{data.plans[s].gaps}}</span>
     <span>累计净收益 {{pct(data.plans[s].net)}}</span>
     <span v-if="data.plans[s].last">最近处理 · {{labels[data.plans[s].last.state]}} {{pct(data.plans[s].last.net)}}</span>
    </template>
    <span v-else>账本不可用</span>
   </div>
  </div>
 </template>
 <details><summary>规则与费用</summary>仅记录及时且双侧区域有效的已确认计划。延迟一根 4H 开盘模拟，半仓、每次预留三根，跳空越界不入场。同根触及两端优先计失效，单边成本假设 14 基点，含历史资金费估算。按日延迟结算，无盘口成交保证。</details>
 <RouterLink v-if="embedded" to="/quant-strategies#plan-shadow">查看 V12 统一影子账户 ↗</RouterLink>
</section>
</template>
<style scoped>
.plan-shadow{min-width:0;padding:14px 18px;scroll-margin-top:80px;font-size:13px}
header{display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap}
.cards{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(200px,100%),1fr));gap:8px}
.cards>div{background:var(--paper);padding:10px;border-radius:6px;display:grid;gap:5px}
p,details,span{font-size:12px;color:var(--muted);line-height:1.65}
p,details{margin:7px 0}a{color:var(--accent)}summary{cursor:pointer}
</style>
