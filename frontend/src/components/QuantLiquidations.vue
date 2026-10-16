<script setup>
import { computed } from 'vue'
import { useLiquidations } from '../composables/useLiquidations'

const props = defineProps({ instId: { type: String, required: true } })
const { records, status, error, subscribedAt, lastReceivedAt, refresh } = useLiquidations(() => props.instId)
const labels = { connecting: '正在订阅', connected: '已订阅', disconnected: '正在重连', paused: '已暂停' }
const latest = computed(() => records.value.slice(0, 8))
function number(value) { return Number(value).toLocaleString('en-US', { maximumFractionDigits: 8 }) }
function time(value) {
  return value ? new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' }).format(new Date(value)) : '—'
}
</script>

<template>
  <section class="quant-liquidations" aria-label="强平推送样本">
    <div class="quant-liquidation-heading">
      <div><span class="eyebrow">Liquidations</span><h3>强平推送样本 <small>{{ instId }}</small></h3></div>
      <div class="quant-liquidation-actions"><span :class="['quant-liquidation-status', { connected: status === 'connected' }]"><i></i>{{ labels[status] }}</span><button v-if="status === 'disconnected'" type="button" class="text-action" @click="refresh">重试</button></div>
    </div>
    <p v-if="error" class="quant-liquidation-error" role="status">{{ error }}</p>
    <div v-if="latest.length" class="quant-liquidation-table-wrap">
      <table class="quant-liquidation-table"><thead><tr><th>强平时间</th><th>被强平方向</th><th>数量 · 张</th><th>强平标记价 · USDT</th></tr></thead><tbody><tr v-for="row in latest" :key="row.key"><td>{{ time(row.updatedAt) }}</td><td :class="row.liquidatedSide === 'long' ? 'quant-liquidation-long' : 'quant-liquidation-short'">{{ row.liquidatedSide === 'long' ? '多仓' : '空仓' }}</td><td>{{ number(row.contracts) }}</td><td>{{ number(row.markPrice) }}</td></tr></tbody></table>
    </div>
    <p v-else class="quant-liquidation-empty">{{ status === 'connected' ? '当前品种尚未收到强平样本；未收到推送不代表没有强平。' : '等待公开频道连接并推送当前品种的强平样本。' }}</p>
    <div class="quant-liquidation-foot"><span>公开频道部分推送 · 仅保留本页接收的最近 15 分钟样本 · 断连期间不回补</span><span>{{ lastReceivedAt ? `最近收到 ${time(lastReceivedAt)}` : subscribedAt ? `订阅于 ${time(subscribedAt)}` : '公开 WebSocket' }}</span></div>
    <p class="quant-liquidation-scope">展示最近 8 条样本，不能据此计算平台或全市场强平总量；价格为强平标记价。</p>
  </section>
</template>

<style scoped>
.quant-liquidations { min-width: 0; padding-top: 19px; margin-top: 19px; border-top: 1px solid var(--line); }
.quant-liquidation-heading { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 12px; }
.quant-liquidation-heading h3 { margin: 5px 0 0; color: var(--ink); font: 600 15px/1.5 var(--display); }
.quant-liquidation-heading h3 small { margin-left: 7px; color: var(--faint); font: 10px var(--mono); }
.quant-liquidation-actions { display: flex; align-items: center; gap: 10px; font-size: 11px; }
.quant-liquidation-status { display: inline-flex; align-items: center; gap: 6px; color: var(--muted); }
.quant-liquidation-status i { width: 5px; height: 5px; border-radius: 50%; background: var(--faint); }
.quant-liquidation-status.connected { color: var(--green); }
.quant-liquidation-status.connected i { background: var(--green); }
.quant-liquidation-empty { margin: 14px 0; color: var(--muted); font-size: 11px; line-height: 1.8; }
.quant-liquidation-error { margin: 11px 0; color: var(--red); font-size: 11px; }
.quant-liquidation-foot { display: flex; flex-wrap: wrap; justify-content: space-between; gap: 6px 12px; margin-top: 12px; color: var(--faint); font-size: 10px; line-height: 1.8; }
.quant-liquidation-scope { margin: 5px 0 0; color: var(--faint); font-size: 10px; line-height: 1.7; }
.quant-liquidation-table-wrap { overflow-x: auto; margin-top: 14px; }
.quant-liquidation-table { width: 100%; border-collapse: collapse; text-align: right; white-space: nowrap; }
.quant-liquidation-table th { padding: 8px 10px; color: var(--faint); font-size: 10px; font-weight: 400; background: var(--paper); }
.quant-liquidation-table td { padding: 9px 10px; border-bottom: 1px solid var(--line); color: var(--muted); font: 11px var(--mono); }
.quant-liquidation-table th:first-child, .quant-liquidation-table td:first-child { padding-left: 0; text-align: left; }
.quant-liquidation-table th:last-child, .quant-liquidation-table td:last-child { padding-right: 0; }
.quant-liquidation-table .quant-liquidation-long { color: var(--red); }
.quant-liquidation-table .quant-liquidation-short { color: var(--green); }
@media(max-width:600px) { .quant-liquidation-heading h3 small { display: block; margin: 3px 0 0; } .quant-liquidation-table th, .quant-liquidation-table td { padding-left: 6px; padding-right: 6px; font-size: 9px; } }
</style>
