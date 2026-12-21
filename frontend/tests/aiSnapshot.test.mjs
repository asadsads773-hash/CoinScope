import test from 'node:test'
import assert from 'node:assert/strict'
import {snapshot, marketPreview} from '../src/utils/aiSnapshot.js'
import {projectFusionReport} from '../src/utils/fusionReport.js'
const fusionDates = {from: '2026-09-05T04:00:00+00:00', to: '2026-11-28T04:00:00+00:00'}
test('fusion preview keeps matched statistics and excludes individual fills', async () => {
  const run = {vnStress: 0, closedTrades: 2, nautilus: {normal: {stress: -1, trades: ['excluded']}}}
  const get = async () => ({data: {...fusionDates, matched: 3, runs: {baseline: run, atr: run, logistic: run, qlib: run}}})
  const preview = await snapshot(get, ['fusion'], 'BTC-USDT-SWAP', '4H')
  const result = preview.modules['BTC 4H 融合实验'].data
  assert.equal(result.runs.baseline.vnStress, 0)
  assert.deepEqual(result.runs.qlib.barReplay, {stress: -1})
  assert.equal(result.to, fusionDates.to)
  assert.equal(result.forward, undefined)
  await assert.rejects(snapshot(async () => ({data: ''}), ['fusion'], 'BTC-USDT-SWAP', '4H'), /未取得/)
})
test('fusion requires a dated baseline result and never coerces missing PnL to zero', () => {
  const base = { ...fusionDates, runs: {baseline: {vnStress:'0', vnBase:null, maxWindowDrawdown:' ', closedTrades:-1}} }
  const result = projectFusionReport(base)
  assert.deepEqual(result.runs.baseline, {vnStress:0, skipped:{}, barReplay:{}})
  for (const value of ['',null,'Infinity',false,NaN,{},[]]) {
    assert.throws(() => projectFusionReport({...base, runs:{baseline:{vnStress:value}}}), /对照组/)
  }
  assert.throws(() => projectFusionReport({...base, to:'yesterday'}), /时间范围/)
  assert.throws(() => projectFusionReport({...base, bar:'1H'}), /周期/)
})

test('fusion groups the three windows by template and distinguishes a flat period from missing data', () => {
  const run = {vnStress:1}
  const windows = [2,-1,0].map(stressNetUsdt=>({stressNetUsdt, closedTrades:Math.abs(stressNetUsdt), paths:'private'}))
  const scenarios = [{templateId:'qlib', windows:windows.slice(0,2)}, {templateId:'baseline', windows, paperEligible:false}]
  const result = projectFusionReport({...fusionDates, runs:{baseline:run,qlib:run}, vnpy:{scenarios}})
  assert.equal(result.runs.baseline.segments.positiveWindows,1)
  assert.equal(result.runs.baseline.segments.paperEligible,false)
  assert.deepEqual(result.runs.baseline.segments.windows[2],{stressNetUsdt:0,closedTrades:0})
  assert.equal(result.runs.qlib.segments,undefined)
  assert.ok(!JSON.stringify(result).includes('private'))
})

test('fusion distinguishes simulations, evidence thresholds and entry-only L2 coverage', () => {
  const account = { closedTrades:0, netRealizedPnlUsdt:'-0.01', unrealizedPnlUsdt:'1.14',
    netMarkedPnlUsdt:'1.1', stressMarkedPnlUsdt:'1.04', maxMarkedDrawdownUsdt:'0.09',
    reviewReady:false, status:'ACCUMULATING_EVIDENCE', entries:['private'] }
  const run = {vnStress:1, nautilus:{normal:{stress:-1},delay:{stress:2}},
    tradeDiagnostics:{closedNetUsdt:0, markedNetUsdt:1, markedExits:1, withoutBestUsdt:0, breakEvenCostBps:null, note:'private'}}
  const data = { ...fusionDates, runs:{baseline:run}, mode:'watch',
    forward:{bars:3,missed:1,reviewDays:90,reviewClosedTrades:20,accounts:{baseline:account, unknown:account}},
    depthChecks:[{signalAt:fusionDates.from, observedUntil:fusionDates.to, fills:['private']}],
    workerStatus:{phase:'RETRY',nextRetryAt:fusionDates.to,detail:'private'} }
  const summary = projectFusionReport(data,'delay')
  assert.deepEqual(summary.runs.baseline.barReplay,{stress:2})
  assert.deepEqual(summary.runs.baseline.tradeDiagnostics,{closedNetUsdt:0,markedNetUsdt:1,markedExits:1,withoutBestUsdt:0})
  assert.equal(summary.depthCheckCount,1)
  assert.match(summary.replayBasis,/4H K 线/)
  assert.match(summary.forward.pnlBasis,/浮动盈亏/)
  assert.equal(summary.workerStatus.nextRetryAt,fusionDates.to)
  assert.equal(summary.forward.reviewDays,90)
  assert.equal(summary.forward.observedBars,2)
  assert.equal(summary.forward.reviewClosedTrades,20)
  assert.deepEqual(summary.forward.accounts.baseline,{closedTrades:0,netRealizedPnlUsdt:-0.01,unrealizedPnlUsdt:1.14,
    netMarkedPnlUsdt:1.1,stressMarkedPnlUsdt:1.04,maxMarkedDrawdownUsdt:0.09,reviewReady:false,status:'ACCUMULATING_EVIDENCE'})
  assert.equal(summary.forward.accounts.unknown,undefined)
  assert.ok(!JSON.stringify(summary).includes('private'))
})
test('AI preview reads only selected paths and projects account data', async () => {
  const paths=[]
  const result=await snapshot(async path=>{
    paths.push(path)
    if(path==='/crypto/tickers') throw Error('offline')
    return {data:{environment:'REAL',connection:{environment:'REAL',connected:true},at:1,
      account:{accountId:'private',equity:10},positions:[{instId:'ETH-USDT-SWAP',logs:['private']}],pending:[]}}
  },['real','ticker'],'eth-usdt-swap','4H')
  assert.deepEqual(paths,['/quant/real/overview','/crypto/tickers'])
  assert.deepEqual(result.modules['交易行情'],{unavailable:true})
  assert.deepEqual(result.modules['OKX 实盘'].data.positions.sample,[{instId:'ETH-USDT-SWAP'}])
  assert.doesNotMatch(JSON.stringify(result),/private/)
})
test('AI preview rejects unknown sources, invalid symbols and unavailable snapshots',async()=>{
  const fail=async()=>{throw Error('offline')}
  await assert.rejects(snapshot(fail,['constructor'],'BTC-USDT','4H'),/未知/)
  await assert.rejects(snapshot(fail,['ticker'],'../anything','4H'),/品种/)
  await assert.rejects(snapshot(fail,['ticker'],'BTC-USDT','4H'),/未取得/)
})

test('AI exposes each quantitative market feed via its read endpoint and limits concurrent requests', async()=>{
  const {quantMetricFeeds}=await import('../src/utils/quantMarketMetrics.js')
  const keys=['interest','funding','flow','longShort','basis','orderBook','volume','options']
  const seen=[];let active=0,peak=0
  const result=await snapshot(async path=>{
    seen.push(path);peak=Math.max(peak,++active)
    await new Promise(resolve=>setTimeout(resolve,2));active--
    return {data:{instId:'BTC-USDT-SWAP',imbalance:0,turnover24h:0,turnoverStale:true,apiKey:'never-send'}}
  },keys,'BTC-USDT-SWAP','4H')
  assert.deepEqual(seen,Object.values(quantMetricFeeds).map(f=>'/crypto/BTC-USDT-SWAP/'+f.path))
  assert.ok(peak<=4)
  assert.equal(result.modules['订单簿不平衡'].data.imbalance,0)
  assert.equal(result.modules['成交量与成交额'].data.turnoverStale,true)
  assert.ok(!JSON.stringify(result).includes('never-send'))
})

test('empty measurements cannot authorize sending and empty positions remain valid', async () => {
  for (const data of [{}, {instId:'BTC-USDT'}, {basis:null}, {basis:' '}]) {
    await assert.rejects(snapshot(async () => ({data}), ['basis'], 'BTC-USDT', '4H'), /未取得/)
  }
  const result = await snapshot(async path => ({data: path.includes('live/overview')
    ? {environment:'DEMO',connection:{environment:'DEMO',connected:true},at:1,account:{},positions:[],pending:[]} : {instId:'BTC-USDT'}}), ['basis','demo'], 'BTC-USDT','4H')
  assert.equal(result.modules['现货与永续基差'].reason, '数据不足')
  assert.equal(result.modules['OKX 模拟盘'].data.positions.total, 0)
  const zero = await snapshot(async () => ({data:{basis:0}}), ['basis'], 'BTC-USDT','4H')
  assert.equal(zero.modules['现货与永续基差'].data.basis, 0)
})

test('available slot starts next request while first request is pending', async () => {
  let release
  const slow = new Promise(resolve => {release = resolve})
  const started = []
  const pending = snapshot(async path => {
    started.push(path)
    if (started.length === 1) await slow
    return {data:{ratio:1, basis:0, imbalance:0, turnover24h:1, contracts:1}}
  }, ['longShort','basis','orderBook','volume','interest'], 'BTC-USDT','4H')
  await new Promise(resolve => setImmediate(resolve))
  const beforeRelease = started.length
  release()
  const result = await pending
  assert.equal(beforeRelease, 5)
  assert.deepEqual(Object.keys(result.modules), ['多空人数比','现货与永续基差','订单簿不平衡','成交量与成交额','合约持仓量'])
})

test('candle analysis includes indicator values and only exports plan fields for 4H', async () => {
  const get = async () => ({data:{candleCloseTime:'2026-12-11T00:00:00Z', indicators:{rsi14:0,ma50:1,macdDif:0,extra:1},
    tradePlan:{validUntil:'later', setups:[{direction:'LONG',trigger:'close above',invalidation:'close below',extra:1}]}}})
  for (const bar of ['1H','4H']) {
    const result = await snapshot(get,['candles'],'BTC-USDT',bar)
    const candle = result.modules['K 线技术面'].data
    assert.deepEqual(candle.indicators, {rsi14:0,ma50:1,macdDif:0})
    assert.equal(candle.candleCloseTime,'2026-12-11T00:00:00Z')
    if (bar === '1H') assert.equal(candle.tradePlan, undefined)
    else assert.deepEqual(candle.tradePlan, {validUntil:'later',setups:[{direction:'LONG',trigger:'close above',invalidation:'close below'}]})
  }
})

test('structure preview uses closed public bars only and refuses mixed private sources', async () => {
  const step=14400000
  const end=Math.floor(Date.now()/step)*step
  const candles=Array.from({length:61},(_,i)=>({datetime:new Date(end-(61-i)*step).toISOString(),confirmed:true,
    open:100,close:100,high:105,low:95,volume:20,privateData:'excluded'}))
  const get = async path => {
    assert.equal(path,'/crypto/XAU-USDT-SWAP/history/page')
    return {data:{candles,account:'excluded'}}
  }
  const result=await snapshot(get,['structure'],'XAU-USDT-SWAP','4H')
  assert.equal(result.modules['4H 量价结构'].data.priorWilderAtr14,10)
  assert.equal(JSON.stringify(result).includes('excluded'),false)
  const spy=await snapshot(async path=>{
    assert.equal(path,'/crypto/SPY-USDT-SWAP/history/page')
    return {data:{candles}}
  },['structure'],'SPY-USDT-SWAP','4H')
  assert.equal(spy.instId,'SPY-USDT-SWAP')
  await assert.rejects(snapshot(get,['structure','real'],'XAU-USDT-SWAP','4H'),/公开行情/)
  await assert.rejects(snapshot(get,['structure'],'XAU-USDT-SWAP','1H'),/仅支持/)
  candles[30].confirmed=false
  await assert.rejects(snapshot(get,['structure'],'XAU-USDT-SWAP','4H'),/未取得/)
})

test('four-market AI quick previews require fresh public candles and never export account fields',async()=>{
  const step=14400000,end=Math.floor(Date.now()/step)*step
  const candles=Array.from({length:61},(_,i)=>({datetime:new Date(end-(61-i)*step).toISOString(),confirmed:true,
    open:100,close:100,high:105,low:95,volume:20,secret:'excluded'})).reverse()
  for(const asset of ['BTC','QQQ','XAU','SPY']){
    const get=async (path,options)=>{
      assert.equal(path,'/crypto/'+asset+'-USDT-SWAP/history/page')
      assert.equal(options.params.bar,'4H')
      return {data:{candles,positions:['excluded']}}
    }
    const preview=await marketPreview(get,asset)
    assert.deepEqual(preview,await marketPreview(get,asset))
    assert.equal(preview.modules['4H 量价结构'].data.asOf,new Date(end).toISOString())
    assert.doesNotMatch(JSON.stringify(preview),/excluded|positions/)
  }
  await assert.rejects(marketPreview(async()=>({data:{candles,instId:'QQQ-USDT-SWAP'}}),'BTC'),/品种/)
  await assert.rejects(marketPreview(async()=>({data:{candles:candles.slice(1)}}),'BTC'),/收盘/)
  await assert.rejects(marketPreview(()=>assert.fail('must not fetch'),'ETH'),/请选择/)
})
test('AI refuses to combine demo and real or expose the wrong environment',async()=>{
  await assert.rejects(snapshot(()=>assert.fail('must not fetch'),['demo','real'],'BTC-USDT','4H'),/一个交易环境/)
  await assert.rejects(snapshot(async()=>({data:{environment:'REAL',connection:{environment:'REAL',connected:true},account:{},positions:[],pending:[],at:1}}),['demo'],'BTC-USDT','4H'),/未取得/)
})
