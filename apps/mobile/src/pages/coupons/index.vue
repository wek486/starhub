<script setup lang="ts">
import { ref } from 'vue'
import { onShow } from '@dcloudio/uni-app'
import { api } from '../../api'

type Voucher = { id: string; title: string; shopName: string; status: string; expiresAt: string; code: string }
const list = ref<Voucher[]>([])
const failed = ref('')
const label: Record<string, string> = { AVAILABLE: '可使用', REDEEMED: '已核销', EXPIRED: '已过期' }

onShow(async () => {
  try {
    list.value = await api<Voucher[]>('/marketing/me/vouchers')
    failed.value = ''
  } catch (e) {
    failed.value = (e as { status?: number }).status === 502 || (e as { status?: number }).status === 503
      ? '营销服务暂时不可用' : (e as Error).message
  }
})
</script>

<template>
  <view class="wrap">
    <view v-for="v in list" :key="v.id" class="card ticket">
      <view>
        <text class="title">{{ v.title }}</text>
        <text class="muted block">{{ v.shopName }} · {{ v.expiresAt.slice(0, 10) }} 前有效</text>
      </view>
      <text :class="['tag', v.status === 'AVAILABLE' ? 'green' : 'gray']">{{ label[v.status] ?? v.status }}</text>
    </view>
    <view v-if="!list.length && !failed" class="empty">还没有领到券，去网页端的“好券”页看看</view>
    <view v-if="failed" class="empty">{{ failed }}</view>
  </view>
</template>

<style scoped>
.ticket { display: flex; justify-content: space-between; align-items: center; border-left: 8rpx solid #2563eb; }
.block { display: block; margin-top: 6rpx; }
</style>
