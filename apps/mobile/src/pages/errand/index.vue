<script setup lang="ts">
import { computed, ref } from 'vue'
import { onLoad, onUnload, onHide, onShow } from '@dcloudio/uni-app'
import { api, newKey } from '../../api'
import { yuan, left, ERRAND_STATE, toast } from '../../format'
import type { Errand } from '../../types'

const errand = ref<Errand>()
const failed = ref('')
const handoff=ref('')
function chat() {
  uni.navigateTo({url:'/pages/dining/chat?ref='+id})
}
async function receipt() {
  try {
    const code=await api<string>('/errands/'+id+'/receipt-code')
    uni.showModal({title:'收货码 · '+code,content:'收到商品后再当面向配送员出示，请勿提前发送。',showCancel:false})
  } catch(e) { toast((e as Error).message) }
}
const busy = ref('')
const now = ref(Date.now())
type Position = { latitude:number; longitude:number; updatedAt:number }
const position = ref<Position>()
const sharing = ref(false)
const starting = ref(false)
const locationError = ref('')
const age = computed(()=>position.value ? Math.max(0,Math.floor((now.value-position.value.updatedAt)/1000)) : 999)
const markers = computed(()=>position.value && age.value<35 ? [{
  id:1, latitude:position.value.latitude, longitude:position.value.longitude,
  iconPath:'/static/delivery-pin.png', width:34, height:34, anchor:{x:0.5,y:0.5},
  callout:{content:'配送员',display:'ALWAYS',padding:6,borderRadius:6,color:'#ffffff',bgColor:'#235be5'},
}] : [])
let generation=0, lastUpload=0, polling=false
let pending:Promise<unknown>|undefined
let refreshTimer:ReturnType<typeof setInterval>|undefined
function upload(point:{latitude?:number;longitude?:number}) {
  if (point.latitude==null || point.longitude==null) return
  const e=errand.value
  if (!sharing.value || !e || pending || Date.now()-lastUpload<4000) return
  lastUpload=Date.now()
  pending=api('/errands/'+e.id+'/location',{body:{epoch:e.epoch,latitude:point.latitude,longitude:point.longitude}})
    .then(()=>{ locationError.value='' })
    .catch((err)=>{ locationError.value='位置上传失败，请检查网络'; if (err.status===409) stopSharing() })
    .finally(()=>{ pending=undefined })
}
function stopSharing() {
  generation++
  if (!sharing.value && !starting.value) return
  const e=errand.value
  starting.value=sharing.value=false
  // #ifdef MP-WEIXIN
  uni.offLocationChange(upload)
  uni.stopLocationUpdate({})
  // #endif
  if (e?.state==='PICKED_UP') {
    const session=generation
    Promise.resolve(pending).then(()=>{
      if (session===generation) return api('/errands/'+e.id+'/location',{body:{epoch:e.epoch}})
    }).catch(()=>{ /* latest point expires automatically */ })
  }
}
function startSharing() {
  // #ifdef MP-WEIXIN
  if (starting.value || sharing.value) return
  const session=++generation
  starting.value=true
  lastUpload=0
  locationError.value=''
  uni.startLocationUpdate({type:'gcj02',
    success:()=>{
      if (session!==generation) { if (!starting.value && !sharing.value) uni.stopLocationUpdate({}); return }
      starting.value=false
      sharing.value=true
      uni.onLocationChange(upload)
      uni.getLocation({type:'gcj02',success:p=>{if (session===generation) upload(p)}})
    },
    fail:()=>{starting.value=false;locationError.value='无法开启定位，请检查微信位置权限'}
  })
  // #endif
}
async function refreshDelivery() {
  if (polling || busy.value || !errand.value?.dining) return
  polling=true
  try {
    await load()
    const e=errand.value
    if (failed.value || e.state!=='PICKED_UP') {
      position.value=undefined
      stopSharing()
    } else if (e.role==='requester') {
      position.value=await api<Position>('/errands/'+id+'/location')
      locationError.value=''
    }
  } catch { locationError.value='定位刷新失败，请检查网络' }
  finally { polling=false }
}
function leave() {
  clearInterval(refreshTimer)
  stopSharing()
  position.value=undefined
}
onShow(()=>{
  clearInterval(refreshTimer)
  refreshDelivery()
  refreshTimer=setInterval(refreshDelivery,5000)
})
onHide(leave)
onUnload(leave)
let id = ''
// One key per pending action: a retried tap after a timeout replays instead of acting twice.
const keys: Record<string, string> = {}
let tick: ReturnType<typeof setInterval> | undefined

async function load() {
  try {
    errand.value = await api<Errand>('/errands/' + id)
    failed.value = ''
  } catch (e) {
    failed.value = (e as { status?: number }).status === 404 ? '这单已被接走或不可见' : (e as Error).message
  }
}
onLoad((q) => {
  id = String(q?.id ?? '')
  load().then(()=>{ if (errand.value?.role==='requester') refreshDelivery() })
  tick = setInterval(() => (now.value = Date.now()), 1000)
})
onUnload(() => clearInterval(tick))

const label: Record<string, string> = {
  grab: '抢单', pickup: '我已取件', deliver: '我已送达', release: '放弃这单', confirm: '确认完成', cancel: '取消跑腿',
}
const actions = computed(() => {
  const e = errand.value
  if (!e) return []
  if (e.role === 'viewer' && e.state === 'OPEN') return ['grab']
  if (e.role === 'runner' && e.state === 'ACCEPTED') return ['pickup', 'release']
  if (e.role === 'runner' && e.state === 'PICKED_UP') return ['deliver']
  if (!e.dining && e.role === 'requester' && ['OPEN', 'ACCEPTED'].includes(e.state)) return ['cancel']
  if (e.role === 'requester' && e.state === 'DELIVERED') return ['confirm']
  return []
})
const deadline = computed(() => {
  const e = errand.value
  if (!e) return ''
  void now.value
  if (e.state === 'ACCEPTED') return '取件剩余 ' + left(e.deadlineAt) + '，超时将重新派单'
  if (e.state === 'PICKED_UP') return '送达剩余 ' + left(e.deadlineAt)
  if (e.state === 'DELIVERED') return left(e.deadlineAt) + '后自动确认'
  if (e.state === 'OPEN') return '无人接单将在 ' + left(e.deadlineAt) + '后过期'
  return ''
})

async function run(action: string) {
  const e = errand.value!
  const needsCode=e.dining && (action==='pickup'||action==='deliver')
  if (needsCode && !/^\d{6}$/.test(handoff.value)) return toast('请输入六位交接码')
  if (action === 'cancel' || action === 'release') {
    const sure = await new Promise<boolean>((r) => uni.showModal({
      title: label[action] + '？', content: action === 'cancel' ? '取消后跑腿员将收到通知' : '这单会回到大厅，其他人可以接',
      success: (res) => r(res.confirm),
    }))
    if (!sure) return
  }
  busy.value = action
  keys[action] ??= newKey()
  try {
    errand.value = await api<Errand>(`/errands/${e.id}/${action}`, { body: { epoch: e.epoch,code:needsCode?handoff.value:undefined }, key: keys[action] })
    handoff.value=''
    if (action==='deliver') stopSharing()
    delete keys[action]
    toast('已' + label[action].replace('我已', ''))
  } catch (err) {
    const status = (err as { status?: number }).status
    if (status && status !== 429) delete keys[action]
    toast(status === 409 ? '状态已变化，已为你刷新' : (err as Error).message)
    load()
  } finally {
    busy.value = ''
  }
}
</script>

<template>
  <view class="wrap">
    <view v-if="errand" class="card">
      <view class="between">
        <text :class="['tag', ERRAND_STATE[errand.state]?.tone]" data-test="state">{{ ERRAND_STATE[errand.state]?.text }}</text>
        <text class="price">{{ yuan(errand.rewardCent) }}</text>
      </view>
      <text class="title block">{{ errand.title }}</text>
      <view class="route"><text class="pin from">取</text><text>{{ errand.pickup }}</text></view>
      <view class="route"><text class="pin to">送</text><text>{{ errand.dropoff }}</text></view>
      <view v-if="errand.note" class="note">{{ errand.note }}</view>
      <view v-else-if="errand.role === 'viewer'" class="note muted">接单后可以看到取件码和联系方式</view>
      <text v-if="deadline" class="muted block" data-test="deadline">{{ deadline }}</text>
    </view>
    <view v-if="errand?.dining && ['ACCEPTED','PICKED_UP','DELIVERED'].includes(errand.state)" class="card">
      <button class="btn ghost" @click="chat">配送群聊 · 顾客、门店与配送员</button>
      <button v-if="errand.role==='requester' && errand.state==='PICKED_UP'" class="btn share" @click="receipt">出示收货码</button>
      <view v-if="errand.role==='runner' && errand.state!=='DELIVERED'" class="share">
        <view class="note">{{ errand.state==='ACCEPTED'?'到店后向店员索取取餐码':'将商品交给顾客后，请顾客出示收货码' }}</view>
        <input v-model="handoff" class="input share" type="number" maxlength="6" :placeholder="errand.state==='ACCEPTED'?'输入六位取餐码':'输入六位收货码'" />
      </view>
    </view>
    <view v-if="errand" class="actions">
      <button v-for="a in actions" :key="a" :class="['btn', a === 'cancel' || a === 'release' ? 'danger' : '']"
        :data-test="'act-' + a" :disabled="!!busy" @click="run(a)">{{ busy === a ? '处理中…' : label[a] }}</button>
    </view>
    <view v-if="errand?.dining && errand.state==='PICKED_UP'" class="card">
      <template v-if="errand.role==='runner'">
        <!-- #ifdef MP-WEIXIN -->
        <view class="title">{{ sharing?'正在共享位置':'配送位置共享' }}</view>
        <view class="note">仅本单顾客可查看。请保持此页在前台，退出页面或送达后停止共享。</view>
        <button class="btn share" :disabled="starting" @click="sharing?stopSharing():startSharing()">{{ sharing?'停止共享':'开启位置共享' }}</button>
        <!-- #endif -->
        <!-- #ifndef MP-WEIXIN -->
        <text>请在微信小程序中开启配送位置共享。</text>
        <!-- #endif -->
      </template>
      <template v-else-if="errand.role==='requester'">
        <view class="title">配送员位置</view>
        <template v-if="position && age<35">
          <!-- #ifdef MP-WEIXIN -->
          <map class="tracker" :latitude="position.latitude" :longitude="position.longitude" :scale="17" :markers="markers" />
          <!-- #endif -->
          <!-- #ifndef MP-WEIXIN -->
          <view class="note">请在微信小程序内查看地图</view>
          <!-- #endif -->
          <text class="muted">位置更新于 {{ age }} 秒前</text>
        </template>
        <view v-else class="note">暂无最新位置，配送员未开启共享或信号暂时中断。</view>
      </template>
      <view v-if="locationError" class="error">{{ locationError }}</view>
    </view>
    <view v-if="errand?.dining" class="notice-bar">校园配送 · 取货时由商家支付酬金，顾客无需另付配送费。</view>
    <view v-else-if="errand && errand.role !== 'viewer'" class="notice-bar">平台只记录跑腿过程，酬金请当面结算。</view>
    <view v-if="failed" class="empty">{{ failed }}</view>
  </view>
</template>

<style scoped>
.block { display: block; margin-top: 14rpx; }
.route { display: flex; align-items: center; gap: 12rpx; margin-top: 14rpx; }
.pin { width: 36rpx; height: 36rpx; line-height: 36rpx; text-align: center; border-radius: 8rpx; font-size: 20rpx; color: #fff; }
.from { background: #2563eb; }
.to { background: #16a34a; }
.note { margin-top: 20rpx; background: #f9fafb; border-radius: 12rpx; padding: 18rpx; color: #374151; }
.actions { display: flex; flex-direction: column; gap: 16rpx; margin-bottom: 20rpx; }
.actions .btn { margin: 0; }
.tracker { width:100%; height:480rpx; margin:20rpx 0; }
.share { margin-top:20rpx; }
</style>
