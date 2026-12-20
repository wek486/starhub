<script setup lang="ts">
import { money } from '../im/format'
import type { Conversation } from '../im/types'
import { cover } from '../cover'

defineProps<{ conv: Conversation }>()
const emit = defineEmits<{ send: [] }>()
</script>
<template>
  <aside class="product-panel">
    <h3>商品信息</h3>
    <div class="product-card">
      <div
        class="product-image"
        :style="cover(conv.listing)"
      >{{ cover(conv.listing) ? '' : '暂无商品图片' }}</div>
      <p class="product-title">{{ conv.listing.title }}</p>
      <p class="product-price">¥ {{ money(conv.listing.priceCent) }}</p>
      <p class="product-status" :class="{ gone: !conv.listing.available }">
        {{ conv.listing.available ? '在售' : '商品不可见' }}
      </p>
      <p class="product-role">{{ conv.role === 'BUYER' ? '卖家' : '买家' }}：{{ conv.peer.name }}</p>
      <button
        v-if="conv.canSend"
        type="button"
        class="ghost full"
        :disabled="!conv.listing.available"
        @click="emit('send')"
      >
        发送商品卡片
      </button>
    </div>
  </aside>
</template>
