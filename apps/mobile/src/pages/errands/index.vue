<script setup lang="ts">
import { ref } from 'vue'
import { onShow, onHide, onPullDownRefresh } from '@dcloudio/uni-app'
import { api, newKey, session } from '../../api'
import { yuan, ago, toast } from '../../format'
import type { Errand, Runner } from '../../types'

const hall = ref<Errand[]>([])
const runner = ref<Runner | null>(null)
const unread = ref(0)
const loading = ref(false)
const grabbing = ref('')
let timer: ReturnType<typeof setInterval> | undefined

async function load() {
  if (!session.profile) return
  loading.value = true
  try {
    const [list, me, notices] = await Promise.all([
      api<Errand[]>('/errands'),
      api<Runner | null>('/me/runner'),
      api<{ byKind: Record<string, number> }>('/me/notifications/unread'),
    ])
    hall.value = list
    runner.value = me
    unread.value = notices.byKind.ERRAND ?? 0
  } catch (e) {
    toast((e as Error).message)
  } finally {
    loading.value = false
  }
}

onShow(async () => {
  if (!session.ready) await new Promise((r) => setTimeout(r, 300))
  load()
  // The hall changes as others grab: refresh every 10 s while visible.
  timer = setInterval(load, 10000)
})
onHide(() => clearInterval(timer))
onPullDownRefresh(async () => {
  await load()
  uni.stopPullDownRefresh()
})

async function grab(e: Errand) {
  if (runner.value?.state !== 'APPROVED') {
    toast('请先在“我的”申请成为跑腿员')
    return
  }
  grabbing.value = e.id
  try {
    await api<Errand>(`/errands/${e.id}/grab`, { body: { epoch: e.epoch }, key: newKey() })
    toast('抢单成功，请尽快取件')
    uni.navigateTo({ url: '/pages/errand/index?id=' + e.id })
  } catch (err) {
    toast((err as { status?: number }).status === 409 ? '手慢了，这单已被别人接走' : (err as Error).message)
    load()
  } finally {
    grabbing.value = ''
  }
}
const open = (e: Errand) => uni.navigateTo({ url: '/pages/errand/index?id=' + e.id })
const post = () => uni.navigateTo({ url: session.profile ? '/pages/post/index' : '/pages/login/index' })
const notices = () => uni.navigateTo({ url: '/pages/notices/index?kind=ERRAND' })
</script>

<template>
  <view class="wrap">
    <view v-if="!session.profile" class="card">
      <image class="guest-icon" src="/static/errands-active.png" />
      <text class="title">同校跑腿</text>
      <text class="muted block">帮取快递、带饭、代买文具，酬金当面结算。</text>
      <button class="btn block" @click="post">登录后使用</button>
    </view>
    <template v-else>
      <view class="between head">
        <view>
          <text class="title">跑腿大厅</text>
          <view class="muted">{{ session.profile.campusName }} · {{ hall.length }} 单待接</view>
        </view>
        <view class="row">
          <text class="bell" data-test="notices" @click="notices">通知<text v-if="unread" class="dot">{{ unread }}</text></text>
          <button class="btn mini" data-test="post-errand" @click="post">发布</button>
        </view>
      </view>
      <view v-if="runner?.state !== 'APPROVED'" class="notice-bar">
        {{ runner ? '跑腿员申请' + (runner.state === 'PENDING' ? '审核中' : '未通过') + '，通过后才能接单' : '想接单赚点零花？在“我的”页申请成为跑腿员' }}
      </view>
      <view v-for="e in hall" :key="e.id" class="card" data-test="errand" @click="open(e)">
        <view class="between">
          <text class="title">{{ e.title }}</text>
          <text class="price">{{ yuan(e.rewardCent) }}</text>
        </view>
        <view class="route">
          <text class="pin from">取</text><text>{{ e.pickup }}</text>
        </view>
        <view class="route">
          <text class="pin to">送</text><text>{{ e.dropoff }}</text>
        </view>
        <view class="between foot">
          <text class="muted">{{ ago(e.createdAt) }}发布{{ e.reassigned ? ' · 已重派 ' + e.reassigned + ' 次' : '' }}</text>
          <button v-if="e.role === 'viewer'" class="btn mini" data-test="grab" :disabled="grabbing === e.id" @click.stop="grab(e)">
            {{ grabbing === e.id ? '抢单中' : '抢单' }}
          </button>
          <text v-else class="tag gray">我发布的</text>
        </view>
      </view>
      <view v-if="!loading && !hall.length" class="empty">暂时没有待接的跑腿，发布一单试试</view>
    </template>
  </view>
</template>

<style scoped>
.head { margin: 6rpx 0 28rpx; }
.head .title { font-size: 40rpx; }
.guest-icon { width: 72rpx; height: 72rpx; display: block; margin-bottom: 20rpx; }
.block { display: block; margin-top: 16rpx; }
.mini { height: 60rpx; line-height: 60rpx; font-size: 24rpx; padding: 0 28rpx; margin: 0; }
.bell { color: #2563eb; font-size: 26rpx; position: relative; padding-right: 8rpx; }
.dot { background: #ef4444; color: #fff; border-radius: 999rpx; font-size: 20rpx; padding: 0 10rpx; margin-left: 6rpx; }
.route { display: flex; align-items: center; gap: 12rpx; margin-top: 14rpx; color: #374151; }
.pin { width: 36rpx; height: 36rpx; line-height: 36rpx; text-align: center; border-radius: 8rpx; font-size: 20rpx; color: #fff; }
.from { background: #2563eb; }
.to { background: #16a34a; }
.foot { margin-top: 22rpx; padding-top: 18rpx; border-top: 2rpx solid #edf1f7; }
</style>
