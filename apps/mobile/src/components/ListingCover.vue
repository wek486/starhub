<script setup lang="ts">
import { ref, watch } from 'vue'
import { photo } from '../api'

const props = defineProps<{ item: { id: string; title: string; images?: { id: string }[] } }>()
const source = ref('')
watch(() => [props.item.id, props.item.images?.[0]?.id] as const, async ([id, media], _, cleanup) => {
  let active = true
  cleanup(() => { active = false })
  source.value = ''
  if (media) {
    try {
      const path = await photo(media)
      if (active) source.value = path
    } catch { /* Keep the neutral placeholder for unavailable media. */ }
  } else {
    const index = id === '201' ? 3 : id === '202' ? 4 : Number(id) - 100
    if (index >= 1 && index <= 8) source.value = '/static/item-' + index + '.png'
  }
}, { immediate: true })
</script>

<template>
  <view class="cover">
    <image v-if="source" :src="source" mode="aspectFill" :aria-label="item.title" @error="source=''" />
    <image v-else class="placeholder" src="/static/box-active.png" mode="aspectFit" />
  </view>
</template>

<style scoped>
.cover { position: relative; padding-top: 68.125%; background: #eaf0fa; }
.cover image { animation: appear .22s ease-out; }
@keyframes appear { from { opacity: .1; } to { opacity: 1; } }
@media (prefers-reduced-motion: reduce) { .cover image { animation: none; } }
.cover image { position: absolute; inset: 0; width: 100%; height: 100%; }
.cover .placeholder { width: 22%; margin: auto; opacity: .55; }
</style>
