<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { listen } from '@tauri-apps/api/event'
import ProductPanel from './ProductPanel.vue'
import FileBubble from './FileBubble.vue'
import {
  closeConversation,
  discard,
  failure,
  im,
  loadOlder,
  markRead,
  openConversation,
  retry,
  sendCard,
  sendDroppedFile,
  sendFile,
  sendText,
} from '../im/client'
import type { Message, Pending } from '../im/engine'
import { clock, money, stamp } from '../im/format'
import type { ChosenFile } from '../api'

const props = defineProps<{ id: string }>()
const conv = computed(() => im.conversations.find((c) => c.id === props.id))
const t = computed(() => im.timelines[props.id])
const loading = ref(true)
const error = ref('')
const olderBusy = ref(false)
const olderError = ref('')
const draft = ref('')
const dragging = ref(false)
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
    if (!prev || at - prev >= 5 * 60_000) out.push({ kind: 'time', key: 't' + m.seq, text: stamp(m.createdAt) })
    prev = at
    out.push({ kind: 'msg', key: 'm' + m.seq, m, mine: m.senderId === im.me })
  }
  for (const p of t.value?.pending ?? []) out.push({ kind: 'pending', key: 'p' + p.clientMsgId, p })
  return out
})
const lastMine = computed(() => {
  const items = t.value?.items ?? []
  for (let i = items.length - 1; i >= 0; i--) if (items[i].senderId === im.me) return items[i].seq
  return 0
})
// No push socket means no "delivered" signal; the receipt only distinguishes sent from read.
const receipt = computed(() => {
  const seq = lastMine.value
  if (!seq) return ''
  return (conv.value?.peerReadSeq ?? 0) >= seq ? '已读' : '已发送'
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
  if (document.hasFocus() && nearBottom()) markRead(props.id)
}

const arriving = ref(0)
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
    error.value = (e as { message?: string })?.message === '404' ? '会话不存在或你无权查看' : failure(e, '会话加载失败，请重试')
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
    if (stick && incoming.length) arriving.value = incoming[incoming.length - 1].seq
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
  const height = el.scrollHeight
  const top = el.scrollTop
  try {
    const added = await loadOlder(props.id)
    await nextTick()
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
function attach() {
  if (conv.value?.canSend) void sendFile(props.id)
}
function onDragOver(e: DragEvent) {
  e.preventDefault()
  if (conv.value?.canSend) dragging.value = true
}
function onDragLeave() {
  dragging.value = false
}
function onDrop(e: DragEvent) {
  e.preventDefault()
  dragging.value = false
}
function visible() {
  readIfSeen()
}

let unlisten: (() => void) | undefined
onMounted(async () => {
  void open()
  document.addEventListener('visibilitychange', visible)
  window.addEventListener('focus', visible)
  unlisten = await listen<ChosenFile[]>('files-dropped', (e) => {
    if (!conv.value?.canSend) return
    for (const f of e.payload) void sendDroppedFile(props.id, f)
  })
})
onUnmounted(() => {
  document.removeEventListener('visibilitychange', visible)
  window.removeEventListener('focus', visible)
  closeConversation(props.id)
  unlisten?.()
})
</script>
<template>
  <div class="chat" @dragover="onDragOver" @dragleave="onDragLeave" @drop="onDrop">
    <div class="chat-head">
      <div v-if="conv" class="chat-peer">
        <b>{{ conv.peer.name }}</b>
        <small>{{ conv.role === 'BUYER' ? '卖家' : '买家' }} · 当面交易</small>
      </div>
    </div>
    <div class="chat-body">
      <div class="chat-main">
        <p v-if="conv?.notice" class="chat-notice" role="status">{{ conv.notice }}</p>
        <p v-if="offline && !loading" class="chat-offline" role="status">
          正在离线查看，网络恢复后会自动补齐消息
        </p>
        <div ref="scroller" class="chat-scroll" @scroll.passive="onScroll" aria-live="polite">
          <p v-if="loading" class="chat-state">正在加载消息…</p>
          <p v-else-if="error" class="chat-state" role="alert">
            {{ error }} <button type="button" @click="open">重试</button>
          </p>
          <template v-else>
            <div class="chat-older">
              <button v-if="olderError" type="button" @click="older">{{ olderError }}，重试</button>
              <button v-else-if="t?.hasOlder" type="button" :disabled="olderBusy" @click="older">
                {{ olderBusy ? '正在加载…' : '加载更早的消息' }}
              </button>
              <small v-else-if="rows.length">没有更早的消息了</small>
              <small v-else>还没有消息，说点什么吧</small>
            </div>
            <template v-for="r in rows" :key="r.key">
              <div v-if="r.kind === 'time'" class="chat-time">{{ r.text }}</div>
              <div v-else-if="r.kind === 'msg'" class="bubble-row" :class="{ mine: r.mine, arriving: r.m.seq === arriving }" :data-seq="r.m.seq">
                <div v-if="r.m.type === 'LISTING_CARD' && r.m.card" class="bubble card">
                  <span
                    class="card-thumb"
                    :style="r.m.card.image ? { backgroundImage: 'url(' + r.m.card.image + ')' } : {}"
                  ></span>
                  <span>
                    <span class="title">{{ r.m.card.title }}</span>
                    <b>¥ {{ money(r.m.card.priceCent) }}</b>
                  </span>
                </div>
                <FileBubble v-else-if="r.m.type === 'FILE' && r.m.file" :file="r.m.file" />
                <div v-else class="bubble" :title="clock(r.m.createdAt)">{{ r.m.text }}</div>
                <small v-if="r.mine && r.m.seq === lastMine" class="meta-line"
                  >{{ clock(r.m.createdAt) }} · {{ receipt }}</small
                >
              </div>
              <div v-else class="bubble-row mine" :class="r.p.state">
                <div v-if="r.p.type === 'LISTING_CARD' && r.p.card" class="bubble card">
                  <span
                    class="card-thumb"
                    :style="r.p.card.image ? { backgroundImage: 'url(' + r.p.card.image + ')' } : {}"
                  ></span>
                  <span>
                    <span class="title">{{ r.p.card.title }}</span>
                    <b>¥ {{ money(r.p.card.priceCent) }}</b>
                  </span>
                </div>
                <div v-else-if="r.p.type === 'FILE'" class="bubble file-chip pending">
                  <span class="file-icon" aria-hidden="true">file</span>
                  <span class="file-info">
                    <span class="file-name">{{ r.p.text }}</span>
                  </span>
                  <span class="file-progress">
                    <span class="bar"
                      ><span :style="{ width: (im.uploads[r.p.clientMsgId]?.progress ?? 0) + '%' }"></span
                    ></span>
                    {{ im.uploads[r.p.clientMsgId]?.progress ?? 0 }}%
                  </span>
                </div>
                <div v-else class="bubble">{{ r.p.text }}</div>
                <small v-if="r.p.state === 'sending'" class="meta-line">发送中…</small>
                <small v-else class="meta-line failed" role="alert">
                  {{ r.p.error }}
                  <button type="button" @click="retry(id, r.p.clientMsgId)">重试</button>
                  <button type="button" aria-label="删除这条未发送的消息" @click="discard(id, r.p.clientMsgId)">
                    删除
                  </button>
                </small>
              </div>
            </template>
          </template>
        </div>
        <button v-if="fresh" type="button" class="chat-fresh" @click="toBottom">{{ fresh }} 条新消息</button>
        <div v-if="dragging" class="drop-overlay">松开鼠标发送文件</div>
        <form class="composer" @submit.prevent="submit">
          <template v-if="conv?.canSend !== false">
            <button
              type="button"
              class="tool"
              title="发送商品卡片"
              aria-label="发送商品卡片"
              :disabled="!conv?.listing.available || !conv?.canSend"
              @click="card"
            >
              <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 7h16l1 14H3L4 7Z"/><path d="M8 10V6a4 4 0 0 1 8 0v4"/></svg>
            </button>
            <button type="button" class="tool" title="发送文件" aria-label="发送文件" :disabled="!conv?.canSend" @click="attach">
              <svg viewBox="0 0 24 24" aria-hidden="true"><path d="m20 11-9 9a6 6 0 0 1-8-9l9-9a4 4 0 0 1 6 6l-9 9a2 2 0 0 1-3-3l8-8"/></svg>
            </button>
            <label class="field">
              <textarea
                ref="input"
                v-model="draft"
                rows="1"
                placeholder="输入消息…"
                title="Enter 发送，Shift+Enter 换行"
                aria-label="输入消息"
                @keydown="key"
              ></textarea>
              <small v-if="length > LIMIT * 0.8" :class="{ over: length > LIMIT }">{{ length }}/{{ LIMIT }}</small>
            </label>
            <button type="submit" class="primary send" :disabled="!draft.trim() || length > LIMIT || !conv">
              发送
            </button>
          </template>
          <p v-else class="closed">{{ conv?.notice || '该会话暂不能发送消息' }}</p>
        </form>
      </div>
      <ProductPanel v-if="conv" :conv="conv" @send="card" />
    </div>
  </div>
</template>
