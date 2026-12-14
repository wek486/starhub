// V0.9 chat acceptance checks, one mode per call (infra/test-v09.ps1 restarts or kills IM instances
// between modes):  node tests/v09/chat-check.mjs <mode>
// Users: student1/3 (campus 1, student3 sells listings 101-108), student2 (campus 2), v09u1000xx
// (campus 1, password of student1). Each scenario uses its own buyer so conversations do not mix.
import assert from 'node:assert/strict'
import {
  E, PORTS, PRIVATE, ok, sleep, call, student, testUser, pool, waitFor, open, send, text, page, read,
  unread, view, cid, dbMessages, syncAll, Sock, handshake, imSql, imNum, coreSql, redis, remember,
  loadState, metric, latency, scanLogs,
} from './lib.mjs'

const { a, b, gateway: gw } = PORTS
const mode = process.argv[2]
const reason = (r) => r.body?.data?.reason
const expectRefused = (r, status, code, label) => {
  assert.equal(r.status, status, label + ' ' + JSON.stringify(r.body))
  if (code) assert.equal(reason(r), code, label)
}
const setListing = async (id, status) => {
  coreSql(`UPDATE listing SET status='${status}' WHERE id=${Number(id)}`)
  await sleep(700) // IM caches listing facts for listing-cache-ms (500 ms in this run)
}

async function functional() {
  const s1 = await student(1), s2 = await student(2), s3 = await student(3)
  const u1 = await testUser(100001), u2 = await testUser(100002), u3 = await testUser(100003), u4 = await testUser(100004)

  console.log('== Surface: health, authentication, request origin, unknown paths')
  assert.equal((await call(gw, '/api/v1/im/health')).data.status, 'UP')
  expectRefused(await call(gw, '/api/v1/conversations'), 401, null, 'no token')
  expectRefused(await call(gw, '/api/v1/conversations', { token: 'x.y.z' }), 401, null, 'bad token')
  expectRefused(await call(a, '/api/v1/conversations', { token: s1.token, body: { listingId: '101' }, headers: { 'X-StarHub-Client': 'other' } }), 403, null, 'missing client header')
  expectRefused(await call(a, '/api/v1/conversations', { token: s1.token, body: { listingId: '101' }, headers: { 'Sec-Fetch-Site': 'cross-site' } }), 403, null, 'cross-site write')
  expectRefused(await call(a, '/internal/anything', { token: s1.token }), 404, null, 'unknown path')
  ok('health public, 401 without/with bad token, 403 for foreign writes, 404 elsewhere')

  console.log('== Conversations: unique per (campus, listing, buyer, seller); refusals')
  const first = await open(gw, s1.token, 101)
  assert.equal(first.status, 200, JSON.stringify(first.body))
  assert.equal(first.data.created, true)
  assert.equal(first.data.role, 'BUYER')
  assert.equal(first.data.peer.id, '3')
  assert.equal(first.data.listing.title, coreSql('SELECT title FROM listing WHERE id=101'))
  const again = await open(a, s1.token, 101)
  assert.equal(again.data.id, first.data.id)
  assert.equal(again.data.created, false)
  const c = first.data.id
  const t0 = performance.now()
  const opens = await pool(Array.from({ length: 50 }, (_, i) => i), 50, (i) => open(i % 2 ? a : b, u1.token, 102))
  const openMs = performance.now() - t0
  assert.ok(opens.every((r) => r.status === 200), 'all 50 opens answered 200: ' + opens.map((r) => r.status).join(','))
  assert.equal(new Set(opens.map((r) => r.data.id)).size, 1, 'one conversation id')
  assert.equal(opens.filter((r) => r.data.created).length, 1, 'exactly one reported created')
  assert.equal(imNum('SELECT COUNT(*) FROM conversation WHERE listing_id=102 AND buyer_id=100001'), 1)
  assert.equal(imNum(`SELECT COUNT(*) FROM conversation_member WHERE conversation_id=${opens[0].data.id}`), 2)
  metric('concurrentOpen', { requests: 50, instances: 2, conversations: 1, wallMs: Math.round(openMs), latencyMs: latency(opens.map((r) => r.ms)) })
  ok(`50 concurrent opens over IM a+b -> 1 conversation, 2 members (${Math.round(openMs)} ms)`)
  expectRefused(await open(a, s3.token, 101), 400, 'SELF_CONVERSATION', 'self')
  expectRefused(await open(a, s2.token, 101), 404, 'LISTING_NOT_VISIBLE', 'other campus')
  expectRefused(await open(a, s1.token, 201), 404, 'LISTING_NOT_VISIBLE', 'listing of campus 2')
  expectRefused(await open(a, s1.token, 109), 404, 'LISTING_NOT_VISIBLE', 'pending listing')
  expectRefused(await open(a, s1.token, 110), 404, 'LISTING_NOT_VISIBLE', 'sold listing (new conversation)')
  expectRefused(await open(a, s1.token, 999999), 404, 'LISTING_NOT_VISIBLE', 'missing listing')
  expectRefused(await open(a, s1.token, 'abc'), 400, 'INVALID_LISTING', 'bad id')
  assert.equal(imNum('SELECT COUNT(*) FROM conversation WHERE listing_id IN (109,110,201,999999) OR buyer_id IN (2,3)'), 0)
  ok('self, other campus, pending, sold, missing and malformed listings refused; no rows written')

  console.log('== Idempotency: 100 concurrent retries of one message')
  const key = cid()
  const body = PRIVATE + ' 同一条消息重试'
  const t1 = performance.now()
  const retries = await pool(Array.from({ length: 100 }, (_, i) => i), 100, (i) => send(i % 2 ? a : b, s1.token, c, key, 'TEXT', body))
  const retryMs = performance.now() - t1
  assert.ok(retries.every((r) => r.status === 200), 'statuses ' + [...new Set(retries.map((r) => r.status))])
  assert.equal(new Set(retries.map((r) => r.data.message.id)).size, 1, 'one message id')
  assert.equal(new Set(retries.map((r) => r.data.message.seq)).size, 1, 'one seq')
  assert.equal(retries.filter((r) => !r.data.replayed).length, 1, 'exactly one original')
  assert.equal(imNum(`SELECT COUNT(*) FROM message WHERE client_msg_id='${key}'`), 1)
  assert.equal(imNum(`SELECT COUNT(*) FROM outbox WHERE type='MESSAGE' AND ref_id=${retries[0].data.message.id}`), 1)
  metric('concurrentRetry', { requests: 100, rows: 1, outboxRows: 1, replayed: 99, wallMs: Math.round(retryMs), latencyMs: latency(retries.map((r) => r.ms)) })
  ok(`100 retries over IM a+b -> 1 row, 1 outbox event, 99 replays (${Math.round(retryMs)} ms)`)
  expectRefused(await send(a, s1.token, c, key, 'TEXT', body + '!'), 409, 'CLIENT_MSG_ID_REUSED', 'same key, other text')
  const other = await open(a, s1.token, 103)
  expectRefused(await send(a, s1.token, other.data.id, key, 'TEXT', body), 409, 'CLIENT_MSG_ID_REUSED', 'same key, other conversation')
  expectRefused(await send(a, s1.token, c, key, 'LISTING_CARD', { listingId: '101' }), 409, 'CLIENT_MSG_ID_REUSED', 'same key, other type')
  ok('same key with other content, type or conversation -> 409 CLIENT_MSG_ID_REUSED')

  console.log('== Sender and content are decided by the server')
  const spoof = await call(a, `/api/v1/conversations/${c}/messages`, { token: s1.token, body: { clientMsgId: cid(), type: 'TEXT', body: PRIVATE + ' spoof', senderId: '3', seq: 999, conversationId: '1' } })
  assert.equal(spoof.status, 200)
  assert.equal(spoof.data.message.senderId, s1.user)
  assert.equal(String(spoof.data.message.conversationId), String(c))
  const html = PRIVATE + ' <img src=x onerror="alert(1)"><script>alert(2)</script>'
  const stored = await text(a, s1.token, c, html)
  assert.equal(stored.data.message.text, html)
  assert.equal(dbMessages(c).find((m) => m.seq === stored.data.message.seq).body, html)
  expectRefused(await text(a, s1.token, c, '  \n '), 400, 'EMPTY_TEXT', 'blank')
  expectRefused(await text(a, s1.token, c, 'x\u0007y'), 400, 'INVALID_TEXT', 'control char')
  expectRefused(await text(a, s1.token, c, 'a'.repeat(1001)), 400, 'TEXT_TOO_LONG', '1001 chars')
  assert.equal((await text(a, s1.token, c, '😀'.repeat(1000))).status, 200, '1000 emoji = 1000 code points')
  expectRefused(await send(a, s1.token, c, cid(), 'IMAGE', 'x'), 400, 'INVALID_TYPE', 'image type')
  expectRefused(await send(a, s1.token, c, 'short', 'TEXT', 'x'), 400, 'INVALID_CLIENT_MSG_ID', 'short key')
  expectRefused(await send(a, s1.token, c, cid(), 'TEXT', { text: 'x' }), 400, 'INVALID_BODY', 'object body')
  ok('sender/seq/conversation from the client ignored; HTML kept verbatim as text; text rules enforced')

  console.log('== Listing cards: only a listing id, snapshot built by the server')
  const forged = await send(a, s1.token, c, cid(), 'LISTING_CARD', { listingId: '101', title: '伪造标题', priceCent: 1, image: '../../etc' })
  assert.equal(forged.status, 200, JSON.stringify(forged.body))
  const [title, price] = coreSql('SELECT title, price_cent FROM listing WHERE id=101').split('\t')
  assert.deepEqual([forged.data.message.card.title, String(forged.data.message.card.priceCent)], [title, price])
  assert.equal(forged.data.message.text, null)
  assert.equal((await send(a, s1.token, c, cid(), 'LISTING_CARD', '102')).data.message.card.listingId, '102')
  for (const [bad, code] of [['109', 'CARD_UNAVAILABLE'], ['110', 'CARD_UNAVAILABLE'], ['201', 'CARD_UNAVAILABLE'], ['999999', 'CARD_UNAVAILABLE']])
    expectRefused(await send(a, s1.token, c, cid(), 'LISTING_CARD', { listingId: bad }), 409, code, 'card ' + bad)
  expectRefused(await send(a, s1.token, c, cid(), 'LISTING_CARD', { listingId: 'x' }), 400, null, 'card x')
  ok('card snapshot from Core (forged title/price/image ignored); pending/sold/other campus/missing -> 409')

  console.log('== A third person sees nothing')
  const seller = await Sock.open(a, s3.token, 'seller')
  const stranger = await Sock.open(b, u2.token, 'stranger')
  for (const [label, r] of [
    ['view', await view(a, u2.token, c)], ['page', await page(a, u2.token, c, 'afterSeq=0')],
    ['send', await text(a, u2.token, c, PRIVATE + ' intrude')], ['read', await read(a, u2.token, c, 1)],
  ]) expectRefused(r, 404, null, 'stranger ' + label)
  assert.ok(!(await call(a, '/api/v1/conversations', { token: u2.token })).data.some((x) => x.id === c))
  stranger.send({ t: 'delivered', c, seq: 1 })
  const visible = await text(b, s1.token, c, PRIVATE + ' 只给卖家')
  await seller.frame((f) => f.t === 'msg' && f.c === c && f.m.seq === visible.data.message.seq, 'message push')
  await sleep(800)
  assert.equal(stranger.frames.filter((f) => f.c === c).length, 0, 'stranger socket got no frame of the conversation')
  assert.equal(seller.frames.filter((f) => f.t === 'delivered').length, 0, 'forged delivered not routed')
  const syncItems = await stranger.sync()
  assert.ok(!syncItems.some((x) => x.c === c), 'sync lists only own conversations')
  stranger.close()
  ok('view/page/send/read -> 404, absent from list and sync, no pushes, forged delivered ignored')

  console.log('== Read cursor and unread counts')
  const r3 = await open(a, u3.token, 103)
  const c3 = r3.data.id
  for (let i = 1; i <= 5; i++) await text(b, s3.token, c3, PRIVATE + ' 卖家消息 ' + i)
  assert.deepEqual((await unread(a, u3.token)).data, { total: 5, conversations: 1 })
  assert.equal((await view(a, u3.token, c3)).data.unread, 5)
  assert.deepEqual((await read(a, u3.token, c3, 3)).data, { readSeq: 3, unread: 2 })
  assert.deepEqual((await read(b, u3.token, c3, 1)).data, { readSeq: 3, unread: 2 }, 'never moves back')
  assert.deepEqual((await read(a, u3.token, c3, 999)).data, { readSeq: 5, unread: 0 }, 'capped at the end')
  expectRefused(await read(a, u3.token, c3, -1), 400, null, 'negative')
  assert.equal(imNum(`SELECT read_seq FROM conversation_member WHERE conversation_id=${c3} AND user_id=100003`), 5)
  assert.equal((await view(a, s3.token, c3)).data.peerReadSeq, 5)
  await text(a, u3.token, c3, PRIVATE + ' 买家回复')
  const sellerView = (await view(a, s3.token, c3)).data
  assert.equal(sellerView.unread, 1)
  assert.equal((await view(a, u3.token, c3)).data.readSeq, 5, 'sending must not imply reading')
  await text(b, s3.token, c3, PRIVATE + ' reading older history')
  assert.equal((await view(a, s3.token, c3)).data.unread, 1, 'reply does not erase incoming unread')
  ok('unread 5 -> read 3 -> 2; backwards ignored; 999 capped at 5; peerReadSeq 5; reply unread for seller')

  console.log('== Listing state rules')
  const c4 = (await open(a, s1.token, 104)).data.id
  try {
    await setListing(104, 'RESERVED')
    let v = (await view(a, s1.token, c4)).data
    assert.equal(v.canSend, true)
    assert.equal(v.notice, '商品已被预约')
    assert.equal((await text(a, s1.token, c4, PRIVATE + ' 预约中')).status, 200)
    expectRefused(await send(a, s1.token, c4, cid(), 'LISTING_CARD', '104'), 409, 'CARD_UNAVAILABLE', 'card of reserved')
    await setListing(104, 'SOLD')
    v = (await view(a, s1.token, c4)).data
    assert.equal(v.notice, '商品已售出')
    assert.equal((await text(a, s1.token, c4, PRIVATE + ' 已售出仍可沟通')).status, 200)
    await setListing(104, 'DRAFT')
    v = (await view(a, s1.token, c4)).data
    assert.equal(v.canSend, false)
    assert.equal(v.listing.available, false)
    assert.equal(v.listing.priceCent, 0, 'live facts hidden')
    expectRefused(await text(a, s1.token, c4, PRIVATE + ' 下架'), 409, 'READ_ONLY', 'withdrawn')
    assert.equal((await page(a, s1.token, c4, 'afterSeq=0')).data.items.length, 2, 'history still readable')
    expectRefused(await open(a, u4.token, 104), 404, 'LISTING_NOT_VISIBLE', 'new conversation on withdrawn')
    // An existing conversation is returned whatever the listing state.
    assert.equal((await open(a, s1.token, 104)).data.id, c4)
  } finally {
    await setListing(104, 'ON_SALE')
  }
  assert.equal((await view(a, s1.token, c4)).data.canSend, true)
  ok('RESERVED/SOLD: chat allowed with notice; DRAFT: read-only, live facts hidden, history kept; back on sale')

  console.log('== Gateway rate limit on sending')
  const c5 = (await open(gw, u4.token, 105)).data.id
  const burst = await pool(Array.from({ length: 80 }, (_, i) => i), 80, () => text(gw, u4.token, c5, PRIVATE + ' burst'))
  const limited = burst.filter((r) => r.status === 429)
  const sent = burst.filter((r) => r.status === 200)
  assert.ok(limited.length > 0, 'some sends limited')
  assert.ok(limited.every((r) => r.retryAfter > 0), 'Retry-After on 429')
  assert.equal(sent.length + limited.length, 80, 'only 200 or 429: ' + [...new Set(burst.map((r) => r.status))])
  assert.equal(imNum(`SELECT COUNT(*) FROM message WHERE conversation_id=${c5}`), sent.length)
  metric('gatewaySendBurst', { requests: 80, accepted: sent.length, limited: limited.length })
  ok(`80 concurrent sends through the gateway: ${sent.length} stored, ${limited.length} x 429 with Retry-After`)
  seller.close()
  remember('functional', { c })
}

// Realtime across instances: buyer on IM a, seller on IM b, buyer's second device on b.
async function realtime() {
  const buyer = await testUser(100005), seller = await student(3), phone = await testUser(100005, 'v09-phone')
  const c = (await open(a, buyer.token, 106)).data.id
  const sa = await Sock.open(a, buyer.token, 'buyer@a')
  const sb = await Sock.open(b, seller.token, 'seller@b')
  const sp = await Sock.open(b, phone.token, 'buyer-phone@b')
  assert.notEqual(sa.ready.node, sb.ready.node, 'two instances')
  assert.equal(sb.ready.userId, seller.user)
  // Heartbeat digest: changes when a cursor of mine moves (the browser resyncs on a change).
  const v1 = await sa.ping()
  assert.match(v1, /^\d+\.\d+\.\d+\.\d+$/)
  assert.equal(await sb.ping(), await sb.ping(), 'stable while nothing changes')
  console.log('== Cross-instance push, multi-device, delivered and read events')
  const hello = await text(a, buyer.token, c, PRIVATE + ' 你好')
  const got = await sb.frame((f) => f.t === 'msg' && f.m.id === hello.data.message.id, 'push to seller on b')
  assert.equal(got.m.text, PRIVATE + ' 你好')
  await sp.frame((f) => f.t === 'msg' && f.m.id === hello.data.message.id, 'own message on other device')
  sb.send({ t: 'delivered', c, seq: got.m.seq })
  await sa.frame((f) => f.t === 'delivered' && f.c === c && f.seq === got.m.seq, 'delivered receipt')
  await read(b, seller.token, c, got.m.seq)
  await sa.frame((f) => f.t === 'read' && f.c === c && f.u === seller.user && f.readSeq === got.m.seq, 'read receipt')
  assert.notEqual(await sa.ping(), v1, 'digest moved after new messages and reads')
  assert.equal(sa.closed, null, 'ping keeps the socket open')
  ok('buyer@a -> seller@b and buyer phone@b; delivered and read receipts routed back to a; ping digest changes')

  console.log('== 100 + 100 messages from both sides at the same time')
  const lat = []
  const sendMs = []
  const sentAt = new Map()
  const side = async (base, user, label) => {
    const ids = []
    for (let i = 1; i <= 100; i++) {
      const body = `${PRIVATE} ${label} #${String(i).padStart(3, '0')}`
      sentAt.set(body, performance.now())
      const r = await text(base, user.token, c, body)
      assert.equal(r.status, 200, JSON.stringify(r.body))
      sendMs.push(r.ms)
      ids.push(r.data.message)
    }
    return ids
  }
  const t0 = performance.now()
  const [mine, theirs] = await Promise.all([side(a, buyer, 'buyer'), side(b, seller, 'seller')])
  const wall = performance.now() - t0
  const total = 1 + 200
  await waitFor(() => new Set(sb.msgs(c).map((m) => m.seq)).size >= total || { seller: new Set(sb.msgs(c).map((m) => m.seq)).size }, 'seller got all', 30000)
  await waitFor(() => new Set(sa.msgs(c).map((m) => m.seq)).size >= total || { buyer: new Set(sa.msgs(c).map((m) => m.seq)).size }, 'buyer got all', 30000)
  for (const f of sb.frames) if (f.t === 'msg' && f.c === c && f.m.senderId === buyer.user && sentAt.has(f.m.text)) lat.push(f.at - sentAt.get(f.m.text))
  const db = dbMessages(c)
  assert.equal(db.length, total)
  assert.deepEqual(db.map((m) => m.seq), Array.from({ length: total }, (_, i) => i + 1), 'gap-free seq')
  for (const [list, who] of [[mine, buyer.user], [theirs, seller.user]]) {
    const seqs = list.map((m) => m.seq)
    assert.deepEqual(seqs, [...seqs].sort((x, y) => x - y), 'each sender keeps its order')
    assert.ok(list.every((m) => db[m.seq - 1].senderId === who && db[m.seq - 1].body === m.text))
  }
  for (const s of [sa, sb, sp]) {
    const t = E.timeline(s === sb ? seller.user : buyer.user)
    E.load(t, { items: [], lastSeq: 0, readSeq: 0, peerReadSeq: 0, hasMore: false })
    for (const m of s.msgs(c)) E.receive(t, m)
    await syncAll(a, (s === sb ? seller : buyer).token, c, t, 50)
    assert.deepEqual(t.items.map((m) => [m.seq, m.text]), db.map((m) => [m.seq, m.body]), s.label + ' equals DB')
  }
  const pending = imNum(`SELECT COUNT(*) FROM outbox WHERE conversation_id=${c} AND state='PENDING'`)
  metric('bothSides100', { messages: 200, wallMs: Math.round(wall), pushLatencyMs: latency(lat), outboxPending: pending, sendLatencyMs: latency(sendMs) })
  ok(`200 messages in ${Math.round(wall)} ms; seq 1..201 gap-free; per-sender order kept; 3 sockets equal DB; push p95 ${latency(lat).p95} ms`)
  for (const s of [sa, sb, sp]) s.close()
  remember('realtime', { c })
}

// Offline catch-up: 50 messages while the buyer is away, paged by 10 while 10 more arrive.
async function offline() {
  const buyer = await testUser(100006), seller = await student(3)
  const c = (await open(a, buyer.token, 107)).data.id
  console.log('== Offline: 50 messages, reconnect, page size 10, concurrent new messages')
  let sock = await Sock.open(a, buyer.token, 'buyer')
  await text(b, seller.token, c, PRIVATE + ' 上线前')
  await sock.frame((f) => f.t === 'msg' && f.c === c, 'first push')
  const t = E.timeline(buyer.user)
  E.load(t, (await page(a, buyer.token, c, 'limit=30')).data)
  sock.close()
  await sock.waitClosed('client close')
  for (let i = 1; i <= 50; i++) await text(b, seller.token, c, `${PRIVATE} 离线 ${i}`)
  sock = await Sock.open(b, buyer.token, 'buyer-back')
  const items = await sock.sync()
  const mine = items.find((x) => x.c === c)
  assert.equal(mine.lastSeq, 51)
  t.known = mine.lastSeq
  let extra = 0
  const pages = await syncAll(a, buyer.token, c, t, 10, async (n) => {
    if (n <= 3) {
      // New messages during catch-up arrive as pushes and via later pages.
      for (let k = 0; k < 3; k++) {
        const r = await text(b, seller.token, c, `${PRIVATE} 补齐中 ${n}.${k}`)
        extra++
        const f = await sock.frame((x) => x.t === 'msg' && x.m.id === r.data.message.id, 'live push during sync')
        E.receive(t, f.m)
      }
    }
  })
  const db = dbMessages(c)
  assert.equal(db.length, 51 + extra)
  assert.deepEqual(t.items.map((m) => m.seq), db.map((m) => m.seq), 'no gap')
  assert.equal(new Set(t.items.map((m) => m.seq)).size, t.items.length, 'no duplicate')
  assert.ok(pages >= 5, 'paged ' + pages + ' times')
  assert.ok(E.consistent(t))
  metric('offlineCatchUp', { offlineMessages: 50, arrivedDuringSync: extra, pageSize: 10, pages })
  ok(`50 offline + ${extra} concurrent messages caught up in ${pages} pages of 10; equals DB, no gap, no duplicate`)
  console.log('== History upward from the newest page')
  const h = E.timeline(buyer.user)
  E.load(h, (await page(a, buyer.token, c, 'limit=10')).data)
  let ups = 0
  while (h.hasOlder) { E.prepend(h, (await page(b, buyer.token, c, `beforeSeq=${h.first}&limit=10`)).data); ups++ }
  assert.deepEqual(h.items.map((m) => m.seq), db.map((m) => m.seq))
  ok(`history loaded upward in ${ups} pages to seq 1`)
  sock.close()
}

// Faulty pushes: dropped, duplicated, delayed (reordered) and failed publishes. The client engine
// still converges to the database, and the outbox drains.
async function faults() {
  const buyer = await testUser(100007), seller = await student(3)
  const c = (await open(a, buyer.token, 108)).data.id
  const sock = await Sock.open(a, buyer.token, 'buyer')
  const t = E.timeline(buyer.user)
  E.load(t, (await page(a, buyer.token, c, 'limit=30')).data)
  console.log('== Faults: drop every 3rd push, duplicate every 4th, delay up to 300 ms, fail every 5th publish')
  for (let i = 1; i <= 60; i++) await text(i % 2 ? a : b, seller.token, c, `${PRIVATE} 故障 ${i}`)
  await sleep(1500)
  const frames = sock.msgs(c)
  const seqs = frames.map((m) => m.seq)
  const duplicates = seqs.length - new Set(seqs).size
  const outOfOrder = seqs.some((s, i) => i > 0 && s < seqs[i - 1])
  let buffered = 0
  for (const m of frames) if (E.receive(t, m) === 'buffered') buffered++
  const gaps = E.missing(t).length
  await syncAll(a, buyer.token, c, t, 10)
  const db = dbMessages(c)
  assert.deepEqual(t.items.map((m) => m.seq), db.map((m) => m.seq))
  assert.ok(duplicates > 0, 'duplicates injected')
  assert.ok(gaps > 0 || buffered > 0, 'gaps or reordering observed')
  await waitFor(() => imNum(`SELECT COUNT(*) FROM outbox WHERE conversation_id=${c} AND state='PENDING'`) === 0 || 'pending', 'outbox drained', 60000)
  const attempts = imNum(`SELECT MAX(attempts) FROM outbox WHERE conversation_id=${c}`)
  metric('pushFaults', { messages: 60, framesSeen: seqs.length, duplicates, outOfOrder, bufferedOutOfOrder: buffered, gapsBeforeSync: gaps, maxOutboxAttempts: attempts })
  ok(`60 messages: ${seqs.length} frames, ${duplicates} duplicates, out of order ${outOfOrder}, gaps ${gaps}; engine equals DB; outbox drained (max attempts ${attempts})`)
  sock.close()
}

// Push failure after commit: the relay publishes it again later; the receiver gets it without paging.
async function republish() {
  const buyer = await testUser(100007), seller = await student(3)
  const c = (await open(a, buyer.token, 108)).data.id
  const sock = await Sock.open(b, buyer.token, 'buyer')
  console.log('== Every 2nd publish attempt of instance a fails: committed messages are delivered by the relay')
  const sent = []
  for (let i = 1; i <= 6; i++) sent.push((await text(a, seller.token, c, `${PRIVATE} 重投 ${i}`)).data.message)
  for (const m of sent) await sock.frame((f) => f.t === 'msg' && f.m.id === m.id, 'relayed push ' + m.seq, 20000)
  await waitFor(() => imNum(`SELECT COUNT(*) FROM outbox WHERE conversation_id=${c} AND state='PENDING'`) === 0 || 'pending', 'outbox drained', 30000)
  const retried = imNum(`SELECT COUNT(*) FROM outbox WHERE conversation_id=${c} AND type='MESSAGE' AND attempts>1 AND ref_id IN (${sent.map((m) => m.id).join(',')})`)
  assert.ok(retried >= 1, 'some messages needed the relay')
  ok(`6 messages committed, ${retried} first pushes failed, all delivered by the outbox relay`)
  sock.close()
}

// Transaction rollback: the insert succeeds, then the transaction fails. Nothing is stored.
async function rollbackStart() {
  const buyer = await testUser(100007)
  const c = (await open(b, buyer.token, 108)).data.id
  const before = imNum(`SELECT COUNT(*) FROM message WHERE conversation_id=${c}`)
  const lastSeq = imNum(`SELECT last_seq FROM conversation WHERE id=${c}`)
  const key = cid()
  const r = await text(a, buyer.token, c, PRIVATE + ' 回滚', key)
  assert.equal(r.status, 503, 'fault answers 503: ' + JSON.stringify(r.body))
  assert.equal(imNum(`SELECT COUNT(*) FROM message WHERE conversation_id=${c}`), before)
  assert.equal(imNum(`SELECT last_seq FROM conversation WHERE id=${c}`), lastSeq)
  assert.equal(imNum(`SELECT COUNT(*) FROM outbox WHERE type='MESSAGE' AND conversation_id=${c} AND created_at > UTC_TIMESTAMP(3) - INTERVAL 5 SECOND`), 0)
  remember('rollback', { c, key, before, lastSeq })
  ok('failure after insert rolled back message, seq and outbox event')
}
async function rollbackFinish() {
  const buyer = await testUser(100007)
  const { c, key, before, lastSeq } = loadState().rollback
  const r = await text(a, buyer.token, c, PRIVATE + ' 回滚', key)
  assert.equal(r.status, 200)
  assert.equal(r.data.replayed, false)
  assert.equal(r.data.message.seq, lastSeq + 1, 'no seq was burnt')
  assert.equal(imNum(`SELECT COUNT(*) FROM message WHERE conversation_id=${c}`), before + 1)
  ok('retry with the same clientMsgId after the rollback stored it once with the next seq')
}

// Crash: IM a dies (killed by the script) between crash-start and crash-finish.
async function crashStart() {
  const buyer = await testUser(100008), seller = await student(3)
  const c = (await open(a, buyer.token, 101)).data.id
  await text(a, seller.token, c, PRIVATE + ' 崩溃前')
  const t = E.timeline(buyer.user)
  E.load(t, (await page(a, buyer.token, c, 'limit=30')).data)
  remember('crash', { c, last: t.last })
  ok('conversation ready, buyer has seq ' + t.last)
}
async function crashDuring() {
  const buyer = await testUser(100008), seller = await student(3)
  const { c } = loadState().crash
  console.log('== IM a is down: the buyer reconnects to b, the seller keeps sending through b')
  assert.equal((await call(a, '/api/v1/im/health')).status, 0, 'instance a is down')
  const sock = await Sock.open(b, buyer.token, 'buyer@b')
  for (let i = 1; i <= 20; i++) await text(b, seller.token, c, `${PRIVATE} 宕机期间 ${i}`)
  await waitFor(() => sock.msgs(c).length >= 20 || sock.msgs(c).length, 'pushes via b', 20000)
  sock.close()
  for (let i = 1; i <= 10; i++) await text(b, seller.token, c, `${PRIVATE} 断线期间 ${i}`)
  ok('20 messages pushed through b while a is down; 10 more while the buyer is offline')
}
async function crashFinish() {
  const buyer = await testUser(100008)
  const { c, last } = loadState().crash
  const sock = await Sock.open(a, buyer.token, 'buyer@a-restarted')
  const items = await sock.sync()
  const t = E.timeline(buyer.user)
  E.load(t, (await page(a, buyer.token, c, 'limit=1')).data)
  t.items = []; t.first = 0; t.last = last; t.known = items.find((x) => x.c === c).lastSeq
  await syncAll(a, buyer.token, c, t, 10)
  const db = dbMessages(c).filter((m) => m.seq > last)
  assert.deepEqual(t.items.map((m) => m.seq), db.map((m) => m.seq))
  assert.equal(db.length, 30)
  await waitFor(() => imNum(`SELECT COUNT(*) FROM outbox WHERE state='PENDING' AND next_attempt_at < UTC_TIMESTAMP(3) - INTERVAL 10 SECOND`) === 0 || 'stale', 'outbox not stuck', 30000)
  ok('after the restart of a the buyer resynced 30 missed messages from seq ' + (last + 1) + '; no stuck outbox rows')
  sock.close()
}

// Sessions: logout, device removal, ticket replay, auth timeout, handshake origins.
async function sessions() {
  const seller = await student(3)
  console.log('== Logout and device removal close the socket; tickets are single use')
  const laptop = await testUser(100009, 'v09-laptop')
  const phone = await testUser(100009, 'v09-phone')
  const sl = await Sock.open(a, laptop.token, 'laptop')
  const sp = await Sock.open(b, phone.token, 'phone')
  const c = (await open(a, laptop.token, 102)).data.id
  // Device removal: the laptop removes the phone session.
  assert.equal((await call(PORTS.core, '/api/v1/me/sessions/' + phone.sid, { token: laptop.token, method: 'DELETE' })).status, 200)
  assert.equal((await sp.waitClosed('device removed', 8000)).code, 4401)
  assert.equal((await call(b, '/api/v1/im/tickets', { token: phone.token, method: 'POST' })).status, 401, 'removed device gets no ticket')
  const pushed = await text(b, seller.token, c, PRIVATE + ' 设备移除后')
  await sl.frame((f) => f.t === 'msg' && f.m.id === pushed.data.message.id, 'laptop still live')
  assert.equal((await call(PORTS.core, '/api/v1/auth/logout', { token: laptop.token, method: 'POST' })).status, 200)
  assert.equal((await sl.waitClosed('logout', 8000)).code, 4401)
  assert.equal((await view(a, laptop.token, c)).status, 401, 'old access token refused after logout')
  ok('device removal -> 4401 on that device only; logout -> 4401; old tokens refused')
  // Ticket replay, wrong first frame and silence.
  const fresh = await testUser(100009, 'v09-again')
  const t1 = await call(a, '/api/v1/im/tickets', { token: fresh.token, method: 'POST' })
  const one = Sock.raw('ws://127.0.0.1:8141' + t1.data.path, 'first')
  await one.opened
  one.send({ t: 'auth', ticket: t1.data.ticket })
  await one.frame((f) => f.t === 'ready', 'ready')
  const two = Sock.raw('ws://127.0.0.1:8142' + t1.data.path, 'replay')
  await two.opened
  two.send({ t: 'auth', ticket: t1.data.ticket })
  assert.equal((await two.waitClosed('replayed ticket')).code, 4401)
  const three = Sock.raw('ws://127.0.0.1:8141/api/v1/im/ws', 'no-auth')
  await three.opened
  three.send({ t: 'sync' })
  assert.equal((await three.waitClosed('frame before auth')).code, 4401)
  const four = Sock.raw('ws://127.0.0.1:8142/api/v1/im/ws', 'silent')
  await four.opened
  assert.equal((await four.waitClosed('auth timeout', 12000)).code, 4408)
  one.close()
  ok('ticket single use (replay on another instance -> 4401), frames before auth -> 4401, silence -> 4408')
  console.log('== Handshake origins (direct and through the gateway)')
  assert.equal(await handshake('http://127.0.0.1:8084/api/v1/im/ws', 'http://127.0.0.1:5182'), 101)
  assert.equal(await handshake('http://127.0.0.1:8084/api/v1/im/ws', 'https://evil.example'), 403)
  assert.equal(await handshake('http://127.0.0.1:8141/api/v1/im/ws', 'https://evil.example'), 403)
  ok('page origin 5182 accepted, foreign origin 403 at gateway and IM')
  console.log('== Socket through the gateway (what the browser uses)')
  const g = await testUser(100010)
  const gs = await Sock.open(gw, g.token, 'via-gateway')
  const gc = (await open(gw, g.token, 103)).data.id
  const m = await text(b, seller.token, gc, PRIVATE + ' 经网关')
  await gs.frame((f) => f.t === 'msg' && f.m.id === m.data.message.id, 'push through gateway')
  gs.close()
  ok('ticket + socket through the gateway receive pushes from instance b')
}

// Core regression through the gateway: auth, listings, search fallback, orders.
async function regress() {
  console.log('== Regression: login/refresh/me, listing detail and visibility, search fallback, order lifecycle')
  const s1 = await student(1)
  const me = await call(gw, '/api/v1/me', { token: s1.token })
  assert.equal(me.data.id, s1.user)
  const listing = await call(gw, '/api/v1/listings/105', { token: s1.token })
  assert.equal(listing.status, 200)
  assert.equal((await call(gw, '/api/v1/listings/201', { token: s1.token })).status, 404, 'other campus hidden')
  const search = await call(gw, '/api/v1/search/listings?q=' + encodeURIComponent(listing.data.title.slice(0, 2)) + '&size=5', { token: s1.token })
  assert.equal(search.status, 200, JSON.stringify(search.body))
  assert.ok(search.data.items.length >= 1)
  const key = crypto.randomUUID()
  const order = await call(gw, '/api/v1/orders', { token: s1.token, body: { listingId: '105', expectedVersion: listing.data.version }, headers: { 'Idempotency-Key': key } })
  assert.equal(order.status, 201, JSON.stringify(order.body))
  const replay = await call(gw, '/api/v1/orders', { token: s1.token, body: { listingId: '105', expectedVersion: listing.data.version }, headers: { 'Idempotency-Key': key } })
  assert.equal(replay.data.id, order.data.id)
  const cancel = await call(gw, `/api/v1/orders/${order.data.id}/cancel`, { token: s1.token, body: {}, headers: { 'Idempotency-Key': crypto.randomUUID() } })
  assert.equal(cancel.status, 200, JSON.stringify(cancel.body))
  assert.equal(cancel.data.state, 'CANCELLED')
  assert.equal((await call(gw, '/api/v1/listings/105', { token: s1.token })).status, 200, 'back on sale')
  ok(`me, listing detail, campus isolation, search (degraded=${search.data.degraded}), order reserve/replay/cancel`)
}

async function logs() {
  console.log('== Logs hold no tokens, tickets or chat text')
  const s1 = await student(1)
  const ticket = await call(a, '/api/v1/im/tickets', { token: s1.token, method: 'POST' })
  const hits = scanLogs([s1.token.split('.')[2], ticket.data.ticket, s1.sid])
  assert.deepEqual(hits, [], 'secrets in logs')
  const rows = imNum('SELECT COUNT(*) FROM message')
  ok(`no JWT, ticket, session id or chat text in .local/v09-*.log|err (${rows} messages written by the run)`)
}

const modes = {
  functional, realtime, offline, faults, republish, 'rollback-start': rollbackStart, 'rollback-finish': rollbackFinish,
  'crash-start': crashStart, 'crash-during': crashDuring, 'crash-finish': crashFinish, sessions, regress, logs,
}
if (!modes[mode]) throw Error('unknown mode ' + mode)
await modes[mode]()
process.exit(0)
