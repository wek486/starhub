<script setup lang="ts">
import { ref, watch } from 'vue'
import { photo } from './auth'
const props = defineProps<{ id: string; alt: string }>()
const src = ref(''),
  failed = ref(false)
watch(
  () => props.id,
  async (id, _, cleanup) => {
    const ctrl = new AbortController()
    let url = ''
    cleanup(() => {
      ctrl.abort()
      if (url) URL.revokeObjectURL(url)
    })
    failed.value = false
    src.value = ''
    try {
      const blob = await photo(id, ctrl.signal)
      if (!ctrl.signal.aborted) src.value = url = URL.createObjectURL(blob)
    } catch {
      if (!ctrl.signal.aborted) failed.value = true
    }
  },
  { immediate: true },
)
</script>
<template>
  <img v-if="src" class="product-photo" :src="src" :alt="alt" />
  <span v-else class="product-photo">{{
    failed ? '图片加载失败' : '加载中…'
  }}</span>
</template>
