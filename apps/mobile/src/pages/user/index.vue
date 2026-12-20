<script setup lang="ts">
import { ref } from 'vue'
import { onLoad, onShow } from '@dcloudio/uni-app'
import { api, restore, session } from '../../api'
import { toast, yuan } from '../../format'
import Avatar from '../../components/Avatar.vue'
import ListingCover from '../../components/ListingCover.vue'
import { GENDER, displayName, type Homepage } from '../../account'

// V0.24 a student's homepage. What it shows follows the owner's privacy settings and block list.
const id = ref('')
const page = ref<Homepage>()
const failure = ref('')
const busy = ref(false)

onLoad((q) => { id.value = String(q?.id ?? '') })
onShow(async () => {
  await restore()
  if (!session.profile) return uni.redirectTo({ url: '/pages/login/index' })
  await load()
})
async function load() {
  failure.value = ''
  try {
    page.value = await api<Homepage>('/users/' + encodeURIComponent(id.value))
    uni.setNavigationBarTitle({ title: page.value.self ? '我的主页' : displayName(page.value) + ' 的主页' })
  } catch (e) {
    page.value = undefined
    failure.value = (e as Error).message
  }
}
async function toggleBlock() {
  if (!page.value || busy.value) return
  const blocking = !page.value.blockedByMe
  if (blocking) {
    const ok = await new Promise<boolean>((resolve) => uni.showModal({
      title: '拉黑 ' + displayName(page.value!), content: '拉黑后双方不能再发起会话或发消息，对方看不到你的主页。可在“隐私与黑名单”中移出。',
      confirmText: '拉黑', success: (r) => resolve(r.confirm),
    }))
    if (!ok) return
  }
  busy.value = true
  try {
    await api('/me/blocks/' + page.value.id, { method: blocking ? 'PUT' : 'DELETE' })
    page.value.blockedByMe = blocking
    toast(blocking ? '已拉黑' : '已移出黑名单')
  } catch (e) {
    toast((e as Error).message)
  } finally {
    busy.value = false
  }
}
const go = (url: string) => uni.navigateTo({ url })
</script>

<template>
  <view class="wrap">
    <view v-if="failure" class="empty">{{ failure }}</view>
    <template v-else-if="page">
      <view class="card hero">
        <Avatar :media="page.avatar" :name="displayName(page)" :size="140" />
        <view class="who">
          <text class="title big" data-test="home-name">{{ displayName(page) }}</text>
          <text class="muted block-tight">星集号 {{ page.username }}{{ page.campusName ? ' · ' + page.campusName : '' }}</text>
          <text v-if="page.gender !== 'UNKNOWN'" class="tag blue">{{ GENDER[page.gender] }}</text>
        </view>
      </view>
      <view v-if="page.limited" class="card muted">对方设置了主页可见范围，你只能看到昵称和头像。</view>
      <view v-else-if="page.bio" class="card bio">{{ page.bio }}</view>
      <view class="actions">
        <button v-if="page.self" class="btn" @click="go('/pages/account/profile')">编辑资料</button>
        <button v-if="page.self" class="btn ghost" @click="go('/pages/account/privacy')">隐私设置</button>
        <button v-if="!page.self" :class="['btn', page.blockedByMe ? 'ghost' : 'danger']" :disabled="busy" data-test="toggle-block" @click="toggleBlock">
          {{ page.blockedByMe ? '移出黑名单' : '拉黑' }}</button>
      </view>
      <template v-if="!page.limited">
        <text class="section">在售商品</text>
        <view class="grid">
          <view v-for="l in page.listings" :key="l.id" class="item" @click="go('/pages/listing/index?id=' + l.id)">
            <ListingCover :item="{ id: l.id, title: l.title, images: l.image ? [{ id: l.image }] : [] }" />
            <text class="name">{{ l.title }}</text>
            <text class="price">{{ yuan(l.priceCent) }}</text>
          </view>
        </view>
        <view v-if="!page.listings.length" class="empty">暂无可展示的在售商品</view>
      </template>
    </template>
  </view>
</template>

<style scoped>
.hero { display: flex; gap: 28rpx; align-items: center; padding: 40rpx 28rpx; background: linear-gradient(115deg,#e0efff,#fff); }
.who { flex: 1; min-width: 0; overflow-wrap: anywhere; display: flex; flex-direction: column; align-items: flex-start; gap: 8rpx; }
.big { font-size: 38rpx; }
.block-tight { display: block; }
.bio { white-space: pre-wrap; line-height: 1.7; color: #374151; }
.actions { display: flex; gap: 20rpx; margin-bottom: 24rpx; }
.actions .btn { flex: 1; }
.section { display: block; font-weight: 600; margin: 8rpx 4rpx 18rpx; }
.grid { display: grid; grid-template-columns: 1fr 1fr; gap: 20rpx; }
.item { background: #fff; border-radius: 20rpx; overflow: hidden; }
.name { display: block; padding: 14rpx 18rpx 0; font-size: 26rpx; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.price { display: block; padding: 4rpx 18rpx 18rpx; color: #2563eb; font-weight: 700; }
</style>
