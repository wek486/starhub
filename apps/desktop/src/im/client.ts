// V0.10 desktop chat client. Rust owns the network, including the WebSocket: each push reaches this
// module as an `im-changed` event and triggers a refresh; a 15 s poll and window focus are fallbacks. A
// local disk cache (cached_list/save_list, cached_messages/save_messages) backs the UI so a signed-in
// user can open the app offline and see their last known conversations and messages; once the network
// answers, `catchUp` pages forward from the cached cursor to fill the gap, the same contiguous-window
// discipline apps/web/src/im/client.ts uses for its push frames.
//
// `start()`/`stop()` bind every timer and every cached promise to one `epoch`: switching accounts (or
// signing out) bumps it, so a response that lands after the switch is simply dropped instead of
// bleeding into the next user's view. Every disk-cache and network call also carries `account` so the
// Rust side can reject a stray call from a session that is no longer current.
import { reactive } from 'vue'
import {
  Channel,
  api,
  cachedList,
  cachedMessages,
  chooseFile,
  downloadFile as apiDownload,
  notify as apiNotify,
  saveList,
  saveMessages,
  startUpload,
} from '../api'
import type { ChosenFile } from '../api'
import { listen } from '@tauri-apps/api/event'
import { session } from '../auth'
import * as E from './engine'
import type { Conversation, Message } from './types'

const LIST_LIMIT = 100
const PAGE = 30
const SYNC_PAGE = 50
// Rust holds the WebSocket and emits `im-changed` on every push; polling is only the fallback.
const POLL_MS = 15000

export type Net = 'idle' | 'connecting' | 'online' | 'offline'
export type Transfer = { progress: number; state: 'running' | 'done' | 'failed'; error: string }

export const im = reactive({
  me: '',
  net: 'idle' as Net,
  conversations: [] as Conversation[],
  listLoaded: false,
  listError: '',
  total: 0,
  timelines: {} as Record<string, E.Timeline>,
  uploads: {} as Record<string, Transfer>,
  downloads: {} as Record<string, Transfer>,
})

let running = false
let epoch = 0
let account = ''
let pollTimer = 0
let unlisten: (() => void) | undefined
const fileHandles = new Map<string, ChosenFile>()
const catching = new Map<string, Promise<void>>()
const readTimers = new Map<string, number>()
const openIds = new Set<string>()

function err(e: unknown) {
  return e as Error & { status?: number; reason?: string }
}

/** Rust drops the saved session when refresh is rejected; send the user back to sign in. */
function expired(e: unknown) {
  if (typeof e === 'string' && (e.startsWith('请登录') || e.startsWith('登录已失效'))) {
    session.profile = null
  }
}

export function failure(e: unknown, fallback = '网络不稳定，请稍后重试') {
  const x = err(e)
  if (x?.status === 429) return '操作太频繁，请稍后再试'
  if (x?.status && x.status >= 400 && x.status < 500 && x.reason) return x.reason
  if (typeof e === 'string' && e) return e
  return fallback
}

export function preview(m: Message) {
  if (m.type === 'LISTING_CARD') return '[商品] ' + (m.card?.title ?? '')
  if (m.type === 'FILE') return '[文件] ' + (m.file?.name ?? '')
  return m.text ?? ''
}

function find(id: string) {
  return im.conversations.find((c) => c.id === id)
}

function sortList() {
  im.conversations.sort((a, b) =>
    a.updatedAt < b.updatedAt ? 1 : a.updatedAt > b.updatedAt ? -1 : Number(b.id) - Number(a.id),
  )
}

function persistList() {
  void saveList(account, im.conversations).catch(() => {})
}

function refreshTotal() {
  im.total = im.conversations.reduce((n, c) => n + c.unread, 0)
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
  }
  return find(view.id)!
}

function focused() {
  return typeof document !== 'undefined' && document.hasFocus() && document.visibilityState === 'visible'
}

/** A background push: generic text only, never the message body, per the notify contract. */
function pingNewMessage(peerName: string) {
  void apiNotify(account, peerName, '发来一条新消息').catch(() => {})
}

export async function loadList() {
  const my = epoch
  try {
    const cached = await cachedList(account)
    if (my !== epoch) return
    for (const row of cached) upsert(row)
    // A cached list counts as loaded, so an offline start shows it instead of an error.
    if (cached.length) im.listLoaded = true
    refreshTotal()
  } catch {
    /* nothing cached yet on a fresh device */
  }
  await refreshList()
}

async function refreshList(notifyNew = false) {
  const my = epoch
  try {
    const rows = await api<Conversation[]>(account, '/conversations?limit=' + LIST_LIMIT)
    if (my !== epoch) return
    for (const row of rows) {
      const before = find(row.id)
      const view = upsert(row)
      const isNew =
        notifyNew &&
        before &&
        view.lastMessage &&
        view.lastMessage.senderId !== im.me &&
        (!before.lastMessage || view.lastMessage.seq > before.lastMessage.seq)
      if (isNew && !focused()) pingNewMessage(view.peer.name)
    }
    im.listLoaded = true
    im.listError = ''
    im.net = 'online'
    refreshTotal()
    persistList()
    for (const id of openIds) {
      const t = im.timelines[id]
      if (t && E.behind(t)) void catchUp(id)
    }
  } catch (e) {
    if (my !== epoch) return
    expired(e)
    im.net = 'offline'
    if (!im.listLoaded) im.listError = failure(e, '会话列表加载失败')
  }
}

export function timelineOf(id: string) {
  // Read back through the reactive map so that engine mutations re-render the chat.
  if (!im.timelines[id]) im.timelines[id] = E.timeline(im.me)
  return im.timelines[id]
}

/** Loads the latest state of one conversation: its live facts plus its message window. */
export async function openConversation(id: string) {
  const my = epoch
  openIds.add(id)
  const t = timelineOf(id)
  // Cache first: an offline start still shows the last known window, then the network fills in.
  let seeded = t.loaded
  if (!t.loaded) {
    try {
      const cache = await cachedMessages(account, id)
      if (my !== epoch) return
      if (cache.items.length && cache.cursor > 0) {
        const items = [...cache.items].sort((a, b) => a.seq - b.seq)
        const s = find(id)
        t.items = items
        t.first = items[0].seq
        t.last = Math.max(cache.cursor, items.at(-1)!.seq)
        t.known = Math.max(t.last, s?.lastSeq ?? 0)
        t.peerReadSeq = s?.peerReadSeq ?? 0
        t.hasOlder = t.first > 1
        t.loaded = true
        seeded = true
      }
    } catch {
      /* no cache yet; fetch the latest page fresh below */
    }
  }
  let view: Conversation
  try {
    view = await api<Conversation>(account, '/conversations/' + encodeURIComponent(id))
  } catch (e) {
    if (my !== epoch) return
    expired(e)
    // Offline with a cached window: keep showing it; the next list refresh catches up.
    if (seeded) {
      im.net = 'offline'
      return
    }
    throw e
  }
  if (my !== epoch) return
  upsert(view)
  if (!t.loaded) {
    if (!seeded) {
      const page = await api<E.Page>(
        account,
        '/conversations/' + encodeURIComponent(id) + '/messages?limit=' + PAGE,
      )
      if (my !== epoch) return
      E.load(t, page)
      if (page.items.length) void saveMessages(account, id, page.items).catch(() => {})
    }
  }
  if (E.behind(t)) await catchUp(id)
}

export function closeConversation(id: string) {
  openIds.delete(id)
}

export async function loadOlder(id: string) {
  const t = im.timelines[id]
  if (!t?.loaded || !t.hasOlder || !t.first) return 0
  const my = epoch
  const page = await api<E.Page>(
    account,
    '/conversations/' + encodeURIComponent(id) + '/messages?beforeSeq=' + t.first + '&limit=' + PAGE,
  )
  if (my !== epoch) return 0
  const moved = E.prepend(t, page)
  if (moved) void saveMessages(account, id, page.items).catch(() => {})
  return moved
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
        account,
        '/conversations/' + encodeURIComponent(id) + '/messages?afterSeq=' + t.last + '&limit=' + SYNC_PAGE,
      )
      if (my !== epoch) return
      const moved = E.merge(t, page)
      if (page.items.length) void saveMessages(account, id, page.items).catch(() => {})
      if (!moved && !page.items.length) {
        t.known = t.last
        t.buffer.clear()
      }
    }
  })().finally(() => catching.delete(id))
  catching.set(id, job)
  return job
}

function summarize(c: string, m: Message) {
  const s = find(c)
  if (!s || m.seq <= s.lastSeq) return
  s.lastSeq = m.seq
  s.lastMessage = { seq: m.seq, type: m.type, preview: preview(m), senderId: m.senderId, createdAt: m.createdAt }
  if (m.createdAt > s.updatedAt) s.updatedAt = m.createdAt
  if (m.senderId === im.me) {
    s.readSeq = Math.max(s.readSeq, m.seq)
    s.unread = 0
  }
  sortList()
  refreshTotal()
  persistList()
}

async function post(id: string, p: E.Pending) {
  const t = timelineOf(id)
  E.markPending(t, p.clientMsgId, 'sending')
  const my = epoch
  try {
    const r = await api<{ message: Message; replayed: boolean }>(
      account,
      '/conversations/' + encodeURIComponent(id) + '/messages',
      'POST',
      { clientMsgId: p.clientMsgId, type: p.type, body: p.body },
    )
    if (my !== epoch) return
    E.receive(t, r.message)
    summarize(id, r.message)
    void saveMessages(account, id, [r.message]).catch(() => {})
    if (E.behind(t)) void catchUp(id).catch(() => {})
  } catch (e) {
    if (my !== epoch) return
    E.markPending(t, p.clientMsgId, 'failed', failure(e, '发送失败，网络恢复后可重试'))
  }
}

function clientId() {
  return E.clientId((b) => crypto.getRandomValues(b))
}

export function sendText(id: string, text: string) {
  return enqueue(id, 'TEXT', text, null, text)
}

export function sendCard(id: string, listing: Conversation['listing']) {
  const card = { listingId: listing.id, title: listing.title, priceCent: listing.priceCent, image: listing.image }
  return enqueue(id, 'LISTING_CARD', null, card, { listingId: listing.id })
}

function enqueue(id: string, type: string, text: string | null, card: E.Card | null, body: unknown) {
  const p: E.Pending = {
    clientMsgId: clientId(),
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

async function beginFileSend(id: string, chosen: ChosenFile) {
  const p: E.Pending = {
    clientMsgId: clientId(),
    type: 'FILE',
    text: chosen.name,
    card: null,
    body: null,
    state: 'sending',
    error: '',
    createdAt: new Date().toISOString(),
  }
  fileHandles.set(p.clientMsgId, chosen)
  E.addPending(timelineOf(id), p)
  im.uploads[p.clientMsgId] = { progress: 0, state: 'running', error: '' }
  await runUpload(id, p)
}

async function runUpload(id: string, p: E.Pending) {
  const t = timelineOf(id)
  E.markPending(t, p.clientMsgId, 'sending')
  const meta = fileHandles.get(p.clientMsgId)
  if (!meta) return
  const my = epoch
  const task = (im.uploads[p.clientMsgId] ??= { progress: 0, state: 'running', error: '' })
  task.state = 'running'
  task.progress = 0
  task.error = ''
  try {
    const ch = new Channel<number>()
    ch.onmessage = (v) => {
      if (my === epoch) task.progress = v
    }
    const uploadId = await startUpload(account, id, meta.handle, ch)
    if (my !== epoch) return
    p.body = { uploadId }
    task.progress = 100
    task.state = 'done'
    await post(id, p)
  } catch (e) {
    if (my !== epoch) return
    task.state = 'failed'
    task.error = failure(e, '文件上传失败')
    E.markPending(t, p.clientMsgId, 'failed', task.error)
  }
}

export function sendFile(id: string) {
  return (async () => {
    const chosen = await chooseFile(account)
    if (chosen) await beginFileSend(id, chosen)
  })()
}

export function sendDroppedFile(id: string, chosen: ChosenFile) {
  return beginFileSend(id, chosen)
}

/** Retries with the same clientMsgId: a failed upload resumes the upload, a failed post resends it. */
export function retry(id: string, clientMsgId: string) {
  const t = im.timelines[id]
  const p = t?.pending.find((x) => x.clientMsgId === clientMsgId)
  if (!p || p.state !== 'failed') return
  if (p.type === 'FILE' && !p.body) return runUpload(id, p)
  return post(id, p)
}

export function discard(id: string, clientMsgId: string) {
  const t = im.timelines[id]
  if (t) t.pending = t.pending.filter((x) => x.clientMsgId !== clientMsgId)
  fileHandles.delete(clientMsgId)
  delete im.uploads[clientMsgId]
}

/** Downloads one received attachment; a second call while it is running is a no-op, a call after a
 *  failure retries it. */
export function downloadAttachment(fileId: string, name: string, sha256: string) {
  const task = (im.downloads[fileId] ??= { progress: 0, state: 'running', error: '' })
  if (task.state === 'running') return
  task.state = 'running'
  task.progress = 0
  task.error = ''
  const my = epoch
  void (async () => {
    try {
      const ch = new Channel<number>()
      ch.onmessage = (v) => {
        if (my === epoch) task.progress = v
      }
      await apiDownload(account, fileId, name, sha256, ch)
      if (my === epoch) {
        task.state = 'done'
        task.progress = 100
      }
    } catch (e) {
      if (my === epoch) {
        task.state = 'failed'
        task.error = failure(e, '下载失败')
      }
    }
  })()
}

/** Marks the window as read up to its end (debounced). The server never moves a cursor back. */
export function markRead(id: string) {
  const t = im.timelines[id]
  const s = find(id)
  if (!t?.loaded || !s || t.last <= s.readSeq) return
  clearTimeout(readTimers.get(id))
  const my = epoch
  readTimers.set(
    id,
    window.setTimeout(async () => {
      readTimers.delete(id)
      const target = im.timelines[id]?.last ?? 0
      const cur = find(id)
      if (my !== epoch || !cur || target <= cur.readSeq) return
      try {
        const r = await api<{ readSeq: number; unread: number }>(
          account,
          '/conversations/' + encodeURIComponent(id) + '/read',
          'POST',
          { readSeq: target },
        )
        const now = find(id)
        if (my === epoch && now && r.readSeq >= now.readSeq) {
          now.readSeq = r.readSeq
          now.unread = r.unread
          refreshTotal()
          persistList()
        }
      } catch {
        /* retried on the next scroll or poll tick */
      }
    }, 300),
  )
}

function poll() {
  if (running) void refreshList(true)
}

function onFocus() {
  if (running) void refreshList(true)
}

/** Binds every timer and cached promise to one signed-in user; an account switch calls stop() first. */
export function start(me: string, acc: string) {
  if (running && im.me === me) return
  stop()
  running = true
  epoch++
  im.me = me
  account = acc
  im.net = 'connecting'
  window.addEventListener('focus', onFocus)
  const my = epoch
  void listen('im-changed', () => {
    if (my === epoch) poll()
  }).then((off) => {
    if (my === epoch) unlisten = off
    else off()
  })
  void loadList()
  pollTimer = window.setInterval(poll, POLL_MS)
}

/** Drops every timer and everything cached in memory for the current user (logout, account switch). */
export function stop() {
  running = false
  epoch++
  unlisten?.()
  unlisten = undefined
  window.removeEventListener('focus', onFocus)
  clearInterval(pollTimer)
  for (const t of readTimers.values()) clearTimeout(t)
  readTimers.clear()
  catching.clear()
  openIds.clear()
  fileHandles.clear()
  account = ''
  im.me = ''
  im.net = 'idle'
  im.conversations = []
  im.listLoaded = false
  im.listError = ''
  im.total = 0
  im.timelines = {}
  im.uploads = {}
  im.downloads = {}
}
