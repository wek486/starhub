<script setup lang="ts">
import { ref } from 'vue'
import { onShow, onPullDownRefresh } from '@dcloudio/uni-app'
import { api } from '../../api'
import { yuan, when, toast } from '../../format'
type Job={id:string;shop:string;errand:string;amount:number;earned:string|null;paid:string|null;received:string|null}
type Income={matches:number;count:number;total:number;outstanding:number;received:number;today:number;month:number;jobs:Job[]}
const income=ref<Income>(), filter=ref(0), busy=ref(false), error=ref('')
const page=ref(1)
const base='/marketing/dining'
async function load(next=1,index=filter.value) {
  busy.value=true
  error.value=''
  try {
    income.value=await api<Income>(base+'/income?filter='+['ALL','OPEN','RECEIVED'][index]+'&page='+next)
    page.value=next
    filter.value=index
  }
  catch(e) { error.value=(e as Error).message }
  finally { busy.value=false }
}
function confirm(job:Job) {
  uni.showModal({title:'确认已收到 '+yuan(job.amount),content:'仅在实际收到「'+job.shop+'」支付的酬金后确认。此操作不会发起转账。',
    success:async r=>{
      if (!r.confirm || busy.value) return
      busy.value=true
      try {
        await api(base+'/earnings/'+job.id+'/received',{body:{}})
        toast('已确认收款')
      } catch(e) { toast((e as Error).message) }
      finally { await load() }
    }})
}
onShow(()=>load())
onPullDownRefresh(async()=>{await load();uni.stopPullDownRefresh()})
</script>

<template>
  <view class="wrap accounts">
    <view v-if="error" class="error" @click="load()">{{ error }} · 点击重试</view>
    <template v-else-if="income">
      <view class="card ledger">
        <view>今日确认收到</view>
        <view class="major">{{ yuan(income.today) }}</view>
        <view class="metrics">
          <view><view class="detail">本月确认收到</view><view class="numeric">{{ yuan(income.month) }}</view></view>
          <view><view class="detail">累计确认收到</view><view class="numeric">{{ yuan(income.received) }}</view></view>
        </view>
      </view>
      <view class="card">
        <view class="between"><text>待确认酬金</text><text class="price">{{ yuan(income.outstanding) }}</text></view>
        <view class="detail">完成 {{ income.count }} 笔校园点单配送，累计应收 {{ yuan(income.total) }}。按北京时间确认日统计，普通跑腿不计入。</view>
      </view>
      <view class="filters"><button v-for="(t,k) in ['全部','待确认','已收到']" :key="k" class="filter" :disabled="busy" :class="{active:filter===k}" @click="load(1,k)">{{ t }}</button></view>
      <view v-for="j in income.jobs" :key="j.id" class="card">
        <view class="between"><text class="title">{{ j.shop }}</text><text class="numeric">{{ yuan(j.amount) }}</text></view>
        <view class="detail">配送单 {{ j.errand }} · {{ j.earned?when(j.earned):'历史订单' }}</view>
        <view v-if="j.received" class="status success">{{ when(j.received) }} 已确认收到</view>
        <template v-else>
          <view class="status">{{ j.paid?'商家已登记付款，请核对':'等待线下结算或收款确认' }}</view>
          <button class="btn ghost" :disabled="busy" @click="confirm(j)">确认已收到酬金</button>
        </template>
      </view>
      <view v-if="!income.jobs.length" class="empty">暂无相关配送明细</view>
      <view v-if="page>1 || income.matches>20" class="between">
        <button class="btn ghost" :disabled="busy || page<=1" @click="load(page-1)">上一页</button>
        <text>第 {{ page }} 页</text>
        <button class="btn ghost" :disabled="busy || page*20>=income.matches" @click="load(page+1)">下一页</button>
      </view>
    </template>
    <view v-else class="empty">正在查询收入…</view>
  </view>
</template>
<style scoped>
@import './accounts.css';
</style>
