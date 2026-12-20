<script setup lang="ts">
import { ref } from 'vue'
import { onShow, onPullDownRefresh, onReachBottom } from '@dcloudio/uni-app'
import { api, session } from '../../api'
import { ago, when, KIND, toast } from '../../format'
import type { Topic, CampusEvent } from '../../types'
import EventCover from '../../components/EventCover.vue'

const tabs = [
  { key: '', text: '全部' },
  { key: 'LOST', text: '寻物' },
  { key: 'FOUND', text: '招领' },
  { key: 'EVENTS', text: '活动' },
]
const tab = ref('')
const topics = ref<Topic[]>([])
const events = ref<CampusEvent[]>([])
const cursor = ref<string | null>(null)
const loading = ref(false)

async function load(more = false) {
  if (!session.profile || loading.value) return
  loading.value = true
  try {
    if (tab.value === 'EVENTS') {
      events.value = await api<CampusEvent[]>('/events')
    } else {
      const q = '/posts?kind=' + tab.value + (more && cursor.value ? '&cursor=' + encodeURIComponent(cursor.value) : '')
      const page = await api<{ items: Topic[]; nextCursor: string | null }>(q)
      topics.value = more ? [...topics.value, ...page.items] : page.items
      cursor.value = page.nextCursor
    }
  } catch (e) {
    toast((e as Error).message)
  } finally {
    loading.value = false
  }
}
function pick(key: string) {
  tab.value = key
  topics.value = []
  cursor.value = null
  load()
}
onShow(async () => {
  if (!session.ready) await new Promise((r) => setTimeout(r, 300))
  load()
})
onPullDownRefresh(async () => {
  await load()
  uni.stopPullDownRefresh()
})
onReachBottom(() => {
  if (tab.value !== 'EVENTS' && cursor.value) load(true)
})
const go = (url: string) => uni.navigateTo({ url: session.profile ? url : '/pages/login/index' })
</script>

<template>
  <view class="wrap">
    <view v-if="!session.profile" class="card">
      <image class="guest-icon" src="/static/community-active.png" />
      <text class="title">校园社区</text>
      <text class="muted block">发帖聊天、失物招领、报名校园活动。</text>
      <button class="btn block" @click="go('/pages/login/index')">登录后使用</button>
    </view>
    <template v-else>
      <view class="between head">
        <view class="tabs">
          <text v-for="t in tabs" :key="t.key" :class="['tab', tab === t.key && 'on']" :data-test="'tab-' + (t.key || 'ALL')" @click="pick(t.key)">{{ t.text }}</text>
        </view>
        <button class="btn mini" data-test="compose" @click="go(tab === 'EVENTS' ? '/pages/event-new/index' : '/pages/topic-new/index')">{{ tab === 'EVENTS' ? '发起' : '发帖' }}</button>
      </view>

      <template v-if="tab !== 'EVENTS'">
        <view v-for="t in topics" :key="t.id" class="card" data-test="topic" @click="go('/pages/topic/index?id=' + t.id)">
          <view class="row">
            <text :class="['tag', KIND[t.kind].tone]">{{ KIND[t.kind].text }}</text>
            <text v-if="t.state === 'RESOLVED'" class="tag gray">已解决</text>
            <text class="title small grow">{{ t.title }}</text>
          </view>
          <text class="body">{{ t.body }}</text>
          <view class="between foot">
            <text class="muted">{{ t.authorName }} · {{ ago(t.createdAt) }}{{ t.place ? ' · ' + t.place : '' }}</text>
            <text class="muted">评论 {{ t.commentCount }}</text>
          </view>
        </view>
        <view v-if="!loading && !topics.length" class="empty">还没有内容，来发第一帖</view>
        <view v-if="cursor" class="empty small-gap" @click="load(true)">加载更多</view>
      </template>

      <template v-else>
        <view v-for="e in events" :key="e.id" class="card" data-test="event" @click="go('/pages/event/index?id=' + e.id)">
          <EventCover v-if="e.cover" :id="e.cover.id" class="cover" />
          <view class="between">
            <text class="title small">{{ e.title }}</text>
            <text v-if="e.myState === 'ENROLLED'" class="tag green">已报名</text>
            <text v-else-if="e.enrolled >= e.capacity" class="tag gray">已满</text>
          </view>
          <text class="muted block">{{ when(e.startsAt) }} · {{ e.place }}</text>
          <view class="bar"><view class="fill" :style="{ width: Math.min(100, (e.enrolled / e.capacity) * 100) + '%' }" /></view>
          <text class="muted">已报名 {{ e.enrolled }} / {{ e.capacity }}</text>
        </view>
        <view v-if="!loading && !events.length" class="empty">近期没有活动</view>
      </template>
    </template>
  </view>
</template>

<style scoped>
.head { margin-bottom: 20rpx; }
.cover { display: block; margin: -28rpx -28rpx 20rpx; }
.guest-icon { width: 72rpx; height: 72rpx; display: block; margin-bottom: 20rpx; }
.tabs { display: flex; flex-wrap: wrap; gap: 14rpx; flex: 1; }
.tab { color: #53647b; padding: 12rpx 6rpx; }
.tab { position: relative; transition: color .18s; }
.tab::after { content: ''; position: absolute; height: 5rpx; background: #235be5; border-radius: 5rpx; bottom: 0; left: 6rpx; right: 6rpx; transform: scaleX(0); transition: transform .24s cubic-bezier(.16,1,.3,1); }
.tab.on { color: #174ecb; font-weight: 700; }
.tab.on::after { transform: scaleX(1); }
.fill { transition: width .32s ease-out; }
@media (prefers-reduced-motion: reduce) { .tab, .tab::after, .fill { transition: none; } }
.mini { height: 60rpx; line-height: 60rpx; font-size: 24rpx; padding: 0 28rpx; margin: 0; }
.small { font-size: 29rpx; }
.grow { flex: 1; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
.body { display: block; margin-top: 12rpx; color: #374151; overflow: hidden; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; }
.foot { margin-top: 14rpx; }
.block { display: block; margin-top: 10rpx; }
.bar { height: 10rpx; background: #eef2f7; border-radius: 999rpx; margin: 16rpx 0 8rpx; overflow: hidden; }
.fill { height: 100%; background: #2563eb; border-radius: 999rpx; }
.small-gap { padding: 24rpx 0; color: #2563eb; }
</style>
