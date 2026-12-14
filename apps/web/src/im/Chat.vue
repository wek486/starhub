<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { ArrowLeft, ArrowDown, Package, RotateCw, Send, WifiOff, X } from 'lucide-vue-next'
import Thumb from './Thumb.vue'
import FileBubble from './FileBubble.vue'
import {
  im,
  openConversation,
  loadOlder,
  markRead,
  sendText,
  sendCard,
  retry,
  discard,
  failure,
} from './client'
import type { Message, Pending } from './engine'
import { clock, money, stamp } from './format'

const props = defineProps<{ id: string }>()
const conv = computed(() => im.conversations.find((c) => c.id === props.id))
const t = computed(() => im.timelines[props.id])
const loading = ref(true),
  error = ref(''),
  olderBusy = ref(false),
  olderError = ref('')
const draft = ref('')
const scroller = ref<HTMLElement>()
const input = ref<HTMLTextAreaElement>()
const fresh = ref(0)
const LIMIT = 1000
const length = computed(() => [...draft.value].length)
const offline = computed(() => im.net === 'offline' || im.net === 'connecting')

type Row =
  | { kind: 'time'; key: string; text: string }
  | { kind: 'msg'; key: string; m: Message; mine: boolean }
  | { kind: 'pending'; key: string; p: Pending }

// Messages, a time line before each pause of 5 minutes or more, then unconfirmed local sends.
const rows = computed<Row[]>(() => {
  const out: Row[] = []
  let prev = 0
  for (const m of t.value?.items ?? []) {
    const at = new Date(m.createdAt).getTime()
    if (!prev || at - prev >= 5 * 60_000)
      out.push({ kind: 'time', key: 't' + m.seq, text: stamp(m.createdAt) })
    prev = at
    out.push({ kind: 'msg', key: 'm' + m.seq, m, mine: m.senderId === im.me })
  }
  for (const p of t.value?.pending ?? []) out.push({ kind: 'pending', key: 'p' + p.clientMsgId, p })
  return out
})
// Receipt on my latest message: read by the peer, delivered to one of their devices, or stored.
const lastMine = computed(() => {
  const items = t.value?.items ?? []
  for (let i = items.length - 1; i >= 0; i--) if (items[i].senderId === im.me) return items[i].seq
  return 0
})
const receipt = computed(() => {
  const seq = lastMine.value
  if (!seq) return ''
  if ((conv.value?.peerReadSeq ?? 0) >= seq) return '已读'
  if ((im.delivered[props.id] ?? 0) >= seq) return '已送达'
  return '已发送'
})

function nearBottom() {
  const el = scroller.value
  return !!el && el.scrollHeight - el.scrollTop - el.clientHeight < 80
}
function toBottom() {
  const el = scroller.value
  if (el) el.scrollTop = el.scrollHeight
  fresh.value = 0
}
function readIfSeen() {
  if (document.visibilityState === 'visible' && nearBottom()) markRead(props.id)
}

async function open() {
  loading.value = true
  error.value = ''
  try {
    await openConversation(props.id)
    loading.value = false
    await nextTick()
    toBottom()
    readIfSeen()
  } catch (e) {
    loading.value = false
    error.value =
      (e as Error).message === '404' ? '会话不存在或你无权查看' : failure(e, '会话加载失败，请重试')
  }
}

// New messages scroll the view only when the reader is already at the end. While reading older
// messages a "new messages" pill counts them instead of moving the page.
watch(
  () => t.value?.last ?? 0,
  async (last, before) => {
    if (loading.value || last <= before) return
    const stick = nearBottom()
    const incoming = (t.value?.items ?? []).slice(-(last - before)).filter((m) => m.senderId !== im.me)
    await nextTick()
    if (stick) {
      toBottom()
      readIfSeen()
    } else fresh.value += incoming.length
  },
  { flush: 'pre' },
)
watch(
  () => t.value?.pending.length ?? 0,
  async (n, before) => {
    if (n > before && nearBottom()) {
      await nextTick()
      toBottom()
    }
  },
)

async function older() {
  const el = scroller.value
  if (!el || olderBusy.value || !t.value?.hasOlder) return
  olderBusy.value = true
  olderError.value = ''
  const height = el.scrollHeight,
    top = el.scrollTop
  try {
    const added = await loadOlder(props.id)
    await nextTick()
    // Keep the message under the reader's eyes where it was.
    if (added) el.scrollTop = top + (el.scrollHeight - height)
  } catch (e) {
    olderError.value = failure(e, '历史消息加载失败')
  } finally {
    olderBusy.value = false
  }
}

function onScroll() {
  const el = scroller.value
  if (!el) return
  if (el.scrollTop < 60) void older()
  if (nearBottom()) {
    fresh.value = 0
    readIfSeen()
  }
}

function submit() {
  const text = draft.value.replace(/\r\n?/g, '\n').trim()
  if (!text || length.value > LIMIT || !conv.value?.canSend) return
  draft.value = ''
  void sendText(props.id, text)
  input.value?.focus()
}
function key(e: KeyboardEvent) {
  if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
    e.preventDefault()
    submit()
  }
}
function card() {
  const c = conv.value
  if (c?.canSend && c.listing.available) void sendCard(props.id, c.listing)
}
function visible() {
  readIfSeen()
}
onMounted(() => {
  void open()
  document.addEventListener('visibilitychange', visible)
})
onUnmounted(() => document.removeEventListener('visibilitychange', visible))
</script>
<template>
  <div class="chat">
    <div class="chat-head">
      <a href="#messages" class="chat-back" aria-label="返回会话列表"><ArrowLeft :size="20" /></a>
      <div class="chat-peer" v-if="conv">
        <b>{{ conv.peer.name }}</b>
        <small>{{ conv.role === 'BUYER' ? '卖家' : '买家' }} · 当面交易</small>
      </div>
      <a
        v-if="conv?.listing.available"
        class="chat-listing"
        :href="'#' + conv.listing.id"
        :aria-label="'查看商品 ' + conv.listing.title"
      >
        <Thumb :listing="conv.listing.id" :image="conv.listing.image" :alt="conv.listing.title" />
        <span
          ><span class="title">{{ conv.listing.title }}</span
          ><b>¥ {{ money(conv.listing.priceCent) }}</b></span
        >
      </a>
      <div v-else-if="conv" class="chat-listing gone">
        <Thumb :listing="conv.listing.id" :image="conv.listing.image" :alt="conv.listing.title" />
        <span
          ><span class="title">{{ conv.listing.title }}</span><small>商品不可见</small></span
        >
      </div>
    </div>
    <p v-if="conv?.notice" class="chat-notice" role="status">{{ conv.notice }}</p>
    <p v-if="offline && !loading" class="chat-offline" role="status">
      <WifiOff :size="16" />实时连接已断开，正在重新连接；恢复后会自动补齐消息。
    </p>
    <div ref="scroller" class="chat-scroll" @scroll.passive="onScroll" aria-live="polite">
      <p v-if="loading" class="chat-state">正在加载消息…</p>
      <p v-else-if="error" class="chat-state" role="alert">
        {{ error }} <button @click="open">重试</button>
      </p>
      <template v-else>
        <div class="chat-older">
          <button v-if="olderError" @click="older">{{ olderError }}，重试</button>
          <button v-else-if="t?.hasOlder" :disabled="olderBusy" @click="older">
            {{ olderBusy ? '正在加载…' : '加载更早的消息' }}
          </button>
          <small v-else-if="rows.length">没有更早的消息了</small>
          <small v-else>还没有消息，说点什么吧</small>
        </div>
        <template v-for="r in rows" :key="r.key">
          <div v-if="r.kind === 'time'" class="chat-time">{{ r.text }}</div>
          <div
            v-else-if="r.kind === 'msg'"
            class="bubble-row"
            :class="{ mine: r.mine }"
            :data-seq="r.m.seq"
          >
            <a
              v-if="r.m.type === 'LISTING_CARD' && r.m.card"
              class="bubble card"
              :href="'#' + r.m.card.listingId"
            >
              <Thumb :listing="r.m.card.listingId" :image="r.m.card.image" :alt="r.m.card.title" />
              <span
                ><span class="title">{{ r.m.card.title }}</span
                ><b>¥ {{ money(r.m.card.priceCent) }}</b
                ><small>发送时价格 · 点击查看最新状态</small></span
              >
            </a>
            <FileBubble v-else-if="r.m.type === 'FILE' && r.m.file" :file="r.m.file" />
            <div v-else class="bubble" :title="clock(r.m.createdAt)">{{ r.m.text }}</div>
            <!-- Times live in the separators; only my latest message carries its receipt. -->
            <small v-if="r.mine && r.m.seq === lastMine" class="meta-line"
              >{{ clock(r.m.createdAt) }} · {{ receipt }}</small
            >
          </div>
          <div v-else class="bubble-row mine" :class="r.p.state">
            <div v-if="r.p.type === 'LISTING_CARD' && r.p.card" class="bubble card">
              <Thumb :listing="r.p.card.listingId" :image="r.p.card.image" :alt="r.p.card.title" />
              <span
                ><span class="title">{{ r.p.card.title }}</span
                ><b>¥ {{ money(r.p.card.priceCent) }}</b></span
              >
            </div>
            <div v-else class="bubble">{{ r.p.text }}</div>
            <small v-if="r.p.state === 'sending'" class="meta-line">发送中…</small>
            <small v-else class="meta-line failed" role="alert"
              >{{ r.p.error }}
              <button @click="retry(id, r.p.clientMsgId)"><RotateCw :size="14" />重试</button>
              <button @click="discard(id, r.p.clientMsgId)" aria-label="删除这条未发送的消息">
                <X :size="14" /></button
            ></small>
          </div>
        </template>
      </template>
    </div>
    <button v-if="fresh" class="chat-fresh" @click="toBottom">
      <ArrowDown :size="16" />{{ fresh }} 条新消息
    </button>
    <form class="composer" @submit.prevent="submit">
      <template v-if="conv?.canSend !== false">
        <button
          type="button"
          class="tool"
          :disabled="!conv?.listing.available || !conv?.canSend"
          title="发送商品卡片"
          aria-label="发送商品卡片"
          @click="card"
        >
          <Package :size="20" />
        </button>
        <label class="field"
          ><textarea
            ref="input"
            v-model="draft"
            rows="1"
            placeholder="输入消息，Enter 发送"
            title="Enter 发送，Shift+Enter 换行"
            aria-label="输入消息"
            @keydown="key"
          ></textarea
          ><small v-if="length > LIMIT * 0.8" :class="{ over: length > LIMIT }"
            >{{ length }}/{{ LIMIT }}</small
          ></label
        >
        <button
          type="submit"
          class="primary send"
          :disabled="!draft.trim() || length > LIMIT || !conv"
        >
          <Send :size="17" />发送
        </button>
      </template>
      <p v-else class="closed">{{ conv?.notice || '该会话暂不能发送消息' }}</p>
    </form>
  </div>
</template>
