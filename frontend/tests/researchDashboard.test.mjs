import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import { runInNewContext } from 'node:vm'
import { ref, computed } from 'vue'

const source = path => readFileSync(new URL('../src/' + path, import.meta.url),'utf8')
test('spot account risk3band does not index a nonexistent funding audit', () => {
  const script = source('components/ResearchAccounts.vue').match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm,'')
  const ctx = { ref, computed, onMounted(){}, onUnmounted(){} }
  runInNewContext(script + '\nglobalThis.panel={result,fundingAudit,fundingDays}',ctx)
  const {result, fundingAudit, fundingDays} = ctx.panel
  result.value = {report:{audit:{gaps:18,7:[7,2,0,1],28:[28,3,2,1]}}}
  assert.equal(fundingDays.risk3band, undefined)
  assert.equal(fundingAudit({name:'risk3band'}), undefined)
  assert.equal(fundingAudit({name:'7d'})[3], 1)
  assert.equal(fundingAudit({name:'28d'})[2], 2)
  assert.doesNotMatch(source('components/ResearchAccounts.vue'), /endsWith\(/)
})
test('history selection covers both costs and reconciles signed PnL', () => {
  const history = JSON.parse(source('research-history.json'))
  for (const row of history.rows) assert.ok(Math.abs(row.price + row.funding - row.cost - row.total)<1e-6)
  for (const venue of ['binance','bybit']) for (const year of venue==='binance'?[2022,2023,2024,2025]:[2025]) {
    for (const bp of [14,28]) for (const name of ['base','core']) {
      assert.equal(history.rows.filter(r=>r.venue===venue && r.year===year && r.bp===bp && r.name===name).length,1)
    }
  }
  assert.equal(history.pools.length,32)
})
