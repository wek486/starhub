<script setup>
import request from '@/utils/request'
import { checkPermi } from '@/utils/permission'
import { computed, ref, onMounted, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'

// V0.8 Redis/MySQL reconciliation. Reading is always safe; every handling action works on one request,
// asks for a reason, re-checks the state on the server and is written to the ops log. There is no
// bulk action and no "clear Redis" button.
const base = '/starhub/reconcile'
const campaigns = ref([])
const campaignId = ref('')
const tab = ref('report')
const report = ref(null)
const runs = ref([])
const anomalies = ref([])
const compensations = ref([])
const compState = ref('')
const ops = ref([])
const opsRequest = ref('')
const loading = ref(false)
const busy = ref('')
const canHandle = computed(() => checkPermi(['starhub:reconcile:handle']))

const severityTag = { BLOCKING: 'danger', ERROR: 'danger', WARN: 'warning', INFO: 'info' }
const dispositionText = { SAFE_RETRY: '可安全重试', DEFERRED: '暂缓', MANUAL: '需人工核实' }
const dispositionTag = { SAFE_RETRY: 'success', DEFERRED: 'info', MANUAL: 'warning' }
const categoryText = {
  RETRY_EXHAUSTED: '发券重试用尽', COMPENSATION_PENDING: '待补偿', NEEDS_VERIFY: '补偿待核实', HELD: '已暂缓核实',
  STALE_EPOCH: '重建前的旧请求', ORPHAN: 'Redis 有占位、MySQL 无记录'
}
const actionText = { RETRY: '重试', RETURN: '核实后退还名额', CLOSE: '关闭（不退还）', HOLD: '暂缓' }
const actionHelp = {
  RETRY: '按原 requestId 重新执行：已发券则直接确认，不会重复发券。',
  RETURN: '确认学生没有拿到券且 MySQL 已退回名额后，再把 Redis 名额退还。服务端会再次核对，退还会造成超卖时拒绝。',
  CLOSE: '关闭这笔请求并释放 Redis 映射，不退还名额（用于无法确认或 Redis 已重建的情况）。',
  HOLD: '先挂起，暂不处理，保留在异常列表中。'
}
const labels = {
  total: '总量', remaining: 'MySQL 剩余', issued: '已发券', available: '可用', redeemed: '已核销',
  expiredUnredeemed: '过期未核销', redemptionRecords: '核销记录', distinctHolders: '持券人数', epoch: '纪元',
  stock: 'Redis 余量', holders: 'Redis 持有人', released: '已释放未退还', paused: '暂停标记', metaPresent: '元数据存在',
  stockPresent: '余量键存在', lostInRecovery: '恢复时丢失', internalOk: 'Redis 内部守恒'
}
const diffText = {
  mysqlRemainingMinusRedisStock: '差额（MySQL 剩余 − Redis 余量）', inFlight: '处理中', orphan: '孤儿占位',
  pendingCompensation: '待补偿', needsVerify: '待核实/暂缓', reconciling: '对账中', staleMapping: '过期映射',
  releasedWithoutReturn: '已释放未退还', dbOnlyHolders: '仅 MySQL 有的持券人', unexplained: '无法解释'
}

const current = computed(() => campaigns.value.find(c => c.campaign.id === campaignId.value)?.campaign)
const zone = computed(() => current.value?.timezone || 'Asia/Shanghai')
function zoned(utc) {
  if (!utc) return '—'
  return new Date(utc).toLocaleString('zh-CN', { timeZone: zone.value, hour12: false })
}
function reason(e) {
  return e?.response?.data?.message || (typeof e === 'string' ? e : e?.message) || '操作未完成，请刷新后核对'
}
const value = v => (v === null || v === undefined ? '—' : typeof v === 'object' ? JSON.stringify(v) : String(v))

async function loadCampaigns() {
  try {
    campaigns.value = (await request.get(base + '/campaigns')).data.filter(r => r.campaign.warmedAt)
    if (!campaigns.value.some(r => r.campaign.id === campaignId.value)) campaignId.value = campaigns.value[0]?.campaign.id ?? ''
  } catch (e) {
    ElMessage.error('活动列表加载失败：' + reason(e))
  }
}

async function loadTab() {
  if (!campaignId.value) return
  loading.value = true
  const id = campaignId.value
  try {
    if (tab.value === 'report') runs.value = (await request.get(`${base}/campaigns/${id}/runs`, { params: { limit: 20 } })).data
    else if (tab.value === 'anomalies') anomalies.value = (await request.get(`${base}/campaigns/${id}/anomalies`)).data
    else if (tab.value === 'compensations')
      compensations.value = (await request.get(`${base}/campaigns/${id}/compensations`, { params: { state: compState.value || undefined } })).data
    else ops.value = (await request.get(base + '/ops', { params: { campaignId: id, requestId: opsRequest.value.trim() || undefined, limit: 100 } })).data
  } catch (e) {
    ElMessage.error(reason(e))
  } finally {
    loading.value = false
  }
}

async function run() {
  busy.value = 'run'
  try {
    report.value = (await request.post(`${base}/campaigns/${campaignId.value}/run`)).data
    tab.value = 'report'
    await loadTab()
  } catch (e) {
    ElMessage.error(reason(e))
  } finally {
    busy.value = ''
  }
}

async function act(row, action) {
  let input
  try {
    input = await ElMessageBox.prompt(actionHelp[action], `${actionText[action]}：${row.requestId}`, {
      type: action === 'RETRY' || action === 'HOLD' ? 'info' : 'warning',
      inputPlaceholder: '操作原因（2～200 字，会写入操作日志）',
      inputValidator: v => (v && v.trim().length >= 2 && v.trim().length <= 200) || '请填写 2～200 字的原因',
      confirmButtonText: actionText[action]
    })
  } catch {
    return
  }
  busy.value = row.requestId
  try {
    const out = (await request.post(base + '/act', { campaignId: campaignId.value, requestId: row.requestId, action, reason: input.value.trim() })).data
    ElMessage.success(`${out.result}（${out.before} → ${out.after}）`)
  } catch (e) {
    ElMessage.error(reason(e))
  } finally {
    busy.value = ''
    await loadTab()
  }
}

watch([campaignId, tab], () => {
  if (tab.value === 'report') report.value = runs.value.length && report.value?.campaign?.id === campaignId.value ? report.value : null
  loadTab()
})
onMounted(async () => {
  await loadCampaigns()
  await loadTab()
})
</script>

<template>
  <main class="app-container">
    <h2>对账与异常</h2>
    <div class="filters">
      <el-select v-model="campaignId" placeholder="选择已预热的活动" style="width: 320px" :disabled="!campaigns.length">
        <el-option v-for="r in campaigns" :key="r.campaign.id" :value="r.campaign.id" :label="r.campaign.id + ' · ' + r.campaign.title" />
      </el-select>
      <el-button type="primary" :loading="busy === 'run'" :disabled="!campaignId" @click="run">立即对账（只读）</el-button>
      <el-button :loading="loading" :disabled="!campaignId" @click="loadCampaigns().then(loadTab)">刷新</el-button>
    </div>
    <p class="hint">对账只读取 MySQL、Redis 与消息管道，不修改数据。后台每分钟自动对账，结果异常时写入历史；处置操作逐条执行，每次都要填写原因并写入操作日志。</p>

    <el-tabs v-model="tab">
      <el-tab-pane label="对账结果" name="report">
        <template v-if="report">
          <el-alert v-if="!report.ok" type="error" :closable="false" :title="'发现 ' + report.problems.length + ' 个问题，采样于 ' + zoned(report.sampledAt)" />
          <el-alert v-else type="success" :closable="false" :title="'一致，采样于 ' + zoned(report.sampledAt)" />
          <ul class="problems">
            <li v-for="p in report.problems" :key="p.code"><el-tag :type="severityTag[p.severity]">{{ p.severity }}</el-tag> <b>{{ p.code }}</b> {{ p.message }}</li>
          </ul>
          <div class="grid">
            <el-descriptions :column="2" border title="MySQL">
              <template v-for="(v, k) in report.mysql" :key="k">
                <el-descriptions-item v-if="typeof v !== 'object' || v === null" :label="labels[k] || k">{{ value(v) }}</el-descriptions-item>
              </template>
              <el-descriptions-item label="领取请求">{{ value(report.mysql.claims) }}</el-descriptions-item>
              <el-descriptions-item label="补偿">{{ value(report.mysql.compensation) }}</el-descriptions-item>
            </el-descriptions>
            <el-descriptions :column="2" border title="Redis">
              <el-descriptions-item v-for="(v, k) in report.redis" :key="k" :label="labels[k] || k">{{ value(v) }}</el-descriptions-item>
            </el-descriptions>
          </div>
          <el-descriptions :column="2" border title="差额拆解" class="block">
            <el-descriptions-item v-for="(v, k) in report.difference" :key="k" :label="diffText[k] || k">{{ value(v) }}</el-descriptions-item>
          </el-descriptions>
          <el-descriptions :column="2" border title="消息管道" class="block">
            <el-descriptions-item v-for="(v, k) in report.pipeline" :key="k" :label="k">{{ value(v) }}</el-descriptions-item>
          </el-descriptions>
          <ul class="hint"><li v-for="n in report.notes" :key="n">{{ n }}</li></ul>
        </template>
        <el-empty v-else description="点击“立即对账”查看当前结果；下方为历史记录" :image-size="60" />
        <h3>历史</h3>
        <el-table :data="runs" v-loading="loading" empty-text="暂无记录" size="small">
          <el-table-column label="时间" min-width="160"><template #default="{ row }">{{ zoned(row.sampledAt) }}</template></el-table-column>
          <el-table-column label="触发" prop="trigger" width="100" />
          <el-table-column label="结果" width="90"><template #default="{ row }"><el-tag :type="row.ok ? 'success' : 'danger'">{{ row.ok ? '一致' : '异常' }}</el-tag></template></el-table-column>
          <el-table-column label="问题" prop="problems" min-width="240" />
          <el-table-column label="操作" width="90"><template #default="{ row }"><el-button link type="primary" @click="report = row.report">查看</el-button></template></el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="异常请求" name="anomalies">
        <el-table :data="anomalies" v-loading="loading" empty-text="没有需要处理的请求" size="small">
          <el-table-column label="类别" min-width="150"><template #default="{ row }">{{ categoryText[row.category] || row.category }}</template></el-table-column>
          <el-table-column label="处置建议" width="110"><template #default="{ row }"><el-tag :type="dispositionTag[row.disposition]">{{ dispositionText[row.disposition] }}</el-tag></template></el-table-column>
          <el-table-column label="请求" prop="requestId" min-width="250" />
          <el-table-column label="用户" prop="userId" width="80" />
          <el-table-column label="状态" min-width="150"><template #default="{ row }">{{ row.claimState }} {{ row.reason }}<br><small>{{ row.compensation }}</small></template></el-table-column>
          <el-table-column label="开始于" min-width="150"><template #default="{ row }">{{ zoned(row.since) }}</template></el-table-column>
          <el-table-column label="说明" prop="hint" min-width="260" />
          <el-table-column label="处置" fixed="right" width="230">
            <template #default="{ row }">
              <template v-if="canHandle">
                <el-button v-for="a in row.actions" :key="a" link :type="a === 'RETRY' ? 'primary' : a === 'HOLD' ? 'info' : 'warning'" :disabled="!!busy" :loading="busy === row.requestId" @click="act(row, a)">{{ actionText[a] }}</el-button>
              </template>
              <span v-else class="hint">只读</span>
              <el-button link @click="opsRequest = row.requestId; tab = 'ops'">日志</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="补偿记录" name="compensations">
        <div class="filters">
          <el-select v-model="compState" clearable placeholder="全部状态" style="width: 180px" @change="loadTab">
            <el-option v-for="s in ['PENDING', 'VERIFY', 'HELD', 'DONE', 'RESOLVED']" :key="s" :value="s" :label="s" />
          </el-select>
        </div>
        <el-table :data="compensations" v-loading="loading" empty-text="暂无补偿记录" size="small">
          <el-table-column label="请求" prop="requestId" min-width="250" />
          <el-table-column label="用户" prop="userId" width="80" />
          <el-table-column label="状态" prop="state" width="100" />
          <el-table-column label="原因" prop="reason" min-width="140" />
          <el-table-column label="尝试" prop="attempts" width="70" />
          <el-table-column label="备注" prop="note" min-width="200" />
          <el-table-column label="更新于" min-width="150"><template #default="{ row }">{{ zoned(row.updatedAt) }}</template></el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="操作日志" name="ops">
        <div class="filters">
          <el-input v-model="opsRequest" clearable placeholder="按 requestId 筛选" style="width: 320px" @change="loadTab" />
          <el-button @click="loadTab">查询</el-button>
        </div>
        <el-table :data="ops" v-loading="loading" empty-text="暂无操作" size="small">
          <el-table-column label="时间" min-width="150"><template #default="{ row }">{{ zoned(row.createdAt) }}</template></el-table-column>
          <el-table-column label="动作" prop="action" width="100" />
          <el-table-column label="操作人" prop="operatorId" width="80" />
          <el-table-column label="请求" prop="requestId" min-width="230" />
          <el-table-column label="原因" prop="reason" min-width="160" />
          <el-table-column label="变化" min-width="200"><template #default="{ row }">{{ row.beforeState }} → {{ row.afterState }}</template></el-table-column>
          <el-table-column label="结果" prop="result" min-width="180" />
          <el-table-column label="追踪号" prop="traceId" min-width="120" />
        </el-table>
      </el-tab-pane>
    </el-tabs>
  </main>
</template>
<style scoped>
.filters {display:flex;gap:12px;flex-wrap:wrap;margin:14px 0}
.hint {color:var(--el-text-color-secondary);font-size:13px;line-height:1.7}
.problems {padding-left:0;list-style:none;line-height:2}
.grid {display:grid;grid-template-columns:repeat(auto-fit,minmax(360px,1fr));gap:16px}
.block {margin-top:16px}
h3 {margin:22px 0 8px;font-size:16px}
</style>
