<script setup lang="ts">
import { getCurrentInstance, onBeforeUnmount, onMounted, ref } from 'vue'
import { photo } from '../api'

// Event cover. Loads when it is about to scroll into view; a failed photo leaves the plain placeholder.
const props = defineProps<{ id: string }>()
const src = ref('')
let observer: UniApp.IntersectionObserver | undefined

onMounted(() => {
  observer = uni.createIntersectionObserver(getCurrentInstance()?.proxy)
  observer.relativeToViewport({ bottom: 400, top: 400 }).observe('.event-cover', (r) => {
    if (r.intersectionRatio <= 0) return
    observer?.disconnect()
    photo(props.id).then((path) => (src.value = path)).catch(() => {})
  })
})
onBeforeUnmount(() => observer?.disconnect())
</script>

<template>
  <view class="event-cover">
    <image v-if="src" class="pic" :src="src" mode="aspectFill" data-test="event-cover" />
  </view>
</template>

<style scoped>
.event-cover { height: 340rpx; border-radius: 20rpx 20rpx 0 0; overflow: hidden; background: #eef2f7; }
.pic { display: block; width: 100%; height: 100%; }
</style>
