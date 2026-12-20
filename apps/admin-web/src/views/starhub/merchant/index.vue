<script setup>
import request from '@/utils/request'
import { ref, onMounted } from 'vue'
import { ElMessage } from 'element-plus'

const state = ref('PENDING')
const labels = { PENDING: '待审核', APPROVED: '已开通', REJECTED: '已驳回', WITHDRAWN: '已撤回' }
const categories = { FOOD: '餐饮', DRINK: '饮品', PRINT: '打印复印', STATIONERY: '文具', SERVICE: '生活服务', OTHER: '其他' }
const rows = ref([])
const loading = ref(false)
const failure = ref('')
const current = ref(null)
const reason = ref('')
const saving = ref(false)
const base = '/starhub/merchant-applications'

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
  if (!approve && !reason.value.trim()) return ElMessage.warning('驳回时请填写原因，申请人会看到')
  saving.value = true
  try {
    const done = (await request.post(base + '/' + current.value.id + '/review', { approve, reason: reason.value.trim() })).data
    ElMessage.success(approve ? `已开通门店（编号 ${done.shopId}），申请人成为店长` : '已驳回申请')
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
    <h2>学生开店管理</h2>
    <p>审核通过后，申请人获得店长权限。请在商家管理中单独开通点单。</p>
    <p class="hint">通过后立即开通门店，申请人成为店长，可以在网页端“商家工作台”邀请店员、查看核销流水和报表、起草活动。活动仍需在“限量活动”里预热后才会上线。</p>
    <div class="filters">
      <el-radio-group v-model="state" :disabled="loading" @change="load">
        <el-radio-button v-for="(label, value) in labels" :key="value" :value="value">{{ label }}</el-radio-button>
      </el-radio-group>
      <el-button :loading="loading" @click="load">刷新</el-button>
    </div>
    <el-table :data="rows" v-loading="loading" :empty-text="failure || '暂无申请'">
      <el-table-column label="店名" prop="shopName" min-width="140"/>
      <el-table-column label="类别" width="100"><template #default="{row}">{{ categories[row.category] }}</template></el-table-column>
      <el-table-column label="申请人" prop="username" width="120"/>
      <el-table-column label="校区" prop="campusId" width="70"/>
      <el-table-column label="地址" prop="address" min-width="160"/>
      <el-table-column v-if="state !== 'PENDING'" label="意见" prop="reviewReason" min-width="140"/>
      <el-table-column v-if="state === 'APPROVED'" label="门店编号" prop="shopId" width="140"/>
      <el-table-column label="提交时间" width="170"><template #default="{row}">{{ time(row.createdAt) }}</template></el-table-column>
      <el-table-column v-if="state === 'PENDING'" label="操作" fixed="right" width="90">
        <template #default="{row}">
          <el-button v-hasPermi="['starhub:merchant:review']" link type="primary" @click="open(row)">审核</el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-dialog :model-value="!!current" title="入驻申请" width="min(560px, 94vw)" :close-on-click-modal="false" :show-close="!saving" @close="current = null">
      <template v-if="current">
        <p><b>{{ current.shopName }}</b> · {{ categories[current.category] }} · {{ current.username }} · 校区 {{ current.campusId }}</p>
        <p>{{ current.address }}</p>
        <p class="intro">{{ current.intro }}</p>
        <el-input v-model="reason" type="textarea" maxlength="200" show-word-limit placeholder="驳回时请说明原因，申请人修改后可以重新申请；通过时可留空" />
        <div class="actions">
          <el-button type="danger" plain :disabled="saving" @click="decide(false)">驳回</el-button>
          <el-button type="primary" :disabled="saving" @click="decide(true)">通过并开通门店</el-button>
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
