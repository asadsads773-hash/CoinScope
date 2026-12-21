<script setup>
import {computed,ref,onMounted,onUnmounted} from 'vue'
const p=defineProps({asset:Object,layer:Boolean,compact:Boolean})
const box=ref(),width=ref(760),hover=ref(null)
let watcher
onMounted(()=>{
  watcher=new ResizeObserver(()=>{
    const next=box.value?.clientWidth
    if(next>=160)width.value=next
  })
  watcher.observe(box.value)
})
onUnmounted(()=>watcher.disconnect())
const h=computed(()=>p.compact?224:width.value<520?310:373)
const bars=computed(()=>p.asset.bars.slice(-Math.min(60,Math.floor(width.value/11))))
const price=n=>n.toLocaleString('en-US',{maximumFractionDigits:2})
const bands=computed(()=>['resistance','support'].flatMap((key,i)=>{
 const z=p.asset.zones[key]
 return z?[{...z,label:i?'支撑':'阻力',color:i?'#08795e':'#c34b54'}]:[]
}))
const max=computed(()=>Math.max(...bars.value.map(b=>b.high),...bands.value.map(z=>z.upper)))
const min=computed(()=>Math.min(...bars.value.map(b=>b.low),...bands.value.map(z=>z.lower)))
const vmax=computed(()=>Math.max(...bars.value.map(b=>b.volume)))
const W=computed(()=>width.value-76)
const step=computed(()=>W.value/bars.value.length)
const x=i=>(i+.5)*step.value+4
const y=n=>16+(max.value-n)/(max.value-min.value)*(h.value-102)
const current=computed(()=>bars.value.at(-1).close)
const date=b=>new Date(Date.parse(b.datetime)+28800000).toISOString().slice(5,16).replace('T',' ')
const candle=computed(()=>bars.value[hover.value])
function move(e){hover.value=Math.floor((e.clientX-box.value.getBoundingClientRect().left-4)/step.value)}
</script>
<template>
<div class="plot" ref="box">
<svg :width="width" :height="h" @mousemove="move" @mouseleave="hover=null" role="img" aria-label="4 小时蜡烛图与成交量">
 <g v-for="i in 6" :key="i">
   <path :d="'M4 '+y(min+(max-min)*(i-1)/5)+'h'+W" stroke="#e5eaf1" stroke-dasharray="3 3"/>
   <text :x="width-3" :y="y(min+(max-min)*(i-1)/5)+4" text-anchor="end">{{price(min+(max-min)*(i-1)/5)}}</text>
 </g>
 <g v-if="layer"><g v-for="z in bands" :key="z.label">
  <rect x="4" :y="y(z.upper)" :width="W" :height="y(z.lower)-y(z.upper)" :fill="z.color" fill-opacity=".12" :stroke="z.color" stroke-opacity=".45" stroke-dasharray="4 3"/>
 </g></g>
 <g v-for="(b,i) in bars" :key="b.datetime" :fill="b.close>=b.open?'#099875':'#d6535c'">
  <rect :x="x(i)-.65" :y="y(b.high)" width="1.3" :height="y(b.low)-y(b.high)"/>
  <rect :x="x(i)-step*.32" :y="y(Math.max(b.open,b.close))" :width="step*.64" :height="Math.max(1.3,Math.abs(y(b.open)-y(b.close)))"/>
  <rect :x="x(i)-step*.34" :y="h-26-45*b.volume/vmax" :width="step*.68" :height="45*b.volume/vmax" opacity=".42"/>
  <text v-if="i%12===0" :x="x(i)" :y="h-6">{{date(b).slice(0,5)}}</text>
 </g>
 <g v-if="layer"><g v-for="z in bands" :key="z.label">
  <rect x="4" :y="y(z.center)-10" width="43" height="20" rx="3" :fill="z.color"/>
  <text x="25" :y="y(z.center)+4" style="fill:white" text-anchor="middle">{{z.label}}</text>
 </g></g>
 <path :d="'M4 '+y(current)+'h'+W" stroke="#254ebf" stroke-dasharray="4 3"/>
 <rect :x="width-72" :y="y(current)-11" width="72" height="22" fill="#254ebf" rx="3"/>
 <text :x="width-36" :y="y(current)+4" text-anchor="middle" style="fill:white;font-weight:bold">{{price(current)}}</text>
 <path v-if="candle" :d="'M'+x(hover)+' 6V'+(h-24)" stroke="#4c6081" stroke-dasharray="3 3"/>
</svg>
<output v-if="candle">{{date(candle)}} 开 {{price(candle.open)}}　高 {{price(candle.high)}}　低 {{price(candle.low)}}　收 {{price(candle.close)}}</output>
</div>
</template>
<style scoped>
.plot{position:relative;min-width:0;overflow:hidden}
svg{display:block;cursor:crosshair}text{font:11px Consolas,'Microsoft YaHei';fill:#697993}
output{position:absolute;top:0;left:0;background:#142943;color:white;font-size:12px;padding:7px 10px;border-radius:4px;pointer-events:none}
</style>
