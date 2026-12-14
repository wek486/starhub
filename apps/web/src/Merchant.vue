<script setup lang="ts">
import { computed, defineAsyncComponent, onMounted, onUnmounted, ref } from 'vue'
import { ArrowLeft, RefreshCw, ScanLine, CheckCircle2, AlertTriangle } from 'lucide-vue-next'
import { api } from './auth'
import './orders.css'
import './merchant.css'
import './merchant/desk.css'
import MerchantApply from './merchant/MerchantApply.vue'
import MerchantLedger from './merchant/MerchantLedger.vue'
// ECharts is only needed by managers on the report tab: load it on demand.
const MerchantReport = defineAsyncComponent(() => import('./merchant/MerchantReport.vue'))
import MerchantStaff from './merchant/MerchantStaff.vue'
import MerchantCampaigns from './merchant/MerchantCampaigns.vue'

// V0.8 merchant redemption. Rights come only from the shop membership on the server; this page just
// shows what the API allows. Every confirm uses an Idempotency-Key kept in sessionStorage per
// (shop, code), so a timeout or a 429 retry can never redeem twice.
type Shop = { shopId: string; shopName: string; timezone: string; role: string }
type Preview = {
  voucherId: string
  campaignTitle: string
  shopName: string
  code: string
  status: 'AVAILABLE' | 'REDEEMED' | 'EXPIRED'
  expiresAtLocal: string
  redeemedAtLocal: string | null
  timezone: string
}
type Redemption = {
  redemptionId: string
  voucherId: string
  campaignTitle: string
  code: string
  staffUserId: string
  redeemedAtLocal: string
  timezone: string
  replayed: boolean
}

const shops = ref<Shop[]>([]),
  shopId = ref(''),
  denied = ref(false),
  loading = ref(true)
const input = ref(''),
  preview = ref<Preview>(),
  result = ref<Redemption>(),
  history = ref<Redemption[]>([])
const busy = ref(false),
  failure = ref(''),
  unknown = ref(false),
  waitLeft = ref(0)
const controller = new AbortController()
let waitTimer = 0

const shop = computed(() => shops.value.find((s) => s.shopId === shopId.value))
// V0.13 workbench tabs. Staff see redemption and their own ledger; managers also see the report,
// staff management and campaign drafts. The server enforces the same split.
const tabs = computed(() => {
  const all = [
    { key: 'redeem', text: '门店核销' },
    { key: 'ledger', text: '核销流水' },
    { key: 'report', text: '经营报表' },
    { key: 'staff', text: '店员' },
    { key: 'campaigns', text: '活动' },
  ]
  return shop.value?.role === 'MANAGER' ? all : all.slice(0, 2)
})
const tab = ref('redeem')
const title = computed(() => (denied.value ? '商家入驻' : tabs.value.find((t) => t.key === tab.value)?.text ?? '门店核销'))
const normalized = computed(() => input.value.toUpperCase().replace(/[\s-]/g, ''))
const valid = computed(() => /^[A-HJ-NP-Z2-9]{12}$/.test(normalized.value))
const statusText = { AVAILABLE: '可核销', REDEEMED: '已核销', EXPIRED: '已过期' }
const reasonText: Record<string, string> = {
  ALREADY_REDEEMED: '该券已核销，不能重复核销。',
  EXPIRED: '该券已过期，不能核销。',
  NOT_FOUND: '券码无效或不属于本店。',
  KEY_REUSED: '请求编号冲突，请重新查询后再确认。',
  INVALID_CODE: '券码应为 12 位字母数字。',
  RATE_LIMITED: '本店核销请求过于频繁，请稍候。',
}

const status = (e: unknown) => (e instanceof Error && 'status' in e ? Number(e.status) : 0)
const data = (e: unknown) => (e instanceof Error && 'data' in e ? (e.data as { reason?: string; voucher?: Preview } | null) : null)
function text(e: unknown, fallback: string) {
  if (e instanceof Error && e.message === '401') return '登录已失效，请重新登录。'
  const reason = data(e)?.reason
  if (reason && reasonText[reason]) return reasonText[reason]
  if (status(e) === 404) return reasonText.NOT_FOUND
  if (e instanceof Error && 'reason' in e && typeof e.reason === 'string') return e.reason
  return fallback
}
const slot = () => 'redeem:' + shopId.value + ':' + normalized.value
const signal = () => AbortSignal.any([controller.signal, AbortSignal.timeout(8000)])

async function load() {
  loading.value = true
  failure.value = ''
  try {
    const me = await api<{ shops: Shop[] }>('/merchant/me', { signal: signal() })
    shops.value = me.shops
    denied.value = false
    if (!shops.value.some((s) => s.shopId === shopId.value)) shopId.value = me.shops[0]?.shopId ?? ''
    await loadHistory()
  } catch (e) {
    if (controller.signal.aborted) return
    if (status(e) === 403) denied.value = true
    else failure.value = text(e, '暂时无法加载门店信息，请稍后重试。')
  } finally {
    loading.value = false
  }
}

async function loadHistory() {
  if (!shopId.value) return
  history.value = await api<Redemption[]>('/merchant/redemptions?shopId=' + encodeURIComponent(shopId.value) + '&limit=20', {
    signal: signal(),
  })
}

function reset() {
  preview.value = undefined
  result.value = undefined
  failure.value = ''
  unknown.value = false
}

async function check() {
  if (!valid.value || busy.value) return
  reset()
  busy.value = true
  try {
    preview.value = await api<Preview>('/merchant/vouchers/preview', {
      method: 'POST',
      body: JSON.stringify({ shopId: Number(shopId.value), code: normalized.value }),
      signal: signal(),
    })
  } catch (e) {
    if (controller.signal.aborted) return
    failure.value = text(e, '查询失败，请稍后重试。')
  } finally {
    busy.value = false
  }
}

async function confirm() {
  if (!preview.value || preview.value.status !== 'AVAILABLE' || busy.value || waitLeft.value) return
  busy.value = true
  failure.value = ''
  unknown.value = false
  const key = sessionStorage.getItem(slot()) ?? crypto.randomUUID()
  sessionStorage.setItem(slot(), key)
  try {
    result.value = await api<Redemption>('/merchant/vouchers/redeem', {
      method: 'POST',
      headers: { 'Idempotency-Key': key },
      body: JSON.stringify({ shopId: Number(shopId.value), code: normalized.value }),
      signal: signal(),
    })
    sessionStorage.removeItem(slot())
    preview.value = undefined
    input.value = ''
    loadHistory().catch(() => {})
  } catch (e) {
    if (controller.signal.aborted) return
    const s = status(e)
    if (s === 429) {
      // Refused before the transaction: retry automatically with the same key.
      const seconds = Math.ceil((e instanceof Error && 'retryAfter' in e ? Number(e.retryAfter) : 1) || 1)
      waitLeft.value = seconds
      const tick = () => {
        waitLeft.value--
        if (waitLeft.value <= 0) {
          waitLeft.value = 0
          confirm()
        } else waitTimer = window.setTimeout(tick, 1000)
      }
      waitTimer = window.setTimeout(tick, 1000)
    } else if (s >= 400 && s < 500 && s !== 401) {
      sessionStorage.removeItem(slot())
      failure.value = text(e, '核销未成功。')
      if (data(e)?.voucher) preview.value = data(e)!.voucher
    } else {
      // Timeout, network or 5xx: the result is unknown. The retry reuses the key.
      unknown.value = true
      failure.value = '网络或服务异常，核销结果未知。请点“重试确认”，同一编号不会重复核销。'
    }
  } finally {
    busy.value = false
  }
}

onMounted(load)
onUnmounted(() => {
  controller.abort()
  clearTimeout(waitTimer)
})
</script>

<template>
  <main class="wrap trades merchant">
    <a class="back" href="#"><ArrowLeft :size="18" />返回市集</a>
    <div class="pub-title">
      <h1>{{ title }}</h1>
      <button :disabled="loading" @click="load"><RefreshCw :size="16" />刷新</button>
    </div>

    <section v-if="loading && !shops.length" role="status">正在加载门店…</section>
    <section v-else-if="denied" class="denied" role="alert">
      <AlertTriangle :size="22" />
      <div>
        <h2>没有核销权限</h2>
        <p>当前账号还不是任何门店的成员。可以用店长给的邀请码加入门店，或者申请开一家自己的店。</p>
      </div>
    </section>
    <MerchantApply v-if="denied" @joined="load" />
    <template v-else-if="shops.length">
      <label class="shop"
        >当前门店
        <select v-model="shopId" :disabled="shops.length < 2" @change="reset(); loadHistory(); tab = 'redeem'">
          <option v-for="s in shops" :key="s.shopId" :value="s.shopId">{{ s.shopName }}{{ s.role === 'MANAGER' ? '（店长）' : '' }}</option>
        </select>
      </label>
      <nav class="tabs" role="tablist">
        <button v-for="t in tabs" :key="t.key" role="tab" :aria-selected="tab === t.key" :data-test="'tab-' + t.key" @click="tab = t.key">
          {{ t.text }}
        </button>
      </nav>
      <MerchantLedger v-if="tab === 'ledger' && shop" :shop="shop" />
      <MerchantReport v-else-if="tab === 'report' && shop" :shop="shop" />
      <MerchantStaff v-else-if="tab === 'staff' && shop" :shop="shop" />
      <MerchantCampaigns v-else-if="tab === 'campaigns' && shop" :shop="shop" />
      <template v-else>

      <form class="redeem-box" @submit.prevent="check">
        <label
          >券码
          <input
            v-model="input"
            autocomplete="off"
            autocapitalize="characters"
            spellcheck="false"
            inputmode="text"
            maxlength="16"
            placeholder="请输入顾客出示的 12 位券码"
            @input="reset"
        /></label>
        <button type="submit" class="primary" :disabled="!valid || busy"><ScanLine :size="18" />查询</button>
      </form>

      <p v-if="failure" role="alert">
        {{ failure }}
        <button v-if="unknown" class="link" :disabled="busy" @click="confirm">重试确认</button>
      </p>

      <section v-if="preview" class="preview" aria-live="polite">
        <h2>{{ preview.campaignTitle }}</h2>
        <b class="status" :class="preview.status">{{ statusText[preview.status] }}</b>
        <dl>
          <dt>券码</dt>
          <dd class="code">{{ preview.code }}</dd>
          <dt>有效期至</dt>
          <dd>{{ preview.expiresAtLocal }}（{{ preview.timezone }}）</dd>
          <template v-if="preview.redeemedAtLocal">
            <dt>核销时间</dt>
            <dd>{{ preview.redeemedAtLocal }}</dd>
          </template>
        </dl>
        <p v-if="waitLeft" role="status">核销请求较多，{{ waitLeft }} 秒后自动重试（同一编号，不会重复核销）。</p>
        <button v-if="preview.status === 'AVAILABLE'" class="primary" :disabled="busy || !!waitLeft" @click="confirm">
          {{ busy ? '核销中…' : '确认核销' }}
        </button>
      </section>

      <section v-if="result" class="done" role="status">
        <CheckCircle2 :size="26" />
        <div>
          <h2>核销成功</h2>
          <p>{{ result.campaignTitle }} · {{ result.code }} · {{ result.redeemedAtLocal }}（{{ result.timezone }}）</p>
          <small v-if="result.replayed">这是同一请求的原结果，没有重复核销。</small>
        </div>
      </section>

      <h2 class="history-title">最近核销（{{ shop?.shopName }}）</h2>
      <section v-if="!history.length">暂无核销记录。</section>
      <ul v-else class="history">
        <li v-for="h in history" :key="h.redemptionId">
          <span>{{ h.campaignTitle }}</span>
          <span class="code">{{ h.code }}</span>
          <small>{{ h.redeemedAtLocal }}</small>
        </li>
      </ul>
      </template>
    </template>
    <p v-else-if="failure" role="alert">{{ failure }}</p>
  </main>
</template>
