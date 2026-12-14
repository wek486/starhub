<script setup lang="ts">
import { computed, ref, onMounted, onUnmounted } from 'vue'
import { ArrowLeft, RefreshCw, ChevronRight } from 'lucide-vue-next'
import { api, profile } from './auth'
import { trade, tradeError, type Order } from './trade'
import Art from './Art.vue'
import Photo from './Photo.vue'
import './orders.css'

const { route } = defineProps<{ route: string }>()
const [, side, orderId] = route.split('/')
const role = side === 'seller' ? 'seller' : 'buyer'
const orders = ref<Order[]>([]),
  current = ref<Order>()
const loading = ref(false),
  sending = ref(false),
  failure = ref(''),
  now = ref(Date.now())
const seller = computed(() => current.value?.sellerId === profile.value?.id)
const labels = {
  RESERVED: '已预约',
  HANDED_OVER: '待确认收货',
  CANCELLED: '已取消',
  EXPIRED: '预约超时',
  MANUAL_REVIEW: '待人工处理',
  COMPLETED: '已完成',
}
const notices = ref<{ orderId:string; state:keyof typeof labels; occurredAt:string; title:string; side:string }[]>([])
const prompts = {
  cancel: ['取消预约', '取消后，其他同学可以预约这件商品。'],
  handover: [
    '确认交接',
    '请在已当面交付商品并完成双方约定后确认。交接后不能直接取消。',
  ],
  confirm: [
    '确认收货',
    '请验收商品后再确认。确认后订单完成，商品将标记为已售出。',
  ],
}
const action = ref<keyof typeof prompts>('cancel')
const dialog = ref<HTMLDialogElement>()
const money = (cent: number) => (cent / 100).toFixed(2)
const time = (utc: string) =>
  new Date(utc).toLocaleString('zh-CN', { hour12: false })
const left = computed(() =>
  current.value?.expiresAt
    ? Math.max(
        0,
        Math.ceil((Date.parse(current.value.expiresAt) - now.value) / 1000),
      )
    : 0,
)
const remaining = computed(() =>
  [
    Math.floor(left.value / 3600),
    Math.floor(left.value / 60) % 60,
    left.value % 60,
  ]
    .map((n) => String(n).padStart(2, '0'))
    .join(':'),
)
const timed = computed(
  () =>
    current.value && ['RESERVED', 'HANDED_OVER'].includes(current.value.state),
)
let timer: number,
  tick = 0
const controller = new AbortController()
async function load() {
  if (loading.value || sending.value) return
  loading.value = true
  failure.value = ''
  const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(8000)])
  try {
    if (orderId)
      current.value = await api<Order>(
        '/orders/' + encodeURIComponent(orderId),
        { signal },
      )
    else {
      orders.value = await api<Order[]>('/me/orders?side=' + role, { signal })
      notices.value = await api<typeof notices.value>('/me/notices', {signal}).catch(() => [])
    }
  } catch (e) {
    failure.value =
      e instanceof Error && e.message === '404'
        ? '订单不存在或不可见'
        : '无法加载订单，请稍后重试。'
  } finally {
    loading.value = false
  }
}
onMounted(() => {
  load()
  timer = window.setInterval(() => {
    now.value = Date.now()
    if (
      ++tick % 8 === 0 &&
      !document.hidden &&
      !dialog.value?.open &&
      (!orderId || timed.value)
    )
      load()
  }, 1000)
})
onUnmounted(() => {
  controller.abort()
  clearInterval(timer)
})
function ask(next: keyof typeof prompts) {
  action.value = next
  dialog.value?.showModal()
}
async function execute() {
  if (!current.value || sending.value) return
  sending.value = true
  failure.value = ''
  try {
    current.value = await trade(
      '/orders/' + current.value.id + '/' + action.value,
    )
  } catch (e) {
    failure.value = tradeError(e)
  } finally {
    sending.value = false
    dialog.value?.close()
  }
}
</script>
<template>
  <main class="wrap trades">
    <a class="back" :href="orderId ? '#orders/' + role : '#'"
      ><ArrowLeft :size="18" />{{ orderId ? '返回订单' : '返回市集' }}</a
    >
    <div class="pub-title">
      <h1>{{ orderId ? '订单详情' : '我的订单' }}</h1>
      <button :disabled="loading || sending" @click="load">
        <RefreshCw :size="16" />刷新
      </button>
    </div>
    <details v-if="!orderId && notices.length">
      <summary>最近交易通知</summary>
      <p v-for="(n,i) in notices" :key="i">
        <a :href="'#orders/' + n.side + '/' + n.orderId">
          <small>{{ time(n.occurredAt) }}</small> · {{ n.title }} · {{ labels[n.state] }}
        </a>
      </p>
    </details>
    <nav v-if="!orderId" aria-label="订单分类">
      <a
        href="#orders/buyer"
        :aria-current="role === 'buyer' ? 'page' : undefined"
        >我买到的</a
      >
      <a
        href="#orders/seller"
        :aria-current="role === 'seller' ? 'page' : undefined"
        >我卖出的</a
      >
    </nav>
    <p v-if="failure" role="alert">{{ failure }}</p>
    <template v-if="!orderId">
      <section v-if="!orders.length && !failure">
        {{
          loading
            ? '正在加载…'
            : role === 'buyer'
              ? '还没有预约，去市集看看吧。'
              : '还没有同学预约你的商品。'
        }}
      </section>
      <a
        v-for="o in orders"
        :key="o.id"
        class="trade-row"
        :href="'#orders/' + role + '/' + o.id"
      >
        <Photo
          v-if="o.images?.length"
          :id="o.images[0].id"
          :alt="o.title"
        /><Art v-else :id="o.listingId" />
        <div>
          <h2>{{ o.title }}</h2>
          <small>{{ time(o.createdAt) }}</small>
        </div>
        <div>
          <b>{{ labels[o.state] }}</b
          ><strong>¥ {{ money(o.priceCent) }}</strong>
        </div>
        <ChevronRight :size="18" />
      </a>
    </template>
    <div v-else-if="current">
      <div class="trade-status">
        <h2>{{ labels[current.state] }}</h2>
        <template v-if="timed">
          <strong>{{ left ? remaining : '等待系统更新' }}</strong>
          <p v-if="current.state === 'RESERVED'">
            {{
              seller
                ? '面交完成后请确认交接。'
                : '请在倒计时结束前与卖家面交。'
            }}预约到期后商品会重新上架。
          </p>
          <p v-else>商品已交接，等待买家确认。逾期转人工处理。</p>
        </template>
        <p v-if="current.state === 'MANUAL_REVIEW'">
          确认期限已过，请联系平台管理员。商品仍保留在此订单中。
        </p>
      </div>
      <div class="trade-product">
        <Photo
          v-if="current.images?.length"
          :id="current.images[0].id"
          :alt="current.title"
        /><Art v-else :id="current.listingId" />
        <div>
          <h2>{{ current.title }}</h2>
          <strong>¥ {{ money(current.priceCent) }}</strong>
          <p>{{ current.description }}</p>
        </div>
      </div>
      <dl>
        <dt>订单编号</dt>
        <dd>{{ current.id }}</dd>
        <dt>预约时间</dt>
        <dd>{{ time(current.createdAt) }}</dd>
        <dt>{{ seller ? '买家' : '卖家' }}编号</dt>
        <dd>{{ seller ? current.buyerId : current.sellerId }}</dd>
      </dl>
      <div v-if="!failure && left" class="buy-actions">
        <template v-if="current.state === 'RESERVED'">
          <button :disabled="loading" @click="ask('cancel')">取消预约</button>
          <button
            v-if="seller"
            :disabled="loading"
            class="primary"
            @click="ask('handover')"
          >
            确认交接
          </button>
        </template>
        <button
          v-if="current.state === 'HANDED_OVER' && !seller"
          :disabled="loading"
          class="primary"
          @click="ask('confirm')"
        >
          确认收货
        </button>
      </div>
      <dialog
        ref="dialog"
        :aria-label="prompts[action][0]"
        @cancel="sending && $event.preventDefault()"
      >
        <h2>{{ prompts[action][0] }}</h2>
        <p>{{ prompts[action][1] }}</p>
        <div class="buy-actions">
          <button :disabled="sending" @click="dialog?.close()">返回</button
          ><button
            :disabled="sending || !left"
            class="primary"
            @click="execute"
          >
            {{ prompts[action][0] }}
          </button>
        </div>
      </dialog>
    </div>
  </main>
</template>
