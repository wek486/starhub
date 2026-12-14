<script setup lang="ts">
import { computed } from 'vue'
import { downloadAttachment, im } from '../im/client'
import { bytes } from '../im/format'
import type { FileInfo } from '../im/types'

const props = defineProps<{ file: FileInfo }>()
const task = computed(() => im.downloads[props.file.id])

function go() {
  downloadAttachment(props.file.id, props.file.name, props.file.sha256)
}
</script>
<template>
  <div class="bubble file-chip">
    <span class="file-icon" aria-hidden="true">file</span>
    <span class="file-info">
      <span class="file-name">{{ file.name }}</span>
      <small class="file-size">{{ bytes(file.size) }}</small>
    </span>
    <button v-if="!task || task.state === 'failed'" type="button" class="ghost" @click="go">
      {{ task?.state === 'failed' ? '重试下载' : '下载' }}
    </button>
    <span v-else-if="task.state === 'running'" class="file-progress">
      <span class="bar"><span :style="{ width: task.progress + '%' }"></span></span>{{ task.progress }}%
    </span>
    <span v-else class="file-done">已下载</span>
  </div>
</template>
