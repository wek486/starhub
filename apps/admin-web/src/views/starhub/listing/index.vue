<script setup>
import request from '@/utils/request'
import { ref, onMounted, onUnmounted } from 'vue'
import { ElMessage } from 'element-plus'

const status = ref('PENDING')
const labels = { PENDING: '待审核', REJECTED: '已驳回', ON_SALE: '已上架' }
const rows = ref([])
const current = ref(null)
const reason = ref('')
const loading = ref(false)
const saving = ref(false)
const photos = ref([])
const photoError = ref(false)
const failure = ref('')
const base = '/starhub/listings'
let generation = 0

async function load() {
  loading.value = true
  failure.value = ''
  rows.value = []
  try {
    const result = await request.get(base, { params: { status: status.value } })
    rows.value = result.data
  } catch {
    failure.value = '审核列表加载失败，请刷新重试'
  } finally {
    loading.value = false
  }
}
function close() {
  generation++
  photos.value.forEach(url => URL.revokeObjectURL(url))
  photos.value = []
  current.value = null
}
async function inspect(item) {
  close()
  const ticket = generation
  current.value = item
  reason.value = ''
  photoError.value = false
  for (const image of item.images || []) {
    try {
      const blob = await request.get(base + '/media/' + image.id, { responseType: 'blob' })
      if (ticket !== generation) return
      if (!blob.type.startsWith('image/')) throw Error()
      photos.value.push(URL.createObjectURL(blob))
    } catch {
      if (ticket === generation) photoError.value = true
      return
    }
  }
}
async function decide(decision) {
  if (saving.value) return
  if (decision === 'REJECT' && !reason.value.trim()) return ElMessage.warning('请先填写驳回原因')
  saving.value = true
  try {
    const item = current.value
    await request.post(base + '/' + item.id + '/review', {
      decision, version: item.version, reason: decision === 'REJECT' ? reason.value.trim() : ''
    })
    ElMessage.success(decision === 'APPROVE' ? '商品已上架' : '已将驳回原因发送给卖家')
    close()
    await load()
  } catch {
    ElMessage.error('未能确认审核结果，请关闭窗口并刷新列表核对')
  } finally {
    saving.value = false
  }
}
onMounted(load)
onUnmounted(close)
</script>

<template>
  <main class="app-container">
    <h2>商品审核</h2>
    <div class="filters">
      <el-radio-group v-model="status" :disabled="loading" @change="load">
        <el-radio-button v-for="(label, value) in labels" :key="value" :value="value">{{ label }}</el-radio-button>
      </el-radio-group>
      <el-button :loading="loading" @click="load">刷新</el-button>
    </div>
    <el-table :data="rows" v-loading="loading" :empty-text="failure || '暂无商品'">
      <el-table-column label="编号" prop="id" width="95"/>
      <el-table-column label="标题" prop="title" min-width="200"/>
      <el-table-column label="分类" prop="categoryName"/>
      <el-table-column label="价格"><template #default="{row}">¥ {{ (row.priceCent/100).toFixed(2) }}</template></el-table-column>
      <el-table-column label="操作" fixed="right" width="110">
        <template #default="{row}"><el-button link type="primary" @click="inspect(row)">查看详情</el-button></template>
      </el-table-column>
    </el-table>
    <el-dialog :model-value="!!current" title="商品详情" width="min(640px, 94vw)" :close-on-click-modal="false" :show-close="!saving" :close-on-press-escape="!saving" @close="close">
      <template v-if="current">
        <h3>{{ current.title }} · ¥ {{ (current.priceCent/100).toFixed(2) }}</h3>
        <p>{{ current.description }}</p>
        <div class="images">
          <el-image v-for="(src,i) in photos" :key="src" :src="src" fit="contain" :preview-src-list="photos" :initial-index="i" preview-teleported/>
        </div>
        <p v-if="photoError" role="alert">图片读取失败，请关闭后重试。</p>
        <p v-else-if="!current.images?.length">此记录无图片</p>
        <p v-if="current.reason">驳回原因：{{ current.reason }}</p>
        <div v-if="status==='PENDING'" v-hasPermi="['starhub:listing:review']">
          <el-input v-model="reason" type="textarea" maxlength="200" show-word-limit placeholder="驳回时请说明需要卖家修改的内容" />
          <div class="actions">
            <el-button type="danger" plain :disabled="saving" @click="decide('REJECT')">驳回</el-button>
            <el-button type="primary" :disabled="!photos.length || photos.length!==current.images.length || saving" @click="decide('APPROVE')">通过并上架</el-button>
          </div>
        </div>
      </template>
    </el-dialog>
  </main>
</template>
<style scoped>
.filters,.images,.actions {display:flex;gap:12px;flex-wrap:wrap;margin:18px 0}
.actions {justify-content:flex-end}
.el-image {width:150px;height:130px;background:var(--el-fill-color-light)}
h3,p {overflow-wrap:anywhere;white-space:pre-wrap;line-height:1.65}
</style>
