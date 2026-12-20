<script setup lang="ts">
// V0.14 notification center: orders, errands, community and account security in one list.
import { ref } from 'vue'
import { onLoad, onShow, onReachBottom } from '@dcloudio/uni-app'
import { api } from '../../api'
import { ago, toast } from '../../format'
import type { AppNotice, NoticePage } from '../../types'

const KINDS = [
  ['ALL', '全部'],
  ['ORDER', '交易'],
  ['ERRAND', '跑腿'],
  ['COMMUNITY', '社区'],
  ['SECURITY', '安全'],
] as const
const kind = ref<string>('ALL')
const items = ref<AppNotice[]>([])
const next = ref<string | null>(null)
const counts = ref<Record<string, number>>({})
const total = ref(0)
const loading = ref(false)

onLoad((q) => {
  if (q?.kind && KINDS.some(([k]) => k === q.kind)) kind.value = q.kind as string
})

async function load(more = false) {
  loading.value = true
  try {
    const page = await api<NoticePage>('/me/notifications?kind=' + kind.value + (more && next.value ? '&before=' + next.value : ''))
    items.value = more ? [...items.value, ...page.items] : page.items
    next.value = page.nextBefore
    counts.value = page.unread.byKind
    total.value = page.unread.total
  } catch (e) {
    toast((e as Error).message)
  } finally {
    loading.value = false
  }
}
onShow(() => load())
onReachBottom(() => next.value && !loading.value && load(true))

function pick(k: string) {
  kind.value = k
  load()
}

async function readAll() {
  if (!items.value.length) return
  const u = await api<NoticePage['unread']>('/me/notifications/read', { body: { upTo: items.value[0].id, kind: kind.value } })
  counts.value = u.byKind
  total.value = u.total
  items.value = items.value.map((n) => ({ ...n, read: true }))
}

async function open(n: AppNotice) {
  if (!n.read) {
    api<NoticePage['unread']>('/me/notifications/read', { body: { id: n.id } })
      .then((u) => ((counts.value = u.byKind), (total.value = u.total)))
      .catch(() => {})
    n.read = true
  }
  const [type, a] = n.link.split(':')
  if (type === 'errand') uni.navigateTo({ url: '/pages/errand/index?id=' + a })
  else if (type === 'post') uni.navigateTo({ url: '/pages/topic/index?id=' + a })
  else if (type === 'devices' || type === 'security') uni.navigateTo({ url: '/pages/account/security' })
  else if (type === 'order') toast('订单详情请在网页端“我的订单”查看')
}
</script>

<template>
  <view class="wrap">
    <view class="kinds">
      <text v-for="[k, label] in KINDS" :key="k" :class="['kind', kind === k && 'on']" :data-test="'kind-' + k" @click="pick(k)">
        {{ label }}<text v-if="k !== 'ALL' && counts[k]" class="num">{{ counts[k] }}</text>
      </text>
    </view>
    <view class="between head">
      <text class="muted">{{ total ? total + ' 条未读' : '没有未读' }}</text>
      <text v-if="total" class="link" data-test="read-all" @click="readAll">全部标为已读</text>
    </view>
    <view v-for="n in items" :key="n.id" :class="['card', !n.read && 'unread']" data-test="notice" :data-kind="n.kind" @click="open(n)">
      <text class="title small">{{ n.title }}</text>
      <text class="block">{{ n.body }}</text>
      <text class="muted block">{{ ago(n.createdAt) }}</text>
    </view>
    <view v-if="!items.length && !loading" class="empty">暂时没有通知</view>
  </view>
</template>

<style scoped>
.kinds { display: flex; gap: 32rpx; margin: 4rpx 4rpx 16rpx; overflow-x: auto; white-space: nowrap; }
.kind { color: #6b7280; padding-bottom: 8rpx; }
.kind.on { color: #111827; font-weight: 600; border-bottom: 4rpx solid #2563eb; }
.num { margin-left: 6rpx; font-size: 22rpx; color: #2563eb; }
.head { margin: 0 4rpx 16rpx; font-size: 26rpx; }
.link { color: #2563eb; }
.small { font-size: 28rpx; }
.block { display: block; margin-top: 6rpx; }
.unread { border-left: 8rpx solid #2563eb; }
</style>
