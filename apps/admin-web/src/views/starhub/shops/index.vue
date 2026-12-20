<script setup>
import { computed, onMounted, ref } from 'vue'
import { ElMessageBox, ElMessage } from 'element-plus'
import request from '@/utils/request'

const shops = ref([])
const editor = ref(null)
async function resolvePoint() {
  const current = editor.value
  const { data } = await request.post('/starhub/shops/geocode', { address: current.address })
  current.point = data.coordinates
  current.match = data.address + ' · ' + data.level
}
async function savePoint() {
  const { point, id } = editor.value
  const [lng, lat] = point.split(',').map(Number)
  if (point.split(',').length !== 2 || !lng || !lat) return ElMessage.warning('请按经度,纬度填写坐标')
  await request.post('/starhub/shops/' + id + '/location', { lng, lat })
  editor.value = null
  await load()
}
const query = ref('')
const loading = ref(false)
const failed = ref(false)
const rows = computed(() => shops.value.filter(s =>
  [s.name, s.applicant, s.id].some(value => value?.includes(query.value.trim()))))

async function load() {
  loading.value = true
  try {
    shops.value = (await request.get('/starhub/shops')).data
    failed.value = false
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}

async function toggle(row) {
  const label = row.enabled ? '暂停' : '开通'
  const confirmed = await ElMessageBox.confirm('确定为「' + row.name + '」' + label + '点单？已有订单仍可处理。', '商家管理')
    .then(() => true, () => false)
  if (!confirmed) return
  loading.value = true
  try {
    await request.post('/starhub/shops/' + row.id + '/' + !row.enabled, {})
    ElMessage.success('已' + label + '点单')
    await load()
  } finally {
    loading.value = false
  }
}
onMounted(load)
</script>

<template>
  <div class="app-container">
    <h2>商家管理</h2>
    <el-form inline @submit.prevent>
      <el-form-item><el-input v-model="query" clearable placeholder="店名、门店编号或申请人" style="width:260px" /></el-form-item>
      <el-form-item><el-button @click="load">刷新</el-button></el-form-item>
    </el-form>
    <el-alert v-if="failed" type="error" title="门店加载失败，请刷新重试" />
    <el-table v-else v-loading="loading" :data="rows" empty-text="暂无匹配门店">
      <el-table-column prop="name" label="门店" min-width="155" />
      <el-table-column prop="id" label="门店编号" min-width="145" />
      <el-table-column prop="campus" label="校区编号" />
      <el-table-column label="学生申请人"><template #default="{row}">{{ row.applicant || '—' }}</template></el-table-column>
      <el-table-column prop="products" label="已上架" />
      <el-table-column label="小程序点单"><template #default="{row}">
        {{ row.state !== 'ACTIVE' ? '门店停用' : row.enabled ? '已开通' : '未开通' }}
      </template></el-table-column>
      <el-table-column label="操作" min-width="190"><template #default="{row}">
        <el-button v-hasPermi="['starhub:shops:operate']" link type="primary"
          @click="editor = { ...row, point: row.lng ? row.lng + ',' + row.lat : '' }">{{ row.lng ? '修改位置' : '设置位置' }}</el-button>
        <el-button v-hasPermi="['starhub:shops:operate']" :disabled="row.state !== 'ACTIVE'" link type="primary" @click="toggle(row)">
          {{ row.enabled ? '暂停点单' : '开通点单' }}
        </el-button>
      </template></el-table-column>
    </el-table>
    <el-dialog :model-value="!!editor" title="设置门店位置" width="min(500px,94vw)" @close="editor=null">
      <template v-if="editor">
        <p>{{ editor.name }} · 请补全省市、学校和楼栋，仅提交门店公共地址。</p>
        <el-input v-model="editor.address" maxlength="150" placeholder="完整门店地址">
          <template #append><el-button @click="resolvePoint">高德解析</el-button></template>
        </el-input>
        <p>{{ editor.match || '也可手动录入 GCJ-02 坐标' }}</p>
        <el-input v-model="editor.point" placeholder="经度,纬度" />
      </template>
      <template #footer><el-button type="primary" @click="savePoint">核对并保存</el-button></template>
    </el-dialog>
  </div>
</template>
