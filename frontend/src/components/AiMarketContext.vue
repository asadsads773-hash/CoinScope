<script setup>
import {ref, watch, onBeforeUnmount} from 'vue'
import api from '../utils/api'
import {paperAccountHeaders} from '../utils/paperAccount'
import {sources,snapshot,researchAssets,marketPreview} from '../utils/aiSnapshot'
import {newIdempotencyKey,requestMeta} from '../utils/aiAudit'
import {useRoute} from 'vue-router'
const route=useRoute()
const props=defineProps({profileId:String, disabled:Boolean})
const selected=ref(['ticker','candles']), symbol=ref('BTC-USDT-SWAP'), bar=ref('4H'), question=ref('概括当前行情、策略状态和需要关注的风险。')
const preview=ref(null), redactionPreview=ref(null), reply=ref(''), resultMeta=ref(null)
const error=ref(''), busy=ref(false), idempotencyKey=ref(newIdempotencyKey('analyze'))
const previewAsset=ref('')
const researchQuestion='只根据已收盘的 4H 行情解释支撑、阻力、价格行为和等待条件。缺少条件时不要猜测价位、账户收益或持仓，不生成交易指令。'
let controller
function clear(){controller?.abort();controller=null;busy.value=false;preview.value=null;redactionPreview.value=null;reply.value='';resultMeta.value=null;error.value='';idempotencyKey.value=newIdempotencyKey('analyze')}
function currentQuestion(){return previewAsset.value?researchQuestion:question.value.trim()}
function failureText(cause){const data=cause.response?.data;const parts=[data?.detail||'请求失败'];if(data?.code)parts.push('代码：'+data.code);if(data?.requestId)parts.push('请求标识：'+data.requestId);return parts.join(' · ')}
function resetPrepared(){redactionPreview.value=null;reply.value='';resultMeta.value=null;error.value='';idempotencyKey.value=newIdempotencyKey('analyze')}
function structurePreview(asset) {
  previewAsset.value = ''
  selected.value = ['structure']
  symbol.value = asset + '-USDT-SWAP'
  bar.value = '4H'
  question.value = '对照前20根高低点和量价聚类诊断4H价格行为。只解释 conditionalPlans 中已有的多空触发边界、失效边界和对侧目标。confirmed 为假时说明等待理由。计划为空时不补造价位。不猜测概率或收益，不下单。'
}
function researchPreview(asset) {
  previewAsset.value=asset
  run(false)
}
watch([selected,symbol,bar,previewAsset,()=>props.profileId,()=>props.disabled],clear,{deep:true,flush:'sync'})
watch(question,resetPrepared)
watch([()=>route?.query?.structure,()=>route?.query?.market],([structure,asset])=>{
  if(researchAssets.includes(asset))researchPreview(asset)
  else if(researchAssets.includes(structure))structurePreview(structure)
  else previewAsset.value=''
},{immediate:true})
// The parent may still be loading the selected AI profile when this component mounts.
watch(()=>props.disabled,disabled=>{
  if(!disabled && previewAsset.value && !preview.value)run(false)
},{flush:'post'})
onBeforeUnmount(clear)
async function run(send){
  if(busy.value || props.disabled) return
  const job=new AbortController();controller=job;busy.value=true;error.value='';reply.value=''
  try {
    if(previewAsset.value){
      const prior=preview.value
      preview.value=null
      const current=await marketPreview((...args)=>api.get(...args),previewAsset.value,job.signal)
      if(controller!==job)return
      preview.value=current
      if(!send){
        const {data}=await api.post('/system/llm/redact-preview',{question:currentQuestion(),context:current},
          {signal:job.signal,timeout:12000})
        if(controller===job)redactionPreview.value=data
        return
      }
      if(JSON.stringify(prior)!==JSON.stringify(current)){
        error.value='行情已变化，未发送。请核对更新后的预览，再确认发送。'
        return
      }
    }
    if(send){
      if(!redactionPreview.value)return
      const {data}=await api.post('/system/llm/analyze',{id:props.profileId,question:currentQuestion(),context:preview.value},
        {signal:job.signal,timeout:35000,headers:{'Idempotency-Key':idempotencyKey.value}})
      if(controller===job){reply.value=data.text;resultMeta.value=requestMeta(data)}
    }else{
      preview.value=null;redactionPreview.value=null;reply.value='';resultMeta.value=null
      const data=await snapshot((...args)=>api.get(...args),selected.value,symbol.value,bar.value,job.signal,paperAccountHeaders())
      if(controller!==job)return
      preview.value=data
      const {data:redacted}=await api.post('/system/llm/redact-preview',{question:currentQuestion(),context:data},
        {signal:job.signal,timeout:12000})
      if(controller===job)redactionPreview.value=redacted
    }
  }catch(e){if(controller===job) error.value=failureText(e)}
  finally{if(controller===job)busy.value=false}
}
</script>
<template>
<section class="panel context">
  <h2>跨模块 AI 分析</h2>
  <fieldset :disabled="busy || disabled"><legend>V12 公开行情 · 点击预览</legend>
    <button v-for="asset in researchAssets" :key="asset" type="button" class="outline-action" :aria-pressed="previewAsset===asset" @click="researchPreview(asset)">{{asset}}</button>
    <button v-if="previewAsset" class="outline-action" type="button" @click="previewAsset=''">返回自选数据</button>
  </fieldset>
  <p v-if="previewAsset">{{previewAsset}} 永续 · 4H · 仅预览公开行情和研究指标。确认后将发送给当前模型供应商，不含账户数据。模型不能下单。</p>
  <template v-else>
  <fieldset :disabled="busy || disabled"><legend>4H 价格行为 · 仅填入公开数据选项</legend>
    <button v-for="asset in researchAssets" :key="asset" type="button" class="outline-action" @click="structurePreview(asset)">{{asset}}</button>
  </fieldset>
  <p>选择要读取的数据。预览只访问本站，确认发送后，所选摘要和问题才会发给当前模型供应商。模型不能下单。</p>
  <fieldset :disabled="busy || disabled"><legend>数据来源</legend>
    <label v-for="([label],key) in sources" :key="key"><input v-model="selected" type="checkbox" :value="key" :disabled="(key==='demo'&&selected.includes('real'))||(key==='real'&&selected.includes('demo'))"> {{label}}</label>
  </fieldset>
  <label>行情品种 <input v-model="symbol" maxlength="40"></label>
  <label>周期 <select v-model="bar"><option>15m</option><option>1H</option><option>4H</option></select></label>
  <button class="outline-action" :disabled="!selected.length || busy || disabled" @click="run(false)">读取并预览</button>
  </template>
  <template v-if="preview"><details open><summary>服务端脱敏预览（原始密钥与账户标识已移除）</summary><pre v-if="redactionPreview">{{redactionPreview.preview}}</pre><p v-else role="status">正在生成脱敏预览…</p></details>
    <p v-if="previewAsset">{{researchQuestion}}</p>
    <label v-else>分析问题 <textarea v-model="question" maxlength="1000" rows="2"/></label>
    <p v-if="redactionPreview">已脱敏 {{redactionPreview.redactions}} 处，确认后只发送脱敏内容。</p>
    <button class="outline-action" :disabled="busy || disabled || !redactionPreview || (!previewAsset && !question.trim())" @click="run(true)">发送给当前模型</button>
  </template>
  <p v-if="busy" role="status">请求处理中…</p><p v-if="error" role="alert">{{error}}</p>
  <div v-if="resultMeta" class="result-meta"><span>请求 {{resultMeta.requestId}}</span><span>{{resultMeta.cost}}</span><span v-if="resultMeta.cacheHit">缓存命中</span><span v-if="resultMeta.degraded">降级返回</span><RouterLink :to="{path:'/system/llm',query:{requestId:resultMeta.requestId}}">查看调用记录</RouterLink></div>
  <p v-if="reply" class="reply">{{reply}}</p>
</section></template>
<style scoped>
.context{padding:16px;display:grid;gap:12px;min-width:0}.context fieldset{display:flex;flex-wrap:wrap;gap:12px}.context pre{max-height:16rem;overflow:auto;white-space:pre-wrap;overflow-wrap:anywhere}.context .reply{white-space:pre-wrap}.result-meta{display:flex;flex-wrap:wrap;gap:8px;font-size:13px}
</style>
