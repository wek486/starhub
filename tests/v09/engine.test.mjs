// V0.9 chat engine unit tests: node --test tests/v09/engine.test.mjs (Node 22.18+ / 24 strips the
// TypeScript types of apps/web/src/im/engine.ts natively; no build step).
import test from 'node:test'
import assert from 'node:assert/strict'
import * as E from '../../apps/web/src/im/engine.ts'

const ME = '1',
  PEER = '3'
const msg = (seq, sender = PEER, clientMsgId = 'c' + seq) => ({
  id: String(1000 + seq),
  conversationId: '7',
  seq,
  senderId: sender,
  clientMsgId,
  type: 'TEXT',
  text: 'm' + seq,
  card: null,
  createdAt: new Date(1_700_000_000_000 + seq * 1000).toISOString(),
})
const page = (items, lastSeq, hasMore = false) => ({ items, lastSeq, readSeq: 0, peerReadSeq: 0, hasMore })
// A tiny server: every message of one conversation, paged like Chats.messages.
const server = (n) => {
  const all = Array.from({ length: n }, (_, i) => msg(i + 1, i % 3 ? PEER : ME))
  return {
    all,
    after(after, limit) {
      const items = all.filter((m) => m.seq > after).slice(0, limit)
      return page(items, all.length, items.length === limit && items.at(-1).seq < all.length)
    },
    before(before, limit) {
      const items = all.filter((m) => m.seq < before).slice(-limit)
      return page(items, all.length, items.length > 0 && items[0].seq > 1)
    },
  }
}
// Mulberry32: a seeded shuffle keeps failures reproducible.
function rng(seed) {
  return () => {
    seed |= 0
    seed = (seed + 0x6d2b79f5) | 0
    let t = Math.imul(seed ^ (seed >>> 15), 1 | seed)
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296
  }
}
function catchUp(t, s, limit = 10) {
  let rounds = 0
  while (E.behind(t) && rounds++ < 1000) {
    const p = s.after(t.last, limit)
    E.merge(t, p)
    if (!p.items.length) {
      t.known = t.last
      t.buffer.clear()
    }
  }
  return rounds
}
const seqs = (t) => t.items.map((m) => m.seq)

test('in-order pushes append, duplicates are dropped', () => {
  const t = E.timeline(ME)
  E.load(t, page([], 0))
  assert.equal(E.receive(t, msg(1)), 'added')
  assert.equal(E.receive(t, msg(2)), 'added')
  assert.equal(E.receive(t, msg(2)), 'duplicate')
  assert.equal(E.receive(t, msg(1)), 'duplicate')
  assert.deepEqual(seqs(t), [1, 2])
  assert.equal(E.behind(t), false)
})

test('out-of-order pushes are buffered and drained without paging', () => {
  const t = E.timeline(ME)
  E.load(t, page([], 0))
  assert.equal(E.receive(t, msg(3)), 'buffered')
  assert.equal(E.receive(t, msg(2)), 'buffered')
  assert.equal(E.behind(t), true)
  assert.deepEqual(E.missing(t), [1])
  assert.equal(E.receive(t, msg(1)), 'added')
  assert.deepEqual(seqs(t), [1, 2, 3])
  assert.equal(E.behind(t), false)
})

test('a lost push is detected as a gap and filled by afterSeq paging', () => {
  const s = server(3)
  const t = E.timeline(ME)
  E.load(t, page([], 0))
  E.receive(t, s.all[0])
  E.receive(t, s.all[2]) // 2 lost
  assert.deepEqual(E.missing(t), [2])
  catchUp(t, s)
  assert.deepEqual(seqs(t), [1, 2, 3])
  s.all.push(msg(4), msg(5))
  E.receive(t, s.all[4]) // 4 lost
  catchUp(t, s)
  assert.deepEqual(seqs(t), [1, 2, 3, 4, 5])
  assert.ok(E.consistent(t))
})

test('shuffled, duplicated and missing frames always converge to the server timeline', () => {
  for (let seed = 1; seed <= 200; seed++) {
    const r = rng(seed)
    const s = server(60)
    const t = E.timeline(ME)
    E.load(t, page([], 0))
    const frames = []
    for (const m of s.all) {
      if (r() < 0.15) continue // lost
      frames.push(m)
      if (r() < 0.2) frames.push(m) // duplicated
    }
    for (let i = frames.length - 1; i > 0; i--) {
      const j = Math.floor(r() * (i + 1))
      ;[frames[i], frames[j]] = [frames[j], frames[i]]
    }
    for (const f of frames) E.receive(t, f)
    catchUp(t, s, 10)
    assert.deepEqual(seqs(t), s.all.map((m) => m.seq), 'seed ' + seed)
    assert.ok(E.consistent(t))
    assert.equal(t.buffer.size, 0)
  }
})

test('offline catch-up of 50 messages with page size 10 while new messages keep arriving', () => {
  const s = server(20)
  const t = E.timeline(ME)
  E.load(t, s.before(1e9, 30))
  assert.equal(t.last, 20)
  // Offline: 50 more are stored, none pushed.
  for (let i = 21; i <= 70; i++) s.all.push(msg(i))
  t.known = 70 // learned from a sync frame
  let rounds = 0
  while (E.behind(t)) {
    const p = s.after(t.last, 10)
    // During catch-up a new message is stored and pushed live, sometimes ahead of the paging.
    if (rounds < 3) {
      const next = msg(s.all.length + 1)
      s.all.push(next)
      E.receive(t, next)
    }
    E.merge(t, p)
    rounds++
  }
  assert.deepEqual(seqs(t), s.all.map((m) => m.seq))
  assert.equal(new Set(seqs(t)).size, t.items.length, 'no duplicates')
  assert.ok(rounds >= 5, 'paged at least 5 times, got ' + rounds)
})

test('history loads upward and stops at seq 1', () => {
  const s = server(95)
  const t = E.timeline(ME)
  E.load(t, s.before(1e9, 30))
  assert.equal(t.first, 66)
  assert.equal(t.hasOlder, true)
  let guard = 0
  while (t.hasOlder && guard++ < 10) E.prepend(t, s.before(t.first, 30))
  assert.equal(t.first, 1)
  assert.equal(t.hasOlder, false)
  assert.deepEqual(seqs(t), s.all.map((m) => m.seq))
  // A repeated or overlapping older page changes nothing.
  assert.equal(E.prepend(t, s.before(40, 30)), 0)
  assert.equal(t.items.length, 95)
})

test('pending sends merge by clientMsgId whichever arrives first', () => {
  const t = E.timeline(ME)
  E.load(t, page([], 0))
  const p = (id) => ({ clientMsgId: id, type: 'TEXT', text: 'x', card: null, body: 'x', state: 'sending', error: '', createdAt: '' })
  E.addPending(t, p('a'))
  E.addPending(t, p('b'))
  E.markPending(t, 'b', 'failed', 'net')
  assert.equal(t.pending[1].state, 'failed')
  // The push for 'a' comes before the HTTP answer; the answer then is a duplicate.
  E.receive(t, msg(1, ME, 'a'))
  assert.deepEqual(t.pending.map((x) => x.clientMsgId), ['b'])
  assert.equal(E.receive(t, msg(1, ME, 'a')), 'duplicate')
  // A peer message with the same client id does not settle my pending copy.
  E.receive(t, msg(2, PEER, 'b'))
  assert.deepEqual(t.pending.map((x) => x.clientMsgId), ['b'])
  // Retried 'b' is stored as seq 3; a buffered copy only settles once it is in the window.
  E.receive(t, msg(4, PEER))
  E.receive(t, msg(3, ME, 'b'))
  assert.deepEqual(t.pending, [])
  assert.deepEqual(seqs(t), [1, 2, 3, 4])
})

test('frames before the first load only raise known', () => {
  const s = server(3)
  const t = E.timeline(ME)
  assert.equal(E.receive(t, s.all[2]), 'early')
  assert.equal(t.items.length, 0)
  E.load(t, s.before(1e9, 30))
  assert.deepEqual(seqs(t), [1, 2, 3])
  assert.equal(E.behind(t), false)
})

test('client ids match the server pattern', () => {
  const id = E.clientId((b) => globalThis.crypto.getRandomValues(b))
  assert.match(id, /^[A-Za-z0-9_-]{8,64}$/)
})
