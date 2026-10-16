<script setup>
import {
  ArrowDown, ArrowLeft, ArrowRight, ArrowUp, Bell, Clock,
  Compass, DataBoard, Help, Link, Menu, Operation, Plus, Search, Setting,
  Star, TrendCharts, Wallet, Close,
} from '@element-plus/icons-vue'

const props = defineProps({ name: { type: String, required: true } })
const icons = {
  arrowDown: ArrowDown, arrowLeft: ArrowLeft, arrowRight: ArrowRight, arrowUp: ArrowUp,
  bell: Bell, chart: TrendCharts, chevronDown: ArrowDown, help: Help,
  clock: Clock, command: Operation, compass: Compass, dashboard: DataBoard,
  menu: Menu, plus: Plus, search: Search, settings: Setting, star: Star,
  wallet: Wallet, external: Link, close: Close,
}
</script>

<template>
  <component :is="icons[props.name] || Compass" aria-hidden="true" />
</template>
