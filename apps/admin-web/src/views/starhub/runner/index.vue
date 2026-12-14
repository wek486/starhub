<script setup>
import request from '@/utils/request'
import { ref, onMounted } from 'vue'
import { ElMessage } from 'element-plus'

const state = ref('PENDING')
const labels = { PENDING: '待审核', APPROVED: '已通过', REJECTED: '已驳回', SUSPENDED: '已停用' }
const rows = ref([])
const loading = ref(false)
const failure = ref('')
const current = ref(null)
const reason = ref('')
const saving = ref(false)
const base = '/starhub/runners'

async function load() {
  loading.value = true
  failure.value = ''
  rows.value = []
  try {
    rows.value = (await request.get(base, { params: { state: state.value } })).data
  } catch {
    failure.value = '申请列表加载失败，请刷新重试'
  } finally {
    loading.value = false
  }
}
function open(row) {
  current.value = row
  reason.value = ''
}
async function decide(approve) {
  if (saving.value) return
  if (!approve && !reason.value.trim()) return ElMessage.warning('驳回或停用时请填写原因')
  saving.value = true
  try {
    await request.post(base + '/' + current.value.userId + '/review', { approve, reason: reason.value.trim() })
    ElMessage.success(approve ? '已通过，该学生可以接单' : (state.value === 'PENDING' ? '已驳回申请' : '已停用接单资格'))
    current.value = null
    await load()
  } catch {
    ElMessage.error('未能确认审核结果，请刷新列表核对')
  } finally {
    saving.value = false
  }
}
const time = (iso) => new Date(iso).toLocaleString('zh-CN', { hour12: false })
onMounted(load)
</script>

<template>
  <main class="app-container">
    <h2>跑腿员审核</h2>
    <p class="hint">通过审核的学生可以在小程序跑腿大厅抢单，同时最多进行 2 单。停用后不能再接新单，手上的单不受影响。</p>
    <div class="filters">
      <el-radio-group v-model="state" :disabled="loading" @change="load">
        <el-radio-button v-for="(label, value) in labels" :key="value" :value="value">{{ label }}</el-radio-button>
      </el-radio-group>
      <el-button :loading="loading" @click="load">刷新</el-button>
    </div>
    <el-table :data="rows" v-loading="loading" :empty-text="failure || '暂无申请'">
      <el-table-column label="账号" prop="username" width="140"/>
      <el-table-column label="校区" prop="campusId" width="80"/>
      <el-table-column label="自我介绍" prop="intro" min-width="240"/>
      <el-table-column label="意见" prop="reviewReason" min-width="140"/>
      <el-table-column label="更新时间" width="170"><template #default="{row}">{{ time(row.updatedAt) }}</template></el-table-column>
      <el-table-column v-if="state !== 'REJECTED'" label="操作" fixed="right" width="100">
        <template #default="{row}">
          <el-button v-hasPermi="['starhub:runner:review']" link type="primary" @click="open(row)">{{ state === 'PENDING' ? '审核' : state === 'APPROVED' ? '停用' : '恢复' }}</el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-dialog :model-value="!!current" title="跑腿员资格" width="min(520px, 94vw)" :close-on-click-modal="false" :show-close="!saving" @close="current = null">
      <template v-if="current">
        <p><b>{{ current.username }}</b> · 校区 {{ current.campusId }}</p>
        <p class="intro">{{ current.intro }}</p>
        <el-input v-if="state !== 'SUSPENDED'" v-model="reason" type="textarea" maxlength="200" show-word-limit
          :placeholder="state === 'PENDING' ? '驳回时请说明原因，学生可修改后重新申请' : '停用原因，学生会看到'" />
        <div class="actions">
          <el-button v-if="state !== 'SUSPENDED'" type="danger" plain :disabled="saving" @click="decide(false)">{{ state === 'PENDING' ? '驳回' : '停用' }}</el-button>
          <el-button v-if="state !== 'APPROVED'" type="primary" :disabled="saving" @click="decide(true)">{{ state === 'PENDING' ? '通过' : '恢复资格' }}</el-button>
        </div>
      </template>
    </el-dialog>
  </main>
</template>
<style scoped>
.hint {color:var(--el-text-color-secondary);margin:0}
.filters,.actions {display:flex;gap:12px;flex-wrap:wrap;margin:18px 0}
.actions {justify-content:flex-end}
.intro {white-space:pre-wrap;overflow-wrap:anywhere;line-height:1.65;background:var(--el-fill-color-light);padding:12px;border-radius:6px}
</style>
