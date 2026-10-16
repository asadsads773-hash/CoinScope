<script setup>
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as echarts from 'echarts/core'
import { CandlestickChart, LineChart, BarChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, AxisPointerComponent, DataZoomInsideComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import { emaValues } from '../utils/prediction'

echarts.use([CandlestickChart, LineChart, BarChart, GridComponent, TooltipComponent, AxisPointerComponent, DataZoomInsideComponent, CanvasRenderer])
const props = defineProps({ candles: { type: Array, default: () => [] }, fast: { type: Number, default: 20 }, slow: { type: Number, default: 60 } })
const host = ref(null)
let chart
let observer
const formatTime = value => new Date(Number(value)).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', month: '2-digit', day: '2-digit', hour: '2-digit', hourCycle: 'h23' })

function render() {
  if (!chart) return
  const dates = props.candles.map(candle => formatTime(candle.time))
  const axis = (index) => ({ type: 'category', gridIndex: index, data: dates, boundaryGap: true,
    axisTick: { show: false }, axisLine: { lineStyle: { color: '#e4e9ef' } },
    axisLabel: { show: index === 1, color: '#74818b', fontSize: 10, hideOverlap: true } })
  chart.setOption({
    animation: false,
    grid: [{ left: 67, right: 20, top: 16, bottom: 99 }, { left: 67, right: 20, height: 49, bottom: 28 }],
    axisPointer: { link: [{ xAxisIndex: 'all' }] },
    tooltip: { trigger: 'axis', renderMode: 'richText', backgroundColor: '#17212b', borderWidth: 0,
      textStyle: { color: '#fff', fontSize: 12 }, axisPointer: { type: 'cross' },
      formatter: items => {
        const candle = props.candles[items?.[0]?.dataIndex]
        return candle ? `${formatTime(candle.time)}\n开盘 ${Number(candle.open).toLocaleString()}\n收盘 ${Number(candle.close).toLocaleString()}\n最高 ${Number(candle.high).toLocaleString()}\n最低 ${Number(candle.low).toLocaleString()}\n成交量 ${Number(candle.volume).toLocaleString()} 张` : ''
      } },
    xAxis: [axis(0), axis(1)],
    yAxis: [{ scale: true, axisLabel: { color: '#74818b', fontSize: 10 }, splitLine: { lineStyle: { color: '#edf1f5' } } },
      { gridIndex: 1, splitNumber: 1, axisLabel: { color: '#74818b', fontSize: 9, formatter: value => value >= 1000 ? `${(value / 1000).toFixed(0)}k` : value }, splitLine: { show: false } }],
    dataZoom: [{ type: 'inside', xAxisIndex: [0, 1], start: props.candles.length > 100 ? 50 : 0, end: 100 }],
    series: [
      { name: 'BTC 1H', type: 'candlestick', data: props.candles.map(c => [Number(c.open), Number(c.close), Number(c.low), Number(c.high)]), itemStyle: { color: '#00876c', color0: '#d95763', borderColor: '#00876c', borderColor0: '#d95763' } },
      { name: `EMA ${props.fast}`, type: 'line', data: emaValues(props.candles, props.fast), symbol: 'none', lineStyle: { color: '#bf8d35', width: 1.4 } },
      { name: `EMA ${props.slow}`, type: 'line', data: emaValues(props.candles, props.slow), symbol: 'none', lineStyle: { color: '#6379a9', width: 1.4 } },
      { name: '成交量 · 张', type: 'bar', xAxisIndex: 1, yAxisIndex: 1, data: props.candles.map(c => ({ value: Number(c.volume), itemStyle: { color: Number(c.close) >= Number(c.open) ? '#00876c70' : '#d9576370' } })) },
    ],
  }, { notMerge: true })
}
onMounted(async () => { await nextTick(); chart = echarts.init(host.value); observer = new ResizeObserver(() => chart?.resize()); observer.observe(host.value); render() })
watch(() => [props.candles, props.fast, props.slow], render)
onBeforeUnmount(() => { observer?.disconnect(); chart?.dispose() })
</script>

<template><div ref="host" class="prediction-market-canvas" role="img" :aria-label="`BTC 永续 1 小时已收盘 K 线、EMA 均线及成交量，共 ${candles.length} 根。`"></div></template>
<style scoped>.prediction-market-canvas { width: 100%; height: 360px; } @media(max-width:600px) { .prediction-market-canvas { height: 290px; } }</style>
