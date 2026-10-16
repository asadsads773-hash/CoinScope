<script setup>
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as echarts from 'echarts/core'
import { LineChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, AxisPointerComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import { equityDrawdowns } from '../utils/prediction'

echarts.use([LineChart, GridComponent, TooltipComponent, AxisPointerComponent, CanvasRenderer])
const props = defineProps({ points: { type: Array, default: () => [] } })
const host = ref(null)
let chart
let observer
function render() {
  if (!chart) return
  const dates = props.points.map(point => new Date(Number(point.time)).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', month: '2-digit', day: '2-digit', hour: '2-digit', hourCycle: 'h23' }))
  const axis = index => ({ type: 'category', gridIndex: index, data: dates, boundaryGap: false,
    axisTick: { show: false }, axisLine: { lineStyle: { color: '#e4e9ef' } }, axisLabel: { show: index === 1, color: '#74818b', fontSize: 10, hideOverlap: true } })
  chart.setOption({ animation: false,
    grid: [{ left: 73, right: 18, top: 28, bottom: 108 }, { left: 73, right: 18, height: 49, bottom: 28 }],
    axisPointer: { link: [{ xAxisIndex: 'all' }] },
    tooltip: { trigger: 'axis', renderMode: 'richText', backgroundColor: '#17212b', borderWidth: 0,
      textStyle: { color: '#fff', fontSize: 12 }, formatter: values => {
        const index = values?.[0]?.dataIndex; const p = props.points[index]
        return p ? `${dates[index]}\n策略权益 ${Number(p.equity).toFixed(2)} USDT\n买入持有 ${Number(p.benchmark).toFixed(2)} USDT\n回撤 ${equityDrawdowns(props.points)[index].toFixed(2)}%` : ''
      } },
    xAxis: [axis(0), axis(1)],
    yAxis: [{ scale: true, name: '权益 · USDT', nameTextStyle: { color: '#74818b', fontSize: 10 }, axisLabel: { color: '#74818b', fontSize: 10 }, splitLine: { lineStyle: { color: '#edf1f5' } } },
      { gridIndex: 1, max: 0, name: '回撤', nameTextStyle: { color: '#74818b', fontSize: 10 }, axisLabel: { color: '#74818b', fontSize: 10, formatter: value => `${value}%` }, splitNumber: 1, splitLine: { show: false } }],
    series: [{ name: '策略权益', type: 'line', data: props.points.map(p => Number(p.equity)), symbol: 'none', lineStyle: { color: '#00876c', width: 2 }, areaStyle: { color: '#00876c0c' } },
      { name: '买入持有', type: 'line', data: props.points.map(p => Number(p.benchmark)), symbol: 'none', lineStyle: { color: '#94a3b8', width: 1.2, type: 'dashed' } },
      { name: '回撤', type: 'line', xAxisIndex: 1, yAxisIndex: 1, data: equityDrawdowns(props.points), symbol: 'none', lineStyle: { color: '#d95763', width: 1 }, areaStyle: { color: '#d9576320' } }],
  }, { notMerge: true })
}
onMounted(async () => { await nextTick(); chart = echarts.init(host.value); observer = new ResizeObserver(() => chart?.resize()); observer.observe(host.value); render() })
watch(() => props.points, render)
onBeforeUnmount(() => { observer?.disconnect(); chart?.dispose() })
</script>
<template><div ref="host" class="prediction-equity-canvas" role="img" :aria-label="`样本外策略权益、买入持有基准和回撤曲线，共 ${points.length} 个小时。`"></div></template>
<style scoped>.prediction-equity-canvas { width:100%; height:340px; } @media(max-width:600px) { .prediction-equity-canvas { height:290px; } }</style>
