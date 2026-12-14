<script setup>
import request from '@/utils/request'
import { ref, onMounted } from 'vue'
import { ElMessage } from 'element-plus'

const filter = ref('hidden')
const filters = { hidden: '已隐藏', reported: '被举报（仍可见）' }
const kinds = { POST: '帖子', LOST: '寻物', FOUND: '招领' }
const rows = ref([])
const loading = ref(false)
const failure = ref('')
const current = ref(null)
const reason = ref('')
const saving = ref(false)
const base = '/starhub/posts'

async function load() {
  loading.value = true
  failure.value = ''
  rows.value = []
  try {
    rows.value = (await request.get(base, { params: { filter: filter.value } })).data
  } catch {
    failure.value = '内容列表加载失败，请刷新重试'
  } finally {
    loading.value = false
  }
}
function open(row) {
  current.value = row
  reason.value = ''
}
async function decide(action) {
  if (saving.value) return
  if (!reason.value.trim()) return ElMessage.warning('请填写处理原因，会写入审核记录')
  saving.value = true
  try {
    await request.post(base + '/' + current.value.id + '/moderate', { action, reason: reason.value.trim() })
    ElMessage.success(action === 'HIDE' ? '已隐藏，作者会看到原因' : '已恢复显示，举报计数清零')
    current.value = null
    await load()
  } catch {
    ElMessage.error('未能确认处理结果，请刷新列表核对')
  } finally {
    saving.value = false
  }
}
const time = (iso) => new Date(iso).toLocaleString('zh-CN', { hour12: false })
onMounted(load)
</script>

<template>
  <main class="app-container">
    <h2>社区内容审核</h2>
    <p class="hint">同一帖子被 3 位同学举报后会自动隐藏，等待这里核实。恢复会清零举报计数；每次处理都会留下审核记录。</p>
    <div class="filters">
      <el-radio-group v-model="filter" :disabled="loading" @change="load">
        <el-radio-button v-for="(label, value) in filters" :key="value" :value="value">{{ label }}</el-radio-button>
      </el-radio-group>
      <el-button :loading="loading" @click="load">刷新</el-button>
    </div>
    <el-table :data="rows" v-loading="loading" :empty-text="failure || '暂无待处理内容'">
      <el-table-column label="类型" width="70"><template #default="{row}">{{ kinds[row.kind] }}</template></el-table-column>
      <el-table-column label="标题" prop="title" min-width="180"/>
      <el-table-column label="作者" prop="authorName" width="120"/>
      <el-table-column label="校区" prop="campusId" width="70"/>
      <el-table-column label="举报" prop="reportCount" width="70"/>
      <el-table-column label="隐藏原因" prop="hiddenReason" min-width="160"/>
      <el-table-column label="更新时间" width="170"><template #default="{row}">{{ time(row.updatedAt) }}</template></el-table-column>
      <el-table-column label="操作" fixed="right" width="90">
        <template #default="{row}">
          <el-button v-hasPermi="['starhub:post:moderate']" link type="primary" @click="open(row)">处理</el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-dialog :model-value="!!current" title="处理社区内容" width="min(560px, 94vw)" :close-on-click-modal="false" :show-close="!saving" @close="current = null">
      <template v-if="current">
        <p><b>{{ current.title }}</b> · {{ kinds[current.kind] }} · {{ current.authorName }}</p>
        <p class="body">{{ current.body }}</p>
        <el-input v-model="reason" type="textarea" maxlength="200" show-word-limit placeholder="处理原因：隐藏时作者会看到，恢复时写明核实结论" />
        <div class="actions">
          <el-button v-if="current.state !== 'HIDDEN'" type="danger" plain :disabled="saving" @click="decide('HIDE')">隐藏</el-button>
          <el-button v-else type="primary" :disabled="saving" @click="decide('RESTORE')">恢复显示</el-button>
        </div>
      </template>
    </el-dialog>
  </main>
</template>
<style scoped>
.hint {color:var(--el-text-color-secondary);margin:0}
.filters,.actions {display:flex;gap:12px;flex-wrap:wrap;margin:18px 0}
.actions {justify-content:flex-end}
.body {white-space:pre-wrap;overflow-wrap:anywhere;line-height:1.65;background:var(--el-fill-color-light);padding:12px;border-radius:6px}
</style>
