<script setup lang="ts">
import { ref, watch } from 'vue'
import { photo } from '../api'

// V0.24: a person's avatar (media id) or, without one, the first letter of their name.
const props = withDefaults(defineProps<{ media?: string | null; name: string; size?: number }>(), { size: 94 })
const source = ref('')
watch(() => props.media, async (media, _, cleanup) => {
  let active = true
  cleanup(() => { active = false })
  source.value = ''
  if (!media) return
  try {
    const path = await photo(media)
    if (active) source.value = path
  } catch { /* the letter stays */ }
}, { immediate: true })
</script>

<template>
  <view class="avatar" :style="{ width: size + 'rpx', height: size + 'rpx', fontSize: Math.round(size * 0.45) + 'rpx' }">
    <image v-if="source" :src="source" mode="aspectFill" @error="source = ''" />
    <text v-else>{{ (name || '?').slice(0, 1).toUpperCase() }}</text>
  </view>
</template>

<style scoped>
.avatar { flex: none; display: flex; align-items: center; justify-content: center; overflow: hidden; border-radius: 50%; background: #235be5; color: #fff; font-weight: 700; }
.avatar image { width: 100%; height: 100%; }
</style>
