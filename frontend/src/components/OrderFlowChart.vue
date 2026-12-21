<script setup>
import { bindChartDismissal } from '../utils/chartTooltip.js'
let unbindTooltip
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as echarts from 'echarts/core'
import { BarChart, LineChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, MarkLineComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import { metricQuantity, metricSigned, metricTime } from '../utils/quantMarketMetrics'

echarts.use([BarChart, LineChart, GridComponent, TooltipComponent, MarkLineComponent, CanvasRenderer])
const props = defineProps({ points: { type: Array, default: () => [] }, unit: { type: String, required: true } })
const element = ref(null)
let chart, observer, disposed = false
const fontFamily = 'Cascadia Code, Consolas, Microsoft YaHei, monospace'

function render() {
  if (!chart) return
  const styles = getComputedStyle(element.value)
  const green = styles.getPropertyValue('--green').trim() || '#00876c'
  const red = styles.getPropertyValue('--red').trim() || '#d95763'
  const ink = styles.getPropertyValue('--ink').trim() || '#17212b'
  chart.setOption({
    animation: !window.matchMedia('(prefers-reduced-motion: reduce)').matches,
    animationDuration: 250,
    grid: { left: 68, right: 54, top: 34, bottom: 28 },
    tooltip: {
      trigger: 'axis', hideDelay: 0, enterable: false, confine: true, renderMode: 'richText', backgroundColor: ink, borderWidth: 0,
      textStyle: { color: '#fff', fontSize: 11, fontFamily }, padding: [10, 14],
      formatter: values => {
        const point = props.points[values[0]?.dataIndex]
        return point ? `${metricTime(point.timestamp)} 北京时间\n主动买入 ${metricQuantity(point.buyVolume)} ${props.unit}\n主动卖出 ${metricQuantity(point.sellVolume)} ${props.unit}\n桶内差额 ${metricSigned(point.delta, 6)} ${props.unit}\n窗口 CVD ${metricSigned(point.cvd, 6)} ${props.unit}` : ''
      },
    },
    xAxis: { type: 'category', data: props.points.map(point => point.timestamp), axisTick: { show: false }, axisLine: { lineStyle: { color: '#e4e9ef' } }, axisLabel: { color: '#6b7b88', fontFamily, fontSize: 9, hideOverlap: true, formatter: value => metricTime(value).slice(-8, -3) } },
    yAxis: [
      { type: 'value', name: `CVD · ${props.unit}`, nameTextStyle: { color: '#6b7b88', fontSize: 9 }, axisLabel: { color: '#6b7b88', fontFamily, fontSize: 9, formatter: value => Math.abs(value) >= 1000 ? `${metricQuantity(value / 1000)}k` : metricQuantity(value) }, splitLine: { lineStyle: { color: '#edf1f5' } } },
      { type: 'value', name: '桶内差额', nameTextStyle: { color: '#6b7b88', fontSize: 9 }, axisLabel: { color: '#6b7b88', fontFamily, fontSize: 9, formatter: value => Math.abs(value) >= 1000 ? `${metricQuantity(value / 1000)}k` : metricQuantity(value) }, splitLine: { show: false } },
    ],
    series: [
      { name: '桶内差额', type: 'bar', yAxisIndex: 1, data: props.points.map(point => ({ value: point.delta, itemStyle: { color: point.delta >= 0 ? green : red, opacity: .3 } })), barMaxWidth: 8 },
      { name: '窗口 CVD', type: 'line', data: props.points.map(point => point.cvd), showSymbol: props.points.length < 3, symbolSize: 5, lineStyle: { color: ink, width: 2 }, itemStyle: { color: ink }, markLine: { silent: true, symbol: 'none', label: { show: false }, lineStyle: { color: '#94a4b0', type: 'dashed', width: 1 }, data: [{ yAxis: 0 }] } },
    ],
  }, { notMerge: true })
}

onMounted(async () => {
  await nextTick()
  if (disposed || !element.value) return
  chart = echarts.init(element.value)
  unbindTooltip = bindChartDismissal(chart)
  observer = new ResizeObserver(() => chart?.resize())
  observer.observe(element.value)
  render()
})
watch(() => [props.points, props.unit], render)
onBeforeUnmount(() => {
  unbindTooltip?.()
  disposed = true; observer?.disconnect(); chart?.dispose() })
</script>

<template>
  <div ref="element" class="order-flow-canvas" role="img" :aria-label="`累计成交量差曲线与每 5 分钟主动买卖差额，共 ${points.length} 个桶，单位 ${unit}，CVD 在窗口起点归零。`"></div>
</template>

<style scoped>
.order-flow-canvas { width: 100%; height: 220px; }
@media (max-width: 600px) { .order-flow-canvas { height: 210px; } }
</style>
