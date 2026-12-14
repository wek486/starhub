<script setup lang="ts">
import { computed, ref, onMounted, onUnmounted } from 'vue'
import { ArrowLeft, RefreshCw, ChevronRight, Ticket, Clock, QrCode, X } from 'lucide-vue-next'
import { api, profile } from './auth'
import './orders.css'
import './coupons.css'

type ClaimState = 'PROCESSING' | 'SUCCEEDED' | 'FAILED' | 'RECONCILING'
// V0.8: code is masked (AB••••••••YZ); the usable code comes only from /me/vouchers/{id}/code.
type VoucherStatus = 'AVAILABLE' | 'REDEEMED' | 'EXPIRED'
type Voucher = {
  id: string
  campaignId: string
  title: string
  shopId: string
  shopName: string
  timezone: string
  code: string
  status: VoucherStatus
  state: string
  expiresAt: string
  createdAt: string
  redeemedAt: string | null
}
type VoucherCode = { id: string; code: string; shopName: string; timezone: string; expiresAt: string }
type Claim = {
  requestId: string
  campaignId: string
  state: ClaimState
  reason: string | null
  acceptedAt: string | null
  voucher: Voucher | null
}
type Campaign = {
  id: string
  title: string
  description: string
  shopName: string
  timezone: string
  startAt: string
  endAt: string
  voucherExpiresAt: string
  total: number
  remaining: number
  remainingSource: 'redis' | 'mysql'
  phase: 'UPCOMING' | 'LIVE' | 'SOLD_OUT' | 'PAUSED' | 'ENDED'
  paused: boolean
  mine: Claim | null
}

const { route } = defineProps<{ route: string }>()
const [section, campaignId] = route.split('/')
const vouchersPage = section === 'vouchers'
const list = ref<Campaign[]>([]),
  current = ref<Campaign>(),
  vouchers = ref<Voucher[]>([])
const claim = ref<Claim | null>(null)
const loading = ref(false),
  claiming = ref(false),
  failure = ref(''),
  notice = ref(''),
  waitingTooLong = ref(false)
// Server clock offset so countdowns do not depend on the device clock.
const skew = ref(0),
  now = ref(Date.now())
const controller = new AbortController()
let ticker = 0,
  pollTimer = 0,
  polls = 0
const POLL_DELAYS = [1000, 2000, 4000]
const MAX_POLLS = 8
// 429: wait for Retry-After (plus jitter) and retry with the same Idempotency-Key, a few times.
const MAX_BACKOFFS = 3
let backoffs = 0,
  backoffTimer = 0
const backoffLeft = ref(0)
const statusText: Record<VoucherStatus, string> = { AVAILABLE: '可用', REDEEMED: '已核销', EXPIRED: '已过期' }
const shown = ref<VoucherCode>(),
  showing = ref(''),
  codeDialog = ref<HTMLDialogElement>()
// Failed requests after which a new claim (new key) is allowed.
const RETRYABLE = ['RETURNED', 'LOST_RETRY', 'MANUAL_CLOSED']

const phaseText = {
  UPCOMING: '即将开始',
  LIVE: '进行中',
  SOLD_OUT: '已抢完',
  PAUSED: '暂停领取',
  ENDED: '已结束',
}
const claimText: Record<ClaimState, string> = {
  PROCESSING: '排队中',
  RECONCILING: '核对中',
  SUCCEEDED: '已到账',
  FAILED: '未成功',
}
const failText: Record<string, string> = {
  SOLD_OUT: '名额已被领完，本次未能领到。',
  OUTSIDE_WINDOW: '请求不在活动时间内，未发券。',
  CAMPUS_MISMATCH: '该活动不属于你的校区。',
  ALREADY_HOLDER: '你已持有本活动的券。',
  CAMPAIGN_UNAVAILABLE: '活动暂不可用。',
  RETURNED: '本次领取未成功，名额已退回，可以再试一次。',
  LOST_RETRY: '系统恢复时这笔请求没有保留下来，没有扣名额，可以重新领取。',
  MANUAL_CLOSED: '这笔请求已由管理员核对后关闭，可以重新领取。',
}
const refuseText: Record<string, string> = {
  NOT_STARTED: '活动还没开始，请在倒计时结束后再领。',
  ENDED: '活动已经结束。',
  SOLD_OUT: '券已经被抢完了。',
  UNAVAILABLE: '活动暂停受理，请稍后再试。',
  NOT_FOUND: '活动不存在或不属于当前校区。',
  KEY_REUSED: '请求编号冲突，请刷新页面后重试。',
  INVALID_KEY: '请求编号无效，请刷新页面后重试。',
  RATE_LIMITED: '请求太频繁，请稍后再试。',
}

const zoned = (utc: string | null | undefined, zone = 'Asia/Shanghai') =>
  utc
    ? new Date(utc).toLocaleString('zh-CN', {
        timeZone: zone,
        hour12: false,
        month: 'numeric',
        day: 'numeric',
        hour: '2-digit',
        minute: '2-digit',
      })
    : '—'
const serverNow = computed(() => now.value + skew.value)
function countdown(target: string) {
  const left = Math.max(0, Math.ceil((Date.parse(target) - serverNow.value) / 1000))
  const d = Math.floor(left / 86400)
  const clock = [Math.floor(left / 3600) % 24, Math.floor(left / 60) % 60, left % 60]
    .map((n) => String(n).padStart(2, '0'))
    .join(':')
  return d ? d + ' 天 ' + clock : clock
}
const startsIn = computed(() => (current.value ? Date.parse(current.value.startAt) - serverNow.value : 0))
const phase = computed(() => {
  const c = current.value
  if (!c) return undefined
  if (c.phase === 'UPCOMING' && startsIn.value <= 0) return 'LIVE'
  if (c.phase !== 'ENDED' && Date.parse(c.endAt) <= serverNow.value) return 'ENDED'
  return c.phase
})
const settled = computed(() => claim.value?.state === 'SUCCEEDED' || claim.value?.state === 'FAILED')
const canClaim = computed(
  () =>
    phase.value === 'LIVE' &&
    !claiming.value &&
    !backoffLeft.value &&
    (!claim.value || (claim.value.state === 'FAILED' && RETRYABLE.includes(claim.value.reason ?? ''))),
)
const retryable = computed(
  () => !claim.value || (claim.value.state === 'FAILED' && RETRYABLE.includes(claim.value.reason ?? '')),
)
const status = (e: unknown) => (e instanceof Error && 'status' in e ? Number(e.status) : 0)
const retryAfter = (e: unknown) => (e instanceof Error && 'retryAfter' in e ? Number(e.retryAfter) || 1 : 1)

function slot() {
  return 'claim:' + profile.value!.id + ':' + campaignId
}
function message(e: unknown, fallback: string) {
  if (e instanceof Error && e.message === '401') return '登录已失效，请重新登录。'
  const reason =
    e instanceof Error && 'data' in e ? (e.data as { reason?: string } | null)?.reason : undefined
  if (reason && refuseText[reason]) return refuseText[reason]
  if (e instanceof Error && 'reason' in e && typeof e.reason === 'string') return e.reason
  return fallback
}

async function load() {
  if (loading.value) return
  loading.value = true
  failure.value = ''
  const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(8000)])
  try {
    if (vouchersPage) {
      vouchers.value = await api<Voucher[]>('/marketing/me/vouchers', { signal })
    } else if (campaignId) {
      const data = await api<{ campaign: Campaign; serverTime: string }>(
        '/marketing/campaigns/' + encodeURIComponent(campaignId),
        { signal },
      )
      skew.value = Date.parse(data.serverTime) - Date.now()
      current.value = data.campaign
      // A refreshed page or a new login finds the earlier result again.
      if (data.campaign.mine && !claiming.value) {
        claim.value = data.campaign.mine
        if (!settled.value && !pollTimer) schedulePoll(true)
      }
    } else {
      const data = await api<{ items: Campaign[]; serverTime: string; notice: string }>(
        '/marketing/campaigns',
        { signal },
      )
      skew.value = Date.parse(data.serverTime) - Date.now()
      list.value = data.items
      notice.value = data.notice
    }
  } catch (e) {
    if (controller.signal.aborted) return
    failure.value =
      e instanceof Error && e.message === '404'
        ? '活动不存在或不属于当前校区。'
        : message(e, '暂时无法加载活动，请稍后重试。')
  } finally {
    loading.value = false
  }
}

function schedulePoll(reset = false) {
  clearTimeout(pollTimer)
  pollTimer = 0
  if (reset) {
    polls = 0
    waitingTooLong.value = false
  }
  if (controller.signal.aborted || settled.value || !claim.value) return
  if (polls >= MAX_POLLS) {
    // Stop asking but keep showing "processing": a 202 is never a success.
    waitingTooLong.value = true
    return
  }
  const delay = POLL_DELAYS[Math.min(polls, POLL_DELAYS.length - 1)]
  polls++
  pollTimer = window.setTimeout(poll, delay)
}

async function poll() {
  pollTimer = 0
  const id = claim.value?.requestId
  if (!id) return
  try {
    claim.value = await api<Claim>('/marketing/claims/' + encodeURIComponent(id), {
      signal: AbortSignal.any([controller.signal, AbortSignal.timeout(6000)]),
    })
    if (settled.value) {
      sessionStorage.removeItem(slot())
      load()
    }
  } catch (e) {
    if (controller.signal.aborted) return
    if (status(e) === 404 && claim.value?.requestId === id) {
      // Neither MySQL nor Redis knows the request any more (Redis lost it before it was forwarded).
      // No place was taken for it: show it as lost and allow a new claim with a new key.
      sessionStorage.removeItem(slot())
      claim.value = { ...claim.value, state: 'FAILED', reason: 'LOST_RETRY' }
      return
    }
    if (status(e) === 429) {
      clearTimeout(pollTimer)
      pollTimer = window.setTimeout(poll, retryAfter(e) * 1000 + Math.random() * 500)
      return
    }
  }
  schedulePoll()
}

async function take() {
  if (!canClaim.value) return
  claiming.value = true
  failure.value = ''
  // A returned (failed) reservation needs a fresh request. Otherwise reuse the key after a
  // timeout or reload so a retry can never create a second request.
  if (claim.value?.state === 'FAILED' && !backoffs) sessionStorage.removeItem(slot())
  const key = sessionStorage.getItem(slot()) ?? crypto.randomUUID()
  sessionStorage.setItem(slot(), key)
  try {
    claim.value = await api<Claim>('/marketing/campaigns/' + encodeURIComponent(campaignId) + '/claims', {
      method: 'POST',
      headers: { 'Idempotency-Key': key },
      signal: AbortSignal.any([controller.signal, AbortSignal.timeout(8000)]),
    })
    backoffs = 0
    schedulePoll(true)
  } catch (e) {
    if (controller.signal.aborted) return
    if (status(e) === 429) {
      // Rate limited before reaching the service: nothing was accepted. Keep the key and retry.
      if (backoffs < MAX_BACKOFFS) {
        backoffs++
        startBackoff(retryAfter(e))
      } else {
        backoffs = 0
        failure.value = '请求太频繁，请稍后点击“立即领取”重试，不会重复领取。'
      }
      return
    }
    backoffs = 0
    const data = e instanceof Error && 'data' in e ? (e.data as { reason?: string; claim?: Claim }) : null
    if (data?.reason === 'ALREADY_CLAIMED' && data.claim) {
      claim.value = data.claim
      schedulePoll(true)
    } else if (e instanceof Error && /^4\d\d$/.test(e.message) && e.message !== '401') {
      sessionStorage.removeItem(slot())
      failure.value = message(e, '领取未成功，请刷新后重试。')
      load()
    } else {
      // Timeout or network failure: the result is unknown. Retrying reuses the same key.
      failure.value = message(e, '网络超时，结果未知。请点击“继续查询”确认，不会重复领取。')
    }
  } finally {
    claiming.value = false
  }
}

function startBackoff(seconds: number) {
  // Jitter spreads the retries of many clients that were refused at the same moment.
  backoffLeft.value = Math.ceil(seconds + Math.random())
  failure.value = ''
  const tick = () => {
    backoffLeft.value--
    if (backoffLeft.value <= 0) {
      backoffLeft.value = 0
      take()
    } else backoffTimer = window.setTimeout(tick, 1000)
  }
  backoffTimer = window.setTimeout(tick, 1000)
}

async function reveal(v: Voucher) {
  showing.value = v.id
  failure.value = ''
  try {
    shown.value = await api<VoucherCode>('/marketing/me/vouchers/' + encodeURIComponent(v.id) + '/code', {
      signal: AbortSignal.any([controller.signal, AbortSignal.timeout(8000)]),
    })
    codeDialog.value?.showModal()
  } catch (e) {
    if (controller.signal.aborted) return
    failure.value = status(e) === 409 ? message(e, '该券已不可用。') : message(e, '暂时无法显示券码，请稍后重试。')
    load()
  } finally {
    showing.value = ''
  }
}
function hideCode() {
  codeDialog.value?.close()
  shown.value = undefined
  load()
}
const grouped = (code: string) => code.replace(/(.{4})(?=.)/g, '$1 ')

function retryUnknown() {
  if (claim.value) schedulePoll(true)
  else take()
}

onMounted(() => {
  load()
  ticker = window.setInterval(() => {
    now.value = Date.now()
    // Reload once when a countdown reaches the start so the button reflects the server state.
    if (current.value?.phase === 'UPCOMING' && startsIn.value <= 0 && startsIn.value > -1000) load()
  }, 1000)
})
onUnmounted(() => {
  controller.abort()
  clearInterval(ticker)
  clearTimeout(pollTimer)
  clearTimeout(backoffTimer)
  shown.value = undefined
})
</script>

<template>
  <main class="wrap trades coupons">
    <a class="back" :href="campaignId ? '#coupons' : '#'"
      ><ArrowLeft :size="18" />{{ campaignId ? '返回活动中心' : '返回市集' }}</a
    >
    <div class="pub-title">
      <h1>{{ vouchersPage ? '我的优惠券' : campaignId ? '活动详情' : '限量领券' }}</h1>
      <a v-if="!vouchersPage" href="#vouchers">我的优惠券</a>
      <a v-else href="#coupons">活动中心</a>
      <button :disabled="loading" @click="load"><RefreshCw :size="16" />刷新</button>
    </div>
    <p v-if="failure" role="alert">
      {{ failure }}
      <button v-if="campaignId && current" class="link" :disabled="claiming" @click="retryUnknown">继续查询</button>
    </p>

    <template v-if="vouchersPage">
      <section v-if="!vouchers.length && !failure">{{ loading ? '正在加载…' : '还没有领到券，去活动中心看看吧。' }}</section>
      <article v-for="v in vouchers" :key="v.id" class="voucher" :class="v.status">
        <Ticket :size="26" />
        <div>
          <h2>{{ v.title }} <b class="status" :class="v.status">{{ statusText[v.status] }}</b></h2>
          <small v-if="v.status === 'REDEEMED'">{{ v.shopName }} · {{ zoned(v.redeemedAt, v.timezone) }} 已核销</small>
          <small v-else>{{ v.shopName }} · 有效期至 {{ zoned(v.expiresAt, v.timezone) }}（门店时间）</small>
        </div>
        <strong class="code" aria-label="券码（部分隐藏）">{{ v.code }}</strong>
        <button v-if="v.status === 'AVAILABLE'" class="show-code" :disabled="showing === v.id" @click="reveal(v)">
          <QrCode :size="17" />{{ showing === v.id ? '加载中…' : '出示核销码' }}
        </button>
      </article>
      <dialog ref="codeDialog" class="code-dialog" aria-labelledby="code-title" @close="shown = undefined">
        <button class="close" aria-label="关闭" @click="hideCode"><X /></button>
        <template v-if="shown">
          <h2 id="code-title">向店员出示核销码</h2>
          <p>{{ shown.shopName }} · 有效期至 {{ zoned(shown.expiresAt, shown.timezone) }}</p>
          <strong class="code big" aria-label="核销码">{{ grouped(shown.code) }}</strong>
          <small>一次有效：店员核销后此码立即失效。请勿截图转发给他人。</small>
          <button class="primary" @click="hideCode">完成</button>
        </template>
      </dialog>
    </template>

    <template v-else-if="!campaignId">
      <section v-if="!list.length && !failure">{{ loading ? '正在加载…' : notice || '本校暂时没有限量活动。' }}</section>
      <a v-for="c in list" :key="c.id" class="trade-row campaign-row" :href="'#coupons/' + c.id">
        <Ticket :size="30" />
        <div>
          <h2>{{ c.title }}</h2>
          <small>{{ c.shopName }} · {{ zoned(c.startAt, c.timezone) }} – {{ zoned(c.endAt, c.timezone) }}</small>
        </div>
        <div>
          <b :class="'phase ' + c.phase">{{ c.mine ? claimText[c.mine.state] : phaseText[c.phase] }}</b>
          <small>余 {{ c.remaining }} / {{ c.total }}</small>
        </div>
        <ChevronRight :size="18" />
      </a>
      <small v-if="list.length" class="source">{{ notice }}</small>
    </template>

    <div v-else-if="current" class="campaign">
      <div class="trade-status">
        <h2>{{ current.title }}</h2>
        <strong :class="'phase ' + phase">{{ phaseText[phase!] }}</strong>
        <p>{{ current.shopName }} · {{ zoned(current.startAt, current.timezone) }} – {{ zoned(current.endAt, current.timezone) }}（校区时间）</p>
      </div>
      <p v-if="current.description">{{ current.description }}</p>
      <dl>
        <dt>剩余名额</dt>
        <dd>{{ current.remaining }} / {{ current.total }}<small>（{{ current.remainingSource === 'redis' ? '实时计数' : '数据库' }}，仅供参考）</small></dd>
        <dt>券有效期至</dt>
        <dd>{{ zoned(current.voucherExpiresAt, current.timezone) }}</dd>
      </dl>

      <section class="claim-box" aria-live="polite">
        <template v-if="claim">
          <template v-if="claim.state === 'SUCCEEDED'">
            <h2>领取成功，券已到账</h2>
            <p v-if="claim.voucher">券码 <strong class="code">{{ claim.voucher.code }}</strong>，到店后在“我的优惠券”中出示核销码。</p>
            <a href="#vouchers">查看我的优惠券</a>
          </template>
          <template v-else-if="claim.state === 'FAILED'">
            <h2>本次未领到</h2>
            <p>{{ failText[claim.reason ?? ''] ?? '领取未成功。' }}</p>
          </template>
          <template v-else>
            <h2><Clock :size="20" />已排队，正在发券</h2>
            <p>
              请求已受理，但还没有到账，请不要关闭页面。{{
                claim.state === 'RECONCILING' ? '系统正在核对这笔请求。' : ''
              }}
            </p>
            <p v-if="waitingTooLong">
              处理时间比平时长，结果仍在处理中。
              <button class="link" @click="schedulePoll(true)">继续查询</button>
            </p>
          </template>
          <small>请求编号 {{ claim.requestId }}</small>
        </template>
        <template v-if="retryable">
          <p v-if="phase === 'UPCOMING'">距开始还有 <strong>{{ countdown(current.startAt) }}</strong></p>
          <p v-else-if="phase === 'LIVE'">距结束还有 {{ countdown(current.endAt) }}</p>
          <p v-else-if="phase === 'SOLD_OUT'">名额已领完。</p>
          <p v-else-if="phase === 'PAUSED'">活动暂停领取，请稍后再来。</p>
          <p v-else-if="phase === 'ENDED'">活动已结束。</p>
          <p v-if="backoffLeft" role="status">请求较多，{{ backoffLeft }} 秒后自动重试（同一请求编号，不会重复领取）。</p>
          <button class="primary" :disabled="!canClaim" @click="take">
            {{ claiming ? '提交中…' : backoffLeft ? '稍后自动重试' : phase === 'UPCOMING' ? '未开始' : '立即领取' }}
          </button>
        </template>
      </section>
    </div>
    <section v-else-if="loading" role="status">正在加载活动…</section>
  </main>
</template>
