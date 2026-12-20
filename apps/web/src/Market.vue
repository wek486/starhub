<script setup lang="ts">
import { computed, nextTick, ref, watch, onMounted, onUnmounted } from 'vue'
import {
  Search,
  MapPin,
  UserCircle,
  ArrowLeft,
  ArrowUpDown,
  Heart,
  Star,
  MessageCircle,
  Bell,
} from 'lucide-vue-next'
import Art from './Art.vue'
import Photo from './Photo.vue'
import Publishing from './Publishing.vue'
import Orders from './Orders.vue'
import Coupons from './Coupons.vue'
import Merchant from './Merchant.vue'
import Notices from './Notices.vue'
import Account from './Account.vue'
import UserPage from './UserPage.vue'
import Avatar from './Avatar.vue'
import { notices, refreshUnread, watchUnread } from './notices'
import Messages from './im/Messages.vue'
import { im, start as startChat, stop as stopChat, openListing, failure as chatFailure } from './im/client'
import { badge } from './im/format'
import { trade, tradeError } from './trade'
import { api, profile } from './auth'
import './search.css'
import './im/im.css'

type Segment = { text: string; hit: boolean }
type Highlight = {
  title: Segment[]
  description: Segment[]
  titleHit: boolean
  descriptionHit: boolean
}
type Item = {
  version: number
  sellerId: string | null
  images?: { id: string }[]
  id: string
  title: string
  priceCent: number
  categoryName: string
  description: string
  highlight?: Highlight | null
}
type Results = {
  items: Item[]
  degraded: boolean
  nextCursor: string | null
  reset: boolean
  sort: string
  total: number | null
}
type Suggestion = { id: string; title: string }
type Category = { id: string; name: string }

const PAGE = 20
// Campus ordering lives in the mobile H5 app; servers that turn it on build the web app with VITE_DINING=1.
const dining = import.meta.env.VITE_DINING === '1'
const user = computed(() => profile.value!.id)
const campus = computed(() => profile.value!.campusName)
const id = ref(location.hash.slice(1))
const publishing = computed(() => ['publish', 'mine'].includes(id.value))
const orders = computed(
  () => id.value === 'orders' || id.value.startsWith('orders/'),
)
const coupons = computed(
  () =>
    id.value === 'coupons' ||
    id.value === 'vouchers' ||
    id.value.startsWith('coupons/'),
)
// V0.8: the merchant page is restricted by the server; the link is only shown to shop staff.
const merchant = computed(() => id.value === 'merchant')
// V0.14: #notices, the notification center.
const noticePage = computed(() => id.value === 'notices')
// V0.24: #account, #account/security, #account/privacy and #user/{id}.
const accountPage = computed(() => id.value === 'account' || id.value.startsWith('account/'))
const homepage = computed(() => (id.value.startsWith('user/') ? id.value.slice(5) : ''))
const stopUnread = watchUnread()
watch(id, () => refreshUnread())
// V0.9: #messages and #messages/{conversationId}. The chat connection lives as long as this page,
// which App.vue keys by the signed-in user, so switching accounts starts from an empty state.
const messages = computed(
  () => id.value === 'messages' || id.value.startsWith('messages/'),
)
startChat(profile.value!.id)
const contacting = ref(false),
  contactError = ref('')
async function contact() {
  const item = detail.value
  if (!item || contacting.value) return
  contactError.value = ''
  contacting.value = true
  try {
    const c = await openListing(item.id)
    if (id.value === item.id) location.hash = 'messages/' + c.id
  } catch (e) {
    contactError.value = chatFailure(e, '暂时无法联系卖家，请稍后重试')
  } finally {
    contacting.value = false
  }
}
const staff = ref(false)
api<{ shops: unknown[] }>('/merchant/me')
  .then((me) => (staff.value = me.shops.length > 0))
  .catch(() => (staff.value = false))
const confirmReserve = ref<HTMLDialogElement>()
const reserving = ref(false),
  reserveError = ref('')
async function reserve() {
  const item = detail.value
  if (!item || reserving.value) return
  reserveError.value = ''
  reserving.value = true
  try {
    const order = await trade('/orders', {
      listingId: item.id,
      expectedVersion: item.version,
    })
    confirmReserve.value?.close()
    if (id.value === item.id) location.hash = 'orders/buyer/' + order.id
  } catch (e) {
    reserveError.value = tradeError(e)
  } finally {
    reserving.value = false
  }
}
const slide = ref(0)
const list = ref<Item[]>([]),
  detail = ref<Item>(),
  loading = ref(false),
  loadingMore = ref(false),
  error = ref(''),
  moreError = ref('')
const degraded = ref(false),
  restarted = ref(false),
  expired = ref(false)
const total = ref<number | null>(null)
const nextCursor = ref<string | null>(null)
const query = ref(''),
  category = ref('全部'),
  order = ref('latest'),
  minYuan = ref(''),
  maxYuan = ref(''),
  onlySaved = ref(false)
const categories = ref<Category[]>([
  { id: '1', name: '数码' },
  { id: '2', name: '书籍' },
  { id: '3', name: '生活' },
  { id: '4', name: '运动' },
])
const saved = ref<string[]>([])
const hiddenSaved = ref(0)
const money = (p: number) => Number((p / 100).toFixed(2))
function favorite(key: string) {
  saved.value = saved.value.includes(key)
    ? saved.value.filter((x) => x !== key)
    : [...saved.value, key]
  localStorage.setItem('saved-' + user.value, JSON.stringify(saved.value))
  if (onlySaved.value && !id.value)
    list.value = list.value.filter((x) => saved.value.includes(x.id))
}

function cents(value: string) {
  const text = value.trim()
  if (!text) return undefined
  const yuan = Number(text)
  return Number.isFinite(yuan) && yuan >= 0
    ? Math.round(yuan * 100)
    : Number.NaN
}
const priceError = computed(() => {
  const min = cents(minYuan.value),
    max = cents(maxYuan.value)
  if (Number.isNaN(min) || Number.isNaN(max)) return '请输入有效价格'
  if ((min ?? 0) > 99999999 || (max ?? 0) > 99999999) return '价格超出范围'
  if (min !== undefined && max !== undefined && min > max)
    return '最低价不能高于最高价'
  return ''
})
// Every server-side criterion. A change starts a new search from the first page.
const criteria = computed(() => {
  const params = new URLSearchParams()
  const q = query.value.trim()
  if (q) params.set('q', q)
  const cat = categories.value.find((c) => c.name === category.value)
  if (cat) params.set('categoryId', cat.id)
  const min = cents(minYuan.value),
    max = cents(maxYuan.value)
  if (min !== undefined && !Number.isNaN(min))
    params.set('minPriceCent', String(min))
  if (max !== undefined && !Number.isNaN(max))
    params.set('maxPriceCent', String(max))
  params.set('sort', order.value === 'relevance' && !q ? 'latest' : order.value)
  params.set('size', String(PAGE))
  return params.toString()
})
let loadedCriteria = ''
let listScroll = 0

function toggleSaved() {
  onlySaved.value = !onlySaved.value
  location.hash = ''
  if (id.value === '') load()
}
function searchList() {
  onlySaved.value = false
  if (id.value) location.hash = ''
}
function reset() {
  query.value = ''
  category.value = '全部'
  minYuan.value = ''
  maxYuan.value = ''
  onlySaved.value = false
  order.value = 'latest'
}
function route() {
  const next = location.hash.slice(1)
  if (!id.value) listScroll = window.scrollY
  id.value = next
  if (next) window.scrollTo(0, 0)
}
window.addEventListener('hashchange', route)

let active: AbortController | undefined
let debounce = 0
// Close the server-side point in time as soon as its result set is abandoned.
function release() {
  const cursor = nextCursor.value
  nextCursor.value = null
  if (cursor)
    api('/search/release', {
      method: 'POST',
      body: JSON.stringify({ cursor }),
    }).catch(() => {})
}
watch(criteria, () => {
  clearTimeout(debounce)
  if (id.value || onlySaved.value || priceError.value) return
  active?.abort()
  debounce = window.setTimeout(load, 250)
})

// Suggestions: debounce, cancel the previous request and ignore any late answer.
const suggestions = ref<Suggestion[]>([])
let suggestTimer = 0,
  suggestSeq = 0
let suggestCtrl: AbortController | undefined
watch(query, (value) => {
  if (!value.trim() && order.value === 'relevance') order.value = 'latest'
  clearTimeout(suggestTimer)
  suggestCtrl?.abort()
  const q = value.trim()
  const seq = ++suggestSeq
  suggestions.value = []
  if (!q || id.value) return
  suggestTimer = window.setTimeout(async () => {
    const ctrl = (suggestCtrl = new AbortController())
    try {
      const data = await api<{ items: Suggestion[] }>(
        '/search/suggest?q=' + encodeURIComponent(q),
        { signal: AbortSignal.any([ctrl.signal, AbortSignal.timeout(4000)]) },
      )
      if (seq === suggestSeq) suggestions.value = data.items
    } catch {
      if (seq === suggestSeq) suggestions.value = []
    }
  }, 200)
})

const sentinel = ref<HTMLElement>()
let observer: IntersectionObserver | undefined
onMounted(() => {
  observer = new IntersectionObserver(
    (entries) => {
      if (entries.some((e) => e.isIntersecting)) more()
    },
    { rootMargin: '300px 0px' },
  )
  api<Category[]>('/categories')
    .then((rows) => {
      if (rows.length) categories.value = rows
    })
    .catch(() => {})
})
watch(sentinel, (el, old) => {
  if (old) observer?.unobserve(old)
  if (el) observer?.observe(el)
})
onUnmounted(() => {
  clearTimeout(debounce)
  clearTimeout(suggestTimer)
  window.removeEventListener('hashchange', route)
  active?.abort()
  suggestCtrl?.abort()
  observer?.disconnect()
  release()
  stopChat()
  stopUnread()
})

function failure(e: unknown) {
  if (e instanceof Error && e.message === '404')
    return '该商品已下架或不属于当前校区'
  if (e instanceof Error && 'reason' in e && typeof e.reason === 'string' && e.message === '400')
    return e.reason
  return '暂时无法加载商品，请检查网络或服务状态'
}

async function fetchPage(cursor: string | null, signal: AbortSignal) {
  return api<Results>(
    '/search/listings?' +
      criteria.value +
      (cursor ? '&cursor=' + encodeURIComponent(cursor) : ''),
    { signal: AbortSignal.any([signal, AbortSignal.timeout(8000)]) },
  )
}

function apply(data: Results, append: boolean) {
  // reset: search went down mid-way and MySQL restarted from the first page.
  list.value = append && !data.reset ? [...list.value, ...data.items] : data.items
  degraded.value = data.degraded
  restarted.value = data.reset
  if (!append || data.reset) total.value = data.total
  nextCursor.value = data.nextCursor
}

async function loadSaved(signal: AbortSignal) {
  const ids = saved.value.slice(-60).reverse()
  const found: Item[] = []
  for (let i = 0; i < ids.length; i += 6) {
    const batch = await Promise.all(
      ids.slice(i, i + 6).map((key) =>
        api<Item>('/listings/' + encodeURIComponent(key), { signal }).catch(
          (e) => {
            if (signal.aborted) throw e
            return null
          },
        ),
      ),
    )
    found.push(...batch.filter((x): x is Item => !!x))
  }
  hiddenSaved.value = ids.length - found.length
  return found
}

async function load() {
  active?.abort()
  clearTimeout(debounce)
  slide.value = 0
  reserveError.value = ''
  contactError.value = ''
  if (publishing.value || orders.value || coupons.value || merchant.value || messages.value) {
    loadedCriteria = ''
    return
  }
  // Returning from a detail page keeps the loaded list and its scroll position.
  if (!id.value && !onlySaved.value && loadedCriteria === criteria.value && list.value.length && !error.value) {
    loading.value = false
    detail.value = undefined
    await nextTick()
    window.scrollTo(0, listScroll)
    return
  }
  const ctrl = (active = new AbortController())
  loading.value = true
  error.value = ''
  moreError.value = ''
  expired.value = false
  detail.value = undefined
  try {
    if (id.value) {
      const item = await api<Item>('/listings/' + encodeURIComponent(id.value), {
        signal: AbortSignal.any([ctrl.signal, AbortSignal.timeout(8000)]),
      })
      if (!ctrl.signal.aborted) detail.value = item
    } else if (onlySaved.value) {
      const items = await loadSaved(ctrl.signal)
      if (!ctrl.signal.aborted) {
        release()
        list.value = items
        total.value = items.length
        degraded.value = restarted.value = false
        loadedCriteria = ''
      }
    } else {
      release()
      const wanted = criteria.value
      const data = await fetchPage(null, ctrl.signal)
      if (!ctrl.signal.aborted) {
        apply(data, false)
        loadedCriteria = wanted
        window.scrollTo(0, 0)
      }
    }
  } catch (e) {
    if (!ctrl.signal.aborted) {
      error.value = failure(e)
      loadedCriteria = ''
    }
  } finally {
    if (!ctrl.signal.aborted) loading.value = false
  }
}

async function more() {
  const cursor = nextCursor.value
  if (!cursor || loading.value || loadingMore.value || id.value || onlySaved.value) return
  const ctrl = (active = new AbortController())
  const wanted = criteria.value
  loadingMore.value = true
  moreError.value = ''
  try {
    const data = await fetchPage(cursor, ctrl.signal)
    if (!ctrl.signal.aborted && wanted === criteria.value) apply(data, true)
  } catch (e) {
    if (ctrl.signal.aborted) return
    if (e instanceof Error && e.message === '410') {
      expired.value = true
      nextCursor.value = null
    } else moreError.value = failure(e)
  } finally {
    loadingMore.value = false
  }
}

function again() {
  loadedCriteria = ''
  load()
}

watch(
  [user, id],
  () => {
    saved.value = JSON.parse(
      localStorage.getItem('saved-' + user.value) || '[]',
    )
    load()
  },
  { immediate: true },
)
const countText = computed(() => {
  if (onlySaved.value) return list.value.length + ' 件闲置'
  if (total.value !== null && !degraded.value)
    return '约 ' + total.value + ' 件闲置'
  return '已加载 ' + list.value.length + ' 件'
})
</script>
<template>
  <header>
    <div class="wrap bar">
      <a href="#" class="brand" @click="reset"
        ><Star fill="currentColor" :size="29" />星集 <b>StarHub</b></a
      >
      <span class="campus"><MapPin :size="17" />{{ campus }}</span>
      <label class="search"
        ><Search :size="20" /><input
          v-model="query"
          placeholder="搜索本校闲置"
          aria-label="搜索本校闲置"
          type="search"
          maxlength="100"
          autocomplete="off"
          list="suggestions"
          @input="searchList"
      /><datalist v-if="suggestions.length && !id" id="suggestions">
          <option
            v-for="s in suggestions"
            :key="s.id"
            :value="s.title"
          /> </datalist
      ></label>
      <button class="saved" :class="{ active: onlySaved }" @click="toggleSaved">
        <Heart :size="19" :fill="onlySaved ? 'currentColor' : 'none'" />收藏
        <span>{{ saved.length }}</span>
      </button>
      <a
        href="#messages"
        class="inbox-link"
        :aria-label="im.total ? '消息，' + im.total + ' 条未读' : '消息'"
        data-testid="inbox-link"
        ><MessageCircle :size="21" /><span>消息</span
        ><span v-if="im.total" class="dot" data-testid="unread-badge">{{
          badge(im.total)
        }}</span></a
      >
      <a
        href="#notices"
        class="inbox-link"
        :aria-label="notices.unread.total ? '通知，' + notices.unread.total + ' 条未读' : '通知'"
        data-test="notice-link"
        ><Bell :size="20" /><span>通知</span
        ><span v-if="notices.unread.total" class="dot" data-test="notice-badge">{{
          badge(notices.unread.total)
        }}</span></a
      >
      <a href="#account" aria-label="个人中心" class="account" data-test="account-link">
        <Avatar v-if="profile?.avatar" :id="profile.avatar" :name="profile.nickname || profile.username" :size="26" /><UserCircle v-else :size="22" /><span>{{ profile?.nickname || profile?.username }}</span>
      </a>
    </div>
  </header>
  <Publishing v-if="publishing" :key="id" />
  <Orders v-else-if="orders" :route="id" :key="id" />
  <Coupons v-else-if="coupons" :route="id" :key="id" />
  <Merchant v-else-if="merchant" :key="id" />
  <Notices v-else-if="noticePage" />
  <Account v-else-if="accountPage" :route="id" />
  <UserPage v-else-if="homepage" :user-id="homepage" />
  <Messages v-else-if="messages" :route="id" />
  <main v-else class="wrap">
    <a v-if="id" class="back" href="#"><ArrowLeft :size="20" />返回市集</a>
    <template v-else>
      <div class="pub-title">
        <h1>
          {{ onlySaved ? '我的收藏' : '校园市集' }}
          <small>{{ countText }}</small>
        </h1>
        <a href="#coupons">限量领券</a>
        <a v-if="dining" href="/h5/#/pages/dining/index" data-test="dining-link">校园点单</a>
        <a v-if="staff" href="#merchant">门店核销</a>
        <a v-else href="#merchant">商家入驻</a>
        <a href="#orders/buyer">我的订单</a>
        <a href="#mine">我的发布</a
        ><a href="#publish" class="primary">发布闲置</a>
      </div>
      <p v-if="degraded" class="notice" role="status">
        搜索服务暂不可用，已切换到基础搜索，仅按最新发布排序。
        <template v-if="restarted">已从第一页重新加载。</template>
      </p>
      <p v-if="onlySaved && hiddenSaved" class="notice">
        {{ hiddenSaved }} 件收藏已下架或不可见，未显示。
      </p>
      <nav v-if="!onlySaved" aria-label="筛选">
        <button
          v-for="cat in ['全部', ...categories.map((c) => c.name)]"
          :key="cat"
          :aria-pressed="category === cat"
          @click="category = cat"
        >
          {{ cat }}
        </button>
        <label class="sort"
          ><ArrowUpDown :size="16" /><select aria-label="排序" v-model="order">
            <option value="latest">最新发布</option>
            <option value="relevance" :disabled="!query.trim()">
              相关度
            </option>
            <option value="price_asc">价格升序</option>
            <option value="price_desc">价格降序</option>
          </select></label
        >
      </nav>
      <div v-if="!onlySaved" class="price-range">
        <label
          >¥<input
            v-model="minYuan"
            inputmode="decimal"
            aria-label="最低价（元）"
            placeholder="最低价"
        /></label>
        <span aria-hidden="true">—</span>
        <label
          >¥<input
            v-model="maxYuan"
            inputmode="decimal"
            aria-label="最高价（元）"
            placeholder="最高价"
        /></label>
        <small v-if="priceError" role="alert">{{ priceError }}</small>
        <button
          v-else-if="minYuan || maxYuan"
          @click="(minYuan = ''), (maxYuan = '')"
        >
          清除价格
        </button>
      </div>
    </template>
    <section v-if="loading" role="status">正在加载商品…</section>
    <section v-else-if="error" role="alert">
      {{ error }} <button @click="again">重试</button>
    </section>
    <article v-else-if="detail" class="detail">
      <div v-if="detail.images?.length" class="gallery">
        <Photo :id="detail.images[slide].id" :alt="detail.title" />
        <div v-if="detail.images.length > 1">
          <button
            v-for="(pic, n) in detail.images"
            :key="pic.id"
            :aria-pressed="n === slide"
            @click="slide = n"
          >
            <Photo :id="pic.id" :alt="'商品图 ' + (n + 1)" />
          </button>
        </div>
      </div>
      <Art v-else :id="detail.id" />
      <div>
        <small>{{ campus }} · {{ detail.categoryName }}</small>
        <h1>{{ detail.title }}</h1>
        <strong>¥ {{ money(detail.priceCent) }}</strong>
        <p>{{ detail.description }}</p>
        <div class="buy-actions">
          <button
            v-if="detail.sellerId && detail.sellerId !== user"
            class="primary"
            @click="confirmReserve?.showModal()"
          >
            立即预约
          </button>
          <button
            v-if="detail.sellerId && detail.sellerId !== user"
            class="contact"
            :disabled="contacting"
            @click="contact"
          >
            <MessageCircle :size="18" />{{ contacting ? '正在打开…' : '联系卖家' }}
          </button>
          <a v-else-if="detail.sellerId === user" href="#orders/seller"
            >查看我的卖单</a
          >
          <small v-else>展示商品，暂不可预约</small>
          <a v-if="detail.sellerId && detail.sellerId !== user" :href="'#user/' + detail.sellerId" data-test="seller-home"
            >卖家主页</a
          >
          <button @click="favorite(detail.id)">
            <Heart :size="19" />{{
              saved.includes(detail.id) ? '取消收藏' : '收藏商品'
            }}
          </button>
        </div>
        <p v-if="contactError" class="contact-error" role="alert">
          {{ contactError }}
        </p>
        <dialog
          ref="confirmReserve"
          aria-label="确认预约"
          @cancel="reserving && $event.preventDefault()"
        >
          <h2>确认预约</h2>
          <p>{{ detail.title }} · ¥ {{ money(detail.priceCent) }}</p>
          <p>商品将为你保留 15 分钟。请与卖家当面交接，平台不代收款。</p>
          <p v-if="reserveError" role="alert">{{ reserveError }}</p>
          <div class="buy-actions">
            <button :disabled="reserving" @click="confirmReserve?.close()">
              返回
            </button>
            <button v-if="reserveError" class="primary" @click="again">
              刷新商品
            </button>
            <button
              v-else
              class="primary"
              :disabled="reserving"
              @click="reserve"
            >
              确认预约
            </button>
          </div>
          <a v-if="reserveError" href="#orders/buyer">检查我的订单</a>
        </dialog>
      </div>
    </article>
    <section v-else-if="!list.length">
      {{ onlySaved ? '还没有可见的收藏' : '没有符合条件的商品' }}
      <button @click="reset">查看全部</button>
    </section>
    <template v-else>
      <div class="grid">
        <article v-for="item in list" :key="item.id">
          <a :href="'#' + item.id"
            ><Photo
              v-if="item.images?.length"
              :id="item.images[0].id"
              :alt="item.title"
            /><Art v-else :id="item.id" />
            <h2>
              <template v-if="item.highlight?.titleHit"
                ><template
                  v-for="(part, n) in item.highlight.title"
                  :key="n"
                  ><mark v-if="part.hit">{{ part.text }}</mark
                  ><template v-else>{{ part.text }}</template></template
                ></template
              ><template v-else>{{ item.title }}</template>
            </h2>
            <p
              v-if="item.highlight?.descriptionHit && !item.highlight.titleHit"
              class="excerpt"
            >
              <template v-for="(part, n) in item.highlight.description" :key="n"
                ><mark v-if="part.hit">{{ part.text }}</mark
                ><template v-else>{{ part.text }}</template></template
              >
            </p>
            <div class="meta">
              <strong>¥ {{ money(item.priceCent) }}</strong
              ><small>{{ item.categoryName }}</small>
            </div></a
          >
          <button
            class="like"
            :aria-label="'收藏' + item.title"
            :aria-pressed="saved.includes(item.id)"
            @click="favorite(item.id)"
          >
            <Heart
              :size="18"
              :fill="saved.includes(item.id) ? 'currentColor' : 'none'"
            />
          </button>
        </article>
      </div>
      <div v-if="!onlySaved" class="more">
        <p v-if="expired" role="alert">
          搜索结果已过期，请重新搜索。
          <button @click="again">重新搜索</button>
        </p>
        <p v-else-if="moreError" role="alert">
          {{ moreError }} <button @click="more">重试</button>
        </p>
        <template v-else-if="nextCursor">
          <span ref="sentinel" aria-hidden="true"></span>
          <button :disabled="loadingMore" @click="more">
            {{ loadingMore ? '正在加载…' : '加载更多' }}
          </button>
        </template>
        <small v-else>已经到底了</small>
      </div>
    </template>
    <footer>本地演示 · {{ campus }} · 商品插画仅供示意，收藏保存在本机</footer>
  </main>
</template>
