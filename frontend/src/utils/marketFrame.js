import {structureAt,H4,STRUCTURE_VERSION} from './structure4h.js'

const day=86400000
export const chartPeriods={
  '15m':{label:'15分钟',step:H4/16,offset:0},
  '1H':{label:'1小时',step:H4/4,offset:0},
  '4H':{label:'4小时',step:H4,offset:0},
  '1D':{label:'日线',step:day,offset:-8*3600000},
  '1W':{label:'周线',step:7*day,offset:4*day-8*3600000},
}
export function periodEnd(time,period){
  const {step,offset}=chartPeriods[period]
  return Math.floor((time-offset)/step)*step+offset
}

export function marketFrame(rows,end,period='4H',allowPartial=false){
  const {step,offset}=chartPeriods[period]
  const parse=row=>{
    const time=Date.parse(row.datetime)
    return {...row,time,open:+row.open,close:+row.close,high:+row.high,low:+row.low,volume:+row.volume}
  }
  const valid=b=>Number.isFinite(b.time)&&[b.open,b.high,b.low,b.close,b.volume].every(Number.isFinite)
    &&b.volume>=0&&b.low>0&&b.low<=Math.min(b.open,b.close)&&b.high>=Math.max(b.open,b.close)
    &&(b.time-offset)%step===0
  const same=(left,right)=>left.time===right.time&&left.open===right.open&&left.close===right.close
    &&left.high===right.high&&left.low===right.low&&left.volume===right.volume
  const ordered=rows.map(parse).filter(b=>!b.provisional&&(b.confirmed===true||b.time===end))
    .sort((a,b)=>a.time-b.time)
  const deduped=[]
  for(const bar of ordered){
    if(!valid(bar))throw Error('异常行情')
    const previous=deduped.at(-1)
    if(previous?.time===bar.time){
      if(!same(previous,bar))throw Error('重复 K 线冲突')
      if(!previous.confirmed&&bar.confirmed)deduped[deduped.length-1]=bar
      continue
    }
    deduped.push(bar)
  }
  const bars=deduped.filter(c=>c.confirmed===true&&!c.provisional&&c.time+step<=end)
  const forming=deduped.filter(c=>c.confirmed!==true&&!c.provisional&&c.time===end).at(-1)||null
  if(!allowPartial&&bars.length&&bars.at(-1).time+step!==end)throw Error('缺少连续已收盘行情')
  const frame=structureAt(bars,end,step,offset)
  if(allowPartial&&!frame&&bars.length){
    const lastClosedAt=bars.at(-1).time+step
    return {bars,end,dataCutoff:lastClosedAt,lastClosedAt,algorithmVersion:STRUCTURE_VERSION,
      forming,count:bars.length,zones:{},partial:true}
  }
  if(!frame||frame.end!==end)throw Error('缺少连续已收盘行情')
  const stats={}
  for(const key of ['support','resistance']){
    let touches=0,holds=0
    for(let i=60;i+3<bars.length;i++){
      const b=bars[i], t=Date.parse(b.datetime)
      const zone=structureAt(bars.slice(i-60,i+1),t+step,step,offset)?.zones[key]
      if(!zone||b.low>zone.upper||b.high<zone.lower)continue
      const window=bars.slice(i,i+4)
      if(window.some((c,j)=>Date.parse(c.datetime)!==t+j*step||!(c.close>0)))continue
      touches++
      if(window.every(c=>key==='support'?c.close>=zone.lower:c.close<=zone.upper))holds++
      i+=3
    }
    stats[key]={holds,touches,ratio:touches?holds/touches:null}
  }
  return {...frame,forming,stats,count:bars.length,bars}
}
