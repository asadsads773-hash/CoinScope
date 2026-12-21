import {test} from 'node:test'
import assert from 'node:assert/strict'
import {closedTrend,candidateSummary} from '../src/utils/fusionPulse.js'
import {H4} from '../src/utils/structure4h.js'

test('4H crossover ignores unfinished and future prices and rejects gaps',()=>{
 const rows=Array.from({length:102},(_,i)=>({datetime:new Date(i*H4).toISOString(),confirmed:true,close:i===99?150:i>=100?1:i>=79?99:100}))
 const signal=closedTrend(rows,100*H4+500)
 assert.equal(signal.cross,'金叉')
 assert.equal(signal.close,150)
 assert.equal(signal.fast,101.55)
 assert.deepEqual(closedTrend(rows.slice(0,100).reverse(),100*H4),signal)
 rows[98].provisional=true
 assert.equal(closedTrend(rows,100*H4),null)
})
test('only matched candidates with finite metrics are included, failed results are counted',()=>{
 const report={instId:'BTC-USDT-SWAP',bar:'4H',cases:[{id:'x',stressNetPnl:-5},{id:'y',stressNetPnl:0,private:'omit'},{id:'a',error:'failed',stressNetPnl:10},{id:'z',stressNetPnl:null}]}
 const batch=candidateSummary(report)
 assert.equal(batch.excluded,2)
 assert.deepEqual(batch.cases.map(c=>c.id),['y','x'])
 assert.ok(!JSON.stringify(batch).includes('private'))
 assert.equal(candidateSummary({...report,bar:'1H'}),null)
 assert.equal(candidateSummary({...report,instId:'ETH-USDT-SWAP'}),null)
})
