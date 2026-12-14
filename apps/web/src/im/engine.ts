// V0.9 chat timeline engine. Pure TypeScript with erasable syntax only and no imports, so the same file
// runs in the browser (through Vite) and in Node tests (tests/v09/engine.test.mjs) without a build.
//
// A conversation's messages carry a gap-free seq that starts at 1. The engine keeps a contiguous window
// [first, last] of loaded messages. Pushed frames can arrive twice, late, out of order or never: a
// frame at or below `last` is a duplicate, a frame above `last + 1` is buffered and marks a gap, and
// `behind()` tells the client to page with afterSeq=last until the window reaches `known`, the highest
// seq the server is known to have. Local unconfirmed sends are kept apart as `pending` items and are
// merged by clientMsgId when the confirmed message enters the window. V0.10 (desktop) can reuse it.

export type Card = {
  listingId: string
  title: string
  priceCent: number
  image: string | null
}

export type Message = {
  id: string
  conversationId: string
  seq: number
  senderId: string
  clientMsgId: string
  type: string
  text: string | null
  card: Card | null
  file?: { id: string; name: string; size: number; sha256: string } | null
  createdAt: string
}

export type Page = {
  items: Message[]
  lastSeq: number
  readSeq: number
  peerReadSeq: number
  hasMore: boolean
}

export type Pending = {
  clientMsgId: string
  type: string
  text: string | null
  card: Card | null
  body: unknown
  state: 'sending' | 'failed'
  error: string
  createdAt: string
}

export type Timeline = {
  me: string
  loaded: boolean
  items: Message[]
  first: number
  last: number
  known: number
  buffer: Map<number, Message>
  pending: Pending[]
  hasOlder: boolean
  peerReadSeq: number
}

export type Outcome = 'added' | 'duplicate' | 'buffered' | 'early'

export function timeline(me: string): Timeline {
  return {
    me,
    loaded: false,
    items: [],
    first: 0,
    last: 0,
    known: 0,
    buffer: new Map(),
    pending: [],
    hasOlder: false,
    peerReadSeq: 0,
  }
}

function valid(m: Message) {
  return !!m && Number.isSafeInteger(m.seq) && m.seq >= 1
}

function settle(t: Timeline, m: Message) {
  if (m.senderId === t.me)
    t.pending = t.pending.filter((p) => p.clientMsgId !== m.clientMsgId)
}

// Moves buffered messages that now continue the window into it.
function drain(t: Timeline) {
  for (;;) {
    const next = t.buffer.get(t.last + 1)
    if (!next) break
    t.buffer.delete(next.seq)
    t.items.push(next)
    if (!t.first) t.first = next.seq
    t.last = next.seq
    settle(t, next)
  }
  for (const seq of [...t.buffer.keys()]) if (seq <= t.last) t.buffer.delete(seq)
}

/** Replaces the window with the latest page (GET .../messages?limit=n). Buffered newer frames are kept. */
export function load(t: Timeline, page: Page) {
  const items = page.items.filter(valid).sort((a, b) => a.seq - b.seq)
  t.items = []
  t.first = 0
  t.last = 0
  for (const m of items) {
    if (t.last && m.seq !== t.last + 1) {
      // A hole inside one page cannot happen with a gap-free seq; keep the newest contiguous run.
      t.items = []
      t.first = 0
    }
    t.items.push(m)
    if (!t.first) t.first = m.seq
    t.last = m.seq
    settle(t, m)
  }
  // An empty page leaves an empty window; if the server reports messages, behind() pages them in.
  t.hasOlder = items.length ? page.hasMore || t.first > 1 : false
  t.known = Math.max(t.known, page.lastSeq, t.last)
  t.peerReadSeq = Math.max(t.peerReadSeq, page.peerReadSeq)
  t.loaded = true
  drain(t)
}

/** Adds one message from a push frame, a send response or a sync page. */
export function receive(t: Timeline, m: Message): Outcome {
  if (!valid(m)) return 'duplicate'
  t.known = Math.max(t.known, m.seq)
  if (!t.loaded) return 'early'
  if (m.seq <= t.last) {
    settle(t, m)
    return 'duplicate'
  }
  if (m.seq === t.last + 1) {
    t.items.push(m)
    if (!t.first) t.first = m.seq
    t.last = m.seq
    settle(t, m)
    drain(t)
    return 'added'
  }
  t.buffer.set(m.seq, m)
  return 'buffered'
}

/** Applies an afterSeq page. Returns how far the window moved. */
export function merge(t: Timeline, page: Page) {
  const before = t.last
  for (const m of [...page.items].sort((a, b) => a.seq - b.seq)) receive(t, m)
  t.known = Math.max(t.known, page.lastSeq)
  t.peerReadSeq = Math.max(t.peerReadSeq, page.peerReadSeq)
  return t.last - before
}

/** Applies a beforeSeq page (older history) in front of the window. */
export function prepend(t: Timeline, page: Page) {
  const older = page.items
    .filter((m) => valid(m) && (t.first === 0 || m.seq < t.first))
    .sort((a, b) => a.seq - b.seq)
  if (!older.length) {
    t.hasOlder = false
    return 0
  }
  // Keep only the run that ends right before the window.
  let start = older.length - 1
  if (t.first && older[start].seq !== t.first - 1) return 0
  while (start > 0 && older[start - 1].seq === older[start].seq - 1) start--
  const run = older.slice(start)
  t.items = [...run, ...t.items]
  t.first = run[0].seq
  if (!t.last) t.last = run[run.length - 1].seq
  t.hasOlder = t.first > 1 && page.hasMore
  return run.length
}

/** True when the server has messages the window does not: page with afterSeq=t.last. */
export function behind(t: Timeline) {
  return t.loaded && (t.known > t.last || t.buffer.size > 0)
}

/** Seqs missing between the window and the highest buffered or known message. */
export function missing(t: Timeline) {
  const out: number[] = []
  for (let s = t.last + 1; s <= t.known && out.length < 1000; s++)
    if (!t.buffer.has(s)) out.push(s)
  return out
}

export function addPending(t: Timeline, p: Pending) {
  t.pending = [...t.pending.filter((x) => x.clientMsgId !== p.clientMsgId), p]
}

export function markPending(
  t: Timeline,
  clientMsgId: string,
  state: 'sending' | 'failed',
  error = '',
) {
  for (const p of t.pending)
    if (p.clientMsgId === clientMsgId) {
      p.state = state
      p.error = error
    }
}

/** True when the window covers every seq from first to last exactly once and in order. */
export function consistent(t: Timeline) {
  for (let i = 0; i < t.items.length; i++)
    if (t.items[i].seq !== t.first + i) return false
  return t.items.length === 0 || t.items[t.items.length - 1].seq === t.last
}

/** A client message id: 32 hex characters (the server accepts [A-Za-z0-9_-]{8,64}). */
export function clientId(random: (bytes: Uint8Array) => Uint8Array) {
  return Array.from(random(new Uint8Array(16)), (b) =>
    b.toString(16).padStart(2, '0'),
  ).join('')
}
