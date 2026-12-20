<script setup lang="ts">
// V0.14 notification center: one inbox for orders, errands, community and account security.
import { computed, onMounted, ref } from 'vue'
import { ArrowLeft, Bell, CheckCheck } from 'lucide-vue-next'
import { api } from './auth'
import { notices, refreshUnread, type Notice, type NoticePage, type Unread } from './notices'

const KINDS = [
  ['ALL', '全部'],
  ['ORDER', '交易'],
  ['ERRAND', '跑腿'],
  ['COMMUNITY', '社区'],
  ['SECURITY', '账号安全'],
] as const
const kind = ref<(typeof KINDS)[number][0]>('ALL')
const items = ref<Notice[]>([])
const next = ref<string | null>(null)
const loading = ref(false)
const failed = ref('')

async function load(more = false) {
  loading.value = true
  failed.value = ''
  try {
    const q = new URLSearchParams({ kind: kind.value, limit: '20' })
    if (more && next.value) q.set('before', next.value)
    const page = await api<NoticePage>('/me/notifications?' + q)
    items.value = more ? [...items.value, ...page.items] : page.items
    next.value = page.nextBefore
    notices.unread = page.unread
  } catch {
    failed.value = '通知加载失败，请稍后重试'
  } finally {
    loading.value = false
  }
}

async function readAll() {
  if (!items.value.length) return
  notices.unread = await api<Unread>('/me/notifications/read', {
    method: 'POST',
    body: JSON.stringify({ upTo: items.value[0].id, kind: kind.value }),
  })
  items.value = items.value.map((n) => ({ ...n, read: true }))
}

function pick(k: typeof kind.value) {
  kind.value = k
  load()
}

const unreadHere = computed(() =>
  kind.value === 'ALL' ? notices.unread.total : (notices.unread.byKind[kind.value] ?? 0),
)

/** Where a notice leads on the web; errands and posts live in the mini program. */
function target(n: Notice) {
  const [type, a, b] = n.link.split(':')
  if (type === 'order') return '#orders/' + a + '/' + b
  return ''
}

async function open(n: Notice) {
  if (!n.read) {
    notices.unread = await api<Unread>('/me/notifications/read', {
      method: 'POST',
      body: JSON.stringify({ id: n.id }),
    }).catch(() => notices.unread)
    items.value = items.value.map((x) => (x.id === n.id ? { ...x, read: true } : x))
  }
  // V0.24: sign-in and security notices open the account center.
  if (n.link === 'devices' || n.link === 'security') location.hash = 'account/security'
  else if (target(n)) location.hash = target(n)
}

const when = (iso: string) =>
  new Date(iso).toLocaleString('zh-CN', { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' })

onMounted(() => {
  load()
  refreshUnread()
})
</script>

<template>
  <main class="wrap notices-page">
    <a class="back" href="#"><ArrowLeft :size="20" />返回市集</a>
    <div class="notices-head">
      <h1>通知<small v-if="notices.unread.total">{{ notices.unread.total }} 条未读</small></h1>
      <button class="ghost" :disabled="!unreadHere" data-test="read-all" @click="readAll">
        <CheckCheck :size="18" />全部标为已读
      </button>
    </div>
    <nav class="notice-kinds" aria-label="通知分类">
      <button v-for="[k, label] in KINDS" :key="k" :aria-current="kind === k ? 'page' : undefined"
        :data-test="'kind-' + k" @click="pick(k)">
        {{ label }}<span v-if="k !== 'ALL' && notices.unread.byKind[k]" class="count">{{ notices.unread.byKind[k] }}</span>
      </button>
    </nav>
    <p v-if="failed" role="alert">{{ failed }}</p>
    <ul class="notice-list">
      <li v-for="n in items" :key="n.id" :class="{ unread: !n.read }" data-test="notice-row" :data-kind="n.kind">
        <button type="button" @click="open(n)">
          <span class="notice-kind">{{ KINDS.find(([k]) => k === n.kind)?.[1] }}</span>
          <span class="notice-main">
            <b>{{ n.title }}</b>
            <span>{{ n.body }}</span>
          </span>
          <time :datetime="n.createdAt">{{ when(n.createdAt) }}</time>
          <small v-if="n.link.startsWith('errand:') || n.link.startsWith('post:')" class="notice-hint">在小程序查看</small>
        </button>
      </li>
    </ul>
    <div v-if="!items.length && !loading && !failed" class="notice-empty"><Bell :size="28" />暂时没有通知</div>
    <button v-if="next" class="ghost more" :disabled="loading" data-test="notice-more" @click="load(true)">
      {{ loading ? '加载中…' : '加载更多' }}
    </button>
  </main>
</template>
