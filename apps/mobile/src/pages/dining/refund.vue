<script setup lang="ts">
import { ref, computed } from 'vue'
import { onLoad, onPullDownRefresh } from '@dcloudio/uni-app'
import { api } from '../../api'
import { toast, when, yuan } from '../../format'

type Refund={mockWechat?:boolean;id:string;shop:string;total:number;buyer:boolean;manager:boolean;amount:number;reason:string;state:string|null
  history:{state:string;note:string;at:string}[]}
import { refundStates as states } from './refundStates'
const labels:Record<string,string>={apply:'提交退款申请',approve:'同意退款',reject:'驳回并说明原因',pay:'登记已线下退款',receive:'确认已到账',
  dispute:'申请复核',withdraw:'撤回申请',recheck:'提交原退款核对结果'}
const ticket=ref<Refund>(), busy=ref(false), error=ref(''), note=ref(''), amount=ref('')
let url=''
const actions=computed(()=>{
  const f=ticket.value
  if (!f) return []
  if (f.buyer) {
    if (!f.state) return ['apply']
    if (f.state==='PAID') return ['receive','dispute']
    if (f.state==='CHECK_PAYMENT') return ['receive']
    if (f.state==='REJECTED') return ['dispute']
    if (['REQUESTED','DISPUTED'].includes(f.state)) return ['withdraw']
  } else if (f.manager) {
    if (f.state==='REQUESTED') return ['approve','reject']
    if (f.state==='DISPUTED') return ['approve','reject']
    if (f.state==='CHECK_PAYMENT') return ['recheck']
    if (f.state==='APPROVED') return ['pay']
  }
  return []
})
async function load() {
  busy.value=true
  error.value=''
  try {
    ticket.value=await api<Refund>(url)
    if (!amount.value) amount.value=(ticket.value.total/100).toFixed(2)
  } catch(e) { error.value=(e as Error).message }
  finally { busy.value=false }
}
onLoad(q=>{url='/marketing/dining/refunds/'+encodeURIComponent(q?.id||'');load()})
onPullDownRefresh(async()=>{await load();uni.stopPullDownRefresh()})
function act(action:string) {
  const f=ticket.value
  if (!f || busy.value) return
  const cents=action==='apply'?Math.round(Number(amount.value)*100):f.amount
  if (action==='apply' && (!/^\d+(\.\d{1,2})?$/.test(amount.value) || cents<=0 || cents>f.total))
    return toast('金额需大于零且不超过券后应付')
  if (['apply','reject','dispute','recheck'].includes(action) && !note.value.trim()) return toast('请填写原因或说明')
  const reminder:Record<string,string>={
    pay:'请核实已通过线下方式退还款项，此操作不会转账。',
    receive:'请核对实际到账记录，确认后售后结束。',
    withdraw:'撤回后该订单不能再次申请。',
    approve:f.mockWechat?'同意后系统将自动模拟退款，无需线下转账。':'请与顾客核对线下退款记录，避免重复退款。',
    recheck:'请核实原付款记录，切勿重复转账或填写完整银行账号。',
    apply:'每笔订单可申请一次，请核对实际支付金额。'
  }
  uni.showModal({title:labels[action],content:'退款金额 '+yuan(cents)+'。'+(reminder[action]||'请核对说明后提交。'),
    success:async r=>{
      if (!r.confirm || busy.value) return
      busy.value=true
      try {
        await api(url,{body:{action,amount:cents,note:note.value.trim()}})
        note.value=''
        toast('售后已更新')
      } catch(e) { toast((e as Error).message) }
      finally { await load() }
    }})
}
</script>

<template>
  <view class="wrap accounts">
    <view v-if="error" class="error" @click="load">{{ error }} · 点击重试</view>
    <template v-else-if="ticket">
      <view class="card">
        <view class="between"><text class="title">{{ ticket.shop }}</text><text class="numeric">{{ yuan(ticket.total) }}</text></view>
        <view class="detail">订单尾号 {{ ticket.id.slice(-6) }} · 券后应付</view>
        <template v-if="ticket.state">
          <view class="record">
            <view class="detail">申请退款金额</view>
            <view class="major">{{ yuan(ticket.amount) }}</view>
            <view class="status" :class="{success:ticket.state==='REFUNDED'}">{{ states[ticket.state] }}</view>
          </view>
        </template>
        <template v-else-if="ticket.buyer">
          <view class="detail">退款金额（元），可申请部分或全额退款</view>
          <input v-model="amount" class="input" type="digit" placeholder="输入金额" />
        </template>
      </view>
      <view v-if="ticket.mockWechat" class="notice-bar">模拟微信支付订单。店长同意后系统自动模拟退款，不涉及真实款项。下拉刷新查看进度。</view>
      <view v-else class="notice-bar">退款由门店在线下办理。请当面核对收款记录，平台只记录处理进度，不会自动转账。</view>
      <view v-if="ticket.history.length" class="card">
        <view class="title">处理记录</view>
        <view v-for="(e,k) in ticket.history" :key="k" class="record">
          <view class="numeric">{{ states[e.state] }}</view>
          <view class="detail">{{ when(e.at) }}</view>
          <view v-if="e.note">{{ e.note }}</view>
        </view>
      </view>
      <view v-if="actions.length" class="card">
        <textarea v-model="note" class="textarea" maxlength="200" :placeholder="!ticket.state?'退款原因（必填）':'处理说明，驳回或复核时必填'" />
        <button v-for="(action,k) in actions" :key="action" class="btn" :class="{ghost:k>0 || action==='withdraw'}" :disabled="busy" @click="act(action)">{{ labels[action] }}</button>
      </view>
      <view v-else-if="!ticket.manager && !ticket.buyer" class="detail">仅店长可以处理退款。</view>
    </template>
    <view v-else class="empty">正在加载售后记录…</view>
  </view>
</template>
<style scoped>
@import './accounts.css';
</style>
