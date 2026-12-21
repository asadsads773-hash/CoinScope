// Throwaway preview of the home page. Switch chart, comparison and lab with ?variant=A/B/C.
import {build} from 'vite'
import vue from '@vitejs/plugin-vue'
import {fileURLToPath} from 'node:url'
import {readFileSync,writeFileSync} from 'node:fs'
import {createHash} from 'node:crypto'
import {structure4h,H4} from '../../utils/structure4h.js'
const root=fileURLToPath(new URL('../../../../',import.meta.url))
const out=root+'output/playwright/v11/'
const read=p=>JSON.parse(readFileSync(p))
const d=read(root+'output/live11/monitor.json')
const markets={}
for(const s of ['BTC','XAU','QQQ']){
 const src=read(out+s+'.json')
 if(src.end!==d.end||createHash('sha256').update(src.raw).digest('hex')!==d.live[s].source)throw Error('snapshot')
 const seen=new Map(read(root+'output/v10/okx/'+s+'.json').bars.map(b=>[+b[0],b]))
 for(const b of JSON.parse(src.raw).data)if(b[8]==='1'&&+b[0]<d.end)seen.set(+b[0],b)
 const bars=[...seen.values()].sort((a,b)=>a[0]-b[0]).map(([t,o,h,l,c,v])=>({datetime:new Date(+t).toISOString(),open:+o,high:+h,low:+l,close:+c,volume:+v,confirmed:true}))
 const stats={}
 for(const key of ['support','resistance']){
  let touches=0,holds=0,eligible=0
  const sup=key==='support'
  for(let i=60;i+3<bars.length;i++){
   const b=bars[i],analysis=structure4h(bars.slice(i-60,i+1),Date.parse(b.datetime)+H4)
   const z=analysis.zones[key]
   if(!z)continue
   eligible++
   if(b.low>z.upper||b.high<z.lower)continue
   touches++
   if(bars.slice(i,i+4).every(r=>sup?r.close>=z.lower:r.close<=z.upper))holds++
   i+=3
  }
  stats[key]={touches,holds,eligible}
 }
 const a=structure4h(bars,d.end)
 if(a.atr!==d.live[s].atr||a.zoneSide!==d.live[s].zoneSide||bars.at(-1).close!==d.live[s].close)throw Error('mismatch')
 markets[s]={...a,...d.paper[s],bars:bars.slice(-60),stats}
}
console.log(Object.values(markets).map(x=>x.stats))
const built=await build({configFile:false,root:root+'frontend',plugins:[vue()],define:{'process.env.NODE_ENV':'"production"',__SNAP__:JSON.stringify({markets,report:d.report,end:d.end}),__PREVIEW__:true},build:{write:false,lib:{entry:fileURLToPath(new URL('entry.js',import.meta.url)),formats:['iife'],name:'Preview'},minify:'esbuild'}})
const files=built[0].output
const html='<!doctype html><html lang="zh-CN"><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1"><title>CoinScope · 工作台交互原型</title><style>'+files.find(f=>f.fileName.endsWith('.css')).source+'</style><body style="margin:0"><div id="app"></div><script>'+files.find(f=>f.type==='chunk').code.replaceAll('</script','<\\/script')+'</script></body></html>'
writeFileSync(out+'CoinScope.html',html)
