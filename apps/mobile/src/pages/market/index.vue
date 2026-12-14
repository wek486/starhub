<script setup lang="ts">
import { ref } from 'vue'
import { onShow, onPullDownRefresh } from '@dcloudio/uni-app'
import { api, session } from '../../api'
import { yuan, toast } from '../../format'

type Item = { id: string; title: string; priceCent: number; categoryName: string; description: string }
type Results = { items: Item[]; degraded: boolean }
const items = ref<Item[]>([])
const q = ref('')
const degraded = ref(false)
const loading = ref(false)
const failed = ref('')
const palette = ['#dbeafe', '#fde68a', '#bbf7d0', '#fbcfe8', '#ddd6fe', '#fed7aa']

async function load() {
  if (!session.profile) return
  loading.value = true
  failed.value = ''
  try {
    const data = await api<Results>('/search/listings?size=20&q=' + encodeURIComponent(q.value.trim()))
    items.value = data.items
    degraded.value = data.degraded
  } catch (e) {
    failed.value = (e as Error).message
  } finally {
    loading.value = false
  }
}

onShow(async () => {
  if (!session.ready) await new Promise((r) => setTimeout(r, 300))
  if (!session.profile) {
    items.value = []
    return
  }
  load()
})
onPullDownRefresh(async () => {
  await load()
  uni.stopPullDownRefresh()
})

function open(item: Item) {
  uni.navigateTo({ url: '/pages/listing/index?id=' + item.id })
}
function signIn() {
  uni.navigateTo({ url: '/pages/login/index' })
}
function coupons() {
  if (!session.profile) return signIn()
  uni.navigateTo({ url: '/pages/coupons/index' })
}
</script>

<template>
  <view class="wrap">
    <view v-if="!session.profile" class="card welcome">
      <text class="title">欢迎来到星集</text>
      <text class="muted">登录后浏览本校在售商品、领取商家券、发布跑腿。</text>
      <button class="btn" data-test="go-login" @click="signIn">登录</button>
    </view>
    <template v-else>
      <view class="between head">
        <view>
          <text class="title">{{ session.profile.campusName }}</text>
          <text class="muted"> · 在售好物</text>
        </view>
        <text class="link" @click="coupons">我的券 ›</text>
      </view>
      <view class="search row">
        <input v-model="q" class="input grow" placeholder="搜搜耳机、教材、台灯" confirm-type="search" data-test="search" @confirm="load" />
        <button class="btn small" @click="load">搜索</button>
      </view>
      <view v-if="degraded" class="notice-bar">搜索服务暂不可用，已切换为基础检索</view>
      <text v-if="failed" class="error">{{ failed }}</text>
      <view class="grid">
        <view v-for="(item, i) in items" :key="item.id" class="tile" data-test="listing" @click="open(item)">
          <view class="art" :style="{ background: palette[i % palette.length] }">
            <text>{{ item.categoryName }}</text>
          </view>
          <text class="name">{{ item.title }}</text>
          <text class="price">{{ yuan(item.priceCent) }}</text>
        </view>
      </view>
      <view v-if="!loading && !items.length && !failed" class="empty">没有找到相关商品</view>
    </template>
  </view>
</template>

<style scoped>
.welcome { display: flex; flex-direction: column; gap: 16rpx; margin-top: 40rpx; }
.head { margin-bottom: 20rpx; }
.link { color: #2563eb; font-size: 26rpx; }
.search { margin-bottom: 24rpx; }
.grow { flex: 1; }
.small { height: 84rpx; line-height: 84rpx; margin: 0; }
.grid { display: flex; flex-wrap: wrap; gap: 20rpx; }
.tile { width: calc(50% - 10rpx); background: #fff; border-radius: 20rpx; overflow: hidden; padding-bottom: 20rpx; box-shadow: 0 2rpx 12rpx rgba(31,41,55,.05); }
.art { height: 200rpx; display: flex; align-items: flex-end; padding: 16rpx; color: #374151; font-size: 24rpx; }
.name { display: block; padding: 16rpx 20rpx 4rpx; font-size: 27rpx; height: 76rpx; overflow: hidden; }
.tile .price { padding: 0 20rpx; font-size: 30rpx; }
</style>
