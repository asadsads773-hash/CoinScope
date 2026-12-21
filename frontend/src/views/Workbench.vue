<script setup>
import {ref,computed,onMounted,onBeforeUnmount,watch,shallowRef} from 'vue'
import {useRoute,useRouter} from 'vue-router'
import api from '../utils/api'
import {authSession} from '../utils/authSession'
import {marketFrame,chartPeriods,periodEnd} from '../utils/marketFrame'
import {STRUCTURE_VERSION} from '../utils/structure4h'
import DecisionIndicator from '../components/DecisionIndicator.vue'
import PricePlot from '../components/WorkbenchPlot.vue'
import AccountDesk from '../components/AccountDesk.vue'

const route=useRoute(),router=useRouter()
const props=defineProps({factorPanel:Boolean,visible:{type:Boolean,default:true}})
const variant=computed(()=>props.factorPanel?'C':route.meta.variant)
watch(()=>props.visible,visible=>{
 if(visible)refresh()
 else {cancelRefresh();dialog.value='';clearInterval(timer);playing.value=false}
})
const real = computed(()=>route.query.env==='real' && authSession.value.user?.canTrade===true && !authSession.value.user?.readOnly)
const ASSET_META={
 BTC:{name:'比特币',instId:'BTC-USDT-SWAP',relationship:'BTC 永续衍生品（非现货）'},
 XAU:{name:'黄金',instId:'XAU-USDT-SWAP',relationship:'黄金代理 · XAU 永续（非现货黄金）'},
 QQQ:{name:'纳指 ETF',instId:'QQQ-USDT-SWAP',relationship:'纳指 100 ETF 代理 · QQQ 永续（非 ETF 本身）'},
 SPY:{name:'标普 ETF',instId:'SPY-USDT-SWAP',relationship:'标普 500 ETF 代理 · SPY 永续（非 ETF 本身）'},
}
const assets=Object.keys(ASSET_META)
const assetIds=assets.map(s=>ASSET_META[s].instId).join(',')
const sym=computed(()=>assets.includes(route.query.asset)?route.query.asset:'BTC')
const frames=shallowRef({}),data=shallowRef(null),busy=ref(false),now=ref(Date.now())
const availability=ref({}),availabilityLoaded=ref(false),availabilityError=ref('')
const frameErrors=ref({})
const period=ref(typeof route.query.period==='string'&&Object.hasOwn(chartPeriods,route.query.period)?route.query.period:'4H')
const end=computed(()=>periodEnd(now.value,variant.value==='C'?'4H':period.value))
watch(period,()=>{
 cancelRefresh()
 frames.value={}
 dialog.value=''
 refresh()
})
const report=computed(()=>data.value?.report)
const market=computed(()=>markets.value[sym.value])
const markets=computed(()=>Object.fromEntries(assets.filter(s=>frames.value[s]?.end===end.value)
 .map(s=>[s,frames.value[s]])))
const fresh=computed(()=>data.value?.end===periodEnd(now.value,'4H')&&Math.abs(now.value-data.value.at)<180000)
const stamp=t=>{
 const value=typeof t==='number'?t:Date.parse(t)
 return Number.isFinite(value)?new Date(value).toLocaleString('zh-CN',{timeZone:'Asia/Shanghai',hour12:false}):'未知'
}
const layers=ref(true),dialog=ref(''),stress=ref(false),chosen=ref(8),playing=ref(false)
const replay=ref(0)
const total=computed(()=>report.value?.folds?.length||0)
const openAsset=asset=>router.push({name:'dashboard',query:{asset,period:period.value,env:route.query.env}})
const availabilityStates=new Set(['available','inactive','missing','unavailable'])
const observationStates=new Set(['OPPORTUNITY','NO_SIGNAL','REJECTED','UNAVAILABLE'])
const historySources=new Set(['api','mixed','database'])
const historyFields=['candles','instId','bar','source','apiCandles','databaseCandles','nextBefore','hasMore','warning']
const normalizeInstId=value=>typeof value==='string'?value.trim().toUpperCase():''
const normalizeBar=value=>{
 if(typeof value!=='string')return ''
 const normalized=value.trim().toUpperCase()
 return Object.keys(chartPeriods).find(key=>key.toUpperCase()===normalized)||''
}
const validHistoryPage=(page,requestedInstId,requestedBar)=>{
 if(!page||typeof page!=='object'||Array.isArray(page))return false
 if(!historyFields.every(key=>Object.hasOwn(page,key)))return false
 const instId=normalizeInstId(requestedInstId),bar=normalizeBar(requestedBar)
 if(!instId||!bar||typeof page.instId!=='string'||normalizeInstId(page.instId)!==instId)return false
 if(typeof page.bar!=='string'||normalizeBar(page.bar)!==bar)return false
 if(!Array.isArray(page.candles)||!historySources.has(page.source))return false
 if(!Number.isInteger(page.apiCandles)||page.apiCandles<0
  ||!Number.isInteger(page.databaseCandles)||page.databaseCandles<0
  ||page.apiCandles+page.databaseCandles!==page.candles.length)return false
 if(page.source==='api'&&(page.apiCandles===0||page.databaseCandles!==0))return false
 if(page.source==='database'&&page.apiCandles!==0)return false
 if(page.source==='mixed'&&(page.apiCandles===0||page.databaseCandles===0))return false
 if(page.nextBefore!==null&&(!Number.isSafeInteger(page.nextBefore)||page.nextBefore<=0))return false
 if(typeof page.hasMore!=='boolean'||page.hasMore&&page.nextBefore===null)return false
 if(page.warning!==null&&typeof page.warning!=='string')return false
 if(!page.candles.length&&(page.nextBefore!==null||page.hasMore))return false
 const oldest=page.candles.length?Date.parse(page.candles[0]?.datetime):null
 return !Number.isFinite(oldest)||page.nextBefore===oldest
}
const validAvailability=data=>data&&typeof data==='object'&&!Array.isArray(data)
 &&assets.every(s=>availabilityStates.has(data[ASSET_META[s].instId]))
let job,poll,clock
const stale=req=>!req||job!==req||req.signal.aborted
function cancelRefresh(){
 job?.abort()
 job=undefined
 busy.value=false
}
async function refresh(force=false){
 if(!props.visible||busy.value)return
 const req=job=new AbortController()
 const signal=req.signal
 busy.value=true
 now.value=Date.now()
 const bar=period.value, cutoff=end.value, labOnly=variant.value==='C'
 if(variant.value!=='C'){
  availability.value={}
  availabilityLoaded.value=false
  availabilityError.value=''
 }
 try{
  const monitor=!labOnly?null:api.get('/quant/research/monitor',{signal}).then(r=>{
   if(!stale(req))data.value=r.data
  }).catch(()=>{if(!stale(req))data.value=null})
  const contracts=!labOnly?api.get('/crypto/instrument-availability',{params:{instIds:assetIds},signal,timeout:30000}).then(r=>{
   if(stale(req))return
   if(!validAvailability(r.data))throw Error()
   availability.value=r.data
   availabilityLoaded.value=true
  }).catch(()=>{if(!stale(req)){availability.value={};availabilityLoaded.value=true;availabilityError.value='合约可交易状态暂不可用，已停止生成计划。'}}):null
  const candles=variant.value==='C'?[]:assets.map(async s=>{
   try{
    const instId=ASSET_META[s].instId
    const r=await api.get('/crypto/'+instId+'/history/page',{params:{bar,limit:300},signal,timeout:30000})
    if(stale(req))return
    if(!validHistoryPage(r.data,instId,bar))throw Error()
    const page=r.data
    const frame={...marketFrame(page.candles,cutoff,bar,true),instId:normalizeInstId(page.instId),
     bar:normalizeBar(page.bar),source:page.source,warning:page.warning,apiCandles:page.apiCandles,
     databaseCandles:page.databaseCandles,nextBefore:page.nextBefore,hasMore:page.hasMore,receivedAt:Date.now()}
    if(!stale(req)){
     frames.value={...frames.value,[s]:frame}
     frameErrors.value={...frameErrors.value,[s]:''}
    }
   }catch(error){
    if(!stale(req)){
     frames.value={...frames.value,[s]:undefined}
     frameErrors.value={...frameErrors.value,[s]:'K 线暂不可用'}
    }
    throw error
   }
  })
  await Promise.allSettled([monitor,contracts,...candles])
 }finally{if(job===req){job=undefined;busy.value=false;if(labOnly&&variant.value!=='C')refresh()}}
}
watch(variant,()=>{
 dialog.value=''
 if(variant.value!=='C'&&!busy.value)refresh()
})
watch(()=>report.value?.digest,()=>{clearInterval(timer);playing.value=false;replay.value=total.value;chosen.value=Math.max(0,(report.value?.ranking?.length||1)-1)})
onMounted(()=>{
 refresh()
 poll=setInterval(()=>refresh(),60000)
 clock=setInterval(()=>{now.value=Date.now()},5000)
 window.addEventListener('keydown',key)
})
function key(e){if(e.key==='Escape')dialog.value=''}
onBeforeUnmount(()=>{cancelRefresh();[poll,clock,timer].forEach(clearInterval);window.removeEventListener('keydown',key)})
const title=Object.fromEntries(Object.entries(ASSET_META).map(([key,value])=>[key,value.name]))
const price=n=>n.toLocaleString('en-US',{maximumFractionDigits:2,minimumFractionDigits:2})
const pct=n=>!Number.isFinite(n)?'—':(n>0?'+':'')+(n*100).toFixed(2)+'%'
const close=m=>m.bars.at(-1).close
const ret=m=>{
 const last=m.bars.at(-1)
 const before=m.bars.find(b=>Date.parse(b.datetime)===Date.parse(last.datetime)-(period.value==='1W'?7*86400000:86400000))
 return before?last.close/before.close-1:NaN
}
const changeLabel=computed(()=>period.value==='1W'?'7 天':'24 小时')
const availabilityLabel=source=>{
 if(!availabilityLoaded.value)return '状态未确认'
 return {available:'可交易',inactive:'已暂停',missing:'合约缺失',unavailable:'状态不可用'}[availability.value[ASSET_META[source].instId]]||'状态不可用'
}
const tradable=source=>availabilityLoaded.value&&availability.value[ASSET_META[source].instId]==='available'
const sourceLabel=m=>({api:'OKX 历史接口',database:'本地归档',mixed:'OKX + 本地归档'}[m?.source]||'未知')
const delayLabel=m=>{
 const cutoff=m?.lastClosedAt??m?.dataCutoff
 if(!Number.isFinite(cutoff))return '未知'
 const seconds=Math.max(0,Math.floor((now.value-cutoff)/1000))
 if(seconds<60)return seconds+' 秒'
 if(seconds<3600)return Math.floor(seconds/60)+' 分 '+seconds%60+' 秒'
 return Math.floor(seconds/3600)+' 小时 '+Math.floor(seconds%3600/60)+' 分'
}
const tone=n=>n>0?'up':n<0?'down':''
const sides=['support','resistance']
const formula=r=>r?(r[0]/6)+' 日'+(r[1]>0?'动量':'反转')+(r[2]?' · 放量':''):'滚动选择'
const rows=computed(()=>report.value.ranking.map((r,i)=>({...r[stress.value?'stress':'normal'],i,name:formula(r.rule),rule:r.rule})))
const ranked=computed(()=>[...rows.value,{i:rows.value.length,name:'空仓基准',net:0,drawdownAtExit:0,activeDays:0}].sort((a,b)=>b.net-a.net))
const current=computed(()=>rows.value[chosen.value])
let timer
function play(){
 clearInterval(timer)
 if(playing.value){playing.value=false;return}
 if(replay.value===total.value)replay.value=0
 playing.value=true
 timer=setInterval(()=>{if(++replay.value===total.value){clearInterval(timer);playing.value=false}},900)
}

</script>
<template>
<div class="workbench">
<header><h2 v-if="factorPanel">三市场因子竞争</h2><h1 v-else>{{route.meta.label}}</h1><span class="tag">{{factorPanel?'三市场因子':'四市场 · 只读观察'}}</span>
<div class="header-actions">
 <RouterLink v-if="variant==='A' && (authSession.user?.canTrade || authSession.user?.canTradeDemo)" class="link" :to="real?'/quant-real':'/quant-strategies'">{{real?'实盘管理':'模拟盘管理'}} →</RouterLink>
 <button type="button" :disabled="busy" @click="refresh(true)">{{busy?'读取中…':'刷新'}}</button>
</div>
<span class="time">{{factorPanel ? (data?.at?'快照 · '+stamp(data.at):'等待快照') : '已收盘数据截止 '+stamp(end)+' 北京时间'}}</span></header>
<AccountDesk v-if="variant==='A' && (authSession.user?.canTrade || authSession.user?.canTradeDemo)" />
<p v-if="variant==='C'&&!busy&&!fresh" role="alert">旧版因子快照缺失或过期，仅供回看。</p>
<p v-if="data?.alerts?.length" role="alert">监控告警 · {{data.alerts.join(" / ")}}</p><p v-if="variant!=='C'&&!busy&&Object.keys(markets).length<assets.length" role="alert">{{assets.filter(s=>!markets[s]).join('、')}} 行情不可用或缺少连续已收盘数据，请稍后刷新。</p>
<p v-if="availabilityError" role="alert">{{availabilityError}}</p>

<div v-if="variant!=='C'" class="periods" role="group" aria-label="K 线周期">
 <button v-for="(item,key) in chartPeriods" :key="key" :aria-pressed="period===key" @click="period=key">{{item.label}}</button>
 <small>{{busy?'读取中…':'左右拖动查看历史'}} · 已收盘数据截止 {{stamp(end)}}，形成中 K 线不参与计算</small>
</div>
<template v-if="variant==='A'">
<nav><button v-for="s in assets" :class="{selected:s===sym}" @click="openAsset(s)"><b>{{s}}</b><span class="asset-title">{{title[s]}}<small>{{ASSET_META[s].instId}} · {{availabilityLabel(s)}}</small></span><em v-if="markets[s]" :class="tone(ret(markets[s]))">{{pct(ret(markets[s]))}}</em></button><span>{{changeLabel}}涨跌</span></nav>
<template v-if="market">
<div class="desk">
 <section class="chart">
   <div class="row"><h2>{{sym}} / USDT <small>{{ASSET_META[sym].name}} · {{ASSET_META[sym].relationship}}</small></h2><strong class="quote">{{price(close(market))}}</strong><span class="spacer"></span><b class="tag">{{period}}</b>
   <button class="toggle" @click="layers=!layers" :aria-pressed="layers">{{layers?'✓':'＋'}} 支撑阻力</button></div>
   <div class="market-meta">
    <span><small>实际合约</small><b>{{ASSET_META[sym].instId}}</b></span>
    <span><small>可交易状态</small><b :class="tradable(sym)?'up':'down'">{{availabilityLabel(sym)}}</b></span>
    <span><small>行情来源</small><b>{{sourceLabel(market)}}<template v-if="Number.isFinite(market.apiCandles) || Number.isFinite(market.databaseCandles)"> · API {{market.apiCandles || 0}} / 本地 {{market.databaseCandles || 0}}</template></b></span>
    <span><small>数据延迟（距最近收盘）</small><b>{{delayLabel(market)}}</b></span>
    <span><small>区域算法</small><b>{{market.algorithmVersion || STRUCTURE_VERSION}}</b></span>
    <span><small>区域数据截止</small><b>{{stamp(market.dataCutoff || market.end)}}</b></span>
   </div>
   <p v-if="market.forming" class="forming-note" role="status">形成中 {{period}} K 线 · {{stamp(market.forming.datetime)}} 开 · 最新 {{price(market.forming.close)}} · 未参与区域、守住率和计划</p>
   <p v-if="market.warning" class="warning-note" role="status">{{market.warning}}</p>
   <PricePlot :key="sym+period" :period="period" :asset="market" :layer="layers"/>
   <div class="bands"><div v-for="(k,i) in sides"><span :class="i?'down':'up'">{{i?'阻力区':'支撑区'}}</span>
   <b v-if="market.zones[k]">{{price(market.zones[k].lower)}} – {{price(market.zones[k].upper)}}</b><b v-else>未形成有效区域</b></div></div>
 </section>
 <DecisionIndicator compact :asset="sym" />
 </div>
 </template>
 <DecisionIndicator v-else compact :asset="sym" />
 </template><template v-else-if="variant==='B'">
 <div class="row intro"><h2>四市场同步观察</h2><span>{{period}} · 已收盘行情</span></div>
 <div class="compare">
   <section v-for="(m,s) in markets" :key="s">
    <div class="row"><h2>{{s}}　{{title[s]}}</h2><span :class="tradable(s)?'up':'down'">{{availabilityLabel(s)}}</span></div>
    <div class="row"><strong class="quote">{{price(close(m))}}</strong><em :class="tone(ret(m))">{{changeLabel}} {{pct(ret(m))}}</em></div>
    <p class="contract-meta">{{ASSET_META[s].instId}} · {{ASSET_META[s].relationship}}<br>来源 {{sourceLabel(m)}} · 数据延迟 {{delayLabel(m)}} · 算法 {{m.algorithmVersion || STRUCTURE_VERSION}} · 截止 {{stamp(m.dataCutoff || m.end)}}</p>
    <p v-if="m.forming" class="forming-note">形成中 K 线 {{stamp(m.forming.datetime)}} 未参与计算。</p>
    <p v-if="m.warning" class="warning-note">{{m.warning}}</p>
    <small v-if="m.partial">数据不足 · 最后收盘 {{stamp(m.lastClosedAt)}}</small>
    <PricePlot :key="s+period" :period="period" compact :asset="m" layer/>
    <p v-for="(k,i) in sides" class="row"><b :class="i?'down':'up'">{{i?'阻力':'支撑'}}</b><strong>{{m.zones[k]?price(m.zones[k].lower)+' – '+price(m.zones[k].upper):'未确认'}}</strong></p>
    <button class="primary" @click="openAsset(s)">查看 {{s}} 多空决策 →</button>
   </section>
 </div>
 <DecisionIndicator />
 </template>
 <template v-else-if="report?.ranking?.length && total">
 <section>
 <div class="row"><h2>因子筛选回放</h2><span>{{report.ranking.length-1}} 个公式 · 42 天训练 · {{report.days}} 天滚动验证</span><button class="primary inline" @click="play">{{playing?'暂停回放':replay===total?'重新回放':'继续回放'}}</button></div>
 <div class="folds"><button v-for="(f,i) in report.folds" :class="{done:i<replay}" @click="replay=i+1"><small>窗口 {{i+1}}</small><b>{{i>=replay?'待回放':f.winner==null?'空仓':formula(rows[f.winner].rule)}}</b><em>{{i<replay?pct(f.result.net):'—'}}</em></button></div>
 <p>已回放 {{replay}} / {{total}} 窗口 · 基础成本结果 · {{stamp(report.first)}} 至 {{stamp(report.last)}} 开发样本，未通过独立终测</p>
 </section>
 <div class="desk research">
 <section><div class="row"><h2>策略竞争</h2><button class="toggle" :aria-pressed="stress" @click="stress=!stress">单边成本 {{stress?'0.28%':'0.14%'}} ⇄</button></div>
 <div class="rank labels"><span>公式</span><span>损益</span><span>净收益</span><span>平仓回撤</span></div>
 <button v-for="r in ranked" class="rank" :class="{selected:chosen===r.i}" @click="chosen=r.i"><b>{{r.name}}</b><span><i :style="{width:Math.abs(r.net)*650+'%'}"></i></span><em :class="tone(r.net)">{{pct(r.net)}}</em><em>{{pct(r.drawdownAtExit)}}</em></button></section>
 <section v-if="current"><h2>{{current.name}}</h2><p>{{current.rule?'固定公式':'每周按双倍成本训练结果重选，全部非正时空仓。'}}</p>
 <code>{{current.rule?(current.rule[1]<0?'−':'')+'sign(ln(Cₜ / Cₜ₋'+current.rule[0]+'))'+(current.rule[2]?' × 1[Vₜ > 前20根均量]':''):'选训练净收益最高的公式，非正时空仓'}}</code>
 <h3 :class="tone(current.net)">{{pct(current.net)}}</h3>
 <div class="row ledger" v-for="(n,k) in {'价格贡献':current.price,'资金费':current.carry,'交易成本':-current.cost}"><span>{{k}}</span><strong>{{pct(n)}}</strong></div>
 <p>模拟交易 {{current.activeDays}} 天 · {{current.net>0?'高于':current.net<0?'低于':'持平'}}空仓基准</p><button class="primary" @click="dialog='验证口径'">查看验证规则</button></section>
 <section v-else><h2>空仓基准</h2><h3>0.00%</h3><p>不持仓，无交易费，不计利息。</p></section>
 </div>
 </template>
<p v-else role="status">{{busy?'正在获取因子研究结果…':'暂无有效因子报告，稍后重试。'}}</p>
<div class="shade" v-if="dialog" @click.self="dialog=''"><section role="dialog" aria-modal="true" :aria-label="dialog"><div class="row"><h2>{{dialog}}</h2><button @click="dialog=''">关闭 ×</button></div>
<template><p>最近最多 300 根已收盘 K 线。逐根使用此前 60 根 {{period}} K 线生成区域，算法 {{STRUCTURE_VERSION}}；区域数据截止和信号开盘时间随结果保存。触及后固定当时区域，连续四根（含触及当根）收盘均未越过失效边界，记为守住。各侧独立统计并跳过重叠观察期。</p><p>形成中 K 线与未来 K 线不参与区域、守住率或计划；新增未来 K 线不会改写指定截止点的旧判断。历史守住率不等于下一次成功概率或交易胜率。样本较少，未作独立验证。</p><p>因子竞争采用三市场等权。42 天训练后间隔一天，每周重选。14 与 28 基点为单边交易成本假设，资金费按实际费率估算。</p></template>
</section></div>
</div>
</template>
<style scoped src="./Workbench.css"></style>
<style scoped>
.record.signal-row{grid-template-columns:1fr 1fr 1fr}
</style>
