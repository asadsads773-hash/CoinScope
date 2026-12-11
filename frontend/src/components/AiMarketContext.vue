<script setup>
import {ref, watch, onBeforeUnmount} from 'vue'
import api from '../utils/api'
import {paperAccountHeaders} from '../utils/paperAccount'
import {sources,snapshot} from '../utils/aiSnapshot'
const props=defineProps({profileId:String, disabled:Boolean})
const selected=ref(['ticker','candles']), symbol=ref('BTC-USDT-SWAP'), bar=ref('4H'), question=ref('概括当前行情、策略状态和需要关注的风险。')
const preview=ref(null), reply=ref(''), error=ref(''), busy=ref(false)
let controller
function clear(){controller?.abort();controller=null;busy.value=false;preview.value=null;reply.value='';error.value=''}
watch([selected,symbol,bar,()=>props.profileId,()=>props.disabled],clear,{deep:true,flush:'sync'})
onBeforeUnmount(clear)
async function run(send){
  if(busy.value || props.disabled) return
  const job=new AbortController();controller=job;busy.value=true;error.value='';reply.value=''
  try {
    if(send){
      const {data}=await api.post('/system/llm/analyze',{id:props.profileId,question:question.value,context:preview.value},{signal:job.signal,timeout:35000})
      if(controller===job)reply.value=data.text
    }else{
      preview.value=null
      const data=await snapshot((...args)=>api.get(...args),selected.value,symbol.value,bar.value,job.signal,paperAccountHeaders())
      if(controller===job)preview.value=data
    }
  }catch(e){if(controller===job) error.value=e.response?.data?.detail || e.message || '请求失败'}
  finally{if(controller===job)busy.value=false}
}
</script>
<template>
<section class="panel context">
  <h2>跨模块 AI 分析</h2>
  <p>选择要读取的数据。预览只访问本站；确认发送后，所选摘要和问题才会发给当前模型供应商。模型不能下单。</p>
  <fieldset :disabled="busy || disabled"><legend>数据来源</legend>
    <label v-for="([label],key) in sources" :key="key"><input v-model="selected" type="checkbox" :value="key"> {{label}}</label>
  </fieldset>
  <label>行情品种 <input v-model="symbol" maxlength="40"></label>
  <label>周期 <select v-model="bar"><option>15m</option><option>1H</option><option>4H</option></select></label>
  <button class="outline-action" :disabled="!selected.length || busy || disabled" @click="run(false)">读取并预览</button>
  <template v-if="preview"><details open><summary>待发送的快照（不可用来源已标记）</summary><pre>{{JSON.stringify(preview,null,2)}}</pre></details>
    <label>分析问题 <textarea v-model="question" maxlength="1000" rows="2"/></label>
    <button class="outline-action" :disabled="busy || disabled || !question.trim()" @click="run(true)">发送给当前模型</button>
  </template>
  <p v-if="busy" role="status">请求处理中…</p><p v-if="error" role="alert">{{error}}</p><p v-if="reply" class="reply">{{reply}}</p>
</section></template>
<style scoped>
.context{padding:16px;display:grid;gap:12px;min-width:0}.context fieldset{display:flex;flex-wrap:wrap;gap:12px}.context pre{max-height:16rem;overflow:auto}.context .reply{white-space:pre-wrap}
</style>
