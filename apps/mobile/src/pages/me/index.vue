<script setup lang="ts">
import { ref } from 'vue'
import { onShow } from '@dcloudio/uni-app'
import { api, logout, session, restore, patchProfile } from '../../api'
import Avatar from '../../components/Avatar.vue'
import { displayName, when, type Account } from '../../account'
import { yuan, ERRAND_STATE, RUNNER_STATE, toast } from '../../format'
import type { Errand, Runner } from '../../types'

const side = ref<'requester' | 'runner'>('requester')
const mine = ref<Errand[]>([])
const runner = ref<Runner | null>(null)
const intro = ref('')
const applying = ref(false)
const diningEnabled = import.meta.env.VITE_DINING === '1'
const unread = ref(0)
// V0.24: a nudge when the account could not be recovered without WeChat (no password, no email).
const weak = ref(false)

async function load() {
  if (!session.profile) return
  try {
    let counts: { total: number }
    let account: Account
    ;[mine.value, runner.value, account, counts] = await Promise.all([
      api<Errand[]>('/me/errands?side=' + side.value),
      api<Runner | null>('/me/runner'),
      api<Account>('/me/account'),
      api<{ total: number }>('/me/notifications/unread'),
    ])
    unread.value = counts.total
    weak.value = !account.passwordSet || !account.email
    patchProfile({ username: account.username, nickname: account.nickname, avatar: account.avatar, deleteAfter: account.deleteAfter })
  } catch (e) {
    toast((e as Error).message)
  }
}
onShow(async () => {
  await restore()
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
async function signOut() {
  await logout()
  unread.value = 0
  weak.value = false
  runner.value = null
  mine.value = []
  uni.switchTab({ url: '/pages/market/index' })
}
const go = (url: string) => uni.navigateTo({ url })
</script>

<template>
  <view class="wrap">
    <view v-if="!session.profile" class="card">
      <image class="guest" src="/static/campus.png" mode="aspectFill" />
      <text class="title">登录后查看个人中心</text>
      <button class="btn block" @click="go('/pages/login/index')">登录</button>
      <!-- #ifdef MP-WEIXIN -->
      <button class="btn ghost block" @click="go('/pages/login/index?next=qr')">登录后扫码进入电脑端</button>
      <!-- #endif -->
    </view>
    <template v-else>
      <view class="card profile">
        <view @click="go('/pages/user/index?id=' + session.profile.id)">
          <Avatar :media="session.profile.avatar" :name="displayName(session.profile)" />
        </view>
        <view class="identity" @click="go('/pages/account/profile')">
          <text class="title" data-test="me-name">{{ displayName(session.profile) }}</text>
          <text class="muted block-tight">{{ session.profile.nickname ? session.profile.username + ' · ' : '' }}{{ session.profile.campusName }}</text>
          <text class="link small-text">编辑资料 ›</text>
        </view>
        <text class="link" @click="go('/pages/coupons/index')">我的券 ›</text>
      </view>
      <view v-if="session.profile.deleteAfter" class="notice-bar" data-test="me-deleting" @click="go('/pages/account/security')">
        账号将于 {{ when(session.profile.deleteAfter) }} 注销，点此撤销 ›
      </view>

      <view class="card menu">
        <view class="entry between" data-test="me-security" @click="go('/pages/account/security')">
          <text>账号与安全</text>
          <text :class="weak ? 'hint' : 'muted'">{{ weak ? '建议设置密码并绑定邮箱 ›' : '密码、微信、邮箱、登录设备 ›' }}</text>
        </view>
        <view class="entry between" data-test="me-privacy" @click="go('/pages/account/privacy')">
          <text>隐私与黑名单</text><text class="muted">›</text>
        </view>
        <view class="entry between" @click="go('/pages/user/index?id=' + session.profile.id)">
          <text>我的主页</text><text class="muted">›</text>
        </view>
      </view>

      <view v-if="diningEnabled" class="card shortcuts">
        <view class="shortcut" @click="go('/pages/dining/index?mode=orders')">点单记录 ›</view>
        <view class="shortcut" @click="go('/pages/dining/index?mode=desk')">学生开店与门店工作台 ›</view>
      </view>
      <view class="card shortcuts">
        <view class="shortcut" data-test="me-notices" @click="go('/pages/notices/index')">
          <text>通知</text><text v-if="unread" class="dot" data-test="me-unread">{{ unread > 99 ? '99+' : unread }}</text>
        </view>
        <view class="shortcut" data-test="me-qr" @click="go('/pages/qr/index')"><image class="qr" src="/static/qr-active.png" /><text>扫码登录电脑</text></view>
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
        <text v-if="diningEnabled && runner?.state==='APPROVED'" class="link block" @click="go('/pages/dining/reviews?item=-1&name=我的配送评分')">我的配送评分 ›</text>
        <text v-if="diningEnabled && runner" class="link block" @click="go('/pages/dining/income')">校园配送收入中心 ›</text>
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
.guest { display: block; width: 100%; height: 240rpx; border-radius: 18rpx; margin-bottom: 28rpx; }
.profile { display: flex; gap: 24rpx; align-items: center; padding: 40rpx 28rpx; background: linear-gradient(115deg,#e0efff,#fff); }
.identity { flex: 1; min-width: 0; overflow-wrap: anywhere; }
.qr { width: 32rpx; height: 32rpx; }
.link { color: #2563eb; font-size: 26rpx; }
.small { font-size: 28rpx; }
.tabs { display: flex; gap: 32rpx; margin: 12rpx 4rpx 20rpx; }
.tab { color: #6b7280; padding-bottom: 8rpx; }
.tab.on { color: #111827; font-weight: 600; border-bottom: 4rpx solid #2563eb; }
.textarea { width: auto; }
.shortcuts { display: flex; gap: 20rpx; }
.shortcut { flex: 1; display: flex; align-items: center; justify-content: center; gap: 10rpx; padding: 20rpx 0; border-radius: 16rpx; background: #f3f6fc; font-size: 28rpx; }
.dot { min-width: 32rpx; padding: 0 8rpx; border-radius: 16rpx; background: #2563eb; color: #fff; font-size: 22rpx; text-align: center; }
.menu { padding-top: 6rpx; padding-bottom: 6rpx; }
.entry { padding: 26rpx 0; border-bottom: 1px solid #eef1f6; font-size: 28rpx; }
.entry:last-child { border-bottom: none; }
.hint { color: #b45309; font-size: 24rpx; }
.block-tight { display: block; }
.small-text { font-size: 24rpx; }
</style>
