<script setup>
import { useMarketStore } from '../stores/market'
import { useWatchlistPerpetuals } from '../composables/useWatchlistPerpetuals'
import { authSession } from '../utils/authSession.js'
import QuantFactorScan from '../components/QuantFactorScan.vue'
import Workbench from './Workbench.vue'

defineProps({ visible: { type: Boolean, default: true } })
const emit = defineEmits(['review'])
const { options, status, unavailable, retry } = useWatchlistPerpetuals(useMarketStore())
</script>

<template>
  <div class="factor-research">
    <QuantFactorScan :options="options" :status="status" :unavailable="unavailable" :visible="visible"
      @retry="retry" @review="(instId, bar) => emit('review', instId, bar)" />
    <Workbench v-if="authSession.user?.canTrade" factor-panel :visible="visible" />
  </div>
</template>

<style scoped>
.factor-research { display:grid; grid-template-columns:minmax(0,1fr); gap:16px; min-width:0 }
.factor-scan { padding:16px 20px; border-inline-start:3px solid var(--accent) }
</style>
