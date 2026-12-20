<script setup>
import request from '@/utils/request'
import { computed, ref, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'

const base = '/starhub/campaigns'
const rows = ref([])
const shops = ref([])
const loading = ref(false)
const saving = ref(false)
const failure = ref('')
const editing = ref(null)
const form = ref({})
const report = ref(null)
const dining = ref(null)
async function editDining(campaign) {
  const { data } = await request.get(base + '/' + campaign.id + '/dining')
  dining.value = { campaign, minimum: data.minimum / 100, discount: data.discount / 100 }
}
async function saveDining() {
  const { campaign, minimum, discount } = dining.value
  if (!Number.isFinite(minimum) || !Number.isFinite(discount) || discount > minimum)
    return ElMessage.warning('请填写门槛和减免金额，减免不能超过门槛')
  saving.value = true
  try {
    await request.post(base + '/' + campaign.id + '/dining', {
      minimum: Math.round(minimum * 100), discount: Math.round(discount * 100)
    })
    dining.value = null
    ElMessage.success(discount ? '已保存点单满减' : '已关闭点单抵扣')
  } finally { saving.value = false }
}
// V0.8: resume and rebuild first show the server's read-only preflight, then need a reason.
const recovery = ref(null)
const checkNames = {
  WARMED: '活动已预热', ADMISSION_PAUSED: '已暂停受理', NO_OPEN_CLAIMS: '没有处理中/对账中的请求',
  NO_PENDING_COMPENSATION: '没有待执行的补偿', PIPELINE_READABLE: '消息管道可读取', QUEUE_READY_ZERO: 'RabbitMQ 待投递为 0',
  QUEUE_UNACKED_ZERO: 'RabbitMQ 未确认为 0', WORKERS_IDLE: '发券消费者空闲', STREAM_DRAINED: 'Redis Stream 已转发完毕',
  KEYS_PRESENT: 'Redis 关键键完整', EPOCH_MATCH: 'Redis 与 MySQL 纪元一致', RECONCILED: '对账无阻断问题'
}
const states = { DRAFT: '草稿', READY: '已预热', LIVE: '进行中', ENDED: '已结束' }
const stateTag = { DRAFT: 'info', READY: 'warning', LIVE: 'success', ENDED: '' }

const shopName = computed(() => Object.fromEntries(shops.value.map(s => [s.id, s.name + ' · 校区 ' + s.campusId])))
function zoned(utc, zone) {
  if (!utc) return '—'
  return new Date(utc).toLocaleString('zh-CN', { timeZone: zone || 'Asia/Shanghai', hour12: false })
}
function reason(e) {
  return e?.response?.data?.message || (typeof e === 'string' ? e : '') || '操作未完成，请刷新后核对'
}

async function load() {
  loading.value = true
  failure.value = ''
  try {
    const [list, shopList] = await Promise.all([request.get(base), request.get(base + '/shops')])
    rows.value = list.data
    shops.value = shopList.data
  } catch (e) {
    failure.value = '活动列表加载失败：' + reason(e)
  } finally {
    loading.value = false
  }
}

function open(row) {
  const c = row?.campaign
  const hour = 3600 * 1000
  const start = c ? new Date(c.startAt) : new Date(Math.ceil(Date.now() / 60000) * 60000 + 10 * 60000)
  form.value = {
    shopId: c ? String(c.shopId) : shops.value[0]?.id,
    title: c?.title ?? '',
    description: c?.description ?? '',
    range: [start, c ? new Date(c.endAt) : new Date(start.getTime() + 2 * hour)],
    voucherExpiresAt: c ? new Date(c.voucherExpiresAt) : new Date(start.getTime() + 7 * 24 * hour),
    total: c?.total ?? 100,
    version: c?.version
  }
  editing.value = c ? c.id : 'new'
}

async function save() {
  const f = form.value
  if (!f.title.trim() || !f.range?.[0] || !f.range?.[1] || !f.voucherExpiresAt) return ElMessage.warning('请填写完整的活动信息')
  if (!Number.isInteger(f.total) || f.total <= 0) return ElMessage.warning('库存必须为正整数')
  const body = {
    shopId: Number(f.shopId), title: f.title.trim(), description: f.description.trim(),
    startAt: new Date(f.range[0]).toISOString(), endAt: new Date(f.range[1]).toISOString(),
    voucherExpiresAt: new Date(f.voucherExpiresAt).toISOString(), total: f.total, version: f.version
  }
  saving.value = true
  try {
    if (editing.value === 'new') await request.post(base, body)
    else await request.put(base + '/' + editing.value, body)
    ElMessage.success('草稿已保存')
    editing.value = null
    await load()
  } catch (e) {
    ElMessage.error(reason(e))
  } finally {
    saving.value = false
  }
}

const prompts = {
  warmup: ['预热活动', '预热会把库存写入 Redis 并锁定活动内容，之后不能再编辑。重复预热不会重置已分配的名额。'],
  pause: ['暂停受理', '暂停后学生的新领取会被拒绝，已受理的请求继续发券。'],
  resume: ['恢复受理', '仅在 Redis 关键键完整、纪元一致且对账没有阻断问题时可以恢复。'],
  rebuild: ['安全恢复', '按 MySQL 已发券记录重建 Redis 余量和持有人，并提升纪元，重建前的迟到消息不会再发券。重建后保持暂停，需对账通过后再恢复。']
}
async function command(row, name) {
  if (name === 'resume' || name === 'rebuild') return openRecovery(row, name)
  const [title, text] = prompts[name]
  try {
    await ElMessageBox.confirm(text, title + '：' + row.campaign.title, { type: 'warning' })
  } catch {
    return
  }
  saving.value = true
  try {
    await request.post(base + '/' + row.campaign.id + '/' + name)
    ElMessage.success(title + '已完成')
    await load()
  } catch (e) {
    ElMessage.error(reason(e))
  } finally {
    saving.value = false
  }
}

async function openRecovery(row, op) {
  recovery.value = { row, op, title: prompts[op][0], text: prompts[op][1], result: null, reason: '', loading: true }
  await preflight()
}
async function preflight() {
  const r = recovery.value
  r.loading = true
  try {
    r.result = (await request.get(base + '/' + r.row.campaign.id + '/preflight', { params: { op: r.op } })).data
  } catch (e) {
    r.result = null
    ElMessage.error(reason(e))
  } finally {
    r.loading = false
  }
}
const reasonOk = computed(() => {
  const n = recovery.value?.reason?.trim().length ?? 0
  return n >= 2 && n <= 200
})
async function recover() {
  const r = recovery.value
  saving.value = true
  try {
    await request.post(base + '/' + r.row.campaign.id + '/' + r.op, { reason: r.reason.trim() })
    ElMessage.success(r.title + '已完成')
    recovery.value = null
    await load()
  } catch (e) {
    // The server re-checks under its lock; a changed situation is refused with the failing check.
    ElMessage.error(reason(e))
    await preflight()
  } finally {
    saving.value = false
  }
}

async function diagnose(row) {
  try {
    report.value = (await request.get(base + '/' + row.campaign.id + '/diagnostics')).data
  } catch (e) {
    ElMessage.error(reason(e))
  }
}
onMounted(load)
</script>

<template>
  <main class="app-container">
    <h2>限量活动</h2>
    <div class="filters">
      <el-button type="primary" v-hasPermi="['starhub:campaign:edit']" :disabled="loading || !shops.length" @click="open()">新建活动</el-button>
      <el-button :loading="loading" @click="load">刷新</el-button>
    </div>
    <el-table :data="rows" v-loading="loading" :empty-text="failure || '暂无活动'">
      <el-table-column label="编号" width="130"><template #default="{row}">{{ row.campaign.id }}</template></el-table-column>
      <el-table-column label="标题" min-width="180"><template #default="{row}">{{ row.campaign.title }}<br><small>{{ row.campaign.shopName }} · 校区 {{ row.campaign.campusId }}</small></template></el-table-column>
      <el-table-column label="时间（校区时区）" min-width="210">
        <template #default="{row}">{{ zoned(row.campaign.startAt, row.campaign.timezone) }}<br>{{ zoned(row.campaign.endAt, row.campaign.timezone) }}</template>
      </el-table-column>
      <el-table-column label="状态" width="120">
        <template #default="{row}">
          <el-tag :type="stateTag[row.campaign.state]">{{ states[row.campaign.state] }}</el-tag>
          <el-tag v-if="row.campaign.pausedReason" type="danger">暂停</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="库存（MySQL / Redis）" width="170">
        <template #default="{row}">{{ row.campaign.remaining }} / {{ row.redisStock ?? '未预热' }} <small>共 {{ row.campaign.total }}</small></template>
      </el-table-column>
      <el-table-column label="操作" fixed="right" width="260">
        <template #default="{row}">
          <el-button v-if="row.campaign.state === 'DRAFT'" link type="primary" v-hasPermi="['starhub:campaign:edit']" :disabled="saving" @click="open(row)">编辑</el-button>
          <el-button v-if="['DRAFT','READY','LIVE'].includes(row.campaign.state)" link type="primary" v-hasPermi="['starhub:campaign:warmup']" :disabled="saving" @click="command(row,'warmup')">预热</el-button>
          <template v-if="row.campaign.warmedAt">
            <el-button v-if="!row.campaign.pausedReason" link type="warning" v-hasPermi="['starhub:campaign:warmup']" :disabled="saving" @click="command(row,'pause')">暂停</el-button>
            <el-button v-else link type="success" v-hasPermi="['starhub:campaign:warmup']" :disabled="saving" @click="command(row,'resume')">恢复</el-button>
            <el-button v-if="row.campaign.pausedReason" link type="danger" v-hasPermi="['starhub:campaign:warmup']" :disabled="saving" @click="command(row,'rebuild')">安全恢复</el-button>
          </template>
          <el-button link @click="diagnose(row)">诊断</el-button>
          <el-button link type="primary" v-hasPermi="['starhub:campaign:edit']" @click="editDining(row.campaign)">点单满减</el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-dialog :model-value="!!dining" title="点单满减" width="min(480px,94vw)" @close="dining = null">
      <template v-if="dining">
        <p>{{ dining.campaign.shopName }} · {{ dining.campaign.title }}</p>
        <el-form label-width="110px">
          <el-form-item label="满（元）"><el-input-number v-model="dining.minimum" :min="0" :max="100000" :precision="2" /></el-form-item>
          <el-form-item label="减（元）"><el-input-number v-model="dining.discount" :min="0" :max="100000" :precision="2" /></el-form-item>
        </el-form>
        <p>减免填 0 可关闭点单抵扣。变更适用于后续下单，已下单金额保持不变。</p>
      </template>
      <template #footer><el-button type="primary" :loading="saving" @click="saveDining">保存</el-button></template>
    </el-dialog>

    <el-dialog :model-value="!!editing" :title="editing === 'new' ? '新建活动草稿' : '编辑活动草稿'" width="min(620px, 94vw)" :close-on-click-modal="false" @close="editing = null">
      <el-form label-width="96px" @submit.prevent>
        <el-form-item label="门店"><el-select v-model="form.shopId"><el-option v-for="s in shops" :key="s.id" :value="s.id" :label="shopName[s.id]" /></el-select></el-form-item>
        <el-form-item label="标题"><el-input v-model="form.title" maxlength="60" show-word-limit /></el-form-item>
        <el-form-item label="说明"><el-input v-model="form.description" type="textarea" maxlength="300" show-word-limit /></el-form-item>
        <el-form-item label="活动时间"><el-date-picker v-model="form.range" type="datetimerange" start-placeholder="开始" end-placeholder="结束" /></el-form-item>
        <el-form-item label="券有效期至"><el-date-picker v-model="form.voucherExpiresAt" type="datetime" /></el-form-item>
        <el-form-item label="库存"><el-input-number v-model="form.total" :min="1" :max="100000" :step="1" step-strictly /></el-form-item>
        <p class="hint">时间按浏览器本地时区选择，以 UTC 保存，学生端按门店校区时区展示。</p>
      </el-form>
      <template #footer>
        <el-button :disabled="saving" @click="editing = null">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存草稿</el-button>
      </template>
    </el-dialog>

    <el-dialog :model-value="!!recovery" :title="recovery ? recovery.title + '：' + recovery.row.campaign.title : ''" width="min(680px, 94vw)" :close-on-click-modal="false" @close="recovery = null">
      <template v-if="recovery">
        <p class="hint">{{ recovery.text }}</p>
        <el-table :data="recovery.result?.checks || []" v-loading="recovery.loading" size="small" empty-text="检查结果不可用">
          <el-table-column label="检查项" min-width="190"><template #default="{row}">{{ checkNames[row.name] || row.name }}</template></el-table-column>
          <el-table-column label="结果" width="80"><template #default="{row}"><el-tag :type="row.ok ? 'success' : 'danger'">{{ row.ok ? '通过' : '未通过' }}</el-tag></template></el-table-column>
          <el-table-column label="详情" prop="detail" min-width="220" />
        </el-table>
        <ul v-if="recovery.result?.problems?.length" class="hint">
          <li v-for="p in recovery.result.problems" :key="p.code">{{ p.severity }} {{ p.code }}：{{ p.message }}</li>
        </ul>
        <el-alert v-if="recovery.result && !recovery.result.allowed" type="error" :closable="false" title="检查未全部通过，暂不能执行。请先处理“对账与异常”中的问题后重新检查。" />
        <el-input v-model="recovery.reason" class="reason" type="textarea" maxlength="200" show-word-limit placeholder="操作原因（2～200 字，写入操作日志）" />
      </template>
      <template #footer>
        <el-button :disabled="saving" @click="recovery = null">取消</el-button>
        <el-button :loading="recovery?.loading" @click="preflight">重新检查</el-button>
        <el-button type="danger" :loading="saving" :disabled="!recovery?.result?.allowed || !reasonOk" @click="recover">{{ recovery?.title }}</el-button>
      </template>
    </el-dialog>

    <el-dialog :model-value="!!report" title="活动诊断" width="min(720px, 94vw)" @close="report = null">
      <template v-if="report">
        <el-alert v-if="report.problems.length" type="error" :closable="false" :title="'发现问题：' + report.problems.join('、')" />
        <el-alert v-else type="success" :closable="false" title="未发现问题" />
        <el-descriptions :column="2" border title="MySQL">
          <el-descriptions-item v-for="(v,k) in report.mysql" :key="k" :label="k">{{ v }}</el-descriptions-item>
          <el-descriptions-item label="remaining">{{ report.campaign.remaining }}</el-descriptions-item>
          <el-descriptions-item label="queueBacklog">{{ report.queueBacklog }}</el-descriptions-item>
        </el-descriptions>
        <el-descriptions :column="2" border title="Redis">
          <el-descriptions-item v-for="(v,k) in report.redis" :key="k" :label="k">{{ v ?? '—' }}</el-descriptions-item>
        </el-descriptions>
        <ol class="hint"><li v-for="step in report.recovery" :key="step">{{ step }}</li></ol>
      </template>
    </el-dialog>
  </main>
</template>
<style scoped>
.filters {display:flex;gap:12px;flex-wrap:wrap;margin:18px 0}
.hint {color:var(--el-text-color-secondary);font-size:13px;line-height:1.7}
.el-descriptions {margin-top:16px}
.el-tag + .el-tag {margin-left:6px}
.reason {margin-top:16px}
</style>
