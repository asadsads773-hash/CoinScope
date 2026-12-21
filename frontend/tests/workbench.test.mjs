import {test} from 'node:test'
import assert from 'node:assert/strict'
import {marketFrame,periodEnd,chartPeriods} from '../src/utils/marketFrame.js'
import {STRUCTURE_VERSION,H4} from '../src/utils/structure4h.js'
import {structurePlans} from '../src/utils/structurePlans.js'
const row=i=>({datetime:new Date(i*H4).toISOString(),high:102,low:98,open:100,close:101,volume:20,confirmed:true})
const bars=Array.from({length:70},(_,i)=>row(i))
test('frames exclude future, provisional and unconfirmed bars even in reverse order',()=>{
 const forming={...row(70),confirmed:false,close:103,high:104}
 const frame=marketFrame([...bars,row(72),row(71),{...row(66),confirmed:false},{...row(68),provisional:true},forming].reverse(),70*H4)
 assert.equal(frame.count,70)
 assert.equal(frame.bars.at(-1).datetime,row(69).datetime)
 assert.equal(frame.forming.datetime,forming.datetime)
 assert.equal(frame.forming.close,103)
 assert.equal(frame.lastClosedAt,70*H4)
 assert.equal(frame.dataCutoff,70*H4)
 assert.equal(frame.algorithmVersion,STRUCTURE_VERSION)
 assert.equal(frame.stats.support.ratio,null)
})
test('frames deduplicate identical redelivery and reject missing, gapped or conflicting bars',()=>{
 assert.equal(marketFrame([...bars,row(55)],70*H4).count,70)
 const conflicting={...row(55),close:102,high:103}
 for(const input of [bars.slice(0,-1),bars.filter((_,i)=>i!==42),[...bars,conflicting]])
   assert.throws(()=>marketFrame(input,70*H4))
})
test('identical forming and closed delivery promotes the closed bar once',()=>{
 const forming={...row(70),confirmed:false}
 const frame=marketFrame([...bars,forming,row(70)],71*H4)
 assert.equal(frame.count,71)
 assert.equal(frame.forming,null)
 assert.equal(frame.bars.at(-1).confirmed,true)
})
test('Beijing daily and Monday weekly boundaries and closed history for every interval',()=>{
 const now=Date.parse('2026-12-15T09:50:00+08:00')
 assert.equal(periodEnd(now,'1W'),Date.parse('2026-12-14T00:00:00+08:00'))
 assert.equal(periodEnd(now,'1D'),Date.parse('2026-12-15T00:00:00+08:00'))
 for(const [key,{step}] of Object.entries(chartPeriods)){
  const end=periodEnd(now,key)
  const rows=Array.from({length:101},(_,i)=>({...row(i),datetime:new Date(end+(i-100)*step).toISOString()}))
  const frame=marketFrame(rows,end,key,true)
  assert.equal(frame.bars.length,100)
  assert.ok(frame.stats)
  const short=marketFrame(rows.slice(-42),end,key,true)
  assert.equal(short.partial,true)
  assert.equal(short.bars.length,41)
  assert.deepEqual(short.zones,{})
  assert.equal(short.dataCutoff,Date.parse(short.bars.at(-1).datetime)+step)
 }
})
test('multi-period plans publish version, cutoff and validity without breaking legacy callers',()=>{
 const legacy=structurePlans({zones:{support:90,resistance:110},atr:10,zoneSide:1,close:100})
 assert.equal(legacy.length,2)
 assert.equal(legacy[0].algorithmVersion,null)
 assert.equal(legacy[0].dataCutoff,null)
 assert.equal(legacy[0].validUntil,null)
 const current=structurePlans({zones:{support:90,resistance:110},atr:10,zoneSide:1,close:100,
   algorithmVersion:STRUCTURE_VERSION,dataCutoff:70*H4,validUntil:71*H4})
 assert.equal(current[0].algorithmVersion,'zones-v1')
 assert.equal(current[0].dataCutoff,70*H4)
 assert.equal(current[0].validUntil,71*H4)
 assert.match(current[0].triggerCondition,/支撑/)
 assert.match(current[0].invalidationCondition,/失效边界/)
})
