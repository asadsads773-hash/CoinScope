<script setup>
import {ref,computed,onMounted,onBeforeUnmount} from 'vue'
import Icon from '../../components/AppIcon.vue'
import PricePlot from './PricePlot.vue'
import {structurePlans} from '../../utils/structurePlans.js'
import logo from '../../../public/favicon.svg?inline'
const {markets,report,end}=__SNAP__
const preview=__PREVIEW__
const params=new URLSearchParams(location.search)
const variants=['A','B','C'], names=['图表工作台','三市场对比','因子研究']
const variant=ref(variants.includes(params.get('variant'))?params.get('variant'):'A')
const sym=ref('BTC'),layers=ref(true),dialog=ref(''),stress=ref(false),chosen=ref(8),replay=ref(7),playing=ref(false)
const title={BTC:'比特币',QQQ:'纳指 ETF',XAU:'黄金'}
const market=computed(()=>markets[sym.value])
const price=n=>n.toLocaleString('en-US',{maximumFractionDigits:2,minimumFractionDigits:2})
const pct=n=>(n>0?'+':'')+(n*100).toFixed(2)+'%'
const close=m=>m.bars.at(-1).close
const ret=m=>close(m)/m.bars.at(-7).close-1
const options=m=>structurePlans({...m,close:close(m)})
const signal=m=>['阻力回落','等待确认','支撑反弹'][m.zoneSide+1]
const tone=n=>n>0?'up':n<0?'down':''
const sides=['support','resistance']
const formula=r=>r?(r[0]/6)+' 日'+(r[1]>0?'动量':'反转')+(r[2]?' · 放量':''):'滚动选择'
const rows=computed(()=>report.ranking.map((r,i)=>({...r[stress.value?'stress':'normal'],i,name:formula(r.rule),rule:r.rule})))
const ranked=computed(()=>[...rows.value,{i:9,name:'空仓基准',net:0,drawdownAtExit:0,activeDays:0}].sort((a,b)=>b.net-a.net))
const current=computed(()=>rows.value[chosen.value])
let timer
function go(v,s){
 variant.value=v
 if(s)sym.value=s
 const u=new URL(location.href);u.searchParams.set('variant',v)
 try{history.replaceState(null,'',u)}catch{}
 window.scrollTo(0,0)
}
function shift(i){go(variants[(variants.indexOf(variant.value)+i+3)%3])}
function key(e){if(e.key==='Escape')dialog.value=''
 if(!dialog.value&&!e.target.closest('input,select,textarea,[contenteditable]')&&['ArrowLeft','ArrowRight'].includes(e.key))shift(e.key==='ArrowLeft'?-1:1)}
function play(){
 clearInterval(timer)
 if(playing.value){playing.value=false;return}
 if(replay.value===7)replay.value=0
 playing.value=true
 timer=setInterval(()=>{if(++replay.value===7){clearInterval(timer);playing.value=false}},900)
}
onMounted(()=>window.addEventListener('keydown',key))
onBeforeUnmount(()=>{window.removeEventListener('keydown',key);clearInterval(timer)})
</script>
<template>
<div class="shell">
<aside>
 <strong class="brand"><img :src="logo" width="31">CoinScope</strong>
 <small>市场分析</small>
 <button v-for="(n,i) in names" :class="{on:variant===variants[i]}" @click="go(variants[i])"><Icon :name="['chart','dashboard','command'][i]"/>{{n}}</button>
 <small>策略验证</small>
 <button @click="dialog='影子模拟'"><Icon name="wallet"/>影子模拟</button>
 <button @click="dialog='验证口径'"><Icon name="help"/>验证口径</button>
 <footer>OKX · USDT 永续<br>只读快照　无交易权限</footer>
</aside>
<main>
 <header><h1>{{names[variants.indexOf(variant)]}}</h1><span class="tag">交互原型</span><span class="time">北京时间　2026/12/14 16:00 收盘</span></header>
 <template v-if="variant==='A'">
 <nav><button v-for="(m,s) in markets" :class="{selected:s===sym}" @click="sym=s"><b>{{s}}</b>{{title[s]}}<em :class="tone(ret(m))">{{pct(ret(m))}}</em></button><span>24 小时涨跌</span></nav>
 <div class="desk">
 <section class="chart">
   <div class="row"><h2>{{sym}} / USDT <small>永续</small></h2><strong class="quote">{{price(close(market))}}</strong><span class="spacer"></span><b class="tag">4H</b>
   <button class="toggle" @click="layers=!layers" :aria-pressed="layers">{{layers?'✓':'＋'}} 支撑阻力</button></div>
   <PricePlot :asset="market" :layer="layers"/>
   <div class="bands"><div v-for="(k,i) in sides"><span :class="i?'down':'up'">{{i?'阻力区':'支撑区'}}</span>
   <b v-if="market.zones[k]">{{price(market.zones[k].lower)}} – {{price(market.zones[k].upper)}}</b><b v-else>未形成有效区域</b></div></div>
 </section>
 <section class="diagnosis">
   <div class="row"><h2>价格行为诊断</h2><span class="tag">规则计算</span></div>
   <h3>{{signal(market)}}</h3>
   <p>{{!options(market).length?'只确认了单侧区域，暂不生成双向计划。':market.zoneSide?'已触及关键区。若收盘价越过对侧目标，计划继续等待，不追价。':'收盘价未触发反转条件。等待回踩支撑后收回，或上探阻力后回落。'}}</p>
   <div class="metric" v-for="(k,i) in sides"><div class="row"><b>{{i?'阻力':'支撑'}}守住率</b><strong>{{pct(market.stats[k].holds/market.stats[k].touches).replace('+','')}}</strong></div>
   <div class="meter"><i :style="{width:100*market.stats[k].holds/market.stats[k].touches+'%',background:i?'#da6872':'#079674'}"></i></div>
   <small>历史触及 {{market.stats[k].touches}} 次 · 守住 {{market.stats[k].holds}} 次</small></div>
   <button class="link" @click="dialog='验证口径'">查看统计口径 ↗</button>
   <button class="primary" @click="dialog='AI 诊断预览'">预览 AI 诊断输入　→</button>
 </section>
 </div>
 <div class="plans" v-if="options(market).length">
  <section v-for="(p,i) in options(market)" :class="['plan',i?'sell':'buy']">
   <div class="row"><h2 :class="i?'down':'up'">{{i?'↘':'↗'}} 做{{p.side}}计划</h2><span>{{p.confirmed?'条件满足':'等待触发'}}</span><button class="link" @click="dialog='影子模拟'">查看模拟 →</button></div>
   <p>{{i?'上探阻力后收阴，收盘跌回阻力下沿以下':'回踩支撑后收阳，收盘站回支撑上沿以上'}}</p>
   <div class="values"><div v-for="(n,k) in {'触发边界':p.trigger,'失效边界':p.invalid,'对侧目标':p.target}"><small>{{k}}</small><strong>{{price(n)}}</strong></div></div>
  </section>
 </div>
 <section v-else><h2>双向计划暂停</h2><p>当前没有可验证的双侧区间。等待下一根已收盘 4H K 线。</p></section>
 </template>
 <template v-else-if="variant==='B'">
 <div class="row intro"><h2>三市场同步观察</h2><span>同一收盘时点 · 4 小时</span></div>
 <div class="compare">
   <section v-for="(m,s) in markets">
    <div class="row"><h2>{{s}}　{{title[s]}}</h2><span>{{signal(m)}}</span></div>
    <div class="row"><strong class="quote">{{price(close(m))}}</strong><em :class="tone(ret(m))">24h {{pct(ret(m))}}</em></div>
    <PricePlot compact :asset="m" layer/>
    <p v-for="(k,i) in sides" class="row"><b :class="i?'down':'up'">{{i?'阻力':'支撑'}}</b><strong>{{m.zones[k]?price(m.zones[k].lower)+' – '+price(m.zones[k].upper):'未确认'}}</strong></p>
    <button class="primary" @click="go('A',s)">查看 {{s}} 双向计划 →</button>
   </section>
 </div>
 <section><h2>信号与影子记录</h2><p>原始信号单独追踪。双向计划还要求收盘价处于两个目标之间。</p>
 <div class="record" v-for="(m,s) in markets"><b>{{s}}</b><span>{{signal(m)}}</span><span>{{options(m).length?'计划'+(options(m).some(p=>p.confirmed)?'已触发':'等待'):'区域不足'}}</span><span>待结 {{m.pending}} 笔</span><span>已结 {{m.trades}} 笔</span></div></section>
 </template>
 <template v-else>
 <section>
 <div class="row"><h2>因子筛选回放</h2><span>8 个公式 · 42 天训练 · 46 天滚动验证</span><button class="primary inline" @click="play">{{playing?'暂停回放':replay===7?'重新回放':'继续回放'}}</button></div>
 <div class="folds"><button v-for="(f,i) in report.folds" :class="{done:i<replay}" @click="replay=i+1"><small>窗口 {{i+1}}</small><b>{{i>=replay?'待回放':f.winner==null?'空仓':formula(rows[f.winner].rule)}}</b><em>{{i<replay?pct(f.result.net):'—'}}</em></button></div>
 <p>已回放 {{replay}} / 7 窗口 · 基础成本结果 · 2026 年历史开发样本，未通过独立终测</p>
 </section>
 <div class="desk research">
 <section><div class="row"><h2>策略竞争</h2><button class="toggle" :aria-pressed="stress" @click="stress=!stress">单边成本 {{stress?'0.28%':'0.14%'}} ⇄</button></div>
 <div class="rank labels"><span>公式</span><span>损益</span><span>净收益</span><span>平仓回撤</span></div>
 <button v-for="r in ranked" class="rank" :class="{selected:chosen===r.i}" @click="chosen=r.i"><b>{{r.name}}</b><span><i :style="{width:Math.abs(r.net)*650+'%'}"></i></span><em :class="tone(r.net)">{{pct(r.net)}}</em><em>{{pct(r.drawdownAtExit)}}</em></button></section>
 <section v-if="current"><h2>{{current.name}}</h2><p>{{current.rule?'固定公式':'每周按双倍成本训练结果重选，全部非正时空仓。'}}</p>
 <code>{{current.rule?(current.rule[1]<0?'−':'')+'sign(ln(Cₜ / Cₜ₋'+current.rule[0]+'))'+(current.rule[2]?' × 1[Vₜ > 前20根均量]':''):'选训练净收益最高的公式，非正时空仓'}}</code>
 <h3 :class="tone(current.net)">{{pct(current.net)}}</h3>
 <div class="row ledger" v-for="(n,k) in {'价格贡献':current.price,'资金费':current.carry,'交易成本':-current.cost}"><span>{{k}}</span><strong>{{pct(n)}}</strong></div>
 <p>实际交易 {{current.activeDays}} 天 · 低于空仓基准</p><button class="primary" @click="dialog='验证口径'">查看验证规则</button></section>
 <section v-else><h2>空仓基准</h2><h3>0.00%</h3><p>不持仓，无交易费，不计利息。此窗口没有公式超越空仓。</p></section>
 </div>
 </template>
</main>
<div class="switcher" v-if="preview"><button @click="shift(-1)" aria-label="上一个布局">←</button><b>{{variant}}　{{names[variants.indexOf(variant)]}}</b><button @click="shift(1)" aria-label="下一个布局">→</button></div>
<div class="shade" v-if="dialog" @click.self="dialog=''"><section role="dialog" aria-modal="true"><div class="row"><h2>{{dialog}}</h2><button @click="dialog=''">关闭 ×</button></div>
<template v-if="dialog==='AI 诊断预览'"><p>{{sym}} · 4H · 收盘 {{price(close(market))}} · ATR {{price(market.atr)}}</p><p>价格行为　{{signal(market)}}</p><p v-for="p in options(market)">做{{p.side}} · 触发 {{price(p.trigger)}} · 失效 {{price(p.invalid)}} · 目标 {{price(p.target)}}</p><code>请解释最近收盘相对支撑和阻力的位置，分别说明多空条件、失效边界和等待理由。没有确认区域时不要补造价位。</code><p>本地预览，没有请求外部模型。</p></template>
<template v-else-if="dialog==='影子模拟'"><p v-for="(m,s) in markets">{{s}} · 待结 {{m.pending}} 笔 · 已结 {{m.trades}} 笔 · 净收益 {{m.net==null?'—':pct(m.net)}}</p><p>原始信号延迟一根入场，持有三根，半仓。当前没有已结收益。此原型不会发单。</p></template>
<template v-else><p>2026 年 7 月 1 日至 12 月 14 日。逐根使用此前 60 根 4H K 线生成区域。触及后固定当时区域，连续四根（含触及当根）收盘均未越过失效边界，记为守住。各侧独立统计并跳过重叠观察期。</p><p>历史守住率不等于下一次成功概率或交易胜率。样本较少，未作独立验证。</p><p>因子竞争采用三市场等权。42 天训练后间隔一天，每周重选。14 与 28 基点为单边交易成本假设，资金费按实际费率估算。</p></template>
</section></div>
</div>
</template>
<style src="./preview.css"></style>
