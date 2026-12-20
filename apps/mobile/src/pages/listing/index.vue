<script setup lang="ts">
import { ref } from 'vue'
import { onLoad } from '@dcloudio/uni-app'
import { api } from '../../api'
import { yuan } from '../../format'
import ListingCover from '../../components/ListingCover.vue'

type Item = { id: string; title: string; priceCent: number; categoryName: string; description: string; status: string }
const item = ref<Item>()
const failed = ref('')

onLoad(async (query) => {
  try {
    item.value = await api<Item>('/listings/' + encodeURIComponent(String(query?.id ?? '')))
  } catch (e) {
    failed.value = (e as { status?: number }).status === 404 ? '该商品已下架或不属于当前校区' : (e as Error).message
  }
})
</script>

<template>
  <view class="wrap">
    <view v-if="item" class="card">
      <view class="photo"><ListingCover :item="item" /></view>
      <text class="tag blue">{{ item.categoryName }}</text>
      <text class="title block">{{ item.title }}</text>
      <text class="price block">{{ yuan(item.priceCent) }}</text>
      <text class="desc">{{ item.description }}</text>
    </view>
    <view v-if="item" class="notice-bar">预约、面交和聊天请在网页端或桌面端完成，小程序本版只提供浏览。</view>
    <view v-if="failed" class="empty">{{ failed }}</view>
  </view>
</template>

<style scoped>
.photo { margin: -28rpx -28rpx 26rpx; border-radius: 24rpx 24rpx 0 0; overflow: hidden; }
.block { display: block; margin-top: 12rpx; }
.desc { display: block; margin-top: 20rpx; color: #374151; white-space: pre-wrap; }
</style>
