// V0.6 isolated acceptance for search, cursors, highlight, suggestion, cache and marketing routing.
// Started by infra/test-v06.ps1; it prints one line per passed group and throws on the first failure.
import assert from 'node:assert/strict'
import { SPECIAL } from './ids.mjs'
import {
  ALIAS, PORTS, call, env, expected, forgeCursor, internal, login, pageAll, query, redis, sameSequence, sql, sqlIds,
  text, waitFor,
} from './lib.mjs'

const { coreA, coreB, coreC, gateway, marketing, es } = PORTS
const log = (line) => console.log('PASS ' + line)
const one = await login(coreA, 1)
const two = await login(coreA, 2)
const three = await login(coreA, 3)

// ---------- 1. Filtering and global sorting equal MySQL, full pagination ----------
const cases = [
  { q: '', sort: 'latest' },
  { q: '', sort: 'price_asc' },
  { q: '', sort: 'price_desc' },
  { q: '', categoryId: 2, sort: 'latest' },
  { q: '', minPriceCent: 5000, maxPriceCent: 20000, sort: 'price_asc' },
  { q: '耳机', sort: 'latest' },
  { q: 'RTX', sort: 'price_desc' },
  { q: 'rtx', sort: 'latest' },
  { q: 'C++', sort: 'latest' },
  { q: '100%', sort: 'latest' },
  { q: '*', sort: 'latest' },
  { q: '_', sort: 'latest' },
  { q: '50*50', sort: 'price_asc' },
  { q: '[限时]', sort: 'latest' },
  { q: '考研', categoryId: 2, minPriceCent: 1000, sort: 'price_asc' },
  { q: '<b>', sort: 'latest' },
  { q: '不存在的商品zz', sort: 'latest' },
]
let pagesChecked = 0
for (const [campus, token] of [[1, one], [2, two]]) {
  for (const c of cases) {
    const criteria = { ...c, size: 50 }
    const { ids, pages } = await pageAll(coreA, token, criteria)
    sameSequence(ids, expected(campus, c), `campus ${campus} ${JSON.stringify(c)}`)
    assert.ok(pages.slice(0, -1).every((p) => p.items.length === 50), 'full pages before the last')
    pagesChecked += pages.length
  }
}
// Small pages over the largest set exercise many PIT renewals and equal-time / equal-price ties.
const tiny = await pageAll(coreA, one, { q: '', sort: 'price_asc', size: 7 }, 5000)
sameSequence(tiny.ids, expected(1, { sort: 'price_asc' }), 'size 7 price_asc')
pagesChecked += tiny.pages.length
const ties = sql("SELECT COUNT(*) FROM (SELECT published_at FROM listing WHERE campus_id=1 AND status='ON_SALE' GROUP BY published_at HAVING COUNT(*)>1) t")
log(`filters and sorts equal SQL: ${cases.length * 2 + 1} cases, ${pagesChecked} pages, ${ties} shared timestamps in campus 1`)

// ---------- 2. Relevance and Chinese analysis ----------
const relevance = await pageAll(coreA, one, { q: '降噪耳机', sort: 'relevance', size: 50 })
assert.deepEqual([...relevance.ids].sort(), [...expected(1, { q: '降噪耳机', sort: 'relevance' })].sort(), 'relevance set')
const rank = (id) => relevance.ids.indexOf(String(id))
assert.ok(rank(SPECIAL.titleHit) >= 0 && rank(SPECIAL.titleHit) < rank(SPECIAL.descriptionHit), 'title hit outranks description hit')
const items = relevance.pages.flatMap((p) => p.items)
const mean = (xs) => xs.reduce((s, x) => s + x, 0) / Math.max(1, xs.length)
const titleRanks = items.flatMap((x, i) => (x.highlight.titleHit ? [i] : []))
const descRanks = items.flatMap((x, i) => (!x.highlight.titleHit ? [i] : []))
assert.ok(mean(titleRanks) < mean(descRanks), 'title matches rank higher on average')
const analyzed = await (await fetch(`${es}/${ALIAS}/_analyze`, {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ field: 'title', text: '二手降噪耳机' }),
})).json()
const tokens = analyzed.tokens.map((t) => t.token)
assert.ok(tokens.includes('降噪') && tokens.includes('耳机'), 'cjk bigrams: ' + tokens.join(' '))
log(`relevance: ${relevance.ids.length} hits, title mean rank ${mean(titleRanks).toFixed(1)} < description ${mean(descRanks).toFixed(1)}; analyzer → ${tokens.join(' ')}`)

// ---------- 3. Cursor: instance switch, tampering, binding, expiry, release, last page ----------
const latest = { q: '', sort: 'latest', size: 50 }
const all = expected(1, latest)
let p1 = await call(coreA, query(latest), { token: one })
let p2 = await call(coreB, query(latest, p1.data.nextCursor), { token: one })
let p3 = await call(coreA, query(latest, p2.data.nextCursor), { token: one })
sameSequence([...p1.data.items, ...p2.data.items, ...p3.data.items].map((i) => i.id), all.slice(0, 150), 'A→B→A switch')
const cursor = p3.data.nextCursor
const [payload, mac] = cursor.split('.')
const flipped = payload.slice(0, 10) + (payload[10] === 'A' ? 'B' : 'A') + payload.slice(11)
for (const [label, c, token, criteria] of [
  ['tampered payload', flipped + '.' + mac, one, latest],
  ['tampered signature', payload + '.' + mac.slice(1) + 'A', one, latest],
  ['other campus', cursor, two, latest],
  ['changed query', cursor, one, { ...latest, q: '耳机' }],
  ['changed sort', cursor, one, { ...latest, sort: 'price_asc' }],
  ['garbage', 'abc', one, latest],
]) {
  const r = await call(coreA, query(criteria, c), { token })
  assert.equal(r.status, 400, label)
}
const stale = forgeCursor({ kind: 'es', campus: 1, sort: 'latest', expires: Math.floor(Date.now() / 1000) - 1,
  pit: 'cGl0LWZvcmdlZA', after: '[1,1]' }, latest)
const expiredReply = await call(coreA, query(latest, stale), { token: one })
assert.equal(expiredReply.status, 410)
assert.match(expiredReply.body.message, /重新搜索/)
// A released point in time is gone even though the signed cursor is still within its lifetime.
const released = await call(coreA, query(latest), { token: one })
assert.equal((await call(coreA, '/api/v1/search/release', { token: one, body: { cursor: released.data.nextCursor } })).status, 200)
assert.equal((await call(coreA, query(latest, released.data.nextCursor), { token: one })).status, 410)
assert.equal((await call(coreA, '/api/v1/search/release', { token: two, body: { cursor: cursor } })).status, 400)
// Last page closes the point in time; replaying its cursor is gone.
const few = { q: '收纳箱 a_b', sort: 'latest', size: 1 }
const fewAll = expected(1, few)
assert.ok(fewAll.length >= 2, 'need at least two hits')
let c = null, last = null, got = []
do {
  last = c
  const r = await call(coreA, query(few, c), { token: one })
  assert.equal(r.data.items.length, 1, 'exact final page must not lead to an empty page')
  got.push(...r.data.items.map((i) => i.id))
  c = r.data.nextCursor
} while (c)
sameSequence(got, fewAll, 'size 1 to the last page')
if (last) assert.equal((await call(coreA, query(few, last), { token: one })).status, 410, 'closed PIT after last page')
log('cursor works across Core and search instances; tamper/campus/query/sort → 400; expiry and released PIT → 410')

// ---------- 4. Writes while paging (snapshot + MySQL recheck) ----------
const before = expected(1, latest)
const page = await call(coreA, query(latest), { token: one })
const version = (id) => Number(sql(`SELECT version FROM listing WHERE id=${id}`))
// Pending item: "not visible" cached first, then approval must show it immediately.
assert.equal((await call(coreA, '/api/v1/listings/' + SPECIAL.pending, { token: one })).status, 404)
const review = await fetch(coreA + '/internal/admin/listings/' + SPECIAL.pending + '/review', {
  method: 'POST',
  headers: { 'X-Internal-Key': env.STARHUB_INTERNAL_KEY, 'X-Operator-Id': '1', 'Content-Type': 'application/json' },
  body: JSON.stringify({ decision: 'APPROVE', version: version(SPECIAL.pending) }),
})
assert.equal(review.status, 200)
assert.equal((await call(coreA, '/api/v1/listings/' + SPECIAL.pending, { token: one })).status, 200, 'approval visible at once')
assert.equal((await call(coreA, `/api/v1/listings/${SPECIAL.withdraw}/withdraw`, { token: three,
  body: { version: version(SPECIAL.withdraw) } })).status, 200)
assert.equal((await call(coreA, `/api/v1/listings/${SPECIAL.price}/price`, { token: three, method: 'PATCH',
  body: { priceCent: 3333, version: version(SPECIAL.price) } })).status, 200)
const esDoc = async (id) => (await (await fetch(`${es}/${ALIAS}/_doc/${id}`)).json())._source
await waitFor(async () => (await esDoc(SPECIAL.withdraw))?.status === 'DRAFT' &&
  (await esDoc(SPECIAL.pending))?.status === 'ON_SALE', 'events indexed')
const currentIndex = async () => Object.keys(await (await fetch(es + '/_alias/' + ALIAS)).json())[0]
const oldIndex = await currentIndex()
const rebuild = await fetch('http://127.0.0.1:8123/internal/rebuild', {
  method: 'POST', headers: { 'X-Internal-Key': env.STARHUB_INTERNAL_KEY },
})
assert.equal(rebuild.status, 200)
assert.notEqual(await currentIndex(), oldIndex, 'alias switched while PIT active')
let rest = [], next = page.data.nextCursor
while (next) {
  const r = await call(coreB, query(latest, next), { token: one })
  assert.equal(r.status, 200)
  rest.push(...r.data.items.map((i) => i.id))
  next = r.data.nextCursor
}
const traversed = [...page.data.items.map((i) => i.id), ...rest]
sameSequence(traversed, before.filter((id) => id !== String(SPECIAL.withdraw)), 'snapshot paging during writes')
assert.ok(!traversed.includes(String(SPECIAL.pending)), 'published after the snapshot')
const fresh = await call(coreA, query({ q: '', sort: 'latest', size: 5 }), { token: one })
assert.equal(fresh.data.items[0].id, String(SPECIAL.pending), 'a new search sees the new item first')
log(`writes during paging: ${traversed.length} items, no duplicates or gaps; withdrawn item skipped, new item only in new search`)

// ---------- 5. Degraded search ----------
const deg = { q: '耳机', sort: 'price_desc', size: 50 }
const first = await call(coreC, query(deg), { token: one })
assert.equal(first.status, 200)
assert.equal(first.data.degraded, true)
assert.equal(first.data.reset, false)
assert.equal(first.data.sort, 'latest')
const degIds = [...first.data.items.map((i) => i.id)]
for (let cur = first.data.nextCursor; cur;) {
  const r = await call(coreC, query(deg, cur), { token: one })
  assert.equal(r.data.degraded, true)
  degIds.push(...r.data.items.map((i) => i.id))
  cur = r.data.nextCursor
}
sameSequence(degIds, expected(1, { q: '耳机', sort: 'latest' }), 'MySQL keyset fallback')
const esCursor = (await call(coreA, query(deg), { token: one })).data.nextCursor
const switched = await call(coreC, query(deg, esCursor), { token: one })
assert.equal(switched.data.degraded, true)
assert.equal(switched.data.reset, true, 'ES cursor is reset, not continued, when search is down')
sameSequence(switched.data.items.map((i) => i.id), expected(1, { q: '耳机', sort: 'latest' }).slice(0, 50), 'reset page')
const degSuggest = await call(coreC, '/api/v1/search/suggest?q=' + encodeURIComponent('耳机'), { token: one })
assert.equal(degSuggest.data.degraded, true)
log(`search down: MySQL keyset ${degIds.length} items equal SQL, ES cursor reset to first page, suggestions degraded`)

// ---------- 6. Highlight, suggestion, isolation, input limits ----------
const markup = await call(coreA, query({ q: '<b>', sort: 'latest' }), { token: one })
const hl = markup.data.items.find((i) => i.id === String(SPECIAL.markup)).highlight
assert.equal(hl.title.map((s) => s.text).join(''), '<b>加粗</b> 宿舍台灯')
assert.deepEqual(hl.title[0], { text: '<b>', hit: true })
const sug = await call(coreA, '/api/v1/search/suggest?q=' + encodeURIComponent('耳'), { token: one })
assert.ok(sug.data.items.length >= 1 && sug.data.items.length <= 8)
assert.equal(new Set(sug.data.items.map((s) => s.title)).size, sug.data.items.length, 'unique titles')
const sugIds = sug.data.items.map((s) => s.id).join(',')
assert.equal(sql(`SELECT COUNT(*) FROM listing WHERE id IN (${sugIds}) AND campus_id=1 AND status='ON_SALE'`), String(sug.data.items.length))
assert.ok(sug.data.items.every((s) => s.title.includes('耳')))
const other = await call(coreA, '/api/v1/search/suggest?q=' + encodeURIComponent('松林专属'), { token: one })
assert.equal(other.data.items.length, 0, 'other campus suggestion hidden')
assert.equal((await call(coreA, '/api/v1/search/suggest?q=' + encodeURIComponent('松林专属'), { token: two })).data.items.length, 1)
for (const q of ['%', '*', '?', '\\', '"', "'", '<script>', '　']) {
  assert.equal((await call(coreA, '/api/v1/search/suggest?q=' + encodeURIComponent(q), { token: one })).status, 200, 'suggest ' + q)
  assert.equal((await call(coreA, query({ q, sort: 'latest' }), { token: one })).status, 200, 'search ' + q)
}
for (const bad of [{ q: 'x'.repeat(101) }, { size: 51 }, { size: 0 }, { sort: 'score' }, { minPriceCent: 9, maxPriceCent: 1 },
  { categoryId: 0 }, { minPriceCent: -1 }]) {
  assert.equal((await call(coreA, query({ sort: 'latest', ...bad }), { token: one })).status, 400, JSON.stringify(bad))
}
assert.equal((await call(coreA, query({ q: '松林专属', sort: 'latest' }), { token: one })).data.items.length, 0)
assert.equal((await call(coreA, query({ q: '松林专属', sort: 'latest' }), { token: two })).data.items.length, 1)
assert.equal((await call(coreA, query({ sort: 'latest' }))).status, 401)
// Legacy call shape from V0.5 clients and test-nacos.ps1.
const legacy = await call(coreA, '/api/v1/search/listings?q=' + encodeURIComponent('耳机'), { token: one })
assert.equal(legacy.status, 200)
assert.ok(legacy.data.items.every((i) => typeof i.id === 'string' && typeof i.title === 'string'))
log('text-segment highlight, suggestions (≤8, unique, campus + ON_SALE), special characters, limits, campus isolation')

// ---------- 7. Detail cache ----------
const metrics = () => internal(coreA, '/internal/metrics')
const sqlCount = (m, name) => m.sql['ListingMapper.' + name] ?? 0
const hot = sqlIds(`SELECT id FROM listing WHERE campus_id=1 AND status='ON_SALE' AND id<790000 ORDER BY id LIMIT 1 OFFSET 777`)[0]
await internal(coreA, '/internal/metrics/reset', 'POST')
const burst = await Promise.all(Array.from({ length: 200 }, () => call(coreA, '/api/v1/listings/' + hot, { token: one })))
assert.ok(burst.every((r) => r.status === 200 && r.data.id === hot))
let m = await metrics()
assert.equal(sqlCount(m, 'findOne'), 1, 'one detail query for 200 concurrent cold requests')
assert.equal(sqlCount(m, 'campusOf'), 200, 'campus is still checked on every request')
log(`stampede: 200 concurrent → findOne=${sqlCount(m, 'findOne')}, campusOf=${sqlCount(m, 'campusOf')}, coalesced=${m.cache.coalesced}`)
await internal(coreA, '/internal/metrics/reset', 'POST')
for (let i = 0; i < 50; i++) assert.equal((await call(coreA, '/api/v1/listings/1', { token: one })).status, 404)
m = await metrics()
assert.equal(sqlCount(m, 'findOne'), 1, 'not-found is cached')
assert.ok(m.cache.nullHits >= 49)
// Cross campus: campus 1 warmed the key, campus 2 still gets 404.
assert.equal((await call(coreA, '/api/v1/listings/' + hot, { token: two })).status, 404)
assert.equal((await call(coreB, '/api/v1/listings/' + hot, { token: two })).status, 404)
// Price change is visible at once on both Core instances.
assert.equal((await call(coreB, '/api/v1/listings/' + SPECIAL.price, { token: one })).data.priceCent, 3333)
assert.equal((await call(coreA, `/api/v1/listings/${SPECIAL.price}/price`, { token: three, method: 'PATCH',
  body: { priceCent: 4444, version: version(SPECIAL.price) } })).status, 200)
assert.equal((await call(coreA, '/api/v1/listings/' + SPECIAL.price, { token: one })).data.priceCent, 4444)
assert.equal((await call(coreB, '/api/v1/listings/' + SPECIAL.price, { token: one })).data.priceCent, 4444)
assert.equal((await call(coreA, '/api/v1/listings/' + SPECIAL.withdraw, { token: one })).status, 404, 'withdrawn')
// Reserve, cancel, timeout release, completion.
const detail = async (id) => call(coreA, '/api/v1/listings/' + id, { token: one })
const reserve = async () => {
  const d = await detail(SPECIAL.trade)
  assert.equal(d.status, 200)
  const r = await call(coreA, '/api/v1/orders', { token: one, body: { listingId: SPECIAL.trade, expectedVersion: d.data.version },
    headers: { 'Idempotency-Key': crypto.randomUUID() } })
  assert.equal(r.status, 201)
  assert.equal((await detail(SPECIAL.trade)).status, 404, 'reserved is hidden at once')
  return r.data.id
}
const act = async (order, action, token) => (await call(coreA, `/api/v1/orders/${order}/${action}`, { token, body: {},
  headers: { 'Idempotency-Key': crypto.randomUUID() } })).status
let order = await reserve()
assert.equal(await act(order, 'cancel', one), 200)
assert.equal((await detail(SPECIAL.trade)).status, 200, 'cancel releases at once')
order = await reserve()
sql(`UPDATE trade_order SET expires_at=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE id=${order}`)
await waitFor(async () => (await detail(SPECIAL.trade)).status === 200, 'timeout release visible', 15000)
order = await reserve()
assert.equal(await act(order, 'handover', three), 200)
assert.equal(await act(order, 'confirm', one), 200)
assert.equal((await detail(SPECIAL.trade)).status, 404, 'sold')
log('cache invalidation: approve, price, withdraw, reserve, cancel, timeout, complete; cross-campus 404 on both instances')

// The independent queue removes a stale entry that the commit hook never saw.
const queueKey = `starhub:v2:listing:{${SPECIAL.queue}}:d:1`
assert.equal((await detail(SPECIAL.queue)).status, 200)
const row = (await detail(SPECIAL.queue)).data
// Feed JSON through stdin so Windows command-line parsing cannot remove its quotes.
const cached = JSON.parse(redis('GET', queueKey))
const staleJson = JSON.stringify({ ...cached, priceCent: 1 })
assert.equal(redis('PSETEX', queueKey, '60000', staleJson), 'OK')
assert.equal(JSON.parse(redis('GET',queueKey)).priceCent, 1)
assert.equal((await detail(SPECIAL.queue)).data.priceCent, 1, 'stale value served before the event')
sql(`INSERT INTO outbox(event_id,event_type,aggregate_id,version,payload,created_at)
  SELECT UUID(),'ListingChanged',id,version,JSON_OBJECT('id',CAST(id AS CHAR),'campusId',CAST(campus_id AS CHAR),
    'version',version,'status',status,'title',title,'description',description,'priceCent',price_cent,
    'categoryId',CAST(category_id AS CHAR),'publishedAt',DATE_FORMAT(published_at,'%Y-%m-%dT%H:%i:%s')),UTC_TIMESTAMP(3)
  FROM listing WHERE id=${SPECIAL.queue}`)
await waitFor(async () => (await detail(SPECIAL.queue)).data.priceCent === row.priceCent, 'cache queue eviction', 15000)
log('starhub.listing-cache queue evicted a stale entry independently of the search queue')

// Redis error on the cache key: served from MySQL, isolation intact, cache resumes later.
const brokenKey = `starhub:v2:listing:{${SPECIAL.broken}}:d:1`
redis('DEL', brokenKey)
redis('HSET', brokenKey, 'wrong', 'type')
await internal(coreA, '/internal/metrics/reset', 'POST')
const fallback = await detail(SPECIAL.broken)
assert.equal(fallback.status, 200)
assert.equal(fallback.data.title, '缓存故障测试台灯 V06')
assert.equal((await call(coreA, '/api/v1/listings/' + SPECIAL.broken, { token: two })).status, 404)
m = await metrics()
assert.ok(m.cache.errors >= 1 && m.cache.bypassing === true, JSON.stringify(m.cache))
redis('DEL', brokenKey)
await new Promise((r) => setTimeout(r, 5600))
await detail(SPECIAL.broken)
assert.equal(redis('TYPE', brokenKey), 'string', 'cache resumes after the bypass window')
log(`cache failure falls back to MySQL (errors=${m.cache.errors}, bypassed=${m.cache.bypassed}) and resumes`)

// ---------- 8. Marketing service behind the gateway ----------
const health = await call(gateway, '/api/v1/marketing/health')
assert.equal(health.status, 200)
assert.deepEqual(health.data, { service: 'starhub-marketing', status: 'UP' })
const forged = { 'X-User-Id': '1', 'X-Demo-User': '1', 'X-Operator-Id': '1', 'X-Internal-Key': env.STARHUB_INTERNAL_KEY }
assert.equal((await call(gateway, '/api/v1/marketing/campaigns')).status, 401)
assert.equal((await call(gateway, '/api/v1/marketing/campaigns', { headers: forged })).status, 401)
assert.equal((await call(marketing, '/api/v1/marketing/campaigns', { headers: forged })).status, 401, 'direct port too')
assert.equal((await call(gateway, '/api/v1/marketing/campaigns', { token: 'bad.token.value' })).status, 401)
const mine = await call(gateway, '/api/v1/marketing/campaigns', { token: one, headers: { 'X-User-Id': '2' } })
assert.equal(mine.status, 200)
assert.equal(mine.data.viewerId, '1', 'identity from the token, not the header')
assert.equal((await fetch(gateway + '/api/v1/marketing/campaigns', { method: 'POST',
  headers: { Authorization: 'Bearer ' + one } })).status, 403, 'writes need X-StarHub-Client')
assert.equal((await call(gateway, '/api/v1/marketing/unknown', { token: one })).status, 404)
assert.equal((await call(gateway, '/api/v1/ping')).data, 'pong', 'Core route still served')
assert.equal((await call(gateway, '/internal/metrics')).status, 404, 'internal paths are not routed')
const throwaway = await login(coreA, 1)
assert.equal((await call(gateway, '/api/v1/marketing/campaigns', { token: throwaway })).status, 200)
assert.equal((await call(coreA, '/api/v1/auth/logout', { token: throwaway, body: {} })).status, 200)
assert.equal((await call(gateway, '/api/v1/marketing/campaigns', { token: throwaway })).status, 401, 'logout applies to marketing')
log('marketing: public health only, forged identity headers ignored, logout honoured, Core route intact')

for (const token of [one, two, three]) await call(coreA, '/api/v1/auth/logout', { token, body: {} })
console.log('V0.6 search, cache and marketing acceptance passed.')
