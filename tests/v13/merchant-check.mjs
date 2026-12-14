// V0.13 merchant workbench acceptance (run by infra/test-v13.ps1). Talks only to the test ports (core
// 8119, marketing 8136, gateway 8087) and the test schemas shv13<hex16> / shv13<hex16>m.
// Modes: apply, staff, ledger, drafts, limits.
import { execFileSync } from 'node:child_process'
import { appendFileSync } from 'node:fs'
import assert from 'node:assert/strict'

const env = process.env
assert.match(env.DB_USER ?? '', /^shv13[a-f0-9]{16}$/, 'Run through infra/test-v13.ps1')
const MKT = env.MKT_DB_USER
const core = 'http://127.0.0.1:8119'
const mkt = 'http://127.0.0.1:8136'
const gw = 'http://127.0.0.1:8087'
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const ok = (label) => console.log('  ✓ ' + label)
const sql = (q) => execFileSync('mysql', ['--no-defaults', '--protocol=TCP', '-h127.0.0.1', '-P13306', '-u' + MKT, MKT,
  '--default-character-set=utf8mb4', '-N', '-B', '-e', q], { encoding: 'utf8', env: { ...env, MYSQL_PWD: env.MKT_DB_PASSWORD } }).trim()
const num = (q) => Number(sql(q) || 0)
const remember = (code) => appendFileSync('.local/v13-invites.txt', code + '\n')

async function call(base, path, { token, method, body, headers = {} } = {}) {
  const h = { 'X-StarHub-Client': 'web', ...headers }
  if (body !== undefined) h['Content-Type'] = 'application/json'
  if (token) h.Authorization = 'Bearer ' + token
  const r = await fetch(base + path, { method: method ?? (body !== undefined ? 'POST' : 'GET'), headers: h,
    body: body === undefined ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(20000) })
  const raw = await r.text()
  let json = null
  try { json = JSON.parse(raw) } catch {}
  return { status: r.status, data: json?.data, message: json?.message, raw }
}
const sessions = new Map()
async function login(username, campusId, password) {
  if (sessions.has(username)) return sessions.get(username)
  for (let i = 0; i < 6; i++) {
    const r = await call(core, '/api/v1/auth/login', { body: { username, password, campusId, device: 'v13' } })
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
const user = (id) => login('v13u' + id, id > 400200 ? 2 : 1, env.STARHUB_STUDENT1)
const key = () => crypto.randomUUID()
const internal = (path, body, headers) => call(mkt, '/internal/marketing/' + path, { body, headers: headers ?? {
  'X-Internal-Key': env.STARHUB_INTERNAL_KEY, 'X-Operator-Id': '1' } })
const counts = (codes) => codes.reduce((m, c) => ({ ...m, [c]: (m[c] || 0) + 1 }), {})
const form = (name) => ({ shopName: name, category: 'DRINK', address: '北门小吃街 3 号', intro: '现做果茶和咖啡，学生证九折，营业到晚上十点。' })
// Direct to marketing by default: the gateway's application limit (3, then 1 per 20 s) is checked in limits.
const apply = (s, f, k = key(), base = mkt) => call(base, '/api/v1/merchant/applications', { token: s.token, body: f, headers: { 'Idempotency-Key': k } })
const shopPath = (shopId, rest) => `/api/v1/merchant/shops/${shopId}${rest}`

/** A shop opened through the real flow: application, then platform approval. Returns [shopId, manager]. */
async function openShop(id, name) {
  const m = await user(id)
  const a = await apply(m, form(name))
  assert.equal(a.status, 200, a.raw)
  const r = await internal(`merchant-applications/${a.data.id}/review`, { approve: true, reason: '' })
  assert.equal(r.status, 200, r.raw)
  return [r.data.shopId, m]
}
async function inviteAndJoin(manager, shopId, joiner) {
  const inv = await call(gw, shopPath(shopId, '/invites'), { token: manager.token, method: 'POST' })
  assert.equal(inv.status, 200, inv.raw)
  remember(inv.data.code)
  const j = await call(gw, '/api/v1/merchant/invites/join', { token: joiner.token, body: { code: inv.data.code } })
  assert.equal(j.status, 200, j.raw)
  return inv.data.code
}

async function applyMode() {
  console.log('== Applications: validation, idempotency, one open per account, platform review')
  const a = await user(400001)
  for (const [f, label] of [
    [{ ...form('店'), shopName: '店' }, 'short name'],
    [{ ...form('果茶铺'), category: 'CASINO' }, 'category'],
    [{ ...form('果茶铺'), intro: '太短' }, 'intro'],
    [{ ...form('果茶铺'), address: '' }, 'address'],
  ]) assert.equal((await apply(a, f)).status, 400, label)
  assert.equal((await call(mkt, '/api/v1/merchant/applications', { token: a.token, body: form('果茶铺') })).status, 400, 'key required')
  const k = key()
  const first = await apply(a, form('北门果茶铺'), k)
  assert.equal(first.status, 200, first.raw)
  assert.equal(first.data.state, 'PENDING')
  assert.equal(first.data.username, 'v13u400001')
  assert.equal(first.data.campusId, '1', 'campus from Core, not from the request')
  const replay = await apply(a, form('北门果茶铺'), k)
  assert.equal(replay.data.id, first.data.id, 'same key replays')
  assert.equal((await apply(a, form('另一家店'), k)).status, 409, 'same key, other content')
  assert.equal((await apply(a, form('另一家店'))).status, 409, 'second open application')
  ok('validation (name, category, intro, address, key); same key replays; other content 409; second application 409')

  // 10 different requests from one account at once: the unique key on open_user admits exactly one.
  const b = await user(400002)
  const race = await Promise.all(Array.from({ length: 10 }, (_, i) => apply(b, form('并发小店 ' + i))))
  const st = counts(race.map((r) => r.status))
  assert.equal(st[200], 1, JSON.stringify(st))
  assert.equal(st[409], 9, JSON.stringify(st))
  assert.equal(num(`SELECT COUNT(*) FROM merchant_application WHERE user_id=400002 AND state='PENDING'`), 1)
  const w = await call(gw, `/api/v1/merchant/applications/${race.find((r) => r.status === 200).data.id}/withdraw`, { token: b.token, method: 'POST' })
  assert.equal(w.data.state, 'WITHDRAWN')
  assert.equal((await apply(b, form('撤回后再申请'))).status, 200, 'withdrawn frees the slot')
  ok('10 concurrent applications from one account -> 1 PENDING + 9 x 409; withdraw frees the slot')

  // Platform review through the internal API (what RuoYi calls).
  assert.equal((await internal('merchant-applications?state=PENDING', undefined, {})).status, 403, 'internal key required')
  assert.equal((await call(gw, '/internal/marketing/merchant-applications')).status, 404, 'gateway does not route /internal')
  const queue = await internal('merchant-applications?state=PENDING')
  assert.ok(queue.data.some((x) => x.id === first.data.id))
  assert.ok(queue.data.some((x) => x.shopName === '南门快印'), 'demo application is in the queue')
  const c = await user(400003)
  const cApp = await apply(c, form('驳回测试店'))
  assert.equal((await internal(`merchant-applications/${cApp.data.id}/review`, { approve: false, reason: '' })).status, 400, 'reason required')
  const rej = await internal(`merchant-applications/${cApp.data.id}/review`, { approve: false, reason: '地址不在校内' })
  assert.equal(rej.data.state, 'REJECTED')
  const mine = await call(gw, '/api/v1/merchant/applications', { token: c.token })
  assert.equal(mine.data[0].reviewReason, '地址不在校内', 'applicant sees the reason')
  assert.equal((await apply(c, form('驳回后重新申请'))).status, 200, 'rejected applicant may apply again')

  const approvals = await Promise.all(Array.from({ length: 8 }, () =>
    internal(`merchant-applications/${first.data.id}/review`, { approve: true, reason: '' })))
  const ap = counts(approvals.map((r) => r.status))
  assert.equal(ap[200], 1, JSON.stringify(ap))
  assert.equal(ap[409], 7, JSON.stringify(ap))
  const shopId = approvals.find((r) => r.status === 200).data.shopId
  assert.equal(num(`SELECT COUNT(*) FROM shop WHERE name='北门果茶铺'`), 1, 'one shop')
  assert.equal(sql(`SELECT CONCAT(role,'/',state,'/',display_name) FROM shop_member WHERE shop_id=${shopId}`), 'MANAGER/ACTIVE/v13u400001')
  const me = await call(gw, '/api/v1/merchant/me', { token: a.token })
  assert.deepEqual(me.data.shops.map((s) => [s.shopId, s.role]), [[shopId, 'MANAGER']])
  assert.equal((await apply(a, form('第二家店'))).status, 409, 'one shop per account')
  ok('review: internal key, reject needs reason and is shown, 8 concurrent approvals -> 1 x 200 + 7 x 409, one shop, applicant is MANAGER')
}

async function staffMode() {
  console.log('== Staff: invites, concurrent join, cap, campus, disable and enable')
  const manager = await student(3) // demo: student3 manages 湖畔咖啡 (shop 1)
  const plain = await student(1)
  assert.equal((await call(gw, shopPath(1, '/invites'), { token: plain.token, method: 'POST' })).status, 403, 'not a member')
  const inv = await call(gw, shopPath(1, '/invites'), { token: manager.token, method: 'POST' })
  assert.equal(inv.status, 200, inv.raw)
  assert.match(inv.data.code, /^[A-HJ-NP-Z2-9]{10}$/)
  remember(inv.data.code)
  assert.equal(num(`SELECT COUNT(*) FROM shop_invite WHERE code_hash='${inv.data.code}'`), 0, 'code itself is not stored')
  const joiners = await Promise.all(Array.from({ length: 10 }, (_, i) => user(400011 + i)))
  const race = await Promise.all(joiners.map((j) => call(gw, '/api/v1/merchant/invites/join', { token: j.token, body: { code: inv.data.code.toLowerCase() } })))
  const st = counts(race.map((r) => r.status))
  assert.equal(st[200], 1, JSON.stringify(st))
  assert.equal(st[404], 9, JSON.stringify(st))
  const winner = joiners[race.findIndex((r) => r.status === 200)]
  assert.equal(num(`SELECT COUNT(*) FROM shop_member WHERE shop_id=1 AND user_id BETWEEN 400011 AND 400020`), 1)
  assert.equal(sql(`SELECT CONCAT(role,'/',display_name) FROM shop_member WHERE shop_id=1 AND user_id=${winner.id}`), 'STAFF/' + winner.name)
  ok('invite: 10 characters, only its hash stored; 10 people race one code -> 1 joins as STAFF, 9 x 404')

  // A staff member has no manager rights.
  assert.equal((await call(gw, shopPath(1, '/invites'), { token: winner.token, method: 'POST' })).status, 403)
  assert.equal((await call(gw, shopPath(1, '/staff'), { token: winner.token })).status, 403)
  assert.equal((await call(gw, shopPath(1, '/report'), { token: winner.token })).status, 403)
  // Already a member, other campus, garbage.
  const again = await call(gw, shopPath(1, '/invites'), { token: manager.token, method: 'POST' })
  remember(again.data.code)
  assert.equal((await call(gw, '/api/v1/merchant/invites/join', { token: winner.token, body: { code: again.data.code } })).status, 409)
  const far = await user(400201)
  assert.equal((await call(gw, '/api/v1/merchant/invites/join', { token: far.token, body: { code: again.data.code } })).status, 404, 'other campus')
  assert.equal((await call(gw, '/api/v1/merchant/invites/join', { token: far.token, body: { code: 'abc' } })).status, 400)
  // Cap: at most 5 unused invites (one is open now).
  const more = []
  for (let i = 0; i < 5; i++) more.push(await call(gw, shopPath(1, '/invites'), { token: manager.token, method: 'POST' }))
  more.filter((r) => r.data?.code).forEach((r) => remember(r.data.code))
  assert.deepEqual(more.map((r) => r.status), [200, 200, 200, 200, 409])
  ok('staff cannot invite, list staff or read the report; member 409, other campus 404, bad code 400; at most 5 open invites')

  // Disable: membership is re-checked by every merchant call, including redemption.
  const probe = { shopId: 1, code: 'ZZZZZZZZZZZZ' }
  assert.equal((await call(gw, '/api/v1/merchant/vouchers/preview', { token: winner.token, body: probe })).status, 404, 'active: unknown code')
  assert.equal((await call(gw, shopPath(1, `/staff/${manager.id}/disable`), { token: manager.token, method: 'POST' })).status, 409, 'not yourself')
  const off = await call(gw, shopPath(1, `/staff/${winner.id}/disable`), { token: manager.token, method: 'POST' })
  assert.equal(off.data.state, 'DISABLED')
  assert.equal((await call(gw, '/api/v1/merchant/vouchers/preview', { token: winner.token, body: probe })).status, 403, 'disabled')
  assert.equal((await call(gw, '/api/v1/merchant/vouchers/redeem', { token: winner.token, body: probe, headers: { 'Idempotency-Key': key() } })).status, 403)
  assert.equal((await call(gw, '/api/v1/merchant/me', { token: winner.token })).status, 403)
  const on = await call(gw, shopPath(1, `/staff/${winner.id}/enable`), { token: manager.token, method: 'POST' })
  assert.equal(on.data.state, 'ACTIVE')
  assert.equal((await call(gw, '/api/v1/merchant/vouchers/preview', { token: winner.token, body: probe })).status, 404, 'enabled again')
  const list = await call(gw, shopPath(1, '/staff'), { token: manager.token })
  assert.equal(list.data[0].role, 'MANAGER')
  assert.ok(list.data.some((s) => s.userId === winner.id && s.state === 'ACTIVE'))
  ok('manager cannot disable self; disabled staff get 403 on preview, redeem and /me; enable restores')
}

// ---- ledger and report ----
const ALPHA = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789'
const code12 = () => Array.from({ length: 12 }, () => ALPHA[Math.floor(Math.random() * ALPHA.length)]).join('')
const shanghaiDay = (ms) => new Date(ms + 8 * 3600_000).toISOString().slice(0, 10)
const startOfShanghaiDay = (date) => Date.parse(date + 'T00:00:00Z') - 8 * 3600_000
const dbTime = (ms) => new Date(ms).toISOString().replace('T', ' ').replace('Z', '')
let seq = 0

/** Inserts redeemed vouchers for one shop at the given instants; returns rows {at, staff}. */
function seed(shopId, campaignId, times, staffIds) {
  const rows = []
  const values = []
  const red = []
  for (const at of times) {
    seq++
    const vid = 7_000_000 + seq
    const staff = staffIds[seq % staffIds.length]
    values.push(`(${vid},${campaignId},${9_000_000 + seq},'v13-${seq}','${code12()}','REDEEMED','${dbTime(Date.now() + 30 * 86400_000)}','${dbTime(at)}','${dbTime(at)}')`)
    red.push(`(${8_000_000 + seq},${vid},${campaignId},${shopId},${staff},'${'0'.repeat(64)}','v13','${dbTime(at)}','${dbTime(at)}')`)
    rows.push({ at, staff: String(staff) })
  }
  for (let i = 0; i < values.length; i += 200) {
    sql(`INSERT INTO voucher(id,campaign_id,user_id,request_id,code,state,expires_at,redeemed_at,created_at) VALUES ${values.slice(i, i + 200).join(',')}`)
    sql(`INSERT INTO voucher_redemption(id,voucher_id,campaign_id,shop_id,staff_user_id,key_hash,trace_id,redeemed_at,created_at) VALUES ${red.slice(i, i + 200).join(',')}`)
  }
  return rows
}
function campaignFor(shopId, title, total) {
  const id = 6_000_000 + ++seq
  sql(`INSERT INTO campaign(id,shop_id,campus_id,title,description,start_at,end_at,voucher_expires_at,total,remaining,state,version,created_by,updated_by,created_at,updated_at)
    VALUES(${id},${shopId},1,'${title}','',UTC_TIMESTAMP(3)-INTERVAL 12 DAY,UTC_TIMESTAMP(3)-INTERVAL 11 DAY,UTC_TIMESTAMP(3)+INTERVAL 30 DAY,${total},0,'ENDED',1,1,1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))`)
  return id
}
async function ledgerAll(s, shopId, from, to) {
  const out = []
  let cursor = null
  let total = -1
  for (let i = 0; i < 100; i++) {
    const q = new URLSearchParams({ from, to, limit: '7' })
    if (cursor) q.set('cursor', cursor)
    const r = await call(gw, shopPath(shopId, '/ledger?' + q), { token: s.token })
    assert.equal(r.status, 200, r.raw)
    total = r.data.total
    out.push(...r.data.items)
    cursor = r.data.nextCursor
    if (!cursor) break
  }
  return { total, items: out }
}

async function ledgerMode() {
  console.log('== Ledger and report: two shops, shop-calendar days, daily totals equal the ledger')
  const [a, ma] = await openShop(400101, '账本测试 A 店')
  const [b, mb] = await openShop(400102, '账本测试 B 店')
  const staffA = await user(400103)
  await inviteAndJoin(ma, a, staffA)
  const today = shanghaiDay(Date.now())
  const days = Array.from({ length: 9 }, (_, i) => shanghaiDay(Date.now() - (9 - i) * 86400_000)) // T-9 .. T-1
  const timesFor = (seedN) => days.flatMap((d, i) => {
    const start = startOfShanghaiDay(d)
    const n = (i * seedN) % 7
    const t = Array.from({ length: n }, (_, k) => start + 3600_000 + k * 97 * 60_000)
    // Boundaries: exactly local midnight belongs to this day, 23:59:59.999 too.
    if (i % 2 === 0) t.push(start, start + 86400_000 - 1)
    return t
  })
  const campA = campaignFor(a, 'A 店满减券', 500)
  const campB = campaignFor(b, 'B 店饮品券', 500)
  const rowsA = seed(a, campA, timesFor(3), [ma.id, staffA.id])
  const rowsB = seed(b, campB, timesFor(5), [mb.id])
  const from = days[0], to = days[days.length - 1]
  const expect = (rows) => Object.fromEntries(days.map((d) => [d, rows.filter((r) => shanghaiDay(r.at) === d).length]))

  const ra = await call(gw, shopPath(a, `/report?from=${from}&to=${to}`), { token: ma.token })
  assert.equal(ra.status, 200, ra.raw)
  assert.deepEqual(Object.fromEntries(ra.data.days.map((d) => [d.date, d.redeemed])), expect(rowsA), 'report days = inserted rows by Shanghai day')
  assert.equal(ra.data.redeemed, rowsA.length)
  const la = await ledgerAll(ma, a, from, to)
  assert.equal(la.total, rowsA.length)
  assert.equal(la.items.length, rowsA.length, 'paging returns every row')
  assert.equal(new Set(la.items.map((r) => r.redemptionId)).size, la.items.length, 'no duplicates across pages')
  for (let i = 1; i < la.items.length; i++) assert.ok(la.items[i - 1].redeemedAtLocal >= la.items[i].redeemedAtLocal, 'newest first')
  for (const d of days) {
    const one = await call(gw, shopPath(a, `/ledger?from=${d}&to=${d}&limit=1`), { token: ma.token })
    const rep = ra.data.days.find((x) => x.date === d).redeemed
    assert.equal(one.data.total, rep, `ledger ${d} = report ${d}`)
  }
  ok(`shop A: ${rowsA.length} redemptions over 9 days incl. 00:00:00.000 and 23:59:59.999 local; report per day = ledger per day; ${Math.ceil(rowsA.length / 7)} pages, no duplicates`)

  const rb = await call(gw, shopPath(b, `/report?from=${from}&to=${to}`), { token: mb.token })
  assert.deepEqual(Object.fromEntries(rb.data.days.map((d) => [d.date, d.redeemed])), expect(rowsB))
  const ids = new Set(la.items.map((r) => r.redemptionId))
  const lb = await ledgerAll(mb, b, from, to)
  assert.equal(lb.total, rowsB.length)
  assert.ok(lb.items.every((r) => !ids.has(r.redemptionId)), 'no row of A in B')
  for (const [s, shop] of [[ma, b], [mb, a], [staffA, b]]) {
    assert.equal((await call(gw, shopPath(shop, `/ledger?from=${from}&to=${to}`), { token: s.token })).status, 403)
    assert.equal((await call(gw, shopPath(shop, `/report?from=${from}&to=${to}`), { token: s.token })).status, 403)
  }
  ok('shop B has its own totals; managers and staff of one shop get 403 on the other shop ledger and report')

  const own = await ledgerAll(staffA, a, from, to)
  assert.equal(own.total, rowsA.filter((r) => r.staff === staffA.id).length)
  assert.ok(own.items.every((r) => r.staffUserId === staffA.id))
  assert.equal((await call(gw, shopPath(a, `/report?from=${from}&to=${to}`), { token: staffA.token })).status, 403)
  const staffCount = Object.fromEntries(ra.data.staff.map((s) => [s.userId, s.redeemed]))
  assert.equal(staffCount[staffA.id], own.total, 'report staff breakdown = staff ledger')
  ok(`staff see only their own ${own.total} rows; report per-staff counts match`)

  // A real redemption today shows up in both the ledger and the report, once.
  const vid = 7_900_000 + ++seq
  const code = code12()
  sql(`INSERT INTO voucher(id,campaign_id,user_id,request_id,code,state,expires_at,created_at) VALUES(${vid},${campA},9999001,'v13-live','${code}','ISSUED',UTC_TIMESTAMP(3)+INTERVAL 1 DAY,UTC_TIMESTAMP(3))`)
  const k = key()
  const red = await Promise.all(Array.from({ length: 3 }, () => call(gw, '/api/v1/merchant/vouchers/redeem', { token: staffA.token, body: { shopId: Number(a), code }, headers: { 'Idempotency-Key': k } })))
  assert.ok(red.every((r) => r.status === 200), red.map((r) => r.raw).join())
  const lt = await call(gw, shopPath(a, `/ledger?from=${today}&to=${today}`), { token: ma.token })
  const rt = await call(gw, shopPath(a, `/report?from=${today}&to=${today}`), { token: ma.token })
  assert.equal(lt.data.total, 1)
  assert.equal(rt.data.days[0].redeemed, 1)
  assert.equal(lt.data.items[0].staffName, 'v13u400103')
  assert.match(lt.data.items[0].code, /^[A-HJ-NP-Z2-9]{2}•{8}[A-HJ-NP-Z2-9]{2}$/)
  const camp = rt.data.campaigns.find((c) => c.campaignId === String(campA))
  assert.equal(camp.redeemed, rowsA.length + 1)
  ok('a live redemption (same key sent 3 times) appears once today in ledger and report; codes masked; campaign totals')

  for (const q of ['from=2026-13-01', `from=${to}&to=${from}`, 'from=2026-01-01&to=2026-12-31', 'cursor=abc']) {
    assert.equal((await call(gw, shopPath(a, '/ledger?' + q), { token: ma.token })).status, 400, q)
  }
  ok('bad date, reversed range, more than 92 days and bad cursor -> 400')
}

async function draftsMode() {
  console.log('== Campaign drafts by shop managers')
  const ma = await user(400101)
  const staffA = await user(400103)
  const a = sql(`SELECT shop_id FROM merchant_application WHERE user_id=400101 AND state='APPROVED'`)
  const now = Date.now()
  const body = { shopId: 1, title: 'A 店第二杯半价', description: '限本校', startAt: new Date(now + 86400_000).toISOString(),
    endAt: new Date(now + 90000_000).toISOString(), voucherExpiresAt: new Date(now + 8 * 86400_000).toISOString(), total: 40 }
  assert.equal((await call(gw, shopPath(a, '/campaigns'), { token: staffA.token, body })).status, 403, 'staff')
  assert.equal((await call(gw, shopPath(a, '/campaigns'), { token: ma.token, body: { ...body, endAt: body.startAt } })).status, 400)
  const d = await call(gw, shopPath(a, '/campaigns'), { token: ma.token, body })
  assert.equal(d.status, 200, d.raw)
  assert.equal(d.data.state, 'DRAFT')
  assert.equal(String(d.data.shopId), a, 'shop forced to the manager shop, not body.shopId=1')
  assert.equal(num(`SELECT COUNT(*) FROM campaign_event WHERE campaign_id=${d.data.id} AND type='MERCHANT_DRAFT' AND operator_id=${ma.id}`), 1)
  const list = await call(gw, shopPath(a, '/campaigns'), { token: ma.token })
  assert.ok(list.data.some((c) => String(c.id) === String(d.data.id)))
  const admin = await internal('campaigns')
  assert.ok(admin.data.some((r) => String(r.campaign.id) === String(d.data.id) && r.campaign.state === 'DRAFT'), 'platform sees the draft')
  const student = await user(400150)
  const pub = await call(gw, '/api/v1/marketing/campaigns', { token: student.token })
  assert.ok(!JSON.stringify(pub.data ?? '').includes('A 店第二杯半价'), 'students do not see drafts')
  ok('staff 403, invalid window 400, draft forced to own shop with audit event, visible to the platform, hidden from students')
}

async function limitsMode() {
  console.log('== Gateway: invite guessing and application flooding are rate limited')
  const g = await user(400190)
  const tries = []
  for (let i = 0; i < 10; i++) tries.push((await call(gw, '/api/v1/merchant/invites/join', { token: g.token, body: { code: 'ZZZZZZZZZ' + ALPHA[i] } })).status)
  const t = counts(tries)
  assert.equal(t[429], 5, JSON.stringify(t))
  const f = await user(400191)
  const floods = []
  for (let i = 0; i < 6; i++) floods.push((await apply(f, form('刷屏店 ' + i), key(), gw)).status)
  const fl = counts(floods)
  assert.equal(fl[429], 3, JSON.stringify(fl))
  ok(`10 invite guesses -> ${t[429]} x 429; 6 rapid applications -> ${fl[429]} x 429`)
}

const modes = { apply: applyMode, staff: staffMode, ledger: ledgerMode, drafts: draftsMode, limits: limitsMode }
const mode = process.argv[2]
if (!modes[mode]) throw Error('mode: ' + Object.keys(modes).join('|'))
await modes[mode]()
