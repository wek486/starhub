<script setup lang="ts">
import { computed, ref } from 'vue'
import { onLoad, onUnload } from '@dcloudio/uni-app'
import { api, newKey } from '../../api'
import { yuan, left, ERRAND_STATE, toast } from '../../format'
import type { Errand } from '../../types'

const errand = ref<Errand>()
const failed = ref('')
const busy = ref('')
const now = ref(Date.now())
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
  load()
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
  if (e.role === 'requester' && ['OPEN', 'ACCEPTED'].includes(e.state)) return ['cancel']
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
    errand.value = await api<Errand>(`/errands/${e.id}/${action}`, { body: { epoch: e.epoch }, key: keys[action] })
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
    <view v-if="errand" class="actions">
      <button v-for="a in actions" :key="a" :class="['btn', a === 'cancel' || a === 'release' ? 'danger' : '']"
        :data-test="'act-' + a" :disabled="!!busy" @click="run(a)">{{ busy === a ? '处理中…' : label[a] }}</button>
    </view>
    <view v-if="errand && errand.role !== 'viewer'" class="notice-bar">平台只记录跑腿过程，酬金请当面结算。</view>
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
</style>
