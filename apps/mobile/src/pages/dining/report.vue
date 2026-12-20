<script setup lang="ts">
import { computed, ref } from 'vue'
import { onLoad, onPullDownRefresh } from '@dcloudio/uni-app'
import { api } from '../../api'
import { yuan } from '../../format'

type Report={orders:number;completed:number;cancelled:number;pendingRefunds:number;total:number;discount:number
  refunds:number;rewards:number;days:{date:string;orders:number;total:number;refund:number}[]
  popular:{name:string;sold:number;gross:number}[]}
const report=ref<Report>(), range=ref(7), busy=ref(false), error=ref('')
let shop=''
const chart=computed(()=>{
  if (!report.value) return []
  const max=Math.max(1,...report.value.days.map(d=>d.total-d.refund))
  return report.value.days.map(d=>({...d, width:(d.total-d.refund)*100/max+'%'}))
})
async function load(days:number) {
  if (busy.value) return
  range.value=days
  busy.value=true
  error.value=''
  try { report.value=await api<Report>('/marketing/dining/report?shop='+shop+'&days='+days) }
  catch(e) { report.value=undefined;error.value=(e as Error).message }
  finally { busy.value=false }
}
onLoad(q=>{shop=String(q?.shop||'');load(7)})
onPullDownRefresh(async()=>{await load(range.value);uni.stopPullDownRefresh()})
</script>

<template>
  <view class="wrap accounts">
    <view class="filters">
      <button v-for="d in [1,7,30]" :key="d" class="filter" :class="{active:range===d}" :disabled="busy" @click="load(d)">{{ d===1?'今日':'近 '+d+' 天' }}</button>
    </view>
    <view v-if="busy" class="empty">正在汇总订单…</view>
    <view v-else-if="error" class="error" @click="load(range)">{{ error }} · 点击重试</view>
    <template v-else-if="report">
      <view class="card ledger">
        <view>完成订单净额</view>
        <view class="major">{{ yuan(report.total-report.refunds) }}</view>
        <view class="metrics">
          <view><view class="detail">券后订单额</view><view class="numeric">{{ yuan(report.total) }}</view></view>
          <view><view class="detail">已确认退款</view><view class="numeric">{{ yuan(report.refunds) }}</view></view>
          <view><view class="detail">优惠抵扣</view><view class="numeric">{{ yuan(report.discount) }}</view></view>
          <view><view class="detail">应付配送酬金</view><view class="numeric">{{ yuan(report.rewards) }}</view></view>
        </view>
      </view>
      <view class="detail">按北京时间下单日归属。净额已扣确认退款，未扣配送酬金及其他成本。模拟订单计入演示统计，不代表实际收款。线下收款需另行核对。</view>
      <view class="card metrics">
        <view><view class="detail">下单</view><text class="numeric">{{ report.orders }} 单</text></view>
        <view><view class="detail">已完成</view><text class="numeric">{{ report.completed }} 单</text></view>
        <view><view class="detail">已取消</view><text class="numeric">{{ report.cancelled }} 单</text></view>
        <view><view class="detail">售后处理中</view><text class="numeric">{{ report.pendingRefunds }} 单</text></view>
      </view>
      <view class="card">
        <view class="title">每日净额</view>
        <view class="detail">展示有完成订单的日期</view>
        <view v-for="d in chart" :key="d.date" class="row trend">
          <text>{{ d.date.slice(5) }}</text>
          <view class="track"><view class="bar" :style="{width:d.width}"></view></view>
          <text class="numeric">{{ yuan(d.total-d.refund) }}</text>
        </view>
        <view v-if="!chart.length" class="empty">暂无完成订单</view>
      </view>
      <view class="card">
        <view class="title">热销商品</view>
        <view class="detail">按售出件数排列，金额含选项加价，未扣优惠和退款</view>
        <view v-for="(p,k) in report.popular" :key="k" class="between record">
          <view>{{ k+1 }}　{{ p.name }}<view class="detail">售出 {{ p.sold }} 件</view></view>
          <text class="numeric">{{ yuan(p.gross) }}</text>
        </view>
        <view v-if="!report.popular.length" class="empty">暂无销量</view>
      </view>
    </template>
  </view>
</template>
<style scoped>
@import './accounts.css';
.trend { margin:22rpx 0; font-size:25rpx; }
.track { height:18rpx; background:#edf2fb; border-radius:6rpx; flex:1; }
.bar { height:100%; background:#2563eb; border-radius:6rpx; }
</style>
