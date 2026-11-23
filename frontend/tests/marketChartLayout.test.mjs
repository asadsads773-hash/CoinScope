import test from 'node:test'
import assert from 'node:assert/strict'
import * as echarts from 'echarts/core'
import { CandlestickChart, BarChart } from 'echarts/charts'
import { GridComponent, DataZoomInsideComponent } from 'echarts/components'
import { SVGRenderer } from 'echarts/renderers'
import { marketChartGrids } from '../src/utils/marketChartLayout.js'
echarts.use([CandlestickChart,BarChart,GridComponent,DataZoomInsideComponent,SVGRenderer])
test('real ECharts keeps candle and activity category centers aligned on desktop/mobile, zoom, append and prepend',()=>{
  for(const width of [340,800]) {
    const chart=echarts.init(null,null,{renderer:'svg',ssr:true,width,height:400})
    try {
      for(const count of [30,31,330]) for(const zoom of [{start:0,end:100},{start:35,end:78}]) {
        const dates=Array.from({length:count},(_,i)=>String(i))
        chart.setOption({animation:false,grid:marketChartGrids(),xAxis:[{type:'category',data:dates,boundaryGap:true},{type:'category',gridIndex:1,data:dates,boundaryGap:true}],yAxis:[{min:60000,max:120000,position:'right'},{gridIndex:1,position:'right',axisLabel:{formatter:v=>`${v}百万`}}],dataZoom:[{type:'inside',xAxisIndex:[0,1],...zoom}],series:[{type:'candlestick',data:dates.map(()=>[95000,96000,93000,97000])},{type:'bar',xAxisIndex:1,yAxisIndex:1,data:dates.map(()=>1e10)}]},true)
        const index=Math.round(count*(zoom.start+zoom.end)/200)
        assert.ok(Math.abs(chart.convertToPixel({xAxisIndex:0},dates[index])-chart.convertToPixel({xAxisIndex:1},dates[index]))<.001)
      }
    } finally {chart.dispose()}
  }
})
