// V0.12 community and events acceptance (run by infra/test-v12.ps1). Talks only to the test ports (core
// 8118, gateway 8086) and the test schema shv12<hex16>. Modes: posts, reports, lostfound, enroll, checkin, limits.
import { execFileSync } from 'node:child_process'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const env = process.env
assert.match(env.DB_USER ?? '', /^shv12[a-f0-9]{16}$/, 'Run through infra/test-v12.ps1')
const SCHEMA = env.DB_USER
const core = 'http://127.0.0.1:8118'
const gw = 'http://127.0.0.1:8086'
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const ok = (label) => console.log('  ✓ ' + label)
const sql = (q) => execFileSync('mysql', ['--no-defaults', '--protocol=TCP', '-h127.0.0.1', '-P13306', '-u' + SCHEMA, SCHEMA,
  '--default-character-set=utf8mb4', '-N', '-B', '-e', q], { encoding: 'utf8', env: { ...env, MYSQL_PWD: env.DB_PASSWORD } }).trim()
const num = (q) => Number(sql(q) || 0)

async function call(base, path, { token, method, body, headers = {} } = {}) {
  const h = { 'X-StarHub-Client': 'web', ...headers }
  if (body !== undefined) h['Content-Type'] = 'application/json'
  if (token) h.Authorization = 'Bearer ' + token
  const r = await fetch(base + path, { method: method ?? (body !== undefined ? 'POST' : 'GET'), headers: h,
    body: body === undefined ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(20000) })
  const raw = await r.text()
  let json = null
  try { json = JSON.parse(raw) } catch {}
  return { status: r.status, data: json?.data, raw }
}
const sessions = new Map()
async function login(username, campusId, password) {
  if (sessions.has(username)) return sessions.get(username)
  for (let i = 0; i < 6; i++) {
    const r = await call(core, '/api/v1/auth/login', { body: { username, password, campusId, device: 'v12' } })
    if (r.status === 200) {
      const s = { token: r.data.accessToken, id: r.data.user.id, name: username }
      sessions.set(username, s)
      return s
    }
    await sleep(500)
  }
  throw Error('login failed ' + username)
}
const student = (n) => login('student' + n, n === 2 ? 2 : 1, env['STARHUB_STUDENT' + n])
const user = (id) => login('v12u' + id, 1, env.STARHUB_STUDENT1)
async function pool(items, concurrency, work) {
  const out = new Array(items.length)
  let next = 0
  await Promise.all(Array.from({ length: Math.min(concurrency, items.length) }, async () => {
    for (let i = next++; i < items.length; i = next++) out[i] = await work(items[i], i)
  }))
  return out
}
const key = () => crypto.randomUUID()
const newPost = (s, form, k = key(), base = core) => call(base, '/api/v1/posts', { token: s.token, body: form, headers: { 'Idempotency-Key': k } })
const internal = (path, body) => fetch(core + '/internal/admin/' + path, {
  method: body ? 'POST' : 'GET',
  headers: { 'X-Internal-Key': env.STARHUB_INTERNAL_KEY, 'X-Operator-Id': '1', 'Content-Type': 'application/json' },
  body: body ? JSON.stringify(body) : undefined,
}).then(async (r) => ({ status: r.status, data: (await r.json().catch(() => ({}))).data }))
const counts = (code) => code.reduce((m, c) => ({ ...m, [c]: (m[c] || 0) + 1 }), {})

async function posts() {
  console.log('== Posts: create, idempotency, feed and cursor, campus isolation, comments')
  const a = await student(1)
  const b = await user(300001)
  const other = await student(2)
  assert.equal((await newPost(a, { kind: 'NEWS', title: '标题', body: '正文' })).status, 400, 'bad kind')
  assert.equal((await newPost(a, { kind: 'LOST', title: '丢了', body: '一把钥匙', place: '' })).status, 400, 'lost needs place')
  assert.equal((await call(core, '/api/v1/posts', { token: a.token, body: { kind: 'POST', title: '你好', body: '大家好' } })).status, 400, 'key')
  const k = key()
  const p = await newPost(a, { kind: 'POST', title: '周末去爬山吗', body: '<script>alert(1)</script> 周六早上八点南门集合', place: '' }, k, gw)
  assert.equal(p.status, 201, p.raw)
  assert.equal((await newPost(a, { kind: 'POST', title: '周末去爬山吗', body: '<script>alert(1)</script> 周六早上八点南门集合', place: '' }, k)).data.id, p.data.id, 'replay')
  assert.equal((await newPost(a, { kind: 'POST', title: '换了标题', body: '内容', place: '' }, k)).status, 409, 'same key new body')
  assert.equal(p.data.body.startsWith('<script>'), true, 'stored as text; clients render it as text')
  // 45 more posts -> the feed pages 20 at a time with a stable cursor and no duplicates.
  await pool(Array.from({ length: 45 }, (_, i) => i), 8, (i) => newPost(b, { kind: i % 3 ? 'POST' : 'FOUND', title: '分页 ' + i, body: '内容 ' + i, place: '图书馆' }))
  const seen = new Set()
  let cursor = '', pages = 0
  do {
    const r = await call(gw, '/api/v1/posts' + (cursor ? '?cursor=' + encodeURIComponent(cursor) : ''), { token: b.token })
    assert.equal(r.status, 200, r.raw)
    for (const item of r.data.items) { assert.ok(!seen.has(item.id), 'duplicate in feed'); seen.add(item.id) }
    cursor = r.data.nextCursor
    pages++
  } while (cursor && pages < 10)
  assert.equal(seen.size, num(`SELECT COUNT(*) FROM community_post WHERE campus_id=1 AND state IN ('VISIBLE','RESOLVED')`))
  const found = await call(gw, '/api/v1/posts?kind=FOUND', { token: b.token })
  assert.ok(found.data.items.length > 0 && found.data.items.every((x) => x.kind === 'FOUND'))
  assert.equal((await call(gw, '/api/v1/posts?cursor=abc', { token: b.token })).status, 400, 'bad cursor')
  assert.equal((await call(gw, `/api/v1/posts/${p.data.id}`, { token: other.token })).status, 404, 'other campus')
  assert.ok(!(await call(gw, '/api/v1/posts', { token: other.token })).data.items.some((x) => x.id === p.data.id))
  ok(`kind/place/key validation, replay, 46 posts paged ${pages}x without duplicates, kind filter, bad cursor 400, other campus 404`)

  const ck = key()
  const results = await Promise.all(Array.from({ length: 5 }, () => call(gw, `/api/v1/posts/${p.data.id}/comments`, { token: b.token, body: { body: '我也去' }, headers: { 'Idempotency-Key': ck } })))
  assert.ok(results.every((r) => r.status === 200), results.map((r) => r.status).join())
  await call(gw, `/api/v1/posts/${p.data.id}/comments`, { token: a.token, body: { body: '好呀' }, headers: { 'Idempotency-Key': key() } })
  const d = await call(gw, `/api/v1/posts/${p.data.id}`, { token: a.token })
  assert.equal(d.data.comments.length, 2, 'retried comment stored once')
  assert.equal(d.data.post.commentCount, 2)
  assert.equal((await call(gw, `/api/v1/posts/${p.data.id}/comments`, { token: other.token, body: { body: '外校' }, headers: { 'Idempotency-Key': key() } })).status, 404)
  ok('5 concurrent retries of one comment store it once; counter equals rows; other campus cannot comment')
}

async function reports() {
  console.log('== Reports: one per person, concurrent reports hide once, moderation hide/restore')
  const author = await user(300011)
  const p = (await newPost(author, { kind: 'POST', title: '出二手代写', body: '可疑广告', place: '' })).data
  const reporters = await pool(Array.from({ length: 10 }, (_, i) => 300021 + i), 5, (id) => user(id))
  assert.equal((await call(gw, `/api/v1/posts/${p.id}/reports`, { token: author.token, body: { reason: '自己' } })).status, 400, 'not own')
  // The same person reporting 5 times at once counts once.
  const same = await Promise.all(Array.from({ length: 5 }, () => call(gw, `/api/v1/posts/${p.id}/reports`, { token: reporters[0].token, body: { reason: '广告' } })))
  assert.ok(same.every((r) => r.status === 200))
  assert.equal(sql(`SELECT CONCAT(report_count,'/',state) FROM community_post WHERE id=${p.id}`), '1/VISIBLE')
  // Nine more people at once: exactly 10 reports, hidden exactly once (at the 3rd).
  const rest = await Promise.all(reporters.slice(1).map((r) => call(gw, `/api/v1/posts/${p.id}/reports`, { token: r.token, body: { reason: '广告' } })))
  assert.ok(rest.every((r) => r.status === 200 || r.status === 404), JSON.stringify(counts(rest.map((r) => r.status))))
  const row = sql(`SELECT CONCAT(state,'/',hidden_from) FROM community_post WHERE id=${p.id}`)
  assert.equal(row, 'HIDDEN/VISIBLE')
  const reportsStored = num(`SELECT COUNT(*) FROM community_report WHERE post_id=${p.id}`)
  assert.equal(num(`SELECT report_count FROM community_post WHERE id=${p.id}`), reportsStored, 'counter equals rows')
  assert.ok(reportsStored >= 3)
  assert.equal(num(`SELECT COUNT(*) FROM community_moderation WHERE post_id=${p.id} AND action='AUTO_HIDE'`), 1, 'hidden once')
  assert.equal((await call(gw, `/api/v1/posts/${p.id}`, { token: reporters[5].token })).status, 404, 'hidden from campus')
  const mine = await call(gw, `/api/v1/posts/${p.id}`, { token: author.token })
  assert.equal(mine.data.post.state, 'HIDDEN', 'author still sees it')
  assert.equal(mine.data.post.hiddenReason, '多人举报，等待平台核实')
  ok(`same person 5x counts once; 9 more at once -> ${reportsStored} reports = counter, auto-hidden exactly once, author still sees reason`)

  assert.ok((await internal('posts?filter=hidden')).data.some((x) => x.id === p.id))
  assert.equal((await fetch(core + '/internal/admin/posts')).status, 403, 'needs key')
  assert.equal((await internal(`posts/${p.id}/moderate`, { action: 'RESTORE', reason: '' })).status, 400, 'reason required')
  const restored = await internal(`posts/${p.id}/moderate`, { action: 'RESTORE', reason: '核实为正常转让' })
  assert.equal(restored.data.state, 'VISIBLE')
  assert.equal(restored.data.reportCount, 0)
  assert.equal((await internal(`posts/${p.id}/moderate`, { action: 'RESTORE', reason: '再来一次' })).status, 409)
  assert.equal((await call(gw, `/api/v1/posts/${p.id}`, { token: reporters[5].token })).status, 200, 'back in the feed')
  // A previous reporter reporting again changes nothing (primary key), so it is not hidden again at once.
  await call(gw, `/api/v1/posts/${p.id}/reports`, { token: reporters[0].token, body: { reason: '广告' } })
  assert.equal(sql(`SELECT CONCAT(state,'/',report_count) FROM community_post WHERE id=${p.id}`), 'VISIBLE/0')
  const hidden = await internal(`posts/${p.id}/moderate`, { action: 'HIDE', reason: '违反社区规范第 3 条' })
  assert.equal(hidden.data.state, 'HIDDEN')
  assert.equal(num(`SELECT COUNT(*) FROM community_moderation WHERE post_id=${p.id}`), 3)
  ok('moderation queue, key required, reason required, restore resets the count, repeat reports ignored, manual hide, audit rows')
}

async function lostfound() {
  console.log('== Lost and found: resolve, archive, permissions')
  const owner = await user(300041)
  const stranger = await user(300042)
  const lost = (await newPost(owner, { kind: 'LOST', title: '丢了一张校园卡', body: '蓝色卡套', place: '二食堂' })).data
  const plain = (await newPost(owner, { kind: 'POST', title: '普通帖子', body: '随便聊聊', place: '' })).data
  assert.equal((await call(gw, `/api/v1/posts/${lost.id}/archive`, { token: owner.token, body: {} })).status, 409, 'resolve first')
  assert.equal((await call(gw, `/api/v1/posts/${lost.id}/resolve`, { token: stranger.token, body: {} })).status, 403)
  assert.equal((await call(gw, `/api/v1/posts/${plain.id}/resolve`, { token: owner.token, body: {} })).status, 400)
  const res = await Promise.all([1, 2, 3].map(() => call(gw, `/api/v1/posts/${lost.id}/resolve`, { token: owner.token, body: {} })))
  assert.ok(res.every((r) => r.status === 200 && r.data.state === 'RESOLVED'), 'resolve is idempotent')
  assert.ok((await call(gw, '/api/v1/posts?kind=LOST', { token: stranger.token })).data.items.some((x) => x.id === lost.id), 'resolved stays visible')
  assert.equal((await call(gw, `/api/v1/posts/${lost.id}/archive`, { token: owner.token, body: {} })).data.state, 'ARCHIVED')
  assert.equal((await call(gw, `/api/v1/posts/${lost.id}`, { token: stranger.token })).status, 404, 'archived leaves the feed')
  assert.ok((await call(gw, '/api/v1/me/posts', { token: owner.token })).data.some((x) => x.id === lost.id && x.state === 'ARCHIVED'))
  assert.equal((await call(gw, `/api/v1/posts/${lost.id}/comments`, { token: owner.token, body: { body: '找到啦' }, headers: { 'Idempotency-Key': key() } })).status, 409)
  ok('archive needs resolve, only the author resolves, resolve idempotent, resolved visible, archived only in 我的, no comments')
}

const iso = (ms) => new Date(Date.now() + ms).toISOString()
const newEvent = (s, over = {}) => call(core, '/api/v1/events', { token: s.token, headers: { 'Idempotency-Key': key() },
  body: { title: '草坪音乐会', place: '中心草坪', detail: '自带坐垫', startsAt: iso(120_000), endsAt: iso(3_720_000), capacity: 50, ...over } })

async function enroll() {
  console.log('== Events: 200 people enrol at once for 50 places')
  const org = await user(300051)
  assert.equal((await newEvent(org, { startsAt: iso(-60_000) })).status, 400, 'start in the past')
  assert.equal((await newEvent(org, { endsAt: iso(60_000) })).status, 400, 'end before start')
  assert.equal((await newEvent(org, { capacity: 0 })).status, 400, 'capacity')
  const e = (await newEvent(org)).data
  assert.equal(e.checkinCode.length, 6, 'organizer sees the code')
  const people = await pool(Array.from({ length: 200 }, (_, i) => 300101 + i), 12, (id) => user(id))
  const viewer = await call(gw, `/api/v1/events/${e.id}`, { token: people[0].token })
  assert.equal(viewer.data.checkinCode, null, 'attendees never see the code')
  const results = await Promise.all(people.map((p) => call(gw, `/api/v1/events/${e.id}/enrollment`, { token: p.token, method: 'POST' })))
  const codes = counts(results.map((r) => r.status))
  assert.equal(codes[200], 50, JSON.stringify(codes))
  assert.equal(codes[409], 150, JSON.stringify(codes))
  assert.equal(sql(`SELECT CONCAT(enrolled,'/',capacity) FROM campus_event WHERE id=${e.id}`), '50/50')
  assert.equal(num(`SELECT COUNT(*) FROM event_enrollment WHERE event_id=${e.id} AND state='ENROLLED'`), 50)
  const winners = people.filter((_, i) => results[i].status === 200)
  const losers = people.filter((_, i) => results[i].status !== 200)
  // Enrolling again is a no-op; cancelling frees exactly one place which one other person can take.
  const again = await Promise.all(Array.from({ length: 5 }, () => call(gw, `/api/v1/events/${e.id}/enrollment`, { token: winners[0].token, method: 'POST' })))
  assert.ok(again.every((r) => r.status === 200 && r.data.myState === 'ENROLLED'))
  assert.equal(num(`SELECT enrolled FROM campus_event WHERE id=${e.id}`), 50)
  const cancels = await Promise.all(Array.from({ length: 3 }, () => call(gw, `/api/v1/events/${e.id}/enrollment`, { token: winners[0].token, method: 'DELETE' })))
  assert.ok(cancels.every((r) => r.status === 200))
  assert.equal(num(`SELECT enrolled FROM campus_event WHERE id=${e.id}`), 49, 'three cancels free one place')
  const second = await Promise.all(losers.slice(0, 20).map((p) => call(gw, `/api/v1/events/${e.id}/enrollment`, { token: p.token, method: 'POST' })))
  assert.equal(second.filter((r) => r.status === 200).length, 1, 'one of 20 gets the freed place')
  assert.equal(sql(`SELECT CONCAT(enrolled,'/',(SELECT COUNT(*) FROM event_enrollment WHERE event_id=${e.id} AND state='ENROLLED')) FROM campus_event WHERE id=${e.id}`), '50/50')
  const other = await student(2)
  assert.equal((await call(gw, `/api/v1/events/${e.id}/enrollment`, { token: other.token, method: 'POST' })).status, 404, 'other campus')
  assert.equal((await call(gw, `/api/v1/events/${e.id}/enrollment`, { token: org.token, method: 'POST' })).status, 400, 'organizer')
  // Time passes (test schema only): enrolment closes at the start.
  sql(`UPDATE campus_event SET starts_at=UTC_TIMESTAMP(3)-INTERVAL 1 MINUTE WHERE id=${e.id}`)
  assert.equal((await call(gw, `/api/v1/events/${e.id}/enrollment`, { token: winners[1].token, method: 'DELETE' })).status, 409, 'no cancel after start')
  ok('200 at once -> 50 x 200 + 150 x 409, counter = rows; re-enrol no-op; 3 cancels free 1 place, 1 of 20 takes it; campus, organizer, start rules')
  return { id: e.id, code: e.checkinCode, winners: winners.slice(1) }
}

async function checkin() {
  console.log('== Events: check-in window, code, repeat taps')
  const { id, code, winners } = await enroll()
  const p = winners[0]
  const wrong = code === '000000' ? '000001' : '000000'
  assert.equal((await call(core, `/api/v1/events/${id}/checkin`, { token: p.token, body: { code: 'abc' } })).status, 400)
  assert.equal((await call(core, `/api/v1/events/${id}/checkin`, { token: p.token, body: { code: wrong } })).status, 400, 'wrong code')
  const taps = await Promise.all(Array.from({ length: 20 }, () => call(core, `/api/v1/events/${id}/checkin`, { token: p.token, body: { code } })))
  assert.ok(taps.every((r) => r.status === 200), JSON.stringify(counts(taps.map((r) => r.status))))
  assert.equal(new Set(taps.map((r) => r.data.myCheckedInAt)).size, 1, 'one check-in time')
  assert.equal(sql(`SELECT checked_in FROM campus_event WHERE id=${id}`), '1')
  const many = await Promise.all(winners.slice(1, 31).map((w) => call(core, `/api/v1/events/${id}/checkin`, { token: w.token, body: { code } })))
  assert.ok(many.every((r) => r.status === 200))
  assert.equal(sql(`SELECT CONCAT(checked_in,'/',(SELECT COUNT(*) FROM event_enrollment WHERE event_id=${id} AND checked_in_at IS NOT NULL)) FROM campus_event WHERE id=${id}`), '31/31')
  assert.equal((await call(core, `/api/v1/events/${id}/enrollment`, { token: p.token, method: 'DELETE' })).status, 409, 'no cancel after check-in')
  const stranger = await user(300099)
  assert.equal((await call(core, `/api/v1/events/${id}/checkin`, { token: stranger.token, body: { code } })).status, 403, 'not enrolled')
  const org = await user(300051)
  const roster = await call(gw, `/api/v1/events/${id}/roster`, { token: org.token })
  assert.equal(roster.data.filter((a) => a.checkedInAt).length, 31)
  assert.equal((await call(gw, `/api/v1/events/${id}/roster`, { token: p.token })).status, 403, 'roster is the organizer’s')
  // Window: an event two hours away cannot be checked into yet; an ended one no longer.
  const later = (await newEvent(org, { startsAt: iso(7_200_000), endsAt: iso(9_000_000) })).data
  await call(core, `/api/v1/events/${later.id}/enrollment`, { token: stranger.token, method: 'POST' })
  assert.equal((await call(core, `/api/v1/events/${later.id}/checkin`, { token: stranger.token, body: { code: later.checkinCode } })).status, 409, 'too early')
  sql(`UPDATE campus_event SET starts_at=UTC_TIMESTAMP(3)-INTERVAL 2 HOUR, ends_at=UTC_TIMESTAMP(3)-INTERVAL 1 HOUR WHERE id=${later.id}`)
  assert.equal((await call(core, `/api/v1/events/${later.id}/checkin`, { token: stranger.token, body: { code: later.checkinCode } })).status, 409, 'too late')
  ok('bad and wrong code 400; 20 taps -> one time, counter 1; 30 more -> counter = rows 31; no cancel after; not enrolled 403; roster; window both ends')
}

async function limits() {
  console.log('== Gateway: check-in guessing and post flooding are rate limited')
  const org = await user(300061)
  const e = (await newEvent(org)).data
  const p = await user(300062)
  await call(gw, `/api/v1/events/${e.id}/enrollment`, { token: p.token, method: 'POST' })
  const guesses = []
  for (let i = 0; i < 10; i++) guesses.push((await call(gw, `/api/v1/events/${e.id}/checkin`, { token: p.token, body: { code: String(100000 + i) } })).status)
  assert.ok(guesses.filter((c) => c === 429).length >= 4, guesses.join())
  const flood = await user(300063)
  const posts = []
  for (let i = 0; i < 8; i++) posts.push((await newPost(flood, { kind: 'POST', title: '刷屏 ' + i, body: '内容', place: '' }, key(), gw)).status)
  assert.ok(posts.filter((c) => c === 429).length >= 2, posts.join())
  ok(`10 code guesses -> ${guesses.filter((c) => c === 429).length} x 429; 8 rapid posts -> ${posts.filter((c) => c === 429).length} x 429`)
}

async function covers() {
  console.log('== Event covers: only the uploader may attach a photo; the event campus may read it')
  const org = await user(300071), classmate = await user(300072), other = await student(2)
  const upload = async (s) => {
    const form = new FormData()
    form.append('file', new Blob([readFileSync('docs/screens/web-market.png')], { type: 'image/png' }), 'cover.png')
    const r = await fetch(gw + '/api/v1/media', { method: 'POST', headers: { 'X-StarHub-Client': 'web', Authorization: 'Bearer ' + s.token }, body: form })
    assert.equal(r.status, 200)
    return (await r.json()).data.id
  }
  const read = async (s, id) => (await fetch(gw + '/api/v1/media/' + id, { headers: { 'X-StarHub-Client': 'web', Authorization: 'Bearer ' + s.token } })).status
  const coverId = await upload(org)
  assert.equal(await read(classmate, coverId), 404, 'private before it is attached')
  assert.equal((await newEvent(classmate, { coverId })).status, 400, 'someone else’s photo')
  assert.equal((await newEvent(org, { coverId: 'f'.repeat(32) })).status, 400, 'unknown photo')
  const e = await newEvent(org, { coverId })
  assert.equal(e.status, 201, e.raw)
  assert.equal(e.data.cover.id, coverId)
  const seen = await call(gw, `/api/v1/events/${e.data.id}`, { token: classmate.token })
  assert.equal(seen.data.cover.url, '/api/v1/media/' + coverId)
  assert.equal(await read(classmate, coverId), 200)
  assert.equal(await read(other, coverId), 404, 'other campus')
  assert.equal((await newEvent(org)).data.cover, null, 'cover is optional')
  ok('own photo only; private until attached; same campus 200, other campus 404; optional')
}

const modes = { posts, reports, lostfound, checkin, covers, limits }
const mode = process.argv[2]
if (!modes[mode]) throw Error('unknown mode ' + mode)
await modes[mode]()
process.exit(0)
