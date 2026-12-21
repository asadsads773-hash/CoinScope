import assert from 'node:assert/strict'
import {validSnapshot,normalizeBoard} from '../src/utils/decisionSnapshot.js'
import test from 'node:test'

const now=1800000000000
function record(instId='BTC-USDT-SWAP'){
  return {version:'structure-15m-v2',instId,execution:false,ready:true,available:true,
    state:'OBSERVE',cutoff:now,expires:now+900000,waiting:'独立样本不足',
    setup:{at:now,side:1,entry:100,stop:95,target:110,support:98,resistance:115,width:2,reasons:['支撑反弹']}}
}
const board=(...items)=>normalizeBoard({items,execution:false,now})
test('deadlines must match the close and future signals fail closed',()=>{
  assert.ok(validSnapshot(record(),now))
  for(const expires of [null,undefined,now,now+1800000])assert.ok(!validSnapshot({...record(),expires},now))
  assert.ok(!validSnapshot(record(),now-1))
})
test('direction must match ordered prices and the indicator cannot authorize execution',()=>{
  const item=record()
  assert.ok(!validSnapshot({...item,execution:true},now))
  item.setup.side=-1
  assert.ok(!validSnapshot(item,now))
  Object.assign(item.setup,{stop:105,target:90})
  assert.ok(validSnapshot(item,now))
})
test('no unverified probability and no promotion of a score to a win rate',()=>{
  const item=record()
  assert.equal(board(item)[0].probability,undefined)
  item.probability=.6
  assert.equal(board(item)[0].state,'WAIT')
  item.longStudy={train:{n:15},validation:{n:10},holdout:{n:30},probability:.6}
  assert.equal(board(item)[0].probability,.6)
  item.state='WAIT'
  assert.ok(!validSnapshot(item,now))
})
test('isolates a malformed or duplicate market without suppressing independent valid markets',()=>{
  const btc=record(), xau=record('XAU-USDT-SWAP')
  assert.deepEqual(board(btc,btc,xau).map(r=>r.state),['WAIT','OBSERVE','WAIT','WAIT'])
  assert.equal(board({...btc,version:'bad'},xau)[0].state,'WAIT')
  assert.equal(board(btc,xau)[0].state,'OBSERVE')
})
test('a malformed chart is discarded independently and history cannot switch markets',()=>{
  const btc=record()
  btc.history=[record('XAU-USDT-SWAP')]
  btc.chart=[{c:0}]
  const [item]=board(btc)
  assert.equal(item.state,'OBSERVE')
  assert.deepEqual(item.chart,[])
  assert.deepEqual(item.history,[])
})
