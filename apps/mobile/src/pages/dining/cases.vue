<script setup lang="ts">
import { ref } from 'vue'
import { onLoad, onShow, onPullDownRefresh } from '@dcloudio/uni-app'
import { api } from '../../api'
import { yuan, when } from '../../format'
import { refundStates } from './refundStates'
type CaseRow={id:string;shop:string;amount:number;reason:string;state:string;updated:string}
const rows=ref<CaseRow[]>([])
const busy=ref(false), error=ref(''), page=ref(1), selected=ref(0)
let shop=''
async function load(next=1,index=selected.value) {
  if (busy.value) return
  busy.value=true
  error.value=''
  try {
    const path='/marketing/dining/refunds?filter='+['ALL','MINE','OPEN'][index]+'&page='+next+(shop?'&shop='+shop:'')
    const result=await api<CaseRow[]>(path)
    rows.value=result
    selected.value=index
    page.value=next
  } catch(e) {error.value=(e as Error).message}
  finally {busy.value=false}
}
function open(id:string) {uni.navigateTo({url:'/pages/dining/refund?id='+id})}
onLoad(q=>{ shop=q?.shop || '' })
onShow(()=>load(page.value))
onPullDownRefresh(async()=>{await load();uni.stopPullDownRefresh()})
</script>
<template>
  <view class="wrap accounts">
    <view class="filters">
      <button v-for="(t,k) in ['全部','待我处理','处理中']" :key="k" class="filter" :class="{active:selected===k}" :disabled="busy" @click="load(1,k)">{{ t }}</button>
    </view>
    <view v-if="error" class="error" @click="load()">{{ error }} · 点击重试</view>
    <view v-else-if="busy" class="empty">正在查询售后记录…</view>
    <template v-else>
      <view v-for="f in rows" :key="f.id" class="card" @click="open(f.id)">
        <view class="between"><text class="title">{{ f.shop }}</text><text class="numeric">{{ yuan(f.amount) }}</text></view>
        <view class="detail">尾号 {{ f.id.slice(-6) }} · {{ when(f.updated) }} 更新</view>
        <view class="record">{{ f.reason }}</view>
        <view class="between record"><text class="status" :class="{success:f.state==='REFUNDED'}">{{ refundStates[f.state] }}</text><text>查看 ›</text></view>
      </view>
      <view v-if="!rows.length" class="empty">{{ page>1?'没有更多记录':'暂无相关售后' }}</view>
      <view v-if="page>1 || rows.length===20" class="between">
        <button class="btn ghost" :disabled="page<=1" @click="load(page-1)">上一页</button>
        <text>第 {{ page }} 页</text>
        <button class="btn ghost" :disabled="rows.length<20" @click="load(page+1)">下一页</button>
      </view>
    </template>
  </view>
</template>
<style scoped>
@import './accounts.css';
</style>
