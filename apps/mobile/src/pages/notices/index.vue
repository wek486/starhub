<script setup lang="ts">
import { ref } from 'vue'
import { onShow } from '@dcloudio/uni-app'
import { api } from '../../api'
import { ago } from '../../format'
import type { Notice } from '../../types'

const items = ref<Notice[]>([])
onShow(async () => {
  const data = await api<{ unread: number; items: Notice[] }>('/me/errand-notices')
  items.value = data.items
  if (data.items.length && data.unread)
    await api('/me/errand-notices/read', { body: { upTo: data.items[0].id } })
})
const open = (n: Notice) => uni.navigateTo({ url: '/pages/errand/index?id=' + n.errandId })
</script>

<template>
  <view class="wrap">
    <view v-for="n in items" :key="n.id" :class="['card', !n.read && 'unread']" data-test="notice" @click="open(n)">
      <text class="title small">{{ n.title }}</text>
      <text class="block">{{ n.message }}</text>
      <text class="muted block">{{ ago(n.createdAt) }}</text>
    </view>
    <view v-if="!items.length" class="empty">暂时没有通知</view>
  </view>
</template>

<style scoped>
.small { font-size: 28rpx; }
.block { display: block; margin-top: 6rpx; }
.unread { border-left: 8rpx solid #2563eb; }
</style>
