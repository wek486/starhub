<script setup lang="ts">
import { ref } from 'vue'
import { onShow } from '@dcloudio/uni-app'
import { api, restore, session } from '../../api'
import { toast } from '../../format'
import Avatar from '../../components/Avatar.vue'
import { VISIBILITY, when, type Account, type Blocked, type Privacy } from '../../account'

// V0.24 privacy settings (saved on each change) and the block list.
const privacy = ref<Privacy>()
const blocks = ref<Blocked[]>([])
const saving = ref(false)
const options = Object.entries(VISIBILITY) as [Privacy['profileVisibility'], string][]

onShow(async () => {
  await restore()
  if (!session.profile) return uni.redirectTo({ url: '/pages/login/index' })
  try {
    const [a, b] = await Promise.all([api<Account>('/me/account'), api<Blocked[]>('/me/blocks')])
    privacy.value = a.privacy
    blocks.value = b
  } catch (e) {
    toast((e as Error).message)
  }
})

async function save(change: Partial<Privacy>) {
  if (!privacy.value || saving.value) return
  const before = privacy.value
  privacy.value = { ...before, ...change }
  saving.value = true
  try {
    privacy.value = (await api<Account>('/me/privacy', { method: 'PUT', body: privacy.value })).privacy
  } catch (e) {
    privacy.value = before
    toast((e as Error).message)
  } finally {
    saving.value = false
  }
}

async function unblock(b: Blocked) {
  try {
    blocks.value = await api<Blocked[]>('/me/blocks/' + b.userId, { method: 'DELETE' })
    toast('已移出黑名单')
  } catch (e) {
    toast((e as Error).message)
  }
}
const go = (url: string) => uni.navigateTo({ url })
const on = (e: unknown) => !!(e as { detail: { value: boolean } }).detail.value
</script>

<template>
  <view class="wrap">
    <view v-if="privacy" class="card">
      <text class="title">谁可以看我的主页</text>
      <view class="options">
        <view v-for="[value, label] in options" :key="value" :class="['option', privacy.profileVisibility === value && 'on']"
          :data-test="'visibility-' + value" @click="save({ profileVisibility: value })">
          <text>{{ label }}</text>
        </view>
      </view>
      <text class="muted block">看不到主页的同学只能看到你的昵称和头像。</text>
      <view class="switch between">
        <view><text class="block-tight">在主页展示在售商品</text><text class="muted">仅同校区同学可见</text></view>
        <switch :checked="privacy.showListings" color="#235be5" @change="save({ showListings: on($event) })" />
      </view>
      <view class="switch between">
        <view><text class="block-tight">在主页展示性别</text></view>
        <switch :checked="privacy.showGender" color="#235be5" @change="save({ showGender: on($event) })" />
      </view>
      <view class="switch between">
        <view><text class="block-tight">异常登录邮件提醒</text><text class="muted">需要先在“账号与安全”绑定邮箱</text></view>
        <switch :checked="privacy.loginAlertEmail" color="#235be5" @change="save({ loginAlertEmail: on($event) })" />
      </view>
    </view>

    <view class="card">
      <text class="title">黑名单</text>
      <text class="muted block">拉黑后双方不能再发起会话或发消息，对方也看不到你的主页。在对方主页可以拉黑。</text>
      <view v-for="b in blocks" :key="b.userId" class="person between" data-test="blocked">
        <view class="row grow" @click="go('/pages/user/index?id=' + b.userId)">
          <Avatar :media="b.avatar" :name="b.name" :size="72" />
          <view><text class="block-tight">{{ b.name }}</text><text class="muted">{{ when(b.blockedAt) }} 拉黑</text></view>
        </view>
        <text class="link" data-test="unblock" @click="unblock(b)">移出</text>
      </view>
      <view v-if="!blocks.length" class="empty small">黑名单是空的</view>
    </view>
  </view>
</template>

<style scoped>
.block { display: block; margin-top: 16rpx; }
.block-tight { display: block; }
.options { display: flex; gap: 16rpx; margin-top: 20rpx; }
.option { flex: 1; text-align: center; padding: 20rpx 0; border-radius: 16rpx; background: #f3f6fc; font-size: 26rpx; color: #374151; }
.option.on { background: #235be5; color: #fff; font-weight: 600; }
.switch { padding: 24rpx 0; border-top: 1px solid #eef1f6; margin-top: 16rpx; }
.person { padding: 18rpx 0; border-bottom: 1px solid #eef1f6; }
.person:last-child { border-bottom: none; }
.grow { flex: 1; min-width: 0; }
.link { color: #2563eb; font-size: 26rpx; }
.small { padding: 40rpx 0; }
</style>
