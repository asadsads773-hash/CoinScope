<script setup>
import { computed, ref } from 'vue'
import trial from '../structure-trial.json'
const bps = ref(14)
const f = trial.factors
const scenario = computed(()=>bps.value===14?'normal':'stress')
const labels = ['BTC','黄金','纳指 ETF']
const pct = n => (n*100).toFixed(2)+'%'
const date = t => new Date(t).toISOString().slice(0,10)
const rows = computed(() => trial.markets.map((m,i) => ({
  ...m, label:labels[i], base:m.results.find(x=>x.variant==='baseSide' && x.bps===bps.value),
  zone:m.results.find(x=>x.variant==='zoneSide' && x.bps===bps.value)
})))
</script>
<template>
  <section class="panel structure-trial">
    <header>
      <h2>4H 支撑阻力 · OKX 永续</h2>
      <select v-model="bps" aria-label="结构研究单边成本"><option :value="14">单边 0.14%</option><option :value="28">双倍 0.28%</option></select>
    </header>
    <p>已收盘样本 · {{ date(rows[0].start) }} 至 {{ date(rows[0].cutoff) }} UTC · 历史实验，未接入交易</p>
    <div class="markets">
      <article v-for="m in rows" :key="m.instId">
        <RouterLink :to="'/markets/'+m.instId">{{ m.label }} · {{ m.instId }} ↗</RouterLink>
        <dl>
          <dt>前 20 根高低点 · {{ m.base.n }} 笔</dt><dd :class="m.base.net<0?'negative':'positive'">{{ pct(m.base.net) }}</dd>
          <dt>量价聚类 · {{ m.zone.n }} 笔</dt><dd :class="m.zone.net<0?'negative':'positive'">{{ pct(m.zone.net) }}</dd>
          <dt>聚类相对差额</dt><dd>{{ ((m.zone.net-m.base.net)*100).toFixed(2) }} 个百分点</dd>
        </dl>
        <details><summary>聚类收益拆解</summary>
          <p>价格 {{ pct(m.zone.gross) }} · 资金费估算 {{ pct(m.zone.carry) }} · 成本 −{{ pct(m.zone.fees) }}</p>
          <p>{{ m.count }} 根 K 线（含预热） · {{ m.settlements }} 条资金费</p>
          <p>数据 SHA-256 {{ m.fingerprint }}</p>
        </details>
      </article>
    </div>
    <p v-if="rows.every(m=>m.zone.net<0)">三个市场的聚类方案均亏损，保留为研究图层。点击品种进入行情页，切换至 4 小时查看。</p>
    <details><summary>区域实验规则与局限</summary>
      <p>两组共用触区反转规则和前 60 根 Wilder ATR。聚类要求至少两个双侧确认的枢轴，以成交量、时间和价格距离排序。信号收盘后再等一根，按开盘价估算进出，持有三根，单次名义敞口为本金的 50%，不叠仓。</p>
      <p>资金费按实际结算费率与同期 K 线开盘价估算。成本为单边统一假设，未还原盘口、部分成交和强平。此处只比较区域算法，未复现完整交易计划。无独立终测。</p>
    </details>
    <template v-if="f">
      <h3>初始实验快照 · 三市场等权</h3>
      <p>{{ date(f.first) }} 至 {{ date(f.last) }} UTC 决策 · {{ f.days }} 天中交易 {{ f[scenario].activeDays }} 天 · 净收益 <strong>{{ pct(f[scenario].net) }}</strong> · 平仓时点最大回撤 {{ pct(f[scenario].drawdownAtExit) }} · 空仓 0%</p>
      <details><summary>查看 {{ f.controls.length }} 个固定规则对照</summary>
        <p>每周按前 42 天双倍成本后净收益选择，间隔一天。没有正收益则空仓。每日 UTC 00 时决策，04 时入场，次日 00 时退出。每个市场最多使用组合本金的六分之一。历史滚动结果存在选择偏差。</p>
        <p v-for="c in f.controls" :key="c.rule.join('-')">{{ c.rule[0]/6 }} 日{{ c.rule[1]>0?'动量':'反转' }} · {{ c.rule[2]?'放量确认':'不限量' }} · {{ pct(c[scenario].net) }}</p>
        <p>实验 SHA-256 {{ f.digest }}</p>
      </details>
    </template>
  </section>
</template>
<style scoped>
.structure-trial{padding:18px;min-width:0}
header{display:flex;align-items:center;justify-content:space-between;flex-wrap:wrap;gap:10px}
h2{font-size:17px;margin:0}
select{color:var(--ink);background:var(--surface);padding:7px;border:1px solid var(--line);border-radius:5px}
.markets{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:12px}
article{padding:14px;background:var(--paper);border-radius:6px}
a{font-size:13px;color:var(--accent);font-weight:600}
p,details,dl{font-size:12px;color:var(--muted);overflow-wrap:anywhere;line-height:1.65}
dl{display:grid;grid-template-columns:1fr auto;gap:6px}
dd{margin:0;text-align:right;font-weight:600}
summary{cursor:pointer}
@media(max-width:1100px){.markets{grid-template-columns:1fr}}
</style>
