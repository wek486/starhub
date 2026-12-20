<script setup lang="ts">
import { ref } from 'vue'
import { onShow, onPullDownRefresh } from '@dcloudio/uni-app'
import { api, session, restore } from '../../api'
import { yuan } from '../../format'
import ListingCover from '../../components/ListingCover.vue'

type Item = { id: string; title: string; priceCent: number; categoryName: string; description: string }
type Results = { items: Item[]; degraded: boolean }
const items = ref<Item[]>([])
const q = ref('')
const diningEnabled = import.meta.env.VITE_DINING === '1'
function dining() {
  uni.navigateTo({ url: '/pages/dining/index' })
}
const degraded = ref(false)
const loading = ref(false)
const failed = ref('')
const shortcuts = [
  { icon: 'market', title: '校园市集', desc: '淘同校闲置' },
  { icon: 'errands', title: '同校跑腿', desc: '取件、带饭' },
  { icon: 'community', title: '校园社区', desc: '活动与互助' },
]
function explore(icon: string) {
  if (icon === 'market') return signIn()
  uni.switchTab({ url: '/pages/' + icon + '/index' })
}

const submitted = ref('')
let version = 0
async function load() {
  if (!session.profile) return
  const request = ++version
  const term = q.value.trim()
  const owner = session.profile.id
  loading.value = true
  failed.value = ''
  try {
    const data = await api<Results>('/search/listings?size=20&q=' + encodeURIComponent(term))
    if (request !== version || session.profile?.id !== owner) return
    submitted.value = term
    items.value = data.items
    degraded.value = data.degraded
  } catch (e) {
    if (request === version) failed.value = (e as Error).message
  } finally {
    if (request === version) loading.value = false
  }
}

onShow(async () => {
  await restore()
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
    <view v-if="!session.ready" class="empty">正在进入星集…</view>
    <view v-else-if="!session.profile" class="welcome">
      <image class="campus-art" src="/static/campus.png" mode="widthFix" />
      <text class="headline">欢迎来到星集</text>
      <text class="muted">选好校区，看看同学们在分享什么。</text>
      <view class="features">
        <view v-for="s in shortcuts" :key="s.icon" role="button" @click="explore(s.icon)">
          <image :src="'/static/'+s.icon+'-active.png'" />
          <text>{{ s.title }}</text><text class="muted">{{ s.desc }}</text>
        </view>
      </view>
      <button class="btn" data-test="go-login" @click="signIn">登录星集</button>
    </view>
    <template v-else>
      <view class="between head">
        <view class="row">
          <image class="icon" src="/static/pin-active.png" />
          <text class="title">{{ session.profile.campusName }}</text>
        </view>
        <view class="row link" @click="coupons"><image class="icon" src="/static/coupon-active.png" />我的券</view>
      </view>
      <view class="search row">
        <image class="icon" src="/static/search-active.png" />
        <input v-model="q" class="grow" placeholder="搜搜耳机、教材、台灯" confirm-type="search" data-test="search" @confirm="load" />
        <button class="btn small" :loading="loading" :disabled="loading" @click="load">搜索</button>
      </view>
      <view v-if="diningEnabled" class="dining dining-entry row" @click="dining">
        <image class="meal" src="/static/meal-active.png" />
        <view class="grow"><text class="title">校园点单</text><text class="muted">餐饮 · 超市 · 校园配送</text></view>
        <text class="link">去点单 ›</text>
      </view>
      <view class="between heading">
        <text class="title">{{ submitted ? '搜索结果' : '在售好物' }}</text>
        <text v-if="items.length" class="muted">{{ items.length }} 件</text>
      </view>
      <view v-if="degraded" class="notice-bar">搜索服务暂不可用，已切换为基础检索</view>
      <text v-if="failed" class="error">{{ failed }}</text>
      <view v-if="loading && !items.length" class="grid" aria-label="正在加载商品">
        <view v-for="n in 4" :key="n" class="tile skeleton" />
      </view>
      <view v-else-if="!failed" class="grid">
        <view v-for="(item,i) in items" :key="item.id" class="tile" :style="{animationDelay: Math.min(i,5)*32+'ms'}" data-test="listing" @click="open(item)">
          <ListingCover :item="item" />
          <text class="name">{{ item.title }}</text>
          <view class="between meta"><text class="price">{{ yuan(item.priceCent) }}</text><text class="muted">{{ item.categoryName }}</text></view>
        </view>
      </view>
      <view v-if="!loading && !items.length && !failed" class="empty">没有找到相关商品</view>
    </template>
  </view>
</template>

<style scoped>
.welcome { text-align: center; padding: 24rpx 0; }
.campus-art { width: 100%; border-radius: 36rpx; display: block; }
.headline { font-size: 48rpx; font-weight: 700; display: block; margin: 46rpx 0 10rpx; }
.features { display: flex; justify-content: space-around; margin: 52rpx 0; }
.features image { width: 56rpx; height: 56rpx; }
.features view:active { opacity: .65; }
.features text { display: block; font-weight: 600; margin-top: 8rpx; }
.features .muted { font-weight: 400; }
.welcome .btn { height: 92rpx; line-height: 92rpx; }
.icon { width: 36rpx; height: 36rpx; }
.head { margin: 4rpx 0 24rpx; }
.link { color: #174ecb; font-size: 26rpx; gap: 10rpx; font-weight: 600; }
.search { padding: 8rpx 8rpx 8rpx 22rpx; background: white; border: 2rpx solid #cbdcf6; border-radius: 26rpx; }
.grow { flex: 1; min-width: 0; }
.small { height: 68rpx; line-height: 68rpx; margin: 0; }
.dining { background: #e0edff; border-radius: 24rpx; padding: 22rpx 26rpx; margin-top: 24rpx; }
.meal { width: 44rpx; height: 44rpx; padding: 16rpx; background: white; border-radius: 22rpx; }
.dining .muted { display: block; color: #425a7b; }
.heading { margin: 34rpx 0 20rpx; }
.grid { display: flex; flex-wrap: wrap; gap: 20rpx; }
.tile { width: calc(50% - 10rpx); background: #fff; border-radius: 20rpx; overflow: hidden; padding-bottom: 20rpx; box-shadow: 0 2rpx 12rpx rgba(31,41,55,.05); }
.name { display: block; margin: 18rpx 20rpx 8rpx; font-size: 28rpx; font-weight: 600; line-height: 40rpx; height: 80rpx; overflow: hidden; }
.meta { padding: 0 20rpx; gap: 6rpx; }
.meta .muted { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.tile .price { font-size: 32rpx; }
.search { transition: border-color .2s, box-shadow .2s; }
.search:focus-within { border-color: #235be5; box-shadow: 0 0 0 5rpx #235be513; }
@keyframes reveal { from { opacity: .2; transform: translateY(18rpx); } to { opacity: 1; transform: translateY(0); } }
@keyframes loadCover { from { opacity: .45; } to { opacity: .95; } }
.tile, .welcome, .features { animation: reveal .34s cubic-bezier(.16,1,.3,1) backwards; }
.features { animation-delay: .1s; }
.skeleton { height: 340rpx; background: #e0e8f4; animation: loadCover .8s ease-in-out infinite alternate; }
@media (prefers-reduced-motion: reduce) {
  .tile, .welcome, .features { animation: none; }
  .search { transition: none; }
}
</style>
