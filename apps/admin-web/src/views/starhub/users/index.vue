<script setup>
import request from '@/utils/request'
import { ref, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { checkPermi } from '@/utils/permission'

// V0.24 student accounts. Core keeps the state machine, the audit trail and the student's notices.
const base = '/starhub/users'
const states = { ACTIVE: '正常', DISABLED: '已停用', DELETED: '已注销', DELETING: '注销冷静期' }
const methods = { PASSWORD: '账号密码', WECHAT: '微信', QR: '扫码' }
const reasons = { BAD_PASSWORD: '密码错误', WRONG_CAMPUS: '校区不符', DISABLED: '账号已停用' }
const risks = { NEW_DEVICE: '新设备', UNUSUAL: '异常登录' }
const actions = {
  disable: { text: '停用账号', help: '停用后立即退出所有设备，学生无法登录，可随时恢复。', type: 'warning' },
  enable: { text: '恢复账号', help: '恢复后学生可以重新登录。', type: 'info' },
  'sign-out': { text: '强制下线', help: '让该账号在所有设备退出登录，不影响账号状态。', type: 'warning' },
  'reset-profile': { text: '重置资料', help: '清空昵称、头像和个人简介，学生会收到通知。', type: 'warning' },
  'unbind-wechat': { text: '解绑微信', help: '解绑后该微信不能再登录此账号。没有密码也没有验证邮箱的账号不能解绑。', type: 'warning' }
}
const q = ref('')
const state = ref('')
const page = ref(1)
const data = ref(null)
const loading = ref(false)
const failure = ref('')
const show = ref(false)
const selected = ref(null)
const busy = ref(false)
const manage = computed(() => checkPermi(['starhub:user:manage']))

const message = (e) => e?.response?.data?.message || e?.message || '操作失败，请刷新后重试'
const time = (iso) => iso ? new Date(iso).toLocaleString('zh-CN', { hour12: false }) : '—'
const stateOf = (row) => row.state === 'ACTIVE' && row.deleteAfter ? 'DELETING' : row.state
const tone = (s) => ({ ACTIVE: 'success', DISABLED: 'danger', DELETED: 'info', DELETING: 'warning' })[s]

async function load(p = 1) {
  page.value = p
  loading.value = true
  failure.value = ''
  try {
    data.value = (await request.get(base, { params: { q: q.value.trim(), state: state.value, page: p, size: 20 } })).data
  } catch (e) {
    data.value = null
    failure.value = message(e)
  } finally {
    loading.value = false
  }
}
async function detail(row) {
  show.value = true
  selected.value = null
  try {
    selected.value = (await request.get(base + '/' + row.id)).data
  } catch (e) {
    show.value = false
    ElMessage.error(message(e))
  }
}
async function act(action) {
  const a = actions[action]
  const who = selected.value.account
  let input
  try {
    input = await ElMessageBox.prompt(a.help, `${a.text}：${who.username}`, {
      type: a.type,
      inputPlaceholder: '处理原因（2～100 字，写入操作记录并通知学生）',
      inputValidator: (v) => (v && v.trim().length >= 2 && v.trim().length <= 100) || '请填写 2～100 字的原因',
      confirmButtonText: a.text
    })
  } catch {
    return
  }
  busy.value = true
  try {
    selected.value = (await request.post(`${base}/${who.id}/${action}`, { reason: input.value.trim() })).data
    ElMessage.success(a.text + '完成')
    load(page.value)
  } catch (e) {
    ElMessage.error(message(e))
  } finally {
    busy.value = false
  }
}
onMounted(() => load())
</script>

<template>
  <main class="app-container users">
    <header>
      <h2>用户管理</h2>
      <p>所有登录方式（账号密码、微信、扫码）对应同一个星集用户编号。停用、下线和资料处置会写入操作记录并通知学生。</p>
    </header>
    <form @submit.prevent="load(1)">
      <el-input v-model="q" clearable maxlength="64" placeholder="账号、昵称、用户编号或完整邮箱" data-test="user-search" />
      <el-select v-model="state" placeholder="全部状态" clearable @change="load(1)">
        <el-option v-for="(label, value) in states" :key="value" :label="label" :value="value" />
      </el-select>
      <el-button type="primary" native-type="submit" :loading="loading">查询</el-button>
    </form>
    <el-table :data="data?.items || []" v-loading="loading" :empty-text="failure || '没有符合条件的用户'">
      <el-table-column label="编号" prop="id" width="130" />
      <el-table-column label="账号" min-width="130">
        <template #default="{row}">{{ row.username }}<small v-if="row.nickname">{{ row.nickname }}</small></template>
      </el-table-column>
      <el-table-column label="校区" prop="campusName" width="100" />
      <el-table-column label="状态" width="110">
        <template #default="{row}"><el-tag :type="tone(stateOf(row))" disable-transitions>{{ states[stateOf(row)] }}</el-tag></template>
      </el-table-column>
      <el-table-column label="登录方式" min-width="150">
        <template #default="{row}">
          <span class="methods">{{ row.passwordSet ? '密码' : '未设密码' }} · {{ row.wechatBound ? '微信' : '未绑微信' }}</span>
          <small>{{ row.email || '未绑定邮箱' }}</small>
        </template>
      </el-table-column>
      <el-table-column label="最近登录" width="170"><template #default="{row}">{{ time(row.lastLoginAt) }}</template></el-table-column>
      <el-table-column label="操作" width="80" fixed="right" align="center">
        <template #default="{row}"><el-button link type="primary" data-test="user-detail" @click="detail(row)">详情</el-button></template>
      </el-table-column>
    </el-table>
    <el-pagination v-if="data?.total" :current-page="page" :page-size="20" :total="data.total"
      :pager-count="5" layout="total, prev, pager, next" @current-change="load" />

    <el-drawer v-model="show" title="账号详情" size="min(620px, 100vw)" append-to-body>
      <section v-if="selected" class="detail" v-loading="busy">
        <h3>{{ selected.account.nickname || selected.account.username }}
          <el-tag :type="tone(stateOf(selected.account))" disable-transitions>{{ states[stateOf(selected.account)] }}</el-tag></h3>
        <el-alert v-if="selected.account.state === 'DISABLED'" type="error" :closable="false" :title="'停用原因：' + (selected.disabledReason || '未填写')" />
        <el-alert v-if="selected.account.deleteAfter" type="warning" :closable="false"
          :title="'学生已申请注销，' + time(selected.account.deleteAfter) + ' 后自动清除资料'" />
        <dl>
          <dt>用户编号</dt><dd>{{ selected.account.id }}</dd>
          <dt>账号</dt><dd>{{ selected.account.username }}</dd>
          <dt>校区</dt><dd>{{ selected.account.campusName }}</dd>
          <dt>登录密码</dt><dd>{{ selected.account.passwordSet ? '已设置' : '未设置（微信注册）' }}</dd>
          <dt>微信</dt><dd>{{ selected.account.wechatBound ? '已绑定' : '未绑定' }}</dd>
          <dt>邮箱</dt><dd>{{ selected.account.email || '未绑定' }}</dd>
          <dt>个人简介</dt><dd class="bio">{{ selected.bio || '—' }}</dd>
          <dt>黑名单</dt><dd>{{ selected.blocks }} 人</dd>
        </dl>
        <div v-if="manage && selected.account.state !== 'DELETED'" class="actions">
          <el-button v-if="selected.account.state === 'ACTIVE'" type="danger" plain data-test="user-disable" @click="act('disable')">停用账号</el-button>
          <el-button v-else type="primary" plain data-test="user-enable" @click="act('enable')">恢复账号</el-button>
          <el-button @click="act('sign-out')">强制下线</el-button>
          <el-button @click="act('reset-profile')">重置资料</el-button>
          <el-button v-if="selected.account.wechatBound" @click="act('unbind-wechat')">解绑微信</el-button>
        </div>
        <h4>在线设备（{{ selected.devices.length }}）</h4>
        <p v-if="!selected.devices.length" class="muted">当前没有登录中的设备</p>
        <ul v-else class="devices">
          <li v-for="d in selected.devices" :key="d.sid">{{ d.name }}<small>{{ methods[d.method] || '—' }} · {{ d.network || '网络未知' }} · {{ time(new Date(d.loginTime).toISOString()) }}</small></li>
        </ul>
        <h4>最近登录记录</h4>
        <el-table :data="selected.logins" size="small" empty-text="暂无记录">
          <el-table-column label="时间" width="150"><template #default="{row}">{{ time(row.at) }}</template></el-table-column>
          <el-table-column label="方式" width="80"><template #default="{row}">{{ methods[row.method] }}</template></el-table-column>
          <el-table-column label="设备 / 网络" min-width="150"><template #default="{row}">{{ row.device }}<small>{{ row.network || '—' }}</small></template></el-table-column>
          <el-table-column label="结果" width="100">
            <template #default="{row}">
              <span :class="row.success ? (row.risk === 'UNUSUAL' ? 'warn' : '') : 'bad'">{{ row.success ? (risks[row.risk] || '成功') : (reasons[row.reason] || '失败') }}</span>
            </template>
          </el-table-column>
        </el-table>
        <h4>处置记录</h4>
        <p v-if="!selected.audits.length" class="muted">暂无处置记录</p>
        <ul v-else class="audits">
          <li v-for="(a, i) in selected.audits" :key="i"><b>{{ actions[{ DISABLE: 'disable', ENABLE: 'enable', SIGN_OUT: 'sign-out', RESET_PROFILE: 'reset-profile', UNBIND_WECHAT: 'unbind-wechat' }[a.action]]?.text || a.action }}</b>
            {{ a.reason }}<small>操作员 {{ a.operatorId }} · {{ time(a.at) }}</small></li>
        </ul>
      </section>
    </el-drawer>
  </main>
</template>

<style scoped>
header p,.muted,small {color:var(--el-text-color-regular)}
header p {margin:6px 0 0;font-size:13px;line-height:1.65}
h2 {margin:0;font-size:22px;color:var(--el-text-color-primary)}
form {display:flex;gap:10px;flex-wrap:wrap;margin:18px 0}
form .el-input {width:min(100%,300px)}
form .el-select {width:150px}
small {display:block;font-size:12px;margin-top:3px}
.el-pagination {margin:20px 0;justify-content:flex-end;overflow:auto}
.detail h3 {display:flex;align-items:center;gap:10px;margin:0 0 14px;font-size:18px}
.detail h4 {margin:24px 0 10px;font-size:15px}
.detail .el-alert {margin-bottom:10px}
dl {display:grid;grid-template-columns:96px 1fr;gap:12px;font-size:14px;margin:16px 0}
dt {color:var(--el-text-color-regular)}
dd {margin:0;overflow-wrap:anywhere}
.bio {white-space:pre-wrap}
.actions {display:flex;gap:10px;flex-wrap:wrap;margin:8px 0 4px}
.actions .el-button {margin:0}
ul {list-style:none;padding:0;margin:0}
.devices li,.audits li {padding:10px 0;border-top:1px solid var(--el-border-color-lighter);overflow-wrap:anywhere}
.warn {color:#b54a12;font-weight:600}
.bad {color:var(--el-color-danger)}
@media(max-width:850px) {
  form .el-input,form .el-select {width:100%}
  .el-pagination {justify-content:flex-start}
}
</style>
