const interval=900000
const ids=['BTC','XAU','QQQ','SPY'].map(code=>code+'-USDT-SWAP')
const validPrice=x=>Number.isFinite(x)&&x>0
export function validSnapshot(item,now) {
  if (!item || item.version!=='structure-15m-v2' || item.execution!==false ||
      !ids.includes(item.instId) || !Number.isSafeInteger(item.cutoff) || item.cutoff<=0 ||
      item.cutoff%interval!==0 || item.cutoff>now || item.expires!==item.cutoff+interval ||
      !['WAIT','REVIEW','OBSERVE'].includes(item.state) || typeof item.waiting!=='string')return false
  const s=item.setup
  if(s && (![s.entry,s.support,s.resistance,s.width].every(validPrice)||s.support>=s.resistance||
      !Array.isArray(s.reasons)||!s.reasons.every(x=>typeof x==='string')||s.at!==item.cutoff))return false
  if(item.state==='WAIT')return item.probability==null
  if(!item.ready || !item.available || !s || ![1,-1].includes(s.side) ||
    ![s.stop,s.target].every(validPrice) || (s.entry-s.stop)*s.side<=0 || (s.target-s.entry)*s.side<=0)return false
  if(item.probability!=null && (!Number.isFinite(item.probability)||item.probability<0||item.probability>1))return false
  return item.state!=='REVIEW'||item.probability!=null
}

export function normalizeBoard(data) {
  if(!Number.isSafeInteger(data?.now)||data.now<=0||!Array.isArray(data.items)||data.execution!==false)throw Error('无效的决策快照')
  const result=[]
  const order=[...new Set([...data.items.map(r=>r?.instId).filter(id=>ids.includes(id)),...ids])]
  for(const instId of order){
    const matches=data.items.filter(r=>r?.instId===instId)
    const r=matches[0]
    const fallback={instId,cutoff:0,expires:0,state:'WAIT',history:[],waiting:'该市场记录缺失或校验失败'}
    if(matches.length!==1||!validSnapshot(r,data.now)){result.push(fallback);continue}
    const history=Array.isArray(r.history)?r.history.filter(h=>validSnapshot(h,data.now)&&h.instId===instId&&h.cutoff<r.cutoff):[]
    const chart=Array.isArray(r.chart)&&r.chart.every((b,i)=>b && [b.o,b.c,b.h,b.l].every(validPrice)
      && b.l<=Math.min(b.o,b.c) && b.h>=Math.max(b.o,b.c) && b.t===r.cutoff-(r.chart.length-i)*interval)?r.chart:[]
    const study=r.setup?.side===1?r.longStudy:r.shortStudy
    if(r.probability!=null && (!(study?.train?.n>=15 && study?.validation?.n>=10 && study?.holdout?.n>=30)
        || study.probability!==r.probability)){result.push(fallback);continue}
    result.push({...r,chart,history})
  }
  return result
}
