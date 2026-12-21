import { readFileSync, writeFileSync } from 'node:fs'
import { createHash } from 'node:crypto'
import assert from 'node:assert/strict'
import { H4, structure4h } from '../frontend/src/utils/structure4h.js'

const dir = process.argv[2] || 'output/v10/okx'
const hash = data => createHash('sha256').update(data).digest('hex')
const audit = {version:'v10.2',source:hash(readFileSync(new URL('../frontend/src/utils/structure4h.js', import.meta.url))),markets:[]}
const executions = []
for (const symbol of ['BTC','XAU','QQQ']) {
  const raw = readFileSync(dir+'/'+symbol+'.json')
  const {bars,funding,cutoff,instId,metadata} = JSON.parse(raw)
  assert.equal(instId,symbol+'-USDT-SWAP')
  assert.equal(metadata.instId,instId)
  assert.equal(metadata.ctType,'linear')
  const candles = bars.map(([time,open,high,low,close,volume,,,flag],i)=>{
    assert.equal(flag,'1')
    assert.equal(+time,cutoff-(bars.length-i)*H4)
    assert.ok(+time>=Date.UTC(2026,6,1) && +volume>0)
    return {datetime:new Date(+time).toISOString(),open,high,low,close,volume,confirmed:true}
  })
  const rates = new Map()
  for (const item of funding) {
    const t = Number(item.fundingTime)
    assert.ok(t%(2*H4)===0 && item.realizedRate && Number.isFinite(Number(item.realizedRate)))
    assert.ok(!rates.has(t) && item.instId===instId)
    rates.set(t,Number(item.realizedRate))
  }
  const start = Math.min(...rates.keys())
  for (let t=start;t<cutoff;t+=2*H4) assert.ok(rates.has(t))
  const decisions = bars.map(([time],i)=>{
    const end = +time+H4
    if (i<60) return null
    const result = structure4h(candles.slice(i-60,i+1),end)
    assert.ok(result)
    assert.deepEqual(result,structure4h(candles,end))
    return result
  })
  const results = []
  for (const variant of ['baseSide','zoneSide']) for (const bps of [14,28]) {
    let nav=1,peak=1,dd=0,n=0,gross=0,fees=0,carry=0
    for (let i=60;i+5<bars.length;i++) {
      const side = decisions[i][variant]
      if (!side || decisions[i].end<start) continue
      // Wait one complete bar, then hold three bars. Settle before trading at a boundary.
      const entry=+bars[i+2][1],exit=+bars[i+5][1],quantity=side*.5*nav/entry
      const price=quantity*(exit-entry)
      const cost=Math.abs(quantity)*(entry+exit)*bps/10000
      let fundingPnl=0
      for(let j=i+3;j<=i+5;j++){
        const t=+bars[j][0]
        if (rates.has(t)) fundingPnl-=quantity*+bars[j][1]*rates.get(t)
      }
      nav+=price+fundingPnl-cost
      peak=Math.max(nav,peak)
      dd=Math.max(dd,1-nav/peak)
      gross+=price; fees+=cost; carry+=fundingPnl; n++
      executions.push({symbol,variant,bps,at:decisions[i].end,side,entry,exit,price,cost,fundingPnl,nav})
      i+=3
    }
    assert.ok(Math.abs(nav-1-gross+fees-carry)<1e-10)
    results.push({variant,bps,n,gross,fees,carry,net:nav-1,exitDrawdown:dd})
    console.log(symbol,variant,bps,n,((nav-1)*100).toFixed(2)+'%')
  }
  audit.markets.push({instId,cutoff,start,count:bars.length,settlements:rates.size,fingerprint:hash(raw),results})
}
writeFileSync(dir+'/trades.json',JSON.stringify(executions,null,2))
writeFileSync(dir+'/audit.json',JSON.stringify(audit,null,2)+'\n')
if (process.argv[3]) {
  const raw=readFileSync(process.argv[3])
  const f=JSON.parse(raw)
  assert.ok(process.argv[3].endsWith('factors-'+hash(raw).slice(0,16)+'.json'))
  assert.equal(f.code,hash(readFileSync('quant/research_factors10.py')))
  for (const m of audit.markets) assert.equal(f.inputs[m.instId.split('-')[0]],m.fingerprint)
  const {days,first,last,normal,stress,controls}=f
  audit.factors={days,first,last,normal,stress,controls,digest:hash(raw)}
  writeFileSync('frontend/src/structure-trial.json',JSON.stringify(audit,null,2)+'\n')
}
