<script setup lang="ts">
import { ref, watch } from 'vue'
import { photo } from './auth'
// V0.24 round avatar: the uploaded picture, or the first character of the name.
const props = withDefaults(defineProps<{ id?: string | null; name: string; size?: number }>(), { size: 44 })
const src = ref('')
watch(
  () => props.id,
  async (id, _, cleanup) => {
    const ctrl = new AbortController()
    let url = ''
    cleanup(() => {
      ctrl.abort()
      if (url) URL.revokeObjectURL(url)
    })
    src.value = ''
    if (!id) return
    try {
      const blob = await photo(id, ctrl.signal)
      if (!ctrl.signal.aborted) src.value = url = URL.createObjectURL(blob)
    } catch {
      /* falls back to the initial */
    }
  },
  { immediate: true },
)
</script>
<template>
  <span class="avatar" :style="{ width: size + 'px', height: size + 'px', fontSize: size * 0.42 + 'px' }">
    <img v-if="src" :src="src" alt="" />
    <template v-else>{{ [...(name || '?')][0].toUpperCase() }}</template>
  </span>
</template>
