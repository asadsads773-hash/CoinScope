import test from 'node:test'
import assert from 'node:assert/strict'
import {snapshot} from '../src/utils/aiSnapshot.js'
test('AI preview reads only selected paths and projects account data', async () => {
  const paths=[]
  const result=await snapshot(async path=>{
    paths.push(path)
    if(path==='/crypto/tickers') throw Error('offline')
    return {data:{sessions:[{accountId:'private',logs:['private'],instId:'ETH-USDT-SWAP',status:'ACTIVE'}]}}
  },['real','ticker'],'eth-usdt-swap','4H')
  assert.deepEqual(paths,['/quant/real/state','/crypto/tickers'])
  assert.deepEqual(result.modules['交易行情'],{unavailable:true})
  assert.deepEqual(result.modules['实盘量化'].data.sample,[{instId:'ETH-USDT-SWAP',status:'ACTIVE'}])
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
    return {data:{instId:'BTC-USDT-SWAP',imbalance:0,turnoverStale:true,apiKey:'never-send'}}
  },keys,'BTC-USDT-SWAP','4H')
  assert.deepEqual(seen,Object.values(quantMetricFeeds).map(f=>'/crypto/BTC-USDT-SWAP/'+f.path))
  assert.ok(peak<=4)
  assert.equal(result.modules['订单簿不平衡'].data.imbalance,0)
  assert.equal(result.modules['成交量与成交额'].data.turnoverStale,true)
  assert.ok(!JSON.stringify(result).includes('never-send'))
})
