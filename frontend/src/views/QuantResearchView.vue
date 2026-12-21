<script setup>
import { defineAsyncComponent } from 'vue'

const DecisionIndicator = defineAsyncComponent(() => import('../components/DecisionIndicator.vue'))
</script>

<template>
  <main class="quant-research-fusion">
    <header class="fusion-header">
      <div>
        <p class="eyebrow">量化研究 · 自动融合</p>
        <h1>多空决策</h1>
      </div>
      <span class="readonly-badge">仅研究 · 不下单</span>
    </header>
    <section class="fusion-banner" aria-label="研究自动融合状态">
      <strong>所有研究能力已融合到多空决策</strong>
      <span>服务器自动编排市场状态、价格行为、回测、因子、融合、样本外验证和 AI 增强结果。</span>
    </section>
    <DecisionIndicator />
  </main>
</template>

<style scoped>
.quant-research-fusion{display:grid;gap:16px;min-width:0}
.fusion-header{display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap}
.eyebrow{margin:0 0 5px;color:var(--muted);font-size:12px}
h1{margin:0;font-size:26px}
.readonly-badge{padding:7px 10px;border:1px solid var(--line);border-radius:6px;color:var(--muted);font-size:12px}
.fusion-banner{display:flex;align-items:center;gap:12px;flex-wrap:wrap;padding:12px 16px;border:1px solid var(--line);border-left:3px solid var(--accent);border-radius:8px;background:var(--panel,#fff);color:var(--muted);font-size:12px;line-height:1.6}
.fusion-banner strong{color:var(--ink);font-size:14px}
</style>
