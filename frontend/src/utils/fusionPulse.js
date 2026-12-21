import { H4 } from './structure4h.js'

export function closedTrend(candles,now) {
  const end=Math.floor(now/H4)*H4
  const bars=candles.filter(b=>b.confirmed===true&&!b.provisional&&Date.parse(b.datetime)<end)
    .sort((a,b)=>Date.parse(a.datetime)-Date.parse(b.datetime)).slice(-100)
  if(bars.length!==100 || bars.some((b,i)=>Date.parse(b.datetime)!==end-(100-i)*H4||!Number.isFinite(+b.close)||+b.close<=0))return null
  const avg=(n,offset=0)=>bars.slice(100-n-offset,100-offset).reduce((sum,b)=>sum+Number(b.close),0)/n
  const fast=avg(20),slow=avg(99),prior=avg(20,1)-avg(99,1)
  const cross=fast>slow&&prior<0?'金叉':fast<slow&&prior>0?'死叉':'无新交叉'
  return {end,fast,slow,cross,close:+bars.at(-1).close}
}

export function candidateSummary(data) {
  if(data?.instId!=='BTC-USDT-SWAP'||data.bar!=='4H'||!Array.isArray(data.cases))return null
  const cases=data.cases.filter(c=>!c.error&&Number.isFinite(c.stressNetPnl)).map(c=>({
    id:c.id,stressNetPnl:c.stressNetPnl,closedTradeCount:c.closedTradeCount,stressMaxDrawdownPercent:c.stressMaxDrawdownPercent,
  })).sort((a,b)=>b.stressNetPnl-a.stressNetPnl)
  return {start:data.start,end:data.end,bars:data.bars,costBps:data.costBps,includesFunding:data.includesFunding,
    excluded:data.cases.length-cases.length,cases}
}
