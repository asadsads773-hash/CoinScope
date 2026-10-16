<script setup>
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as echarts from 'echarts/core'
import { LineChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, AxisPointerComponent, MarkLineComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'

echarts.use([LineChart, GridComponent, TooltipComponent, AxisPointerComponent, MarkLineComponent, CanvasRenderer])
const props = defineProps({ points: { type: Array, default: () => [] }, capital: { type: Number, required: true } })
const element = ref(null)
let chart
let observer
const fontFamily = 'Cascadia Code, Consolas, Microsoft YaHei, monospace'
const number = value => Number(value).toLocaleString('en-US', { maximumFractionDigits: 2 })

function render() {
  if (!chart) return
  const dates = props.points.map(point => String(point.date).slice(0, 10))
  const axis = index => ({
    type: 'category', gridIndex: index, data: dates, boundaryGap: false,
    axisTick: { show: false }, axisLine: { lineStyle: { color: '#e4e9ef' } },
    axisLabel: { color: '#6b7b88', fontFamily, fontSize: 10, hideOverlap: true, show: index === 1, formatter: value => value.slice(5) },
    axisPointer: { show: true },
  })
  chart.setOption({
    animation: !window.matchMedia('(prefers-reduced-motion: reduce)').matches,
    animationDuration: 280,
    grid: [{ left: 72, right: 20, top: 25, bottom: 115 }, { left: 72, right: 20, height: 50, bottom: 32 }],
    axisPointer: { link: [{ xAxisIndex: 'all' }] },
    tooltip: {
      trigger: 'axis', renderMode: 'richText', backgroundColor: '#17212b', borderWidth: 0,
      textStyle: { color: '#fff', fontSize: 12, fontFamily }, padding: [12, 16],
      formatter: values => {
        const index = values[0]?.dataIndex
        const point = props.points[index]
        return point ? `${dates[index]} UTC\n账户权益  ${number(point.balance)} USDT\n回撤  ${number(point.drawdown)} USDT\n区间日盈亏  ${number(point.netPnl)} USDT` : ''
      },
    },
    xAxis: [axis(0), axis(1)],
    yAxis: [
      { type: 'value', scale: true, name: '权益 · USDT', nameTextStyle: { color: '#6b7b88', fontSize: 10 }, axisLabel: { color: '#6b7b88', fontFamily, fontSize: 10, formatter: value => Math.abs(value) >= 1000 ? `${number(value / 1000)}k` : number(value) }, splitLine: { lineStyle: { color: '#edf1f5' } } },
      { type: 'value', gridIndex: 1, max: 0, name: '回撤', nameTextStyle: { color: '#6b7b88', fontSize: 10 }, axisLabel: { color: '#6b7b88', fontFamily, fontSize: 10, formatter: value => Math.abs(value) >= 1000 ? `${number(value / 1000)}k` : number(value) }, splitNumber: 1, splitLine: { lineStyle: { color: '#edf1f5' } } },
    ],
    series: [
      { name: '账户权益', type: 'line', data: props.points.map(point => Number(point.balance)), symbol: 'circle', symbolSize: props.points.length === 1 ? 8 : 5, showSymbol: props.points.length < 3, lineStyle: { color: '#00876c', width: 2 }, itemStyle: { color: '#00876c' }, areaStyle: { color: 'rgba(0,135,108,.055)' }, emphasis: { focus: 'series' }, markLine: { silent: true, symbol: 'none', label: { show: false }, lineStyle: { color: '#94a4b0', type: 'dashed', width: 1 }, data: [{ yAxis: props.capital }] } },
      { name: '回撤', type: 'line', xAxisIndex: 1, yAxisIndex: 1, data: props.points.map(point => Number(point.drawdown)), symbol: 'circle', symbolSize: 5, showSymbol: props.points.length < 3, lineStyle: { color: '#d95763', width: 1 }, itemStyle: { color: '#d95763' }, areaStyle: { color: 'rgba(217,87,99,.15)' } },
    ],
  }, { notMerge: true })
}

onMounted(async () => {
  await nextTick()
  chart = echarts.init(element.value)
  observer = new ResizeObserver(() => chart?.resize())
  observer.observe(element.value)
  render()
})
watch(() => [props.points, props.capital], render)
onBeforeUnmount(() => { observer?.disconnect(); chart?.dispose() })
</script>

<template>
  <div ref="element" class="quant-equity-canvas" role="img" :aria-label="`按日统计的账户权益和回撤曲线，共 ${points.length} 个交易日。起始资金 ${capital} USDT。`"></div>
</template>

<style scoped>
.quant-equity-canvas { width: 100%; height: 320px; }
@media (max-width: 600px) { .quant-equity-canvas { height: 290px; } }
</style>
