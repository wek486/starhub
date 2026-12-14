<script setup lang="ts">
import { sha256 as digest } from '../insecure-context'
import { onUnmounted, ref } from 'vue'
import { Download } from 'lucide-vue-next'
import { imFile } from '../auth'
import type { Message } from './engine'

const props = defineProps<{ file: NonNullable<Message['file']> }>()
const busy = ref(false)
const error = ref('')
const controller = new AbortController()
onUnmounted(() => controller.abort())

async function download() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  const { id, name, size, sha256 } = props.file
  try {
    const blob = await imFile(id, controller.signal)
    const bytes = await digest(await blob.arrayBuffer())
    const hash = Array.from(new Uint8Array(bytes), b => b.toString(16).padStart(2, '0')).join('')
    if (blob.size !== size || hash !== sha256.toLowerCase()) {
      error.value = '文件校验失败，请重新下载'
      return
    }
    if (controller.signal.aborted) return
    const link = document.createElement('a')
    link.download = name
    link.href = URL.createObjectURL(blob)
    link.click()
    setTimeout(() => URL.revokeObjectURL(link.href), 30_000)
  } catch {
    error.value = '下载失败，请稍后重试'
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <button class="bubble card" :disabled="busy" @click="download">
    <Download :size="20" />
    <span>
      <span class="title">{{ file.name }}</span>
      <small>{{ file.size.toLocaleString() }} 字节 · {{ busy ? '下载中…' : '下载文件' }}</small>
    </span>
  </button>
  <small v-if="error" class="meta-line failed" role="alert">{{ error }}</small>
</template>
