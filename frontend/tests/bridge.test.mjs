import test from 'node:test'
import assert from 'node:assert/strict'
import {executionLink,readQuantSelection,reviewedDemo} from '../src/utils/quantSelection.js'

const sample={templateId:'double-ma',instId:'BTC-USDT-SWAP',bar:'4H',parameters:{fast_window:20,slow_window:99,enabled:false}}
test('handoff carries parameters but never amounts, credentials or execution flags',()=>{
 for(const real of [true,false]){
  const link=executionLink({...sample,unitVolume:2,unitNotionalUsdt:20,leverage:5,confirmReal:true},real)
  assert.deepEqual(readQuantSelection(link.query),sample)
  assert.equal(link.name,real?'quant-real':'quant-strategies')
  assert.deepEqual(Object.keys(link.query).sort(),['bar','instId','parameters','templateId'])
 }
 assert.equal(executionLink({...sample,templateId:'test-strategy'}),null)
 assert.equal(executionLink({...sample,parameters:{foo:'bad'}}),null)
})
test('demo handoff requires stopped, reconciled, eligible session and both fills',()=>{
 const spec={id:sample.templateId}
 const connection={environment:'DEMO',connected:true}
 const ledger={status:'MATCHED',actualNetContracts:0,sessionManagedNetContracts:0}
 const orders=['OPEN','CLOSE'].map(offset=>({offset,status:'ALLTRADED',traded:1}))
 const session={...sample,status:'STOPPED',orders}
 assert.equal(reviewedDemo(session,spec,connection,ledger),true)
 const net=orders.map((o,i)=>({...o,posSide:'net',offset:'NONE',reduceOnly:i===1}))
 assert.equal(reviewedDemo({...session,orders:net},spec,connection,ledger),true)
 delete net[0].reduceOnly
 assert.equal(reviewedDemo({...session,orders:net},spec,connection,ledger),false)
 for(const changes of [{orders:[]},{status:'RUNNING'},{orders:orders.slice(1)},{orders:[...orders,{status:'NOTTRADED'}]}])
  assert.equal(reviewedDemo({...session,...changes},spec,connection,ledger),false)
 assert.equal(reviewedDemo(session,{...spec,paperOnly:true},connection,ledger),false)
 assert.equal(reviewedDemo(session,spec,connection,{...ledger,actualNetContracts:1}),false)
 assert.equal(reviewedDemo(session,spec,{...connection,environment:'REAL'},ledger),false)
})
