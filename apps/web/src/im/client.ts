// V0.9 chat client: conversation list, unread badge, timelines and the WebSocket connection.
//
// Messages are sent over HTTP with a clientMsgId (idempotent: a retry after a timeout returns the
// stored message). The WebSocket only carries pushes and a version digest; every push is treated as a
// hint that the engine checks against seq, so a lost, duplicated or reordered push only costs a page
// request. The socket authenticates with a one-time ticket sent in its first frame, never in the URL.
// start()/stop() bound the state to one signed-in user: Market.vue is keyed by the user id, so an
// account switch unmounts it, stop() drops the socket and every cached conversation.
import { reactive } from 'vue'
import { api } from '../auth'
import * as E from './engine'

export type Listing = {
  id: string
  title: string
  priceCent: number
  image: string | null
  status: string | null
  available: boolean
}
export type LastMessage = {
  seq: number
  type: string
  preview: string
  senderId: string
  createdAt: string
}
export type Conversation = {
  id: string
  role: 'BUYER' | 'SELLER'
  listing: Listing
  peer: { id: string; name: string }
  lastSeq: number
  readSeq: number
  peerReadSeq: number
  unread: number
  lastMessage: LastMessage | null
  updatedAt: string
  canSend: boolean
  notice: string | null
  created: boolean
}
type Ticket = { ticket: string; expiresInMs: number; path: string }
type SyncItem = { c: string; lastSeq: number; readSeq: number; peerReadSeq: number }
type Frame = Record<string, unknown> & { t?: string }
export type Net = 'idle' | 'connecting' | 'online' | 'offline'

const LIST_LIMIT = 100
const PAGE = 30
const SYNC_PAGE = 50

export const im = reactive({
  me: '',
  net: 'idle' as Net,
  conversations: [] as Conversation[],
  listLoaded: false,
  listError: '',
  total: 0,
  timelines: {} as Record<string, E.Timeline>,
  delivered: {} as Record<string, number>,
})

let running = false
let epoch = 0
let socket: WebSocket | undefined
let retryTimer = 0,
  pingTimer = 0,
  pongTimer = 0,
  totalTimer = 0
let attempt = 0
let heartbeat = 20000
let version = ''
const refreshTimers = new Map<string, number>()
const catching = new Map<string, Promise<void>>()
const readTimers = new Map<string, number>()

function err(e: unknown) {
  return e as Error & { status?: number; reason?: string; data?: { reason?: string } }
}

export function failure(e: unknown, fallback = '网络不稳定，请稍后重试') {
  const x = err(e)
  if (x.message === '401') return '登录已失效，请重新登录'
  if (x.status === 429) return '发送太频繁，请稍后再试'
  if (x.status && x.status >= 400 && x.status < 500 && x.reason) return x.reason
  return fallback
}

export function preview(m: E.Message) {
  if (m.type === 'FILE') return '[文件] ' + (m.file?.name ?? '')
  return m.type === 'LISTING_CARD' ? '[商品] ' + (m.card?.title ?? '') : (m.text ?? '')
}

function find(id: string) {
  return im.conversations.find((c) => c.id === id)
}

function sortList() {
  im.conversations.sort((a, b) =>
    a.updatedAt < b.updatedAt ? 1 : a.updatedAt > b.updatedAt ? -1 : Number(b.id) - Number(a.id),
  )
}

function upsert(view: Conversation) {
  const at = im.conversations.findIndex((c) => c.id === view.id)
  if (at >= 0) {
    const old = im.conversations[at]
    // A late answer must not move cursors back.
    view.lastSeq = Math.max(view.lastSeq, old.lastSeq)
    view.peerReadSeq = Math.max(view.peerReadSeq, old.peerReadSeq)
    if (old.readSeq > view.readSeq) {
      view.readSeq = old.readSeq
      view.unread = Math.min(view.unread, old.unread)
    }
    if (old.lastMessage && (!view.lastMessage || old.lastMessage.seq > view.lastMessage.seq)) {
      view.lastMessage = old.lastMessage
      view.updatedAt = old.updatedAt > view.updatedAt ? old.updatedAt : view.updatedAt
    }
    im.conversations[at] = view
  } else im.conversations.push(view)
  sortList()
  const t = im.timelines[view.id]
  if (t) {
    t.known = Math.max(t.known, view.lastSeq)
    t.peerReadSeq = Math.max(t.peerReadSeq, view.peerReadSeq)
    if (E.behind(t)) void catchUp(view.id)
  }
  return find(view.id)!
}

function refreshTotal(delay = 250) {
  clearTimeout(totalTimer)
  const my = epoch
  totalTimer = window.setTimeout(async () => {
    try {
      const u = await api<{ total: number }>('/im/unread')
      if (my === epoch) im.total = u.total
    } catch {
      /* next event or sync retries */
    }
  }, delay)
}

/** Re-reads one conversation (exact unread, live listing facts, canSend). Calls for one id coalesce. */
export function refreshSoon(id: string, delay = 200) {
  clearTimeout(refreshTimers.get(id))
  const my = epoch
  refreshTimers.set(
    id,
    window.setTimeout(async () => {
      refreshTimers.delete(id)
      try {
        const view = await api<Conversation>('/conversations/' + encodeURIComponent(id))
        if (my === epoch) upsert(view)
      } catch {
        /* a 404 means the conversation is not ours; others retry on the next sync */
      }
    }, delay),
  )
  refreshTotal(delay + 50)
}

export async function loadList() {
  const my = epoch
  im.listError = ''
  try {
    const rows = await api<Conversation[]>('/conversations?limit=' + LIST_LIMIT)
    if (my !== epoch) return
    for (const row of rows) upsert(row)
    im.listLoaded = true
  } catch (e) {
    if (my === epoch) im.listError = failure(e, '会话列表加载失败')
  }
  refreshTotal(0)
}

/** "联系卖家": returns the one conversation for (listing, buyer, seller), creating it if needed. */
export async function openListing(listingId: string) {
  const view = await api<Conversation>('/conversations', {
    method: 'POST',
    body: JSON.stringify({ listingId }),
  })
  return upsert(view)
}

export function timelineOf(id: string) {
  // Read back through the reactive map so that engine mutations re-render the chat.
  if (!im.timelines[id]) im.timelines[id] = E.timeline(im.me)
  return im.timelines[id]
}

/** Loads the latest page of one conversation and its live state. */
export async function openConversation(id: string) {
  const my = epoch
  const view = await api<Conversation>('/conversations/' + encodeURIComponent(id))
  if (my !== epoch) return
  upsert(view)
  const t = timelineOf(id)
  if (!t.loaded) {
    const page = await api<E.Page>(
      '/conversations/' + encodeURIComponent(id) + '/messages?limit=' + PAGE,
    )
    if (my !== epoch) return
    E.load(t, page)
  }
  if (E.behind(t)) await catchUp(id)
}

export async function loadOlder(id: string) {
  const t = im.timelines[id]
  if (!t?.loaded || !t.hasOlder || !t.first) return 0
  const my = epoch
  const page = await api<E.Page>(
    '/conversations/' + encodeURIComponent(id) + '/messages?beforeSeq=' + t.first + '&limit=' + PAGE,
  )
  return my === epoch ? E.prepend(t, page) : 0
}

/** Pages forward from the window end until it reaches what the server has (offline catch-up). */
export function catchUp(id: string): Promise<void> {
  const existing = catching.get(id)
  if (existing) return existing
  const my = epoch
  const job = (async () => {
    const t = im.timelines[id]
    for (let round = 0; t && my === epoch && E.behind(t) && round < 200; round++) {
      const page = await api<E.Page>(
        '/conversations/' +
          encodeURIComponent(id) +
          '/messages?afterSeq=' +
          t.last +
          '&limit=' +
          SYNC_PAGE,
      )
      if (my !== epoch) return
      const moved = E.merge(t, page)
      // The server said there is nothing after `last`: trust it and drop stale buffer hopes.
      if (!moved && !page.items.length) {
        t.known = t.last
        t.buffer.clear()
      }
    }
  })().finally(() => catching.delete(id))
  catching.set(id, job)
  return job
}

function summarize(c: string, m: E.Message) {
  const s = find(c)
  if (!s) {
    refreshSoon(c)
    return
  }
  if (m.seq <= s.lastSeq) return
  const contiguous = m.seq === s.lastSeq + 1
  s.lastSeq = m.seq
  s.lastMessage = {
    seq: m.seq,
    type: m.type,
    preview: preview(m),
    senderId: m.senderId,
    createdAt: m.createdAt,
  }
  if (m.createdAt > s.updatedAt) s.updatedAt = m.createdAt
  if (!contiguous) refreshSoon(c)
  else if (m.senderId !== im.me) s.unread++
  sortList()
  refreshTotal()
}

function onMessage(c: string, m: E.Message) {
  const t = im.timelines[c]
  if (t) {
    E.receive(t, m)
    if (E.behind(t)) void catchUp(c).catch(() => {})
  }
  summarize(c, m)
  if (m.senderId !== im.me) frame({ t: 'delivered', c, seq: m.seq })
}

function onRead(c: string, user: string, readSeq: number) {
  const s = find(c)
  const t = im.timelines[c]
  if (user === im.me) {
    if (s && readSeq > s.readSeq) {
      s.readSeq = readSeq
      if (readSeq >= s.lastSeq) s.unread = 0
      else refreshSoon(c)
    }
    refreshTotal()
  } else {
    if (s) s.peerReadSeq = Math.max(s.peerReadSeq, readSeq)
    if (t) t.peerReadSeq = Math.max(t.peerReadSeq, readSeq)
  }
}

function onSync(items: SyncItem[]) {
  for (const it of items) {
    const s = find(it.c)
    const t = im.timelines[it.c]
    if (t) {
      t.known = Math.max(t.known, it.lastSeq)
      t.peerReadSeq = Math.max(t.peerReadSeq, it.peerReadSeq)
      if (E.behind(t)) void catchUp(it.c).catch(() => {})
    }
    if (!s || s.lastSeq !== it.lastSeq || s.readSeq !== it.readSeq) refreshSoon(it.c, 50)
    else if (s.peerReadSeq < it.peerReadSeq) s.peerReadSeq = it.peerReadSeq
  }
  refreshTotal(0)
}

function frame(f: Frame) {
  if (socket?.readyState === WebSocket.OPEN) socket.send(JSON.stringify(f))
}

function handle(f: Frame) {
  switch (f.t) {
    case 'ready':
      im.net = 'online'
      attempt = 0
      heartbeat = Number(f.heartbeatMs) || 20000
      version = ''
      // ping first: its digest is the baseline, then sync covers everything up to now.
      ping()
      frame({ t: 'sync' })
      break
    case 'pong':
      clearTimeout(pongTimer)
      if (version && f.v !== version) frame({ t: 'sync' })
      version = String(f.v ?? '')
      break
    case 'sync':
      onSync((f.items as SyncItem[]) ?? [])
      break
    case 'msg':
      onMessage(String(f.c), f.m as E.Message)
      break
    case 'read':
      onRead(String(f.c), String(f.u), Number(f.readSeq))
      break
    case 'conv':
      refreshSoon(String(f.c), 0)
      break
    case 'delivered': {
      const c = String(f.c)
      im.delivered[c] = Math.max(im.delivered[c] ?? 0, Number(f.seq) || 0)
      break
    }
  }
}

function ping() {
  clearTimeout(pingTimer)
  clearTimeout(pongTimer)
  if (socket?.readyState !== WebSocket.OPEN) return
  frame({ t: 'ping' })
  const current = socket
  // No pong in time: the link is dead even if the browser has not noticed.
  pongTimer = window.setTimeout(() => current.close(4000, 'pong timeout'), Math.min(10000, heartbeat))
  pingTimer = window.setTimeout(ping, heartbeat)
}

function schedule(delay?: number) {
  clearTimeout(retryTimer)
  if (!running) return
  const base = [1000, 2000, 4000, 8000, 16000, 30000][Math.min(attempt, 5)]
  attempt++
  const wait = delay ?? Math.round(base * (0.8 + Math.random() * 0.4))
  retryTimer = window.setTimeout(connect, wait)
}

async function connect() {
  clearTimeout(retryTimer)
  if (!running || socket) return
  const my = epoch
  im.net = 'connecting'
  let ticket: Ticket
  try {
    ticket = await api<Ticket>('/im/tickets', { method: 'POST' })
  } catch (e) {
    if (my !== epoch) return
    im.net = 'offline'
    // 401: auth.ts has already cleared the profile when the session is gone; App shows the login page.
    if (err(e).message !== '401') schedule()
    return
  }
  if (my !== epoch || !running || socket) return
  const scheme = location.protocol === 'https:' ? 'wss://' : 'ws://'
  const ws = new WebSocket(scheme + location.host + ticket.path)
  socket = ws
  ws.onopen = () => ws.send(JSON.stringify({ t: 'auth', ticket: ticket.ticket }))
  ws.onmessage = (e) => {
    if (socket !== ws) return
    try {
      handle(JSON.parse(String(e.data)))
    } catch {
      /* a malformed frame is ignored; the digest check recovers */
    }
  }
  ws.onclose = (e) => {
    if (socket !== ws) return
    socket = undefined
    clearTimeout(pingTimer)
    clearTimeout(pongTimer)
    if (!running) return
    im.net = 'offline'
    if (e.code === 4401) {
      // Device session ended (logout or device removed elsewhere). A plain request finds out:
      // auth.ts refreshes, and a revoked refresh token signs this tab out.
      void api('/im/unread').then(() => schedule(), () => {})
      return
    }
    schedule(e.code === 4002 || e.code === 1001 ? 300 + Math.random() * 700 : undefined)
  }
}

function wake() {
  if (!running) return
  if (socket?.readyState === WebSocket.OPEN) ping()
  else if (!socket) {
    attempt = 0
    void connect()
  }
}
function visible() {
  if (document.visibilityState === 'visible') wake()
}
// The browser knows the network is gone before any heartbeat does: drop the socket now so the page
// shows the offline notice; 'online' reconnects and resyncs.
function lost() {
  if (socket) socket.close(4000, 'offline')
  im.net = running ? 'offline' : im.net
}

export function start(me: string) {
  if (running && im.me === me) return
  stop()
  running = true
  im.me = me
  window.addEventListener('online', wake)
  window.addEventListener('offline', lost)
  document.addEventListener('visibilitychange', visible)
  void loadList()
  void connect()
}

/** Drops the socket and everything cached for the user (logout, account switch, device removed). */
export function stop() {
  running = false
  epoch++
  window.removeEventListener('online', wake)
  window.removeEventListener('offline', lost)
  document.removeEventListener('visibilitychange', visible)
  clearTimeout(retryTimer)
  clearTimeout(pingTimer)
  clearTimeout(pongTimer)
  clearTimeout(totalTimer)
  for (const t of refreshTimers.values()) clearTimeout(t)
  for (const t of readTimers.values()) clearTimeout(t)
  refreshTimers.clear()
  readTimers.clear()
  catching.clear()
  const ws = socket
  socket = undefined
  ws?.close(1000, 'bye')
  attempt = 0
  version = ''
  im.me = ''
  im.net = 'idle'
  im.conversations = []
  im.listLoaded = false
  im.listError = ''
  im.total = 0
  im.timelines = {}
  im.delivered = {}
}

/** Marks the window as read up to its end (debounced). The server never moves a cursor back. */
export function markRead(id: string) {
  const t = im.timelines[id]
  const s = find(id)
  if (!t?.loaded || !s || t.last <= s.readSeq) return
  // Snapshot the visible sequence. A new message may arrive in the debounce window.
  const target = t.last
  clearTimeout(readTimers.get(id))
  const my = epoch
  readTimers.set(
    id,
    window.setTimeout(async () => {
      readTimers.delete(id)
      const cur = find(id)
      if (my !== epoch || !cur || target <= cur.readSeq) return
      try {
        const r = await api<{ readSeq: number; unread: number }>(
          '/conversations/' + encodeURIComponent(id) + '/read',
          { method: 'POST', body: JSON.stringify({ readSeq: target }) },
        )
        const now = find(id)
        if (my === epoch && now && r.readSeq >= now.readSeq) {
          now.readSeq = r.readSeq
          now.unread = r.unread
        }
        refreshTotal(0)
      } catch {
        /* retried on the next scroll or message */
      }
    }, 300),
  )
}

async function post(id: string, p: E.Pending) {
  const t = timelineOf(id)
  E.markPending(t, p.clientMsgId, 'sending')
  const my = epoch
  try {
    const r = await api<{ message: E.Message; replayed: boolean }>(
      '/conversations/' + encodeURIComponent(id) + '/messages',
      {
        method: 'POST',
        body: JSON.stringify({ clientMsgId: p.clientMsgId, type: p.type, body: p.body }),
        signal: AbortSignal.timeout(12000),
      },
    )
    if (my !== epoch) return
    E.receive(t, r.message)
    summarize(id, r.message)
    if (E.behind(t)) void catchUp(id).catch(() => {})
  } catch (e) {
    if (my !== epoch) return
    const x = err(e)
    E.markPending(t, p.clientMsgId, 'failed', failure(e, '发送失败，网络恢复后可重试'))
    if (x.status === 409) refreshSoon(id, 0)
  }
}

export function sendText(id: string, text: string) {
  return enqueue(id, 'TEXT', text, null, text)
}

export function sendCard(id: string, listing: Listing) {
  const card = { listingId: listing.id, title: listing.title, priceCent: listing.priceCent, image: listing.image }
  return enqueue(id, 'LISTING_CARD', null, card, { listingId: listing.id })
}

function enqueue(id: string, type: string, text: string | null, card: E.Card | null, body: unknown) {
  const p: E.Pending = {
    clientMsgId: E.clientId((b) => crypto.getRandomValues(b)),
    type,
    text,
    card,
    body,
    state: 'sending',
    error: '',
    createdAt: new Date().toISOString(),
  }
  E.addPending(timelineOf(id), p)
  return post(id, p)
}

/** Retries with the same clientMsgId: if the first attempt was stored, the server returns that row. */
export function retry(id: string, clientMsgId: string) {
  const p = im.timelines[id]?.pending.find((x) => x.clientMsgId === clientMsgId)
  if (p && p.state === 'failed') return post(id, p)
}

export function discard(id: string, clientMsgId: string) {
  const t = im.timelines[id]
  if (t) t.pending = t.pending.filter((x) => x.clientMsgId !== clientMsgId)
}
