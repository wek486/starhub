<script setup>
import { computed, onMounted, ref } from 'vue'
import { useMediaQuery } from '@vueuse/core'
import request from '@/utils/request'
import { checkPermi } from '@/utils/permission'

const compact = useMediaQuery('(max-width: 1180px)')
const base = '/starhub/payment'
const states = {
  UNPAID:'待支付', PAYING:'支付中', PAID:'已支付', CLOSED:'已关闭',
  REFUNDING:'退款中', PARTIALLY_REFUNDED:'部分退款', REFUNDED:'全额退款'
}
const refunds = { REQUESTED:'待审核', REJECTED:'已驳回', DISPUTED:'待复核', WITHDRAWN:'已撤回',
  PROCESSING:'退款中', REFUNDING:'退款中', REFUNDED:'已退款' }
const orderStates = { WAIT_PAYMENT:'待支付', PAYING:'确认中', PENDING:'待接单', PREPARING:'备餐中',
  DISPATCHING:'派单中', UNCLAIMED:'待派单', READY:'待自提', DELIVERING:'配送中', DONE:'已完成', CANCELLED:'已取消' }
const periods = { 1:'今天', 7:'近 7 天', 30:'近 30 天', 90:'近 90 天', 0:'全部时间' }
const tabs = { all:'支付流水', refund:'退款记录', issue:'异常订单' }
const tab = ref('all'), page = ref(1), days = ref(7), state = ref(''), keyword = ref('')
const data = ref(null), error = ref(''), loading = ref(false), selected = ref(null), show = ref(false)
const busy = ref(false), result = ref(null), queryError = ref('')
const stats = computed(()=>data.value?.stats)
const allowed = computed(()=>checkPermi(['starhub:payment:query']))
const yuan = n=>n==null?'—':'¥'+(n/100).toLocaleString('zh-CN',{minimumFractionDigits:2,maximumFractionDigits:2})
const time = s=>s?new Date(s).toLocaleString('sv-SE',{timeZone:'Asia/Shanghai',hour12:false}):'—'
const confirmed = row=>['REFUNDED','PARTIALLY_REFUNDED'].includes(row.state)?row.refund:0
const statusType = s=>({ PAID:'success', REFUNDING:'warning', PAYING:'warning', CLOSED:'info', UNPAID:'info' }[s] || 'primary')
const verdicts = { MATCH:'双方记录一致', MISMATCH:'记录不一致，请核实', PROCESSING:'交易处理中，请稍后再查' }
let sequence=0
async function load(p=1) {
  const id=++sequence
  page.value=p
  loading.value=true
  error.value=''
  try {
    const res=await request({ url:base,method:'get',params:{tab:tab.value,days:days.value,
      keyword:keyword.value.trim(),state:state.value,page:p} })
    if (id!==sequence) return
    if (!res.data.rows.length && p>1 && res.data.total<=(p-1)*20) return load(1)
    data.value=res.data
  } catch(e) {
    if (id===sequence) { data.value=null; error.value=e?.response?.data?.message || '无法加载支付记录，请检查营销服务' }
  } finally { if (id===sequence) loading.value=false }
}
function reset() {
  days.value=7
  state.value=''
  keyword.value=''
  load()
}
function detail(row) {
  selected.value=row
  result.value=null
  queryError.value=''
  show.value=true
}
async function query(row) {
  if (busy.value) return
  detail(row)
  busy.value=true
  try {
    const res=await request({url:base+'/'+row.id+'/query',method:'post',data:{}})
    if (selected.value?.id===row.id) {
      result.value=res.data
      selected.value=res.data.local
    }
    await load(page.value)
  } catch(e) {
    queryError.value=e?.response?.data?.message || '查单失败，请检查支付服务后重试'
  } finally { busy.value=false }
}
onMounted(()=>load())
</script>

<template>
  <main class="app-container payments">
    <header>
      <div><h2>支付中心 <el-tag type="warning" effect="plain">模拟微信支付</el-tag></h2>
        <p>按北京时间下单日期统计，金额仅用于演示。{{ data && !data.online?'模拟通道未启用，仅可查看历史记录。':'' }}</p>
      </div>
      <el-select v-model="days" aria-label="统计时段" style="width:128px" @change="load()">
        <el-option v-for="n in [1,7,30,90,0]" :key="n" :value="n" :label="periods[n]" />
      </el-select>
    </header>
    <section class="summary" aria-label="筛选范围内的支付统计">
      <div><span>支付净额</span><strong>{{ stats?yuan(stats.paid-stats.refunded):'—' }}</strong></div>
      <div><span>支付金额</span><strong>{{ yuan(stats?.paid) }}</strong></div>
      <div><span>已退金额</span><strong>{{ yuan(stats?.refunded) }}</strong></div>
      <div><span>支付成功笔数</span><strong>{{ stats?.paidCount ?? '—' }}</strong></div>
      <div><span>异常订单</span><strong :class="{warn:stats?.problems}">{{ stats?.problems ?? '—' }}</strong></div>
    </section>
    <el-tabs v-model="tab" @tab-change="load()">
      <el-tab-pane v-for="(title,key) in tabs" :key="key" :name="key"
        :label="title+'  '+(stats?.[{all:'orders',refund:'refunds',issue:'problems'}[key]] ?? '')" />
    </el-tabs>
    <form @submit.prevent="load()">
      <el-input v-model="keyword" maxlength="80" clearable placeholder="订单号或尾号、门店、顾客 ID" aria-label="搜索订单" @clear="load()" />
      <el-select v-model="state" clearable placeholder="全部支付状态" aria-label="支付状态" @change="load()">
        <el-option v-for="(label,key) in states" :key="key" :value="key" :label="label" />
      </el-select>
      <el-button type="primary" native-type="submit" :loading="loading">查询</el-button>
      <el-button @click="reset">重置</el-button>
      <el-button class="refresh" @click="load(page)" :disabled="loading">刷新</el-button>
    </form>
    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon />
    <section v-else-if="compact" class="compact" v-loading="loading">
      <p v-if="!loading && !data?.rows.length">{{ tab==='issue'?'当前筛选范围内没有异常订单':'未找到符合条件的记录' }}</p>
      <article v-for="row in data?.rows" :key="row.id">
        <header><b>{{ row.shop }} · 顾客 {{ row.buyer }}</b><el-tag :type="statusType(row.state)">{{ states[row.state] }}</el-tag></header>
        <small>{{ time(row.created) }} · 尾号 {{ row.id.slice(-10) }}</small>
        <p>应付 {{ yuan(row.total) }}　已退 {{ yuan(confirmed(row)) }}　{{ orderStates[row.orderState] || row.orderState }}</p>
        <p v-if="tab==='refund'">{{ refunds[row.refundState] }} {{ yuan(row.refund) }} · {{ row.reason }}</p>
        <p v-if="row.problem" class="warn">{{ row.problem }}</p>
        <el-button link type="primary" @click="detail(row)">详情</el-button>
        <el-button v-if="allowed" link type="primary" :disabled="!data?.online || busy" @click="query(row)">主动查单</el-button>
      </article>
    </section>
    <el-table v-else v-loading="loading" :data="data?.rows || []" row-key="id"
      :empty-text="loading?'正在加载…':tab==='issue'?'当前筛选范围内没有异常订单':'未找到符合条件的记录'">
      <el-table-column label="订单号 / 下单时间" min-width="174">
        <template #default="{row}">
          <el-button link type="primary" :title="row.id" @click="detail(row)">{{ row.id.slice(0,6) }}…{{ row.id.slice(-10) }}</el-button>
          <small>{{ time(row.created) }}</small>
        </template>
      </el-table-column>
      <el-table-column label="门店 / 顾客" min-width="146" show-overflow-tooltip>
        <template #default="{row}">{{ row.shop }}<small>顾客 {{ row.buyer }}</small></template>
      </el-table-column>
      <el-table-column label="应付金额" align="right" min-width="108">
        <template #default="{row}">{{ yuan(row.total) }}</template>
      </el-table-column>
      <el-table-column :label="tab==='refund'?'申请金额':'已退金额'" align="right" min-width="106">
        <template #default="{row}">{{ yuan(tab==='refund'?row.refund:confirmed(row)) }}</template>
      </el-table-column>
      <el-table-column label="支付状态" min-width="112" align="center">
        <template #default="{row}"><el-tag :type="statusType(row.state)">{{ states[row.state] }}</el-tag></template>
      </el-table-column>
      <el-table-column v-if="tab==='refund'" label="退款进度 / 原因" min-width="176" show-overflow-tooltip>
        <template #default="{row}">{{ refunds[row.refundState] || row.refundState }}<small>{{ row.reason }}</small></template>
      </el-table-column>
      <el-table-column v-else label="订单进度 / 异常" min-width="160">
        <template #default="{row}">{{ orderStates[row.orderState] || row.orderState }}<small class="warn" v-if="row.problem">{{ row.problem }}</small></template>
      </el-table-column>
      <el-table-column label="操作" align="center" fixed="right" :width="allowed?145:76">
        <template #default="{row}">
          <el-button link type="primary" @click="detail(row)">详情</el-button>
          <el-button v-if="allowed" link type="primary" :disabled="!data?.online || busy" @click="query(row)">主动查单</el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-pagination v-if="data?.total" :current-page="page" :page-size="20" :total="data.total"
      :pager-count="5" layout="total, prev, pager, next" @current-change="load" />
    <el-drawer v-model="show" title="支付详情" size="min(500px, 100vw)" append-to-body>
      <section v-if="selected" class="detail">
        <p>{{ selected.shop }} · 顾客 {{ selected.buyer }}</p>
        <code>{{ selected.id }}</code>
        <el-alert v-if="selected.problem" type="warning" :closable="false" :title="selected.problem" />
        <dl>
          <dt>订单进度</dt><dd>{{ orderStates[selected.orderState] || selected.orderState }}</dd>
          <dt>支付状态</dt><dd>{{ states[selected.state] }}</dd>
          <dt>应付金额</dt><dd>{{ yuan(selected.total) }}</dd>
          <dt>下单时间</dt><dd>{{ time(selected.created) }}</dd>
          <dt>支付确认</dt><dd>{{ time(selected.paidAt) }}</dd>
          <dt>已退金额</dt><dd>{{ yuan(confirmed(selected)) }}</dd>
          <template v-if="selected.refundState">
            <dt>退款进度</dt><dd>{{ refunds[selected.refundState] }} · {{ yuan(selected.refund) }}</dd>
            <dt>退款原因</dt><dd>{{ selected.reason }}</dd>
          </template>
          <dt>最近查单</dt><dd>{{ time(selected.checkedAt) }}</dd>
          <template v-if="selected.failures"><dt>连续失败</dt><dd>{{ selected.failures }} 次</dd></template>
        </dl>
        <template v-if="allowed">
          <el-divider />
          <el-button type="primary" :loading="busy" :disabled="!data?.online" @click="query(selected)">主动查单</el-button>
          <p>{{ data?.online?'读取模拟支付账本并核对金额，不会发起扣款或退款。':'模拟通道未启用' }}</p>
          <el-alert v-if="queryError" type="error" :closable="false" :title="queryError" />
          <template v-if="result">
            <el-alert :title="verdicts[result.verdict]" :closable="false" show-icon
              :type="result.verdict==='MATCH'?'success':result.verdict==='PROCESSING'?'info':'warning'" />
            <dl v-if="result.ledger.found">
              <dt>账本支付金额</dt><dd>{{ yuan(result.ledger.total) }}</dd>
              <dt>付款时间</dt><dd>{{ time(result.ledger.paidAt) }}</dd>
              <dt>账本退款金额</dt><dd>{{ yuan(result.ledger.refunded) }}</dd>
              <dt>最近退款</dt><dd>{{ time(result.ledger.refundedAt) }}</dd>
              <dt>退款请求号</dt><dd>{{ result.ledger.refundNo || '—' }}</dd>
            </dl>
            <p v-else>模拟账本中没有这笔付款。</p>
          </template>
        </template>
      </section>
    </el-drawer>
  </main>
</template>

<style scoped>
.payments,.detail {font-variant-numeric:tabular-nums}
header,form {display:flex;align-items:center;gap:10px;flex-wrap:wrap}
header {justify-content:space-between}
h2 {margin:0;display:flex;align-items:center;gap:12px;font-size:22px;color:var(--el-text-color-primary)}
p,small,.summary span,dt {color:var(--el-text-color-regular)}
p {font-size:13px;line-height:1.65;margin:7px 0}
.summary {display:grid;grid-template-columns:repeat(5,minmax(0,1fr));gap:18px;margin:15px 0 22px;padding:22px 18px;background:var(--el-fill-color-light);border-radius:6px}
.summary span {font-size:13px}
strong {display:block;font-size:clamp(17px,1.65vw,25px);margin-top:9px;overflow-wrap:anywhere;color:var(--el-text-color-primary)}
.warn {color:#b54a12}
.compact article {padding:16px 0;border-top:1px solid var(--el-border-color);overflow-wrap:anywhere}
.compact .el-button {min-height:32px}
.payments :deep(.el-input__inner::placeholder),.payments :deep(.el-select__placeholder) {color:var(--el-text-color-regular)}
.payments :deep(.el-button.is-link),.summary div:first-child strong {color:var(--el-color-primary-dark-2)}
.payments :deep(.el-button.is-disabled) {color:var(--el-text-color-disabled)}
form {margin:3px 0 18px}
form .el-input {width:min(100%,290px)}
form .el-select {width:165px}
form .el-button {margin:0}
form .refresh {margin-left:auto}
small {display:block;margin-top:5px;font-size:12px}
.el-pagination {margin:20px 0;justify-content:flex-end;overflow:auto}
.detail code {display:block;word-break:break-all;background:var(--el-fill-color-light);padding:12px;margin:12px 0}
dl {display:grid;grid-template-columns:110px 1fr;gap:16px;font-size:14px}
dd {text-align:right;margin:0;overflow-wrap:anywhere}
@media(max-width:850px) {
  .summary {grid-template-columns:repeat(2,minmax(0,1fr))}
  .summary div:first-child {grid-column:span 2}
  form .el-input,form .el-select {width:100%}
  .el-pagination {justify-content:flex-start}
}
</style>
