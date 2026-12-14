<script setup lang="ts">
import { ref } from 'vue'
import { onShow } from '@dcloudio/uni-app'
import { api, logout, session } from '../../api'
import { yuan, ERRAND_STATE, RUNNER_STATE, toast } from '../../format'
import type { Errand, Runner } from '../../types'

const side = ref<'requester' | 'runner'>('requester')
const mine = ref<Errand[]>([])
const runner = ref<Runner | null>(null)
const intro = ref('')
const applying = ref(false)
// V0.14: signed-in devices (remove one to sign it out everywhere) and the notification badge.
type Device = { sid: string; name: string; loginTime: number; current: boolean }
const devices = ref<Device[]>([])
const unread = ref(0)

async function load() {
  if (!session.profile) return
  try {
    let counts: { total: number }
    ;[mine.value, runner.value, devices.value, counts] = await Promise.all([
      api<Errand[]>('/me/errands?side=' + side.value),
      api<Runner | null>('/me/runner'),
      api<Device[]>('/me/sessions'),
      api<{ total: number }>('/me/notifications/unread'),
    ])
    unread.value = counts.total
  } catch (e) {
    toast((e as Error).message)
  }
}
onShow(async () => {
  if (!session.ready) await new Promise((r) => setTimeout(r, 300))
  load()
})
function switchSide(s: 'requester' | 'runner') {
  side.value = s
  load()
}
async function apply() {
  if (intro.value.trim().length < 4) return toast('自我介绍至少 4 个字')
  applying.value = true
  try {
    runner.value = await api<Runner>('/me/runner', { body: { intro: intro.value } })
    toast('已提交，等待平台审核')
  } catch (e) {
    toast((e as Error).message)
  } finally {
    applying.value = false
  }
}
async function remove(d: Device) {
  const ok = await new Promise<boolean>((resolve) =>
    uni.showModal({ title: '移除设备', content: '“' + d.name + '”将立即退出登录。', success: (r) => resolve(r.confirm) }),
  )
  if (!ok) return
  try {
    await api('/me/sessions/' + d.sid, { method: 'DELETE' })
    devices.value = devices.value.filter((x) => x.sid !== d.sid)
    toast('已移除')
  } catch (e) {
    toast((e as Error).message)
  }
}
const when = (ms: number) => new Date(ms).toLocaleString('zh-CN', { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' })
async function signOut() {
  await logout()
  mine.value = []
  uni.switchTab({ url: '/pages/market/index' })
}
const go = (url: string) => uni.navigateTo({ url })
</script>

<template>
  <view class="wrap">
    <view v-if="!session.profile" class="card">
      <text class="title">还没有登录</text>
      <button class="btn block" @click="go('/pages/login/index')">登录</button>
    </view>
    <template v-else>
      <view class="card profile">
        <view>
          <text class="title" data-test="me-name">{{ session.profile.username }}</text>
          <text class="muted block">{{ session.profile.campusName }}</text>
        </view>
        <text class="link" @click="go('/pages/coupons/index')">我的券 ›</text>
      </view>

      <view class="card shortcuts">
        <view class="shortcut" data-test="me-notices" @click="go('/pages/notices/index')">
          <text>通知</text><text v-if="unread" class="dot" data-test="me-unread">{{ unread > 99 ? '99+' : unread }}</text>
        </view>
        <view class="shortcut" data-test="me-qr" @click="go('/pages/qr/index')"><text>扫码登录电脑</text></view>
      </view>

      <view class="card">
        <text class="title">登录设备</text>
        <view v-for="d in devices" :key="d.sid" class="device between" data-test="device">
          <view>
            <text class="block-tight">{{ d.name }}</text>
            <text class="muted small-text">{{ when(d.loginTime) }}</text>
          </view>
          <text v-if="d.current" class="muted small-text">当前设备</text>
          <text v-else class="link" data-test="device-remove" @click="remove(d)">移除</text>
        </view>
      </view>

      <view class="card">
        <view class="between">
          <text class="title">跑腿员资格</text>
          <text v-if="runner" :class="['tag', runner.state === 'APPROVED' ? 'green' : runner.state === 'PENDING' ? 'amber' : 'red']" data-test="runner-state">{{ RUNNER_STATE[runner.state] }}</text>
        </view>
        <text v-if="runner?.reviewReason" class="muted block">审核意见：{{ runner.reviewReason }}</text>
        <template v-if="!runner || runner.state === 'REJECTED'">
          <textarea v-model="intro" class="textarea block" maxlength="200" placeholder="介绍一下自己：年级、常在哪个区域、什么时间方便" data-test="intro" />
          <button class="btn block" :disabled="applying" data-test="apply" @click="apply">申请成为跑腿员</button>
        </template>
        <text v-else-if="runner.state === 'APPROVED'" class="muted block">可以在跑腿大厅抢单，同时最多进行 2 单。</text>
        <text v-else-if="runner.state === 'PENDING'" class="muted block">平台审核通过后即可接单。</text>
      </view>

      <view class="tabs">
        <text :class="['tab', side === 'requester' && 'on']" @click="switchSide('requester')">我发布的</text>
        <text :class="['tab', side === 'runner' && 'on']" data-test="tab-runner" @click="switchSide('runner')">我接的</text>
      </view>
      <view v-for="e in mine" :key="e.id" class="card" data-test="my-errand" @click="go('/pages/errand/index?id=' + e.id)">
        <view class="between">
          <text class="title small">{{ e.title }}</text>
          <text :class="['tag', ERRAND_STATE[e.state]?.tone]">{{ ERRAND_STATE[e.state]?.text }}</text>
        </view>
        <text class="muted block">{{ e.pickup }} → {{ e.dropoff }} · {{ yuan(e.rewardCent) }}</text>
      </view>
      <view v-if="!mine.length" class="empty">{{ side === 'requester' ? '还没有发布过跑腿' : '还没有接过跑腿' }}</view>
      <button class="btn ghost block" @click="signOut">退出登录</button>
    </template>
  </view>
</template>

<style scoped>
.block { display: block; margin-top: 16rpx; }
.profile { display: flex; justify-content: space-between; align-items: center; }
.link { color: #2563eb; font-size: 26rpx; }
.small { font-size: 28rpx; }
.tabs { display: flex; gap: 32rpx; margin: 12rpx 4rpx 20rpx; }
.tab { color: #6b7280; padding-bottom: 8rpx; }
.tab.on { color: #111827; font-weight: 600; border-bottom: 4rpx solid #2563eb; }
.textarea { width: auto; }
.shortcuts { display: flex; gap: 20rpx; }
.shortcut { flex: 1; display: flex; align-items: center; justify-content: center; gap: 10rpx; padding: 20rpx 0; border-radius: 16rpx; background: #f3f6fc; font-size: 28rpx; }
.dot { min-width: 32rpx; padding: 0 8rpx; border-radius: 16rpx; background: #2563eb; color: #fff; font-size: 22rpx; text-align: center; }
.device { padding: 18rpx 0; border-bottom: 1px solid #eef1f6; }
.device:last-child { border-bottom: none; }
.block-tight { display: block; }
.small-text { font-size: 24rpx; }
</style>
